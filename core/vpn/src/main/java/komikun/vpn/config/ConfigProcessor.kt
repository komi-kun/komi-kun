// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.config

import com.wgtunnel.backend.model.dns.TunnelDnsConfig
import com.wgtunnel.parser.Config
import com.wgtunnel.parser.ConfigParseException
import com.wgtunnel.parser.ConfigQuickInclude
import com.wgtunnel.parser.PeerSection
import komikun.vpn.model.VpnConfigException
import komikun.vpn.model.VpnFailure

/**
 * Pure sanitize/normalize pipeline for wg-quick-style WireGuard config text, built on the WG
 * Tunnel parser (the authoritative config model for this feature).
 *
 * [sanitizeAndParse] strips the wg-quick/Android-unsupported directives and everything the
 * userspace backend does not consume (recording a warning for each), warns about DNS hostnames
 * (search domains), a missing numeric DNS and split tunnels, then rebuilds a canonical config
 * through the parser. [buildPreparedTunnelSpec] turns a stored canonical config into the concrete
 * spec the tunnel runtime consumes, resolving DNS by precedence: (a) the numeric DNS override,
 * (b) the app's DoH provider (when a known provider id is selected), (c) the profile's numeric
 * DNS (wg-quick search domains preserved), (d) nothing → NO_DNS (fail closed). The MTU override
 * wins over the profile MTU. There is no app scoping here — the proxy tunnel is app-local by
 * construction and never touches an OS-level tunnel or its application lists.
 *
 * Error hygiene: [ConfigParseException] messages embed the offending config value (which can be
 * a private key), so parse failures are translated to error type + field name only; the
 * exception, its message and its cause are never surfaced or chained.
 */
object ConfigProcessor {

    data class SanitizedConfig(
        val canonicalConfig: String,
        val warnings: Set<String>,
    )

    private val wgQuickDirectives = setOf(
        "postup",
        "postdown",
        "preup",
        "predown",
        "saveconfig",
        "table",
        "fwmark",
    )
    private val appListDirectives = setOf("includedapplications", "excludedapplications")

    /** Interface keys the userspace backend consumes (WG Tunnel parser field names, lowercased). */
    private val supportedInterfaceKeys = setOf(
        "privatekey",
        "address",
        "dns",
        "mtu",
        "listenport",
        // Amnezia WG extensions.
        "jc",
        "jmin",
        "jmax",
        "s1",
        "s2",
        "s3",
        "s4",
        "h1",
        "h2",
        "h3",
        "h4",
        "i1",
        "i2",
        "i3",
        "i4",
        "i5",
        "headerprotectionkey",
        "contentpaddingaddition",
        "rekeyaftertime",
        "rekeytimeout",
        "rejectaftertime",
        "keepalivetimeout",
        "maxhandshakeattempts",
        "randomtrailers",
        "disablecookies",
    )

    /**
     * Peer keys the userspace backend consumes. WG Tunnel's `DisallowedIPs` extension is
     * deliberately NOT supported here: the proxy backend resolves `AllowedIPs` only, so the
     * directive is stripped with an `ignored_unsupported` warning instead of being silently
     * dropped by the parser.
     */
    private val supportedPeerKeys = setOf(
        "publickey",
        "presharedkey",
        "allowedips",
        "endpoint",
        "persistentkeepalive",
    )

    private val dnsTokenRegex = Regex("[\\s,]+")

    // --- Warning-token hygiene ------------------------------------------------------------
    //
    // Warnings are persisted in profile metadata (`pref_vpn_profiles`) and shown in the UI, so
    // they must never echo arbitrary line content. A directive key / section name is only echoed
    // when it is a short, lexically safe token; anything else becomes the fixed `redacted` token.
    // The length cap keeps a base64 WireGuard key (a 32-byte key is ~43 base64 chars) from being
    // echoed even though base64 uses the same alphanumeric charset as a directive name.
    private const val REDACTED_WARNING_TOKEN = "redacted"
    private const val MAX_SAFE_WARNING_TOKEN_LENGTH = 32
    private val safeWarningTokenPattern = Regex("[A-Za-z0-9_.-]{1,64}")

