#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Host-side control script for the isolated WireGuard E2E test lab.
#
#   scripts/vpn-e2e/lab.sh up --state-dir <dir>
#   scripts/vpn-e2e/lab.sh down --state-dir <dir>
#   scripts/vpn-e2e/lab.sh status --state-dir <dir>
#
# Everything network-related stays inside a Docker container on a user-defined
# bridge network. The subnet is chosen per run from a free 172.30.N.0/24 or
# 172.31.N.0/24 candidate (scanned against existing Docker networks) so
# concurrent local runs do not collide; the container is always .2. Host ports
# are published on 127.0.0.1 only, ephemeral. No host network/sysctl/iptables/
# route changes. Keys and certs are generated fresh into the ephemeral state
# directory and never printed.
#
# Sentinel leak-trap ports: one free high TCP port (P) for HTTP and one (Q) for
# HTTPS are picked per run. The tunnel sentinel binds 10.88.0.81:P and
# 10.88.0.81:Q; the direct sentinel binds the container bridge IP on the SAME
# numeric P/Q and is published on host 127.0.0.1:P / 127.0.0.1:Q (which the
# emulator reaches as 10.0.2.2:P / 10.0.2.2:Q via the system DNS zone). A
# direct leak of a tunnel hostname therefore reaches the direct sentinel on the
# same numeric port, and a tunnel leak of direct.test reaches the tunnel
# sentinel on it.
#
# System DNS reachability (rootful vs rootless Docker):
#   The lab's system DNS answers on <chosen-subnet>.2:53 inside the container
#   (passed to the container as VPN_E2E_SYSTEM_DNS_IP). With rootful Docker the
#   host can reach that container IP directly, so `up` exposes
#   `VPN_E2E_LAB_DNS_EMULATOR_SERVER=<that IP>` (pass it to the emulator's
#   `-dns-server`) and `VPN_E2E_LAB_DNS_REDIRECT_PORT=0`.
#   With rootless Docker the container IP is unreachable from the host, and
#   neither rootlesskit nor an unprivileged user may bind host loopback port 53
#   (privileged port). `up` therefore ALSO publishes 53/udp on an ephemeral
#   127.0.0.1:<dns_port> and, when the container IP probe fails, exposes
#   `VPN_E2E_LAB_DNS_EMULATOR_SERVER=127.0.0.1`,
#   `VPN_E2E_LAB_DNS_REDIRECT_PORT=<dns_port>` and
#   `VPN_E2E_LAB_DNS_QUERY_TARGET=127.0.0.1:<dns_port>`. The runner compiles
#   `lib/dns-port-redirect.c` into an LD_PRELOAD shim for the emulator process
#   that rewrites the emulator's 127.0.0.1:53 DNS traffic to that port.
#   `VPN_E2E_LAB_DNS_HOST_PORT` and `VPN_E2E_LAB_DNS_QUERY_TARGET` are always
#   exported for the runner's host-side DNS self-check (`direct.test` -> 10.0.2.2).
#   `VPN_E2E_LAB_DNS_IP` remains the container's system DNS IP (<chosen-subnet>.2).

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
LAB_DIR="$SCRIPT_DIR/lab"

IMAGE="${VPN_E2E_LAB_IMAGE:-komi-kun-vpn-e2e-lab:local}"
# Chosen per run in cmd_up from a free 172.30.N.0/24 / 172.31.N.0/24 candidate.
NET_SUBNET=""
LAB_IP=""
LAB_DNS_IP=""
WG_LISTEN_PORT=51820
LABEL_KEY="komi-kun.vpn-e2e.lab"
HEALTH_TIMEOUT="${VPN_E2E_LAB_HEALTH_TIMEOUT:-60}"

# In-tunnel app-DoH endpoint. Must mirror core/vpn/.../config/DohProviderCatalog.kt:
# PREF_DOH_DNSPOD (id 6), serverName "doh.pub", path "/dns-query", literal IPv4
# bootstrap addresses 1.12.12.12 / 120.53.53.53 (no IPv6 entries). The self-test
# lib/test_e2e_checks.py parses the catalog and rejects drift from these values.
LAB_DOH_PROVIDER_ID=6
LAB_DOH_SERVER_NAME="doh.pub"
LAB_DOH_TEST_HOST="appdoh.test"
LAB_DOH_BOOTSTRAP_IPS="1.12.12.12 120.53.53.53"
LAB_DOH_PORT=443

