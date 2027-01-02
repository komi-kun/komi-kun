# SPDX-License-Identifier: Apache-2.0
# Isolated WireGuard test lab for the komi-kun in-app VPN end-to-end harness.
# Runs everything (WireGuard, DNS, HTTP/HTTPS sentinels, control server) inside
# one container on a user-defined bridge network; no host network/sysctl/iptables
# changes are made by the lab itself.
FROM alpine:3.20

RUN apk add --no-cache \
        wireguard-tools \
        iproute2 \
        python3 \
        openssl \
        ca-certificates \
    && (apk add --no-cache wireguard-go || true)

COPY entrypoint.sh /app/entrypoint.sh
COPY server.py /app/server.py

RUN chmod 0755 /app/entrypoint.sh /app/server.py

# Some hosts (e.g. CachyOS/Arch with AppArmor) attach a path-based
# "wg (enforce)" AppArmor profile to /usr/bin/wg that denies reading the config
# file inside containers. Same binary at /usr/local/bin/wg, which precedes
# /usr/bin in Alpine's PATH, keeps wg usable everywhere without host changes.
RUN cp /usr/bin/wg /usr/local/bin/wg && chmod 0755 /usr/local/bin/wg

# Sentinel port numbers are chosen per run by lab.sh and passed as env; only
# the fixed control/DNS/WireGuard ports can be listed here.
EXPOSE 51820/udp 53/udp 8090/tcp

ENTRYPOINT ["/app/entrypoint.sh"]