    /** Echo [raw] only when it is a short safe token; otherwise return the fixed redaction marker. */
    private fun safeWarningToken(raw: String): String =
        if (raw.length <= MAX_SAFE_WARNING_TOKEN_LENGTH && safeWarningTokenPattern.matches(raw)) {
            raw
        } else {
            REDACTED_WARNING_TOKEN
        }

    // --- Sanitize ----------------------------------------------------------------------

    fun sanitizeAndParse(rawText: String): SanitizedConfig {
        val warnings = linkedSetOf<String>()
        val keptLines = mutableListOf<String>()
        var section: Section? = null
        var sawInterfaceSection = false

        rawText.lineSequence().forEach { rawLine ->
            // Match the parser's own line handling: trim, then strip inline comments (`#` and
            // `;`) BEFORE classifying, so a commented header like `[Peer] # x` still classifies.
            val line = rawLine.trim().substringBefore('#').substringBefore(';').trim()
            if (line.isEmpty()) return@forEach

            if (line.startsWith("[") && line.endsWith("]")) {
                val header = line.substring(1, line.length - 1).trim()
                section = when {
                    header.equals("Interface", ignoreCase = true) -> {
                        sawInterfaceSection = true
                        Section.INTERFACE
                    }
                    header.equals("Peer", ignoreCase = true) -> Section.PEER
                    else -> {
                        warnings += "ignored_section:${safeWarningToken(header)}"
                        Section.UNKNOWN
                    }
                }
                // Recognized headers must survive into the kept text — the parser routes every
                // key line by its enclosing section header and drops header-less content.
                if (section != Section.UNKNOWN) keptLines += line
                return@forEach
            }

            // A key/value line needs a non-blank key AND a value containing a real (non-'=')
            // character. A bare base64 key line (32-byte or truncated, ending in one or two '='
            // padding chars) has only padding after its first '='; classifying it as key/value
            // would echo the key prefix as the directive name. Such lines warn without content.
            val equalsIndex = line.indexOf('=')
            val key = if (equalsIndex > 0) line.substring(0, equalsIndex).trim() else ""
            val value = if (equalsIndex >= 0) line.substring(equalsIndex + 1).trim() else ""
            val hasKeyValue = key.isNotEmpty() &&
                value.isNotEmpty() &&
                value.any { it != '=' }
            val lowerKey = if (hasKeyValue) key.lowercase() else ""
            val safeKey = if (hasKeyValue) safeWarningToken(key) else "malformed"

            when {
                lowerKey in wgQuickDirectives -> {
                    warnings += "ignored_wg_quick:${safeWarningToken(key)}"
                    return@forEach
                }
                lowerKey in appListDirectives -> {
                    warnings += "ignored_app_list:${safeWarningToken(key)}"
                    return@forEach
                }
                lowerKey == "reserved" || lowerKey == "disallowedips" -> {
                    warnings += "ignored_unsupported:${safeWarningToken(key)}"
                    return@forEach
                }
            }

            when (section) {
                Section.INTERFACE -> {
                    if (lowerKey !in supportedInterfaceKeys) {
                        warnings += "ignored_unsupported:$safeKey"
                        return@forEach
                    }
                    if (lowerKey == "dns") warnDnsHostnames(line, warnings)
                    keptLines += line
                }
                Section.PEER -> {
                    if (lowerKey !in supportedPeerKeys) {
                        warnings += "ignored_unsupported:$safeKey"
                        return@forEach
                    }
                    keptLines += line
                }
                Section.UNKNOWN -> return@forEach // whole section already warned + dropped
                null -> {
                    // Content outside any section: the parser drops it silently; warn without
                    // any content (an unsectioned line can be key material, and a truncated
                    // base64 key can look like a short safe token).
                    warnings += "ignored_unsupported:malformed"
                    return@forEach
                }
            }
        }

        if (!sawInterfaceSection) {
            throw invalidConfig("missing [Interface] section")
        }

        val config = parseConfig(keptLines.joinToString("\n"))

        // Structural invariants the parser does not enforce.
        if (config.`interface`.address.isNullOrBlank()) {
            throw invalidConfig("[Interface] has no Address")
        }
        if (config.peers.isEmpty()) {
            throw invalidConfig("config has no [Peer] section")
        }
        config.peers.forEachIndexed { i, peer ->
            if (peer.allowedIPs.isNullOrBlank()) {
                throw invalidConfig("peer ${i + 1} has no AllowedIPs")
            }
            val host = peer.host
            if (host != null && !isNumericIp(host.removeSurrounding("[", "]"))) {
                warnings += "hostname_endpoint:${safeWarningToken(host)}"
            }
        }

        // A profile without ANY numeric DNS entry cannot start without an override or the app's
        // DoH provider; surface it at import time instead of only at connect time.
        val dnsTokens = config.`interface`.dns.orEmpty().let { dnsTokenRegex.split(it) }
            .filter { it.isNotEmpty() }
        if (dnsTokens.none { isNumericIp(it) }) {
            warnings += "missing_dns"
        }

        return SanitizedConfig(
            canonicalConfig = config.asQuickString(ConfigQuickInclude.All),
            warnings = warnings,
        )
    }

