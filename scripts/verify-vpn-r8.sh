#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# verify-vpn-r8.sh — build-time smoke gate for the minified (:core:vpn consumer rules + :app R8)
# VPN build.
#
# The in-app VPN depends on WG Tunnel 1.14.9 (com.wgtunnel.parser / com.wgtunnel.backend /
# com.wgtunnel.hevtunnel), whose config models are kotlinx.serialization classes and whose
# backend/JNI surface is resolved from native code by name. It also persists komikun.vpn models
# as JSON. This script proves a shrunk nightly/release APK still retains those critical classes
# and methods:
#   1. the R8 mapping file (app/build/outputs/mapping/nightly/mapping.txt) lists the required
#      classes and key methods; and
#   2. when `dexdump` is available, the APK's classes*.dex actually *define* those classes.
#
# It never touches the network and does not rebuild: run it after `./gradlew :app:assembleNightly`.
# Nothing remains device-validated on the minified build (serialization round-trips, tunnel
# start/stop, JNI calls and WebView proxy traffic still need the on-device E2E suite).
#
# Usage:
#   scripts/verify-vpn-r8.sh [--apk PATH] [--mapping PATH]
#
# Defaults:
#   APK     app/build/outputs/apk/nightly/*universal*.apk
#   MAPPING app/build/outputs/mapping/nightly/mapping.txt
set -euo pipefail

usage() {
    cat <<'EOF'
Usage: verify-vpn-r8.sh [--apk PATH] [--mapping PATH]

Inspects the minified nightly APK and its R8 mapping for the classes/methods the in-app VPN
requires at runtime (WG Tunnel parser/backend/serializers, JNI bridges, komikun.vpn models and
routing entry points). Exits non-zero when any required class/method is missing.
EOF
}

APK=""
MAPPING=""
while [ $# -gt 0 ]; do
    case "$1" in
        --apk)
            [ $# -ge 2 ] || { echo "verify-vpn-r8: --apk requires a value" >&2; exit 2; }
            APK="$2"
            shift 2
            ;;
        --mapping)
            [ $# -ge 2 ] || { echo "verify-vpn-r8: --mapping requires a value" >&2; exit 2; }
            MAPPING="$2"
            shift 2
            ;;
        -h | --help)
            usage
            exit 0
            ;;
        *)
            echo "verify-vpn-r8: unknown argument: $1" >&2
            usage >&2
            exit 2
            ;;
    esac
done

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

if [ -z "$APK" ]; then
    APK="$(find "$REPO_ROOT/app/build/outputs/apk/nightly" -maxdepth 1 -name '*universal*.apk' 2>/dev/null | sort | head -1 || true)"
fi
if [ -z "$MAPPING" ]; then
    MAPPING="$REPO_ROOT/app/build/outputs/mapping/nightly/mapping.txt"
fi

FAIL=0

pass() {
    printf 'PASS %s\n' "$1"
}

fail() {
    FAIL=1
    printf 'FAIL %s - %s\n' "$1" "${2:-}"
}

if [ ! -f "$APK" ]; then
    echo "verify-vpn-r8: minified APK not found: $APK (run ./gradlew :app:assembleNightly)" >&2
    exit 1
fi
if [ ! -s "$MAPPING" ]; then
    echo "verify-vpn-r8: R8 mapping not found/empty: $MAPPING (run ./gradlew :app:assembleNightly without -Pdisable-code-shrink)" >&2
    exit 1
fi

# Classes that MUST be defined in the shrunk dex. Any stripping/renaming of these is a runtime
# failure (serialization, config parsing, JNI callbacks or the VPN state/routing seam).
REQUIRED_CLASSES=(
    'com.wgtunnel.parser.Config'
    'com.wgtunnel.parser.Config$$serializer'
    'com.wgtunnel.parser.ActiveConfig'
    'com.wgtunnel.parser.ActiveConfig$$serializer'
    'com.wgtunnel.parser.InterfaceSection'
    'com.wgtunnel.parser.PeerSection'
    'com.wgtunnel.backend.BackendRuntime'
    'com.wgtunnel.backend.TunnelBackend'
    'com.wgtunnel.backend.model.dns.TunnelDnsConfig'
    'com.wgtunnel.backend.model.dns.TunnelDnsConfig$$serializer'
    'com.wgtunnel.backend.dns.NativeDnsResolver'
    'com.wgtunnel.backend.dns.UnderlayDnsBridge'
    'com.wgtunnel.backend.StrictSplitBridge'
    'com.wgtunnel.backend.TunnelStatusCallback'
    'com.wgtunnel.backend.SocketProtector'
    'com.wgtunnel.hevtunnel.TProxyService'
    'komikun.vpn.profile.VpnProfileMetadata'
    'komikun.vpn.profile.VpnProfileMetadata$$serializer'
    'komikun.vpn.config.ConfigProcessor'
    'komikun.vpn.prefs.VpnPreferences'
    'komikun.vpn.routing.KunRoutedClientFactory'
    'komikun.vpn.routing.ExtensionProxyRelayManager'
    'komikun.vpn.relay.LoopbackHttpRelay'
    'komikun.vpn.tunnel.VpnTunnelManager'
    'komikun.network.KunDefaultProxySelector'
    'komikun.network.KunNetworkRouting'
)

