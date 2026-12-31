#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""In-container server for the komi-kun VPN E2E lab (Python 3 stdlib only).

Runs four HTTP servers plus two UDP DNS listeners:
  * tunnel-http  0.0.0.0:80    (reached through the WireGuard tunnel)
  * tunnel-https 0.0.0.0:443   (TLS with /certs/server.crt + /certs/server.key)
  * direct-http  0.0.0.0:8080  (direct-path sentinel, leak trap)
  * control      0.0.0.0:8090  (/health, /wg)
  * system DNS   $VPN_E2E_SYSTEM_DNS_IP:53/udp  (emulator slirp DNS; the per-run
                 container IP is passed by lab.sh via -e VPN_E2E_SYSTEM_DNS_IP)
  * tunnel DNS   10.88.0.53:53/udp    (tunnel-side DNS)

Sentinels append one JSON line per request to /logs/sentinel.jsonl; DNS appends
one JSON line per query to /logs/dns.jsonl.
"""

import json
import os
import signal
import socket
import ssl
import struct
import subprocess
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit

LOG_DIR = os.environ.get("VPN_E2E_LOG_DIR", "/logs")
CERT_DIR = os.environ.get("VPN_E2E_CERT_DIR", "/certs")

# The lab bridge subnet is chosen per run; lab.sh passes this container's system
# DNS address so concurrent runs never share a fixed address.
SYSTEM_DNS_BIND = (os.environ.get("VPN_E2E_SYSTEM_DNS_IP", "172.30.250.2"), 53)
TUNNEL_DNS_BIND = ("10.88.0.53", 53)

# System (direct path) zone: everything points at the host loopback as seen by
# the Android emulator, so a direct-path request for a tunnel hostname lands on
# the direct sentinel instead of the tunnel.
SYSTEM_ZONE = {
    "direct.test": "10.0.2.2",
    "tunnel.test": "10.0.2.2",
    "webview.test": "10.0.2.2",
    "sw.test": "10.0.2.2",
    "peer.local": "10.0.2.2",
}
# Tunnel zone: resolves to the tunnel-side HTTP/HTTPS sentinel.
TUNNEL_ZONE = {
    "tunnel.test": "10.88.0.81",
    "webview.test": "10.88.0.81",
    "sw.test": "10.88.0.81",
}

MAX_ECHO_BODY = 2048
SENTINEL_DELAY_MAX_MS = 10000

_sentinel_lock = threading.Lock()
_dns_lock = threading.Lock()
_log_files = {}


def _open_log(name):
    path = os.path.join(LOG_DIR, name)
    os.makedirs(LOG_DIR, exist_ok=True)
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o644)
    return os.fdopen(fd, "a", encoding="utf-8")


def _append_jsonl(kind, record):
    lock = _sentinel_lock if kind == "sentinel" else _dns_lock
    with lock:
        fh = _log_files.get(kind)
        if fh is None:
            fh = _open_log("sentinel.jsonl" if kind == "sentinel" else "dns.jsonl")
            _log_files[kind] = fh
        fh.write(json.dumps(record, separators=(",", ":")) + "\n")
        fh.flush()


# --------------------------------------------------------------------------- #
# DNS
# --------------------------------------------------------------------------- #


def _parse_qname(data, offset):
    labels = []
    jumped = False
    end_offset = None
    seen = set()
    while True:
        if offset >= len(data):
            raise ValueError("truncated qname")
        length = data[offset]
        if length == 0:
            offset += 1
            if not jumped:
                end_offset = offset
            break
        if length & 0xC0 == 0xC0:
            if offset + 1 >= len(data):
                raise ValueError("truncated pointer")
            ptr = ((length & 0x3F) << 8) | data[offset + 1]
            if not jumped:
                end_offset = offset + 2
                jumped = True
            if ptr in seen:
                raise ValueError("pointer loop")
            seen.add(ptr)
            offset = ptr
            continue
        offset += 1
        if offset + length > len(data):
            raise ValueError("truncated label")
        labels.append(data[offset:offset + length].decode("ascii", "replace"))
        offset += length
    if end_offset is None:
        end_offset = offset
    return ".".join(labels), end_offset


def _qtype_name(qtype):
    return {1: "A", 28: "AAAA", 5: "CNAME", 12: "PTR", 16: "TXT", 33: "SRV",
            65: "HTTPS"}.get(qtype, "TYPE%d" % qtype)


def _dns_respond(data):
    """Parse one DNS query and return (response_bytes, info_dict)."""
    if len(data) < 12:
        raise ValueError("short dns message")
    qid, flags, qdcount, _an, _ns, _ar = struct.unpack("!HHHHHH", data[:12])
    if qdcount < 1:
        raise ValueError("no question")
    qname, qend = _parse_qname(data, 12)
    if qend + 4 > len(data):
        raise ValueError("truncated question")
    qtype, qclass = struct.unpack("!HH", data[qend:qend + 4])
    question_bytes = data[12:qend + 4]
    lname = qname.lower().rstrip(".")
    return qid, flags, question_bytes, lname, qtype, qclass


def _build_dns_response(qid, req_flags, question_bytes, qname, qtype, qclass,
                        zone):
    rd = req_flags & 0x0100
    base_flags = 0x8000 | rd | 0x0080  # QR, RD(copy), RA
    ip = zone.get(qname) if qclass == 1 or qclass == 0 else None
    answers = b""
    ancount = 0
    if qtype == 1:
        if ip is not None:
            answers = (b"\xc0\x0c" + struct.pack("!HHIH", 1, 1, 60, 4)
                       + socket.inet_aton(ip))
            ancount = 1
            rcode = 0
        else:
            rcode = 3  # NXDOMAIN
    elif qtype == 28:
        # AAAA is always NOERROR with zero answers, so resolvers do not hang
        # waiting on NODATA/NXDOMAIN for AAAA.
        rcode = 0
    else:
        rcode = 0 if (qname in zone) else 3
    header = struct.pack("!HHHHHH", qid, base_flags | (rcode & 0xF), 1,
                         ancount, 0, 0)
    return header + question_bytes + answers


def _dns_listener(listener_name, bind_addr, zone, stop_event):
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        sock.bind(bind_addr)
    except OSError as exc:
        print("[dns] failed to bind %s %s: %s" % (listener_name, bind_addr, exc),
              flush=True)
        raise
    sock.settimeout(0.5)
    print("[dns] %s listening on %s:%d" % (listener_name, bind_addr[0],
                                           bind_addr[1]), flush=True)
    try:
        while not stop_event.is_set():
            try:
                data, client = sock.recvfrom(4096)
            except socket.timeout:
                continue
            except OSError:
                if stop_event.is_set():
                    break
                continue
            client_ip = client[0]
            try:
                qid, flags, qbytes, lname, qtype, qclass = _dns_respond(data)
            except Exception:
                continue
            _append_jsonl("dns", {
                "ts": round(time.time(), 3),
                "listener": listener_name,
                "name": lname,
                "qtype": _qtype_name(qtype),
                "client": client_ip,
            })
            try:
                reply = _build_dns_response(qid, flags, qbytes, lname, qtype,
                                            qclass, zone)
                sock.sendto(reply, client)
            except Exception:
                continue
    finally:
        sock.close()


# --------------------------------------------------------------------------- #
# Sentinels
# --------------------------------------------------------------------------- #

JS_PROBE = r"""
(function () {
  try {
    function desc(name) {
      try {
        var d = Object.getOwnPropertyDescriptor(globalThis, name);
        if (!d) { return null; }
        var valueType;
        try { valueType = typeof globalThis[name]; } catch (e) { valueType = 'error'; }
        return { valueType: valueType, writable: !!d.writable,
                 configurable: !!d.configurable, enumerable: !!d.enumerable };
      } catch (e) { return 'error:' + String(e); }
    }
    var obj = {
      rtc: typeof RTCPeerConnection,
      wrtc: typeof webkitRTCPeerConnection,
      dc: typeof RTCDataChannel,
      wt: typeof WebTransport,
      fetch: typeof fetch,
      xhr: typeof XMLHttpRequest,
      ws: typeof WebSocket,
      rtcDesc: desc('RTCPeerConnection'),
      wtDesc: desc('WebTransport'),
      dcDesc: desc('RTCDataChannel'),
      wrtcDesc: desc('webkitRTCPeerConnection')
    };
    var params = new URLSearchParams(location.search);
    var cid = params.get('cid') || '';
    var url = location.pathname + '-result?cid=' + encodeURIComponent(cid) +
      '&data=' + encodeURIComponent(JSON.stringify(obj));
    fetch(url).catch(function () {});
  } catch (e) { /* never throw */ }
})();
"""


def _html_escape(text):
    return (text.replace("&", "&amp;").replace("<", "&lt;")
            .replace(">", "&gt;").replace('"', "&quot;"))


class SentinelHandler(BaseHTTPRequestHandler):
    server_version = "vpn-e2e-sentinel"
    protocol_version = "HTTP/1.0"

    server_kind = "tunnel-http"

    def log_message(self, fmt, *args):  # silence default stderr access logs
        pass

    def _handle(self):
        parsed = urlsplit(self.path)
        path = parsed.path or "/"
        query = parsed.query
        host = self.headers.get("Host", "")
        remote = self.client_address[0]
        method = self.command or "GET"

        length = 0
        try:
            length = int(self.headers.get("Content-Length", "0") or "0")
        except ValueError:
            length = 0
        raw_body = b""
        if method in ("POST", "PUT", "PATCH") and length > 0:
            try:
                raw_body = self.rfile.read(min(length, 1024 * 1024))
            except Exception:
                raw_body = b""
        body_text = raw_body[:MAX_ECHO_BODY].decode("utf-8", "replace")

        delay_ms = 0
        js_enabled = False
        try:
            qs = parse_qs(query, keep_blank_values=True)
            if "delay_ms" in qs:
                try:
                    delay_ms = int(qs["delay_ms"][0])
                except (ValueError, IndexError):
                    delay_ms = 0
            js_enabled = qs.get("js", [""])[0] == "1"
        except Exception:
            pass
        delay_ms = max(0, min(SENTINEL_DELAY_MAX_MS, delay_ms))

        record = {
            "ts": round(time.time(), 3),
            "server": self.server_kind,
            "method": method,
            "host": host,
            "path": path,
            "query": query,
            "remote": remote,
            "status": 200,
        }
        if method == "POST":
            record["body"] = body_text
        try:
            _append_jsonl("sentinel", record)
        except Exception:
            pass

        if delay_ms > 0:
            time.sleep(delay_ms / 1000.0)

        lines = [
            "server=" + self.server_kind,
            "remote=" + remote,
            "host=" + host,
            "path=" + path,
            "query=" + query,
        ]
        parts = [
            "<!doctype html>",
            '<html><head><meta charset="utf-8"><title>vpn-e2e sentinel</title></head><body>',
            '<pre id="sentinel-info">' + _html_escape("\n".join(lines)) + "</pre>",
        ]
        if method == "POST":
            parts.append('<pre id="sentinel-body">' + _html_escape(body_text) + "</pre>")
        if js_enabled:
            parts.append("<script>" + JS_PROBE + "</script>")
        parts.append("</body></html>")
        payload = ("\n".join(parts) + "\n").encode("utf-8")

        try:
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(payload)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            if method != "HEAD":
                self.wfile.write(payload)
        except Exception:
            pass

    do_GET = do_POST = do_PUT = do_HEAD = do_OPTIONS = do_PATCH = _handle


def _make_sentinel_handler(kind):
    return type("SentinelHandler_" + kind.replace("-", "_"), (SentinelHandler,),
                {"server_kind": kind})


class ControlHandler(BaseHTTPRequestHandler):
    server_version = "vpn-e2e-control"
    protocol_version = "HTTP/1.0"

    def log_message(self, fmt, *args):
        pass

    def _send_text(self, status, text):
        payload = text.encode("utf-8")
        try:
            self.send_response(status)
            self.send_header("Content-Type", "text/plain; charset=utf-8")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)
        except Exception:
            pass

    def do_GET(self):
        path = urlsplit(self.path).path
        if path == "/health":
            self._send_text(200, "ok\n")
            return
        if path == "/wg":
            chunks = []
            rc_all = 0
            for args in (("latest-handshakes",), ("dump",)):
                try:
                    proc = subprocess.run(
                        ["wg", "show", "wg0", *args],
                        capture_output=True, text=True, timeout=5)
                    chunks.append("$ wg show wg0 %s\n" % " ".join(args))
                    chunks.append(proc.stdout)
                    if proc.returncode != 0:
                        rc_all = rc_all or proc.returncode
                        chunks.append("exit_code=%d\nstderr=%s\n"
                                      % (proc.returncode, proc.stderr))
                except Exception as exc:
                    rc_all = rc_all or 1
                    chunks.append("error running wg show wg0 %s: %s\n"
                                  % (" ".join(args), exc))
            self._send_text(200 if rc_all == 0 else 500, "".join(chunks))
            return
        self._send_text(404, "not found\n")


class LabHTTPServer(ThreadingHTTPServer):
    allow_reuse_address = True
    daemon_threads = True

    def handle_error(self, request, client_address):
        # Client disconnects / TLS handshake failures are expected noise; never
        # dump tracebacks to the container log.
        pass


def _start_http(port, handler, use_tls=False):
    httpd = LabHTTPServer(("0.0.0.0", port), handler)
    if use_tls:
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.load_cert_chain(os.path.join(CERT_DIR, "server.crt"),
                            os.path.join(CERT_DIR, "server.key"))
        httpd.socket = ctx.wrap_socket(httpd.socket, server_side=True)
    t = threading.Thread(target=httpd.serve_forever, kwargs={"poll_interval": 0.2},
                         daemon=True)
    t.start()
    print("[http] listening on 0.0.0.0:%d%s" % (port, " (tls)" if use_tls else ""),
          flush=True)
    return httpd


def main():
    os.umask(0o022)
    stop_event = threading.Event()
    servers = []
    try:
        servers.append(_start_http(80, _make_sentinel_handler("tunnel-http")))
        servers.append(_start_http(443, _make_sentinel_handler("tunnel-https"),
                                   use_tls=True))
        servers.append(_start_http(8080, _make_sentinel_handler("direct-http")))
        servers.append(_start_http(8090, ControlHandler))

        dns_threads = []
        for name, addr, zone in (("system", SYSTEM_DNS_BIND, SYSTEM_ZONE),
                                 ("tunnel", TUNNEL_DNS_BIND, TUNNEL_ZONE)):
            t = threading.Thread(target=_dns_listener,
                                 args=(name, addr, zone, stop_event),
                                 daemon=True)
            t.start()
            dns_threads.append(t)
    except Exception as exc:
        print("[server] startup failed: %s" % exc, flush=True)
        return 1

    def _handle_signal(signum, _frame):
        print("[server] received signal %d, shutting down" % signum, flush=True)
        stop_event.set()

    signal.signal(signal.SIGTERM, _handle_signal)
    signal.signal(signal.SIGINT, _handle_signal)

    while not stop_event.is_set():
        stop_event.wait(0.5)

    stop_event.set()
    for httpd in servers:
        try:
            httpd.shutdown()
            httpd.server_close()
        except Exception:
            pass
    print("[server] stopped", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