    private enum class Section { INTERFACE, PEER, UNKNOWN }

    private fun warnDnsHostnames(line: String, warnings: MutableSet<String>) {
        val value = line.substringAfter('=').trim()
        dnsTokenRegex.split(value).filter { it.isNotEmpty() }.forEach { token ->
            if (!isNumericIp(token)) {
                warnings += "dns_hostname_as_search_domain:${safeWarningToken(token)}"
            }
        }
    }

    /**
     * Parse + validateWG Tunnel parser text. [ConfigParseException] carries the offending value
     * in its message (and possibly its cause chain), so only the error type and the field name
     * are surfaced — never the message, the value, or the exception itself.
     */
    private fun parseConfig(text: String): Config {
        val config = try {
            Config.parseQuickString(text)
        } catch (e: ConfigParseException) {
            throw invalidConfig("${e.errorType} at ${e.field}")
        }
        try {
            config.validate()
        } catch (e: ConfigParseException) {
            throw invalidConfig("${e.errorType} at ${e.field}")
        }
        return config
    }

    private fun invalidConfig(detail: String): VpnConfigException =
        VpnConfigException(VpnFailure.INVALID_CONFIG, "Invalid WireGuard config — $detail")

    // --- DNS override --------------------------------------------------------------------

    /**
     * Parses the DNS override setting: comma/whitespace separated numeric IP addresses only (no
     * DNS lookup, no hostnames). Blank input yields an empty list; duplicates are dropped keeping
     * the first occurrence.
     */
    fun parseDnsOverride(input: String): List<String> {
        if (input.isBlank()) return emptyList()
        val result = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        dnsTokenRegex.split(input.trim()).filter { it.isNotEmpty() }.forEach { token ->
            if (!isNumericIp(token)) {
                throw VpnConfigException(
                    VpnFailure.INVALID_DNS_OVERRIDE,
                    "DNS override token '$token' is not a valid numeric IP address",
                )
            }
            if (seen.add(token)) result += token
        }
        return result
    }

    /** Null when [input] is blank or valid, otherwise a clear (non-secret) error message. */
    fun validateDnsOverride(input: String): String? {
        if (input.isBlank()) return null
        return try {
            parseDnsOverride(input)
            null
        } catch (e: VpnConfigException) {
            e.message
        }
    }

    // --- MTU override --------------------------------------------------------------------

    /** Null when [value] is 0 (profile/default MTU) or within the supported range, else an error message. */
    fun validateMtuOverride(value: Int): String? {
        if (value == 0) return null
        if (value !in komikun.vpn.prefs.VpnPreferences.MTU_OVERRIDE_MIN..komikun.vpn.prefs.VpnPreferences.MTU_OVERRIDE_MAX) {
            return "MTU override must be 0 (use the profile/default MTU) or between " +
                "${komikun.vpn.prefs.VpnPreferences.MTU_OVERRIDE_MIN} and " +
                "${komikun.vpn.prefs.VpnPreferences.MTU_OVERRIDE_MAX}"
        }
        return null
    }

