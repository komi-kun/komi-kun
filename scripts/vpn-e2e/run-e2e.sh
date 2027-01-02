#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Local + CI runner for the komi-kun in-app VPN real-emulator E2E suite.
#
#   scripts/vpn-e2e/run-e2e.sh [options]
#
# It brings up the isolated Docker lab (scripts/vpn-e2e/lab.sh), boots (or uses)
# an API 37 16 KB x86_64 emulator, installs the debug app + instrumentation APK,
# installs the lab CA as a user CA (Settings UI), runs the `komikun.vpn.e2e`
# instrumentation classes in order and evaluates the host-side sentinel/DNS/DoH/WG
# assertions and the emulator underlay packet capture against the lab logs. Every
# check is printed as `PASS`/`FAIL` and written to <logs-dir>/summary.txt; the exit
# code is non-zero on any failure.
#
# Underlay capture: the disposable emulator is booted with `-tcpdump <pcap>` (default
# <logs-dir>/emulator-underlay.pcap; disable with --no-pcap or supply --pcap PATH).
# The host parses the pcap with Python's stdlib and asserts that NO packet on the
# emulator's guest NIC ever addresses the selected app DoH provider's bootstrap IPs
# (so the app-DoH dial stays inside the WireGuard tunnel), with positive controls on
# the same capture (direct sentinel TCP + WireGuard UDP + a DNS query). With
# --serial an external device cannot be captured by this script: pass --pcap PATH
# (captured separately) or the pcap checks are recorded SKIP (never vacuous PASS).
#
# Instrumentation events: emitE2eEvent appends to the app's private
# files/e2e_events.log, which the runner polls over `adb shell run-as` (the
# `am instrument -r` status stream is kept as a fallback), so events such as
# RELAY_READY / AWAITING_GRANT / TUNNEL_UP cannot be lost to adb output buffering.
#
# SYSTEM DNS (rootful vs rootless Docker):
#   The lab's system DNS answers on the per-run container IP <chosen-subnet>.2:53
#   (lab.sh picks a free 172.30/172.31 N.0/24 subnet per run). `lab.sh up` exports
#   `VPN_E2E_LAB_DNS_EMULATOR_SERVER` (the emulator `-dns-server` address),
#   `VPN_E2E_LAB_DNS_QUERY_TARGET` (host-side self-check target) and
#   `VPN_E2E_LAB_DNS_REDIRECT_PORT`:
#     * rootful Docker: the container IP is host-reachable -> emulator is booted
#       with `-dns-server <container IP>`, no shim.
#     * rootless Docker: the container IP is unreachable and an unprivileged user
#       cannot bind host loopback port 53, so `lab.sh` publishes the system DNS on
#       an ephemeral 127.0.0.1:<port>; the emulator is booted with
#       `-dns-server 127.0.0.1` and this script compiles
#       `scripts/vpn-e2e/lib/dns-port-redirect.c` into an LD_PRELOAD shim applied
#       only to the emulator/qemu process, redirecting its 127.0.0.1:53 DNS traffic
#       to that published port (and the reply source port back to 53).
#   In both modes the runner verifies the system DNS answers
#   `direct.test -> 10.0.2.2` before booting the emulator.
#
# Never echoes WireGuard configs, base64 config args or credentials.
#
# Exits non-zero if any check fails. Logs are always kept in <logs-dir>.
#
set -u -o pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
CHECKS_PY="$SCRIPT_DIR/lib/e2e_checks.py"

# shellcheck source=lib/events.sh
. "$SCRIPT_DIR/lib/events.sh"

# --- defaults ---------------------------------------------------------------------------------
APK="$REPO_ROOT/app/build/outputs/apk/debug/app-x86_64-debug.apk"
TEST_APK="$REPO_ROOT/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
SERIAL_ARG=""
LOGS_DIR="$REPO_ROOT/build/vpn-e2e-logs"
STATE_DIR=""
AVD_IMAGE="system-images;android-37.0;google_apis_playstore_ps16k;x86_64"
KEEP_AVD=0
KEEP_STATE=0
SKIP_16KB=0
DO_BUILD=0
PCAP_ARG=""
PCAP_DISABLED=0
DRY_RUN=0

# --- state ------------------------------------------------------------------------------------
CHECKS_STATUS=()
CHECKS_NAME=()
CHECKS_DETAIL=()
PASS_COUNT=0
FAIL_COUNT=0
SKIP_COUNT=0
SERIAL=""
EMU_PORT=""
AVD_NAME=""
EMULATOR_PID=""
BOOTED_EMULATOR=0
LAB_UP=0
INSTR_BG_PID=""
INSTR_BG_LOG=""
SHIM_SO=""
SENT_FROM=0
DNS_FROM=0
DOH_FROM=0
DOH_CONN_FROM=0
HTTPS="false"
B64_A="" B64_B="" B64_NODNS="" B64_LOCAL="" B64_PUBLIC=""
HTTP_PORT="" HTTPS_PORT="" CONTROL_PORT=""
PCAP=""
DOH_PROVIDER_ID=""
DOH_TEST_HOST=""
APP_EVENTS_REL="/data/data/app.komikun.dev/files/e2e_events.log"

usage() {
    cat <<'EOF'
Usage:
  scripts/vpn-e2e/run-e2e.sh [options]

Options:
  --apk PATH          App debug APK (default: app/build/outputs/apk/debug/app-x86_64-debug.apk)
  --test-apk PATH     Instrumentation APK (default: app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk)
  --serial SERIAL     Use an already-running emulator/device (not booted/stopped/deleted by this
                      script; it must have been booted with -dns-server <lab DNS address>).
                      Cleanup uninstalls app.komikun.dev + app.komikun.dev.test and removes the
                      pushed /sdcard/Download/vpn-e2e-ca.crt; the user-installed lab CA remains
                      in Settings -> Trusted credentials unless removed manually
  --logs-dir DIR      Output logs (cleaned at start; default: build/vpn-e2e-logs)
  --state-dir DIR     Lab state directory (default: fresh TMPDIR/vpn-e2e-state-<pid>-<rand>)
  --avd-image IMAGE   System image for the disposable AVD
                      (default: system-images;android-37.0;google_apis_playstore_ps16k;x86_64)
  --keep-avd          Keep the disposable AVD after the run (default: delete it)
  --keep-state        Keep the lab state directory after the run (default: delete it)
  --skip-16kb-check   Skip the zipalign -P 16 and device PAGE_SIZE == 16384 gates
  --pcap PATH         Underlay capture file: use PATH (e.g. a capture made separately for
                      --serial). Default for a disposable emulator: <logs-dir>/emulator-underlay.pcap
  --no-pcap           Do not capture the underlay (pcap checks are recorded SKIP, not PASS)
  --dry-run           Parse options, print the resolved configuration (key=value) and exit 0
                      without touching logs/state or any device/container
  --build             Run `flock /tmp/opencode/gradle.lock ./gradlew :app:assembleDebug
                      :app:assembleDebugAndroidTest` before the run (local convenience)
  -h, --help          Show this help

Environment:
  TMPDIR              Base directory for the default ephemeral state dir
  ANDROID_HOME / ANDROID_SDK_ROOT   Android SDK location (also probes ~/Android/Sdk,
                      ~/Android/SDK, /usr/local/lib/android/sdk)
EOF
}

log() { printf '[run-e2e] %s\n' "$*"; }

record_check() {
    local status="$1" name="$2" detail="${3:-}"
    CHECKS_STATUS+=("$status")
    CHECKS_NAME+=("$name")
    CHECKS_DETAIL+=("$detail")
    case "$status" in
        PASS) PASS_COUNT=$((PASS_COUNT + 1)) ;;
        SKIP) SKIP_COUNT=$((SKIP_COUNT + 1)) ;;
        *) FAIL_COUNT=$((FAIL_COUNT + 1)) ;;
    esac
    printf '[check] %s %s%s\n' "$status" "$name" "${detail:+ - $detail}"
}

# Parses PASS/FAIL TSV lines printed by lib/e2e_checks.py. Returns 1 if any line failed or if
# the helper itself crashed (non-zero exit, with or without output on stdout/stderr).
run_checks_py() {
    local out status name detail rc=0 pyrc tail
    out="$(python3 "$CHECKS_PY" "$@" 2>&1)"
    pyrc=$?
    while IFS=$'\t' read -r status name detail; do
        [ -n "${status:-}" ] || continue
        case "$status" in
            PASS) record_check PASS "$name" "${detail:-}" ;;
            FAIL) record_check FAIL "$name" "${detail:-}"; rc=1 ;;
            *) log "helper $1: $status${name:+ $name}${detail:+ $detail}" ;;
        esac
    done <<< "$out"
    if [ "$pyrc" -ne 0 ]; then
        tail="$(printf '%s' "$out" | tail -3 | tr '\n' ' ' | cut -c1-450)"
        record_check FAIL "helper-$1" "e2e_checks.py $1 exited $pyrc${tail:+: $tail}"
        rc=1
    fi
    return "$rc"
}

count_lines() {
    if [ -f "$1" ]; then
        wc -l < "$1" | tr -d ' '
    else
        echo 0
    fi
}

snapshot_logs() {
    SENT_FROM="$(count_lines "$STATE_DIR/logs/sentinel.jsonl")"
    DNS_FROM="$(count_lines "$STATE_DIR/logs/dns.jsonl")"
    DOH_FROM="$(count_lines "$STATE_DIR/logs/doh.jsonl")"
    DOH_CONN_FROM="$(count_lines "$STATE_DIR/logs/doh_conns.jsonl")"
}

# --- tool discovery ---------------------------------------------------------------------------

SDK_DIR=""
detect_sdk() {
    local cand
    for cand in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" \
        "$HOME/Android/Sdk" "$HOME/Android/SDK" "/usr/local/lib/android/sdk" \
        "$HOME/Library/Android/sdk"; do
        [ -n "$cand" ] || continue
        if [ -d "$cand/platform-tools" ] || [ -d "$cand/emulator" ]; then
            SDK_DIR="$cand"
            return 0
        fi
    done
    return 1
}

