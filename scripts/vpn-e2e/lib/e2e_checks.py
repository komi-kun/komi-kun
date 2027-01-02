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
DIRECT_SERVERS = {"direct-http", "direct-https"}
KNOWN_SERVERS = TUNNEL_SERVERS | DIRECT_SERVERS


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


def doh_new(args):
    return load_jsonl_from(args.state_dir, "doh.jsonl", getattr(args, "doh_from", 0))


def doh_conn_new(args):
    return load_jsonl_from(args.state_dir, "doh_conns.jsonl", getattr(args, "doh_conn_from", 0))


def is_direct(entry):
    return entry.get("server") in DIRECT_SERVERS


def is_tunnel(entry):
    return entry.get("server") in TUNNEL_SERVERS


def check_required_paths(name, entries, required, servers, remote=None):
    """Fails when any required path is absent from the given sentinel entries."""
    seen = {
        str(e.get("path"))
        for e in entries
        if e.get("server") in servers and (remote is None or e.get("remote") == remote)
    }
    missing = [p for p in required if p not in seen]
    check(
        name,
        not missing,
        ("missing=%s " % missing if missing else "")
        + "required=%d seen=%s" % (len(required), sorted(seen)[:20]),
    )
    return seen


def common_leak_checks(prefix, entries, min_direct=0, min_tunnel=0):
    """Shared leak invariants: no direct /tt/ request, tunnel remotes allowed,
    no tunnel /dt/ request, no unknown sentinel server. `min_direct`/`min_tunnel`
    require positive traffic when a phase must prove that requests really
    traversed the expected path (guards against vacuous all-empty passes).
    Returns (direct, tunnel) entries for further checks."""
    direct = [e for e in entries if is_direct(e)]
    tunnel = [e for e in entries if is_tunnel(e)]

    unknown_servers = sorted(
        {
            str(e.get("server"))
            for e in entries
            if e.get("server") not in KNOWN_SERVERS
        }
    )
    check(
        prefix + "-host-known-sentinel-servers",
        not unknown_servers,
        "unknown=%s" % unknown_servers if unknown_servers else "servers=%s"
        % sorted({str(e.get("server")) for e in entries}),
    )

    bad_direct = [e.get("path") for e in direct if str(e.get("path", "")).startswith("/tt/")]
    check(
        prefix + "-host-no-direct-tunnel-paths",
        not bad_direct,
        "direct=%d tunnel=%d bad=%s" % (len(direct), len(tunnel), bad_direct[:5])
        if bad_direct
        else "direct=%d tunnel=%d" % (len(direct), len(tunnel)),
    )

    if min_direct > 0:
        check(
            prefix + "-host-direct-sentinel-traffic",
            len(direct) >= min_direct,
            "direct=%d required=%d paths=%s"
            % (len(direct), min_direct, sorted({str(e.get("path")) for e in direct})[:10]),
        )
    if min_tunnel > 0:
        check(
            prefix + "-host-tunnel-sentinel-traffic",
            len(tunnel) >= min_tunnel,
            "tunnel=%d required=%d paths=%s"
            % (len(tunnel), min_tunnel, sorted({str(e.get("path")) for e in tunnel})[:10]),
        )

    bad_remote = sorted({str(e.get("remote")) for e in tunnel} - ALLOWED_TUNNEL_REMOTES)
    check(
        prefix + "-host-tunnel-remotes-allowed",
        not bad_remote,
        "unexpected=%s" % bad_remote if bad_remote else "remotes=%s"
        % sorted({str(e.get("remote")) for e in tunnel}),
    )

    bad_direct_remote = sorted(
        {
            str(e.get("remote"))
            for e in direct
            if str(e.get("remote", "")).startswith("10.88.")
        }
    )
    check(
        prefix + "-host-direct-remotes-non-tunnel",
        not bad_direct_remote,
        "unexpected=%s" % bad_direct_remote
        if bad_direct_remote
        else "direct_remotes=%s" % sorted({str(e.get("remote")) for e in direct})[:10],
    )

    bad_tunnel = [e.get("path") for e in tunnel if str(e.get("path", "")).startswith("/dt/")]
    check(
        prefix + "-host-no-tunnel-direct-paths",
        not bad_tunnel,
        "bad=%s" % bad_tunnel[:5] if bad_tunnel else "tunnel=%d" % len(tunnel),
    )

    # Proxy credentials/hop-by-hop headers must never be forwarded to an origin. The sentinel
    # records only booleans/header names (never values); entries written by older fixtures or a
    # server build without the metadata read as absent.
    leaked_auth = [
        str(e.get("path")) for e in entries if e.get("proxy_authorization_present") is True
    ]
    check(
        prefix + "-host-origin-never-saw-proxy-authorization",
        not leaked_auth,
        "leaked_paths=%s" % sorted(set(leaked_auth))[:8]
        if leaked_auth
        else "origins=%d no Proxy-Authorization" % len(entries),
    )
    leaked_pc = [
        str(e.get("path")) for e in entries if e.get("proxy_connection_present") is True
    ]
    check(
        prefix + "-host-origin-never-saw-proxy-connection",
        not leaked_pc,
        "leaked_paths=%s" % sorted(set(leaked_pc))[:8]
        if leaked_pc
        else "origins=%d no Proxy-Connection" % len(entries),
    )
    return direct, tunnel


