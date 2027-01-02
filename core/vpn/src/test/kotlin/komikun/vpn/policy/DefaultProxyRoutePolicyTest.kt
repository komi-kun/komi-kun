// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.policy

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI

class DefaultProxyRoutePolicyTest {

    private val relay = ExtensionRelayEndpoint("127.0.0.1", 43210)
    private val publicUri = URI("https://example.com/path?q=1")

    private fun resolve(
        uri: URI? = publicUri,
        featureEnabled: Boolean = true,
        activeProfileId: String = "p1",
        tunnelUp: Boolean = true,
        relayEndpoint: ExtensionRelayEndpoint? = relay,
    ): DefaultProxyRoute = DefaultProxyRoutePolicy.resolve(
        uri = uri,
        featureEnabled = featureEnabled,
        activeProfileId = activeProfileId,
        tunnelUpForActiveProfile = tunnelUp,
        relayEndpoint = relayEndpoint,
    )

    @Test
    fun `feature off or direct route delegates to the system selector`() {
        assertEquals(
            DefaultProxyRoute.DelegateSystem,
            resolve(featureEnabled = false, tunnelUp = false, relayEndpoint = null),
        )
        // Feature off delegates even if stale inputs claim a tunnel and relay are available.
        assertEquals(
            DefaultProxyRoute.DelegateSystem,
            resolve(featureEnabled = false, tunnelUp = true, relayEndpoint = relay),
        )
    }

    @Test
    fun `armed feature with no active profile fails closed even with a relay`() {
        assertEquals(
            DefaultProxyRoute.Fail,
            resolve(activeProfileId = "", tunnelUp = false, relayEndpoint = relay),
        )
        assertEquals(
            DefaultProxyRoute.Fail,
            resolve(activeProfileId = "   ", tunnelUp = false, relayEndpoint = relay),
        )
    }

    @Test
    fun `proxy route requires the tunnel UP for the active profile and a bound relay endpoint`() {
        assertEquals(
            DefaultProxyRoute.Proxy("127.0.0.1", 43210),
            resolve(tunnelUp = true, relayEndpoint = relay),
        )
        // Tunnel not UP (selector never starts it): fail closed, never downgrade to direct.
        assertEquals(
            DefaultProxyRoute.Fail,
            resolve(tunnelUp = false, relayEndpoint = relay),
        )
        // Tunnel UP but no bound relay endpoint: fail closed.
        assertEquals(
            DefaultProxyRoute.Fail,
            resolve(tunnelUp = true, relayEndpoint = null),
        )
        // Both missing: fail closed.
        assertEquals(
            DefaultProxyRoute.Fail,
            resolve(tunnelUp = false, relayEndpoint = null),
        )
    }

    @Test
    fun `only http and https are routed, other schemes and null delegate`() {
        assertEquals(DefaultProxyRoute.DelegateSystem, resolve(uri = null))
        for (value in listOf("ftp://example.com/", "file:///tmp/a", "ws://example.com/", "wss://example.com/")) {
            assertEquals(DefaultProxyRoute.DelegateSystem, resolve(uri = URI(value)), value)
        }
        // Hostless http URI delegates rather than failing a malformed authority.
        assertEquals(DefaultProxyRoute.DelegateSystem, resolve(uri = URI("http:///x")))
    }

    @Test
    fun `loopback local and local-suffix destinations delegate to the system selector`() {
        val localUris = listOf(
            "http://127.0.0.1:8080/",
            "http://127.1.2.3/",
            "http://[::1]/",
            "http://[::ffff:127.0.0.1]/",
            "http://localhost/",
            "http://foo.localhost/",
            "http://10.0.0.5/",
            "http://172.16.1.1/",
            "http://172.31.255.1/",
            "http://192.168.1.10/",
            "http://169.254.1.1/",
            "http://100.64.0.1/",
            "http://0.0.0.0/",
            "http://[fe80::1]/",
            "http://[fd00::1]/",
            "http://[ff02::1]/",
            "http://nas.local/",
            "http://printer.LOCAL./",
            // Ambiguous leading-zero dotted quads are conservatively local.
            "http://012.0.0.1/",
        )
        for (value in localUris) {
            assertEquals(
                DefaultProxyRoute.DelegateSystem,
                resolve(uri = URI(value)),
                "local destination must not touch the tunnel: $value",
            )
            // Excluded even while the armed feature would otherwise fail closed.
            assertEquals(
                DefaultProxyRoute.DelegateSystem,
                resolve(uri = URI(value), activeProfileId = "", tunnelUp = false, relayEndpoint = null),
                value,
            )
        }
    }

    @Test
    fun `public literal and hostname destinations follow the app-default route`() {
        for (value in listOf(
            "http://1.1.1.1/",
            "https://8.8.8.8:8443/",
            "https://[2606:4700:4700::1111]/",
            "https://example.com/",
            "https://sub.example.org:443/x",
        )) {
            assertEquals(
                DefaultProxyRoute.Proxy("127.0.0.1", 43210),
                resolve(uri = URI(value)),
                value,
            )
        }
        // A malformed authority has no URI host: it delegates rather than failing open/closed
        // (the selector wrapper then follows system selection), and a malformed IP-like host
        // string is not classified as local by the pure classifier.
        assertEquals(
            DefaultProxyRoute.DelegateSystem,
            resolve(uri = URI("http://999.999.999.999/")),
        )
        assertEquals(
            DefaultProxyRoute.DelegateSystem,
            resolve(uri = URI("http://999.999.999.999/"), tunnelUp = false),
        )
        assertFalse(DefaultProxyRoutePolicy.isLocalOrLoopbackHost("999.999.999.999"))
    }

    @Test
    fun `local host classification matches the LNP host kinds`() {
        assertTrue(DefaultProxyRoutePolicy.isLocalOrLoopbackHost("127.0.0.1"))
        assertTrue(DefaultProxyRoutePolicy.isLocalOrLoopbackHost("::1"))
        assertTrue(DefaultProxyRoutePolicy.isLocalOrLoopbackHost("localhost"))
        assertTrue(DefaultProxyRoutePolicy.isLocalOrLoopbackHost("x.local"))
        assertTrue(DefaultProxyRoutePolicy.isLocalOrLoopbackHost("192.168.1.1"))
        assertTrue(DefaultProxyRoutePolicy.isLocalOrLoopbackHost("fe80::1"))
        assertFalse(DefaultProxyRoutePolicy.isLocalOrLoopbackHost("1.1.1.1"))
        assertFalse(DefaultProxyRoutePolicy.isLocalOrLoopbackHost("example.com"))
        assertFalse(DefaultProxyRoutePolicy.isLocalOrLoopbackHost("2606:4700::1"))
    }
}
