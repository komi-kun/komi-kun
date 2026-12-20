// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.policy

import komikun.vpn.config.PreparedTunnelSpec

/**
 * Android Local Network Protection (LNP) state for the in-app VPN's underlay accesses.
 *
 * [enforced] is true only when the platform enforces LNP (API >= 37) AND the app targets API 37
 * (targetSdk >= 37). On an older OS or with an older targetSdk the platform never gates or
 * prompts, so [granted] is irrelevant and access is always allowed.
 */
data class LocalNetworkPermissionState(
    val enforced: Boolean,
    val granted: Boolean,
) {
    /** Whether local-network access is allowed right now (not enforced, or explicitly granted). */
    val allowsLocalNetwork: Boolean get() = !enforced || granted
}

/** Outcome of the pure local-network policy for one endpoint requirement. */
enum class LocalNetworkAccess {
    /** The endpoint is loopback or public: no local-network permission is ever required. */
    NOT_REQUIRED,

    /** A local-network endpoint, and access is allowed (not enforced, or permission granted). */
    ALLOWED,

    /** A local-network endpoint while LNP is enforced without the permission: fail closed. */
    PERMISSION_REQUIRED,
}

/** Classification of one host/endpoint against Android's Local Network Protection rules. */
enum class LocalNetworkHostKind {
    /** Loopback literal or `localhost` / `*.localhost`: never gated by LNP. */
    LOOPBACK,

    /** A literal IP in a local/non-global range: requires permission when enforced. */
    LOCAL_LITERAL,

    /** A global unicast literal IP: never requires permission. */
    PUBLIC_LITERAL,

    /** An mDNS `.local` hostname: requires permission before any resolver call. */
    LOCAL_SUFFIX_HOSTNAME,

    /** Any other hostname: resolution is deferred; a resolved local literal requires permission. */
    HOSTNAME,
}

/**
 * Pure Android 17 (API 37) Local Network Protection policy for the in-app VPN.
 *
 * No Android imports and no DNS: every decision is a total function of its inputs so the tunnel
 * manager/runtime, the Android permission probe and the unit tests share one truth.
 *
 * Rules:
 * - Loopback is exempt and checked first: IPv4 `127.0.0.0/8`, IPv6 `::1`, IPv4-mapped loopback
 *   (`::ffff:127.0.0.0/104`) and the hostnames `localhost` / `*.localhost` (case-insensitive,
 *   optional trailing dot). A loopback proxy/relay/probe endpoint never requires permission.
 * - Local literals requiring permission: RFC1918 `10/8`, `172.16/12`, `192.168/16`; link-local
 *   `169.254/16`; CGNAT `100.64/10`; multicast `224/4`; broadcast `255.255.255.255`; unspecified
 *   `0.0.0.0`/`::` (conservatively local); IPv6 link-local `fe80::/10`, ULA `fc00::/7`,
 *   multicast `ff00::/8`; IPv4-mapped IPv6 `::ffff:a.b.c.d` classified by the mapped IPv4 rules.
 *   Global unicast IPv6 is never local.
 * - Non-literal hostnames are deferred to resolution, except an mDNS `.local` suffix
 *   (case-insensitive, optional trailing dot), which requires permission before any resolver call.
 * - Malformed IP-like inputs (unbalanced brackets, invalid characters, wrong group count,
 *   out-of-range octets, ...) never parse as a public or loopback literal: they fall through to
 *   the deferred [LocalNetworkHostKind.HOSTNAME] path (still never public). An ambiguous
 *   dotted-quad with a leading-zero octet (`012.0.0.1`) is parsed as zero-decimal-only by some
 *   resolvers (octal), so it is conservatively [LocalNetworkHostKind.LOCAL_LITERAL] — never
 *   public and never loopback — and requires permission when LNP is enforced.
 * - Enforcement requires both platformSdk >= 37 and targetSdk >= 37. On older API/target the
 *   decision is ALLOWED even without a grant: the platform never gates or asks.
 */
object LocalNetworkPolicy {

    /** First platform API level and targetSdk at which Android enforces Local Network Protection. */
    const val ENFORCED_API: Int = 37

    /**
     * Failure/state message shared by the manager and runtime. Deliberately contains no endpoint
     * address, hostname, credential or other profile material.
     */
    const val PERMISSION_REQUIRED_MESSAGE: String =
        "Local network permission is required to reach this VPN peer endpoint"