ADB=""
EMULATOR=""
AVDMANAGER=""
ZIPALIGN=""
resolve_tools() {
    detect_sdk || true
    if [ -n "$SDK_DIR" ]; then
        export ANDROID_HOME="$SDK_DIR"
        export ANDROID_SDK_ROOT="$SDK_DIR"
    fi
    # Pin the AVD home so avdmanager, the emulator and cleanup agree on one path: newer
    # cmdline-tools default ANDROID_USER_HOME to $XDG_CONFIG_HOME/.android (~/.config/.android
    # on CI), while the emulator and this script use ~/.android/avd. Setting both explicitly
    # keeps AVD creation/finding/deletion consistent on GitHub-hosted runners.
    export ANDROID_USER_HOME="${ANDROID_USER_HOME:-$HOME/.android}"
    export ANDROID_AVD_HOME="${ANDROID_AVD_HOME:-$ANDROID_USER_HOME/avd}"
    mkdir -p "$ANDROID_AVD_HOME" 2>/dev/null || true
    if [ -n "$SDK_DIR" ] && [ -x "$SDK_DIR/platform-tools/adb" ]; then
        ADB="$SDK_DIR/platform-tools/adb"
    else
        ADB="$(command -v adb 2>/dev/null || true)"
    fi
    if [ -n "$SDK_DIR" ] && [ -x "$SDK_DIR/emulator/emulator" ]; then
        EMULATOR="$SDK_DIR/emulator/emulator"
    else
        EMULATOR="$(command -v emulator 2>/dev/null || true)"
    fi
    if [ -n "$SDK_DIR" ]; then
        if [ -x "$SDK_DIR/cmdline-tools/latest/bin/avdmanager" ]; then
            AVDMANAGER="$SDK_DIR/cmdline-tools/latest/bin/avdmanager"
        else
            AVDMANAGER="$(ls -1 "$SDK_DIR"/cmdline-tools/*/bin/avdmanager 2>/dev/null | sort -V | tail -1)"
        fi
    fi
    if [ -z "$AVDMANAGER" ]; then
        AVDMANAGER="$(command -v avdmanager 2>/dev/null || true)"
    fi
    if [ -n "$SDK_DIR" ]; then
        ZIPALIGN="$(ls -1 "$SDK_DIR"/build-tools/*/zipalign 2>/dev/null | sort -V | tail -1)"
    fi
    if [ -z "$ZIPALIGN" ]; then
        ZIPALIGN="$(ls -1 "$HOME"/Android/Sdk/build-tools/*/zipalign \
            /usr/local/lib/android/sdk/build-tools/*/zipalign 2>/dev/null | sort -V | tail -1)"
    fi
    if [ -z "$ZIPALIGN" ]; then
        ZIPALIGN="$(command -v zipalign 2>/dev/null || true)"
    fi
}

die() {
    printf 'run-e2e.sh: error: %s\n' "$*" >&2
    exit 2
}

preflight() {
    need() {
        command -v "$1" >/dev/null 2>&1 || die "required host command not found: $1"
    }
    need docker
    need python3
    need openssl
    need wg
    need base64
    need timeout
    resolve_tools
    [ -n "$ADB" ] && [ -x "$ADB" ] || die "adb not found (looked in ANDROID_HOME/ANDROID_SDK_ROOT/~/Android/Sdk/~/Android/SDK//usr/local/lib/android/sdk and PATH)"
    if [ -z "$SERIAL_ARG" ]; then
        [ -n "$EMULATOR" ] && [ -x "$EMULATOR" ] || die "emulator not found (needed to boot the disposable AVD; or pass --serial)"
        [ -n "$AVDMANAGER" ] && [ -x "$AVDMANAGER" ] || die "avdmanager not found (needed to create the disposable AVD; or pass --serial)"
        [ -e /dev/kvm ] || die "/dev/kvm not present: cannot boot an accelerated emulator"
        [ -r /dev/kvm ] && [ -w /dev/kvm ] || die "/dev/kvm is not readable+writable by $(id -un)"
    fi
    if [ "$DO_BUILD" != 1 ] && [ ! -f "$APK" ]; then
        die "APK not found: $APK (build it first or pass --apk)"
    fi
    if [ "$DO_BUILD" != 1 ] && [ ! -f "$TEST_APK" ]; then
        die "instrumentation APK not found: $TEST_APK (build it first or pass --test-apk)"
    fi
    {
        echo "adb: $ADB"
        [ -n "$ADB" ] && "$ADB" version 2>&1 | head -2
        echo "emulator: ${EMULATOR:-<none>}"
        [ -n "$EMULATOR" ] && [ -x "$EMULATOR" ] && "$EMULATOR" -version 2>&1 | head -2
        echo "avdmanager: ${AVDMANAGER:-<none>}"
        echo "zipalign: ${ZIPALIGN:-<none>}"
        echo "docker: $(docker version --format '{{.Server.Version}}' 2>/dev/null || echo unavailable)"
        echo "python3: $(python3 --version 2>&1)"
        echo "openssl: $(openssl version 2>&1)"
        echo "wg: $(wg --version 2>&1)"
    } > "$LOGS_DIR/preflight.txt" 2>&1
    # Host-check self-test: proves the leak-trap/header/DoH/pcap checks fail on injected bad
    # entries, that the lab DNS zone + DoH provider catalog contract is intact (stdlib only, no
    # emulator/container needed).
    if python3 "$SCRIPT_DIR/lib/test_e2e_checks.py" > "$LOGS_DIR/e2e-checks-selftest.txt" 2>&1; then
        record_check PASS "e2e-checks-selftest" "$(tail -1 "$LOGS_DIR/e2e-checks-selftest.txt")"
    else
        record_check FAIL "e2e-checks-selftest" "see $LOGS_DIR/e2e-checks-selftest.txt"
    fi
    # install-ca.py pure-helper self-test (locale command planning + UI node selection).
    if python3 "$SCRIPT_DIR/lib/test_install_ca.py" > "$LOGS_DIR/install-ca-selftest.txt" 2>&1; then
        record_check PASS "install-ca-selftest" "$(tail -1 "$LOGS_DIR/install-ca-selftest.txt")"
    else
        record_check FAIL "install-ca-selftest" "see $LOGS_DIR/install-ca-selftest.txt"
    fi
    # Runner self-test: option parsing, --dry-run/--keep-*/--skip-16kb-check/--serial/--pcap
    # semantics and shell syntax checks (no device/container needed).
    if bash "$SCRIPT_DIR/lib/test-runner.sh" > "$LOGS_DIR/runner-selftest.txt" 2>&1; then
        record_check PASS "runner-selftest" "$(tail -1 "$LOGS_DIR/runner-selftest.txt")"
    else
        record_check FAIL "runner-selftest" "see $LOGS_DIR/runner-selftest.txt"
    fi
    log "preflight: SDK=${SDK_DIR:-<none>} adb=$ADB"
}

# --- cleanup / reporting ----------------------------------------------------------------------

cleanup() {
    local rc="${1:-$?}"
    trap - EXIT INT TERM
    set +u
    if [ -n "${INSTR_BG_PID:-}" ] && kill -0 "$INSTR_BG_PID" 2>/dev/null; then
        kill "$INSTR_BG_PID" 2>/dev/null || true
    fi
    if [ -n "${SERIAL:-}" ] && [ -n "${ADB:-}" ]; then
        "$ADB" -s "$SERIAL" shell am force-stop app.komikun.dev >/dev/null 2>&1 || true
    fi
    # External device (--serial) cleanup: remove the test packages and the pushed CA file. The
    # user-installed lab CA remains in Settings -> Trusted credentials (no UI removal attempted).
    # Done only here, after the logs/cold-launch checks have finished.
    if [ -n "${SERIAL_ARG:-}" ] && [ -n "${SERIAL:-}" ] && [ -n "${ADB:-}" ]; then
        "$ADB" -s "$SERIAL" uninstall app.komikun.dev >/dev/null 2>&1 || true
        "$ADB" -s "$SERIAL" uninstall app.komikun.dev.test >/dev/null 2>&1 || true
        "$ADB" -s "$SERIAL" shell rm -f /sdcard/Download/vpn-e2e-ca.crt >/dev/null 2>&1 || true
    fi
    if [ "${BOOTED_EMULATOR:-0}" = "1" ]; then
        if [ -n "${SERIAL:-}" ] && [ -n "${ADB:-}" ]; then
            "$ADB" -s "$SERIAL" emu kill >/dev/null 2>&1 || true
        fi
        if [ -n "${EMULATOR_PID:-}" ]; then
            local i
            for i in $(seq 1 15); do
                kill -0 "$EMULATOR_PID" 2>/dev/null || break
                sleep 1
            done
            if kill -0 "$EMULATOR_PID" 2>/dev/null; then
                kill -TERM "$EMULATOR_PID" 2>/dev/null || true
                sleep 2
                kill -0 "$EMULATOR_PID" 2>/dev/null && kill -KILL "$EMULATOR_PID" 2>/dev/null || true
            fi
        fi
        if [ "${KEEP_AVD:-0}" = "0" ] && [ -n "${AVD_NAME:-}" ]; then
            if [ -n "${AVDMANAGER:-}" ] && [ -x "$AVDMANAGER" ]; then
                "$AVDMANAGER" delete avd -n "$AVD_NAME" >/dev/null 2>&1 || true
            fi
            rm -rf "${ANDROID_AVD_HOME:-$HOME/.android/avd}/${AVD_NAME}.avd" \
                "${ANDROID_AVD_HOME:-$HOME/.android/avd}/${AVD_NAME}.ini" \
                "$HOME/.android/avd/${AVD_NAME}.avd" "$HOME/.android/avd/${AVD_NAME}.ini" 2>/dev/null || true
        fi
    fi
    if [ "${LAB_UP:-0}" = "1" ] && [ -n "${STATE_DIR:-}" ]; then
        "$SCRIPT_DIR/lab.sh" down --state-dir "$STATE_DIR" >/dev/null 2>&1 || true
    fi
    if [ "${KEEP_STATE:-0}" = "0" ] && [ -n "${STATE_DIR:-}" ] && [ -d "$STATE_DIR" ]; then
        rm -rf "$STATE_DIR" 2>/dev/null || true
    fi
    exit "$rc"
}