    // --- Endpoint bootstrap helpers --------------------------------------------------------

    /** True when any peer endpoint host is a hostname (not a literal IP); endpoint-less peers are irrelevant. */
    fun hasHostnameEndpoints(config: Config): Boolean =
        config.peers.any { peer -> hostnameEndpointHostOf(peer) != null }

    /**
     * The distinct hostname endpoint hosts (brackets stripped, first-occurrence order) that
     * [rewritePeerEndpoints] will ask [resolveHost] about. Empty when every peer endpoint is
     * already a literal IP.
     */
    fun hostnameEndpointHosts(config: Config): List<String> =
        config.peers.mapNotNull { peer -> hostnameEndpointHostOf(peer) }.distinct()

    /**
     * Replaces every peer endpoint hostname with a bootstrap address: the FIRST IPv4 the resolver
     * returns, else the first IPv6 (rendered `[ipv6]:port` so the parser keeps the brackets).
     * Ports, peer order and all other config fields are preserved exactly. Each distinct host is
     * resolved at most once.
     *
     * Fail closed: an empty result, a throwing resolver or a result without any literal IP throws
     * [komikun.vpn.model.VpnConfigException] with [VpnFailure.ENDPOINT_RESOLUTION_FAILED]. The
     * message names the host only — resolved addresses are never included (and the resolver's
     * exception is never chained: its message could carry anything).
     *
     * A peer whose endpoint is unparseable (no port / bad port) is left untouched: the config's
     * own validation owns that failure, not the bootstrap rewrite.
     */
    fun rewritePeerEndpoints(config: Config, resolveHost: (String) -> List<String>): Config {
        if (!hasHostnameEndpoints(config)) return config
        val resolved = HashMap<String, String>()
        val newPeers = config.peers.map { peer ->
            val host = hostnameEndpointHostOf(peer) ?: return@map peer
            val port = peer.port ?: return@map peer
            val literal = resolved.getOrPut(host) { resolveBootstrapLiteral(host, resolveHost) }
            val endpoint = if (literal.indexOf(':') >= 0) "[$literal]:$port" else "$literal:$port"
            peer.copy(endpoint = endpoint)
        }
        return config.copy(peers = newPeers)
    }

    private fun hostnameEndpointHostOf(peer: PeerSection): String? {
        val raw = peer.host ?: return null
        val host = raw.removeSurrounding("[", "]")
        return if (isNumericIp(host)) null else host
    }

    private fun resolveBootstrapLiteral(host: String, resolveHost: (String) -> List<String>): String {
        val addresses = try {
            resolveHost(host)
        } catch (_: Exception) {
            throw endpointResolutionFailed(host)
        }
        val ipv4 = addresses.firstOrNull { isNumericIpv4(it) }
        if (ipv4 != null) return ipv4
        val ipv6 = addresses.firstOrNull { isNumericIpv6(it) }
        if (ipv6 != null) return ipv6
        throw endpointResolutionFailed(host)
    }

    private fun endpointResolutionFailed(host: String): VpnConfigException =
        VpnConfigException(
            VpnFailure.ENDPOINT_RESOLUTION_FAILED,
            "Could not resolve the peer endpoint host '$host' to a bootstrap address",
        )

    // --- Prepared spec -------------------------------------------------------------------

