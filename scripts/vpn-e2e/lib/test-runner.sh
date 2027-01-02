#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Offline self-test for the VPN E2E runner/scripts (no device, no Docker, no emulator).
#
# Covers:
#   * shell syntax of run-e2e.sh / lab.sh / install-ca.sh / lab/entrypoint.sh;
#   * run-e2e.sh option parsing and flag semantics via --dry-run (defaults, --keep-avd,
#     --keep-state, --skip-16kb-check, --build, --serial, --pcap, --no-pcap, = forms,
#     unknown args, missing values, --pcap/--no-pcap exclusion);
#   * --dry-run has no side effects (does not delete/create the logs dir or state dir);
#   * lab.sh argument validation (--help, unknown argument, missing --state-dir).
#
# Live device behaviour of --serial/--keep-avd/--keep-state/--skip-16kb-check (uninstall vs
# keep, AVD kept vs deleted, SKIP vs PASS for 16 KB gates) is asserted during real runs by
# the checks/summary; this self-test pins the parsing and no-side-effect contract.
set -u -o pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
RUN="$SCRIPT_DIR/run-e2e.sh"
LAB="$SCRIPT_DIR/lab.sh"
PASS=0
FAIL=0

check() {
    local name="$1" ok="$2" detail="${3:-}"
    if [ "$ok" = "1" ]; then
        PASS=$((PASS + 1))
        printf 'PASS %s%s\n' "$name" "${detail:+ - $detail}"
    else
        FAIL=$((FAIL + 1))
        printf 'FAIL %s%s\n' "$name" "${detail:+ - $detail}"
    fi
}

# 1. shell syntax
for f in "$RUN" "$LAB" "$SCRIPT_DIR/install-ca.sh" "$SCRIPT_DIR/lib/events.sh"; do
    if bash -n "$f" 2>/dev/null; then
        check "syntax-$(basename "$f")" 1
    else
        check "syntax-$(basename "$f")" 0 "bash -n failed"
    fi
done
if sh -n "$SCRIPT_DIR/lab/entrypoint.sh" 2>/dev/null; then
    check "syntax-entrypoint.sh" 1
else
    check "syntax-entrypoint.sh" 0 "sh -n failed"
fi

# 2. --help documents the flags
help_out="$("$RUN" --help 2>&1)"
for flag in --serial --keep-avd --keep-state --skip-16kb-check --pcap --no-pcap --dry-run --build; do
    if printf '%s\n' "$help_out" | grep -q -- "$flag"; then
        check "help-documents-$flag" 1
    else
        check "help-documents-$flag" 0 "missing from usage"
    fi
done

# 3. dry-run defaults (given real-looking paths so APK existence is never required in dry-run)
TMP_ROOT="$(mktemp -d "${TMPDIR:-/tmp}/vpn-e2e-runner-selftest-XXXXXX")" || exit 1
trap 'rm -rf "$TMP_ROOT"' EXIT

out="$("$RUN" --dry-run --apk "$TMP_ROOT/a.apk" --test-apk "$TMP_ROOT/t.apk" --logs-dir "$TMP_ROOT/logs" --state-dir "$TMP_ROOT/state" 2>&1)"
rc=$?
check "dry-run-exits-zero" "$([ "$rc" = 0 ] && echo 1 || echo 0)" "rc=$rc"
for expect in KEEP_AVD=0 KEEP_STATE=0 SKIP_16KB=0 DO_BUILD=0 PCAP_DISABLED=0 "PCAP_ARG=" "SERIAL_ARG="; do
    if printf '%s\n' "$out" | grep -qxF -- "$expect"; then
        check "dry-run-default-$expect" 1
    else
        check "dry-run-default-$expect" 0
    fi
done
if [ ! -e "$TMP_ROOT/logs" ] && [ ! -e "$TMP_ROOT/state" ]; then
    check "dry-run-no-side-effects" 1
else
    check "dry-run-no-side-effects" 0 "logs/state dir created"
fi

# 4. explicit flags (both space and = forms)
out="$("$RUN" --dry-run --apk=/x/a.apk --test-apk=/x/t.apk --logs-dir=/x/logs \
    --keep-avd --keep-state --skip-16kb-check --build --serial emulator-5554 \
    --avd-image "system-images;test;img" --pcap /x/cap.pcap 2>&1)"
rc=$?
check "dry-run-flags-exit" "$([ "$rc" = 0 ] && echo 1 || echo 0)" "rc=$rc"
for expect in KEEP_AVD=1 KEEP_STATE=1 SKIP_16KB=1 DO_BUILD=1 \
    SERIAL_ARG=emulator-5554 PCAP_ARG=/x/cap.pcap PCAP_DISABLED=0 \
    APK=/x/a.apk TEST_APK=/x/t.apk LOGS_DIR=/x/logs; do
    if printf '%s\n' "$out" | grep -qxF -- "$expect"; then
        check "dry-run-flag-$expect" 1
    else
        check "dry-run-flag-$expect" 0 "$(printf '%s\n' "$out" | tr '\n' ' ' | cut -c1-200)"
    fi
done
if printf '%s\n' "$out" | grep -qxF 'AVD_IMAGE=system-images;test;img'; then
    check "dry-run-avd-image" 1
