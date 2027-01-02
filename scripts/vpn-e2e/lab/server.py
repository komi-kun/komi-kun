#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""In-container server for the komi-kun VPN E2E lab (Python 3 stdlib only).

Runs five HTTP servers plus two UDP DNS listeners, optional in-tunnel DoH and
an underlay-independent app-DoH endpoint:
  * tunnel-http  $VPN_E2E_TUNNEL_BIND_IP:$VPN_E2E_HTTP_PORT    (through the tunnel)
  * tunnel-https $VPN_E2E_TUNNEL_BIND_IP:$VPN_E2E_HTTPS_PORT   (TLS with /certs/server.crt + /certs/server.key)
  * direct-http  $VPN_E2E_DIRECT_BIND_IP:$VPN_E2E_HTTP_PORT    (direct-path sentinel, leak trap)
  * direct-https $VPN_E2E_DIRECT_BIND_IP:$VPN_E2E_HTTPS_PORT   (TLS direct-path sentinel, leak trap)
  * control      0.0.0.0:$VPN_E2E_CONTROL_PORT                 (/health, /wg)
  * system DNS   $VPN_E2E_SYSTEM_DNS_IP:53/udp  (emulator slirp DNS; the per-run
                 container IP is passed by lab.sh via -e VPN_E2E_SYSTEM_DNS_IP)
  * tunnel DNS   10.88.0.53:53/udp    (tunnel-side DNS)
  * DoH          $VPN_E2E_DOH_BIND_IPS:443/tcp (TLS, application/dns-message) —
                 the lab binds a chosen app DoH provider's literal bootstrap IPs
                 on lo (entrypoint.sh), answers A for `appdoh.test` with the tunnel
                 sentinel IP and AAAA NODATA, and logs every TLS connection
                 (`doh_conns.jsonl`: remote, tls ok/error type only — never certs or
                 keys) and every query (`doh.jsonl`: name/qtype/method/remote)

The tunnel and direct sentinels share the SAME numeric HTTP port (and the same
numeric HTTPS port) on different bind addresses: the tunnel address 10.88.0.81
(tunnel zone) and the container bridge address published on host 127.0.0.1
(system zone -> emulator 10.0.2.2). A request that leaks from one route to the
other therefore reaches the OTHER sentinel on the same port and is recorded as
a crossed `/tt/` or `/dt/` path.