finalize() {
    local rc="${1:-0}"
    mkdir -p "$LOGS_DIR"
    if [ -n "${STATE_DIR:-}" ] && [ -d "$STATE_DIR/logs" ]; then
        [ -f "$STATE_DIR/logs/sentinel.jsonl" ] && cp "$STATE_DIR/logs/sentinel.jsonl" "$LOGS_DIR/sentinel.jsonl"
        [ -f "$STATE_DIR/logs/dns.jsonl" ] && cp "$STATE_DIR/logs/dns.jsonl" "$LOGS_DIR/dns.jsonl"
        [ -f "$STATE_DIR/logs/doh.jsonl" ] && cp "$STATE_DIR/logs/doh.jsonl" "$LOGS_DIR/doh.jsonl"
        [ -f "$STATE_DIR/logs/doh_conns.jsonl" ] && cp "$STATE_DIR/logs/doh_conns.jsonl" "$LOGS_DIR/doh_conns.jsonl"
    fi
    if [ -n "${PCAP:-}" ] && [ -f "$PCAP" ] && [ "${PCAP#"$LOGS_DIR"/}" = "$PCAP" ]; then
        cp "$PCAP" "$LOGS_DIR/underlay.pcap" 2>/dev/null || true
    fi
    if [ -n "${CONTROL_PORT:-}" ]; then
        python3 - "$CONTROL_PORT" > "$LOGS_DIR/wg.txt" 2>&1 <<'PY' || true
import sys, urllib.request
try:
    with urllib.request.urlopen("http://127.0.0.1:%s/wg" % sys.argv[1], timeout=5) as resp:
        text = resp.read().decode("utf-8", "replace")
except Exception as exc:
    print("control /wg unavailable: %s" % exc)
    raise SystemExit(0)

# Redact the interface's WireGuard private key (first field of the `wg show wg0 dump`
# interface line); public keys, endpoints and handshake timestamps are kept for evidence.
out = []
expect_interface = False
for line in text.splitlines():
    if line.startswith("$ wg show wg0 dump"):
        expect_interface = True
        out.append(line)
        continue
    if line.startswith("$ "):
        expect_interface = False
        out.append(line)
        continue
    if expect_interface and line.strip():
        parts = line.split("\t")
        if len(parts) == 4:
            parts[0] = "<redacted-private-key>"
            line = "\t".join(parts)
        expect_interface = False
    out.append(line)
sys.stdout.write("\n".join(out) + "\n")
PY
    fi
    {
        echo "lab container: ${VPN_E2E_LAB_CONTAINER:-<none>}"
        echo "lab network: ${VPN_E2E_LAB_NETWORK:-<none>}"
        echo "lab system DNS container IP: ${VPN_E2E_LAB_DNS_IP:-<none>}"
        echo "lab system DNS host port: ${VPN_E2E_LAB_DNS_HOST_PORT:-<none>}"
        echo "emulator -dns-server: ${VPN_E2E_LAB_DNS_EMULATOR_SERVER:-<none>}"
        echo "host DNS query target: ${VPN_E2E_LAB_DNS_QUERY_TARGET:-<none>}"
        echo "DNS port-redirect shim target port: ${VPN_E2E_LAB_DNS_REDIRECT_PORT:-<none>}"
        echo "wg endpoint host port/udp: ${VPN_E2E_LAB_WG_PORT:-<none>}"
        echo "sentinel host http port/tcp (direct+tunnel shared numeric port): ${VPN_E2E_LAB_HTTP_PORT:-<none>}"
        echo "sentinel host https port/tcp (direct+tunnel shared numeric port): ${VPN_E2E_LAB_HTTPS_PORT:-<none>}"
        echo "control host port/tcp: ${VPN_E2E_LAB_CONTROL_PORT:-<none>}"
        echo "lab app DoH provider id/serverName/test host: ${VPN_E2E_DOH_PROVIDER_ID:-<none>}/${VPN_E2E_DOH_SERVER_NAME:-<none>}/${VPN_E2E_DOH_TEST_HOST:-<none>}"
        echo "lab DoH bootstrap IPs: ${VPN_E2E_DOH_BOOTSTRAP_IPS:-<none>}"
        echo "underlay pcap: ${PCAP:-<none> (disabled or unavailable)}"
        echo "lab CA cert: ${VPN_E2E_LAB_CA_CERT:-<none>}"
        echo "device serial: ${SERIAL:-<none>}"
        echo "avd name: ${AVD_NAME:-<none>} (kept=${KEEP_AVD})"
        echo "https enabled: ${HTTPS}"
    } > "$LOGS_DIR/lab-info.txt"
    {
        echo "VPN E2E summary ($(date -u +%Y-%m-%dT%H:%M:%SZ))"
        echo "apk=$APK"
        echo "test_apk=$TEST_APK"
        echo "serial=$SERIAL"
        echo "logs_dir=$LOGS_DIR"
        echo ""
        local i
        for i in "${!CHECKS_STATUS[@]}"; do
            printf '%s %s' "${CHECKS_STATUS[$i]}" "${CHECKS_NAME[$i]}"
            [ -n "${CHECKS_DETAIL[$i]:-}" ] && printf ' - %s' "${CHECKS_DETAIL[$i]}"
            printf '\n'
        done
        echo ""
        echo "passed=${PASS_COUNT} failed=${FAIL_COUNT} skipped=${SKIP_COUNT} total=${#CHECKS_STATUS[@]}"
    } > "$LOGS_DIR/summary.txt"
    echo ""
    echo "==== VPN E2E SUMMARY ===="
    cat "$LOGS_DIR/summary.txt"
    echo "==== END SUMMARY ===="
    echo "LOGS_DIR=$LOGS_DIR"
    if [ "$rc" = "0" ] && [ "$FAIL_COUNT" -gt 0 ]; then
        echo "(exit code will be 1 because $FAIL_COUNT check(s) failed)"
    fi
}

fatal() {
    printf '[run-e2e] ERROR: %s\n' "$*" >&2
    record_check FAIL "setup" "$*"
    finalize 1
    exit 1
}

# --- lab --------------------------------------------------------------------------------------

# Validates the lab-provided app-DoH bootstrap IP list (space-separated IPv4 literals).
# Pure helper, unit-tested by lib/test-runner.sh: the old inline `for ip in $list` guard
# iterated zero times on an empty/whitespace-only expansion and accepted it silently.
validate_doh_bootstrap_ips() {
    local ips="${1:-}"
    local -a tokens=()
    local ip octet
    # shellcheck disable=SC2206
    tokens=($ips)
    if [ "${#tokens[@]}" -eq 0 ]; then
        printf 'empty DoH bootstrap IP list\n' >&2
        return 1
    fi
    for ip in "${tokens[@]}"; do
        if [[ ! "$ip" =~ ^([0-9]{1,3}\.){3}[0-9]{1,3}$ ]]; then
            printf 'invalid DoH bootstrap IP: %s\n' "$ip" >&2
            return 1
        fi
        local a b c d
        IFS='.' read -r a b c d <<< "$ip"
        for octet in "$a" "$b" "$c" "$d"; do
            if [ "$((10#$octet))" -gt 255 ]; then
                printf 'invalid DoH bootstrap IP: %s\n' "$ip" >&2
                return 1
            fi
        done
    done
    return 0
}

start_lab() {
    log "starting lab (state dir $STATE_DIR)"
    local out rc
    out="$("$SCRIPT_DIR/lab.sh" up --state-dir "$STATE_DIR" 2>&1)"
    rc=$?
    printf '%s\n' "$out" > "$LOGS_DIR/lab-up.log"
    if [ "$rc" -ne 0 ]; then
        printf '%s\n' "$out" | tail -25 >&2
        fatal "lab.sh up failed (exit $rc); see $LOGS_DIR/lab-up.log"
    fi
    LAB_UP=1
    # shellcheck disable=SC1090
    . "$STATE_DIR/env.sh"
    HTTP_PORT="$VPN_E2E_LAB_HTTP_PORT"
    HTTPS_PORT="$VPN_E2E_LAB_HTTPS_PORT"
    CONTROL_PORT="$VPN_E2E_LAB_CONTROL_PORT"
    DOH_PROVIDER_ID="$VPN_E2E_DOH_PROVIDER_ID"
    DOH_TEST_HOST="$VPN_E2E_DOH_TEST_HOST"
    if ! validate_doh_bootstrap_ips "${VPN_E2E_DOH_BOOTSTRAP_IPS:-}"; then
        fatal "lab returned an empty or invalid DoH bootstrap IP list"
    fi
    for f in "$STATE_DIR/logs/doh.jsonl" "$STATE_DIR/logs/doh_conns.jsonl"; do
        [ -f "$f" ] || fatal "lab log missing: $f"
    done
    log "lab up: container=$VPN_E2E_LAB_CONTAINER dns_target=$VPN_E2E_LAB_DNS_QUERY_TARGET emu_dns_server=$VPN_E2E_LAB_DNS_EMULATOR_SERVER redirect_port=$VPN_E2E_LAB_DNS_REDIRECT_PORT doh_provider=$DOH_PROVIDER_ID doh_host=$DOH_TEST_HOST doh_ips=$VPN_E2E_DOH_BOOTSTRAP_IPS"
    local f
    for f in "$VPN_E2E_CONFIG_A" "$VPN_E2E_CONFIG_B" "$VPN_E2E_CONFIG_NODNS" \
        "$VPN_E2E_CONFIG_LOCAL_ENDPOINT" "$VPN_E2E_CONFIG_PUBLIC_ENDPOINT" \
        "$VPN_E2E_LAB_CA_CERT"; do
        [ -f "$f" ] || fatal "lab artefact missing: $f"
    done
    # Host-side verification of the lab system DNS: direct.test -> 10.0.2.2.
    run_checks_py dns-check --target "$VPN_E2E_LAB_DNS_QUERY_TARGET" \
        || fatal "lab system DNS at $VPN_E2E_LAB_DNS_QUERY_TARGET did not answer direct.test -> 10.0.2.2"
    B64_A="$(base64 -w0 "$VPN_E2E_CONFIG_A")"
    B64_B="$(base64 -w0 "$VPN_E2E_CONFIG_B")"
    B64_NODNS="$(base64 -w0 "$VPN_E2E_CONFIG_NODNS")"
    B64_LOCAL="$(base64 -w0 "$VPN_E2E_CONFIG_LOCAL_ENDPOINT")"
    B64_PUBLIC="$(base64 -w0 "$VPN_E2E_CONFIG_PUBLIC_ENDPOINT")"
}

# --- device -----------------------------------------------------------------------------------