usage() {
    cat <<'EOF'
Usage:
  lab.sh up --state-dir <dir>
  lab.sh down --state-dir <dir>
  lab.sh status --state-dir <dir>
  lab.sh --help

Commands:
  up      Build the lab image if missing, generate fresh WireGuard keys and a
          fresh test CA/server cert under <dir>, create an isolated bridge
          network + lab container, write <dir>/env.sh and wait until healthy.
  down    Remove ONLY the lab container and network recorded in <dir>/env.sh
          (idempotent; does not sweep other runs' labs). State files stay.
  status  Print the lab container status and control /health result.

Options:
  --state-dir <dir>   Ephemeral state directory (required for up/down/status;
                      created if missing on `up`).
  -h, --help          Show this help.

Environment:
  VPN_E2E_LAB_IMAGE   Image tag to build/use (default komi-kun-vpn-e2e-lab:local)
  VPN_E2E_LAB_HEALTH_TIMEOUT  Seconds to wait for /health (default 60)

Requires host: docker, python3, openssl, wg (wireguard-tools).
The lab network contract:
  tunnel subnet 10.88.0.0/24, wg0 server 10.88.0.1/24, tunnel DNS 10.88.0.53,
  tunnel HTTP/HTTPS sentinel 10.88.0.81:<http-port>/<https-port>; the direct
  HTTP/HTTPS sentinel shares the same numeric ports on the container bridge IP
  (published on host 127.0.0.1:<http-port>/<https-port>); system DNS
  <chosen-subnet>.2:53; clients labA 10.88.0.2, labB 10.88.0.3,
  labNoDns 10.88.0.4, labLocalEndpoint 10.88.0.5, labPublicEndpoint 10.88.0.6.
  In-tunnel app-DoH endpoint: the chosen app DoH provider's literal bootstrap IPs
  (DNSPod: 1.12.12.12, 120.53.53.53; serverName doh.pub; no IPv6) are assigned to
  lo inside the container and served by server.py on :443/TLS (lab CA); it answers
  appdoh.test -> tunnel sentinel 10.88.0.81 (AAA AAAA NODATA) and logs queries to
  logs/doh.jsonl and TLS connection attempts to logs/doh_conns.jsonl.
EOF
}

die() {
    printf 'lab.sh: error: %s\n' "$*" >&2
    exit 1
}

log() {
    printf '[lab] %s\n' "$*" >&2
}

need_cmd() {
    command -v "$1" >/dev/null 2>&1 || die "required host command not found: $1"
}

# Read a simple shell variable from a file without executing it.
read_var() {
    local file="$1" name="$2"
    [ -f "$file" ] || return 0
    sed -n "s/^\(export \)\?${name}=//p" "$file" | tail -n 1 | sed -e 's/^"//' -e 's/"$//' -e "s/^'//" -e "s/'$//"
}

free_port() {
    local proto="$1"
    python3 - "$proto" <<'PY'
import socket, sys
proto = sys.argv[1]
kind = socket.SOCK_DGRAM if proto == "udp" else socket.SOCK_STREAM
s = socket.socket(socket.AF_INET, kind)
s.bind(("127.0.0.1", 0))
print(s.getsockname()[1])
s.close()
PY
}

# Prints the first free 172.30/172.31 N.0/24 subnet not used by an existing
# Docker network (and not in the space-separated $1 exclusion list, used to
# retry when a subnet is taken between the scan and `docker network create`).
pick_free_subnet() {
    local exclude="${1:-}" used b n subnet
    used="$(docker network ls -q 2>/dev/null \
        | xargs -r docker network inspect --format '{{range .IPAM.Config}}{{.Subnet}} {{end}}' 2>/dev/null \
        || true)"
    for b in 31 30; do
        for n in $(seq 250 -1 200); do
            subnet="172.${b}.${n}.0/24"
            case " $used $exclude " in
                *" $subnet "*) continue ;;
            esac
            printf '%s\n' "$subnet"
            return 0
        done
    done
    return 1
}

