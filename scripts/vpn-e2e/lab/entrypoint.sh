#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Container entrypoint: bring up wg0 (kernel if possible, wireguard-go fallback),
# assign tunnel addresses, then exec the Python server (DNS + sentinels + control).
set -eu
umask 022

mkdir -p /logs

log() {
    printf '[entrypoint] %s\n' "$*"
}

log "configuring wg0 (preferring kernel wireguard)"
wg_path=""
if ip link add wg0 type wireguard 2>/tmp/wg-kernel.err; then
    wg_path="kernel-wireguard"
    log "wg0 created via kernel wireguard module"
else
    kernel_err="$(cat /tmp/wg-kernel.err 2>/dev/null || true)"
    log "kernel wireguard unavailable: ${kernel_err}"
    if command -v wireguard-go >/dev/null 2>&1; then
        if wireguard-go wg0; then
            wg_path="wireguard-go"
            log "wg0 created via userspace wireguard-go"
        else
            log "wireguard-go wg0 failed; cannot create wg0"
            exit 1
        fi
    else
        log "no kernel wireguard support and wireguard-go is not installed; cannot create wg0"
        exit 1
    fi
fi
printf '%s\n' "$wg_path" > /logs/wg-path.txt
printf '%s\n' "$wg_path" > /tmp/wg-path

wg setconf wg0 /config/server-wg.conf
ip addr add 10.88.0.1/24 dev wg0
ip link set wg0 up

# Tunnel-local service addresses: DNS 10.88.0.53, HTTP/HTTPS sentinel 10.88.0.81.
# Both live on loopback inside the container, so no forwarding/iptables is needed.
ip addr add 10.88.0.53/32 dev lo
ip addr add 10.88.0.81/32 dev lo

log "wg0 ready (path=${wg_path}, listen-port=$(wg show wg0 listen-port 2>/dev/null || echo unknown))"

exec python3 -u /app/server.py