    /**
     * Builds the spec the tunnel runtime consumes from a stored canonical config.
     *
     * DNS precedence (fail closed, never a silent downgrade):
     * 1. a non-blank [dnsOverride] (numeric tokens only) — the effective interface DNS is the
     *    override list;
     * 2. [dohProviderId] naming a known app DoH provider (id != -1) — the tunnel resolves through
     *    [DohProviderCatalog.dohTunnelDnsConfig] (literal bootstrap addresses, provider hostname
     *    as TLS server name, the backend's default fake-DNS); the config keeps the profile DNS
     *    line untouched because the engine replaces the interface DNS with its fake-DNS when a
     *    tunnel DNS config is set. LIMITATION: the profile's wg-quick search domains are NOT
     *    forwarded in DoH mode (the engine takes search suffixes only from the tunnel DNS
     *    config, which the app leaves empty). An UNKNOWN provider id falls through to the
     *    profile's numeric DNS — it is a stale selection, not a failure;
     * 3. the profile's numeric DNS entries (hostname entries are wg-quick search domains, never
     *    servers). The interface DNS line is rewritten with the profile tokens normalized to
     *    comma separation, SEARCH DOMAINS PRESERVED: the engine treats non-numeric DNS entries as
     *    search suffixes, so keeping them loses nothing the profile declared;
     * 4. none of the above → [VpnFailure.NO_DNS] (the tunnel refuses to start without DNS).
     *
     * The MTU override (0 = keep the profile MTU; otherwise 576..9000) wins over the profile
     * MTU; when neither is set the MTU stays null and the backend applies its own default.
     * The returned [PreparedTunnelSpec.config] carries the effective interface DNS/MTU already
     * rewritten and re-validated (it must pass [Config.validate] — the runtime hands it to the
     * engine as-is).
     */
    fun buildPreparedTunnelSpec(
        profileId: String,
        profileName: String,
        canonicalConfig: String,
        dnsOverride: String,
        mtuOverride: Int,
        dohProviderId: Int = -1,
        warnings: Set<String> = emptySet(),
    ): PreparedTunnelSpec {
        if (mtuOverride < 0) {
            throw VpnConfigException(VpnFailure.INVALID_MTU, validateMtuOverride(mtuOverride)!!)
        }
        validateMtuOverride(mtuOverride)?.let {
            throw VpnConfigException(VpnFailure.INVALID_MTU, it)
        }

        val config = parseConfig(canonicalConfig)
        val source = config.`interface`

        val overrideServers = if (dnsOverride.isNotBlank()) parseDnsOverride(dnsOverride) else emptyList()
        val profileDnsLine = source.dns
        val profileNumericDns = profileDnsLine.orEmpty()
            .let { dnsTokenRegex.split(it) }
            .filter { token -> token.isNotEmpty() && isNumericIp(token) }
            .distinct()

        val resolution: TunnelDnsResolution
        val effectiveInterfaceDns: String?
        val dohDescriptor = if (dohProviderId != -1) DohProviderCatalog.dohProviderDescriptor(dohProviderId) else null
        when {
            overrideServers.isNotEmpty() -> {
                resolution = TunnelDnsResolution.Numeric(overrideServers)
                effectiveInterfaceDns = overrideServers.joinToString(",")
            }
            dohDescriptor != null -> {
                // The engine replaces the interface DNS with its fake-DNS whenever a tunnel DNS
                // config is in play, so the profile DNS line is kept exactly as it is.
                resolution = TunnelDnsResolution.AppDoh(
                    descriptor = dohDescriptor,
                    tunnelDnsConfig = DohProviderCatalog.dohTunnelDnsConfig(dohDescriptor),
                )
                effectiveInterfaceDns = profileDnsLine
            }
            else -> {
                // Unknown provider id (or no DoH selection): fall through to the profile numeric
                // DNS — a stale DoH selection must never break an otherwise usable profile.
                if (profileNumericDns.isEmpty()) {
                    throw VpnConfigException(
                        VpnFailure.NO_DNS,
                        "Profile has no numeric DNS server and no DNS override; refusing to start without DNS",
                    )
                }
                resolution = TunnelDnsResolution.Numeric(profileNumericDns)
                // Normalize the separator (the engine splits the DNS line on commas) but keep
                // every token: numeric entries are servers, hostnames stay search domains.
                effectiveInterfaceDns = profileDnsLine.orEmpty()
                    .let { dnsTokenRegex.split(it) }
                    .filter { token -> token.isNotEmpty() }
                    .joinToString(",")
                    .takeIf { it.isNotEmpty() }
            }
        }

        val effectiveMtu = mtuOverride.takeIf { it > 0 } ?: source.mtu

        val rewritten = config.copy(
            `interface` = source.copy(dns = effectiveInterfaceDns, mtu = effectiveMtu),
        )
        try {
            rewritten.validate()
        } catch (e: ConfigParseException) {
            throw invalidConfig("${e.errorType} at ${e.field}")
        }

        val splitTunnel = hasDefaultRoute(rewritten.peers, v4 = true) &&
            hasDefaultRoute(rewritten.peers, v4 = false)
        val allWarnings = warnings.toMutableSet()
        if (!splitTunnel) allWarnings += "split_tunnel"

        return PreparedTunnelSpec(
            profileId = profileId,
            profileName = profileName,
            config = rewritten,
            dns = resolution,
            mtu = effectiveMtu,
            warnings = allWarnings,
            splitTunnel = splitTunnel,
        )
    }