wait_booted() {
    local timeout="$1"
    local start=$SECONDS
    local out boot pm ce unlocked storage
    out="$(timeout "$timeout" "$ADB" -s "$SERIAL" wait-for-device 2>&1)" || {
        log "adb wait-for-device failed/timed out: $out"
        return 1
    }
    while [ $((SECONDS - start)) -lt "$timeout" ]; do
        if [ "${BOOTED_EMULATOR:-0}" = "1" ] && [ -n "${EMULATOR_PID:-}" ]; then
            if ! kill -0 "$EMULATOR_PID" 2>/dev/null; then
                log "emulator process exited before boot completed"
                return 1
            fi
        fi
        boot="$("$ADB" -s "$SERIAL" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r ')"
        if [ "$boot" = "1" ]; then
            pm="$("$ADB" -s "$SERIAL" shell pm path android 2>/dev/null | tr -d '\r')"
            if [ -n "$pm" ]; then
                # sys.boot_completed can be 1 before user 0 is unlocked and user storage is
                # mounted (observed on a slow CI emulator: apps are filtered out and
                # /sdcard is unavailable until the unlock completes). Wait for both.
                ce="$("$ADB" -s "$SERIAL" shell getprop sys.user.0.ce_available 2>/dev/null | tr -d '\r ')"
                unlocked=0
                if [ "$ce" = "true" ]; then
                    unlocked=1
                elif "$ADB" -s "$SERIAL" shell dumpsys user 2>/dev/null | tr -d '\r' \
                        | grep -q 'State: RUNNING_UNLOCKED'; then
                    unlocked=1
                fi
                storage=0
                if "$ADB" -s "$SERIAL" shell '[ -d /sdcard/Download ]' >/dev/null 2>&1; then
                    storage=1
                fi
                if [ "$unlocked" = 1 ] && [ "$storage" = 1 ]; then
                    return 0
                fi
            fi
        fi
        sleep 2
    done
    return 1
}

choose_emulator_port() {
    python3 - <<'PY'
import socket
for port in range(5584, 5682, 2):
    ok = True
    for p in (port, port + 1):
        s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        try:
            s.bind(("127.0.0.1", p))
        except OSError:
            ok = False
        finally:
            s.close()
    if ok:
        print(port)
        break
PY
}

# `emulator -tcpdump` writes `filter-dump` on the emulated Ethernet netdev, but the API 37
# Play Store image's default network is virtio-wifi (wlan0, a separate netdev) — app traffic
# never appears in the capture. When an underlay capture is requested, disable guest Wi-Fi so
# the guest falls back to the (always-connected) cellular/eth0 network, whose traffic IS
# captured; wait until the route to the emulator host alias (10.0.2.2) uses eth0. `--serial`
# devices cannot be changed by this script and are left alone (their pcap must be captured
# separately).
prepare_underlay_capture() {
    [ -n "${PCAP:-}" ] || return 0
    if [ -n "$SERIAL_ARG" ]; then
        log "underlay capture: external --serial device left untouched (capture must be made separately)"
        return 0
    fi
    "$ADB" -s "$SERIAL" shell cmd wifi set-wifi-enabled disabled >/dev/null 2>&1 || true
    local i route=""
    for i in $(seq 1 30); do
        route="$("$ADB" -s "$SERIAL" shell ip route get 10.0.2.2 2>/dev/null | tr -d '\r' | head -1)"
        case "$route" in
            *" dev eth0 "*|*" dev eth0")
                break
                ;;
        esac
        sleep 1
    done
    printf 'wifi=disabled\nroute_10.0.2.2=%s\n' "$route" > "$LOGS_DIR/underlay-network.txt"
    if [ "${route#*dev eth0}" != "$route" ]; then
        log "underlay capture: guest Wi-Fi disabled; default route to 10.0.2.2 uses eth0 ($route)"
    else
        log "WARNING: underlay capture: route to 10.0.2.2 is not on eth0 ($route); pcap positive controls may fail"
    fi
}

configure_device() {
    "$ADB" -s "$SERIAL" shell settings put global window_animation_scale 0 >/dev/null 2>&1 || true
    "$ADB" -s "$SERIAL" shell settings put global transition_animation_scale 0 >/dev/null 2>&1 || true
    "$ADB" -s "$SERIAL" shell settings put global animator_duration_scale 0 >/dev/null 2>&1 || true
    "$ADB" -s "$SERIAL" shell svc power stayon true >/dev/null 2>&1 || true
    "$ADB" -s "$SERIAL" shell settings put system screen_off_timeout 2147483647 >/dev/null 2>&1 || true
    "$ADB" -s "$SERIAL" shell input keyevent 82 >/dev/null 2>&1 || true
    "$ADB" -s "$SERIAL" shell wm dismiss-keyguard >/dev/null 2>&1 || true
    {
        echo "serial=$SERIAL"
        echo "sdk=$("$ADB" -s "$SERIAL" shell getprop ro.build.version.sdk 2>/dev/null | tr -d '\r ')"
        echo "page_size=$("$ADB" -s "$SERIAL" shell getconf PAGE_SIZE 2>/dev/null | tr -d '\r ')"
        echo "fingerprint=$("$ADB" -s "$SERIAL" shell getprop ro.build.fingerprint 2>/dev/null | tr -d '\r')"
        echo "webview=$("$ADB" -s "$SERIAL" shell dumpsys webviewupdate 2>/dev/null | tr -d '\r' | grep -m1 'Current WebView package' | sed 's/^ *//')"
    } > "$LOGS_DIR/device-info.txt" 2>&1
    log "device info: $(tr '\n' ' ' < "$LOGS_DIR/device-info.txt")"
}

setup_device() {
    if [ -n "$SERIAL_ARG" ]; then
        SERIAL="$SERIAL_ARG"
        log "using existing device $SERIAL (not booted/stopped/deleted by this script)"
        log "WARNING: --serial requires the device to have been booted with -dns-server $VPN_E2E_LAB_DNS_EMULATOR_SERVER and to reach the lab; otherwise the DNS-based tests will fail"
        local state
        state="$("$ADB" -s "$SERIAL" get-state 2>&1 | tr -d '\r')"
        [ "$state" = "device" ] || fatal "device $SERIAL is not online (adb get-state: $state)"
        wait_booted 120 || fatal "device $SERIAL did not report boot_completed within 120s"
    else
        # Start the adb server (and create/load the host ADB key) BEFORE booting the emulator:
        # the emulator injects ~/.android/adbkey.pub into the guest via androidboot.qemu.adb.pubkey.
        # If the emulator and the adb client race to create the key, the guest ends up
        # "unauthorized" for the whole boot.
        "$ADB" start-server >/dev/null 2>&1 || true
        local i key adbkey_ready=0
        for i in $(seq 1 30); do
            for key in "${ANDROID_USER_HOME:-$HOME/.android}/adbkey.pub" "$HOME/.android/adbkey.pub"; do
                if [ -s "$key" ]; then
                    adbkey_ready=1
                    break 2
                fi
            done
            sleep 0.5
        done
        [ "$adbkey_ready" = 1 ] || log "warning: adbkey.pub not found before emulator boot; device may report unauthorized"
        EMU_PORT="$(choose_emulator_port)"
        [ -n "$EMU_PORT" ] || fatal "no free emulator port in 5584..5680"
        AVD_NAME="vpn-e2e-$(date +%s)-$$-$RANDOM"
        SERIAL="emulator-$EMU_PORT"
        log "creating disposable AVD $AVD_NAME from $AVD_IMAGE"
        if ! (echo no | "$AVDMANAGER" create avd --force -n "$AVD_NAME" -k "$AVD_IMAGE" -d pixel_6) > "$LOGS_DIR/avd-create.log" 2>&1; then
            log "avdmanager create with -d pixel_6 failed; retrying without -d"
            if ! (echo no | "$AVDMANAGER" create avd --force -n "$AVD_NAME" -k "$AVD_IMAGE") >> "$LOGS_DIR/avd-create.log" 2>&1; then
                fatal "avdmanager create avd failed; see $LOGS_DIR/avd-create.log"
            fi
        fi
        local avd_ini=""
        for avd_ini in "$ANDROID_AVD_HOME/${AVD_NAME}.ini" "$HOME/.android/avd/${AVD_NAME}.ini"; do
            [ -f "$avd_ini" ] && break
        done
        [ -f "$avd_ini" ] || fatal "AVD $AVD_NAME was not created (looked in $ANDROID_AVD_HOME and $HOME/.android/avd)"
        # Old cmdline-tools (e.g. 12.0 on ubuntu-24.04 runners) write `target=android-0` for
        # Major.Minor system images like android-37.0. The emulator then skips the API 37
        # graphics feature setup (Vulkan/GLDirectMem) and SurfaceFlinger crash-loops with
        # "Assertion failed: !rcEnc->featureInfo()->hasReadColorBufferDma". Repair the ini.
        local avd_ini_target avd_image_target
        avd_ini_target="$(sed -n 's/^target=//p' "$avd_ini" | head -1 | tr -d '\r')"
        avd_image_target="$(printf '%s' "$AVD_IMAGE" | awk -F';' '{print $2}')"
        log "AVD ini $avd_ini: target=${avd_ini_target:-<none>} (image $AVD_IMAGE)"
        if [ "$avd_ini_target" = "android-0" ] && [ -n "$avd_image_target" ]; then
            log "WARNING: avdmanager wrote target=android-0 for $AVD_IMAGE (old cmdline-tools); rewriting to target=$avd_image_target"
            sed -i "s/^target=android-0$/target=${avd_image_target}/" "$avd_ini"
        fi
        local -a emu_tcpdump=()
        if [ -n "${PCAP:-}" ]; then
            emu_tcpdump=(-tcpdump "$PCAP")
            log "underlay capture: emulator -tcpdump $PCAP"
        fi
        local -a emu_prefix=()
        if [ -n "${VPN_E2E_LAB_DNS_REDIRECT_PORT:-}" ] && [ "$VPN_E2E_LAB_DNS_REDIRECT_PORT" != "0" ]; then
            local shim_src="$SCRIPT_DIR/lib/dns-port-redirect.c"
            SHIM_SO="$LOGS_DIR/dns-port-redirect.so"
            if ! command -v cc >/dev/null 2>&1; then
                fatal "rootless DNS mode needs a C compiler (cc) to build $shim_src"
            fi
            cc -shared -fPIC -O2 -o "$SHIM_SO" "$shim_src" -ldl > "$LOGS_DIR/dns-shim-build.log" 2>&1 \
                || fatal "failed to build DNS port-redirect shim; see $LOGS_DIR/dns-shim-build.log"
            emu_prefix=(env "LD_PRELOAD=$SHIM_SO" \
                "VPN_E2E_DNS_REDIRECT_PORT=$VPN_E2E_LAB_DNS_REDIRECT_PORT" \
                "VPN_E2E_DNS_SHIM_LOG=$LOGS_DIR/dns-shim.log")
            log "rootless DNS: built shim $SHIM_SO redirecting emulator 127.0.0.1:53 -> :$VPN_E2E_LAB_DNS_REDIRECT_PORT"
        fi
        BOOTED_EMULATOR=1
        log "booting $AVD_NAME headless on port $EMU_PORT (dns-server $VPN_E2E_LAB_DNS_EMULATOR_SERVER)"
        if [ "${#emu_prefix[@]}" -gt 0 ]; then
            "${emu_prefix[@]}" "$EMULATOR" -avd "$AVD_NAME" -port "$EMU_PORT" -no-window -no-snapshot \
                -no-audio -no-boot-anim -gpu swiftshader_indirect -camera-back none \
                -dns-server "$VPN_E2E_LAB_DNS_EMULATOR_SERVER" ${emu_tcpdump[@]+"${emu_tcpdump[@]}"} -memory 3072 \
                > "$LOGS_DIR/emulator.log" 2>&1 &
        else
            "$EMULATOR" -avd "$AVD_NAME" -port "$EMU_PORT" -no-window -no-snapshot \
                -no-audio -no-boot-anim -gpu swiftshader_indirect -camera-back none \
                -dns-server "$VPN_E2E_LAB_DNS_EMULATOR_SERVER" ${emu_tcpdump[@]+"${emu_tcpdump[@]}"} -memory 3072 \
                > "$LOGS_DIR/emulator.log" 2>&1 &
        fi
        EMULATOR_PID=$!
        if ! wait_booted 300; then
            log "emulator log tail:"
            tail -25 "$LOGS_DIR/emulator.log" >&2 || true
            fatal "emulator $AVD_NAME did not boot within 300s"
        fi
        record_check PASS "emulator-booted" "avd=$AVD_NAME port=$EMU_PORT serial=$SERIAL"
    fi
    configure_device
}

