// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.routing

import komikun.network.KunDefaultProxyDecision
import komikun.network.KunDefaultProxyDecisionProvider
import komikun.network.KunDefaultProxySelector
import komikun.vpn.tunnel.ProxyEndpointStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

class KunFixedRouteProxySelectorTest {

    private class MutableSystemSelector(
        var selected: Proxy,
    ) : ProxySelector() {
        val connectFailures = mutableListOf<IOException>()

        override fun select(uri: URI?): List<Proxy> = listOf(selected)

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
            if (ioe != null) connectFailures += ioe
        }
    }

    @Test
    fun `direct selector delegates live to the system selector and forwards connectFailed`() {
        val previous = ProxySelector.getDefault()
        val first = Proxy(Proxy.Type.HTTP, InetSocketAddress("corp.proxy.example", 3128))
        val second = Proxy(Proxy.Type.HTTP, InetSocketAddress("corp2.proxy.example", 3129))
        val system = MutableSystemSelector(first)
        ProxySelector.setDefault(system)
        try {
            val selector = KunFixedRouteProxySelector.direct()
            val other = KunFixedRouteProxySelector.direct()
            assertNotSame(selector, other)
            assertNotSame(KunDefaultProxySelector.systemProxySelector(), selector)

            val uri = URI("https://example.com")
            assertEquals(listOf(first), selector.select(uri))
            // Live delegation: the system selector's later answer is honored, never a snapshot.
            system.selected = second
            assertEquals(listOf(second), selector.select(uri))

            val failure = IOException("connect failed")
            selector.connectFailed(uri, null, failure)
            assertEquals(listOf(failure), system.connectFailures)
        } finally {
            ProxySelector.setDefault(previous)
        }
    }

    @Test
    fun `direct selector ignores the installed VPN wrapper and keeps the system proxy`() {
        val previous = ProxySelector.getDefault()
        val systemProxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("corp.proxy.example", 3128))
        val relayProxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 43210))
        val system = MutableSystemSelector(systemProxy)
        ProxySelector.setDefault(system)
        var decision: KunDefaultProxyDecision = KunDefaultProxyDecision.Proxy("127.0.0.1", 43210)
        val provider = KunDefaultProxyDecisionProvider { decision }
        KunDefaultProxySelector.install(provider)
        try {
            val selector = KunFixedRouteProxySelector.direct()
            val uri = URI("https://example.com")
            // Sanity: the process default wrapper selects the VPN relay.
            assertEquals(listOf(relayProxy), ProxySelector.getDefault()!!.select(uri))
            assertEquals(listOf(systemProxy), selector.select(uri))

            decision = KunDefaultProxyDecision.Fail
            assertEquals(listOf(systemProxy), selector.select(uri))
        } finally {
            KunDefaultProxySelector.uninstall(provider)
            ProxySelector.setDefault(previous)
        }
    }

    @Test
    fun `fixed and dead selectors return exactly one proxy and never forward connectFailed`() {
        val previous = ProxySelector.getDefault()
        val system = MutableSystemSelector(
            Proxy(Proxy.Type.HTTP, InetSocketAddress("corp.proxy.example", 3128)),
        )
        ProxySelector.setDefault(system)
        try {
            val uri = URI("https://example.com")
            val expectedEndpoint = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 18080))
            val expectedDead = Proxy(
                Proxy.Type.HTTP,
                InetSocketAddress(ProxyEndpointStore.HOST, 1),
            )
            val fixed = KunFixedRouteProxySelector.fixedHttpProxy("127.0.0.1", 18080)
            val dead = KunFixedRouteProxySelector.dead()

            assertEquals(listOf(expectedEndpoint), fixed.select(uri))
            assertEquals(listOf(expectedDead), dead.select(uri))
            assertEquals(
                listOf(expectedDead),
                KunFixedRouteProxySelector.fixedHttpProxy("127.0.0.1", 0).select(uri),
            )
            assertEquals(
                listOf(expectedDead),
                KunFixedRouteProxySelector.fixedHttpProxy("192.0.2.1", 18080).select(uri),
            )
            assertEquals(
                listOf(expectedDead),
                KunFixedRouteProxySelector.fixedHttpProxy(null, null).select(uri),
            )
            assertFalse(fixed.select(uri).isEmpty())
            assertFalse(dead.select(uri).isEmpty())
            assertFalse(dead.select(uri).single() === Proxy.NO_PROXY)
            assertNotSame(dead, KunFixedRouteProxySelector.dead())
            assertNotSame(fixed, KunFixedRouteProxySelector.fixedHttpProxy("127.0.0.1", 18080))

            val failure = IOException("connect failed")
            fixed.connectFailed(uri, null, failure)
            dead.connectFailed(uri, null, failure)
            KunFixedRouteProxySelector.fixedHttpProxy(null, null).connectFailed(uri, null, failure)
            assertTrue(system.connectFailures.isEmpty(), "fixed/dead routes must not leak to system")
        } finally {
            ProxySelector.setDefault(previous)
        }
    }

    @Test
    fun `all selector variants reject a null URI`() {
        assertThrows(IllegalArgumentException::class.java) {
            KunFixedRouteProxySelector.direct().select(null)
        }
        assertThrows(IllegalArgumentException::class.java) {
            KunFixedRouteProxySelector.fixedHttpProxy("127.0.0.1", 18080).select(null)
        }
        assertThrows(IllegalArgumentException::class.java) {
            KunFixedRouteProxySelector.dead().select(null)
        }
    }
}