    // --- Numeric IP / default-route helpers ------------------------------------------------

    /**
     * Strict numeric check: IPv4 dotted quad or IPv6 literal only. Never performs a DNS lookup
     * (a hostname is NOT a numeric DNS entry), so it is safe on hostile input.
     */
    fun isNumericIp(value: String): Boolean {
        if (value.isEmpty()) return false
        if (value.indexOf(':') >= 0) return isNumericIpv6(value)
        return isNumericIpv4(value)
    }

    private fun isNumericIpv4(value: String): Boolean {
        val parts = value.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            part.length in 1..3 && part.all { it.isDigit() } &&
                (part.toIntOrNull()?.let { it in 0..255 } == true)
        }
    }

    private fun isNumericIpv6(value: String): Boolean {
        if (!value.contains(':')) return false
        val halves = value.split("::")
        if (halves.size > 2) return false
        if (halves.size == 1) {
            val groups = value.split(':')
            return groups.size == 8 && groups.all { isHexGroup(it) }
        }
        val (left, right) = halves
        if (!isHexGroups(left) || !isHexGroups(right)) return false
        val leftCount = if (left.isEmpty()) 0 else left.split(':').size
        val rightCount = if (right.isEmpty()) 0 else right.split(':').size
        // The compressed run must stand for at least one group.
        return leftCount + rightCount < 8
    }

    private fun isHexGroups(value: String): Boolean {
        if (value.isEmpty()) return true
        return value.split(':').all { isHexGroup(it) }
    }

    private fun isHexGroup(group: String): Boolean =
        group.length in 1..4 && group.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }

    private fun hasDefaultRoute(peers: List<PeerSection>, v4: Boolean): Boolean = peers.any { peer ->
        peer.allowedIPs.orEmpty().split(',').any { cidr ->
            val token = cidr.trim()
            val prefix = token.substringAfter('/', "").toIntOrNull()
            if (prefix != 0) return@any false
            val ip = token.substringBefore('/')
            if (v4) ip.indexOf('.') >= 0 && ip.indexOf(':') < 0 else ip.indexOf(':') >= 0
        }
    }
}

/**
 * How a prepared tunnel resolves DNS: literal numeric servers in the interface DNS line
 * ([Numeric]), or the app's DoH provider resolved by the backend through literal bootstrap
 * addresses ([AppDoh]).
 */
sealed interface TunnelDnsResolution {
    /** Strict numeric DNS servers (override or profile entries), in precedence order. */
    data class Numeric(val servers: List<String>) : TunnelDnsResolution

    /**
     * The app DoH provider [descriptor] and the [TunnelDnsConfig] the runtime must hand to the
     * backend alongside the config (the engine then serves fake-DNS addresses to the tunnel).
     */
    data class AppDoh(
        val descriptor: DohProviderCatalog.DohProviderDescriptor,
        val tunnelDnsConfig: TunnelDnsConfig,
    ) : TunnelDnsResolution
}

/**
 * Everything the tunnel runtime needs to bring one profile up: the parsed WG Tunnel config with
 * the effective interface DNS/MTU already rewritten (and re-validated), the DNS resolution the
 * runtime must honor, the effective MTU (null = backend default) and the split-tunnel verdict.
 * Produced by [ConfigProcessor.buildPreparedTunnelSpec] / the profile repository's load path.
 */
data class PreparedTunnelSpec(
    val profileId: String,
    val profileName: String,
    val config: Config,
    val dns: TunnelDnsResolution,
    val mtu: Int?,
    val warnings: Set<String> = emptySet(),
    val splitTunnel: Boolean,
)