# UDP DNS query for direct.test against <ip>:<port>; succeeds only when the
# answer is A 10.0.2.2 (the lab's system-zone record). Silent on failure.
dns_probe_direct_test() {
    local ip="$1" port="$2"
    python3 - "$ip" "$port" <<'PY' >/dev/null 2>&1
import socket, struct, sys
ip, port = sys.argv[1], int(sys.argv[2])
qid = 0x5A3C
qname = b"".join(bytes([len(p)]) + p.encode() for p in "direct.test".split(".")) + b"\x00"
pkt = struct.pack("!HHHHHH", qid, 0x0100, 1, 0, 0, 0) + qname + struct.pack("!HH", 1, 1)
s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
s.settimeout(2.0)
try:
    s.sendto(pkt, (ip, port))
    data, _ = s.recvfrom(2048)
finally:
    s.close()
def skip_name(buf, off):
    while True:
        l = buf[off]
        if l == 0:
            return off + 1
        if l & 0xC0 == 0xC0:
            return off + 2
        off += 1 + l
if len(data) < 12:
    sys.exit(1)
rid, flags, qd, an, _ns, _ar = struct.unpack("!HHHHHH", data[:12])
if rid != qid or qd != 1 or an < 1:
    sys.exit(1)
off = skip_name(data, 12) + 4
for _ in range(an):
    off = skip_name(data, off)
    if off + 10 > len(data):
        sys.exit(1)
    rtype, rclass, ttl, rdlen = struct.unpack("!HHIH", data[off:off + 10])
    off += 10
    rdata = data[off:off + rdlen]
    off += rdlen
    if rtype == 1 and rclass == 1 and rdlen == 4 and socket.inet_ntoa(rdata) == "10.0.2.2":
        sys.exit(0)
sys.exit(1)
PY
}

state_dir_abs() {
    local d="$1"
    mkdir -p "$d"
    (cd "$d" && pwd)
}

shell_quote() {
    printf "'%s'" "$(printf '%s' "$1" | sed "s/'/'\\\\''/g")"
}

# --------------------------------------------------------------------------- #
# Key / config / cert generation
# --------------------------------------------------------------------------- #

gen_keypair() {
    # echoes nothing; writes key files into the given directory
    local dir="$1" name="$2"
    wg genkey > "$dir/$name.key"
    chmod 600 "$dir/$name.key"
    wg pubkey < "$dir/$name.key" > "$dir/$name.pub"
    chmod 644 "$dir/$name.pub"
}

write_client_config() {
    local path="$1" priv="$2" address="$3" dns_line="$4" server_pub="$5" endpoint="$6"
    local tmp="$path.tmp"
    {
        printf '[Interface]\n'
        printf 'PrivateKey = %s\n' "$priv"
        printf 'Address = %s\n' "$address"
        if [ -n "$dns_line" ]; then
            printf 'DNS = %s\n' "$dns_line"
        fi
        printf '\n'
        printf '[Peer]\n'
        printf 'PublicKey = %s\n' "$server_pub"
        printf 'Endpoint = %s\n' "$endpoint"
        printf 'AllowedIPs = 0.0.0.0/0\n'
        printf 'PersistentKeepalive = 25\n'
    } > "$tmp"
    chmod 600 "$tmp"
    mv "$tmp" "$path"
}