# --- install / permission helpers -------------------------------------------------------------

permission_state() {
    local dumps granted appops
    dumps="$("$ADB" -s "$SERIAL" shell dumpsys package app.komikun.dev 2>/dev/null | tr -d '\r')"
    granted="$(printf '%s\n' "$dumps" | grep -oE 'android\.permission\.ACCESS_LOCAL_NETWORK: granted=(true|false)' | head -1 | sed 's/.*granted=//')"
    if [ "$granted" = "true" ] || [ "$granted" = "false" ]; then
        echo "$granted"
        return
    fi
    appops="$("$ADB" -s "$SERIAL" shell appops get app.komikun.dev ACCESS_LOCAL_NETWORK 2>/dev/null | tr -d '\r')"
    case "$appops" in
        *allow*) echo "true" ;;
        *ignore*) echo "false" ;;
        *) echo "unknown" ;;
    esac
}

wait_package_manager() {
    # A fresh Play Store system image keeps booting/optimizing right after sys.boot_completed;
    # the package service can be briefly unavailable (adb install then fails with "Broken
    # pipe" or "device offline"). Wait until it answers and has settled a little.
    local i st
    for i in $(seq 1 120); do
        if [ "$("$ADB" -s "$SERIAL" get-state 2>/dev/null | tr -d '\r')" = "device" ] \
            && "$ADB" -s "$SERIAL" shell pm path android 2>/dev/null | tr -d '\r' | grep -q '^package:'; then
            sleep 5
            return 0
        fi
        sleep 1
    done
    return 1
}

# Installs one APK, retrying transient adb/package-service failures (e.g. "Failure calling
# service package: Broken pipe (32)" / "device offline" right after first boot on CI).
install_apk_retry() {
    local path="$1" logname="$2" label="$3" attempt out rc
    for attempt in 1 2 3 4 5; do
        "$ADB" -s "$SERIAL" wait-for-device >/dev/null 2>&1 || true
        out="$("$ADB" -s "$SERIAL" install -r -t "$path" 2>&1)"
        rc=$?
        printf '=== attempt %d rc=%d ===\n%s\n' "$attempt" "$rc" "$out" >> "$LOGS_DIR/$logname"
        if [ "$rc" -eq 0 ]; then
            record_check PASS "$label" "$(printf '%s' "$out" | tail -1)"
            return 0
        fi
        log "$label attempt $attempt failed (rc=$rc): $(printf '%s' "$out" | tail -1)"
        # Let the device/service settle and re-establish a wedged transport before retrying.
        "$ADB" -s "$SERIAL" reconnect >/dev/null 2>&1 || true
        wait_package_manager || true
        sleep 5
    done
    "$ADB" -s "$SERIAL" logcat -d -v brief > "$LOGS_DIR/${label}-failure-logcat.txt" 2>&1 || true
    "$ADB" devices -l > "$LOGS_DIR/${label}-failure-devices.txt" 2>&1 || true
    record_check FAIL "$label" "5 attempts failed (rc=$rc; see $logname / ${label}-failure-logcat.txt): $(printf '%s' "$out" | tail -2 | tr '\n' ' ')"
    return 1
}

install_apks() {
    "$ADB" -s "$SERIAL" uninstall app.komikun.dev >/dev/null 2>&1 || true
    "$ADB" -s "$SERIAL" uninstall app.komikun.dev.test >/dev/null 2>&1 || true
    : > "$LOGS_DIR/install-apk.log"
    : > "$LOGS_DIR/install-test-apk.log"
    if ! wait_package_manager; then
        "$ADB" -s "$SERIAL" logcat -d -v brief > "$LOGS_DIR/package-manager-not-ready-logcat.txt" 2>&1 || true
        record_check FAIL "package-manager-ready" "pm path android did not answer within 120s"
        return 1
    fi
    install_apk_retry "$APK" install-apk.log "install-apk" || return 1
    install_apk_retry "$TEST_APK" install-test-apk.log "install-test-apk" || return 1
    local inst
    inst="$("$ADB" -s "$SERIAL" shell pm list instrumentation 2>/dev/null | tr -d '\r' | grep -F 'app.komikun.dev.test' | head -1)"
    record_check "$([ -n "$inst" ] && echo PASS || echo FAIL)" "instrumentation-registered" "${inst:-missing}"
    [ -n "$inst" ] || return 1
    local st
    st="$(permission_state)"
    if [ "$st" = "true" ]; then
        "$ADB" -s "$SERIAL" shell pm revoke app.komikun.dev android.permission.ACCESS_LOCAL_NETWORK >/dev/null 2>&1 || true
        sleep 0.5
        st="$(permission_state)"
    fi
    record_check "$([ "$st" = "false" ] && echo PASS || echo FAIL)" "initial-permission-ungranted" "state=$st"
    [ "$st" = "false" ]
}

# --- static checks / cold launch / CA ---------------------------------------------------------

static_checks() {
    if [ "$SKIP_16KB" = 0 ]; then
        if [ -n "$ZIPALIGN" ] && [ -x "$ZIPALIGN" ]; then
            "$ZIPALIGN" -c -P 16 -v 4 "$APK" > "$LOGS_DIR/zipalign.txt" 2>&1
            local rc=$?
            if [ "$rc" -eq 0 ]; then
                record_check PASS "static-zipalign-16kb" "zipalign -c -P 16 -v 4 Verification successful"
            else
                record_check FAIL "static-zipalign-16kb" "exit=$rc; $(tail -3 "$LOGS_DIR/zipalign.txt" | tr '\n' ' ')"
            fi
        else
            record_check FAIL "static-zipalign-16kb" "zipalign not found (looked under ANDROID_HOME/ANDROID_SDK_ROOT and ~/Android/Sdk, ~/Android/SDK, /usr/local/lib/android/sdk build-tools/*)"
        fi
    else
        record_check SKIP "static-zipalign-16kb" "skipped (--skip-16kb-check)"
    fi
    local libout
    libout="$(python3 - "$APK" <<'PY'
import sys, zipfile
try:
    with zipfile.ZipFile(sys.argv[1]) as z:
        info = z.getinfo("lib/x86_64/libam-go.so")
        print("present compress_type=%d size=%d" % (info.compress_type, info.file_size))
except KeyError:
    print("missing lib/x86_64/libam-go.so")
except Exception as exc:
    print("error %s" % exc)
PY
)"
    case "$libout" in
        present*) record_check PASS "static-apk-libam-go" "$libout" ;;
        *) record_check FAIL "static-apk-libam-go" "$libout" ;;
    esac
    local ps
    ps="$("$ADB" -s "$SERIAL" shell getconf PAGE_SIZE 2>/dev/null | tr -d '\r ')"
    printf '%s\n' "$ps" > "$LOGS_DIR/page-size.txt"
    if [ "$ps" = "16384" ]; then
        record_check PASS "static-device-page-size-16kb" "PAGE_SIZE=$ps"
    elif [ "$SKIP_16KB" = 1 ]; then
        record_check SKIP "static-device-page-size-16kb" "PAGE_SIZE=$ps (not enforced: --skip-16kb-check)"
    else
        record_check FAIL "static-device-page-size-16kb" "PAGE_SIZE=${ps:-unknown} (expected 16384; this is the 16 KB job)"
    fi
}

cold_launch_check() {
    "$ADB" -s "$SERIAL" logcat -c >/dev/null 2>&1 || true
    "$ADB" -s "$SERIAL" shell am start -W -n app.komikun.dev/eu.kanade.tachiyomi.ui.main.MainActivity \
        > "$LOGS_DIR/cold-launch-start.txt" 2>&1 || true
    local pid i
    pid=""
    for i in $(seq 1 30); do
        pid="$("$ADB" -s "$SERIAL" shell pidof app.komikun.dev 2>/dev/null | tr -d '\r' | awk '{print $1}')"
        [ -n "$pid" ] && break
        sleep 1
    done
    sleep 2
    "$ADB" -s "$SERIAL" logcat -d -v brief > "$LOGS_DIR/cold-launch-logcat.txt" 2>&1 || true
    printf '%s\n' "$pid" > "$LOGS_DIR/cold-launch-pid.txt"
    if [ -n "$pid" ]; then
        "$ADB" -s "$SERIAL" shell run-as app.komikun.dev cat "/proc/$pid/maps" \
            > "$LOGS_DIR/cold-launch-maps.txt" 2> "$LOGS_DIR/cold-launch-maps.err" || true
    else
        : > "$LOGS_DIR/cold-launch-maps.txt"
    fi
    local -a cargs=(cold-launch --apk "$APK" \
        --logcat "$LOGS_DIR/cold-launch-logcat.txt" \
        --maps "$LOGS_DIR/cold-launch-maps.txt" \
        --pid "$pid")
    if [ "$SKIP_16KB" = 0 ]; then
        cargs+=(--require-16kb)
    fi
    run_checks_py "${cargs[@]}" || true
    "$ADB" -s "$SERIAL" shell am force-stop app.komikun.dev >/dev/null 2>&1 || true
    sleep 0.5
}