# Key methods whose presence proves the class was kept with its callable surface, not just as an
# empty stub (parser entry points, serializer accessors, the native bridge callbacks).
REQUIRED_MEMBERS=(
    'parseQuickString(java.lang.String)'
    'asQuickString()'
    'serializer()'
    'allow(java.lang.String,java.lang.String,int,java.lang.String,int)'
    'resolveHostBootstrap(java.lang.String'
    'onStatus(int,int)'
    'bypass(int)'
)

echo "verify-vpn-r8: APK=$APK"
echo "verify-vpn-r8: MAPPING=$MAPPING"

# --- 1. Mapping checks (classes and methods retained by R8) --------------------------------
for cls in "${REQUIRED_CLASSES[@]}"; do
    if awk -v cls="$cls" 'index($0, cls " -> ") == 1 { found=1 } END { exit !found }' "$MAPPING"; then
        pass "mapping-class: $cls"
    else
        fail "mapping-class: $cls" "missing from mapping.txt"
    fi
done

for member in "${REQUIRED_MEMBERS[@]}"; do
    if awk -v needle="$member" 'index($0, needle) > 0 { found=1 } END { exit !found }' "$MAPPING"; then
        pass "mapping-member: $member"
    else
        fail "mapping-member: $member" "missing from mapping.txt"
    fi
done

# --- 2. DEX defined-class checks (when dexdump is available) -------------------------------
find_dexdump() {
    local root="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
    local candidate=""
    if [ -n "$root" ] && [ -d "$root/build-tools" ]; then
        candidate="$(ls -1d "$root"/build-tools/*/dexdump 2>/dev/null | sort -V | tail -1 || true)"
    fi
    if [ -n "$candidate" ] && [ -x "$candidate" ]; then
        printf '%s' "$candidate"
        return
    fi
    command -v dexdump 2>/dev/null || true
}

DEXDUMP="$(find_dexdump)"
if [ -z "$DEXDUMP" ]; then
    echo "SKIP dex-class-check - dexdump not found (set ANDROID_HOME or install Android build-tools)"
else
    TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/verify-vpn-r8.XXXXXX")" || exit 1
    trap 'rm -rf "$TMP_DIR"' EXIT
    if ! unzip -q -o "$APK" 'classes*.dex' -d "$TMP_DIR"; then
        fail "dex-extract" "could not extract classes*.dex from $APK"
    else
        DUMP="$TMP_DIR/dexdump.txt"
        : > "$DUMP"
        for dex in "$TMP_DIR"/classes*.dex; do
            [ -f "$dex" ] || continue
            if ! "$DEXDUMP" "$dex" >> "$DUMP" 2>/dev/null; then
                fail "dex-dump" "dexdump failed on $(basename "$dex")"
            fi
        done
        for cls in "${REQUIRED_CLASSES[@]}"; do
            descriptor="L$(printf '%s' "$cls" | tr '.' '/');"
            if grep -qF "Class descriptor  : '$descriptor'" "$DUMP"; then
                pass "dex-class: $descriptor"
            else
                fail "dex-class: $descriptor" "not defined in any classes*.dex"
            fi
        done
        for method in parseQuickString asQuickString; do
            if grep -qF "name          : '$method'" "$DUMP"; then
                pass "dex-method: $method"
            else
                fail "dex-method: $method" "not defined in any classes*.dex"
            fi
        done
    fi
fi

if [ "$FAIL" -ne 0 ]; then
    echo "verify-vpn-r8: FAILED — the minified build stripped a required VPN class/method; check core/vpn/consumer-rules.pro"
    exit 1
fi
echo "verify-vpn-r8: OK — ${#REQUIRED_CLASSES[@]} required class(es) and ${#REQUIRED_MEMBERS[@]} member(s) retained in the minified build"