    /** True when LNP is enforced: both the platform and the app's targetSdk are >= 37. */
    fun isEnforced(platformSdk: Int, targetSdk: Int): Boolean =
        platformSdk >= ENFORCED_API && targetSdk >= ENFORCED_API

    /** Classifies one host string (literal IP or hostname); never performs DNS. */
    fun classifyHost(host: String): LocalNetworkHostKind {
        val normalized = normalizeHost(host)
        if (normalized.isEmpty()) return LocalNetworkHostKind.HOSTNAME
        if (isAmbiguousLeadingZeroIpv4(normalized)) return LocalNetworkHostKind.LOCAL_LITERAL
        parseIpv4(normalized)?.let { value -> return classifyIpv4(value) }
        if (normalized.indexOf(':') >= 0) {
            parseIpv6(normalized)?.let { bytes -> return classifyIpv6(bytes) }
        }
        return when {
            normalized == "localhost" || normalized.endsWith(".localhost") ->
                LocalNetworkHostKind.LOOPBACK

            normalized.endsWith(".local") -> LocalNetworkHostKind.LOCAL_SUFFIX_HOSTNAME
            else -> LocalNetworkHostKind.HOSTNAME
        }
    }

    /** True for loopback literals/names (`127/8`, `::1`, mapped loopback, `localhost`, `*.localhost`). */
    fun isLoopbackHost(host: String): Boolean =
        classifyHost(host) == LocalNetworkHostKind.LOOPBACK

    /** True for a literal IP in a local/non-global range (never true for loopback). */
    fun isLocalNetworkLiteral(host: String): Boolean =
        classifyHost(host) == LocalNetworkHostKind.LOCAL_LITERAL

    /** True for a `.local` mDNS hostname: requires permission before any resolver call. */
    fun hostRequiresPreResolutionPermission(host: String): Boolean =
        classifyHost(host) == LocalNetworkHostKind.LOCAL_SUFFIX_HOSTNAME

    /**
     * The distinct peer endpoint hosts of [spec] (ports and IPv6 brackets stripped), including
     * literal IPs. Tunnel-internal DNS servers are deliberately not underlay endpoints and are
     * never classified here.
     */
    fun peerEndpointHosts(spec: PreparedTunnelSpec): List<String> =
        spec.config.peers.mapNotNull { peer ->
            peer.host
                ?.removeSurrounding("[", "]")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        }.distinct()

    /**
     * Whether any peer endpoint of [spec] needs local-network access, honoring [resolvedAddresses]
     * for deferred hostnames (key = endpoint host, value = resolver output). `.local` hostnames and
     * local literals require it pre-resolution; a normal hostname only when a resolved literal is
     * local.
     */
    fun endpointRequiresLocalNetwork(
        spec: PreparedTunnelSpec,
        resolvedAddresses: Map<String, List<String>> = emptyMap(),
    ): Boolean = endpointRequiresLocalNetwork(peerEndpointHosts(spec), resolvedAddresses)

    /** [endpointRequiresLocalNetwork] over raw endpoint [hosts]. */
    fun endpointRequiresLocalNetwork(
        hosts: Iterable<String>,
        resolvedAddresses: Map<String, List<String>> = emptyMap(),
    ): Boolean {
        val resolvedByHost = resolvedAddresses.entries.associate { (host, addresses) ->
            normalizeHost(host) to addresses
        }
        return hosts.any { host ->
            when (classifyHost(host)) {
                LocalNetworkHostKind.LOOPBACK,
                LocalNetworkHostKind.PUBLIC_LITERAL,
                -> false

                LocalNetworkHostKind.LOCAL_LITERAL,
                LocalNetworkHostKind.LOCAL_SUFFIX_HOSTNAME,
                -> true

                LocalNetworkHostKind.HOSTNAME ->
                    resolvedByHost[normalizeHost(host)].orEmpty().any(::isLocalNetworkLiteral)
            }
        }
    }