ca_install() {
    log "installing lab CA as user CA via Settings UI (can take ~60s on a fresh AVD)"
    mkdir -p "$LOGS_DIR/ca"
    local rc
    VPN_E2E_LOG_DIR="$LOGS_DIR/ca" "$SCRIPT_DIR/install-ca.sh" "$SERIAL" "$VPN_E2E_LAB_CA_CERT" \
        > "$LOGS_DIR/install-ca.log" 2>&1
    rc=$?
    if [ "$rc" -eq 0 ]; then
        HTTPS="true"
        record_check PASS "ca-install" "$(tail -2 "$LOGS_DIR/install-ca.log" | tr '\n' ' ')"
    else
        record_check FAIL "ca-install" "exit=$rc; $(tail -4 "$LOGS_DIR/install-ca.log" | tr '\n' ' ')"
    fi
    return "$rc"
}

# --- instrumentation phases -------------------------------------------------------------------

# Succeeds only when the class printed exactly `OK (<expected> test(s))` and no failure/crash
# markers: `OK (0 tests)` or a filtered/missing class must never count as a pass.
instrumentation_passed() {
    local logf="$1" expected="$2"
    grep -qE "^OK \(${expected} tests?\)" "$logf" || return 1
    grep -q 'FAILURES!!!' "$logf" && return 1
    grep -qE 'INCOMPLETE|Process crashed|INSTRUMENTATION_FAILED|shortMsg=' "$logf" && return 1
    return 0
}

instrumentation_result_detail() {
    local logf="$1" expected="$2"
    local actual
    actual="$(grep -E '^OK \(' "$logf" | tail -1 || true)"
    printf 'expected OK (%s tests); actual=%s; %s' \
        "$expected" "${actual:-<no OK line>}" "$(test_failure_summary "$logf")"
}

test_failure_summary() {
    local logf="$1"
    {
        grep -nE '^[0-9]+\) |FAILURES!!!|INSTRUMENTATION_FAILED|Process crashed|shortMsg=|AssertionError|Timed out|expected:|^junit|INCOMPLETE' "$logf" \
            | head -8 | tr '\n' '; '
    } | cut -c1-450
}

instrumentation_base_args() {
    INSTR_ARGS=(
        -e configA "$B64_A"
        -e configB "$B64_B"
        -e configNoDns "$B64_NODNS"
        -e configLocalEndpoint "$B64_LOCAL"
        -e configPublicEndpoint "$B64_PUBLIC"
        -e httpPort "$HTTP_PORT"
        -e httpsPort "$HTTPS_PORT"
        -e controlPort "$CONTROL_PORT"
        -e httpsEnabled "$HTTPS"
        -e dohProviderId "$DOH_PROVIDER_ID"
        -e appDohHost "$DOH_TEST_HOST"
    )
}

# run_instrumentation <phase> <class> <timeout-seconds> <expected-test-count>
run_instrumentation() {
    local phase="$1" cls="$2" tmo="$3" expected="$4"
    local logf="$LOGS_DIR/$phase.log"
    local -a INSTR_ARGS
    instrumentation_base_args
    log "am instrument komikun.vpn.e2e.$cls (timeout ${tmo}s; expect $expected tests; configs redacted)"
    timeout -k 10 "$tmo" "$ADB" -s "$SERIAL" shell am instrument -w -r \
        -e class "komikun.vpn.e2e.$cls" \
        "${INSTR_ARGS[@]}" \
        app.komikun.dev.test/androidx.test.runner.AndroidJUnitRunner \
        > "$logf" 2>&1
    local rc=$?
    local status detail
    if instrumentation_passed "$logf" "$expected"; then
        status=PASS
        detail="$(grep -E '^OK \(' "$logf" | tail -1)"
    else
        status=FAIL
        detail="rc=$rc; $(instrumentation_result_detail "$logf" "$expected")"
    fi
    record_check "$status" "$phase-test" "$detail"
    if [ "$status" = "FAIL" ]; then
        log "---- $phase failure excerpt (full log: $logf) ----"
        grep -nE 'FAILURES|INSTRUMENTATION_FAILED|Process crashed|shortMsg|^[0-9]+\) |AssertionError|Timed out|at komikun\.vpn\.e2e|Caused by|expected' "$logf" \
            | tail -30 >&2 || true
        log "---- end excerpt ----"
    fi
}

# Starts an instrumentation class in the background (log in INSTR_BG_LOG, pid in INSTR_BG_PID).
start_instrumentation_bg() {
    local phase="$1" cls="$2" timeout_s="$3"
    INSTR_BG_LOG="$LOGS_DIR/$phase.log"
    local -a INSTR_ARGS
    instrumentation_base_args
    log "am instrument komikun.vpn.e2e.$cls in background (timeout ${timeout_s}s; configs redacted)"
    timeout -k 10 "$timeout_s" "$ADB" -s "$SERIAL" shell am instrument -w -r \
        -e class "komikun.vpn.e2e.$cls" \
        "${INSTR_ARGS[@]}" \
        app.komikun.dev.test/androidx.test.runner.AndroidJUnitRunner \
        > "$INSTR_BG_LOG" 2>&1 &
    INSTR_BG_PID=$!
}

# Consumes the background instrumentation started by start_instrumentation_bg and records the
# phase-test check from its log. Waits for the adb client to exit.
# finish_instrumentation_bg <phase> <expected-test-count>
finish_instrumentation_bg() {
    local phase="$1" expected="$2"
    local logf="$INSTR_BG_LOG" rc=0
    if [ -n "${INSTR_BG_PID:-}" ]; then
        wait "$INSTR_BG_PID" 2>/dev/null || rc=$?
        INSTR_BG_PID=""
    fi
    local status detail
    if instrumentation_passed "$logf" "$expected"; then
        status=PASS
        detail="$(grep -E '^OK \(' "$logf" | tail -1)"
    else
        status=FAIL
        detail="rc=$rc; $(instrumentation_result_detail "$logf" "$expected")"
    fi
    record_check "$status" "$phase-test" "$detail"
    if [ "$status" = "FAIL" ]; then
        log "---- $phase failure excerpt (full log: $logf) ----"
        grep -nE 'FAILURES|INSTRUMENTATION_FAILED|Process crashed|shortMsg|^[0-9]+\) |AssertionError|Timed out|at komikun\.vpn\.e2e|Caused by|expected' "$logf" \
            | tail -30 >&2 || true
        log "---- end excerpt ----"
    fi
}

# Sends a raw proxy GET through the device loopback relay from the host `adb shell` (shell UID
# 2000) — a different local UID than the app, matching the relay's real exposure window. Returns
# the combined stdout/stderr; ordinary proxy output is small and the relay closes the connection.
relay_shell_request() {
    local port="$1" cid="$2" http_port="${HTTP_PORT:-80}"
    timeout 20 "$ADB" -s "$SERIAL" shell \
        "printf 'GET http://tunnel.test:${http_port}/tt/relay-shell?cid=${cid} HTTP/1.1\\r\\nHost: tunnel.test:${http_port}\\r\\nConnection: close\\r\\n\\r\\n' | nc 127.0.0.1 ${port}" \
        2>&1 || true
}

# E3 relay header stripping: sends caller Proxy-Authorization (a non-credential marker — the
# relay is unauthenticated and injects its own Basic auth) plus Proxy-Connection/Keep-Alive/TE
# through the live loopback relay. The sentinel records only header-name booleans (the origin
# must never see Proxy-Authorization/Proxy-Connection); the marker value is never logged.
relay_shell_request_headers() {
    local port="$1" cid="$2" http_port="${HTTP_PORT:-80}"
    timeout 20 "$ADB" -s "$SERIAL" shell \
        "printf 'GET http://tunnel.test:${http_port}/tt/relay-headers?cid=${cid} HTTP/1.1\\r\\nHost: tunnel.test:${http_port}\\r\\nProxy-Authorization: Basic e2e-relay-caller-marker\\r\\nProxy-Connection: keep-alive\\r\\nKeep-Alive: timeout=5\\r\\nTE: trailers\\r\\nConnection: close\\r\\n\\r\\n' | nc 127.0.0.1 ${port}" \
        2>&1 || true
}

# Writes host-produced text into the app's private files dir via run-as (debug build) for the
# device test to read/assert (the shell-UID relay result and its close outcome).
write_app_file() {
    local name="$1" content="$2"
    printf '%s' "$content" | "$ADB" -s "$SERIAL" shell \
        "run-as app.komikun.dev sh -c 'cat > /data/data/app.komikun.dev/files/${name}'" \
        >/dev/null 2>&1 || true
}

# --- instrumentation event channel (filesDir file, polled via run-as) -------------------------
# emitE2eEvent appends `vpn_e2e_event=<event> ...` lines to files/e2e_events.log inside the app.
# Reading that file is the primary event channel; the redirected `am instrument -r` output is
# still consulted as a fallback. The file is truncated before each phase that polls events.
clear_app_events() {
    "$ADB" -s "$SERIAL" shell \
        "run-as app.komikun.dev sh -c 'mkdir -p /data/data/app.komikun.dev/files; : > ${APP_EVENTS_REL}'" \
        >/dev/null 2>&1 || true
}

read_app_events() {
    "$ADB" -s "$SERIAL" shell "run-as app.komikun.dev cat ${APP_EVENTS_REL}" \
        2>/dev/null | tr -d '\r' || true
}

# events_mention / event_value live in lib/events.sh (sourced at the top; unit-tested).

force_stop_app() {
    "$ADB" -s "$SERIAL" shell am force-stop app.komikun.dev >/dev/null 2>&1 || true
    sleep 0.5
}

grant_permission_check() {
    local name="$1"
    "$ADB" -s "$SERIAL" shell pm grant app.komikun.dev android.permission.ACCESS_LOCAL_NETWORK \
        > "$LOGS_DIR/$name.log" 2>&1 || true
    local i st=""
    for i in $(seq 1 20); do
        st="$(permission_state)"
        [ "$st" = "true" ] && break
        sleep 0.5
    done
    record_check "$([ "$st" = "true" ] && echo PASS || echo FAIL)" "$name" "state=$st"
    [ "$st" = "true" ]
}