generate_wireguard() {
    local state="$1" wg_host_port="$2"
    local keys="$state/keys" clients="$state/clients" labcfg="$state/lab-config"
    rm -rf "$keys" "$clients" "$labcfg"
    mkdir -p "$keys" "$clients" "$labcfg"
    chmod 700 "$keys"

    local old_umask
    old_umask="$(umask)"
    umask 077

    gen_keypair "$keys" server
    gen_keypair "$keys" labA
    gen_keypair "$keys" labB
    gen_keypair "$keys" labNoDns
    gen_keypair "$keys" labLocalEndpoint
    gen_keypair "$keys" labPublicEndpoint

    local server_priv server_pub
    server_priv="$(cat "$keys/server.key")"
    server_pub="$(cat "$keys/server.pub")"

    # Server config for `wg setconf` (no Address/PostUp; addresses are assigned
    # by entrypoint.sh so wg-quick/iptables/resolvconf are never involved).
    local server_conf="$labcfg/server-wg.conf"
    {
        printf '[Interface]\n'
        printf 'PrivateKey = %s\n' "$server_priv"
        printf 'ListenPort = %d\n' "$WG_LISTEN_PORT"
        printf '\n'
        for peer in labA:10.88.0.2 labB:10.88.0.3 labNoDns:10.88.0.4; do
            local pname="${peer%%:*}" paddr="${peer##*:}"
            printf '[Peer]\n'
            printf 'PublicKey = %s\n' "$(cat "$keys/$pname.pub")"
            printf 'AllowedIPs = %s/32\n' "$paddr"
            printf '\n'
        done
    } > "$server_conf"
    chmod 600 "$server_conf"

    # Android emulator sees host loopback as 10.0.2.2.
    local emulator_endpoint="10.0.2.2:${wg_host_port}"
    local local_endpoint="peer.local:${wg_host_port}"
    local public_endpoint="192.0.2.1:51820"

    write_client_config "$clients/labA.conf" "$(cat "$keys/labA.key")" \
        "10.88.0.2/32" "10.88.0.53" "$server_pub" "$emulator_endpoint"
    write_client_config "$clients/labB.conf" "$(cat "$keys/labB.key")" \
        "10.88.0.3/32" "10.88.0.53" "$server_pub" "$emulator_endpoint"
    write_client_config "$clients/labNoDns.conf" "$(cat "$keys/labNoDns.key")" \
        "10.88.0.4/32" "" "$server_pub" "$emulator_endpoint"
    write_client_config "$clients/labLocalEndpoint.conf" \
        "$(cat "$keys/labLocalEndpoint.key")" "10.88.0.5/32" "10.88.0.53" \
        "$server_pub" "$local_endpoint"
    write_client_config "$clients/labPublicEndpoint.conf" \
        "$(cat "$keys/labPublicEndpoint.key")" "10.88.0.6/32" "10.88.0.53" \
        "$server_pub" "$public_endpoint"

    chmod 700 "$clients"
    chmod 600 "$clients"/*.conf
    umask "$old_umask"
}

generate_certs() {
    local state="$1"
    local ca="$state/ca"
    rm -rf "$ca"
    mkdir -p "$ca"
    chmod 700 "$ca"

    local old_umask
    old_umask="$(umask)"
    umask 077
    openssl genrsa -out "$ca/ca.key" 2048 >/dev/null 2>&1
    openssl req -x509 -new -nodes -key "$ca/ca.key" -sha256 -days 365 \
        -subj "/CN=komi-kun vpn-e2e lab CA" \
        -addext "basicConstraints=critical,CA:TRUE" \
        -addext "keyUsage=critical,keyCertSign,cRLSign" \
        -out "$ca/ca.crt" >/dev/null 2>&1

    openssl genrsa -out "$ca/server.key" 2048 >/dev/null 2>&1
    openssl req -new -key "$ca/server.key" \
        -subj "/CN=tunnel.test" -out "$ca/server.csr" >/dev/null 2>&1

    cat > "$ca/server.ext.cnf" <<EOF
basicConstraints=CA:FALSE
keyUsage=critical,digitalSignature,keyEncipherment
extendedKeyUsage=serverAuth
subjectAltName=DNS:tunnel.test,DNS:webview.test,DNS:sw.test,DNS:direct.test,DNS:${LAB_DOH_SERVER_NAME},IP:10.88.0.81,IP:10.0.2.2,IP:127.0.0.1
EOF

    openssl x509 -req -in "$ca/server.csr" -CA "$ca/ca.crt" -CAkey "$ca/ca.key" \
        -CAcreateserial -out "$ca/server.crt" -days 365 -sha256 \
        -extfile "$ca/server.ext.cnf" >/dev/null 2>&1
    umask "$old_umask"

    chmod 600 "$ca/ca.key" "$ca/server.key" "$ca/server.csr" "$ca/ca.srl" 2>/dev/null || true
    chmod 644 "$ca/ca.crt" "$ca/server.crt" "$ca/server.ext.cnf"
    rm -f "$ca/server.csr"
}

# --------------------------------------------------------------------------- #
# Commands
# --------------------------------------------------------------------------- #

cmd_up() {
    local state_arg="$1"
    need_cmd docker
    need_cmd python3
    need_cmd openssl
    need_cmd wg

    STATE_DIR="$(state_dir_abs "$state_arg")"
    local env_file="$STATE_DIR/env.sh"
    ENV_FILE="$env_file"

    # Tear down anything left over from an earlier lab recorded in env.sh so
    # the fixed subnet/names never collide.
    if [ -f "$env_file" ]; then
        local old_container old_network
        old_container="$(read_var "$env_file" VPN_E2E_LAB_CONTAINER)"
        old_network="$(read_var "$env_file" VPN_E2E_LAB_NETWORK)"
        if [ -n "${old_container:-}" ]; then
            docker rm -f "$old_container" >/dev/null 2>&1 || true
        fi
        if [ -n "${old_network:-}" ]; then
            docker network rm "$old_network" >/dev/null 2>&1 || true
        fi
    fi

    local run_id
    run_id="$(date +%s)-$$-$RANDOM"
    local container_name="vpn-e2e-lab-${run_id}"
    local network_name="vpn-e2e-net-${run_id}"

    CREATED_CONTAINER=""
    CREATED_NETWORK=""
    UP_OK=0

    cleanup_partial() {
        local rc=$?
        if [ "${UP_OK:-0}" -ne 1 ]; then
            log "up failed (exit $rc); removing partial container/network"
            if [ -n "${CREATED_CONTAINER:-}" ]; then
                docker rm -f "$CREATED_CONTAINER" >/dev/null 2>&1 || true
            fi
            if [ -n "${CREATED_NETWORK:-}" ]; then
                docker network rm "$CREATED_NETWORK" >/dev/null 2>&1 || true
            fi
            rm -f "$ENV_FILE"
        fi
    }
    trap cleanup_partial EXIT

    mkdir -p "$STATE_DIR/logs" "$STATE_DIR/lab-config" "$STATE_DIR/ca" "$STATE_DIR/clients"
    chmod 777 "$STATE_DIR/logs"
    : > "$STATE_DIR/logs/sentinel.jsonl"
    : > "$STATE_DIR/logs/dns.jsonl"
    : > "$STATE_DIR/logs/doh.jsonl"
    : > "$STATE_DIR/logs/doh_conns.jsonl"
    chmod 644 "$STATE_DIR/logs/sentinel.jsonl" "$STATE_DIR/logs/dns.jsonl" \
        "$STATE_DIR/logs/doh.jsonl" "$STATE_DIR/logs/doh_conns.jsonl"

    local wg_port http_port https_port control_port dns_host_port
    wg_port="$(free_port udp)"
    dns_host_port="$(free_port udp)"
    # The HTTP and HTTPS sentinel ports are shared by the tunnel and direct
    # paths (only the bind address differs), so they are published on the host
    # at the same numeric value. Keep the three TCP picks distinct.
    http_port="$(free_port tcp)"
    https_port="$(free_port tcp)"
    while [ "$https_port" = "$http_port" ]; do https_port="$(free_port tcp)"; done
    control_port="$(free_port tcp)"
    while [ "$control_port" = "$http_port" ] || [ "$control_port" = "$https_port" ]; do
        control_port="$(free_port tcp)"
    done
    [ -n "$wg_port" ] && [ -n "$http_port" ] && [ -n "$https_port" ] && \
        [ -n "$control_port" ] && [ -n "$dns_host_port" ] \
        || die "failed to allocate ephemeral host ports"
    log "host ports: wg/udp=$wg_port http/tcp=$http_port https/tcp=$https_port control/tcp=$control_port dns/udp=$dns_host_port"

    log "generating fresh WireGuard keys and configs"
    generate_wireguard "$STATE_DIR" "$wg_port"
    log "generating fresh test CA and server certificate"
    generate_certs "$STATE_DIR"

    # Always run the Docker build: with the Dockerfile unchanged and layers cached this is a
    # fast no-op, and it guarantees edits to lab/server.py or lab/entrypoint.sh are picked up
    # (an existing tag would otherwise silently keep the stale image).
    log "building/refreshing lab image $IMAGE"
    docker build -q -t "$IMAGE" "$LAB_DIR" >/dev/null || die "failed to build lab image $IMAGE"

    # Pick a free subnet per run so concurrent local runs do not collide; retry with another
    # candidate if the subnet is taken between the scan and `docker network create`.
    local extra_used="" tried="" net_created=0 attempt
    for attempt in $(seq 1 10); do
        NET_SUBNET="$(pick_free_subnet "$extra_used")" \
            || die "no free lab subnet found in the 172.30/172.31 candidate range"
        LAB_IP="${NET_SUBNET%.0/24}.2"
        LAB_DNS_IP="${NET_SUBNET%.0/24}.2"
        log "creating bridge network $network_name ($NET_SUBNET)"
        if docker network create \
            --driver bridge \
            --subnet "$NET_SUBNET" \
            --label "${LABEL_KEY}=1" \
            --label "${LABEL_KEY}.network=${network_name}" \
            "$network_name" >/dev/null 2>&1; then
            net_created=1
            break
        fi
        tried="$tried $NET_SUBNET"
        extra_used="$extra_used $NET_SUBNET"
        log "network create with $NET_SUBNET failed; retrying with another subnet"
        sleep 0.2
    done
    [ "$net_created" = 1 ] || die "failed to create lab network after retries (tried:$tried)"
    CREATED_NETWORK="$network_name"

    local -a run_args=(
        -d
        --name "$container_name"
        --network "$network_name"
        --ip "$LAB_IP"
        -e "VPN_E2E_SYSTEM_DNS_IP=$LAB_DNS_IP"
        -e "VPN_E2E_DIRECT_BIND_IP=$LAB_IP"
        -e "VPN_E2E_HTTP_PORT=$http_port"
        -e "VPN_E2E_HTTPS_PORT=$https_port"
        -e "VPN_E2E_DOH_BIND_IPS=$LAB_DOH_BOOTSTRAP_IPS"
        -e "VPN_E2E_DOH_PORT=$LAB_DOH_PORT"
        -e "VPN_E2E_DOH_TEST_HOST=$LAB_DOH_TEST_HOST"
        --cap-add NET_ADMIN
        --restart no
        --label "${LABEL_KEY}=1"
        --label "${LABEL_KEY}.network=${network_name}"
        --label "${LABEL_KEY}.container=${container_name}"
        -p "127.0.0.1:${wg_port}:${WG_LISTEN_PORT}/udp"
        -p "127.0.0.1:${dns_host_port}:53/udp"
        -p "127.0.0.1:${http_port}:${http_port}/tcp"
        -p "127.0.0.1:${https_port}:${https_port}/tcp"
        -p "127.0.0.1:${control_port}:8090/tcp"
        -v "$STATE_DIR/lab-config:/config:ro"
        -v "$STATE_DIR/ca:/certs:ro"
        -v "$STATE_DIR/logs:/logs"
    )
    if [ -e /dev/net/tun ]; then
        run_args+=(--device /dev/net/tun)
    else
        log "host has no /dev/net/tun; kernel wireguard only"
    fi

    log "starting container $container_name"
    docker run "${run_args[@]}" "$IMAGE" >/dev/null
    CREATED_CONTAINER="$container_name"

    log "waiting for lab health (control 127.0.0.1:${control_port}/health)"
    local deadline=$((SECONDS + HEALTH_TIMEOUT))
    local healthy=0
    while [ "$SECONDS" -lt "$deadline" ]; do
        if ! docker inspect -f '{{.State.Running}}' "$container_name" 2>/dev/null | grep -q '^true$'; then
            log "container is no longer running"
            break
        fi
        if python3 - "$control_port" <<'PY' >/dev/null 2>&1
import sys, urllib.request
try:
    with urllib.request.urlopen("http://127.0.0.1:%s/health" % sys.argv[1], timeout=2) as resp:
        sys.exit(0 if resp.status == 200 and resp.read().strip() == b"ok" else 1)
except Exception:
    sys.exit(1)
PY
        then
            healthy=1
            break
        fi
        sleep 0.5
    done

    if [ "$healthy" -ne 1 ]; then
        log "lab did not become healthy within ${HEALTH_TIMEOUT}s; container logs follow:"
        docker logs "$container_name" >&2 2>&1 || true
        printf 'lab up failed\n' >&2
        return 1
    fi

    # Verify the lab's system DNS answers direct.test -> 10.0.2.2, preferring the
    # container IP (rootful Docker) and falling back to the published loopback
    # port (rootless Docker, where the container IP is unreachable from the host).
    local dns_emulator_server dns_query_target dns_redirect_port
    if dns_probe_direct_test "$LAB_DNS_IP" 53; then
        dns_emulator_server="$LAB_DNS_IP"
        dns_query_target="${LAB_DNS_IP}:53"
        dns_redirect_port="0"
        log "system DNS reachable at container IP ${LAB_DNS_IP}:53"
    elif dns_probe_direct_test "127.0.0.1" "$dns_host_port"; then
        dns_emulator_server="127.0.0.1"
        dns_query_target="127.0.0.1:${dns_host_port}"
        dns_redirect_port="$dns_host_port"
        log "container IP unreachable from host (rootless Docker?); system DNS published at 127.0.0.1:${dns_host_port}; emulator -dns-server 127.0.0.1 needs the LD_PRELOAD port-redirect shim (VPN_E2E_LAB_DNS_REDIRECT_PORT=${dns_host_port})"
    else
        log "lab system DNS did not answer direct.test -> 10.0.2.2 on ${LAB_DNS_IP}:53 or 127.0.0.1:${dns_host_port}; container logs follow:"
        docker logs "$container_name" >&2 2>&1 || true
        printf 'lab up failed (system DNS unreachable/failing)\n' >&2
        return 1
    fi

    local wg_path="unknown"
    if [ -f "$STATE_DIR/logs/wg-path.txt" ]; then
        wg_path="$(cat "$STATE_DIR/logs/wg-path.txt" 2>/dev/null || echo unknown)"
    fi

    local ca_cert="$STATE_DIR/ca/ca.crt"
    local cfg_a="$STATE_DIR/clients/labA.conf"
    local cfg_b="$STATE_DIR/clients/labB.conf"
    local cfg_nodns="$STATE_DIR/clients/labNoDns.conf"
    local cfg_local="$STATE_DIR/clients/labLocalEndpoint.conf"
    local cfg_public="$STATE_DIR/clients/labPublicEndpoint.conf"

    local env_tmp="$env_file.tmp"
    {
        printf '# Generated by scripts/vpn-e2e/lab.sh - ephemeral lab environment.\n'
        printf 'export VPN_E2E_LAB_CONTAINER=%s\n' "$(shell_quote "$container_name")"
        printf 'export VPN_E2E_LAB_NETWORK=%s\n' "$(shell_quote "$network_name")"
        printf 'export VPN_E2E_LAB_DNS_IP=%s\n' "$(shell_quote "$LAB_DNS_IP")"
        printf 'export VPN_E2E_LAB_DNS_HOST_PORT=%s\n' "$(shell_quote "$dns_host_port")"
        printf 'export VPN_E2E_LAB_DNS_EMULATOR_SERVER=%s\n' "$(shell_quote "$dns_emulator_server")"
        printf 'export VPN_E2E_LAB_DNS_QUERY_TARGET=%s\n' "$(shell_quote "$dns_query_target")"
        printf 'export VPN_E2E_LAB_DNS_REDIRECT_PORT=%s\n' "$(shell_quote "$dns_redirect_port")"
        printf 'export VPN_E2E_LAB_WG_PORT=%s\n' "$(shell_quote "$wg_port")"
        printf 'export VPN_E2E_LAB_HTTP_PORT=%s\n' "$(shell_quote "$http_port")"
        printf 'export VPN_E2E_LAB_HTTPS_PORT=%s\n' "$(shell_quote "$https_port")"
        printf 'export VPN_E2E_LAB_CONTROL_PORT=%s\n' "$(shell_quote "$control_port")"
        printf 'export VPN_E2E_DOH_PROVIDER_ID=%s\n' "$(shell_quote "$LAB_DOH_PROVIDER_ID")"
        printf 'export VPN_E2E_DOH_SERVER_NAME=%s\n' "$(shell_quote "$LAB_DOH_SERVER_NAME")"
        printf 'export VPN_E2E_DOH_TEST_HOST=%s\n' "$(shell_quote "$LAB_DOH_TEST_HOST")"
        printf 'export VPN_E2E_DOH_BOOTSTRAP_IPS=%s\n' "$(shell_quote "$LAB_DOH_BOOTSTRAP_IPS")"
        printf 'export VPN_E2E_LAB_CA_CERT=%s\n' "$(shell_quote "$ca_cert")"
        printf 'export VPN_E2E_CONFIG_A=%s\n' "$(shell_quote "$cfg_a")"
        printf 'export VPN_E2E_CONFIG_B=%s\n' "$(shell_quote "$cfg_b")"
        printf 'export VPN_E2E_CONFIG_NODNS=%s\n' "$(shell_quote "$cfg_nodns")"
        printf 'export VPN_E2E_CONFIG_LOCAL_ENDPOINT=%s\n' "$(shell_quote "$cfg_local")"
        printf 'export VPN_E2E_CONFIG_PUBLIC_ENDPOINT=%s\n' "$(shell_quote "$cfg_public")"
    } > "$env_tmp"
    chmod 600 "$env_tmp"
    mv "$env_tmp" "$env_file"

    UP_OK=1
    cat <<EOF
VPN_E2E_LAB_CONTAINER=$container_name
VPN_E2E_LAB_NETWORK=$network_name
VPN_E2E_LAB_DNS_IP=$LAB_DNS_IP
VPN_E2E_LAB_DNS_HOST_PORT=$dns_host_port
VPN_E2E_LAB_DNS_EMULATOR_SERVER=$dns_emulator_server
VPN_E2E_LAB_DNS_QUERY_TARGET=$dns_query_target
VPN_E2E_LAB_DNS_REDIRECT_PORT=$dns_redirect_port
VPN_E2E_LAB_WG_PORT=$wg_port
VPN_E2E_LAB_HTTP_PORT=$http_port
VPN_E2E_LAB_HTTPS_PORT=$https_port
VPN_E2E_LAB_CONTROL_PORT=$control_port
VPN_E2E_DOH_PROVIDER_ID=$LAB_DOH_PROVIDER_ID
VPN_E2E_DOH_SERVER_NAME=$LAB_DOH_SERVER_NAME
VPN_E2E_DOH_TEST_HOST=$LAB_DOH_TEST_HOST
VPN_E2E_DOH_BOOTSTRAP_IPS=$LAB_DOH_BOOTSTRAP_IPS
VPN_E2E_LAB_CA_CERT=$ca_cert
VPN_E2E_CONFIG_A=$cfg_a
VPN_E2E_CONFIG_B=$cfg_b
VPN_E2E_CONFIG_NODNS=$cfg_nodns
VPN_E2E_CONFIG_LOCAL_ENDPOINT=$cfg_local
VPN_E2E_CONFIG_PUBLIC_ENDPOINT=$cfg_public
VPN_E2E_LAB_WG_PATH=$wg_path
VPN_E2E_LAB_ENV_FILE=$env_file
EOF
    log "lab is up (wg0 path: $wg_path)"
}

cmd_down() {
    local state_arg="$1"
    need_cmd docker
    local state="$state_arg"
    if [ -d "$state" ]; then
        state="$(cd "$state" && pwd)"
    fi
    local env_file="$state/env.sh"
    local container="" network=""
    if [ -f "$env_file" ]; then
        container="$(read_var "$env_file" VPN_E2E_LAB_CONTAINER)"
        network="$(read_var "$env_file" VPN_E2E_LAB_NETWORK)"
    fi
    if [ -z "${container:-}" ] && [ -z "${network:-}" ]; then
        # No lab recorded for this state dir: never sweep other runs' labs.
        log "no lab recorded in $env_file; nothing to remove"
        rm -f "$env_file"
        return 0
    fi
    if [ -n "${container:-}" ]; then
        docker rm -f "$container" >/dev/null 2>&1 || true
    fi
    if [ -n "${network:-}" ]; then
        # A network cannot be removed until containers on it are gone; retry once.
        docker network rm "$network" >/dev/null 2>&1 || true
        if docker network inspect "$network" >/dev/null 2>&1; then
            docker network rm "$network" >/dev/null 2>&1 || true
        fi
    fi
    rm -f "$env_file"
    log "lab down"
}

cmd_status() {
    local state_arg="$1"
    need_cmd docker
    local env_file="$state_arg/env.sh"
    if [ -d "$state_arg" ]; then
        env_file="$(cd "$state_arg" && pwd)/env.sh"
    fi
    if [ ! -f "$env_file" ]; then
        printf 'no env.sh in %s (lab not up)\n' "$state_arg"
        return 1
    fi
    local container control_port
    container="$(read_var "$env_file" VPN_E2E_LAB_CONTAINER)"
    control_port="$(read_var "$env_file" VPN_E2E_LAB_CONTROL_PORT)"
    docker ps -a --filter "name=^/${container}$" \
        --format 'container={{.Names}} status={{.Status}} image={{.Image}}' || true
    if python3 - "$control_port" <<'PY'
import sys, urllib.request
try:
    with urllib.request.urlopen("http://127.0.0.1:%s/health" % sys.argv[1], timeout=2) as resp:
        body = resp.read().strip().decode("utf-8", "replace")
        print("control health=%s" % body)
        sys.exit(0 if body == "ok" else 1)
except Exception as exc:
    print("control health=unreachable (%s)" % exc)
    sys.exit(1)
PY
    then
        return 0
    else
        return 1
    fi
}

main() {
    if [ "$#" -eq 0 ]; then
        usage >&2
        exit 2
    fi
    local cmd="" state_dir=""
    while [ "$#" -gt 0 ]; do
        case "$1" in
            -h|--help)
                usage
                exit 0
                ;;
            up|down|status)
                [ -z "$cmd" ] || die "multiple commands given"
                cmd="$1"
                shift
                ;;
            --state-dir)
                [ "$#" -ge 2 ] || die "--state-dir requires a value"
                state_dir="$2"
                shift 2
                ;;
            --state-dir=*)
                state_dir="${1#--state-dir=}"
                shift
                ;;
            *)
                die "unknown argument: $1 (try --help)"
                ;;
        esac
    done
    [ -n "$cmd" ] || die "no command given (try --help)"
    [ -n "$state_dir" ] || die "--state-dir is required for $cmd"

    case "$cmd" in
        up) cmd_up "$state_dir" ;;
        down) cmd_down "$state_dir" ;;
        status) cmd_status "$state_dir" ;;
    esac
}

main "$@"