def phase_a(args):
    entries = sentinel_new(args)
    direct, tunnel = common_leak_checks("A", entries)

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
    # No tunnel traffic may occur either: every tunnel start fails closed before handshake.
    direct_dns = [d for d in dns if d.get("name") == "direct.test"]
    check(
        "A-host-direct-dns-queried",
        bool(direct_dns),
        "direct_test_queries=%d listeners=%s"
        % (len(direct_dns), sorted({str(d.get("listener")) for d in direct_dns})),
    )
    check(
        "A-host-direct-dns-system-listener",
        any(d.get("listener") == "system" for d in direct_dns),
        "listeners=%s" % sorted({str(d.get("listener")) for d in direct_dns}),
    )
    check(
        "A-host-direct-traffic-blocked-by-lnp",
        len(direct) == 0,
        "direct_sentinel_hits=%d paths=%s"
        % (len(direct), sorted({str(e.get("path")) for e in direct})[:8]),
    )
    check(
        "A-host-no-tunnel-traffic",
        len(tunnel) == 0,
        "tunnel_sentinel_hits=%d paths=%s"
        % (len(tunnel), sorted({str(e.get("path")) for e in tunnel})[:8]),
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
    direct, tunnel = common_leak_checks("B", entries, min_direct=1, min_tunnel=1)

    remotes = {str(e.get("remote")) for e in tunnel}
    missing = sorted({"10.88.0.2", "10.88.0.3", "10.88.0.4"} - remotes)
    check(
        "B-host-tunnel-remotes-observed",
        not missing,
        "missing=%s seen=%s" % (missing, sorted(remotes)) if missing else "seen=%s" % sorted(remotes),
    )

    tunnel_required = [
        "/tt/okhttp-host",
        "/tt/okhttp-ip",
        "/tt/source-vpn",
        "/tt/source-vpn-back",
        "/tt/switch-on",
        "/tt/target-on",
        "/tt/target-ext",
        "/tt/profile-b",
        "/tt/profile-a",
        "/tt/slow",
        "/tt/after-switch",
        "/tt/dns-override",
        "/tt/tunnel-dns",
        "/tt/prebuilt-client-new",
        "/tt/proxy-headers",
        "/tt/ext-bare-http",
    ]
    if args.https:
        tunnel_required += [
            "/tt/okhttp-https",
            "/tt/okhttp-https-ip",
            "/tt/ext-bare-https",
        ]
    check_required_paths("B-host-required-tunnel-paths", entries, tunnel_required, TUNNEL_SERVERS)
    direct_required = [
        "/dt/direct-raw",
        "/dt/direct-ip",
        "/dt/source-direct",
        "/dt/source-direct-tunnelhost",
        "/dt/switch-off",
        "/dt/target-default",
        "/dt/target-off",
        "/dt/direct-dns",
        "/dt/ext-bare-off",
        "/dt/ext-bare-disabled",
    ]
    if args.https:
        direct_required += [
            "/dt/direct-https-host",
            "/dt/direct-https-ip",
        ]
    check_required_paths("B-host-required-direct-paths", entries, direct_required, DIRECT_SERVERS)

    # Extension (bare OkHttpClient) E2E: the tunnel-up requests must have reached the tunnel
    # sentinel from the lab tunnel peer 10.88.0.2, on both HTTP and (when available) HTTPS.
    extension_tunnel_paths = ["/tt/ext-bare-http"]
    if args.https:
        extension_tunnel_paths.append("/tt/ext-bare-https")
    extension_tunnel_entries = [
        e for e in tunnel if str(e.get("path")) in extension_tunnel_paths
    ]
    bad_extension_remotes = [
        "%s@%s" % (e.get("path"), e.get("remote"))
        for e in extension_tunnel_entries
        if e.get("remote") != "10.88.0.2"
    ]
    extension_paths_seen = {str(e.get("path")) for e in extension_tunnel_entries}
    missing_extension = [p for p in extension_tunnel_paths if p not in extension_paths_seen]
    check(
        "B-host-extension-bare-tunnel-remotes",
        not missing_extension and not bad_extension_remotes,
        "missing=%s unexpected=%s remote=10.88.0.2 entries=%d"
        % (missing_extension, bad_extension_remotes, len(extension_tunnel_entries)),
    )

    # Extension E2E: the bare client's caller Proxy-Authorization/Proxy-Connection headers were sent
    # to the relay and must be stripped before the origin (positive check on the sentinel metadata).
    # `hop_by_hop_present` must also be empty (no Keep-Alive/TE/Trailer/Transfer-Encoding/Upgrade):
    # the sentinel excludes `Connection` (forced `Connection: close` is legitimate) and an `Upgrade`
    # announced with `Connection: Upgrade`.
    ext_http_entries = [e for e in tunnel if str(e.get("path")) == "/tt/ext-bare-http"]
    ext_http_stripped = bool(ext_http_entries) and all(
        e.get("proxy_authorization_present") is False
        and e.get("proxy_connection_present") is False
        and e.get("hop_by_hop_present") == []
        for e in ext_http_entries
    )
    check(
        "B-host-extension-bare-header-strip-observed",
        ext_http_stripped,
        "entries=%d proxy_authorization=%s proxy_connection=%s hop_by_hop=%s"
        % (
            len(ext_http_entries),
            [e.get("proxy_authorization_present") for e in ext_http_entries][:3] or "missing",
            [e.get("proxy_connection_present") for e in ext_http_entries][:3] or "missing",
            [e.get("hop_by_hop_present") for e in ext_http_entries][:3] or "missing",
        ),
    )

    # Extension E2E: the armed-not-ready and stopped-while-armed bare-client requests must fail
    # closed (dead loopback proxy 127.0.0.1:1), so NEITHER sentinel may have seen them on any
    # server/remote. A direct-sentinel entry for a tunnel path or a tunnel-sentinel entry for a
    # direct path would also trip the generic leak checks above.
    extension_forbidden = [
        "/dt/ext-bare-armed",
        "/tt/ext-bare-armed",
        "/dt/ext-bare-stopped",
        "/tt/ext-bare-stopped",
    ]
    all_paths = {str(e.get("path")) for e in entries}
    hit_extension_forbidden = [p for p in extension_forbidden if p in all_paths]
    check(
        "B-host-extension-bare-fail-closed-absent",
        not hit_extension_forbidden,
        "unexpected=%s" % hit_extension_forbidden
        if hit_extension_forbidden
        else "absent=%s" % extension_forbidden,
    )

    # Requests that must fail closed before reaching any sentinel: the stale pre-built client
    # (ROUTE_CHANGED), the no-active-profile request (NO_ACTIVE_PROFILE), unauthenticated/old
    # proxy credentials (407).
    forbidden_tunnel = [
        "/tt/prebuilt-client",
        "/tt/no-active",
        "/tt/proxy-unauth",
        "/tt/proxy-old",
    ]
    seen_tunnel = {str(e.get("path")) for e in tunnel}
    hit_forbidden = [p for p in forbidden_tunnel if p in seen_tunnel]
    check(
        "B-host-fail-closed-paths-absent",
        not hit_forbidden,
        "unexpected=%s" % hit_forbidden if hit_forbidden else "absent=%s" % forbidden_tunnel,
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

    # E3 header stripping proof (positive, through the authenticated loopback proxy): the test
    # sends caller Proxy-Authorization (the valid proxy credential) + Proxy-Connection/Keep-Alive/TE
    # to the proxy; the origin must see NEITHER proxy header. Metadata is booleans/names only.
    header_entries = [
        e for e in entries if str(e.get("path")) == "/tt/proxy-headers"
    ]
    header_stripped = bool(header_entries) and all(
        e.get("proxy_authorization_present") is False
        and e.get("proxy_connection_present") is False
        and e.get("hop_by_hop_present") == []
        for e in header_entries
    )
    check(
        "B-host-proxy-header-strip-observed",
        header_stripped,
        "entries=%d proxy_authorization=%s proxy_connection=%s hop_by_hop=%s"
        % (
            len(header_entries),
            [e.get("proxy_authorization_present") for e in header_entries][:3] or "missing",
            [e.get("proxy_connection_present") for e in header_entries][:3] or "missing",
            [e.get("hop_by_hop_present") for e in header_entries][:3] or "missing",
        ),
    )

    # E2 DoH-inside-tunnel proof. The instrumented DoH test selects the lab's app DoH
    # provider (literal bootstrap IPs, TLS doh.pub) and requests http://appdoh.test/tt/app-doh
    # through the tunneled client. Evidence is classified honestly:
    #   * full path: the lab DoH listener saw a tunnel-remote `appdoh.test` query AND the tunnel
    #     sentinel saw /tt/app-doh (remote 10.88.0.2) — only then does `B-host-appdoh-full-path`
    #     PASS;
    #   * dial-only (Go backend may not trust Android user CAs): the DoH listener saw a connection
    #     attempt from the tunnel client (10.88.x) but no query/marker resolved. This is NOT a
    #     full-path PASS: `B-host-appdoh-full-path` is recorded SKIP with the dial-only detail and
    #     the separate `B-host-appdoh-tunnel-side-dial-no-underlay-leak` check PASSes only for the
    #     tunnel-side dial with no underlay DNS/connection evidence;
    #   * no tunnel-side evidence at all fails; any system/profile DNS query for appdoh.test or any
    #     DoH connection/query from a non-tunnel remote fails the no-underlay-leak check.
    appdoh_queries = [d for d in doh_new(args) if d.get("name") == "appdoh.test"]
    tunnel_appdoh_queries = [
        d for d in appdoh_queries if str(d.get("remote", "")).startswith("10.88.")
    ]
    non_tunnel_appdoh_queries = [
        d for d in appdoh_queries if not str(d.get("remote", "")).startswith("10.88.")
    ]
    doh_conns = doh_conn_new(args)
    tunnel_doh_conns = [
        c
        for c in doh_conns
        if str(c.get("remote", "")).startswith("10.88.")
        and c.get("event") in ("accept", "tls_ok", "tls_error")
    ]
    non_tunnel_doh_conns = [
        c
        for c in doh_conns
        if not str(c.get("remote", "")).startswith("10.88.")
        and c.get("event") in ("accept", "tls_ok", "tls_error")
    ]
    appdoh_sentinels = [
        e
        for e in tunnel
        if e.get("path") == "/tt/app-doh" and e.get("remote") == "10.88.0.2"
    ]
    system_appdoh_dns = [
        d for d in dns if d.get("name") == "appdoh.test" and d.get("listener") == "system"
    ]
    tunnel_appdoh_dns = [
        d for d in dns if d.get("name") == "appdoh.test" and d.get("listener") == "tunnel"
    ]
    check(
        "B-host-appdoh-no-system-dns",
        not system_appdoh_dns,
        "system_listener_appdoh_queries=%d" % len(system_appdoh_dns),
    )
    check(
        "B-host-appdoh-no-profile-dns",
        not tunnel_appdoh_dns,
        "tunnel_listener_appdoh_queries=%d" % len(tunnel_appdoh_dns),
    )

    events = sorted({str(c.get("event")) for c in tunnel_doh_conns})
    if tunnel_appdoh_queries:
        check(
            "B-host-appdoh-full-path",
            bool(appdoh_sentinels),
            "doh_queries=%d tunnel_remote_queries=%d marker_hits=%d tunnel_doh_conns=%d "
            "events=%s"
            % (
                len(appdoh_queries),
                len(tunnel_appdoh_queries),
                len(appdoh_sentinels),
                len(tunnel_doh_conns),
                events[:6],
            ),
        )
    elif appdoh_queries:
        check(
            "B-host-appdoh-full-path",
            False,
            "doh_queries=%d but none from a tunnel remote (10.88.x): remotes=%s"
            % (len(appdoh_queries), sorted({str(d.get("remote")) for d in appdoh_queries})[:4]),
        )
    elif tunnel_doh_conns:
        emit(
            "SKIP",
            "B-host-appdoh-full-path",
            "limited: dial-only (tunnel-side DoH attempt, no appdoh.test query resolved and no "
            "/tt/app-doh marker); tunnel_doh_conns=%d events=%s"
            % (len(tunnel_doh_conns), events[:6]),
        )
    else:
        check(
            "B-host-appdoh-full-path",
            False,
            "no DoH evidence: doh_queries=0 tunnel_doh_conns=0",
        )

    tunnel_side_evidence = bool(tunnel_appdoh_queries) or bool(tunnel_doh_conns)
    underlay_clean = (
        not system_appdoh_dns
        and not tunnel_appdoh_dns
        and not non_tunnel_appdoh_queries
        and not non_tunnel_doh_conns
    )
    check(
        "B-host-appdoh-tunnel-side-dial-no-underlay-leak",
        tunnel_side_evidence and underlay_clean,
        "tunnel_side_evidence=%s (tunnel_queries=%d tunnel_doh_conns=%d events=%s); "
        "underlay_clean=%s (system_dns=%d profile_dns=%d non_tunnel_queries=%d "
        "non_tunnel_conns=%d)"
        % (
            tunnel_side_evidence,
            len(tunnel_appdoh_queries),
            len(tunnel_doh_conns),
            events[:6],
            underlay_clean,
            len(system_appdoh_dns),
            len(tunnel_appdoh_dns),
            len(non_tunnel_appdoh_queries),
            len(non_tunnel_doh_conns),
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
    direct, tunnel = common_leak_checks("C", entries, min_direct=1, min_tunnel=1)

    paths = {str(e.get("path")) for e in tunnel if e.get("remote") == "10.88.0.2"}
    required = [
        "/tt/wv-http",
        "/tt/wv-ip",
        "/tt/relay-shell",
        "/tt/relay-headers",
        "/tt/src-2001",
        "/tt/src-2002",
        "/tt/src-2003",
        "/tt/gate-retry",
        # Global-only WebView routing: raw (extension-style) WebViews follow the process-wide
        # override/relay without an app session, survive app session open/close, fail closed
        # while the tunnel is down (asserted absent below) and recover on explicit connect.
        "/tt/raw-tunnel-http",
        "/tt/raw-app-session",
        "/tt/raw-after-session",
        "/tt/raw-recovered",
        "/tt/raw-reenabled",
        "/tt/raw-reenabled-after-feature",
        # Per-source DIRECT is OkHttp-only for WebViews: the source-tagged WebView still tunnels.
        "/tt/src-direct-wv",
        # Cronet guard derived source client still tunnels through OkHttp.
        "/tt/cronet-derived",
    ]
    if args.https:
        required += [
            "/tt/wv-https",
            "/tt/wv-https-ip",
            "/tt/mitigation-page",
            "/tt/mitigation-off",
            "/tt/mitigation-fetch",
            "/tt/iframe",
            "/tt/frames-page",
            "/tt/frames-child",
            "/tt/live-mitigation-old",
            "/tt/live-mitigation-new",
            "/tt/raw-tunnel-https",
            "/tt/raw-https-recovered",
            # Upstream direct-flow alignment holder must never replace an active VPN override.
            "/tt/direct-align-vpn-on",
            "/tt/direct-align-vpn-after",
        ]
    missing = [p for p in required if p not in paths]
    if args.https:
        has_mitigation = any(p.startswith("/tt/mitigation") for p in paths)
        if not has_mitigation:
            missing.append("/tt/mitigation*")
    check(
        "C-host-tunnel-webview-paths",
        not missing,
        "missing=%s" % missing if missing else "paths=%s" % sorted(p for p in paths if p.startswith("/tt/")),
    )

    # Fail-closed loads must never reach ANY sentinel (neither tunnel nor direct): no leak path.
    all_paths = {str(e.get("path")) for e in entries}
    forbidden = {
        "C-host-dead-tunnel-webview-absent": [
            "/tt/wv-dead",
            "/tt/wv-dead-raw",
            "/tt/wv-dead-raw-https",
        ],
        "C-host-raw-down-tunnel-absent": [
            "/tt/raw-dead",
            "/tt/raw-https-dead",
        ],
        "C-host-no-profile-webview-absent": [
            "/tt/raw-no-profile",
            "/tt/raw-https-no-profile",
            "/tt/wv-no-profile",
        ],
        "C-host-fail-closed-cronet-absent": [
            "/tt/cronet-down",
            "/tt/cronet-no-active",
        ],
    }
    for name, paths_forbidden in forbidden.items():
        hits = [p for p in paths_forbidden if p in all_paths]
        check(
            name,
            not hits,
            "leaked=%s" % hits if hits else "absent=%s" % paths_forbidden,
        )

    # E3 relay header stripping (positive, via the host shell-UID request while global WebView
    # routing is active): the caller sends Proxy-Authorization/Proxy-Connection/
    # Keep-Alive/TE to the loopback relay; the origin must never see the proxy headers.
    relay_header_entries = [
        e
        for e in tunnel
        if str(e.get("path")) == "/tt/relay-headers" and e.get("remote") == "10.88.0.2"
    ]
    relay_header_stripped = bool(relay_header_entries) and all(
        e.get("proxy_authorization_present") is False
        and e.get("proxy_connection_present") is False
        and e.get("hop_by_hop_present") == []
        for e in relay_header_entries
    )
    check(
        "C-host-relay-header-strip-observed",
        relay_header_stripped,
        "entries=%d proxy_authorization=%s proxy_connection=%s hop_by_hop=%s"
        % (
            len(relay_header_entries),
            [e.get("proxy_authorization_present") for e in relay_header_entries][:3] or "missing",
            [e.get("proxy_connection_present") for e in relay_header_entries][:3] or "missing",
            [e.get("hop_by_hop_present") for e in relay_header_entries][:3] or "missing",
        ),
    )

    direct_required = [
        "/dt/wv-direct",
        # Raw WebView direct when global tunneling is off and when the feature is off.
        "/dt/raw-direct-tunnel-off",
        "/dt/raw-direct-feature-off",
        # Per-source DIRECT OkHttp request.
        "/dt/src-direct-ok",
        # Cronet-guard derived direct client with the feature off.
        "/dt/cronet-direct-off",
    ]
    if args.https:
        direct_required += [
            # Upstream direct alignment works through the shared coordinator with the VPN off.
            "/dt/direct-align-direct",
            "/dt/direct-align-after",
        ]
    check_required_paths(
        "C-host-direct-webview-observed",
        entries,
        direct_required,
        DIRECT_SERVERS,
    )


def phase_d(args):
    entries = sentinel_new(args)
    direct, tunnel = common_leak_checks("D", entries, min_tunnel=1)
    check_required_paths(
        "D-host-required-tunnel-paths",
        entries,
        ["/tt/on-demand-up", "/tt/on-demand-connect", "/tt/on-demand-explicit"],
        TUNNEL_SERVERS,
    )
    latched = [e for e in entries if str(e.get("path")) == "/tt/latched"]
    check(
        "D-host-latched-request-not-sent",
        not latched,
        "matches=%d servers=%s" % (len(latched), sorted({str(e.get("server")) for e in latched}))
        if latched
        else "no /tt/latched sentinel entry",
    )
    bad_remote = sorted({str(e.get("remote")) for e in tunnel} - {"10.88.0.2"})
    check(
        "D-host-tunnel-remote-labA-only",
        not bad_remote,
        "unexpected=%s" % bad_remote if bad_remote else "remote=10.88.0.2",
    )
    check(
        "D-host-no-direct-traffic",
        len(direct) == 0,
        "direct_sentinel_hits=%d paths=%s"
        % (len(direct), sorted({str(e.get("path")) for e in direct})[:8]),
    )


def phase_e(args):
    entries = sentinel_new(args)
    direct, _tunnel = common_leak_checks("E", entries)
    check(
        "E-host-no-direct-traffic",
        len(direct) == 0,
        "direct_sentinel_hits=%d paths=%s"
        % (len(direct), sorted({str(e.get("path")) for e in direct})[:8]),
    )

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
    direct, tunnel = common_leak_checks("F", entries, min_tunnel=1)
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
    # After the real revoke the permission failure must never fall back to direct.
    check(
        "F-host-no-direct-traffic",
        len(direct) == 0,
        "direct_sentinel_hits=%d paths=%s"
        % (len(direct), sorted({str(e.get("path")) for e in direct})[:8]),
    )


def phase_g(args):
    entries = sentinel_new(args)
    direct, tunnel = common_leak_checks("G", entries, min_tunnel=1)
    fresh = [
        e
        for e in tunnel
        if e.get("path") == "/tt/regrant-fresh" and e.get("remote") == "10.88.0.2"
    ]
    after_refresh = [
        e
        for e in tunnel
        if e.get("path") == "/tt/regrant-after-refresh" and e.get("remote") == "10.88.0.2"
    ]
    check(
        "G-host-tunnel-regrant-observed",
        bool(fresh) and bool(after_refresh),
        "regrant_fresh=%d after_refresh=%d tunnel_paths=%s"
        % (
            len(fresh),
            len(after_refresh),
            sorted({str(e.get("path")) for e in tunnel})[:10],
        ),
    )
    check(
        "G-host-no-direct-traffic",
        len(direct) == 0,
        "direct_sentinel_hits=%d paths=%s"
        % (len(direct), sorted({str(e.get("path")) for e in direct})[:8]),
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


# --------------------------------------------------------------------------- #
# Underlay pcap (emulator -tcpdump) assertions
# --------------------------------------------------------------------------- #

PCAP_LINK_ETHERNET = 1
PCAP_LINK_RAW = 101
PCAP_LINK_LINUX_SLL = 113
PCAP_LINK_IPV4 = 228


def _extract_dns_qname(payload):
    if len(payload) < 12:
        return None
    try:
        qdcount = struct.unpack("!H", payload[4:6])[0]
        if qdcount < 1:
            return None
        labels = []
        off = 12
        guard = 0
        while off < len(payload) and guard < 64:
            guard += 1
            length = payload[off]
            if length == 0:
                break
            if length & 0xC0:
                return None
            off += 1
            if off + length > len(payload):
                return None
            labels.append(payload[off:off + length].decode("ascii", "replace"))
            off += length
        return ".".join(labels).lower() if labels else None
    except (IndexError, struct.error, ValueError):
        return None


def _dissect_frame(linktype, raw):
    """Returns {proto, src, sport, dst, dport, payload} for TCP/UDP, or None."""
    ethertype = None
    off = 0
    if linktype == PCAP_LINK_ETHERNET:
        if len(raw) < 14:
            return None
        ethertype = struct.unpack("!H", raw[12:14])[0]
        off = 14
        while ethertype in (0x8100, 0x88A8):
            if len(raw) < off + 4:
                return None
            ethertype = struct.unpack("!H", raw[off + 2:off + 4])[0]
            off += 4
    elif linktype == PCAP_LINK_LINUX_SLL:
        if len(raw) < 16:
            return None
        ethertype = struct.unpack("!H", raw[14:16])[0]
        off = 16
    elif linktype in (PCAP_LINK_RAW, PCAP_LINK_IPV4):
        if not raw:
            return None
        version = raw[0] >> 4
        ethertype = 0x0800 if version == 4 else (0x86DD if version == 6 else None)
    else:
        return None
    if ethertype == 0x0800:
        if len(raw) < off + 20:
            return None
        ihl = (raw[off] & 0x0F) * 4
        if ihl < 20 or len(raw) < off + ihl:
            return None
        proto_num = raw[off + 9]
        src = socket.inet_ntoa(raw[off + 12:off + 16])
        dst = socket.inet_ntoa(raw[off + 16:off + 20])
        transport_off = off + ihl
        truncated = False
        total_len = struct.unpack("!H", raw[off + 2:off + 4])[0]
    elif ethertype == 0x86DD:
        if len(raw) < off + 40:
            return None
        proto_num = raw[off + 6]
        src = socket.inet_ntop(socket.AF_INET6, raw[off + 8:off + 24])
        dst = socket.inet_ntop(socket.AF_INET6, raw[off + 24:off + 40])
        transport_off = off + 40
        truncated = False
        total_len = 40 + struct.unpack("!H", raw[off + 4:off + 6])[0]
    else:
        return None
    if proto_num not in (6, 17):
        return {"proto": "other", "src": src, "sport": 0, "dst": dst, "dport": 0,
                "payload": b""}
    if len(raw) < transport_off + 8:
        return None
    sport, dport = struct.unpack("!HH", raw[transport_off:transport_off + 4])
    if proto_num == 6:
        data_off = (raw[transport_off + 12] >> 4) * 4 if len(raw) > transport_off + 12 else 20
        payload_off = transport_off + max(20, data_off)
        proto = "tcp"
    else:
        payload_off = transport_off + 8
        proto = "udp"
    payload = raw[payload_off:] if payload_off <= len(raw) else b""
    return {"proto": proto, "src": src, "sport": sport, "dst": dst, "dport": dport,
            "payload": payload}


def parse_pcap(path):
    """Parses a libpcap file (stdlib only). Returns (info_dict, records)."""
    records = []
    info = {"packets": 0, "truncated": 0}
    try:
        with open(path, "rb") as fh:
            hdr = fh.read(24)
            if len(hdr) < 24:
                return {"error": "short pcap global header"}, records
            magic = hdr[:4]
            if magic == b"\xd4\xc3\xb2\xa1":
                endian = "<"
            elif magic == b"\xa1\xb2\xc3\xd4":
                endian = ">"
            elif magic == b"\x4d\x3c\xb2\xa1":
                endian = "<"
            elif magic == b"\xa1\xb2\x3c\x4d":
                endian = ">"
            else:
                return {"error": "unknown pcap magic %s" % magic.hex()}, records
            ver_major, ver_minor, _tz, _sig, _snap, linktype = struct.unpack(
                endian + "HHiIII", hdr[4:24]
            )
            info.update(
                {"linktype": linktype, "version": "%d.%d" % (ver_major, ver_minor)}
            )
            while True:
                rh = fh.read(16)
                if len(rh) == 0:
                    break
                if len(rh) < 16:
                    info["truncated"] += 1
                    break
                incl = struct.unpack(endian + "IIII", rh)[2]
                if incl > 0x40000:
                    info["truncated"] += 1
                    break
                raw = fh.read(incl)
                if len(raw) < incl:
                    info["truncated"] += 1
                    break
                info["packets"] += 1
                rec = _dissect_frame(linktype, raw)
                if rec is not None:
                    records.append(rec)
    except OSError as exc:
        return {"error": "cannot read pcap: %s" % exc.__class__.__name__}, records
    return info, records


def cmd_underlay_pcap(args):
    provider_ips = set(args.provider_ip or [])
    host = args.emulator_host
    info, records = parse_pcap(args.pcap)
    if "error" in info:
        check("underlay-pcap-readable", False, "%s (%s)" % (info["error"], args.pcap))
    else:
        truncated = info.get("truncated", 0)
        ok = info.get("packets", 0) > 0 and truncated == 0
        detail = "packets=%d linktype=%s pcap_version=%s truncated=%d" % (
            info.get("packets", 0),
            info.get("linktype"),
            info.get("version"),
            truncated,
        )
        if truncated:
            detail += (
                " (truncated trailing pcap record: the capture was cut off; "
                "re-capture the underlay)"
            )
        check("underlay-pcap-readable", ok, detail)
    readable = (
        "error" not in info
        and info.get("packets", 0) > 0
        and info.get("truncated", 0) == 0
    )

    check(
        "underlay-pcap-provider-ips-provided",
        bool(provider_ips),
        "provider_ips=%s" % sorted(provider_ips)
        if provider_ips
        else "no --provider-ip supplied: provider-leak checks would be vacuous",
    )

    direct_tcp = [
        r for r in records
        if r["proto"] == "tcp" and r["dst"] == host and r["dport"] == args.http_port
    ]
    check(
        "underlay-pcap-positive-control-direct-tcp",
        readable and bool(direct_tcp),
        "guest->%s:%d tcp packets=%d" % (host, args.http_port, len(direct_tcp)),
    )

    wg_udp = [
        r for r in records
        if r["proto"] == "udp" and r["dst"] == host and r["dport"] == args.wg_port
    ]
    check(
        "underlay-pcap-positive-control-tunnel-wg",
        readable and bool(wg_udp),
        "guest->%s:%d/udp wireguard packets=%d" % (host, args.wg_port, len(wg_udp)),
    )

    dns_names = set()
    for r in records:
        if r["proto"] == "udp" and (r["sport"] == 53 or r["dport"] == 53):
            name = _extract_dns_qname(r["payload"])
            if name:
                dns_names.add(name)
    check(
        "underlay-pcap-positive-control-dns",
        readable and "direct.test" in dns_names,
        "underlay dns queries=%s"
        % sorted(dns_names)[:10],
    )
    check(
        "underlay-pcap-no-appdoh-dns",
        readable and args.appdoh_host not in dns_names,
        "appdoh_on_underlay=%s"
        % (args.appdoh_host in dns_names),
    )

    provider_pkts = [
        r for r in records if r["src"] in provider_ips or r["dst"] in provider_ips
    ]
    sample = [
        "%s %s:%d->%s:%d" % (r["proto"], r["src"], r["sport"], r["dst"], r["dport"])
        for r in provider_pkts[:8]
    ]
    check(
        "underlay-pcap-no-provider-packets",
        readable and bool(provider_ips) and not provider_pkts,
        "provider_ips=%s packets=%d sample=%s"
        % (sorted(provider_ips), len(provider_pkts), sample),
    )
    https_provider = [
        r for r in provider_pkts
        if r["proto"] == "tcp" and (r["dport"] == 443 or r["sport"] == 443)
    ]
    check(
        "underlay-pcap-no-provider-tcp443",
        readable and bool(provider_ips) and not https_provider,
        "provider_ips=%s provider_ip_tcp443_packets=%d"
        % (sorted(provider_ips), len(https_provider)),
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="cmd", required=True)

    def add_log_args(p):
        p.add_argument("--state-dir", required=True)
        p.add_argument("--sentinel-from", type=int, default=0)
        p.add_argument("--dns-from", type=int, default=0)
        p.add_argument("--doh-from", type=int, default=0)
        p.add_argument("--doh-conn-from", type=int, default=0)

    p = sub.add_parser("phase-a")
    add_log_args(p)
    p.add_argument("--control-port", type=int, required=True)
    p.set_defaults(func=phase_a)

    p = sub.add_parser("phase-b")
    add_log_args(p)
    p.add_argument("--control-port", type=int, required=True)
    p.add_argument("--https", action="store_true")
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

    p = sub.add_parser("underlay-pcap")
    p.add_argument("--pcap", required=True)
    p.add_argument("--provider-ip", action="append", default=[])
    p.add_argument("--emulator-host", default="10.0.2.2")
    p.add_argument("--http-port", type=int, required=True)
    p.add_argument("--wg-port", type=int, required=True)
    p.add_argument("--appdoh-host", default="appdoh.test")
    p.set_defaults(func=cmd_underlay_pcap)

    args = parser.parse_args()
    args.func(args)


if __name__ == "__main__":
    main()
