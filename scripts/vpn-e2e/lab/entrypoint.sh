#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Container entrypoint: bring up wg0 (kernel if possible, wireguard-go fallback),
# assign tunnel addresses and the app DoH bootstrap IPs, then exec the Python
# server (DNS + DoH + sentinels + control).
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
# The sentinel listens on the lab's numeric HTTP/HTTPS sentinel ports on this
# address while the direct sentinel binds the container bridge IP on the same
# numeric ports; nothing is forwarded/NATed inside the container.
ip addr add 10.88.0.53/32 dev lo
ip addr add 10.88.0.81/32 dev lo

# In-tunnel app-DoH endpoint: assign the chosen app DoH provider's literal bootstrap
# IPs to lo so a tunnel-routed DoH dial to one of them is delivered to server.py's
# TLS DoH listener (client AllowedIPs is 0.0.0.0/0, so those destinations enter wg0).
for doh_ip in ${VPN_E2E_DOH_BIND_IPS:-}; do
    case "$doh_ip" in
        *[!0-9.]*|"") log "ignoring malformed DoH bind IP '${doh_ip}'"; continue ;;
    esac
    ip addr add "${doh_ip}/32" dev lo
    log "DoH bootstrap IP ${doh_ip}/32 assigned to lo"
done

log "wg0 ready (path=${wg_path}, listen-port=$(wg show wg0 listen-port 2>/dev/null || echo unknown))"

exec python3 -u /app/server.py
