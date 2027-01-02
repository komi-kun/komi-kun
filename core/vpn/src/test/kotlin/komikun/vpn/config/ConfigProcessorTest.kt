// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.config

import eu.kanade.tachiyomi.network.PREF_DOH_CLOUDFLARE
import eu.kanade.tachiyomi.network.PREF_DOH_CONTROLD
import eu.kanade.tachiyomi.network.PREF_DOH_DNSPOD
import komikun.vpn.model.VpnConfigException
import komikun.vpn.model.VpnFailure
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ConfigProcessorTest {

    private companion object {
        // Fixed 32-byte keys (base64): the WG Tunnel parser accepts any valid 32-byte base64.
        const val PRIVATE_KEY = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE="
        const val PEER_PUBLIC_KEY = "AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI="
        const val PRE_SHARED_KEY = "AwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwM="
    }

    private fun validConfig(
        address: String = "10.13.0.2/32",
        dns: String = "1.1.1.1",
        allowedIps: String = "0.0.0.0/0, ::/0",
        mtu: Int? = null,
        endpoint: String = "198.51.100.1:51820",
        extraInterfaceLines: String = "",
    ): String = buildString {
        appendLine("[Interface]")
        appendLine("PrivateKey = $PRIVATE_KEY")
        appendLine("Address = $address")
        if (dns.isNotBlank()) appendLine("DNS = $dns")
        if (mtu != null) appendLine("MTU = $mtu")
        if (extraInterfaceLines.isNotBlank()) appendLine(extraInterfaceLines.trim())
        appendLine()
        appendLine("[Peer]")
        appendLine("PublicKey = $PEER_PUBLIC_KEY")
        appendLine("PresharedKey = $PRE_SHARED_KEY")
        appendLine("AllowedIPs = $allowedIps")
        if (endpoint.isNotBlank()) appendLine("Endpoint = $endpoint")
        appendLine("PersistentKeepalive = 25")
    }

    private fun buildSpec(
        canonical: String,
        dnsOverride: String = "",
        mtuOverride: Int = 0,
        dohProviderId: Int = -1,
    ): PreparedTunnelSpec = ConfigProcessor.buildPreparedTunnelSpec(
        profileId = "p1",
        profileName = "Test",
        canonicalConfig = canonical,
        dnsOverride = dnsOverride,
        mtuOverride = mtuOverride,
        dohProviderId = dohProviderId,
    )

    private fun canonical(
        dns: String = "1.1.1.1",
        endpoint: String = "198.51.100.1:51820",
        allowedIps: String = "0.0.0.0/0, ::/0",
        mtu: Int? = null,
    ): String = ConfigProcessor.sanitizeAndParse(
        validConfig(dns = dns, endpoint = endpoint, allowedIps = allowedIps, mtu = mtu),
    ).canonicalConfig

    // --- Parsing -------------------------------------------------------------------------

    @Test
    fun `parses a valid config into a canonical form`() {
        val sanitized = ConfigProcessor.sanitizeAndParse(validConfig())
        assertTrue(sanitized.canonicalConfig.contains("[Interface]"))
        assertTrue(sanitized.canonicalConfig.contains("[Peer]"))
        assertTrue(sanitized.canonicalConfig.contains("Address = 10.13.0.2/32"))
        assertTrue(sanitized.canonicalConfig.contains("PrivateKey = $PRIVATE_KEY"))
        assertTrue(sanitized.canonicalConfig.contains("AllowedIPs = 0.0.0.0/0, ::/0"))
        assertTrue(sanitized.warnings.isEmpty())
    }

    @Test
    fun `parses a valid v6 config`() {
        val sanitized = ConfigProcessor.sanitizeAndParse(
            validConfig(
                address = "fd10::2/128",
                dns = "2606:4700:1114::1111",
                allowedIps = "::/0",
            ),
        )
        // The WG Tunnel parser keeps address literals verbatim.
        assertTrue(sanitized.canonicalConfig.contains("Address = fd10::2/128"))
        assertTrue(sanitized.canonicalConfig.contains("DNS = 2606:4700:1114::1111"))
    }

    @Test
    fun `canonical roundtrip is stable and reparseable`() {
        val first = ConfigProcessor.sanitizeAndParse(validConfig())
        val second = ConfigProcessor.sanitizeAndParse(first.canonicalConfig)
        assertEquals(first.canonicalConfig, second.canonicalConfig)
        assertEquals(first.warnings, second.warnings)
    }

    @Test
    fun `missing interface section fails`() {
        val e = assertThrows(VpnConfigException::class.java) {
            ConfigProcessor.sanitizeAndParse("[Peer]\nPublicKey = $PEER_PUBLIC_KEY\nAllowedIPs = 0.0.0.0/0\n")
        }
        assertEquals(VpnFailure.INVALID_CONFIG, e.failure)
        assertTrue(e.message!!.contains("[Interface]"))
    }

    @Test
    fun `peer without public key fails`() {
        val e = assertThrows(VpnConfigException::class.java) {
            ConfigProcessor.sanitizeAndParse("[Interface]\nPrivateKey = $PRIVATE_KEY\nAddress = 10.0.0.2/32\n\n[Peer]\nAllowedIPs = 0.0.0.0/0\n")
        }
        assertEquals(VpnFailure.INVALID_CONFIG, e.failure)
    }

    @Test
    fun `interface without address fails`() {
        val e = assertThrows(VpnConfigException::class.java) {
            ConfigProcessor.sanitizeAndParse("[Interface]\nPrivateKey = $PRIVATE_KEY\n\n[Peer]\nPublicKey = $PEER_PUBLIC_KEY\nAllowedIPs = 0.0.0.0/0\n")
        }
        assertEquals(VpnFailure.INVALID_CONFIG, e.failure)
        assertTrue(e.message!!.contains("Address"))
    }

    // --- Stripping --------------------------------------------------------------------------

    @Test
    fun `application lists are stripped with a warning`() {
        val sanitized = ConfigProcessor.sanitizeAndParse(
            validConfig(
                extraInterfaceLines = "IncludedApplications = com.example.browser\nExcludedApplications = com.example.other",
            ),
        )
        assertFalse(sanitized.canonicalConfig.contains("IncludedApplications"))
        assertFalse(sanitized.canonicalConfig.contains("ExcludedApplications"))
        assertFalse(sanitized.canonicalConfig.contains("com.example.browser"))
        assertFalse(sanitized.canonicalConfig.contains("com.example.other"))
        assertTrue(sanitized.warnings.contains("ignored_app_list:IncludedApplications"))
        assertTrue(sanitized.warnings.contains("ignored_app_list:ExcludedApplications"))
    }

    @Test
    fun `wg-quick directives are ignored with a warning`() {
        val sanitized = ConfigProcessor.sanitizeAndParse(
            validConfig(
                extraInterfaceLines = "PostUp = iptables -A FORWARD -i %i -j ACCEPT\n" +
                    "PostDown = iptables -D FORWARD -i %i -j ACCEPT\n" +
                    "Table = off\n" +
                    "FwMark = 0x1234\n" +
                    "SaveConfig = true",
            ),
        )
        assertTrue(sanitized.warnings.contains("ignored_wg_quick:PostUp"))
        assertTrue(sanitized.warnings.contains("ignored_wg_quick:PostDown"))
        assertTrue(sanitized.warnings.contains("ignored_wg_quick:Table"))
        assertTrue(sanitized.warnings.contains("ignored_wg_quick:FwMark"))
        assertTrue(sanitized.warnings.contains("ignored_wg_quick:SaveConfig"))
        assertFalse(sanitized.canonicalConfig.contains("iptables"))
        assertFalse(sanitized.canonicalConfig.contains("FwMark"))
    }

    @Test
    fun `unsupported keys and sections are dropped with warnings, never silently`() {
        val sanitized = ConfigProcessor.sanitizeAndParse(
            validConfig(
                extraInterfaceLines = "Reserved = 1\nSomeUnknownKey = secret-value",
            ) + "\n[Socks5]\nPort = 1080\n",
        )
        assertTrue(sanitized.warnings.contains("ignored_unsupported:Reserved"))
        assertTrue(sanitized.warnings.contains("ignored_unsupported:SomeUnknownKey"))
        assertTrue(sanitized.warnings.contains("ignored_section:Socks5"))
        assertFalse(sanitized.canonicalConfig.contains("secret-value"))
        assertFalse(sanitized.canonicalConfig.contains("1080"))
        // The known sections still parsed.
        assertTrue(sanitized.canonicalConfig.contains("[Interface]"))
        assertTrue(sanitized.canonicalConfig.contains("[Peer]"))
    }

    @Test
    fun `disallowedips extension is stripped with an unsupported warning`() {
        // WG Tunnel's DisallowedIPs is deliberately not supported by the proxy backend.
        val sanitized = ConfigProcessor.sanitizeAndParse(
            validConfig() + "\nDisallowedIPs = 10.0.0.0/8\n",
        )
        assertTrue(sanitized.warnings.contains("ignored_unsupported:DisallowedIPs"))
        assertFalse(sanitized.canonicalConfig.contains("DisallowedIPs"))
    }

    @Test
    fun `comments and blank lines are stripped`() {
        val sanitized = ConfigProcessor.sanitizeAndParse(
            """
            # a comment line
            [Interface]  # trailing comment
            PrivateKey = $PRIVATE_KEY
            Address = 10.0.0.2/32

            [Peer]
            PublicKey = $PEER_PUBLIC_KEY
            AllowedIPs = 0.0.0.0/0, ::/0
            """.trimIndent(),
        )
        assertFalse(sanitized.canonicalConfig.contains("comment"))
        assertFalse(sanitized.canonicalConfig.contains("trailing"))
    }

    // --- Warnings --------------------------------------------------------------------------

    @Test
    fun `dns hostname is reported as a search-domain warning`() {
        val sanitized = ConfigProcessor.sanitizeAndParse(validConfig(dns = "1.1.1.1, dns.example.com"))
        assertTrue(sanitized.warnings.contains("dns_hostname_as_search_domain:dns.example.com"))
        // A numeric server is still present, so this is not a missing-DNS config.
        assertFalse(sanitized.warnings.contains("missing_dns"))
    }

    @Test
    fun `hostname endpoint is warned about`() {
        val sanitized = ConfigProcessor.sanitizeAndParse(validConfig(endpoint = "peer.example.com:51820"))
        assertTrue(sanitized.warnings.contains("hostname_endpoint:peer.example.com"))
    }

    @Test
    fun `missing numeric dns is warned about at import time`() {
        // No DNS line at all.
        assertTrue(ConfigProcessor.sanitizeAndParse(validConfig(dns = "")).warnings.contains("missing_dns"))
        // Hostname-only DNS is a search domain, not a server: still missing a numeric server.
        val hostnameOnly = ConfigProcessor.sanitizeAndParse(validConfig(dns = "dns.example.com"))
        assertTrue(hostnameOnly.warnings.contains("missing_dns"))
        assertTrue(hostnameOnly.warnings.contains("dns_hostname_as_search_domain:dns.example.com"))
        // A numeric server (v4 or v6) clears the warning.
        assertFalse(ConfigProcessor.sanitizeAndParse(validConfig(dns = "1.1.1.1")).warnings.contains("missing_dns"))
        assertFalse(
            ConfigProcessor.sanitizeAndParse(validConfig(dns = "2606:4700:1114::1111")).warnings.contains("missing_dns"),
        )
    }

    @Test
    fun `split tunnel is warned when either family lacks a default route`() {
        val v4Only = buildSpec(canonical(allowedIps = "0.0.0.0/0, 10.0.0.0/24"))
        assertFalse(v4Only.splitTunnel)
        assertTrue(v4Only.warnings.contains("split_tunnel"))

        val v6Only = buildSpec(canonical(allowedIps = "::/0, fd0::/64"))
        assertFalse(v6Only.splitTunnel)
        assertTrue(v6Only.warnings.contains("split_tunnel"))

        val full = buildSpec(canonical())
        assertTrue(full.splitTunnel)
        assertFalse(full.warnings.contains("split_tunnel"))
    }

    @Test
    fun `bare base64 key lines never leak key material into warnings`() {
        // A bare key line ending in '=' has nothing after the padding: it must be treated as
        // malformed, never as a key/value pair that echoes the base64 key prefix.
        val bareKey = "QkVZQkVZQkVZQkVZQkVZQkVZQkVZQkVZQkVZQkVZQkU="
        val inSection = ConfigProcessor.sanitizeAndParse(
            validConfig(extraInterfaceLines = bareKey),
        )
        val outOfSection = ConfigProcessor.sanitizeAndParse(
            validConfig() + "\n" + bareKey + "\n",
        )
        val all = inSection.warnings + outOfSection.warnings
        assertTrue(all.contains("ignored_unsupported:malformed"), "warnings: $all")
        all.forEach { warning ->
            assertFalse(warning.contains('='), "warning leaked a '=': $warning")
            assertFalse(warning.contains("QkVZQkVZ"), "warning leaked the bare key: $warning")
        }
        // The bare key is dropped, never carried into the canonical config.
        assertFalse(inSection.canonicalConfig.contains(bareKey))
        assertFalse(outOfSection.canonicalConfig.contains(bareKey))
    }

    @Test
    fun `truncated base64 key lines with padding never leak key material into warnings`() {
        // A short/truncated base64 key (<= 32 chars, ending in '=' padding) must never be
        // classified as key/value with the base64 prefix echoed as the directive name.
        val keys = listOf(
            "QUJDREVGR0hJSktMTU5PUA==", // valid 16-byte base64 key (24 chars, '==' padding)
            "QUJDREVGR0hJSktMTU5PUA", // same key with padding stripped (no '=')
            "QUJDRA==", // 4-byte key, short enough to pass the safe-token length cap
            "QUJDRA=", // truncated padding
        )
        keys.forEach { key ->
            val inSection = ConfigProcessor.sanitizeAndParse(validConfig(extraInterfaceLines = key))
            val outOfSection = ConfigProcessor.sanitizeAndParse(validConfig() + "\n" + key + "\n")
            val all = inSection.warnings + outOfSection.warnings
            val prefix = key.trimEnd('=')
            all.forEach { warning ->
                assertFalse(warning.contains(prefix), "warning leaked a truncated key: $warning")
                assertFalse(warning.contains('='), "warning leaked '=': $warning")
            }
            assertTrue(all.contains("ignored_unsupported:malformed"), "warnings: $all")
            assertFalse(inSection.canonicalConfig.contains(prefix))
            assertFalse(outOfSection.canonicalConfig.contains(prefix))
        }

        // A padding-only value cannot qualify a line as key/value either.
        val paddingOnly = ConfigProcessor.sanitizeAndParse(
            validConfig(extraInterfaceLines = "UnknownKey = ===\n= ==\n"),
        )
        paddingOnly.warnings.forEach { warning ->
            assertFalse(warning.contains("UnknownKey"), "padding-only value echoed the key: $warning")
            assertFalse(warning.contains('='), "warning leaked '=': $warning")
        }
        assertTrue(paddingOnly.warnings.contains("ignored_unsupported:malformed"))
    }

    @Test
    fun `malformed lines outside a section warn without their content`() {
        val sanitized = ConfigProcessor.sanitizeAndParse(
            validConfig() + "\nnot a directive at all\n" + "UPPERCASEBLOBWITHOUTEQUALS\n",
        )
        val warnings = sanitized.warnings.filter { it.startsWith("ignored_unsupported:") }
        assertTrue(warnings.isNotEmpty())
        warnings.forEach { warning ->
            assertTrue(
                warning == "ignored_unsupported:malformed" || warning.substringAfter(':').matches(Regex("[A-Za-z0-9_.-]{1,32}")),
                "unexpected warning: $warning",
            )
            assertFalse(warning.contains("UPPERCASEBLOBWITHOUTEQUALS"), "warning leaked line content: $warning")
            assertFalse(warning.contains(' '), "warning leaked line content: $warning")
        }
    }

    @Test
    fun `safe section and key names are preserved while unsafe tokens are redacted`() {
        val sanitized = ConfigProcessor.sanitizeAndParse(
            validConfig(
                extraInterfaceLines = "Bad+Key = value\n" +
                    "Some.Dotted-Key = value\n" +
                    "LongOpaqueTokenThatCouldBeKeyMaterial12345 = value",
            ) + "\n[Socks5.Proxy]\nPort = 1080\n" +
                "\n[bad+section]\nFoo = 1\n" +
                "\n[${"A".repeat(48)}]\nFoo = 1\n",
        )
        assertTrue(sanitized.warnings.contains("ignored_unsupported:Some.Dotted-Key"))
        assertTrue(sanitized.warnings.contains("ignored_section:Socks5.Proxy"))
        assertTrue(sanitized.warnings.contains("ignored_unsupported:redacted"))
        assertTrue(sanitized.warnings.contains("ignored_section:redacted"))
        val all = sanitized.warnings.joinToString("\n")
        assertFalse(all.contains("Bad+Key"), "unsafe key echoed: $all")
        assertFalse(all.contains("LongOpaqueToken"), "long opaque token echoed: $all")
        assertFalse(all.contains("bad+section"), "unsafe section echoed: $all")
        assertFalse(all.contains("AAAAAAAA"), "long opaque section echoed: $all")
        assertFalse(all.contains('='), "a warning contains '=': $all")
    }

    @Test
    fun `unsafe dns and endpoint tokens are redacted in warnings`() {
        val longHostname = "peer-with-a-really-long-hostname-over-32.example.com"
        val longSearchDomain = "a-really-long-search-domain-name-over-32.example.com"
        val sanitized = ConfigProcessor.sanitizeAndParse(
            validConfig(dns = "1.1.1.1, $longSearchDomain", endpoint = "$longHostname:51820"),
        )
        assertTrue(sanitized.warnings.contains("dns_hostname_as_search_domain:redacted"))
        assertTrue(sanitized.warnings.contains("hostname_endpoint:redacted"))
        assertFalse(
            sanitized.warnings.any { it.contains(longHostname) || it.contains(longSearchDomain) },
            "warnings: ${sanitized.warnings}",
        )
    }

    // --- Secret safety -----------------------------------------------------------------------

    @Test
    fun `parse errors never carry the raw config line or key material`() {
        // MTU = TOPSECRET makes the WG Tunnel parser throw ConfigParseException WITH the raw
        // value; our description must surface error type + field only.
        val e = assertThrows(VpnConfigException::class.java) {
            ConfigProcessor.sanitizeAndParse(validConfig(mtu = null, extraInterfaceLines = "MTU = TOPSECRET"))
        }
        assertEquals(VpnFailure.INVALID_CONFIG, e.failure)
        assertFalse(e.message!!.contains("TOPSECRET"), "raw directive value leaked into the message")
        assertFalse(e.message!!.contains(PRIVATE_KEY), "private key leaked into the message")
        // The cause chain must not smuggle the text either.
        var cause: Throwable? = e.cause
        while (cause != null) {
            assertFalse(cause.message.orEmpty().contains("TOPSECRET"))
            assertFalse(cause.message.orEmpty().contains(PRIVATE_KEY))
            cause = cause.cause
        }
        assertTrue(e.message!!.contains("MTU"), "location should still name the failing directive")
    }

    // --- DNS override -------------------------------------------------------------------------

    @Test
    fun `dns override parses numeric addresses and drops duplicates`() {
        assertEquals(listOf("1.1.1.1", "9.9.9.9"), ConfigProcessor.parseDnsOverride("1.1.1.1, 9.9.9.9 1.1.1.1"))
        assertEquals(emptyList<String>(), ConfigProcessor.parseDnsOverride(""))
        assertEquals(emptyList<String>(), ConfigProcessor.parseDnsOverride("   "))
        assertEquals(listOf("2606:4700:1114::1111"), ConfigProcessor.parseDnsOverride("2606:4700:1114::1111"))
    }

    @Test
    fun `dns override rejects hostnames`() {
        val e = assertThrows(VpnConfigException::class.java) {
            ConfigProcessor.parseDnsOverride("dns.example.com")
        }
        assertEquals(VpnFailure.INVALID_DNS_OVERRIDE, e.failure)
        assertNull(ConfigProcessor.validateDnsOverride("1.1.1.1"))
        assertNull(ConfigProcessor.validateDnsOverride(""))
        assertTrue(ConfigProcessor.validateDnsOverride("nope")!!.contains("nope"))
    }

    @Test
    fun `dns override replaces the profile dns in the prepared spec`() {
        val spec = buildSpec(canonical(dns = "1.1.1.1"), dnsOverride = "8.8.8.8, 8.8.4.4")
        assertEquals(TunnelDnsResolution.Numeric(listOf("8.8.8.8", "8.8.4.4")), spec.dns)
        // The config handed to the engine carries the effective interface DNS, re-validated.
        assertEquals("8.8.8.8,8.8.4.4", spec.config.`interface`.dns)
        spec.config.validate()
    }

    @Test
    fun `prepared spec refuses to start without any numeric dns`() {
        val canonical = canonical(dns = "")
        val e = assertThrows(VpnConfigException::class.java) { buildSpec(canonical) }
        assertEquals(VpnFailure.NO_DNS, e.failure)
        // dnsOverride empty + unknown/no DoH provider are still NO_DNS.
        val e2 = assertThrows(VpnConfigException::class.java) { buildSpec(canonical, dohProviderId = 9999) }
        assertEquals(VpnFailure.NO_DNS, e2.failure)
    }

    @Test
    fun `hostname-only profile dns never becomes a server (strict numeric dns)`() {
        val sanitized = ConfigProcessor.sanitizeAndParse(validConfig(dns = "dns.example.com"))
        val e = assertThrows(VpnConfigException::class.java) { buildSpec(sanitized.canonicalConfig) }
        assertEquals(VpnFailure.NO_DNS, e.failure)
    }

    @Test
    fun `profile numeric dns keeps search domains and normalizes the separator`() {
        val spec = buildSpec(canonical(dns = "1.1.1.1, corp.example"))
        assertEquals(TunnelDnsResolution.Numeric(listOf("1.1.1.1")), spec.dns)
        // The DNS line keeps every profile token: numeric entries are servers, hostnames are the
        // engine's wg-quick search domains.
        assertEquals("1.1.1.1,corp.example", spec.config.`interface`.dns)
        spec.config.validate()
    }

    // --- App DoH provider precedence -----------------------------------------------------------

    @Test
    fun `doh provider resolution is AppDoh with literal-IP upstreams and the backend fake dns`() {
        val spec = buildSpec(canonical(dns = "1.1.1.1"), dohProviderId = PREF_DOH_CLOUDFLARE)
        val dns = spec.dns
        assertTrue(dns is TunnelDnsResolution.AppDoh, "expected AppDoh, got $dns")
        dns as TunnelDnsResolution.AppDoh
        assertEquals(PREF_DOH_CLOUDFLARE, dns.descriptor.id)

        val cfg = dns.tunnelDnsConfig
        assertEquals("doh", cfg.defaultTransport)
        assertEquals("cloudflare-dns.com", cfg.serverName)
        assertEquals("https://162.159.36.1/dns-query", cfg.upstream.first())
        assertTrue(cfg.upstream.contains("https://[2606:4700:4700::1111]/dns-query"))
        assertTrue(cfg.upstream.all { it.startsWith("https://") })
        // Bootstrap literals only: the provider hostname is the TLS server name, never the URL host.
        assertTrue(cfg.upstream.none { it.contains("cloudflare-dns.com") })
        // The fake-DNS the engine hands to tunnel clients stays the backend default.
        assertEquals("198.18.0.2", cfg.fakeDns)
        // The profile's DNS line is kept untouched (the engine replaces it with the fake DNS).
        assertEquals("1.1.1.1", spec.config.`interface`.dns)
        spec.config.validate()
    }

    @Test
    fun `dns override beats the doh provider`() {
        val spec = buildSpec(
            canonical(dns = "1.1.1.1"),
            dnsOverride = "9.9.9.9",
            dohProviderId = PREF_DOH_CLOUDFLARE,
        )
        assertEquals(TunnelDnsResolution.Numeric(listOf("9.9.9.9")), spec.dns)
        assertEquals("9.9.9.9", spec.config.`interface`.dns)
    }

    @Test
    fun `doh provider needs no profile dns line`() {
        val spec = buildSpec(canonical(dns = ""), dohProviderId = PREF_DOH_CLOUDFLARE)
        assertTrue(spec.dns is TunnelDnsResolution.AppDoh)
        assertNull(spec.config.`interface`.dns)
        spec.config.validate()
    }

    @Test
    fun `an unknown doh provider id falls through to the profile numeric dns`() {
        // A stale (removed) provider selection must not break an otherwise usable profile.
        val spec = buildSpec(canonical(dns = "1.1.1.1"), dohProviderId = 9999)
        assertEquals(TunnelDnsResolution.Numeric(listOf("1.1.1.1")), spec.dns)
        assertEquals("1.1.1.1", spec.config.`interface`.dns)
    }

    @Test
    fun `doh mode does not forward the profile search domains`() {
        // Documented limitation: the engine takes search suffixes only from the tunnel DNS config,
        // which the app leaves empty; the profile's search domains are NOT forwarded in DoH mode.
        val spec = buildSpec(canonical(dns = "1.1.1.1, corp.example"), dohProviderId = PREF_DOH_CLOUDFLARE)
        val dns = spec.dns as TunnelDnsResolution.AppDoh
        assertTrue(dns.tunnelDnsConfig.localSuffixes.isEmpty(), "search domains must not be forwarded in DoH mode")
        // The interface DNS line itself is still whatever the profile declared.
        assertTrue(spec.config.`interface`.dns.orEmpty().contains("corp.example"))
    }

    @Test
    fun `catalog providers carry literal bootstrap addresses in tunnel DNS configs`() {
        val controld = DohProviderCatalog.dohProviderDescriptor(PREF_DOH_CONTROLD)!!
        val controldCfg = DohProviderCatalog.dohTunnelDnsConfig(controld)
        assertEquals("freedns.controld.com", controldCfg.serverName)
        assertEquals("https://76.76.2.0/p0", controldCfg.upstream.first())
        assertTrue(controldCfg.upstream.all { it.endsWith("/p0") })

        val dnspod = DohProviderCatalog.dohProviderDescriptor(PREF_DOH_DNSPOD)!!
        val dnspodCfg = DohProviderCatalog.dohTunnelDnsConfig(dnspod)
        assertEquals("doh.pub", dnspodCfg.serverName)
        assertEquals(listOf("https://1.12.12.12/dns-query", "https://120.53.53.53/dns-query"), dnspodCfg.upstream)

        // Unknown ids (including -1 = no selection) resolve to null.
        assertNull(DohProviderCatalog.dohProviderDescriptor(-1))
        assertNull(DohProviderCatalog.dohProviderDescriptor(9999))
    }

    // --- Endpoint bootstrap helpers -----------------------------------------------------------

    @Test
    fun `hostname endpoint detection ignores literal IP endpoints`() {
        assertFalse(ConfigProcessor.hasHostnameEndpoints(buildSpec(canonical()).config))
        assertTrue(
            ConfigProcessor.hasHostnameEndpoints(
                buildSpec(canonical(endpoint = "peer.example.com:51820")).config,
            ),
        )
        assertEquals(
            listOf("peer.example.com"),
            ConfigProcessor.hostnameEndpointHosts(buildSpec(canonical(endpoint = "peer.example.com:51820")).config),
        )
        // Bracket-stripped IPv6 literals are not hostnames.
        val v6 = buildSpec(canonical(endpoint = "[2001:db8::1]:51820")).config
        assertFalse(ConfigProcessor.hasHostnameEndpoints(v6))
        assertEquals(emptyList<String>(), ConfigProcessor.hostnameEndpointHosts(v6))
    }

    @Test
    fun `rewrite prefers the first IPv4 and preserves the port`() {
        val config = buildSpec(canonical(endpoint = "peer.example.com:51820")).config
        val rewritten = ConfigProcessor.rewritePeerEndpoints(config) { host ->
            assertEquals("peer.example.com", host)
            listOf("2001:db8::1", "203.0.113.10", "203.0.113.11")
        }
        assertEquals("203.0.113.10:51820", rewritten.peers.single().endpoint)
        assertEquals(PEER_PUBLIC_KEY, rewritten.peers.single().publicKey)
        assertEquals(PRE_SHARED_KEY, rewritten.peers.single().presharedKey)
        assertEquals("0.0.0.0/0, ::/0", rewritten.peers.single().allowedIPs)
        assertFalse(ConfigProcessor.hasHostnameEndpoints(rewritten))
    }

    @Test
    fun `rewrite falls back to a bracketed IPv6 literal`() {
        val config = buildSpec(canonical(endpoint = "peer.example.com:51820")).config
        val rewritten = ConfigProcessor.rewritePeerEndpoints(config) { listOf("2001:db8::1") }
        assertEquals("[2001:db8::1]:51820", rewritten.peers.single().endpoint)
        assertFalse(ConfigProcessor.hasHostnameEndpoints(rewritten))
    }

    @Test
    fun `rewrite resolves each distinct host once, keeps peer order and per-peer ports`() {
        val base = buildSpec(canonical(endpoint = "peer.example.com:51820")).config
        val peer = base.peers.single()
        val twoPeers = base.copy(
            peers = listOf(
                peer.copy(endpoint = "peer.example.com:51820"),
                peer.copy(endpoint = "peer.example.com:51821"),
                peer.copy(endpoint = "198.51.100.1:51822"),
            ),
        )
        val resolvedHosts = mutableListOf<String>()
        val rewritten = ConfigProcessor.rewritePeerEndpoints(twoPeers) { host ->
            resolvedHosts += host
            listOf("203.0.113.10")
        }
        assertEquals(listOf("peer.example.com"), resolvedHosts, "each distinct host resolves once")
        assertEquals(
            listOf("203.0.113.10:51820", "203.0.113.10:51821", "198.51.100.1:51822"),
            rewritten.peers.map { it.endpoint },
        )
    }

    @Test
    fun `rewrite is a no-op and never calls the resolver for literal endpoints`() {
        val config = buildSpec(canonical()).config
        val rewritten = ConfigProcessor.rewritePeerEndpoints(config) { error("resolver must not be called") }
        assertSame(config, rewritten)
    }

    @Test
    fun `rewrite fails closed on empty, junk or throwing resolution`() {
        val config = buildSpec(canonical(endpoint = "peer.example.com:51820")).config
        val isEmpty = assertThrows(VpnConfigException::class.java) {
            ConfigProcessor.rewritePeerEndpoints(config) { emptyList() }
        }
        assertEquals(VpnFailure.ENDPOINT_RESOLUTION_FAILED, isEmpty.failure)
        assertTrue(isEmpty.message!!.contains("peer.example.com"))
        assertNull(isEmpty.cause)

        val junk = assertThrows(VpnConfigException::class.java) {
            ConfigProcessor.rewritePeerEndpoints(config) { listOf("not-an-ip") }
        }
        assertEquals(VpnFailure.ENDPOINT_RESOLUTION_FAILED, junk.failure)

        // A throwing resolver's message could carry anything: it must not be chained or leaked.
        val throwing = assertThrows(VpnConfigException::class.java) {
            ConfigProcessor.rewritePeerEndpoints(config) { throw IllegalStateException("resolver-secret") }
        }
        assertEquals(VpnFailure.ENDPOINT_RESOLUTION_FAILED, throwing.failure)
        assertNull(throwing.cause)
        assertFalse(throwing.message!!.contains("resolver-secret"))
    }

    // --- MTU ------------------------------------------------------------------------------------

    @Test
    fun `mtu override validation boundaries`() {
        assertNull(ConfigProcessor.validateMtuOverride(0))
        assertNull(ConfigProcessor.validateMtuOverride(576))
        assertNull(ConfigProcessor.validateMtuOverride(9000))
        assertTrue(ConfigProcessor.validateMtuOverride(575)!!.contains("576"))
        assertTrue(ConfigProcessor.validateMtuOverride(9001)!!.contains("9000"))
        assertTrue(ConfigProcessor.validateMtuOverride(-1) != null)
    }

    @Test
    fun `mtu override is applied over the profile mtu`() {
        // Profile MTU survives when no override is set.
        val withMtu = buildSpec(canonical(mtu = 1420))
        assertEquals(1420, withMtu.mtu)
        assertEquals(1420, withMtu.config.`interface`.mtu)

        // The override wins over the profile.
        val overridden = buildSpec(canonical(mtu = 1420), mtuOverride = 1280)
        assertEquals(1280, overridden.mtu)
        assertEquals(1280, overridden.config.`interface`.mtu)

        // No MTU anywhere: null (the backend applies its own default).
        val bare = buildSpec(canonical())
        assertNull(bare.mtu)

        // A negative override is refused before anything else.
        val e = assertThrows(VpnConfigException::class.java) {
            buildSpec(canonical(), mtuOverride = -5)
        }
        assertEquals(VpnFailure.INVALID_MTU, e.failure)

        // Above 9000 is refused too.
        val big = assertThrows(VpnConfigException::class.java) {
            buildSpec(canonical(), mtuOverride = 9001)
        }
        assertEquals(VpnFailure.INVALID_MTU, big.failure)
    }

    // --- Prepared spec ---------------------------------------------------------------------------

    @Test
    fun `prepared config preserves the material exactly`() {
        val allowed = "10.0.0.0/8, 172.16.20.0/24, ::/0"
        val spec = buildSpec(canonical(allowedIps = allowed))
        assertEquals("p1", spec.profileId)
        assertEquals("Test", spec.profileName)
        // Interface key + peer material survived the rebuild (validate() would have thrown otherwise).
        assertEquals(PRIVATE_KEY, spec.config.`interface`.privateKey)
        val peer = spec.config.peers.single()
        assertEquals(PEER_PUBLIC_KEY, peer.publicKey)
        assertEquals(PRE_SHARED_KEY, peer.presharedKey)
        assertEquals(allowed, peer.allowedIPs)
        assertEquals("25", peer.persistentKeepalive)
        assertEquals("198.51.100.1:51820", peer.endpoint)
    }
}
