#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Pure event-line parsing helpers for scripts/vpn-e2e/run-e2e.sh.
#
# Instrumentation emits `vpn_e2e_event=<name> <key>=<value> ...` lines to the app's
# filesDir/e2e_events.log (read by the runner over `adb shell run-as`) and, as a fallback,
# the same event through `sendStatus` in the `am instrument -r` output. These helpers match
# both channels; they are sourced by run-e2e.sh and unit-tested by lib/test-runner.sh.

# events_mention <name> <events-text> [log-file]
# Succeeds when the combined event text mentions `vpn_e2e_event=<name>` (a whole token, not
# a prefix of a longer event name) or the log has the status-bundle/printed form.
events_mention() {
    local name="$1" events="$2" logf="${3:-}"
    if printf '%s\n' "$events" | grep -qE "vpn_e2e_event=${name}([[:space:]]|$)"; then
        return 0
    fi
    if [ -n "$logf" ] && [ -f "$logf" ] && \
        grep -qE "vpn_e2e_event=${name}([^A-Za-z0-9_]|$)|VPN_E2E_EVENT:${name}([^A-Za-z0-9_]|$)" "$logf" >/dev/null 2>&1; then
        return 0
    fi
    return 1
}

# event_value <key> <events-text> [log-file]
# Prints the last `<key>=<value>` from the event file, falling back to the log file.
event_value() {
    local key="$1" events="$2" logf="${3:-}" value=""
    value="$(printf '%s\n' "$events" | grep -o "${key}=[^[:space:]]*" | tail -1 | cut -d= -f2- || true)"
    if [ -z "$value" ] && [ -n "$logf" ] && [ -f "$logf" ]; then
        value="$(grep -o "${key}=[^[:space:]]*" "$logf" 2>/dev/null | tail -1 | cut -d= -f2- || true)"
    fi
    printf '%s' "$value"
}