else
    check "dry-run-avd-image" 0
fi

# 5. --no-pcap
out="$("$RUN" --dry-run --no-pcap --apk /x/a.apk --test-apk /x/t.apk 2>&1)"
check "dry-run-no-pcap-exit" "$([ $? = 0 ] && echo 1 || echo 0)"
if printf '%s\n' "$out" | grep -qxF 'PCAP_DISABLED=1'; then
    check "dry-run-no-pcap-flag" 1
else
    check "dry-run-no-pcap-flag" 0
fi

# 6. error paths
"$RUN" --pcap /x/cap.pcap --no-pcap --dry-run >/dev/null 2>&1
rc=$?
check "pcap-no-pcap-mutually-exclusive" "$([ "$rc" = 2 ] && echo 1 || echo 0)" "rc=$rc"
"$RUN" --unknown-option >/dev/null 2>&1
rc=$?
check "unknown-option-exit-2" "$([ "$rc" = 2 ] && echo 1 || echo 0)" "rc=$rc"
"$RUN" --apk >/dev/null 2>&1
rc=$?
check "missing-option-value-exit-2" "$([ "$rc" = 2 ] && echo 1 || echo 0)" "rc=$rc"

# 6b. event-channel parsing helpers (lib/events.sh)
if bash -n "$SCRIPT_DIR/lib/events.sh" 2>/dev/null; then
    check "syntax-events.sh" 1
else
    check "syntax-events.sh" 0
fi
# shellcheck source=events.sh
. "$SCRIPT_DIR/lib/events.sh"
event_log="$TMP_ROOT/events.log"
printf 'INSTRUMENTATION_STATUS: vpn_e2e_event=RELAY_READY vpn_e2e_relay_port=4444\n' > "$event_log"
check "event-file-match" "$(events_mention RELAY_READY 'vpn_e2e_event=RELAY_READY vpn_e2e_relay_port=4444' && echo 1 || echo 0)"
check "event-file-no-prefix-match" "$(events_mention RELAY_READY 'vpn_e2e_event=RELAY_READY_EXTRA' && echo 0 || echo 1)"
check "event-file-fallback-log" "$(events_mention RELAY_READY '' "$event_log" && echo 1 || echo 0)"
check "event-log-no-false-positive" "$(events_mention TUNNEL_UP '' "$event_log" && echo 0 || echo 1)"
check "event-log-printed-form" "$(tmp="$TMP_ROOT/printed.log"; printf 'VPN_E2E_EVENT:AWAITING_GRANT\n' > "$tmp"; events_mention AWAITING_GRANT '' "$tmp" && echo 1 || echo 0)"
check "event-value-file" "$([ "$(event_value vpn_e2e_relay_port 'vpn_e2e_event=RELAY_READY vpn_e2e_relay_port=4567' "$event_log")" = 4567 ] && echo 1 || echo 0)"
printed_log="$TMP_ROOT/printed2.log"
printf 'vpn_e2e_event=RELAY_READY vpn_e2e_relay_port=5555\n' > "$printed_log"
check "event-value-log-fallback" "$([ "$(event_value vpn_e2e_relay_port '' "$printed_log")" = 5555 ] && echo 1 || echo 0)"
check "event-value-missing-empty" "$([ -z "$(event_value no_such_key 'vpn_e2e_event=X' '')" ] && echo 1 || echo 0)"

# 6c. DoH bootstrap IP guard helper (sourced from run-e2e.sh; the old inline loop iterated
# zero times on an empty/whitespace-only list and accepted it silently).
doh_guard() {
    ( . "$RUN"; validate_doh_bootstrap_ips "$@" ) >/dev/null 2>&1
}
if doh_guard "1.12.12.12 120.53.53.53"; then
    check "doh-guard-accepts-list" 1
else
    check "doh-guard-accepts-list" 0
fi
if doh_guard "1.12.12.12"; then
    check "doh-guard-accepts-single" 1
else
    check "doh-guard-accepts-single" 0
fi
for bad in "" "   " "not-an-ip" "1.12.12.12 bad" "1.12.12.999" "1.2.3"; do
    if doh_guard "$bad"; then
        check "doh-guard-rejects-$(printf '%s' "${bad:-empty}" | tr ' .' '__')" 0 "accepted '$bad'"
    else
        check "doh-guard-rejects-$(printf '%s' "${bad:-empty}" | tr ' .' '__')" 1
    fi
done

# 7. lab.sh argument validation
if "$LAB" --help >/dev/null 2>&1; then
    check "lab-help-exits-zero" 1
else
    check "lab-help-exits-zero" 0
fi
"$LAB" bogus >/dev/null 2>&1
rc=$?
check "lab-unknown-arg-nonzero" "$([ "$rc" != 0 ] && echo 1 || echo 0)" "rc=$rc"
"$LAB" up >/dev/null 2>&1
rc=$?
check "lab-up-requires-state-dir" "$([ "$rc" != 0 ] && echo 1 || echo 0)" "rc=$rc"

printf 'runner self-test: %d passed, %d failed (of %d)\n' "$PASS" "$FAIL" "$((PASS + FAIL))"
[ "$FAIL" = 0 ]
