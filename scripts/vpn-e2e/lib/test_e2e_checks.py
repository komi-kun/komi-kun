#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Standalone self-test for the VPN E2E host checks (stdlib only).

Run directly:

    python3 scripts/vpn-e2e/lib/test_e2e_checks.py

It proves that the leak-trap checks in lib/e2e_checks.py are not vacuous:
  * a direct `/tt/` request (HTTP or HTTPS) fails the direct-leak check;
  * a tunnel `/dt/` request (HTTP or HTTPS) fails the tunnel-leak check;
  * a tunnel entry from an unexpected remote fails;
  * an unknown sentinel server fails;
  * phase functions fail on empty senders where traffic is expected, and on
    the fail-closed paths that must never reach a sentinel;
  * the server.py system/tunnel DNS zone contract is checked, and a mutated
    zone (the dead leak-trap regression) is rejected.
"""

import base64
import contextlib
import importlib.util
import io
import json
import os
import socket
import struct
import sys
import tempfile
import threading
from html.parser import HTMLParser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import e2e_checks  # noqa: E402


def _load_server_module():
    path = os.path.join(HERE, "..", "lab", "server.py")
    spec = importlib.util.spec_from_file_location("vpn_e2e_lab_server", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


server = _load_server_module()


# --------------------------------------------------------------------------- #
# Helpers
# --------------------------------------------------------------------------- #


def sentinel_entry(
    server_kind,
    path,
    remote="10.88.0.2",
    query="",
    host="tunnel.test",
    proxy_authorization_present=False,
    proxy_connection_present=False,
    hop_by_hop_present=(),
):
    return {
        "ts": 1700000000.0,
        "server": server_kind,
        "method": "GET",
        "host": host,
        "path": path,
        "query": query,
        "remote": remote,
        "status": 200,
        "proxy_authorization_present": proxy_authorization_present,
        "proxy_connection_present": proxy_connection_present,
        "hop_by_hop_present": sorted(hop_by_hop_present),
    }


def doh_query_entry(name, qtype="A", method="POST", remote="10.88.0.2"):
    return {
        "ts": 1700000000.0,
        "kind": "doh",
        "method": method,
        "name": name,
        "qtype": qtype,
        "remote": remote,
    }


def doh_conn_entry(event, remote="10.88.0.2"):
    return {
        "ts": 1700000000.0,
        "kind": "doh_conn",
        "event": event,
        "remote": remote,
    }


def dns_entry(name, listener="system", qtype="A", client="10.88.0.2"):
    return {
        "ts": 1700000000.0,
        "listener": listener,
        "name": name,
        "qtype": qtype,
        "client": client,
    }


class TempLogs:
    def __init__(self, sentinel=(), dns=(), doh=(), doh_conn=()):
        self._tmp = tempfile.TemporaryDirectory(prefix="vpn-e2e-selftest-")
        self.state_dir = self._tmp.name
        logs = os.path.join(self.state_dir, "logs")
        os.makedirs(logs, exist_ok=True)
        for name, entries in (
            ("sentinel.jsonl", sentinel),
            ("dns.jsonl", dns),
            ("doh.jsonl", doh),
            ("doh_conns.jsonl", doh_conn),
        ):
            with open(os.path.join(logs, name), "w", encoding="utf-8") as fh:
                for entry in entries:
                    fh.write(json.dumps(entry) + "\n")
        self.hold_log = os.path.join(self.state_dir, "hold.log")
        self.revoke_logcat = os.path.join(self.state_dir, "revoke-logcat.txt")
        for path in (self.hold_log, self.revoke_logcat):
            with open(path, "w", encoding="utf-8") as fh:
                fh.write("")

    def args(self, control_port=0, https=False, pid_alive="0"):
        return type(
            "Args",
            (),
            {
                "state_dir": self.state_dir,
                "sentinel_from": 0,
                "dns_from": 0,
                "doh_from": 0,
                "doh_conn_from": 0,
                "control_port": control_port,
                "https": https,
                "hold_log": self.hold_log,
                "revoke_logcat": self.revoke_logcat,
                "pid_alive": pid_alive,
            },
        )()

    def close(self):
        self._tmp.cleanup()


def run_phase(func, args):
    buf = io.StringIO()
    with contextlib.redirect_stdout(buf):
        func(args)
    results = []
    for line in buf.getvalue().splitlines():
        parts = line.split("\t")
        if len(parts) >= 2 and parts[0] in ("PASS", "FAIL", "SKIP"):
            results.append((parts[0], parts[1], parts[2] if len(parts) > 2 else ""))
    return results


def failed_names(results):
    return {name for status, name, _detail in results if status == "FAIL"}


def pass_names(results):
    return {name for status, name, _detail in results if status == "PASS"}


def result_of(results, name):
    for status, check_name, detail in results:
        if check_name == name:
            return status, detail
    return None


def assert_all_pass(results, label):
    bad = [(name, detail) for status, name, detail in results if status != "PASS"]
    assert not bad, "%s: expected all PASS, got failures: %s" % (label, bad)


def assert_fails_with(results, expected_name, label):
    failures = failed_names(results)
    assert expected_name in failures, (
        "%s: expected failure %s, got failures=%s" % (label, expected_name, sorted(failures))
    )


class FakeControl:
    def __init__(self, wg_text):
        self.wg_text = wg_text
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, fmt, *args):
                pass

            def do_GET(self):
                body = outer.wg_text.encode("utf-8") if self.path == "/wg" else b"not found\n"
                self.send_response(200 if self.path == "/wg" else 404)
                self.send_header("Content-Type", "text/plain")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.port = self.httpd.server_address[1]
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self.thread.start()

    def close(self):
        self.httpd.shutdown()
        self.httpd.server_close()


def wg_text(handshake_by_allowed_ip):
    """Builds `wg show wg0` output with monotonic timestamps per allowed IP."""
    peers = list(handshake_by_allowed_ip.items())
    lines = ["$ wg show wg0 latest-handshakes"]
    for index, (_allowed, ts) in enumerate(peers):
        key = ("KEY%029d" % index)
        assert len(key) == 32
        lines.append("%s\t%d" % (key, ts))
    lines.append("$ wg show wg0 dump")
    lines.append("PRIVKEY\tPUBKEY\t51820\toff")
    for index, (allowed, ts) in enumerate(peers):
        key = ("KEY%029d" % index)
        lines.append("%s\t(none)\t10.0.2.2:%d\t%s\t%d" % (key, 40000 + index, allowed, ts))
    return "\n".join(lines) + "\n"


# --------------------------------------------------------------------------- #
# Tests: common_leak_checks
# --------------------------------------------------------------------------- #


def test_common_good_entries_pass():
    entries = [
        sentinel_entry("direct-http", "/dt/host", remote="172.30.250.1"),
        sentinel_entry("direct-https", "/dt/https", remote="127.0.0.1"),
        sentinel_entry("tunnel-http", "/tt/host", remote="10.88.0.2"),
        sentinel_entry("tunnel-https", "/tt/https", remote="10.88.0.3"),
    ]
    buf = io.StringIO()
    with contextlib.redirect_stdout(buf):
        e2e_checks.common_leak_checks("T", entries, min_direct=2, min_tunnel=2)
    results = []
    for line in buf.getvalue().splitlines():
        parts = line.split("\t")
        if len(parts) >= 2:
            results.append((parts[0], parts[1], parts[2] if len(parts) > 2 else ""))
    assert_all_pass(results, "common good entries")
    assert "T-host-direct-sentinel-traffic" in pass_names(results)
    assert "T-host-tunnel-sentinel-traffic" in pass_names(results)


def _common(entries, **kwargs):
    buf = io.StringIO()
    with contextlib.redirect_stdout(buf):
        e2e_checks.common_leak_checks("T", entries, **kwargs)
    return [
        (p[0], p[1], p[2] if len(p) > 2 else "")
        for p in (line.split("\t") for line in buf.getvalue().splitlines())
        if len(p) >= 2
    ]


def test_direct_http_tt_path_fails():
    entries = [
        sentinel_entry("direct-http", "/tt/leak", remote="172.30.250.1"),
        sentinel_entry("tunnel-http", "/tt/ok", remote="10.88.0.2"),
    ]
    assert_fails_with(_common(entries, min_tunnel=1), "T-host-no-direct-tunnel-paths", "direct /tt/ http")


def test_direct_https_tt_path_fails():
    entries = [
        sentinel_entry("direct-https", "/tt/https-leak", remote="127.0.0.1"),
        sentinel_entry("tunnel-http", "/tt/ok", remote="10.88.0.2"),
    ]
    assert_fails_with(_common(entries, min_tunnel=1), "T-host-no-direct-tunnel-paths", "direct /tt/ https")


def test_tunnel_http_dt_path_fails():
    entries = [
        sentinel_entry("tunnel-http", "/dt/leak", remote="10.88.0.2"),
        sentinel_entry("tunnel-http", "/tt/ok", remote="10.88.0.2"),
    ]
    assert_fails_with(_common(entries, min_tunnel=1), "T-host-no-tunnel-direct-paths", "tunnel /dt/ http")


def test_tunnel_https_dt_path_fails():
    entries = [
        sentinel_entry("tunnel-https", "/dt/https-leak", remote="10.88.0.2"),
        sentinel_entry("tunnel-http", "/tt/ok", remote="10.88.0.2"),
    ]
    assert_fails_with(_common(entries, min_tunnel=1), "T-host-no-tunnel-direct-paths", "tunnel /dt/ https")


def test_tunnel_bad_remote_fails():
    entries = [
        sentinel_entry("tunnel-http", "/tt/ok", remote="10.88.0.99"),
        sentinel_entry("tunnel-http", "/tt/ok2", remote="10.88.0.2"),
    ]
    assert_fails_with(_common(entries, min_tunnel=1), "T-host-tunnel-remotes-allowed", "bad tunnel remote")


def test_direct_tunnel_range_remote_fails():
    entries = [
        sentinel_entry("direct-http", "/dt/ok", remote="10.88.0.2"),
        sentinel_entry("tunnel-http", "/tt/ok", remote="10.88.0.2"),
    ]
    assert_fails_with(_common(entries, min_tunnel=1), "T-host-direct-remotes-non-tunnel", "bad direct remote")


def test_unknown_server_fails():
    entries = [
        sentinel_entry("mystery-server", "/tt/ok", remote="10.88.0.2"),
        sentinel_entry("tunnel-http", "/tt/ok", remote="10.88.0.2"),
    ]
    assert_fails_with(_common(entries, min_tunnel=1), "T-host-known-sentinel-servers", "unknown server")


def test_proxy_header_stripping_checks():
    good = _common(
        [
            sentinel_entry("tunnel-http", "/tt/proxy-headers", remote="10.88.0.2"),
            sentinel_entry("tunnel-http", "/tt/relay-headers", remote="10.88.0.2"),
        ],
        min_tunnel=1,
    )
    assert_all_pass(good, "proxy header strip good")

    leaked_auth = _common(
        [
            sentinel_entry(
                "tunnel-http",
                "/tt/proxy-headers",
                remote="10.88.0.2",
                proxy_authorization_present=True,
                hop_by_hop_present=("proxy-authorization", "connection"),
            ),
            sentinel_entry("tunnel-http", "/tt/ok", remote="10.88.0.2"),
        ],
        min_tunnel=1,
    )
    assert_fails_with(
        leaked_auth,
        "T-host-origin-never-saw-proxy-authorization",
        "origin saw Proxy-Authorization",
    )

    leaked_pc = _common(
        [
            sentinel_entry(
                "tunnel-http",
                "/tt/proxy-headers",
                remote="10.88.0.2",
                proxy_connection_present=True,
                hop_by_hop_present=("proxy-connection",),
            ),
            sentinel_entry("tunnel-http", "/tt/ok", remote="10.88.0.2"),
        ],
        min_tunnel=1,
    )
    assert_fails_with(
        leaked_pc,
        "T-host-origin-never-saw-proxy-connection",
        "origin saw Proxy-Connection",
    )


def test_positive_counts_reject_empty():
    empty_tunnel = _common([sentinel_entry("direct-http", "/dt/x", remote="172.30.0.1")], min_tunnel=1)
    assert_fails_with(empty_tunnel, "T-host-tunnel-sentinel-traffic", "empty tunnel with min_tunnel")
    empty_direct = _common([sentinel_entry("tunnel-http", "/tt/x", remote="10.88.0.2")], min_direct=1)
    assert_fails_with(empty_direct, "T-host-direct-sentinel-traffic", "empty direct with min_direct")


# --------------------------------------------------------------------------- #
# Tests: phase functions
# --------------------------------------------------------------------------- #


def test_phase_d_positive_and_invariants():
    logs = TempLogs(
        [
            sentinel_entry("tunnel-http", "/tt/on-demand-up", remote="10.88.0.2"),
            sentinel_entry("tunnel-http", "/tt/on-demand-connect", remote="10.88.0.2"),
            sentinel_entry("tunnel-http", "/tt/on-demand-explicit", remote="10.88.0.2"),
        ]
    )
    try:
        assert_all_pass(run_phase(e2e_checks.phase_d, logs.args()), "phase_d good")
    finally:
        logs.close()

    empty = TempLogs([])
    try:
        res = run_phase(e2e_checks.phase_d, empty.args())
        assert_fails_with(res, "D-host-required-tunnel-paths", "phase_d empty")
        assert_fails_with(res, "D-host-tunnel-sentinel-traffic", "phase_d empty")
    finally:
        empty.close()

    latched = TempLogs(
        [
            sentinel_entry("tunnel-http", "/tt/on-demand-up", remote="10.88.0.2"),
            sentinel_entry("tunnel-http", "/tt/on-demand-connect", remote="10.88.0.2"),
            sentinel_entry("tunnel-http", "/tt/on-demand-explicit", remote="10.88.0.2"),
            sentinel_entry("tunnel-http", "/tt/latched", remote="10.88.0.2"),
        ]
    )
    try:
        assert_fails_with(
            run_phase(e2e_checks.phase_d, latched.args()),
            "D-host-latched-request-not-sent",
            "phase_d latched",
        )
    finally:
        latched.close()

    direct_leak = TempLogs(
        [
            sentinel_entry("tunnel-http", "/tt/on-demand-up", remote="10.88.0.2"),
            sentinel_entry("tunnel-http", "/tt/on-demand-connect", remote="10.88.0.2"),
            sentinel_entry("tunnel-http", "/tt/on-demand-explicit", remote="10.88.0.2"),
            sentinel_entry("direct-http", "/dt/stray", remote="172.30.0.1"),
        ]
    )
    try:
        assert_fails_with(
            run_phase(e2e_checks.phase_d, direct_leak.args()),
            "D-host-no-direct-traffic",
            "phase_d direct",
        )
    finally:
        direct_leak.close()


_PHASE_C_HTTPS_TUNNEL_PATHS = (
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
    "/tt/direct-align-vpn-on",
    "/tt/direct-align-vpn-after",
)

_PHASE_C_HTTPS_DIRECT_PATHS = (
    "/dt/direct-align-direct",
    "/dt/direct-align-after",
)


def _phase_c_good_entries(https=True):
    entries = [
        sentinel_entry("direct-http", "/dt/wv-direct", remote="172.30.250.1"),
        sentinel_entry("direct-http", "/dt/raw-direct-tunnel-off", remote="172.30.250.1"),
        sentinel_entry("direct-http", "/dt/raw-direct-feature-off", remote="172.30.250.1"),
        sentinel_entry("direct-http", "/dt/src-direct-ok", remote="172.30.250.1"),
        sentinel_entry("direct-http", "/dt/cronet-direct-off", remote="172.30.250.1"),
        sentinel_entry("tunnel-http", "/tt/wv-http", remote="10.88.0.2"),
        sentinel_entry("tunnel-http", "/tt/wv-ip", remote="10.88.0.2"),
        sentinel_entry("tunnel-http", "/tt/relay-shell", remote="10.88.0.2"),
        sentinel_entry("tunnel-http", "/tt/relay-headers", remote="10.88.0.2"),
        sentinel_entry("tunnel-http", "/tt/src-2001", remote="10.88.0.2"),
        sentinel_entry("tunnel-http", "/tt/src-2002", remote="10.88.0.2"),
        sentinel_entry("tunnel-http", "/tt/src-2003", remote="10.88.0.2"),
        sentinel_entry("tunnel-http", "/tt/gate-retry", remote="10.88.0.2"),
        sentinel_entry("tunnel-http", "/tt/raw-tunnel-http", remote="10.88.0.2"),
        sentinel_entry("tunnel-http", "/tt/raw-app-session", remote="10.88.0.2"),
        sentinel_entry("tunnel-http", "/tt/raw-after-session", remote="10.88.0.2"),
        sentinel_entry("tunnel-http", "/tt/raw-recovered", remote="10.88.0.2"),
        sentinel_entry("tunnel-http", "/tt/raw-reenabled", remote="10.88.0.2"),
        sentinel_entry("tunnel-http", "/tt/raw-reenabled-after-feature", remote="10.88.0.2"),
        sentinel_entry("tunnel-http", "/tt/src-direct-wv", remote="10.88.0.2"),
        sentinel_entry("tunnel-http", "/tt/cronet-derived", remote="10.88.0.2"),
    ]
    if https:
        for path in _PHASE_C_HTTPS_DIRECT_PATHS:
            entries.append(sentinel_entry("direct-https", path, remote="172.30.250.1"))
        for path in _PHASE_C_HTTPS_TUNNEL_PATHS:
            entries.append(sentinel_entry("tunnel-https", path, remote="10.88.0.2"))
    return entries


def test_phase_c_positive_and_leaks():
    logs = TempLogs(_phase_c_good_entries())
    try:
        assert_all_pass(run_phase(e2e_checks.phase_c, logs.args(https=True)), "phase_c good")
    finally:
        logs.close()

    empty = TempLogs([])
    try:
        res = run_phase(e2e_checks.phase_c, empty.args(https=True))
        assert_fails_with(res, "C-host-tunnel-webview-paths", "phase_c empty")
        assert_fails_with(res, "C-host-direct-webview-observed", "phase_c empty")
    finally:
        empty.close()

    with_dt = TempLogs(
        _phase_c_good_entries()
        + [sentinel_entry("tunnel-https", "/dt/leak", remote="10.88.0.2")]
    )
    try:
        assert_fails_with(
            run_phase(e2e_checks.phase_c, with_dt.args(https=True)),
            "C-host-no-tunnel-direct-paths",
            "phase_c tunnel /dt/",
        )
    finally:
        with_dt.close()

    # The relay header-strip check must fail on any surviving hop-by-hop header (TE/Keep-Alive/
    # Trailer/Transfer-Encoding/Upgrade) or proxy header, not just the proxy headers.
    for leaked in (["keep-alive"], ["te"], ["trailer"]):
        relay_leak = TempLogs([
            dict(e, hop_by_hop_present=leaked)
            if e.get("path") == "/tt/relay-headers"
            else e
            for e in _phase_c_good_entries()
        ])
        try:
            assert_fails_with(
                run_phase(e2e_checks.phase_c, relay_leak.args(https=True)),
                "C-host-relay-header-strip-observed",
                "phase_c relay hop-by-hop %s leaked" % leaked,
            )
        finally:
            relay_leak.close()
    for field in ("proxy_authorization_present", "proxy_connection_present"):
        relay_leak = TempLogs([
            dict(e, **{field: True})
            if e.get("path") == "/tt/relay-headers"
            else e
            for e in _phase_c_good_entries()
        ])
        try:
            assert_fails_with(
                run_phase(e2e_checks.phase_c, relay_leak.args(https=True)),
                "C-host-relay-header-strip-observed",
                "phase_c relay %s leaked" % field,
            )
        finally:
            relay_leak.close()


def test_phase_c_global_mode_and_fail_closed_checks():
    # HTTPS-off runs only require the HTTP paths.
    logs = TempLogs(_phase_c_good_entries(https=False))
    try:
        assert_all_pass(
            run_phase(e2e_checks.phase_c, logs.args(https=False)),
            "phase_c good (https off)",
        )
    finally:
        logs.close()

    # Missing global-mode paths must fail the required-path checks.
    missing_wv = TempLogs(
        [e for e in _phase_c_good_entries() if e.get("path") != "/tt/src-direct-wv"]
    )
    try:
        res = run_phase(e2e_checks.phase_c, missing_wv.args(https=True))
        assert_fails_with(res, "C-host-tunnel-webview-paths", "phase_c missing /tt/src-direct-wv")
    finally:
        missing_wv.close()
    missing_direct = TempLogs(
        [e for e in _phase_c_good_entries() if e.get("path") != "/dt/src-direct-ok"]
    )
    try:
        res = run_phase(e2e_checks.phase_c, missing_direct.args(https=True))
        assert_fails_with(
            res,
            "C-host-direct-webview-observed",
            "phase_c missing /dt/src-direct-ok",
        )
    finally:
        missing_direct.close()

    # Any fail-closed path that leaks to EITHER sentinel must fail its absence check.
    forbidden_cases = [
        ("C-host-dead-tunnel-webview-absent", "tunnel-http", "/tt/wv-dead"),
        ("C-host-dead-tunnel-webview-absent", "direct-http", "/tt/wv-dead-raw"),
        ("C-host-raw-down-tunnel-absent", "direct-http", "/tt/raw-dead"),
        ("C-host-raw-down-tunnel-absent", "tunnel-http", "/tt/raw-https-dead"),
        ("C-host-no-profile-webview-absent", "direct-http", "/tt/raw-no-profile"),
        ("C-host-no-profile-webview-absent", "tunnel-http", "/tt/wv-no-profile"),
        ("C-host-fail-closed-cronet-absent", "tunnel-http", "/tt/cronet-down"),
        ("C-host-fail-closed-cronet-absent", "direct-http", "/tt/cronet-no-active"),
    ]
    for check_name, server_kind, path in forbidden_cases:
        remote = "10.88.0.2" if server_kind.startswith("tunnel") else "172.30.250.1"
        leak = TempLogs(
            _phase_c_good_entries() + [sentinel_entry(server_kind, path, remote=remote)]
        )
        try:
            assert_fails_with(
                run_phase(e2e_checks.phase_c, leak.args(https=True)),
                check_name,
                "phase_c fail-closed leak %s on %s" % (path, server_kind),
            )
        finally:
            leak.close()

    # Raw WebView direct sentinel must be observed on both HTTP and (when HTTPS) paths.
    no_direct_align = TempLogs(
        [
            e
            for e in _phase_c_good_entries()
            if e.get("path") != "/dt/direct-align-direct"
        ]
    )
    try:
        assert_fails_with(
            run_phase(e2e_checks.phase_c, no_direct_align.args(https=True)),
            "C-host-direct-webview-observed",
            "phase_c missing /dt/direct-align-direct",
        )
    finally:
        no_direct_align.close()


def _phase_b_entries():
    tunnel_paths = [
        "/tt/okhttp-host",
        "/tt/okhttp-ip",
        "/tt/okhttp-https",
        "/tt/okhttp-https-ip",
        "/tt/source-vpn",
        "/tt/source-vpn-back",
        "/tt/switch-on",
        "/tt/target-on",
        "/tt/target-ext",
        "/tt/profile-b",
        "/tt/profile-a",
        "/tt/after-switch",
        "/tt/dns-override",
        "/tt/tunnel-dns",
        "/tt/prebuilt-client-new",
        "/tt/proxy-headers",
        "/tt/ext-bare-http",
        "/tt/ext-bare-https",
        "/tt/app-doh",
    ]
    entries = [
        sentinel_entry("tunnel-http", path, remote="10.88.0.2") for path in tunnel_paths
    ]
    entries.append(
        sentinel_entry(
            "tunnel-http",
            "/tt/slow",
            remote="10.88.0.2",
            query="delay_ms=4000&cid=profile-switch-inflight",
        )
    )
    entries.append(sentinel_entry("tunnel-http", "/tt/profile-b", remote="10.88.0.3"))
    entries.append(sentinel_entry("tunnel-http", "/tt/dns-override", remote="10.88.0.4"))
    direct_paths = [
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
    entries.extend(
        sentinel_entry("direct-http", path, remote="172.30.250.1") for path in direct_paths
    )
    entries.extend(
        sentinel_entry("direct-https", path, remote="172.30.250.1")
        for path in direct_https_paths()
    )
    return entries


def direct_https_paths():
    return ["/dt/direct-https-host", "/dt/direct-https-ip"]


def _phase_b_args(logs, control_port):
    args = logs.args(control_port=control_port, https=True)
    return args


def test_phase_b_positive_and_leaks():
    wg_ok = FakeControl(wg_text({"10.88.0.2/32": 1700000100, "10.88.0.3/32": 1700000101}))
    base_dns = [dns_entry("tunnel.test", listener="tunnel")]
    base_doh = [doh_query_entry("appdoh.test")]
    base_doh_conn = [doh_conn_entry("tls_ok")]
    try:
        logs = TempLogs(_phase_b_entries(), base_dns, base_doh, base_doh_conn)
        try:
            assert_all_pass(
                run_phase(e2e_checks.phase_b, _phase_b_args(logs, wg_ok.port)),
                "phase_b good",
            )
        finally:
            logs.close()

        empty = TempLogs([])
        try:
            res = run_phase(e2e_checks.phase_b, _phase_b_args(empty, wg_ok.port))
            assert_fails_with(res, "B-host-tunnel-sentinel-traffic", "phase_b empty")
            assert_fails_with(res, "B-host-direct-sentinel-traffic", "phase_b empty")
            assert_fails_with(res, "B-host-required-tunnel-paths", "phase_b empty")
            assert_fails_with(res, "B-host-required-direct-paths", "phase_b empty")
            assert_fails_with(res, "B-host-appdoh-full-path", "phase_b empty")
            assert_fails_with(
                res, "B-host-appdoh-tunnel-side-dial-no-underlay-leak", "phase_b empty"
            )
            assert_fails_with(res, "B-host-proxy-header-strip-observed", "phase_b empty")
        finally:
            empty.close()

        direct_leak = TempLogs(
            _phase_b_entries() + [sentinel_entry("direct-http", "/tt/leak", remote="172.30.0.1")],
            base_dns,
            base_doh,
            base_doh_conn,
        )
        try:
            assert_fails_with(
                run_phase(e2e_checks.phase_b, _phase_b_args(direct_leak, wg_ok.port)),
                "B-host-no-direct-tunnel-paths",
                "phase_b direct /tt/",
            )
        finally:
            direct_leak.close()

        forbidden = TempLogs(
            _phase_b_entries()
            + [sentinel_entry("tunnel-http", "/tt/prebuilt-client", remote="10.88.0.2")],
            base_dns,
            base_doh,
            base_doh_conn,
        )
        try:
            assert_fails_with(
                run_phase(e2e_checks.phase_b, _phase_b_args(forbidden, wg_ok.port)),
                "B-host-fail-closed-paths-absent",
                "phase_b forbidden /tt/prebuilt-client",
            )
        finally:
            forbidden.close()
    finally:
        wg_ok.close()


def test_phase_b_proxy_header_strip_requires_no_hop_by_hop():
    wg_ok = FakeControl(wg_text({"10.88.0.2/32": 1700000100, "10.88.0.3/32": 1700000101}))
    base_dns = [dns_entry("tunnel.test", listener="tunnel")]

    def run(entries):
        logs = TempLogs(entries, base_dns, [doh_query_entry("appdoh.test")],
                        [doh_conn_entry("tls_ok")])
        try:
            return run_phase(e2e_checks.phase_b, _phase_b_args(logs, wg_ok.port))
        finally:
            logs.close()

    try:
        for leaked in (["keep-alive"], ["te"], ["trailer"], ["transfer-encoding"]):
            entries = [
                dict(e, hop_by_hop_present=leaked)
                if e.get("path") == "/tt/proxy-headers"
                else e
                for e in _phase_b_entries()
            ]
            assert_fails_with(
                run(entries),
                "B-host-proxy-header-strip-observed",
                "phase_b proxy hop-by-hop %s leaked" % leaked,
            )

        # Proxy-Authorization/Proxy-Connection are still checked independently.
        for field in ("proxy_authorization_present", "proxy_connection_present"):
            entries = [
                dict(e, **{field: True})
                if e.get("path") == "/tt/proxy-headers"
                else e
                for e in _phase_b_entries()
            ]
            assert_fails_with(
                run(entries),
                "B-host-proxy-header-strip-observed",
                "phase_b proxy %s leaked" % field,
            )

        # The stock fixture has no hop-by-hop headers and passes.
        assert_all_pass(run(_phase_b_entries()), "phase_b proxy strip good")
    finally:
        wg_ok.close()


def test_phase_b_extension_bare_client_checks():
    """The bare-OkHttp extension coverage is not vacuous: missing positive paths, a leaked
    caller Proxy-Authorization, a wrong tunnel remote, or a fail-closed armed/stopped request
    reaching any sentinel must each fail the phase-B checks."""
    wg_ok = FakeControl(wg_text({"10.88.0.2/32": 1700000100, "10.88.0.3/32": 1700000101}))
    base_dns = [dns_entry("tunnel.test", listener="tunnel")]
    base_doh = [doh_query_entry("appdoh.test")]
    base_doh_conn = [doh_conn_entry("tls_ok")]

    def run(entries):
        logs = TempLogs(entries, base_dns, base_doh, base_doh_conn)
        try:
            return run_phase(e2e_checks.phase_b, _phase_b_args(logs, wg_ok.port))
        finally:
            logs.close()

    try:
        # Missing extension positive paths fail the required-path checks.
        missing_direct = [
            e for e in _phase_b_entries() if e.get("path") != "/dt/ext-bare-disabled"
        ]
        assert_fails_with(
            run(missing_direct),
            "B-host-required-direct-paths",
            "phase_b extension missing /dt/ext-bare-disabled",
        )
        missing_tunnel = [
            e for e in _phase_b_entries() if e.get("path") != "/tt/ext-bare-http"
        ]
        res = run(missing_tunnel)
        assert_fails_with(
            res, "B-host-required-tunnel-paths", "phase_b extension missing /tt/ext-bare-http"
        )
        assert_fails_with(
            res,
            "B-host-extension-bare-tunnel-remotes",
            "phase_b extension missing /tt/ext-bare-http",
        )

        # Caller Proxy-Authorization reaching the origin fails the positive strip check (and
        # the generic origin-never-saw-proxy-authorization invariant).
        leaked_headers = [
            dict(e, proxy_authorization_present=True)
            if e.get("path") == "/tt/ext-bare-http"
            else e
            for e in _phase_b_entries()
        ]
        res = run(leaked_headers)
        assert_fails_with(
            res,
            "B-host-extension-bare-header-strip-observed",
            "phase_b extension caller Proxy-Authorization leaked",
        )
        assert_fails_with(
            res,
            "B-host-origin-never-saw-proxy-authorization",
            "phase_b extension caller Proxy-Authorization leaked",
        )

        # Hop-by-hop headers (TE/Keep-Alive/...) reaching the origin fail too, even when the
        # proxy headers themselves were stripped.
        leaked_hop = [
            dict(e, hop_by_hop_present=["te"])
            if e.get("path") == "/tt/ext-bare-http"
            else e
            for e in _phase_b_entries()
        ]
        res = run(leaked_hop)
        assert_fails_with(
            res,
            "B-host-extension-bare-header-strip-observed",
            "phase_b extension hop-by-hop leaked",
        )

        # Missing direct-https positive traffic is not vacuous.
        missing_https = [
            e
            for e in _phase_b_entries()
            if e.get("path") != "/dt/direct-https-host"
        ]
        assert_fails_with(
            run(missing_https),
            "B-host-required-direct-paths",
            "phase_b direct-https missing",
        )

        # A tunnel entry from an unexpected remote fails the 10.88.0.2 extension remote check.
        wrong_remote = [
            dict(e, remote="10.88.0.3") if e.get("path") == "/tt/ext-bare-http" else e
            for e in _phase_b_entries()
        ]
        assert_fails_with(
            run(wrong_remote),
            "B-host-extension-bare-tunnel-remotes",
            "phase_b extension wrong remote",
        )

        # A fail-closed armed/stopped request that reached either sentinel fails.
        for path, server_kind in (
            ("/dt/ext-bare-armed", "direct-http"),
            ("/tt/ext-bare-armed", "tunnel-http"),
            ("/dt/ext-bare-stopped", "direct-http"),
            ("/tt/ext-bare-stopped", "tunnel-http"),
        ):
            remote = "10.88.0.2" if server_kind.startswith("tunnel") else "172.30.250.1"
            leaked = _phase_b_entries() + [sentinel_entry(server_kind, path, remote=remote)]
            assert_fails_with(
                run(leaked),
                "B-host-extension-bare-fail-closed-absent",
                "phase_b extension forbidden path %s leaked" % path,
            )
    finally:
        wg_ok.close()


def test_phase_a_vacuity_and_blocked():
    wg_zero = FakeControl(wg_text({"10.88.0.2/32": 0, "10.88.0.3/32": 0}))
    try:
        logs = TempLogs([], [dns_entry("direct.test", listener="system")])
        try:
            assert_all_pass(
                run_phase(e2e_checks.phase_a, logs.args(control_port=wg_zero.port)),
                "phase_a good",
            )
        finally:
            logs.close()

        empty = TempLogs([])
        try:
            res = run_phase(e2e_checks.phase_a, empty.args(control_port=wg_zero.port))
            assert_fails_with(res, "A-host-direct-dns-queried", "phase_a empty dns")
            assert_fails_with(res, "A-host-direct-dns-system-listener", "phase_a empty dns")
        finally:
            empty.close()

        direct_leak = TempLogs(
            [sentinel_entry("direct-http", "/dt/ungranted", remote="172.30.0.1")],
            [dns_entry("direct.test", listener="system")],
        )
        try:
            assert_fails_with(
                run_phase(e2e_checks.phase_a, direct_leak.args(control_port=wg_zero.port)),
                "A-host-direct-traffic-blocked-by-lnp",
                "phase_a direct sentinel hit",
            )
        finally:
            direct_leak.close()

        tunnel_leak = TempLogs(
            [sentinel_entry("tunnel-http", "/tt/stray", remote="10.88.0.2")],
            [dns_entry("direct.test", listener="system")],
        )
        try:
            assert_fails_with(
                run_phase(e2e_checks.phase_a, tunnel_leak.args(control_port=wg_zero.port)),
                "A-host-no-tunnel-traffic",
                "phase_a tunnel traffic",
            )
        finally:
            tunnel_leak.close()

        peer_query = TempLogs(
            [],
            [dns_entry("direct.test", listener="system"), dns_entry("peer.local")],
        )
        try:
            assert_fails_with(
                run_phase(e2e_checks.phase_a, peer_query.args(control_port=wg_zero.port)),
                "A-host-no-peer-local-dns",
                "phase_a peer.local query",
            )
        finally:
            peer_query.close()
    finally:
        wg_zero.close()


def test_phase_f_g_positive_and_exact_paths():
    logs = TempLogs(
        [sentinel_entry("tunnel-http", "/tt/regrant", remote="10.88.0.2")]
    )
    try:
        assert_all_pass(run_phase(e2e_checks.phase_f, logs.args()), "phase_f good")
    finally:
        logs.close()

    empty = TempLogs([])
    try:
        assert_fails_with(
            run_phase(e2e_checks.phase_f, empty.args()),
            "F-host-tunnel-regrant-observed",
            "phase_f empty",
        )
        assert_fails_with(
            run_phase(e2e_checks.phase_g, empty.args()),
            "G-host-tunnel-regrant-observed",
            "phase_g empty",
        )
    finally:
        empty.close()

    # The old check accepted `/tt/regrant-after-refresh` alone (startswith `/tt/regrant`);
    # phase G must require the exact `/tt/regrant-fresh` path too.
    only_after = TempLogs(
        [sentinel_entry("tunnel-http", "/tt/regrant-after-refresh", remote="10.88.0.2")]
    )
    try:
        assert_fails_with(
            run_phase(e2e_checks.phase_g, only_after.args()),
            "G-host-tunnel-regrant-observed",
            "phase_g only after-refresh",
        )
    finally:
        only_after.close()

    old_style = TempLogs(
        [
            sentinel_entry("tunnel-http", "/tt/regrant", remote="10.88.0.2"),
            sentinel_entry("tunnel-http", "/tt/regrant-after-refresh", remote="10.88.0.2"),
        ]
    )
    try:
        assert_fails_with(
            run_phase(e2e_checks.phase_g, old_style.args()),
            "G-host-tunnel-regrant-observed",
            "phase_g missing exact fresh path",
        )
    finally:
        old_style.close()

    good = TempLogs(
        [
            sentinel_entry("tunnel-http", "/tt/regrant-fresh", remote="10.88.0.2"),
            sentinel_entry("tunnel-http", "/tt/regrant-after-refresh", remote="10.88.0.2"),
        ]
    )
    try:
        assert_all_pass(run_phase(e2e_checks.phase_g, good.args()), "phase_g good")
    finally:
        good.close()

    direct_leak = TempLogs(
        [
            sentinel_entry("tunnel-http", "/tt/regrant-fresh", remote="10.88.0.2"),
            sentinel_entry("tunnel-http", "/tt/regrant-after-refresh", remote="10.88.0.2"),
            sentinel_entry("direct-http", "/tt/leak", remote="172.30.0.1"),
        ]
    )
    try:
        assert_fails_with(
            run_phase(e2e_checks.phase_g, direct_leak.args()),
            "G-host-no-direct-tunnel-paths",
            "phase_g direct /tt/",
        )
        assert_fails_with(
            run_phase(e2e_checks.phase_g, direct_leak.args()),
            "G-host-no-direct-traffic",
            "phase_g direct traffic",
        )
    finally:
        direct_leak.close()


def test_phase_b_appdoh_rejects_system_dns_and_vacuity():
    wg_ok = FakeControl(wg_text({"10.88.0.2/32": 1700000100, "10.88.0.3/32": 1700000101}))
    base_entries = _phase_b_entries()
    base_dns = [dns_entry("tunnel.test", listener="tunnel")]
    dial_name = "B-host-appdoh-tunnel-side-dial-no-underlay-leak"
    full_name = "B-host-appdoh-full-path"
    try:
        # Full path: tunnel-remote query + tunnel sentinel marker, no DNS listener saw appdoh.test.
        full = TempLogs(base_entries, base_dns, [doh_query_entry("appdoh.test")],
                        [doh_conn_entry("tls_ok")])
        try:
            results = run_phase(e2e_checks.phase_b, _phase_b_args(full, wg_ok.port))
            assert_all_pass(results, "phase_b appdoh full path")
            assert result_of(results, full_name)[0] == "PASS"
            assert result_of(results, dial_name)[0] == "PASS"
        finally:
            full.close()

        # Dial-only: a tunnel-side DoH connection attempt (TLS handshake failed), no query, no
        # marker. The full-path claim must be an explicit limited SKIP (never PASS); the separate
        # tunnel-side-dial/no-underlay-leak check PASSes.
        fallback_entries = [e for e in base_entries if e.get("path") != "/tt/app-doh"]
        fallback = TempLogs(fallback_entries, base_dns, [],
                            [doh_conn_entry("accept"), doh_conn_entry("tls_error")])
        try:
            results = run_phase(e2e_checks.phase_b, _phase_b_args(fallback, wg_ok.port))
            bad = [(name, detail) for status, name, detail in results if status == "FAIL"]
            assert not bad, "phase_b appdoh dial-only must not FAIL: %s" % bad
            status, detail = result_of(results, full_name)
            assert status == "SKIP", "dial-only full-path must be SKIP, got %s: %s" % (
                status,
                detail,
            )
            assert "dial-only" in detail, "SKIP detail must say dial-only: %s" % detail
            assert full_name not in pass_names(results), "dial-only must not claim full path"
            assert result_of(results, dial_name)[0] == "PASS"
            assert "tunnel_side_evidence=True" in result_of(results, dial_name)[1]
        finally:
            fallback.close()

        # A query from a non-tunnel remote is an underlay leak, never a full-path resolution.
        foreign_query = TempLogs(
            base_entries,
            base_dns,
            [doh_query_entry("appdoh.test", remote="172.30.250.1")],
            [doh_conn_entry("tls_ok")],
        )
        try:
            results = run_phase(e2e_checks.phase_b, _phase_b_args(foreign_query, wg_ok.port))
            assert_fails_with(results, full_name, "appdoh foreign-remote query")
            assert_fails_with(results, dial_name, "appdoh foreign-remote query underlay")
        finally:
            foreign_query.close()

        # A DoH connection from a non-tunnel remote is underlay connection evidence and fails the
        # no-underlay-leak check.
        foreign_conn = TempLogs(
            base_entries,
            base_dns,
            [doh_query_entry("appdoh.test")],
            [doh_conn_entry("tls_ok"), doh_conn_entry("accept", remote="172.30.250.1")],
        )
        try:
            results = run_phase(e2e_checks.phase_b, _phase_b_args(foreign_conn, wg_ok.port))
            assert_fails_with(results, dial_name, "appdoh non-tunnel conn underlay")
        finally:
            foreign_conn.close()

        # A system DNS query for appdoh.test is an underlay leak even if the tunnel attempt
        # happened too.
        system_leak = TempLogs(
            base_entries,
            base_dns + [dns_entry("appdoh.test", listener="system")],
            [doh_query_entry("appdoh.test")],
            [doh_conn_entry("tls_ok")],
        )
        try:
            results = run_phase(e2e_checks.phase_b, _phase_b_args(system_leak, wg_ok.port))
            assert_fails_with(results, "B-host-appdoh-no-system-dns", "appdoh system dns leak")
            assert_fails_with(results, dial_name, "appdoh system dns leak underlay")
        finally:
            system_leak.close()

        # The tunnel/profile DNS listener answering appdoh.test means the selected app DoH was
        # not used.
        profile_leak = TempLogs(
            base_entries,
            base_dns + [dns_entry("appdoh.test", listener="tunnel")],
            [doh_query_entry("appdoh.test")],
            [doh_conn_entry("tls_ok")],
        )
        try:
            results = run_phase(e2e_checks.phase_b, _phase_b_args(profile_leak, wg_ok.port))
            assert_fails_with(results, "B-host-appdoh-no-profile-dns", "appdoh profile dns")
            assert_fails_with(results, dial_name, "appdoh profile dns underlay")
        finally:
            profile_leak.close()

        # Full-path claim (DoH query observed) without the tunnel marker must fail, while the
        # tunnel-side dial/underlay check stays green (evidence is genuine, just incomplete).
        no_marker_entries = [e for e in base_entries if e.get("path") != "/tt/app-doh"]
        no_marker = TempLogs(no_marker_entries, base_dns, [doh_query_entry("appdoh.test")],
                             [doh_conn_entry("tls_ok")])
        try:
            results = run_phase(e2e_checks.phase_b, _phase_b_args(no_marker, wg_ok.port))
            assert_fails_with(results, full_name, "appdoh query without marker")
            assert result_of(results, dial_name)[0] == "PASS"
        finally:
            no_marker.close()

        # No DoH evidence at all fails both the full-path and the tunnel-side evidence checks.
        no_evidence = TempLogs(no_marker_entries, base_dns, [], [])
        try:
            results = run_phase(e2e_checks.phase_b, _phase_b_args(no_evidence, wg_ok.port))
            assert_fails_with(results, full_name, "appdoh vacuity")
            assert_fails_with(results, dial_name, "appdoh vacuity dial")
        finally:
            no_evidence.close()
    finally:
        wg_ok.close()


# --- underlay pcap fixtures ---------------------------------------------------


def _pcap_dns_query(name):
    qname = b"".join(bytes([len(p)]) + p.encode() for p in name.split(".")) + b"\x00"
    return struct.pack("!HHHHHH", 0x1234, 0x0100, 1, 0, 0, 0) + qname + struct.pack("!HH", 1, 1)


def _eth_ipv4(proto, src, dst, sport, dport, payload=b""):
    src_b = socket.inet_aton(src)
    dst_b = socket.inet_aton(dst)
    if proto == "tcp":
        proto_num = 6
        l4 = struct.pack("!HHIIBBHHH", sport, dport, 0, 0, 0x50, 0x10, 65535, 0, 0) + payload
    else:
        proto_num = 17
        l4 = struct.pack("!HHHH", sport, dport, 8 + len(payload), 0) + payload
    total = 20 + len(l4)
    ip = struct.pack(
        "!BBHHHBBH4s4s", 0x45, 0, total, 1, 0, 64, proto_num, 0, src_b, dst_b
    )
    return b"\x00" * 12 + struct.pack("!H", 0x0800) + ip + l4


def _write_pcap(path, frames):
    import struct as _struct

    with open(path, "wb") as fh:
        fh.write(_struct.pack("<IHHiIII", 0xA1B2C3D4, 2, 4, 0, 0, 65535, 1))
        for i, frame in enumerate(frames):
            ts = 1700000000 + i
            fh.write(_struct.pack("<IIII", ts, 0, len(frame), len(frame)))
            fh.write(frame)


def _pcap_args(state_dir, path, http_port=18080, wg_port=51820, provider_ips=None):
    return type(
        "PcapArgs",
        (),
        {
            "pcap": path,
            "provider_ip": ["1.12.12.12", "120.53.53.53"]
            if provider_ips is None
            else list(provider_ips),
            "emulator_host": "10.0.2.2",
            "http_port": http_port,
            "wg_port": wg_port,
            "appdoh_host": "appdoh.test",
        },
    )()


def _run_pcap(path, provider_ips=None):
    buf = io.StringIO()
    with contextlib.redirect_stdout(buf):
        e2e_checks.cmd_underlay_pcap(
            _pcap_args(os.path.dirname(path), path, provider_ips=provider_ips)
        )
    return [
        (p[0], p[1], p[2] if len(p) > 2 else "")
        for p in (line.split("\t") for line in buf.getvalue().splitlines())
        if len(p) >= 2
    ]


def test_underlay_pcap_checks():
    tmp = tempfile.TemporaryDirectory(prefix="vpn-e2e-pcap-selftest-")
    try:
        good = os.path.join(tmp.name, "good.pcap")
        _write_pcap(
            good,
            [
                _eth_ipv4("tcp", "10.0.2.15", "10.0.2.2", 41000, 18080),
                _eth_ipv4("udp", "10.0.2.15", "10.0.2.2", 41001, 51820, b"\x01\x00"),
                _eth_ipv4("udp", "10.0.2.15", "10.0.2.3", 41002, 53,
                          _pcap_dns_query("direct.test")),
            ],
        )
        assert_all_pass(_run_pcap(good), "underlay pcap good")

        leak = os.path.join(tmp.name, "leak.pcap")
        _write_pcap(
            leak,
            [
                _eth_ipv4("tcp", "10.0.2.15", "10.0.2.2", 41000, 18080),
                _eth_ipv4("udp", "10.0.2.15", "10.0.2.2", 41001, 51820, b"\x01\x00"),
                _eth_ipv4("udp", "10.0.2.15", "10.0.2.3", 41002, 53,
                          _pcap_dns_query("direct.test")),
                _eth_ipv4("tcp", "10.0.2.15", "1.12.12.12", 41003, 443, b"\x16\x03\x01"),
            ],
        )
        res = _run_pcap(leak)
        assert_fails_with(res, "underlay-pcap-no-provider-packets", "underlay provider tcp")
        assert_fails_with(res, "underlay-pcap-no-provider-tcp443", "underlay provider tcp443")

        dns_leak = os.path.join(tmp.name, "dnsleak.pcap")
        _write_pcap(
            dns_leak,
            [
                _eth_ipv4("tcp", "10.0.2.15", "10.0.2.2", 41000, 18080),
                _eth_ipv4("udp", "10.0.2.15", "10.0.2.2", 41001, 51820, b"\x01\x00"),
                _eth_ipv4("udp", "10.0.2.15", "10.0.2.3", 41002, 53,
                          _pcap_dns_query("direct.test")),
                _eth_ipv4("udp", "10.0.2.15", "10.0.2.3", 41004, 53,
                          _pcap_dns_query("appdoh.test")),
            ],
        )
        assert_fails_with(
            _run_pcap(dns_leak), "underlay-pcap-no-appdoh-dns", "underlay appdoh dns"
        )

        # Positive controls must fail on an empty capture (no vacuous pass).
        empty = os.path.join(tmp.name, "empty.pcap")
        _write_pcap(empty, [])
        res = _run_pcap(empty)
        assert_fails_with(res, "underlay-pcap-readable", "empty pcap")
        assert_fails_with(
            res, "underlay-pcap-positive-control-direct-tcp", "empty pcap direct control"
        )
        assert_fails_with(
            res, "underlay-pcap-positive-control-tunnel-wg", "empty pcap wg control"
        )
        assert_fails_with(
            res, "underlay-pcap-positive-control-dns", "empty pcap dns control"
        )

        # A capture cut off mid-record (truncated trailing pcap record) must fail the readable
        # check with re-capture advice even though complete records parsed.
        truncated = os.path.join(tmp.name, "truncated.pcap")
        _write_pcap(
            truncated,
            [
                _eth_ipv4("tcp", "10.0.2.15", "10.0.2.2", 41000, 18080),
                _eth_ipv4("udp", "10.0.2.15", "10.0.2.2", 41001, 51820, b"\x01\x00"),
                _eth_ipv4("udp", "10.0.2.15", "10.0.2.3", 41002, 53,
                          _pcap_dns_query("direct.test")),
            ],
        )
        with open(truncated, "ab") as fh:
            # Record header announcing 64 captured bytes, but only 5 bytes follow (cut off).
            fh.write(struct.pack("<IIII", 1700000010, 0, 64, 64))
            fh.write(b"\x00\x01\x02\x03\x04")
        res = _run_pcap(truncated)
        assert_fails_with(res, "underlay-pcap-readable", "truncated pcap")
        status, detail = result_of(res, "underlay-pcap-readable")
        assert "truncated=1" in detail and "re-capture" in detail, detail
        assert_fails_with(
            res, "underlay-pcap-positive-control-direct-tcp", "truncated pcap direct control"
        )
        assert_fails_with(
            res, "underlay-pcap-no-provider-packets", "truncated pcap provider check"
        )

        # A partial trailing record header (1..15 bytes) is truncation too.
        partial_hdr = os.path.join(tmp.name, "partial-header.pcap")
        _write_pcap(
            partial_hdr,
            [
                _eth_ipv4("tcp", "10.0.2.15", "10.0.2.2", 41000, 18080),
                _eth_ipv4("udp", "10.0.2.15", "10.0.2.2", 41001, 51820, b"\x01\x00"),
                _eth_ipv4("udp", "10.0.2.15", "10.0.2.3", 41002, 53,
                          _pcap_dns_query("direct.test")),
            ],
        )
        with open(partial_hdr, "ab") as fh:
            fh.write(b"\x01\x02\x03\x04\x05")
        assert_fails_with(
            _run_pcap(partial_hdr), "underlay-pcap-readable", "partial trailing header"
        )

        # Empty provider-ip set makes the provider-leak checks vacuous: must fail explicitly
        # (and the no-provider checks must fail too, not pass on an empty set).
        res = _run_pcap(good, provider_ips=[])
        assert_fails_with(
            res, "underlay-pcap-provider-ips-provided", "empty provider ip set"
        )
        assert_fails_with(
            res, "underlay-pcap-no-provider-packets", "empty provider ip set no-provider"
        )
        assert_fails_with(
            res, "underlay-pcap-no-provider-tcp443", "empty provider ip set tcp443"
        )
    finally:
        tmp.cleanup()


# --------------------------------------------------------------------------- #
# Tests: lab server zone / port contract
# --------------------------------------------------------------------------- #


def test_lab_doh_provider_matches_catalog():
    import re as _re

    repo = os.path.abspath(os.path.join(HERE, "..", "..", ".."))
    catalog = open(
        os.path.join(
            repo, "core/vpn/src/main/java/komikun/vpn/config/DohProviderCatalog.kt"
        ),
        encoding="utf-8",
    ).read()
    providers = open(
        os.path.join(
            repo, "core/common/src/main/kotlin/eu/kanade/tachiyomi/network/DohProviders.kt"
        ),
        encoding="utf-8",
    ).read()
    lab_sh = open(os.path.join(HERE, "..", "lab.sh"), encoding="utf-8").read()
    entrypoint = open(os.path.join(HERE, "..", "lab", "entrypoint.sh"), encoding="utf-8").read()

    m = _re.search(r"const val PREF_DOH_DNSPOD\s*=\s*(\d+)", providers)
    assert m, "PREF_DOH_DNSPOD constant not found in DohProviders.kt"
    catalog_id = int(m.group(1))
    block_match = _re.search(
        r"id\s*=\s*PREF_DOH_DNSPOD,\s*serverName\s*=\s*\"([^\"]+)\",\s*"
        r"pathAndQuery\s*=\s*\"([^\"]+)\",\s*"
        r"bootstrapIpv4\s*=\s*listOf\(([^)]*)\),\s*"
        r"bootstrapIpv6\s*=\s*([^,]+),",
        catalog,
    )
    assert block_match, "PREF_DOH_DNSPOD descriptor block not found in DohProviderCatalog.kt"
    server_name = block_match.group(1)
    path_and_query = block_match.group(2)
    bootstrap_v4 = _re.findall(r"\"([^\"]+)\"", block_match.group(3))
    bootstrap_v6 = block_match.group(4).strip()
    assert bootstrap_v6 == "emptyList()", (
        "lab DoH provider must have no IPv6 bootstrap entries; got %s" % bootstrap_v6
    )

    def lab_var(name):
        mm = _re.search(r'^%s="?([^"\r\n]*)"?\s*$' % _re.escape(name), lab_sh, _re.M)
        assert mm, "lab.sh missing %s" % name
        return mm.group(1).strip()

    assert int(lab_var("LAB_DOH_PROVIDER_ID")) == catalog_id, (
        "lab DoH provider id %s != catalog PREF_DOH_DNSPOD %d"
        % (lab_var("LAB_DOH_PROVIDER_ID"), catalog_id)
    )
    assert lab_var("LAB_DOH_SERVER_NAME") == server_name
    assert lab_var("LAB_DOH_BOOTSTRAP_IPS").split() == bootstrap_v4, (
        "lab bootstrap IPs %r != catalog %r"
        % (lab_var("LAB_DOH_BOOTSTRAP_IPS").split(), bootstrap_v4)
    )
    assert path_and_query == "/dns-query" or path_and_query == "/p0"
    assert lab_var("LAB_DOH_TEST_HOST") == server.DOH_TEST_HOST
    assert server.DOH_ZONE.get(server.DOH_TEST_HOST) == server.TUNNEL_BIND_IP, (
        "DoH zone must answer %s with the tunnel sentinel %s"
        % (server.DOH_TEST_HOST, server.TUNNEL_BIND_IP)
    )
    assert server.DOH_TEST_HOST not in server.SYSTEM_ZONE, (
        "the DoH test hostname must NOT be served by the system DNS zone"
    )
    assert server.DOH_TEST_HOST not in server.TUNNEL_ZONE, (
        "the DoH test hostname must NOT be served by the profile/tunnel DNS zone"
    )
    assert int(lab_var("LAB_DOH_PORT")) == server.DOH_PORT
    assert "DNS:${LAB_DOH_SERVER_NAME}" in lab_sh, (
        "server certificate SAN must include the DoH provider serverName"
    )
    # The heredoc that writes server.ext.cnf must expand ${LAB_DOH_SERVER_NAME}.
    assert "cat > \"$ca/server.ext.cnf\" <<EOF" in lab_sh, (
        "server.ext.cnf heredoc must be unquoted so ${LAB_DOH_SERVER_NAME} expands"
    )
    assert "VPN_E2E_DOH_BIND_IPS" in entrypoint, (
        "entrypoint must assign the DoH bootstrap IPs on lo"
    )
    assert "VPN_E2E_DOH_BIND_IPS=$LAB_DOH_BOOTSTRAP_IPS" in lab_sh, (
        "lab.sh must pass the DoH bootstrap IPs to the container"
    )


def validate_zones(system_zone, tunnel_zone):
    problems = []
    system_hosts = ["direct.test", "tunnel.test", "webview.test", "sw.test", "peer.local"]
    for host in system_hosts:
        if system_zone.get(host) != "10.0.2.2":
            problems.append("system zone %s=%r (expected 10.0.2.2)" % (host, system_zone.get(host)))
    tunnel_hosts = ["tunnel.test", "webview.test", "sw.test", "direct.test"]
    for host in tunnel_hosts:
        if tunnel_zone.get(host) != "10.88.0.81":
            problems.append("tunnel zone %s=%r (expected 10.88.0.81)" % (host, tunnel_zone.get(host)))
    return problems


def test_server_zone_contract_and_mutation():
    assert not validate_zones(server.SYSTEM_ZONE, server.TUNNEL_ZONE), (
        "lab server zones violate the leak-trap contract: %s"
        % validate_zones(server.SYSTEM_ZONE, server.TUNNEL_ZONE)
    )
    assert server.DIRECT_BIND_IP != server.TUNNEL_BIND_IP, (
        "direct and tunnel sentinels must bind different addresses on the shared numeric ports"
    )
    assert server.HTTP_PORT != server.HTTPS_PORT
    assert "direct-https" in e2e_checks.DIRECT_SERVERS

    # Mutation 1: the dead-trap regression — tunnel zone loses direct.test.
    mutated_tunnel = dict(server.TUNNEL_ZONE)
    mutated_tunnel.pop("direct.test")
    assert validate_zones(server.SYSTEM_ZONE, mutated_tunnel), (
        "mutated tunnel zone without direct.test must be rejected"
    )
    # Mutation 2: system zone points a hostname at the tunnel sentinel instead of 10.0.2.2.
    mutated_system = dict(server.SYSTEM_ZONE)
    mutated_system["tunnel.test"] = "10.88.0.81"
    assert validate_zones(mutated_system, server.TUNNEL_ZONE), (
        "mutated system zone pointing tunnel.test at 10.88.0.81 must be rejected"
    )


# --------------------------------------------------------------------------- #
# Tests: lab server rendering / DoH / header metadata
# --------------------------------------------------------------------------- #


class _IframeCollector(HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.iframes = {}

    def handle_starttag(self, tag, attrs):
        if tag == "iframe":
            values = dict(attrs)
            self.iframes[values.get("id")] = values


def test_frames_parent_srcdoc_attribute_is_complete():
    html = server._frames_parent_html()
    parser = _IframeCollector()
    parser.feed(html)
    assert "srcdoc-frame" in parser.iframes, "missing srcdoc iframe: %s" % parser.iframes
    assert "cross-origin-frame" in parser.iframes
    assert "sandboxed-frame" in parser.iframes
    srcdoc = parser.iframes["srcdoc-frame"].get("srcdoc")
    expected = server._frame_child_html("srcdoc")
    assert srcdoc == expected, (
        "srcdoc attribute is truncated/mangled: got %r... expected %r..."
        % ((srcdoc or "")[:120], expected[:120])
    )
    assert "e2eFrameProbe" in srcdoc and "parent.postMessage" in srcdoc
    assert srcdoc.rstrip().endswith("</html>")
    # The regression was a single-quoted attribute whose child single quotes ended the value.
    assert "srcdoc='" not in html, "srcdoc attribute must be double-quoted and escaped"


def _dns_query_wire(name, qtype=1, qid=0x4242):
    qname = b"".join(bytes([len(p)]) + p.encode() for p in name.split(".")) + b"\x00"
    return struct.pack("!HHHHHH", qid, 0x0100, 1, 0, 0, 0) + qname + struct.pack(
        "!HH", qtype, 1
    )


def _skip_dns_name(buf, off):
    while True:
        length = buf[off]
        if length == 0:
            return off + 1
        if length & 0xC0 == 0xC0:
            return off + 2
        off += 1 + length


def _parse_dns_response(buf):
    qid, flags, qd, an, _ns, _ar = struct.unpack("!HHHHHH", buf[:12])
    off = _skip_dns_name(buf, 12) + 4
    answers = []
    for _ in range(an):
        off = _skip_dns_name(buf, off)
        rtype, rclass, _ttl, rdlen = struct.unpack("!HHIH", buf[off:off + 10])
        off += 10
        answers.append((rtype, rclass, buf[off:off + rdlen]))
        off += rdlen
    return qid, flags & 0xF, qd, answers


def test_doh_listener_request_parser_and_handler():
    old_log_dir = server.LOG_DIR
    old_log_files = server._log_files
    tmp = tempfile.TemporaryDirectory(prefix="vpn-e2e-doh-selftest-")
    server.LOG_DIR = tmp.name
    server._log_files = {}
    try:
        query = _dns_query_wire("appdoh.test", qtype=1, qid=0x4242)
        resp = server._doh_handle_request("POST", "/dns-query", query, "10.88.0.2")
        head, _, body = resp.partition(b"\r\n\r\n")
        assert head.startswith(b"HTTP/1.1 200 OK"), head[:80]
        assert b"Content-Type: application/dns-message" in head
        qid, rcode, qd, answers = _parse_dns_response(body)
        assert (qid, rcode, qd) == (0x4242, 0, 1), (qid, rcode, qd)
        assert answers == [(1, 1, socket.inet_aton(server.TUNNEL_BIND_IP))], answers

        # GET with a base64url (unpadded) query parameter returns the same answer.
        token = base64.urlsafe_b64encode(query).decode("ascii").rstrip("=")
        resp_get = server._doh_handle_request(
            "GET", "/dns-query?dns=" + token, b"", "10.88.0.2"
        )
        head_g, _, body_g = resp_get.partition(b"\r\n\r\n")
        assert head_g.startswith(b"HTTP/1.1 200 OK"), head_g[:80]
        assert _parse_dns_response(body_g)[3] == [(1, 1, socket.inet_aton(server.TUNNEL_BIND_IP))]

        # AAAA is NOERROR/NODATA (so resolvers do not hang on AAAA).
        resp_aaaa = server._doh_handle_request(
            "POST", "/dns-query", _dns_query_wire("appdoh.test", qtype=28), "10.88.0.2"
        )
        _head_a, _, body_a = resp_aaaa.partition(b"\r\n\r\n")
        _qid, rcode_a, _qd, answers_a = _parse_dns_response(body_a)
        assert rcode_a == 0 and answers_a == [], (rcode_a, answers_a)

        # Unknown names are NXDOMAIN (zone refuses anything else).
        resp_nx = server._doh_handle_request(
            "POST", "/dns-query", _dns_query_wire("leak.test"), "10.88.0.2"
        )
        _head_n, _, body_n = resp_nx.partition(b"\r\n\r\n")
        _qid, rcode_n, _qd, _answers_n = _parse_dns_response(body_n)
        assert rcode_n == 3, rcode_n

        # Malformed requests fail 400 without being logged as a DoH query.
        log_path = os.path.join(tmp.name, "doh.jsonl")
        lines_before = len(open(log_path, encoding="utf-8").read().splitlines())
        for resp_bad in (
            server._doh_handle_request("GET", "/dns-query", b"", "10.88.0.2"),
            server._doh_handle_request("PUT", "/dns-query", query, "10.88.0.2"),
            server._doh_handle_request(
                "POST", "/dns-query", b"\x00\x01", "10.88.0.2"
            ),
        ):
            head_bad, _, _ = resp_bad.partition(b"\r\n\r\n")
            assert head_bad.startswith(b"HTTP/1.1 400 Bad Request"), head_bad[:80]
        lines_after = open(log_path, encoding="utf-8").read().splitlines()
        # Exactly the four valid requests (POST, GET, AAAA, NXDOMAIN) were logged; the three
        # malformed requests added no record.
        assert lines_before == 4 and len(lines_after) == 4, (lines_before, lines_after)

        records = [json.loads(line) for line in lines_after]
        assert any(
            r.get("name") == "appdoh.test"
            and r.get("qtype") == "A"
            and r.get("method") == "POST"
            and r.get("remote") == "10.88.0.2"
            for r in records
        ), records
        assert any(
            r.get("name") == "appdoh.test" and r.get("method") == "GET" for r in records
        ), records
        assert any(
            r.get("name") == "appdoh.test" and r.get("qtype") == "AAAA" for r in records
        ), records
    finally:
        for fh in getattr(server, "_log_files", {}).values():
            try:
                fh.close()
            except Exception:
                pass
        server.LOG_DIR = old_log_dir
        server._log_files = old_log_files
        tmp.cleanup()


def test_header_metadata_hop_by_hop_semantics():
    # Forced `Connection: close` (relay/upstream) and Host must never be counted.
    meta = server._header_metadata({"Host": "tunnel.test", "Connection": "close"})
    assert meta["hop_by_hop_present"] == [], meta
    assert meta["proxy_authorization_present"] is False
    assert meta["proxy_connection_present"] is False

    # Real hop-by-hop headers are named (values never recorded).
    meta = server._header_metadata(
        {
            "Connection": "close",
            "Keep-Alive": "timeout=5",
            "TE": "trailers",
            "Trailer": "Expires",
            "Transfer-Encoding": "chunked",
        }
    )
    assert meta["hop_by_hop_present"] == [
        "keep-alive",
        "te",
        "trailer",
        "transfer-encoding",
    ], meta

    # A genuine upgrade (`Connection: Upgrade`) keeps Upgrade out of the leak set; an
    # undeclared Upgrade header is a leak.
    meta = server._header_metadata({"Connection": "Upgrade", "Upgrade": "websocket"})
    assert meta["hop_by_hop_present"] == [], meta
    meta = server._header_metadata({"Connection": "close", "Upgrade": "websocket"})
    assert meta["hop_by_hop_present"] == ["upgrade"], meta

    meta = server._header_metadata(
        {"Proxy-Authorization": "Basic x", "Proxy-Connection": "keep-alive"}
    )
    assert meta["proxy_authorization_present"] is True
    assert meta["proxy_connection_present"] is True
    assert "proxy-authorization" in meta["hop_by_hop_present"]
    assert "proxy-connection" in meta["hop_by_hop_present"]


def test_phase_e_no_direct_traffic_and_outcome():
    good = TempLogs([])
    try:
        with open(good.hold_log, "w", encoding="utf-8") as fh:
            fh.write("vpn_e2e_event=STATE_LEFT_UP OK (1 test)\n")
        assert_all_pass(run_phase(e2e_checks.phase_e, good.args()), "phase_e good")
    finally:
        good.close()

    leak = TempLogs([sentinel_entry("direct-http", "/dt/stray", remote="172.30.0.1")])
    try:
        with open(leak.hold_log, "w", encoding="utf-8") as fh:
            fh.write("vpn_e2e_event=STATE_LEFT_UP OK (1 test)\n")
        assert_fails_with(
            run_phase(e2e_checks.phase_e, leak.args()),
            "E-host-no-direct-traffic",
            "phase_e direct sentinel hit",
        )
    finally:
        leak.close()


# --------------------------------------------------------------------------- #
# Runner
# --------------------------------------------------------------------------- #


TESTS = [
    test_common_good_entries_pass,
    test_direct_http_tt_path_fails,
    test_direct_https_tt_path_fails,
    test_tunnel_http_dt_path_fails,
    test_tunnel_https_dt_path_fails,
    test_tunnel_bad_remote_fails,
    test_direct_tunnel_range_remote_fails,
    test_unknown_server_fails,
    test_proxy_header_stripping_checks,
    test_positive_counts_reject_empty,
    test_phase_d_positive_and_invariants,
    test_phase_c_positive_and_leaks,
    test_phase_c_global_mode_and_fail_closed_checks,
    test_phase_b_positive_and_leaks,
    test_phase_b_proxy_header_strip_requires_no_hop_by_hop,
    test_phase_b_extension_bare_client_checks,
    test_phase_b_appdoh_rejects_system_dns_and_vacuity,
    test_underlay_pcap_checks,
    test_phase_a_vacuity_and_blocked,
    test_phase_e_no_direct_traffic_and_outcome,
    test_phase_f_g_positive_and_exact_paths,
    test_frames_parent_srcdoc_attribute_is_complete,
    test_doh_listener_request_parser_and_handler,
    test_header_metadata_hop_by_hop_semantics,
    test_server_zone_contract_and_mutation,
    test_lab_doh_provider_matches_catalog,
]


def main():
    failures = []
    for test in TESTS:
        try:
            test()
        except AssertionError as exc:
            failures.append((test.__name__, str(exc)))
            print("FAIL %s: %s" % (test.__name__, exc))
        except Exception as exc:  # noqa: BLE001
            failures.append((test.__name__, "%s: %s" % (exc.__class__.__name__, exc)))
            print("ERROR %s: %s: %s" % (test.__name__, exc.__class__.__name__, exc))
        else:
            print("PASS %s" % test.__name__)
    print(
        "self-test: %d passed, %d failed (of %d)"
        % (len(TESTS) - len(failures), len(failures), len(TESTS))
    )
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