Sentinels append one JSON line per request to /logs/sentinel.jsonl; DNS appends
one JSON line per query to /logs/dns.jsonl.
"""

import base64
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

# Same numeric port for the tunnel and direct sentinels on each protocol; only
# the bind address differs (tunnel 10.88.0.81 vs the container bridge address
# published on host 127.0.0.1 -> emulator 10.0.2.2). Picked per run by lab.sh.
HTTP_PORT = int(os.environ.get("VPN_E2E_HTTP_PORT", "18080"))
HTTPS_PORT = int(os.environ.get("VPN_E2E_HTTPS_PORT", "18443"))
CONTROL_PORT = int(os.environ.get("VPN_E2E_CONTROL_PORT", "8090"))
TUNNEL_BIND_IP = os.environ.get("VPN_E2E_TUNNEL_BIND_IP", "10.88.0.81")
DIRECT_BIND_IP = os.environ.get("VPN_E2E_DIRECT_BIND_IP", "127.0.0.1")

# In-tunnel app-DoH endpoint: the literal bootstrap IPs of the chosen app DoH provider
# (lab.sh passes them; entrypoint.sh assigns each as /32 on lo inside the container, so a
# tunnel-routed DoH dial to a bootstrap IP lands here). Empty disables the listener.
DOH_BIND_IPS = [ip for ip in os.environ.get("VPN_E2E_DOH_BIND_IPS", "").split() if ip]
DOH_PORT = int(os.environ.get("VPN_E2E_DOH_PORT", "443"))
DOH_TEST_HOST = os.environ.get("VPN_E2E_DOH_TEST_HOST", "appdoh.test")
# Only the DoH test name is answered; anything else is NXDOMAIN (a leak via system DNS
# would never resolve because appdoh.test is deliberately absent from SYSTEM_ZONE).
DOH_ZONE = {DOH_TEST_HOST: TUNNEL_BIND_IP}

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
# Tunnel zone: resolves to the tunnel-side HTTP/HTTPS sentinel. `direct.test`
# is mapped here on purpose: a direct-designated path that is misrouted through
# the tunnel hits the tunnel sentinel and its `/dt/` path trips the host check.
TUNNEL_ZONE = {
    "tunnel.test": "10.88.0.81",
    "webview.test": "10.88.0.81",
    "sw.test": "10.88.0.81",
    "direct.test": "10.88.0.81",
}

MAX_ECHO_BODY = 2048
SENTINEL_DELAY_MAX_MS = 10000

_sentinel_lock = threading.Lock()
_dns_lock = threading.Lock()
_doh_lock = threading.Lock()
_doh_conn_lock = threading.Lock()
_log_files = {}

_LOG_NAMES = {
    "sentinel": "sentinel.jsonl",
    "dns": "dns.jsonl",
    "doh": "doh.jsonl",
    "doh_conn": "doh_conns.jsonl",
}
_LOG_LOCKS = {
    "sentinel": _sentinel_lock,
    "dns": _dns_lock,
    "doh": _doh_lock,
    "doh_conn": _doh_conn_lock,
}


def _open_log(name):
    path = os.path.join(LOG_DIR, name)
    os.makedirs(LOG_DIR, exist_ok=True)
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o644)
    return os.fdopen(fd, "a", encoding="utf-8")


def _append_jsonl(kind, record):
    lock = _LOG_LOCKS.get(kind, _sentinel_lock)
    with lock:
        fh = _log_files.get(kind)
        if fh is None:
            fh = _open_log(_LOG_NAMES.get(kind, kind + ".jsonl"))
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
# In-tunnel DoH endpoint (application/dns-message over TLS)
# --------------------------------------------------------------------------- #


def _doh_log_conn(event, remote, **extra):
    record = {
        "ts": round(time.time(), 3),
        "kind": "doh_conn",
        "event": event,
        "remote": remote,
    }
    record.update(extra)
    try:
        _append_jsonl("doh_conn", record)
    except Exception:
        pass


def _doh_parse_query(method, target, body):
    """Returns the raw DNS wire query bytes from a GET ?dns= or a POST body."""
    if method == "POST":
        return body
    if method == "GET":
        parsed = urlsplit(target)
        values = parse_qs(parsed.query, keep_blank_values=True).get("dns", [])
        if not values:
            raise ValueError("missing dns query parameter")
        token = values[0].replace("-", "+").replace("_", "/")
        token += "=" * (-len(token) % 4)
        return base64.b64decode(token)
    raise ValueError("unsupported method")


def _doh_http_response(status_line, content_type, body):
    head = (
        "HTTP/1.1 %s\r\nContent-Type: %s\r\nContent-Length: %d\r\n"
        "Cache-Control: no-store\r\nConnection: close\r\n\r\n"
        % (status_line, content_type, len(body))
    )
    return head.encode("ascii") + body


def _doh_handle_request(method, target, body, remote):
    try:
        query = _doh_parse_query(method, target, body)
        qid, flags, qbytes, lname, qtype, qclass = _dns_respond(query)
    except Exception as exc:  # noqa: BLE001 - malformed request, reply 400
        return _doh_http_response(
            "400 Bad Request", "text/plain; charset=utf-8",
            ("bad dns query: %s\n" % exc.__class__.__name__).encode("utf-8"),
        )
    try:
        _append_jsonl("doh", {
            "ts": round(time.time(), 3),
            "kind": "doh",
            "method": method,
            "name": lname,
            "qtype": _qtype_name(qtype),
            "remote": remote,
        })
    except Exception:
        pass
    reply = _build_dns_response(qid, flags, qbytes, lname, qtype, qclass, DOH_ZONE)
    return _doh_http_response("200 OK", "application/dns-message", reply)


def _doh_handle_conn(conn, addr, ctx, bind_ip, bind_port):
    remote = addr[0]
    _doh_log_conn("accept", remote, bind=bind_ip, port=bind_port)
    tls = None
    try:
        conn.settimeout(10.0)
        try:
            tls = ctx.wrap_socket(conn, server_side=True)
        except ssl.SSLError as exc:
            # Error class only: the message can echo names/cert details; never log it.
            _doh_log_conn("tls_error", remote, error=exc.__class__.__name__)
            return
        except OSError as exc:
            _doh_log_conn("tls_error", remote, error=exc.__class__.__name__)
            return
        _doh_log_conn("tls_ok", remote)
        try:
            tls.settimeout(10.0)
            stream = tls.makefile("rwb")
            request_line = stream.readline(8192)
            if not request_line:
                return
            parts = request_line.decode("ascii", "replace").strip().split(" ")
            method = parts[0] if parts else ""
            target = parts[1] if len(parts) > 1 else "/"
            length = 0
            while True:
                line = stream.readline(8192)
                if not line or line in (b"\r\n", b"\n"):
                    break
                text = line.decode("latin-1", "replace")
                if ":" in text:
                    key, _, value = text.partition(":")
                    if key.strip().lower() == "content-length":
                        try:
                            length = int(value.strip())
                        except ValueError:
                            length = 0
            body = b""
            if length > 0:
                body = stream.read(min(length, 65536))
            response = _doh_handle_request(method, target, body, remote)
            stream.write(response)
            stream.flush()
            try:
                stream.close()
            except Exception:
                pass
        except Exception as exc:  # noqa: BLE001 - one bad exchange never kills the listener
            _doh_log_conn("request_error", remote, error=exc.__class__.__name__)
    finally:
        try:
            if tls is not None:
                tls.close()
            else:
                conn.close()
        except Exception:
            pass


def _doh_listener(bind_ip, port, stop_event):
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        sock.bind((bind_ip, port))
        sock.listen(32)
    except OSError as exc:
        print("[doh] failed to bind %s:%d: %s" % (bind_ip, port, exc), flush=True)
        sock.close()
        raise
    sock.settimeout(0.5)
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.load_cert_chain(os.path.join(CERT_DIR, "server.crt"),
                        os.path.join(CERT_DIR, "server.key"))
    print("[doh] listening on %s:%d (tls, zone=%s)"
          % (bind_ip, port, DOH_ZONE), flush=True)
    try:
        while not stop_event.is_set():
            try:
                conn, addr = sock.accept()
            except socket.timeout:
                continue
            except OSError:
                if stop_event.is_set():
                    break
                continue
            t = threading.Thread(target=_doh_handle_conn,
                                 args=(conn, addr, ctx, bind_ip, port),
                                 daemon=True)
            t.start()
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


# Request headers that must never be forwarded to an origin. `Connection` itself is deliberately
# NOT listed: the loopback relay forces `Connection: close` on every upstream plain request (and
# `Connection: Upgrade` only on an actual tunnel upgrade), so seeing `Connection` would not prove
# a leak. `Upgrade` is only legitimate when the request also declares `Connection: Upgrade`
# (a real protocol upgrade); in that case it is dropped from the leak set below. The framing
# sentinels never answer 101, so no expected-upgrade path reaches them with `Upgrade` present
# outside such a request.
HOP_BY_HOP_HEADERS = (
    "proxy-authorization",
    "proxy-connection",
    "proxy-authenticate",
    "keep-alive",
    "te",
    "trailer",
    "transfer-encoding",
    "upgrade",
)


def _header_metadata(headers):
    """Header-name metadata only: booleans/names, NEVER any header value."""
    names = {str(k).lower() for k in headers.keys()}
    connection_tokens = set()
    for key in headers.keys():
        if str(key).lower() == "connection":
            value = headers.get(key) or ""
            connection_tokens.update(
                token.strip().lower() for token in str(value).split(",") if token.strip()
            )
    hop = {n for n in names if n in HOP_BY_HOP_HEADERS}
    if "upgrade" in connection_tokens:
        hop.discard("upgrade")
    return {
        "proxy_authorization_present": "proxy-authorization" in names,
        "proxy_connection_present": "proxy-connection" in names,
        "hop_by_hop_present": sorted(hop),
    }


# Probe script for cross-origin/sandboxed/srcdoc frame tests: reports the same shape as
# MITIGATION_PROBE_JS to the parent frame via postMessage (works cross-origin and for an
# opaque sandboxed origin) instead of fetching a URL.
FRAME_PROBE_JS = r"""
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
      RTCPeerConnection: {
        type: typeof RTCPeerConnection,
        own: Object.prototype.hasOwnProperty.call(globalThis, 'RTCPeerConnection'),
        writable: (desc('RTCPeerConnection') || {}).writable,
        configurable: (desc('RTCPeerConnection') || {}).configurable,
        enumerable: (desc('RTCPeerConnection') || {}).enumerable
      },
      webkitRTCPeerConnection: {
        type: typeof webkitRTCPeerConnection,
        own: Object.prototype.hasOwnProperty.call(globalThis, 'webkitRTCPeerConnection'),
        writable: (desc('webkitRTCPeerConnection') || {}).writable,
        configurable: (desc('webkitRTCPeerConnection') || {}).configurable,
        enumerable: (desc('webkitRTCPeerConnection') || {}).enumerable
      },
      RTCDataChannel: {
        type: typeof RTCDataChannel,
        own: Object.prototype.hasOwnProperty.call(globalThis, 'RTCDataChannel'),
        writable: (desc('RTCDataChannel') || {}).writable,
        configurable: (desc('RTCDataChannel') || {}).configurable,
        enumerable: (desc('RTCDataChannel') || {}).enumerable
      },
      WebTransport: {
        type: typeof WebTransport,
        own: Object.prototype.hasOwnProperty.call(globalThis, 'WebTransport'),
        writable: (desc('WebTransport') || {}).writable,
        configurable: (desc('WebTransport') || {}).configurable,
        enumerable: (desc('WebTransport') || {}).enumerable
      },
      fetch: typeof fetch,
      XMLHttpRequest: typeof XMLHttpRequest,
      WebSocket: typeof WebSocket,
      href: String(location.href)
    };
    parent.postMessage({ e2eFrameProbe: CID, result: obj }, '*');
  } catch (e) { /* never throw */ }
})();
"""


def _frame_child_html(cid):
    javascript = FRAME_PROBE_JS.replace("CID", json.dumps(cid))
    return (
        "<!doctype html><html><head><meta charset='utf-8'>"
        "<title>vpn-e2e frame probe</title></head><body>"
        "<pre id='frame-child'>frame-" + _html_escape(cid) + "</pre>"
        "<script>" + javascript + "</script></body></html>"
    )


def _frames_parent_html():
    child_srcdoc = _frame_child_html("srcdoc")
    return (
        "<!doctype html><html><head><meta charset='utf-8'>"
        "<title>vpn-e2e mitigation frames</title>"
        "<script>window.__e2eFrameResults = {};"
        "window.addEventListener('message', function (ev) {"
        "  try {"
        "    if (ev.data && ev.data.e2eFrameProbe && ev.data.result) {"
        "      window.__e2eFrameResults[ev.data.e2eFrameProbe] = ev.data.result;"
        "    }"
        "  } catch (e) {}"
        "});</script></head><body>"
        "<pre id='frames-page'>mitigation-frames</pre>"
        "<iframe id='cross-origin-frame' width='200' height='80'"
        " src='https://webview.test:" + str(HTTPS_PORT) +
        "/tt/frames-child?cid=cross-origin'></iframe>"
        "<iframe id='sandboxed-frame' width='200' height='80' sandbox='allow-scripts'"
        " src='/tt/frames-child?cid=sandboxed'></iframe>"
        "<iframe id='srcdoc-frame' width='200' height='80'"
        ' srcdoc="' + _html_escape(child_srcdoc) + '"></iframe>'
        "</body></html>"
    )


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
        record.update(_header_metadata(self.headers))
        if method == "POST":
            record["body"] = body_text
        try:
            _append_jsonl("sentinel", record)
        except Exception:
            pass

        if delay_ms > 0:
            time.sleep(delay_ms / 1000.0)

        if path == "/tt/frames-page":
            payload = _frames_parent_html().encode("utf-8")
        elif path == "/tt/frames-child":
            cid = ""
            try:
                cid = parse_qs(query, keep_blank_values=True).get("cid", [""])[0]
            except Exception:
                cid = ""
            payload = _frame_child_html(cid).encode("utf-8")
        else:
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


def _start_http(bind_ip, port, handler, use_tls=False):
    httpd = LabHTTPServer((bind_ip, port), handler)
    if use_tls:
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.load_cert_chain(os.path.join(CERT_DIR, "server.crt"),
                            os.path.join(CERT_DIR, "server.key"))
        httpd.socket = ctx.wrap_socket(httpd.socket, server_side=True)
    t = threading.Thread(target=httpd.serve_forever, kwargs={"poll_interval": 0.2},
                         daemon=True)
    t.start()
    print("[http] listening on %s:%d%s" % (bind_ip, port, " (tls)" if use_tls else ""),
          flush=True)
    return httpd


def main():
    os.umask(0o022)
    stop_event = threading.Event()
    servers = []
    try:
        servers.append(_start_http(TUNNEL_BIND_IP, HTTP_PORT,
                                   _make_sentinel_handler("tunnel-http")))
        servers.append(_start_http(TUNNEL_BIND_IP, HTTPS_PORT,
                                   _make_sentinel_handler("tunnel-https"),
                                   use_tls=True))
        servers.append(_start_http(DIRECT_BIND_IP, HTTP_PORT,
                                   _make_sentinel_handler("direct-http")))
        servers.append(_start_http(DIRECT_BIND_IP, HTTPS_PORT,
                                   _make_sentinel_handler("direct-https"),
                                   use_tls=True))
        servers.append(_start_http("0.0.0.0", CONTROL_PORT, ControlHandler))

        dns_threads = []
        for name, addr, zone in (("system", SYSTEM_DNS_BIND, SYSTEM_ZONE),
                                 ("tunnel", TUNNEL_DNS_BIND, TUNNEL_ZONE)):
            t = threading.Thread(target=_dns_listener,
                                 args=(name, addr, zone, stop_event),
                                 daemon=True)
            t.start()
            dns_threads.append(t)

        for doh_ip in DOH_BIND_IPS:
            t = threading.Thread(target=_doh_listener,
                                 args=(doh_ip, DOH_PORT, stop_event),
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
