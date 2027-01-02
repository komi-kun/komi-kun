#!/usr/bin/env bash
# Install a lab CA certificate as a user CA on a booted Android emulator/device.
#
# Usage: scripts/vpn-e2e/install-ca.sh <serial> <ca-cert-path>
#
# The certificate is pushed to /sdcard/Download/vpn-e2e-ca.crt, installed
# through Settings (non-root API 37 refuses direct CertInstaller CA installs)
# and verified by SHA-256 fingerprint in Settings -> Trusted credentials -> User.
#
# Environment:
#   VPN_E2E_LOG_DIR   where UI dumps/screenshots are written on failure
#                     (default: /tmp/vpn-e2e-ca-logs)
#   ANDROID_HOME / ANDROID_SDK_ROOT   used to locate adb (platform-tools/adb)
#   PATH              fallback for `adb`, plus ~/Android/Sdk/platform-tools/adb
set -euo pipefail

if [ "$#" -ne 2 ]; then
  echo "usage: $0 <serial> <ca-cert-path>" >&2
  exit 2
fi

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PYTHON="${VPN_E2E_PYTHON:-python3}"
exec "$PYTHON" "$here/lib/install-ca.py" "$1" "$2"