phase_a_run() {
    snapshot_logs
    run_instrumentation phase-a VpnE2eUngrantedTest 300 8
    force_stop_app
    run_checks_py phase-a --state-dir "$STATE_DIR" \
        --sentinel-from "$SENT_FROM" --dns-from "$DNS_FROM" \
        --doh-from "$DOH_FROM" --doh-conn-from "$DOH_CONN_FROM" \
        --control-port "$CONTROL_PORT" || true
    grant_permission_check "A-grant-permission" || true
}

phase_b_run() {
    snapshot_logs
    run_instrumentation phase-b VpnE2eTunnelTest 600 14
    force_stop_app
    local -a bargs=(phase-b --state-dir "$STATE_DIR" \
        --sentinel-from "$SENT_FROM" --dns-from "$DNS_FROM" \
        --doh-from "$DOH_FROM" --doh-conn-from "$DOH_CONN_FROM" \
        --control-port "$CONTROL_PORT")
    if [ "$HTTPS" = "true" ]; then
        bargs+=(--https)
    fi
    run_checks_py "${bargs[@]}" || true
}

phase_c_run() {
    snapshot_logs
    local logf="$LOGS_DIR/phase-c.log"
    clear_app_events
    start_instrumentation_bg phase-c VpnE2eWebViewTest 900
    local relay_ready=0 relay_closed=0 port="" out events hdr_out
    local deadline=$((SECONDS + 900))
    while [ "$SECONDS" -lt "$deadline" ]; do
        events="$(read_app_events)"
        if [ "$relay_ready" = 0 ] && events_mention RELAY_READY "$events" "$logf"; then
            relay_ready=1
            port="$(event_value vpn_e2e_relay_port "$events" "$logf")"
            if [ -n "$port" ]; then
                out="$(relay_shell_request "$port" relay-shell-alive)"
                if printf '%s' "$out" | grep -q 'remote=10\.88\.0\.2'; then
                    record_check PASS "C-host-shell-uid-relay-alive" "port=$port remote=10.88.0.2"
                else
                    record_check FAIL "C-host-shell-uid-relay-alive" "port=$port output=$(printf '%s' "$out" | tr '\n' ' ' | cut -c1-240)"
                fi
                # E3: header-stripping request through the live relay (marker headers only).
                hdr_out="$(relay_shell_request_headers "$port" relay-headers)"
                if printf '%s' "$hdr_out" | grep -q 'remote=10\.88\.0\.2' && \
                    printf '%s' "$hdr_out" | grep -q 'server=tunnel-http'; then
                    record_check PASS "C-host-relay-header-request-forwarded" "port=$port remote=10.88.0.2"
                else
                    record_check FAIL "C-host-relay-header-request-forwarded" "port=$port output=$(printf '%s' "$hdr_out" | tr '\n' ' ' | cut -c1-240)"
                fi
                write_app_file e2e_relay_ready_ack "$out"
            else
                record_check FAIL "C-host-shell-uid-relay-alive" "RELAY_READY event had no port"
                write_app_file e2e_relay_ready_ack ""
            fi
        fi
        if [ "$relay_ready" = 1 ] && [ "$relay_closed" = 0 ] && events_mention RELAY_CLOSED "$events" "$logf"; then
            relay_closed=1
            out="$(relay_shell_request "$port" relay-shell-closed)"
            if printf '%s' "$out" | grep -q 'remote=10\.88'; then
                record_check FAIL "C-host-shell-uid-relay-closed" "closed relay reached tunnel: $(printf '%s' "$out" | tr '\n' ' ' | cut -c1-240)"
            else
                record_check PASS "C-host-shell-uid-relay-closed" "no tunnel reach after close: $(printf '%s' "$out" | tr '\n' ' ' | cut -c1-160)"
            fi
            write_app_file e2e_relay_closed_ack "$out"
        fi
        if ! kill -0 "$INSTR_BG_PID" 2>/dev/null; then
            break
        fi
        sleep 0.5
    done
    if kill -0 "$INSTR_BG_PID" 2>/dev/null; then
        log "phase C instrumentation did not finish within timeout; terminating"
        kill "$INSTR_BG_PID" 2>/dev/null || true
    fi
    finish_instrumentation_bg phase-c 19
    force_stop_app
    local -a cargs=(phase-c --state-dir "$STATE_DIR" \
        --sentinel-from "$SENT_FROM" --dns-from "$DNS_FROM" \
        --doh-from "$DOH_FROM" --doh-conn-from "$DOH_CONN_FROM")
    if [ "$HTTPS" = "true" ]; then
        cargs+=(--https)
    fi
    run_checks_py "${cargs[@]}" || true
}

phase_d_run() {
    snapshot_logs
    run_instrumentation phase-d VpnE2eOnDemandTest 300 1
    force_stop_app
    run_checks_py phase-d --state-dir "$STATE_DIR" \
        --sentinel-from "$SENT_FROM" --dns-from "$DNS_FROM" \
        --doh-from "$DOH_FROM" --doh-conn-from "$DOH_CONN_FROM" || true
}

phase_e_run() {
    snapshot_logs
    local holdlog="$LOGS_DIR/revoke-hold.log"
    clear_app_events
    local -a INSTR_ARGS
    instrumentation_base_args
    log "starting VpnE2eRevokeHoldTest in background (configs redacted)"
    timeout -k 10 240 "$ADB" -s "$SERIAL" shell am instrument -w -r \
        -e class komikun.vpn.e2e.VpnE2eRevokeHoldTest \
        "${INSTR_ARGS[@]}" \
        app.komikun.dev.test/androidx.test.runner.AndroidJUnitRunner \
        > "$holdlog" 2>&1 &
    INSTR_BG_PID=$!
    local i up=0 events=""
    for i in $(seq 1 180); do
        events="$(read_app_events)"
        if events_mention TUNNEL_UP "$events" "$holdlog"; then
            local apppid
            apppid="$("$ADB" -s "$SERIAL" shell pidof app.komikun.dev 2>/dev/null | tr -d '\r ')"
            if [ -n "$apppid" ]; then
                up=1
                break
            fi
        fi
        if ! kill -0 "$INSTR_BG_PID" 2>/dev/null; then
            break
        fi
        sleep 0.5
    done
    if [ "$up" = 1 ]; then
        record_check PASS "E-hold-tunnel-up-event" "TUNNEL_UP observed with app process alive"
        "$ADB" -s "$SERIAL" logcat -c >/dev/null 2>&1 || true
        "$ADB" -s "$SERIAL" shell pm revoke app.komikun.dev android.permission.ACCESS_LOCAL_NETWORK \
            > "$LOGS_DIR/revoke-cmd.log" 2>&1 || true
        local st="" j
        for j in $(seq 1 20); do
            st="$(permission_state)"
            [ "$st" = "false" ] && break
            sleep 0.5
        done
        record_check "$([ "$st" = "false" ] && echo PASS || echo FAIL)" "E-revoke-permission-ungranted" "state=$st"
        # Wait for the background instrumentation to finish (max 45s).
        local exited=0
        for j in $(seq 1 90); do
            if ! kill -0 "$INSTR_BG_PID" 2>/dev/null; then
                exited=1
                break
            fi
            sleep 0.5
        done
        if [ "$exited" = 0 ]; then
            log "background instrumentation still running 45s after revoke; terminating the adb client"
            kill "$INSTR_BG_PID" 2>/dev/null || true
        fi
        wait "$INSTR_BG_PID" 2>/dev/null || true
        INSTR_BG_PID=""
    else
        record_check FAIL "E-hold-tunnel-up-event" "TUNNEL_UP marker not observed within 90s (see $holdlog)"
        if kill -0 "$INSTR_BG_PID" 2>/dev/null; then
            kill "$INSTR_BG_PID" 2>/dev/null || true
        fi
        wait "$INSTR_BG_PID" 2>/dev/null || true
        INSTR_BG_PID=""
    fi
    "$ADB" -s "$SERIAL" logcat -d -v brief > "$LOGS_DIR/revoke-logcat.txt" 2>&1 || true
    local alive=0
    if [ -n "$("$ADB" -s "$SERIAL" shell pidof app.komikun.dev 2>/dev/null | tr -d '\r ')" ]; then
        alive=1
    fi
    run_checks_py phase-e --state-dir "$STATE_DIR" \
        --sentinel-from "$SENT_FROM" --dns-from "$DNS_FROM" \
        --doh-from "$DOH_FROM" --doh-conn-from "$DOH_CONN_FROM" \
        --hold-log "$holdlog" --revoke-logcat "$LOGS_DIR/revoke-logcat.txt" \
        --pid-alive "$alive" || true
    force_stop_app
}

phase_f_run() {
    snapshot_logs
    local logf="$LOGS_DIR/phase-f.log"
    clear_app_events
    start_instrumentation_bg phase-f VpnE2eAfterRevokeTest 300
    local grant_handled=0 events
    local deadline=$((SECONDS + 240))
    while [ "$SECONDS" -lt "$deadline" ]; do
        events="$(read_app_events)"
        if [ "$grant_handled" = 0 ] && events_mention AWAITING_GRANT "$events" "$logf"; then
            grant_handled=1
            grant_permission_check "F-host-grant-on-awaiting" || true
        fi
        if ! kill -0 "$INSTR_BG_PID" 2>/dev/null; then
            break
        fi
        sleep 0.5
    done
    if kill -0 "$INSTR_BG_PID" 2>/dev/null; then
        log "phase F instrumentation did not finish within timeout; terminating"
        kill "$INSTR_BG_PID" 2>/dev/null || true
    fi
    if [ "$grant_handled" = 0 ]; then
        record_check FAIL "F-host-grant-on-awaiting" "AWAITING_GRANT event not observed"
    fi
    finish_instrumentation_bg phase-f 1
    force_stop_app
    run_checks_py phase-f --state-dir "$STATE_DIR" \
        --sentinel-from "$SENT_FROM" --dns-from "$DNS_FROM" \
        --doh-from "$DOH_FROM" --doh-conn-from "$DOH_CONN_FROM" || true
    local st
    st="$(permission_state)"
    record_check "$([ "$st" = "true" ] && echo PASS || echo FAIL)" \
        "F-host-permission-granted" "state=$st"
}