    /**
     * Classifies the decision for a known endpoint requirement and permission state:
     * - no local endpoint → [LocalNetworkAccess.NOT_REQUIRED] (loopback/public never gated);
     * - local endpoint + not enforced or granted → [LocalNetworkAccess.ALLOWED];
     * - local endpoint + enforced + not granted → [LocalNetworkAccess.PERMISSION_REQUIRED].
     */
    fun decide(
        requiresLocalNetwork: Boolean,
        permission: LocalNetworkPermissionState,
    ): LocalNetworkAccess = when {
        !requiresLocalNetwork -> LocalNetworkAccess.NOT_REQUIRED
        permission.allowsLocalNetwork -> LocalNetworkAccess.ALLOWED
        else -> LocalNetworkAccess.PERMISSION_REQUIRED
    }

    /** Convenience overload: decide from [spec] + optional resolved addresses. */
    fun decide(
        spec: PreparedTunnelSpec,
        permission: LocalNetworkPermissionState,
        resolvedAddresses: Map<String, List<String>> = emptyMap(),
    ): LocalNetworkAccess = decide(endpointRequiresLocalNetwork(spec, resolvedAddresses), permission)

    /** Convenience overload: decide from raw endpoint hosts + optional resolved addresses. */
    fun decide(
        hosts: Iterable<String>,
        permission: LocalNetworkPermissionState,
        resolvedAddresses: Map<String, List<String>> = emptyMap(),
    ): LocalNetworkAccess = decide(endpointRequiresLocalNetwork(hosts, resolvedAddresses), permission)

    /** True exactly when a local-network endpoint must fail closed for missing permission. */
    fun isBlocked(
        requiresLocalNetwork: Boolean,
        permission: LocalNetworkPermissionState,
    ): Boolean = decide(requiresLocalNetwork, permission) == LocalNetworkAccess.PERMISSION_REQUIRED

    // --- Host normalization & literal parsing (pure, no DNS) ------------------------------

