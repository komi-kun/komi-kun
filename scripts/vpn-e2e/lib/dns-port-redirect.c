/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * LD_PRELOAD shim used ONLY when the Android emulator cannot reach the lab's
 * system DNS at its container IP (rootless Docker on the host). Android's
 * emulator forwards guest DNS queries from the qemu process to the configured
 * `-dns-server` address on UDP/TCP port 53 and offers no port option. Unprivileged
 * users cannot bind host port 53 (rootless Docker refuses to publish it and the
 * kernel denies bind()), so the lab publishes its system DNS on an ephemeral
 * host loopback port and this shim rewrites the emulator/qemu process's
 * 127.0.0.1:53 UDP traffic to that published port (and rewrites the reply
 * source port back to 53 so the slirp DNS proxy accepts the answer).
 *
 * Environment:
 *   VPN_E2E_DNS_REDIRECT_PORT  target UDP port on 127.0.0.1 (required)
 *   VPN_E2E_DNS_SHIM_LOG       optional file to append one line per rewrite
 *
 * Only sockets addressed to 127.0.0.1:53 are rewritten; system resolver traffic
 * to 127.0.0.53 (systemd-resolved) and every other port is left untouched.
 */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <dlfcn.h>
#include <netinet/in.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

static int target_port(void) {
    const char *p = getenv("VPN_E2E_DNS_REDIRECT_PORT");
    if (!p || !*p) return 0;
    int v = atoi(p);
    return (v > 0 && v <= 65535) ? v : 0;
}

static void shim_log(const char *fmt, ...) {
    const char *lp = getenv("VPN_E2E_DNS_SHIM_LOG");
    if (!lp || !*lp) return;
    FILE *f = fopen(lp, "a");
    if (!f) return;
    va_list ap;
    va_start(ap, fmt);
    vfprintf(f, fmt, ap);
    va_end(ap);
    fputc('\n', f);
    fclose(f);
}

/* Rewrites the port of a 127.0.0.1 sockaddr: 53 -> target (to_redir) or
 * target -> 53 (reply). Returns 1 when the sockaddr was modified. */
static int rewrite_sa(struct sockaddr *sa, socklen_t len, int to_redir) {
    int tp = target_port();
    if (!tp || !sa || len < (socklen_t)sizeof(struct sockaddr_in)) return 0;
    if (sa->sa_family != AF_INET) return 0;
    struct sockaddr_in *s = (struct sockaddr_in *)sa;
    if (s->sin_addr.s_addr != htonl(INADDR_LOOPBACK)) return 0;
    uint16_t port = ntohs(s->sin_port);
    if (to_redir && port == 53) {
        s->sin_port = htons((uint16_t)tp);
        return 1;
    }
    if (!to_redir && port == (uint16_t)tp) {
        s->sin_port = htons(53);
        return 1;
    }
    return 0;
}

typedef int (*connect_fn)(int, const struct sockaddr *, socklen_t);
int connect(int fd, const struct sockaddr *addr, socklen_t len) {
    static connect_fn real = NULL;
    if (!real) real = (connect_fn)dlsym(RTLD_NEXT, "connect");
    struct sockaddr_storage ss;
    if (addr && len <= (socklen_t)sizeof(ss)) {
        memcpy(&ss, addr, len);
        if (rewrite_sa((struct sockaddr *)&ss, len, 1)) {
            shim_log("connect fd=%d 127.0.0.1:53->%d", fd, target_port());
            return real(fd, (struct sockaddr *)&ss, len);
        }
    }
    return real(fd, addr, len);
}

typedef ssize_t (*sendto_fn)(int, const void *, size_t, int,
                             const struct sockaddr *, socklen_t);
ssize_t sendto(int fd, const void *buf, size_t n, int flags,
               const struct sockaddr *addr, socklen_t len) {
    static sendto_fn real = NULL;
    if (!real) real = (sendto_fn)dlsym(RTLD_NEXT, "sendto");
    struct sockaddr_storage ss;
    if (addr && len <= (socklen_t)sizeof(ss)) {
        memcpy(&ss, addr, len);
        if (rewrite_sa((struct sockaddr *)&ss, len, 1)) {
            shim_log("sendto fd=%d 127.0.0.1:53->%d", fd, target_port());
            return real(fd, buf, n, flags, (struct sockaddr *)&ss, len);
        }
    }
    return real(fd, buf, n, flags, addr, len);
}

typedef ssize_t (*sendmsg_fn)(int, const struct msghdr *, int);
ssize_t sendmsg(int fd, const struct msghdr *msg, int flags) {
    static sendmsg_fn real = NULL;
    if (!real) real = (sendmsg_fn)dlsym(RTLD_NEXT, "sendmsg");
    if (!msg || !msg->msg_name ||
        msg->msg_namelen > (socklen_t)sizeof(struct sockaddr_storage)) {
        return real(fd, msg, flags);
    }
    struct msghdr m = *msg;
    struct sockaddr_storage ss;
    memcpy(&ss, msg->msg_name, msg->msg_namelen);
    if (!rewrite_sa((struct sockaddr *)&ss, msg->msg_namelen, 1)) {
        return real(fd, msg, flags);
    }
    shim_log("sendmsg fd=%d 127.0.0.1:53->%d", fd, target_port());
    m.msg_name = &ss;
    return real(fd, &m, flags);
}

typedef ssize_t (*recvfrom_fn)(int, void *, size_t, int,
                               struct sockaddr *, socklen_t *);
ssize_t recvfrom(int fd, void *buf, size_t n, int flags,
                 struct sockaddr *addr, socklen_t *len) {
    static recvfrom_fn real = NULL;
    if (!real) real = (recvfrom_fn)dlsym(RTLD_NEXT, "recvfrom");
    ssize_t r = real(fd, buf, n, flags, addr, len);
    if (r >= 0 && addr && len) {
        if (rewrite_sa(addr, *len, 0)) {
            shim_log("recvfrom fd=%d 127.0.0.1:%d->53", fd, target_port());
        }
    }
    return r;
}

typedef ssize_t (*recvmsg_fn)(int, struct msghdr *, int);
ssize_t recvmsg(int fd, struct msghdr *msg, int flags) {
    static recvmsg_fn real = NULL;
    if (!real) real = (recvmsg_fn)dlsym(RTLD_NEXT, "recvmsg");
    ssize_t r = real(fd, msg, flags);
    if (r >= 0 && msg && msg->msg_name) {
        if (rewrite_sa((struct sockaddr *)msg->msg_name, msg->msg_namelen, 0)) {
            shim_log("recvmsg fd=%d 127.0.0.1:%d->53", fd, target_port());
        }
    }
    return r;
}
