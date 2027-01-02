// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.policy

import komikun.vpn.config.ConfigProcessor
import komikun.vpn.config.PreparedTunnelSpec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LocalNetworkPolicyTest {

    private companion object {
        const val PRIVATE_KEY = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE="
        const val PEER_PUBLIC_KEY = "AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI="
    }

    private val enforcedGranted = LocalNetworkPermissionState(enforced = true, granted = true)
    private val enforcedMissing = LocalNetworkPermissionState(enforced = true, granted = false)
    private val notEnforced = LocalNetworkPermissionState(enforced = false, granted = false)

    private fun assertKind(kind: LocalNetworkHostKind, vararg hosts: String) {
        hosts.forEach { host ->
            assertEquals(kind, LocalNetworkPolicy.classifyHost(host), "host=$host")
        }
    }

    private fun buildSpec(endpoint: String, dns: String = "1.1.1.1"): PreparedTunnelSpec {
        val config = """
            [Interface]
            PrivateKey = $PRIVATE_KEY
            Address = 10.13.0.2/32
            DNS = $dns

            [Peer]
            PublicKey = $PEER_PUBLIC_KEY
            AllowedIPs = 0.0.0.0/0, ::/0
            Endpoint = $endpoint
        """.trimIndent()
        val canonical = ConfigProcessor.sanitizeAndParse(config).canonicalConfig
        return ConfigProcessor.buildPreparedTunnelSpec(
            profileId = "p1",
            profileName = "Test",
            canonicalConfig = canonical,
            dnsOverride = "",
            mtuOverride = 0,
        )
    }

    // --- Loopback exemption -----------------------------------------------------------------

    @Test
    fun `loopback IPv4 IPv6 and mapped literals are exempt`() {
        val hosts = listOf(
            "127.0.0.1",
            "127.0.0.0",
            "127.255.255.255",
            "::1",
            "[::1]",
            "0:0:0:0:0:0:0:1",
            "0000:0000:0000:0000:0000:0000:0000:0001",
            "::ffff:127.0.0.1",
            "::ffff:127.255.255.254",
            "::FFFF:127.0.0.1",
        )
        for (host in hosts) {
            assertEquals(LocalNetworkHostKind.LOOPBACK, LocalNetworkPolicy.classifyHost(host), "host=$host")
            assertTrue(LocalNetworkPolicy.isLoopbackHost(host), "isLoopbackHost($host)")
            assertFalse(LocalNetworkPolicy.isLocalNetworkLiteral(host), "isLocalNetworkLiteral($host)")
            assertFalse(LocalNetworkPolicy.endpointRequiresLocalNetwork(listOf(host)), "endpoint($host)")
            assertEquals(
                LocalNetworkAccess.NOT_REQUIRED,
                LocalNetworkPolicy.decide(listOf(host), enforcedMissing),
                "decide($host)",
            )
        }
    }

    @Test
    fun `localhost and subdomains are loopback case-insensitively with optional trailing dot`() {
        assertKind(
            LocalNetworkHostKind.LOOPBACK,
            "localhost",
            "LOCALHOST",
            "localhost.",
            "LocalHost.",
            "foo.localhost",
            "Foo.LocalHost.",
            "a.b.localhost",
        )
        assertFalse(LocalNetworkPolicy.hostRequiresPreResolutionPermission("localhost"))
        assertFalse(LocalNetworkPolicy.hostRequiresPreResolutionPermission("foo.localhost."))
        assertEquals(
            LocalNetworkAccess.NOT_REQUIRED,
            LocalNetworkPolicy.decide(
                hosts = listOf("localhost", "foo.localhost"),
                permission = enforcedMissing,
            ),
        )
    }

    // --- IPv4 local ranges & boundaries -------------------------------------------------------

    @Test
    fun `RFC1918 ranges are local and their neighbors are public`() {
        assertKind(
            LocalNetworkHostKind.LOCAL_LITERAL,
            "10.0.0.0",
            "10.0.0.1",
            "10.255.255.255",
            "172.16.0.0",
            "172.20.1.2",
            "172.31.255.255",
            "192.168.0.0",
            "192.168.1.1",
            "192.168.255.255",
        )
        assertKind(
            LocalNetworkHostKind.PUBLIC_LITERAL,
            "9.255.255.255",
            "11.0.0.0",
            "172.15.255.255",
            "172.32.0.0",
            "192.167.255.255",
            "192.169.0.0",
            "1.1.1.1",
            "8.8.8.8",
            "198.51.100.1",
        )
    }

    @Test
    fun `link-local CGNAT multicast broadcast and unspecified IPv4 are local`() {
        assertKind(
            LocalNetworkHostKind.LOCAL_LITERAL,
            "169.254.0.0",
            "169.254.1.1",
            "169.254.255.255",
            "100.64.0.0",
            "100.64.1.1",
            "100.127.255.255",
            "224.0.0.0",
            "224.0.0.1",
            "239.255.255.255",
            "255.255.255.255",
            "0.0.0.0",
        )
        assertKind(
            LocalNetworkHostKind.PUBLIC_LITERAL,
            "169.253.255.255",
            "169.255.0.0",
            "100.63.255.255",
            "100.128.0.0",
            "223.255.255.255",
            "240.0.0.0",
        )
    }

    // --- IPv6 ranges & boundaries -------------------------------------------------------------

    @Test
    fun `IPv6 link-local ULA multicast and unspecified are local while global unicast is public`() {
        assertKind(
            LocalNetworkHostKind.LOCAL_LITERAL,
            "fe80::",
            "fe80::1",
            "fe80::1%wlan0",
            "[fe80::1]",
            "febf:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
            "fc00::",
            "fc00::1",
            "fd00::1",
            "fdff:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
            "ff00::",
            "ff02::1",
            "ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
            "FE80::1",
            "::",
        )
        assertKind(
            LocalNetworkHostKind.PUBLIC_LITERAL,
            "2001:db8::1",
            "2606:4700:4700::1111",
            "2001:4860:4860::8888",
            "fe7f:ffff::1",
            "fec0::1",
            "fbff:ffff::1",
            "2001:0db8:0000:0000:0000:0000:0000:0001",
        )
    }

    @Test
    fun `IPv4-mapped IPv6 literals follow the mapped IPv4 rules`() {
        assertKind(
            LocalNetworkHostKind.LOCAL_LITERAL,
            "::ffff:10.0.0.5",
            "::ffff:172.16.0.1",
            "::ffff:192.168.1.1",
            "::ffff:169.254.1.1",
            "::ffff:100.64.0.1",
            "::ffff:224.0.0.1",
            "::ffff:0.0.0.0",
            "::ffff:255.255.255.255",
        )
        assertKind(
            LocalNetworkHostKind.PUBLIC_LITERAL,
            "::ffff:8.8.8.8",
            "::ffff:198.51.100.1",
        )
        assertKind(
            LocalNetworkHostKind.LOOPBACK,
            "::ffff:127.0.0.1",
            "::ffff:127.255.255.255",
        )
    }

    // --- Malformed / ambiguous literals -------------------------------------------------------

    @Test
    fun `malformed IP-like literals are rejected safely and never public or loopback`() {
        val malformed = listOf(
            // Unbalanced / empty brackets.
            "[::1",
            "::1]",
            "[192.168.1.1",
            "192.168.1.1]",
            "[",
            "]",
            "[]",
            // Wrong IPv6 group count / compression forms.
            ":::",
            "1:2:3:4:5:6:7:8:9",
            "1:2:3:4:5:6:7:8:",
            "::1:2:3:4:5:6:7:8",
            "1::2::3",
            "1:2:3:4:5:6:7:8::",
            // Invalid characters / ranges / shapes.
            "::zzzz",
            "1:2:3:4:5:6:7:gggg",
            "gggg::1",
            "192.168.1.1x",
            "1.2.3.4.5",
            "1..2.3",
            ".1.2.3",
            "1.2.3.",
            "256.0.0.1",
            "999.1.1.1",
            "1.2.3.4:51820",
            "0x7f.0.0.1",
            "192.168.1.-1",
            "1.2.3.4 5",
        )
        for (host in malformed) {
            // Never throws; malformed literal-shaped input is deferred to the hostname path
            // (never parsed as a public or loopback literal).
            val kind = LocalNetworkPolicy.classifyHost(host)
            assertEquals(LocalNetworkHostKind.HOSTNAME, kind, "host=$host")
            assertFalse(LocalNetworkPolicy.isLoopbackHost(host), "isLoopbackHost($host)")
            assertFalse(LocalNetworkPolicy.isLocalNetworkLiteral(host), "isLocalNetworkLiteral($host)")
            assertFalse(LocalNetworkPolicy.hostRequiresPreResolutionPermission(host), "pre($host)")
            assertFalse(
                LocalNetworkPolicy.endpointRequiresLocalNetwork(listOf(host)),
                "no-resolution endpoint($host)",
            )
        }
    }

    @Test
    fun `ambiguous leading-zero dotted quads require permission and are never public or loopback`() {
        val ambiguous = listOf(
            "012.0.0.1",
            "010.0.0.1",
            "192.168.01.1",
            "127.0.0.01",
            "00.0.0.0",
            "001.002.003.004",
            "192.168.1.001",
        )
        for (host in ambiguous) {
            assertEquals(LocalNetworkHostKind.LOCAL_LITERAL, LocalNetworkPolicy.classifyHost(host), "host=$host")
            assertTrue(LocalNetworkPolicy.isLocalNetworkLiteral(host), "isLocalNetworkLiteral($host)")
            assertFalse(LocalNetworkPolicy.isLoopbackHost(host), "isLoopbackHost($host)")
            assertTrue(LocalNetworkPolicy.endpointRequiresLocalNetwork(listOf(host)), "endpoint($host)")
            assertEquals(
                LocalNetworkAccess.PERMISSION_REQUIRED,
                LocalNetworkPolicy.decide(listOf(host), enforcedMissing),
                "blocked($host)",
            )
            assertEquals(
                LocalNetworkAccess.ALLOWED,
                LocalNetworkPolicy.decide(listOf(host), enforcedGranted),
                "granted($host)",
            )
            assertEquals(
                LocalNetworkAccess.ALLOWED,
                LocalNetworkPolicy.decide(listOf(host), notEnforced),
                "not-enforced($host)",
            )
        }
        // Normal strict decimal literals are unaffected (valid zero octets stay valid).
        assertKind(
            LocalNetworkHostKind.PUBLIC_LITERAL,
            "12.0.0.1",
            "198.51.100.1",
        )
        assertKind(
            LocalNetworkHostKind.LOCAL_LITERAL,
            "0.0.0.0",
            "10.0.0.1",
            "192.168.1.1",
        )
        assertKind(LocalNetworkHostKind.LOOPBACK, "127.0.0.1")
    }

    // --- Hostnames / `.local` / deferred ------------------------------------------------------

    @Test
    fun `dot-local hostnames require pre-resolution permission regardless of case or trailing dot`() {
        assertKind(
            LocalNetworkHostKind.LOCAL_SUFFIX_HOSTNAME,
            "printer.local",
            "PRINTER.LOCAL",
            "printer.local.",
            "Printer.Local.",
            "my-host.local",
            "a.b.local",
        )
        for (host in listOf("printer.local", "PRINTER.LOCAL.", "a.b.local")) {
            assertTrue(LocalNetworkPolicy.hostRequiresPreResolutionPermission(host), "pre($host)")
            assertFalse(LocalNetworkPolicy.isLocalNetworkLiteral(host), "literal($host)")
            assertTrue(LocalNetworkPolicy.endpointRequiresLocalNetwork(listOf(host)), "endpoint($host)")
            assertEquals(
                LocalNetworkAccess.PERMISSION_REQUIRED,
                LocalNetworkPolicy.decide(listOf(host), enforcedMissing),
            )
            assertEquals(
                LocalNetworkAccess.ALLOWED,
                LocalNetworkPolicy.decide(listOf(host), enforcedGranted),
            )
            assertEquals(
                LocalNetworkAccess.ALLOWED,
                LocalNetworkPolicy.decide(listOf(host), notEnforced),
            )
        }
    }

    @Test
    fun `normal hostnames are deferred and never pre-resolution local`() {
        assertKind(
            LocalNetworkHostKind.HOSTNAME,
            "example.com",
            "vpn.example.net",
            "local",
            "foo.localdomain",
            "host.local.example.com",
        )
        for (host in listOf("example.com", "vpn.example.net", "local", "foo.localdomain")) {
            assertFalse(LocalNetworkPolicy.isLoopbackHost(host), "loopback($host)")
            assertFalse(LocalNetworkPolicy.isLocalNetworkLiteral(host), "literal($host)")
            assertFalse(LocalNetworkPolicy.hostRequiresPreResolutionPermission(host), "pre($host)")
            assertFalse(LocalNetworkPolicy.endpointRequiresLocalNetwork(listOf(host)), "no-resolution($host)")
        }
    }

    @Test
    fun `a deferred hostname requires permission only when a resolved literal is local`() {
        val hosts = listOf("Example.COM.", "vpn.example.net")
        assertTrue(
            LocalNetworkPolicy.endpointRequiresLocalNetwork(
                hosts,
                mapOf("example.com" to listOf("192.168.1.10")),
            ),
        )
        assertTrue(
            LocalNetworkPolicy.endpointRequiresLocalNetwork(
                hosts,
                mapOf("example.com" to listOf("203.0.113.9", "fd00::5")),
            ),
        )
        assertFalse(
            LocalNetworkPolicy.endpointRequiresLocalNetwork(
                hosts,
                mapOf("example.com" to listOf("203.0.113.9", "2606:4700::1")),
            ),
        )
        // A resolution to loopback is still exempt (loopback checked first).
        assertFalse(
            LocalNetworkPolicy.endpointRequiresLocalNetwork(
                hosts,
                mapOf("example.com" to listOf("127.0.0.1", "::1")),
            ),
        )
        // `.local` already requires permission even if it somehow resolved to a public address.
        assertTrue(
            LocalNetworkPolicy.endpointRequiresLocalNetwork(
                listOf("printer.local"),
                mapOf("printer.local" to listOf("203.0.113.9")),
            ),
        )
    }

    // --- PreparedTunnelSpec integration -------------------------------------------------------

    @Test
    fun `spec endpoint classification ignores tunnel-internal DNS servers`() {
        val publicWithLocalDns = buildSpec(endpoint = "198.51.100.1:51820", dns = "192.168.1.1")
        assertEquals(
            listOf("198.51.100.1"),
            LocalNetworkPolicy.peerEndpointHosts(publicWithLocalDns),
        )
        assertFalse(LocalNetworkPolicy.endpointRequiresLocalNetwork(publicWithLocalDns))

        val localLiteral = buildSpec(endpoint = "192.168.50.10:51820")
        assertTrue(LocalNetworkPolicy.endpointRequiresLocalNetwork(localLiteral))
        assertTrue(LocalNetworkPolicy.peerEndpointHosts(localLiteral).contains("192.168.50.10"))

        val ipv6Local = buildSpec(endpoint = "[fd00::42]:51820")
        assertTrue(LocalNetworkPolicy.endpointRequiresLocalNetwork(ipv6Local))
        assertTrue(LocalNetworkPolicy.peerEndpointHosts(ipv6Local).contains("fd00::42"))

        val localHostname = buildSpec(endpoint = "printer.local:51820")
        assertTrue(LocalNetworkPolicy.endpointRequiresLocalNetwork(localHostname))

        val deferredHostname = buildSpec(endpoint = "vpn.example.com:51820")
        assertFalse(LocalNetworkPolicy.endpointRequiresLocalNetwork(deferredHostname))
        assertTrue(
            LocalNetworkPolicy.endpointRequiresLocalNetwork(
                deferredHostname,
                mapOf("vpn.example.com" to listOf("10.1.2.3")),
            ),
        )
        assertFalse(
            LocalNetworkPolicy.endpointRequiresLocalNetwork(
                deferredHostname,
                mapOf("vpn.example.com" to listOf("203.0.113.7")),
            ),
        )
    }

    @Test
    fun `spec with multiple peers requires permission when any endpoint is local`() {
        val config = """
            [Interface]
            PrivateKey = $PRIVATE_KEY
            Address = 10.13.0.2/32
            DNS = 1.1.1.1

            [Peer]
            PublicKey = $PEER_PUBLIC_KEY
            AllowedIPs = 0.0.0.0/0, ::/0
            Endpoint = 198.51.100.1:51820

            [Peer]
            PublicKey = $PEER_PUBLIC_KEY
            AllowedIPs = 10.14.0.0/16
            Endpoint = 10.14.0.2:51820
        """.trimIndent()
        val canonical = ConfigProcessor.sanitizeAndParse(config).canonicalConfig
        val spec = ConfigProcessor.buildPreparedTunnelSpec(
            profileId = "p1",
            profileName = "Test",
            canonicalConfig = canonical,
            dnsOverride = "",
            mtuOverride = 0,
        )
        assertTrue(LocalNetworkPolicy.endpointRequiresLocalNetwork(spec))
        assertEquals(LocalNetworkAccess.PERMISSION_REQUIRED, LocalNetworkPolicy.decide(spec, enforcedMissing))
    }

    // --- Enforcement & decision matrices -------------------------------------------------------

    @Test
    fun `LNP is enforced only when both platform API and targetSdk are at least 37`() {
        assertTrue(LocalNetworkPolicy.isEnforced(platformSdk = 37, targetSdk = 37))
        assertTrue(LocalNetworkPolicy.isEnforced(platformSdk = 38, targetSdk = 37))
        assertTrue(LocalNetworkPolicy.isEnforced(platformSdk = 37, targetSdk = 38))
        assertTrue(LocalNetworkPolicy.isEnforced(platformSdk = 40, targetSdk = 40))

        assertFalse(LocalNetworkPolicy.isEnforced(platformSdk = 36, targetSdk = 37))
        assertFalse(LocalNetworkPolicy.isEnforced(platformSdk = 37, targetSdk = 36))
        assertFalse(LocalNetworkPolicy.isEnforced(platformSdk = 36, targetSdk = 36))
        assertFalse(LocalNetworkPolicy.isEnforced(platformSdk = 33, targetSdk = 37))
        assertFalse(LocalNetworkPolicy.isEnforced(platformSdk = 37, targetSdk = 1))
    }

    @Test
    fun `decision matrix covers required and every permission state`() {
        for (state in listOf(
            LocalNetworkPermissionState(enforced = true, granted = true),
            LocalNetworkPermissionState(enforced = true, granted = false),
            LocalNetworkPermissionState(enforced = false, granted = true),
            LocalNetworkPermissionState(enforced = false, granted = false),
        )) {
            assertEquals(
                LocalNetworkAccess.NOT_REQUIRED,
                LocalNetworkPolicy.decide(requiresLocalNetwork = false, permission = state),
                "not required under $state",
            )
        }
        assertEquals(LocalNetworkAccess.ALLOWED, LocalNetworkPolicy.decide(true, enforcedGranted))
        assertEquals(LocalNetworkAccess.PERMISSION_REQUIRED, LocalNetworkPolicy.decide(true, enforcedMissing))
        assertEquals(LocalNetworkAccess.ALLOWED, LocalNetworkPolicy.decide(true, notEnforced))
        assertEquals(
            LocalNetworkAccess.ALLOWED,
            LocalNetworkPolicy.decide(true, LocalNetworkPermissionState(enforced = false, granted = true)),
        )

        assertTrue(LocalNetworkPolicy.isBlocked(true, enforcedMissing))
        assertFalse(LocalNetworkPolicy.isBlocked(true, enforcedGranted))
        assertFalse(LocalNetworkPolicy.isBlocked(true, notEnforced))
        assertFalse(LocalNetworkPolicy.isBlocked(false, enforcedMissing))

        assertTrue(enforcedMissing.enforced && !enforcedMissing.granted)
        assertFalse(enforcedMissing.allowsLocalNetwork)
        assertTrue(enforcedGranted.allowsLocalNetwork)
        assertTrue(notEnforced.allowsLocalNetwork)
    }

    @Test
    fun `decide from spec and raw hosts honors loopback and resolution`() {
        val public = buildSpec(endpoint = "198.51.100.1:51820")
        assertEquals(LocalNetworkAccess.NOT_REQUIRED, LocalNetworkPolicy.decide(public, enforcedMissing))
        val local = buildSpec(endpoint = "10.0.0.5:51820")
        assertEquals(LocalNetworkAccess.PERMISSION_REQUIRED, LocalNetworkPolicy.decide(local, enforcedMissing))
        assertEquals(LocalNetworkAccess.ALLOWED, LocalNetworkPolicy.decide(local, enforcedGranted))
        assertEquals(LocalNetworkAccess.ALLOWED, LocalNetworkPolicy.decide(local, notEnforced))

        assertEquals(
            LocalNetworkAccess.NOT_REQUIRED,
            LocalNetworkPolicy.decide(listOf("127.0.0.1", "::1"), enforcedMissing),
        )
        assertEquals(
            LocalNetworkAccess.PERMISSION_REQUIRED,
            LocalNetworkPolicy.decide(
                hosts = listOf("vpn.example.com"),
                permission = enforcedMissing,
                resolvedAddresses = mapOf("vpn.example.com" to listOf("192.168.1.44")),
            ),
        )
        assertEquals(
            LocalNetworkAccess.NOT_REQUIRED,
            LocalNetworkPolicy.decide(
                hosts = listOf("vpn.example.com"),
                permission = enforcedMissing,
                resolvedAddresses = mapOf("vpn.example.com" to listOf("203.0.113.44")),
            ),
        )
    }
}