    private fun normalizeHost(raw: String): String {
        var host = raw.trim()
        if (host.length >= 2 && host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length - 1)
        }
        if (host.endsWith(".")) host = host.dropLast(1)
        return host.lowercase()
    }

    /**
     * True for an ambiguous dotted-quad with a leading-zero octet (`012.0.0.1`): some resolvers
     * read such octets as octal, so it must never be classified as public. Only a plain numeric
     * dotted-quad with four non-empty decimal parts qualifies.
     */
    private fun isAmbiguousLeadingZeroIpv4(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        if (parts.any { part -> part.isEmpty() || !part.all { it in '0'..'9' } }) return false
        return parts.any { part -> part.length > 1 && part[0] == '0' }
    }

    /** Strict dotted-quad IPv4 to an unsigned 32-bit value; null when not a literal. */
    private fun parseIpv4(host: String): Long? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        var value = 0L
        for (part in parts) {
            if (!isStrictIpv4Octet(part)) return null
            val octet = part.toIntOrNull() ?: return null
            value = (value shl 8) or octet.toLong()
        }
        return value
    }

    /** A strict decimal octet: 0..255, no leading zeros (rejected as ambiguous). */
    private fun isStrictIpv4Octet(part: String): Boolean {
        if (part.isEmpty() || part.length > 3) return false
        if (!part.all { it in '0'..'9' }) return false
        if (part.length > 1 && part[0] == '0') return false
        val value = part.toIntOrNull() ?: return false
        return value in 0..255
    }

    private fun classifyIpv4(value: Long): LocalNetworkHostKind {
        val b0 = ((value ushr 24) and 0xFF).toInt()
        val b1 = ((value ushr 16) and 0xFF).toInt()
        return when {
            b0 == 127 -> LocalNetworkHostKind.LOOPBACK
            b0 == 10 -> LocalNetworkHostKind.LOCAL_LITERAL
            b0 == 172 && b1 in 16..31 -> LocalNetworkHostKind.LOCAL_LITERAL
            b0 == 192 && b1 == 168 -> LocalNetworkHostKind.LOCAL_LITERAL
            b0 == 169 && b1 == 254 -> LocalNetworkHostKind.LOCAL_LITERAL
            b0 == 100 && b1 in 64..127 -> LocalNetworkHostKind.LOCAL_LITERAL
            b0 in 224..239 -> LocalNetworkHostKind.LOCAL_LITERAL
            value == 0xFFFFFFFFL -> LocalNetworkHostKind.LOCAL_LITERAL // 255.255.255.255
            value == 0L -> LocalNetworkHostKind.LOCAL_LITERAL // 0.0.0.0 unspecified
            else -> LocalNetworkHostKind.PUBLIC_LITERAL
        }
    }

    /** Parses an IPv6 literal (including `::` compression, embedded IPv4 and `%zone`) to 16 bytes. */
    private fun parseIpv6(host: String): ByteArray? {
        val noZone = host.substringBefore('%')
        if (!noZone.contains(':')) return null
        val expanded = expandEmbeddedIpv4(noZone) ?: return null
        val halves = expanded.split("::")
        if (halves.size > 2) return null
        val left = splitGroups(halves[0])
        val right = if (halves.size == 2) splitGroups(halves[1]) else emptyList()
        val groups = if (halves.size == 2) {
            if (left.size + right.size >= 8) return null
            left + List(8 - left.size - right.size) { "0" } + right
        } else {
            left
        }
        if (groups.size != 8) return null
        val bytes = ByteArray(16)
        for ((index, group) in groups.withIndex()) {
            val value = parseHexGroup(group) ?: return null
            bytes[index * 2] = (value ushr 8).toByte()
            bytes[index * 2 + 1] = (value and 0xFF).toByte()
        }
        return bytes
    }

    private fun splitGroups(part: String): List<String> =
        if (part.isEmpty()) emptyList() else part.split(':')

    private fun parseHexGroup(group: String): Int? {
        if (group.isEmpty() || group.length > 4) return null
        var value = 0
        for (c in group) {
            val digit = when (val lower = c.lowercaseChar()) {
                in '0'..'9' -> lower - '0'
                in 'a'..'f' -> lower - 'a' + 10
                else -> return null
            }
            value = (value shl 4) or digit
        }
        return value
    }

    /** Replaces a trailing embedded IPv4 (e.g. `::ffff:192.168.1.1`) with two hex groups. */
    private fun expandEmbeddedIpv4(value: String): String? {
        val lastColon = value.lastIndexOf(':')
        if (lastColon < 0) return null
        val tail = value.substring(lastColon + 1)
        if (!tail.contains('.')) return value
        val ipv4 = parseIpv4(tail) ?: return null
        val hi = ((ipv4 ushr 16) and 0xFFFF).toString(16)
        val lo = (ipv4 and 0xFFFF).toString(16)
        return value.substring(0, lastColon + 1) + "$hi:$lo"
    }

    private fun byteAt(bytes: ByteArray, index: Int): Int = bytes[index].toInt() and 0xFF

    private fun isIpv4Mapped(bytes: ByteArray): Boolean =
        (0 until 10).all { byteAt(bytes, it) == 0 } &&
            byteAt(bytes, 10) == 0xFF &&
            byteAt(bytes, 11) == 0xFF

    private fun isLoopbackIpv6(bytes: ByteArray): Boolean =
        (0 until 15).all { byteAt(bytes, it) == 0 } && byteAt(bytes, 15) == 1

    private fun isUnspecifiedIpv6(bytes: ByteArray): Boolean =
        bytes.all { it.toInt() == 0 }

    private fun classifyIpv6(bytes: ByteArray): LocalNetworkHostKind {
        if (isIpv4Mapped(bytes)) {
            val mapped = (byteAt(bytes, 12).toLong() shl 24) or
                (byteAt(bytes, 13).toLong() shl 16) or
                (byteAt(bytes, 14).toLong() shl 8) or
                byteAt(bytes, 15).toLong()
            return classifyIpv4(mapped)
        }
        if (isLoopbackIpv6(bytes)) return LocalNetworkHostKind.LOOPBACK
        if (isUnspecifiedIpv6(bytes)) return LocalNetworkHostKind.LOCAL_LITERAL
        val first = byteAt(bytes, 0)
        val second = byteAt(bytes, 1)
        return when {
            first == 0xFE && (second and 0xC0) == 0x80 -> LocalNetworkHostKind.LOCAL_LITERAL // fe80::/10
            (first and 0xFE) == 0xFC -> LocalNetworkHostKind.LOCAL_LITERAL // fc00::/7 ULA
            first == 0xFF -> LocalNetworkHostKind.LOCAL_LITERAL // ff00::/8 multicast
            else -> LocalNetworkHostKind.PUBLIC_LITERAL
        }
    }
}
