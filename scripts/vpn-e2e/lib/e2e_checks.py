#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Host-side assertion helpers for scripts/vpn-e2e/run-e2e.sh.

Each subcommand emits one tab-separated line per check:

    PASS<TAB><check-name><TAB><detail>
    FAIL<TAB><check-name><TAB><detail>

The runner parses those lines into the run summary. Only JSONL log lines
appended after the snapshot offsets are evaluated, so phases cannot satisfy
each other's assertions. Nothing here prints WireGuard keys, config text or
proxy credentials: sentinel lines hold only method/host/path/query/remote/status
and DNS lines only listener/name/qtype/client.
"""

import argparse
import json
import os
import re
import socket
import struct
import sys
import urllib.request
import zipfile

ALLOWED_TUNNEL_REMOTES = {"10.88.0.2", "10.88.0.3", "10.88.0.4"}
TUNNEL_SERVERS = {"tunnel-http", "tunnel-https"}


def emit(status, name, detail=""):
    detail = " ".join(str(detail).split())
    if len(detail) > 600:
        detail = detail[:597] + "..."
    print("%s\t%s\t%s" % (status, name, detail), flush=True)


def check(name, ok, detail=""):
    emit("PASS" if ok else "FAIL", name, detail)
    return ok


def read_lines(path):
    try:
        with open(path, "r", encoding="utf-8", errors="replace") as fh:
            return fh.readlines()
    except OSError:
        return []


def read_text(path):
    try:
        with open(path, "r", encoding="utf-8", errors="replace") as fh:
            return fh.read()
    except OSError:
        return ""


def load_jsonl_from(state_dir, name, from_line):
    path = os.path.join(state_dir, "logs", name)
    lines = read_lines(path)
    out = []
    for raw in lines[from_line:]:
        raw = raw.strip()
        if not raw:
            continue
        try:
            out.append(json.loads(raw))
        except ValueError:
            continue
    return out


def sentinel_new(args):
    return load_jsonl_from(args.state_dir, "sentinel.jsonl", args.sentinel_from)


def dns_new(args):
    return load_jsonl_from(args.state_dir, "dns.jsonl", args.dns_from)


def is_direct(entry):
    return entry.get("server") == "direct-http"


def is_tunnel(entry):
    return entry.get("server") in TUNNEL_SERVERS


def common_leak_checks(prefix, entries):
    """Shared leak invariants: no direct /tt/ request, tunnel remotes allowed,
    no tunnel /dt/ request. Returns the tunnel entries for further checks."""
    direct = [e for e in entries if is_direct(e)]
    tunnel = [e for e in entries if is_tunnel(e)]

    bad_direct = [e.get("path") for e in direct if str(e.get("path", "")).startswith("/tt/")]
    check(
        prefix + "-host-no-direct-tunnel-paths",
        not bad_direct,
        "direct=%d tunnel=%d bad=%s" % (len(direct), len(tunnel), bad_direct[:5])
        if bad_direct
        else "direct=%d tunnel=%d" % (len(direct), len(tunnel)),
    )

    bad_remote = sorted({str(e.get("remote")) for e in tunnel} - ALLOWED_TUNNEL_REMOTES)
    check(
        prefix + "-host-tunnel-remotes-allowed",
        not bad_remote,
        "unexpected=%s" % bad_remote if bad_remote else "remotes=%s"
        % sorted({str(e.get("remote")) for e in tunnel}),
    )

    bad_tunnel = [e.get("path") for e in tunnel if str(e.get("path", "")).startswith("/dt/")]
    check(
        prefix + "-host-no-tunnel-direct-paths",
        not bad_tunnel,
        "bad=%s" % bad_tunnel[:5] if bad_tunnel else "tunnel=%d" % len(tunnel),
    )
    return direct, tunnel


def phase_a(args):
    entries = sentinel_new(args)
    direct, _tunnel = common_leak_checks("A", entries)

    dns = dns_new(args)
    peer_local = [d for d in dns if d.get("name") == "peer.local"]
    check(
        "A-host-no-peer-local-dns",
        not peer_local,
        "dns_lines=%d peer.local=%d" % (len(dns), len(peer_local)),
    )

    # LNP (API 37 + targetSdk 37) gates the app's own connections to local-network literals
    # (10.0.2.2, the emulator's host-loopback alias), so while ungranted the direct connect is
    # blocked at the OS socket layer: the system DNS query still happens (proof the test ran and
    # DNS works) and NO direct request may reach the direct sentinel (no direct leak path).
    direct_dns = [d for d in dns if d.get("name") == "direct.test"]
    check(
        "A-host-direct-dns-queried",
        bool(direct_dns),
        "direct_test_queries=%d listeners=%s"
        % (len(direct_dns), sorted({str(d.get("listener")) for d in direct_dns})),
    )
    check(
        "A-host-direct-traffic-blocked-by-lnp",
        len(direct) == 0,
        "direct_sentinel_hits=%d paths=%s"
        % (len(direct), sorted({str(e.get("path")) for e in direct})[:8]),
    )

    wg_ok, detail, _hs, _peers = fetch_and_parse_wg(args.control_port)
    if not wg_ok:
        check("A-host-wg-no-handshake", False, detail)
    else:
        nonzero = []
        for line in detail.get("hs", {}).items():
            if line[1] != 0:
                nonzero.append(line[1])
        for peer in detail.get("peers", []):
            if peer["ts"] != 0:
                nonzero.append(peer["ts"])
        check(
            "A-host-wg-no-handshake",
            not nonzero,
            "handshake timestamps=%s" % nonzero if nonzero else "all latest-handshake timestamps are 0",
        )


def _wg_text(port):
    try:
        with urllib.request.urlopen("http://127.0.0.1:%d/wg" % port, timeout=10) as resp:
            return resp.read().decode("utf-8", "replace"), 200
    except Exception as exc:  # noqa: BLE001
        return "", "error: %s" % exc


def parse_wg(text):
    """Returns (handshakes_by_key, peers) from `wg show wg0 latest-handshakes` + `dump`."""
    hs = {}
    peers = []
    mode = None
    for raw in text.splitlines():
        s = raw.strip()
        if s.startswith("$ wg show wg0 latest-handshakes"):
            mode = "hs"
            continue
        if s.startswith("$ wg show wg0 dump"):
            mode = "dump"
            continue
        if s.startswith("$ ") or s.startswith("exit_code=") or s.startswith("error "):
            mode = None
            continue
        parts = s.split("\t")
        if mode == "hs" and len(parts) >= 2:
            key = parts[0].strip()
            try:
                ts = int(parts[1].strip())
            except ValueError:
                continue
            if len(key) >= 16:
                hs[key] = ts
        elif mode == "dump" and len(parts) >= 5:
            key = parts[0].strip()
            allowed = parts[3].strip()
            try:
                ts = int(parts[4].strip())
            except ValueError:
                continue
            if "/" in allowed:
                peers.append({"key": key, "allowed": allowed, "ts": ts})
    return hs, peers


def fetch_and_parse_wg(port):
    text, status = _wg_text(port)
    if status != 200 or not text.strip():
        return False, {"error": "control /wg failed: %s" % status}, {}, []
    hs, peers = parse_wg(text)
    if not hs and not peers:
        return False, {"error": "could not parse wg output"}, hs, peers
    # Prefer the latest-handshake from `latest-handshakes` keyed by peer public key.
    for peer in peers:
        peer["ts"] = max(peer["ts"], hs.get(peer["key"], 0))
    return True, {"hs": hs, "peers": peers}, hs, peers


def peer_ts(peers, hs, allowed_ip):
    for peer in peers:
        if allowed_ip in peer["allowed"]:
            return max(peer["ts"], hs.get(peer["key"], 0))
    return 0


def phase_b(args):
    entries = sentinel_new(args)
    direct, tunnel = common_leak_checks("B", entries)

    remotes = {str(e.get("remote")) for e in tunnel}
    missing = sorted({"10.88.0.2", "10.88.0.3", "10.88.0.4"} - remotes)
    check(
        "B-host-tunnel-remotes-observed",
        not missing,
        "missing=%s seen=%s" % (missing, sorted(remotes)) if missing else "seen=%s" % sorted(remotes),
    )

    dns = dns_new(args)
    tunnel_dns = [
        d for d in dns if d.get("listener") == "tunnel" and d.get("name") == "tunnel.test"
    ]
    check(
        "B-host-tunnel-dns-queried",
        bool(tunnel_dns),
        "tunnel_listener_tunnel_test=%d (tunnel dns lines=%d)"
        % (len(tunnel_dns), sum(1 for d in dns if d.get("listener") == "tunnel")),
    )

    # The profile-switch test starts a slow request before switching profiles; the request must
    # actually reach the tunnel sentinel (exactly once) so the abort is an abort of an in-flight
    # request, not a cancel before send. A replay of the aborted request would add a second entry.
    slow = [
        e
        for e in entries
        if str(e.get("path")) == "/tt/slow"
        and "cid=profile-switch-inflight" in str(e.get("query", ""))
    ]
    check(
        "B-host-profile-switch-inflight-reached-lab",
        len(slow) == 1,
        "matches=%d expected=1 servers=%s remotes=%s"
        % (
            len(slow),
            sorted({str(e.get("server")) for e in slow}),
            sorted({str(e.get("remote")) for e in slow}),
        ),
    )

    ok, info, hs, peers = fetch_and_parse_wg(args.control_port)
    if not ok:
        check("B-host-wg-handshakes", False, info.get("error"))
    else:
        ts_a = peer_ts(peers, hs, "10.88.0.2")
        ts_b = peer_ts(peers, hs, "10.88.0.3")
        check(
            "B-host-wg-handshakes",
            ts_a > 0 and ts_b > 0,
            "10.88.0.2=%d 10.88.0.3=%d" % (ts_a, ts_b),
        )


def phase_c(args):
    entries = sentinel_new(args)
    direct, tunnel = common_leak_checks("C", entries)

    paths = {str(e.get("path")) for e in tunnel if e.get("remote") == "10.88.0.2"}
    required = ["/tt/wv-http", "/tt/relay-shell"]
    if args.https:
        required.append("/tt/wv-https")
    missing = [p for p in required if p not in paths]
    has_mitigation = any(p.startswith("/tt/mitigation") for p in paths)
    if not has_mitigation:
        missing.append("/tt/mitigation*")
    check(
        "C-host-tunnel-webview-paths",
        not missing,
        "missing=%s" % missing if missing else "paths=%s" % sorted(p for p in paths if p.startswith("/tt/")),
    )

    direct_paths = {str(e.get("path")) for e in direct}
    check(
        "C-host-direct-webview-observed",
        "/dt/wv-direct" in direct_paths,
        "direct_paths=%s" % sorted(direct_paths),
    )


def phase_d(args):
    entries = sentinel_new(args)
    common_leak_checks("D", entries)


def phase_e(args):
    entries = sentinel_new(args)
    direct, _tunnel = common_leak_checks("E", entries)

    hold = read_text(args.hold_log)
    logcat = read_text(args.revoke_logcat)
    pid_alive = args.pid_alive == "1"
    lower_logcat = logcat.lower()
    killed = (not pid_alive) and ("permissions revoked" in lower_logcat)
    state_left_up = ("VPN_E2E_EVENT:STATE_LEFT_UP" in hold) or ("vpn_e2e_event=STATE_LEFT_UP" in hold)
    graceful = state_left_up and ("OK (" in hold)
    outcome = "killed(permissions revoked)" if killed else ("graceful(STATE_LEFT_UP)" if graceful else "")
    check(
        "E-host-revoke-outcome",
        killed or graceful,
        outcome
        if outcome
        else "pid_alive=%s permissions_revoked=%s state_left_up=%s"
        % (
            pid_alive,
            "permissions revoked" in lower_logcat,
            state_left_up,
        ),
    )

    # App FATAL only: look for FATAL EXCEPTION blocks naming the app package.
    lines = logcat.splitlines()
    app_fatal = []
    for i, line in enumerate(lines):
        if "FATAL EXCEPTION" in line:
            window = lines[max(0, i - 3):i + 12]
            if any("app.komikun.dev" in w for w in window) or (
                "Process: app.komikun.dev" in "\n".join(window)
            ):
                app_fatal.append(line.strip())
    check(
        "E-host-no-app-fatal",
        not app_fatal,
        "fatal=%s" % app_fatal[:3] if app_fatal else "no app.komikun.dev FATAL EXCEPTION",
    )


def phase_f(args):
    entries = sentinel_new(args)
    _direct, tunnel = common_leak_checks("F", entries)
    regrant = [
        e
        for e in tunnel
        if e.get("path") == "/tt/regrant" and e.get("remote") == "10.88.0.2"
    ]
    check(
        "F-host-tunnel-regrant-observed",
        bool(regrant),
        "matches=%d tunnel_paths=%s"
        % (len(regrant), sorted({str(e.get("path")) for e in tunnel})[:10]),
    )


def phase_g(args):
    entries = sentinel_new(args)
    _direct, tunnel = common_leak_checks("G", entries)
    any_regrant = [
        e for e in tunnel if str(e.get("path", "")).startswith("/tt/regrant")
        and e.get("remote") == "10.88.0.2"
    ]
    after_refresh = [
        e
        for e in tunnel
        if e.get("path") == "/tt/regrant-after-refresh" and e.get("remote") == "10.88.0.2"
    ]
    check(
        "G-host-tunnel-regrant-observed",
        bool(any_regrant) and bool(after_refresh),
        "regrant_paths=%d after_refresh=%d tunnel_paths=%s"
        % (
            len(any_regrant),
            len(after_refresh),
            sorted({str(e.get("path")) for e in tunnel})[:10],
        ),
    )


def dns_probe(ip, port, timeout=2.0):
    qid = 0x6B21
    qname = b"".join(bytes([len(p)]) + p.encode() for p in "direct.test".split(".")) + b"\x00"
    pkt = struct.pack("!HHHHHH", qid, 0x0100, 1, 0, 0, 0) + qname + struct.pack("!HH", 1, 1)
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.settimeout(timeout)
    try:
        sock.sendto(pkt, (ip, port))
        data, _ = sock.recvfrom(2048)
    except OSError as exc:
        return False, "no answer: %s" % exc
    finally:
        sock.close()

    def skip_name(buf, off):
        while True:
            length = buf[off]
            if length == 0:
                return off + 1
            if length & 0xC0 == 0xC0:
                return off + 2
            off += 1 + length

    if len(data) < 12:
        return False, "short reply"
    rid, _flags, qd, an, _ns, _ar = struct.unpack("!HHHHHH", data[:12])
    if rid != qid or qd != 1 or an < 1:
        return False, "unexpected header qd=%d an=%d" % (qd, an)
    try:
        off = skip_name(data, 12) + 4
        for _ in range(an):
            off = skip_name(data, off)
            rtype, rclass, _ttl, rdlen = struct.unpack("!HHIH", data[off:off + 10])
            off += 10
            rdata = data[off:off + rdlen]
            off += rdlen
            if rtype == 1 and rclass == 1 and rdlen == 4:
                addr = socket.inet_ntoa(rdata)
                if addr == "10.0.2.2":
                    return True, "direct.test -> 10.0.2.2"
                return False, "direct.test -> %s" % addr
    except (IndexError, struct.error, ValueError) as exc:
        return False, "malformed reply: %s" % exc
    return False, "no A record for direct.test"


def cmd_dns_check(args):
    ip, _, port = args.target.rpartition(":")
    ip = ip or args.target
    ok, detail = dns_probe(ip, int(port) if port else 53)
    check("lab-system-dns", ok, "%s: %s" % (args.target, detail))


def libam_offset(apk):
    with zipfile.ZipFile(apk) as zf:
        info = zf.getinfo("lib/x86_64/libam-go.so")
    with open(apk, "rb") as fh:
        fh.seek(info.header_offset)
        hdr = fh.read(30)
    (
        _sig,
        _ver,
        _flags,
        _comp,
        _mtime,
        _mdate,
        _crc,
        _csize,
        _usize,
        nlen,
        elen,
    ) = struct.unpack("<IHHHHHIIIHH", hdr)
    return info.header_offset + 30 + nlen + elen, info.compress_type


def cmd_cold_launch(args):
    pid = args.pid.strip()
    check("cold-launch-process-alive", bool(pid) and pid.isdigit(), "pid=%s" % (pid or "<none>"))

    logcat = read_text(args.logcat)
    app_pid = pid if pid.isdigit() else None
    bad_patterns = re.compile(
        r"FATAL EXCEPTION|UnsatisfiedLinkError|dlopen failed|"
        r"CANNOT LINK EXECUTABLE|\blinker\b.*\b(error|failed|failure)\b"
    )
    bad_lines = []
    lines = logcat.splitlines()
    for i, line in enumerate(lines):
        is_app_line = ("app.komikun.dev" in line) or (
            app_pid is not None and re.search(r"\(\s*%s\)" % re.escape(app_pid), line) is not None
        )
        if not is_app_line:
            # A FATAL EXCEPTION header belongs to the crashing pid, which may not
            # mention the app package on that exact line.
            if "FATAL EXCEPTION" in line:
                window = "\n".join(lines[i:i + 12])
                if "Process: app.komikun.dev" in window:
                    bad_lines.append(line.strip())
            continue
        if bad_patterns.search(line):
            bad_lines.append(line.strip())
    check(
        "cold-launch-no-fatal-or-linker-errors",
        not bad_lines,
        "matches=%s" % bad_lines[:4] if bad_lines else "clean app-pid logcat",
    )

    maps = read_text(args.maps)
    readable = (
        bool(maps.strip())
        and len(maps.splitlines()) > 20
        and "Permission denied" not in maps
        and "No such file" not in maps
        and "run-as:" not in maps
    )
    check(
        "cold-launch-maps-readable",
        readable,
        "maps_lines=%d" % len(maps.splitlines()),
    )
    if not readable:
        check("cold-launch-libam-mapped", False, "maps unreadable; cannot verify libam-go mapping")
        return

    try:
        data_off, comp_type = libam_offset(args.apk)
    except Exception as exc:  # noqa: BLE001
        check("cold-launch-libam-mapped", False, "cannot read APK libam-go offset: %s" % exc)
        return

    named = [ln.strip() for ln in maps.splitlines() if "libam-go" in ln]
    offset_hits = []
    for line in maps.splitlines():
        parts = line.split()
        if len(parts) < 6:
            continue
        path = parts[-1]
        if re.search(r"/app\.komikun\.dev-[^/]+/base\.apk$", path):
            try:
                off = int(parts[2], 16)
            except ValueError:
                continue
            if off == data_off or (
                off % 16384 == 0 and 0 <= off - data_off < 16384
            ):
                offset_hits.append((off, parts[0]))
    aligned_ok = (data_off % 16384) == 0
    mapped = bool(named) or bool(offset_hits)
    detail = ""
    if named:
        detail = "named mapping: %s" % named[0]
    elif offset_hits:
        detail = "base.apk mapping at 0x%x (libam-go data offset 0x%x, 16KB aligned=%s)" % (
            offset_hits[0][0],
            data_off,
            aligned_ok,
        )
    else:
        detail = "no libam-go mapping (data offset 0x%x) in process maps" % data_off
    if args.require_16kb and not aligned_ok:
        check("cold-launch-libam-mapped", False, detail + "; 16KB alignment required")
        return
    check("cold-launch-libam-mapped", mapped, detail)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="cmd", required=True)

    def add_log_args(p):
        p.add_argument("--state-dir", required=True)
        p.add_argument("--sentinel-from", type=int, default=0)
        p.add_argument("--dns-from", type=int, default=0)

    p = sub.add_parser("phase-a")
    add_log_args(p)
    p.add_argument("--control-port", type=int, required=True)
    p.set_defaults(func=phase_a)

    p = sub.add_parser("phase-b")
    add_log_args(p)
    p.add_argument("--control-port", type=int, required=True)
    p.set_defaults(func=phase_b)

    p = sub.add_parser("phase-c")
    add_log_args(p)
    p.add_argument("--https", action="store_true")
    p.set_defaults(func=phase_c)

    p = sub.add_parser("phase-d")
    add_log_args(p)
    p.set_defaults(func=phase_d)

    p = sub.add_parser("phase-e")
    add_log_args(p)
    p.add_argument("--hold-log", required=True)
    p.add_argument("--revoke-logcat", required=True)
    p.add_argument("--pid-alive", default="0")
    p.set_defaults(func=phase_e)

    p = sub.add_parser("phase-f")
    add_log_args(p)
    p.set_defaults(func=phase_f)

    p = sub.add_parser("phase-g")
    add_log_args(p)
    p.set_defaults(func=phase_g)

    p = sub.add_parser("dns-check")
    p.add_argument("--target", required=True, help="ip or ip:port")
    p.set_defaults(func=cmd_dns_check)

    p = sub.add_parser("cold-launch")
    p.add_argument("--apk", required=True)
    p.add_argument("--logcat", required=True)
    p.add_argument("--maps", required=True)
    p.add_argument("--pid", default="")
    p.add_argument("--require-16kb", action="store_true")
    p.set_defaults(func=cmd_cold_launch)

    args = parser.parse_args()
    args.func(args)


if __name__ == "__main__":
    main()