phase_g_run() {
    local st
    st="$(permission_state)"
    if [ "$st" != "true" ]; then
        log "permission not granted after phase F; granting from host before phase G"
        grant_permission_check "G-pre-grant-permission" || true
    fi
    snapshot_logs
    run_instrumentation phase-g VpnE2eRegrantTest 300 1
    force_stop_app
    run_checks_py phase-g --state-dir "$STATE_DIR" \
        --sentinel-from "$SENT_FROM" --dns-from "$DNS_FROM" \
        --doh-from "$DOH_FROM" --doh-conn-from "$DOH_CONN_FROM" || true
}

# --- underlay pcap checks ---------------------------------------------------------------------

underlay_pcap_checks() {
    local names=(
        underlay-pcap-readable
        underlay-pcap-provider-ips-provided
        underlay-pcap-positive-control-direct-tcp
        underlay-pcap-positive-control-tunnel-wg
        underlay-pcap-positive-control-dns
        underlay-pcap-no-appdoh-dns
        underlay-pcap-no-provider-packets
        underlay-pcap-no-provider-tcp443
    )
    if [ -z "${PCAP:-}" ]; then
        local n
        for n in "${names[@]}"; do
            record_check SKIP "$n" "no underlay capture (--serial without --pcap, or --no-pcap)"
        done
        return 0
    fi
    # QEMU's pcap dump is stdio-buffered: stop the disposable emulator (flushing the file and
    # letting the process exit) before parsing. The normal cleanup still deletes the AVD; an
    # already-dead emulator is handled idempotently there.
    if [ "${BOOTED_EMULATOR:-0}" = "1" ] && [ -n "${EMULATOR_PID:-}" ] && [ -n "${SERIAL:-}" ]; then
        "$ADB" -s "$SERIAL" emu kill >/dev/null 2>&1 || true
        local i
        for i in $(seq 1 20); do
            kill -0 "$EMULATOR_PID" 2>/dev/null || break
            sleep 0.5
        done
        if kill -0 "$EMULATOR_PID" 2>/dev/null; then
            kill -TERM "$EMULATOR_PID" 2>/dev/null || true
            sleep 1
            kill -0 "$EMULATOR_PID" 2>/dev/null && kill -KILL "$EMULATOR_PID" 2>/dev/null || true
        fi
        log "stopped disposable emulator for underlay pcap flush: $PCAP"
    fi
    local -a pargs=(underlay-pcap --pcap "$PCAP" \
        --http-port "$HTTP_PORT" \
        --wg-port "$VPN_E2E_LAB_WG_PORT" \
        --appdoh-host "$DOH_TEST_HOST")
    local ip
    for ip in $VPN_E2E_DOH_BOOTSTRAP_IPS; do
        [ -n "$ip" ] && pargs+=(--provider-ip "$ip")
    done
    run_checks_py "${pargs[@]}" || true
}

# Resolved-configuration printout for --dry-run (also used by lib/test-runner.sh).
print_dry_run_config() {
    printf 'APK=%s\n' "$APK"
    printf 'TEST_APK=%s\n' "$TEST_APK"
    printf 'SERIAL_ARG=%s\n' "$SERIAL_ARG"
    printf 'LOGS_DIR=%s\n' "$LOGS_DIR"
    printf 'STATE_DIR=%s\n' "${STATE_DIR:-<auto>}"
    printf 'AVD_IMAGE=%s\n' "$AVD_IMAGE"
    printf 'KEEP_AVD=%s\n' "$KEEP_AVD"
    printf 'KEEP_STATE=%s\n' "$KEEP_STATE"
    printf 'SKIP_16KB=%s\n' "$SKIP_16KB"
    printf 'DO_BUILD=%s\n' "$DO_BUILD"
    printf 'PCAP_ARG=%s\n' "$PCAP_ARG"
    printf 'PCAP_DISABLED=%s\n' "$PCAP_DISABLED"
}

# --- main -------------------------------------------------------------------------------------

main() {
    while [ "$#" -gt 0 ]; do
        case "$1" in
            --apk) [ "$#" -ge 2 ] || die "--apk requires a value"; APK="$2"; shift 2 ;;
            --apk=*) APK="${1#--apk=}"; shift ;;
            --test-apk) [ "$#" -ge 2 ] || die "--test-apk requires a value"; TEST_APK="$2"; shift 2 ;;
            --test-apk=*) TEST_APK="${1#--test-apk=}"; shift ;;
            --serial) [ "$#" -ge 2 ] || die "--serial requires a value"; SERIAL_ARG="$2"; shift 2 ;;
            --serial=*) SERIAL_ARG="${1#--serial=}"; shift ;;
            --logs-dir) [ "$#" -ge 2 ] || die "--logs-dir requires a value"; LOGS_DIR="$2"; shift 2 ;;
            --logs-dir=*) LOGS_DIR="${1#--logs-dir=}"; shift ;;
            --state-dir) [ "$#" -ge 2 ] || die "--state-dir requires a value"; STATE_DIR="$2"; shift 2 ;;
            --state-dir=*) STATE_DIR="${1#--state-dir=}"; shift ;;
            --avd-image) [ "$#" -ge 2 ] || die "--avd-image requires a value"; AVD_IMAGE="$2"; shift 2 ;;
            --avd-image=*) AVD_IMAGE="${1#--avd-image=}"; shift ;;
            --keep-avd) KEEP_AVD=1; shift ;;
            --keep-state) KEEP_STATE=1; shift ;;
            --skip-16kb-check) SKIP_16KB=1; shift ;;
            --pcap) [ "$#" -ge 2 ] || die "--pcap requires a value"; PCAP_ARG="$2"; shift 2 ;;
            --pcap=*) PCAP_ARG="${1#--pcap=}"; shift ;;
            --no-pcap) PCAP_DISABLED=1; shift ;;
            --dry-run) DRY_RUN=1; shift ;;
            --build) DO_BUILD=1; shift ;;
            -h|--help) usage; exit 0 ;;
            *) die "unknown argument: $1 (try --help)" ;;
        esac
    done

    if [ "$PCAP_DISABLED" = 1 ] && [ -n "$PCAP_ARG" ]; then
        die "--pcap and --no-pcap are mutually exclusive"
    fi
    if [ "$DRY_RUN" = 1 ]; then
        print_dry_run_config
        exit 0
    fi

    # Absolute paths for the APKs (gradle/emulator work from different cwds in places).
    case "$APK" in /*) ;; *) APK="$PWD/$APK" ;; esac
    case "$TEST_APK" in /*) ;; *) TEST_APK="$PWD/$TEST_APK" ;; esac
    case "$LOGS_DIR" in /*) ;; *) LOGS_DIR="$PWD/$LOGS_DIR" ;; esac

    # Logs dir is cleaned at start and always kept as the run artifact.
    rm -rf "$LOGS_DIR"
    mkdir -p "$LOGS_DIR"

    # Resolve the underlay capture path: default for a disposable emulator, optional for an
    # external --serial device, empty when disabled.
    if [ "$PCAP_DISABLED" = 1 ]; then
        PCAP=""
    elif [ -n "$PCAP_ARG" ]; then
        case "$PCAP_ARG" in /*) PCAP="$PCAP_ARG" ;; *) PCAP="$PWD/$PCAP_ARG" ;; esac
    elif [ -z "$SERIAL_ARG" ]; then
        PCAP="$LOGS_DIR/emulator-underlay.pcap"
    else
        PCAP=""
    fi

    if [ -z "$STATE_DIR" ]; then
        STATE_DIR="$(mktemp -d "${TMPDIR:-/tmp}/vpn-e2e-state-$$-XXXXXX")" || die "failed to create state dir"
    else
        case "$STATE_DIR" in /*) ;; *) STATE_DIR="$PWD/$STATE_DIR" ;; esac
        mkdir -p "$STATE_DIR"
    fi

    trap 'cleanup $?' EXIT
    trap 'cleanup 130' INT
    trap 'cleanup 143' TERM

    preflight

    if [ "$DO_BUILD" = 1 ]; then
        log "--build: running gradle assembleDebug + assembleDebugAndroidTest"
        mkdir -p /tmp/opencode
        local -a gradle_args=(:app:assembleDebug :app:assembleDebugAndroidTest)
        # A fresh clone without initialized nested hoshidicts submodules cannot configure the
        # dictionary CMake release tasks; skip that native chain locally (CI checks out the
        # submodules recursively and builds it). Does not affect the VPN/OCR Java/Kotlin code.
        if [ ! -f "$REPO_ROOT/core/dictionary/src/main/cpp/hoshidicts/external/utf8proc/CMakeLists.txt" ]; then
            log "--build: nested hoshidicts submodules not initialized; excluding :core:dictionary CMake tasks"
            gradle_args+=(
                -x ':core:dictionary:configureCMakeRelease[x86_64]'
                -x ':core:dictionary:configureCMakeRelease[arm64-v8a]'
                -x ':core:dictionary:configureCMakeRelease[armeabi-v7a]'
                -x ':core:dictionary:buildCMakeRelease[x86_64]'
                -x ':core:dictionary:buildCMakeRelease[arm64-v8a]'
                -x ':core:dictionary:buildCMakeRelease[armeabi-v7a]'
                -x ':core:dictionary:externalNativeBuildRelease'
            )
        fi
        if (cd "$REPO_ROOT" && flock /tmp/opencode/gradle.lock ./gradlew "${gradle_args[@]}") \
            > "$LOGS_DIR/build.log" 2>&1; then
            record_check PASS "build" "gradle :app:assembleDebug :app:assembleDebugAndroidTest"
        else
            fatal "gradle build failed; see $LOGS_DIR/build.log"
        fi
        [ -f "$APK" ] || fatal "build did not produce $APK"
        [ -f "$TEST_APK" ] || fatal "build did not produce $TEST_APK"
    fi

    start_lab
    setup_device
    prepare_underlay_capture

    if ! install_apks; then
        fatal "APK install/instrumentation setup failed"
    fi

    static_checks
    cold_launch_check

    if ! ca_install; then
        fatal "lab CA install failed; stopping before the HTTPS/granted phases"
    fi

    phase_a_run
    phase_b_run
    phase_c_run
    phase_d_run
    phase_e_run
    phase_f_run
    phase_g_run

    underlay_pcap_checks

    finalize 0
    if [ "$FAIL_COUNT" -gt 0 ]; then
        exit 1
    fi
    exit 0
}

# Allow lib/test-runner.sh to source the pure helpers (validate_doh_bootstrap_ips) without
# running the suite.
if [ "${BASH_SOURCE[0]}" = "$0" ]; then
    main "$@"
fi
