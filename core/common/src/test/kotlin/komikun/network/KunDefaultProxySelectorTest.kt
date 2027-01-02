// SPDX-License-Identifier: Apache-2.0
package komikun.network

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class KunDefaultProxySelectorTest {

    private val relayHost = KunDefaultProxySelector.LOOPBACK_HOST
    private val relayPort = 43210

    private fun systemProxy(): Proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("corp.proxy.example", 3128))

    private fun recordingSelector(proxies: List<Proxy> = listOf(systemProxy())) = object : ProxySelector() {
        val selectedUris = mutableListOf<URI?>()
        val failedUris = mutableListOf<URI?>()

        override fun select(uri: URI?): List<Proxy> {
            selectedUris += uri
            return proxies
        }

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
            failedUris += uri
        }
    }

    private fun provider(decision: KunDefaultProxyDecision) = KunDefaultProxyDecisionProvider { decision }

    @AfterEach
    fun cleanup() {
        KunDefaultProxySelector.uninstall()
    }

    @Test
    fun `install is stable, captures the previous selector once and updates the provider without nesting`() {
        val saved = ProxySelector.getDefault()
        val previous = recordingSelector()
        ProxySelector.setDefault(previous)
        try {
            val first = provider(KunDefaultProxyDecision.DelegateSystem)
            KunDefaultProxySelector.install(first)
            assertTrue(KunDefaultProxySelector.isInstalled())
            val wrapper = ProxySelector.getDefault()
            assertNotNull(wrapper)
            assertFalse(wrapper === previous)
            assertEquals(listOf(systemProxy()), wrapper!!.select(URI("https://example.com/")))

            // Repeated install replaces the provider only: the wrapper object identity is stable
            // and the previous selector is still the captured one (not the wrapper).
            val second = provider(KunDefaultProxyDecision.Proxy(relayHost, relayPort))
            KunDefaultProxySelector.install(second)
            assertSame(wrapper, ProxySelector.getDefault())
            assertEquals(
                listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress(relayHost, relayPort))),
                wrapper.select(URI("https://example.com/")),
            )

            // First selection delegated to `previous` exactly once, not through a nested wrapper.
            assertEquals(1, previous.selectedUris.size)
        } finally {
            KunDefaultProxySelector.uninstall()
            ProxySelector.setDefault(saved)
        }
    }

    @Test
    fun `uninstall restores the previous selector only when it still owns the default and expected matches`() {
        val saved = ProxySelector.getDefault()
        val previous = recordingSelector()
        ProxySelector.setDefault(previous)
        try {
            val provider = provider(KunDefaultProxyDecision.DelegateSystem)
            KunDefaultProxySelector.install(provider)
            val wrapper = ProxySelector.getDefault()

            // A stale uninstall with a different provider keeps the wrapper and provider.
            KunDefaultProxySelector.uninstall(provider(KunDefaultProxyDecision.Fail))
            assertSame(wrapper, ProxySelector.getDefault())
            assertTrue(KunDefaultProxySelector.isInstalled())

            KunDefaultProxySelector.uninstall(provider)
            assertSame(previous, ProxySelector.getDefault())
            assertFalse(KunDefaultProxySelector.isInstalled())
            assertEquals(listOf(systemProxy()), ProxySelector.getDefault()!!.select(URI("https://example.com/")))
        } finally {
            KunDefaultProxySelector.uninstall()
            ProxySelector.setDefault(saved)
        }
    }

    @Test
    fun `uninstall does not overwrite a foreign selector installed after this wrapper`() {
        val saved = ProxySelector.getDefault()
        val previous = recordingSelector()
        ProxySelector.setDefault(previous)
        try {
            KunDefaultProxySelector.install(provider(KunDefaultProxyDecision.DelegateSystem))
            val foreign = recordingSelector(emptyList())
            ProxySelector.setDefault(foreign)

            KunDefaultProxySelector.uninstall()

            assertSame(foreign, ProxySelector.getDefault())
            assertFalse(KunDefaultProxySelector.isInstalled())
        } finally {
            KunDefaultProxySelector.uninstall()
            ProxySelector.setDefault(saved)
        }
    }

    @Test
    fun `delegate decision follows the previous selector and normalizes empty selection to NO_PROXY`() {
        val saved = ProxySelector.getDefault()
        val previous = recordingSelector(listOf(systemProxy()))
        ProxySelector.setDefault(previous)
        try {
            KunDefaultProxySelector.install(provider(KunDefaultProxyDecision.DelegateSystem))
            val wrapper = ProxySelector.getDefault()!!

            assertEquals(listOf(systemProxy()), wrapper.select(URI("http://example.com/")))
            assertEquals(
                listOf(systemProxy()),
                wrapper.select(URI("https://example.com/path?q=1")),
            )
        } finally {
            KunDefaultProxySelector.uninstall()
            ProxySelector.setDefault(saved)
        }
    }

    @Test
    fun `delegate decision returns NO_PROXY when the previous selector returns nothing or is absent`() {
        val saved = ProxySelector.getDefault()
        ProxySelector.setDefault(recordingSelector(emptyList()))
        try {
            KunDefaultProxySelector.install(provider(KunDefaultProxyDecision.DelegateSystem))
            val wrapper = ProxySelector.getDefault()!!
            assertEquals(listOf(Proxy.NO_PROXY), wrapper.select(URI("https://example.com/")))
        } finally {
            KunDefaultProxySelector.uninstall()
        }
        // Previous selector null (captured when the default was unset) also delegates to NO_PROXY.
        ProxySelector.setDefault(null)
        try {
            KunDefaultProxySelector.install(provider(KunDefaultProxyDecision.DelegateSystem))
            val wrapper = ProxySelector.getDefault()!!
            assertEquals(listOf(Proxy.NO_PROXY), wrapper.select(URI("https://example.com/")))
        } finally {
            KunDefaultProxySelector.uninstall()
            ProxySelector.setDefault(saved)
        }
    }

    @Test
    fun `proxy decision returns exactly one HTTP proxy for the loopback relay`() {
        val saved = ProxySelector.getDefault()
        ProxySelector.setDefault(recordingSelector())
        try {
            KunDefaultProxySelector.install(provider(KunDefaultProxyDecision.Proxy(relayHost, relayPort)))
            val selected = ProxySelector.getDefault()!!.select(URI("https://example.com/"))

            assertEquals(1, selected.size)
            val proxy = selected.single()
            assertEquals(Proxy.Type.HTTP, proxy.type())
            val address = proxy.address() as InetSocketAddress
            assertEquals(relayHost, address.hostString)
            assertEquals(relayPort, address.port)
            assertFalse(selected.contains(Proxy.NO_PROXY))
        } finally {
            KunDefaultProxySelector.uninstall()
            ProxySelector.setDefault(saved)
        }
    }

    @Test
    fun `fail decision returns exactly one dead loopback HTTP proxy and never falls back to direct`() {
        val saved = ProxySelector.getDefault()
        val previous = recordingSelector()
        ProxySelector.setDefault(previous)
        try {
            KunDefaultProxySelector.install(provider(KunDefaultProxyDecision.Fail))
            val selected = ProxySelector.getDefault()!!.select(URI("https://example.com/"))

            assertEquals(1, selected.size)
            val proxy = selected.single()
            assertEquals(Proxy.Type.HTTP, proxy.type())
            val address = proxy.address() as InetSocketAddress
            assertEquals(KunDefaultProxySelector.LOOPBACK_HOST, address.hostString)
            assertEquals(KunDefaultProxySelector.DEAD_PORT, address.port)
            assertFalse(selected.contains(Proxy.NO_PROXY))
            assertTrue(previous.selectedUris.isEmpty(), "FAIL must not consult the previous selector")
        } finally {
            KunDefaultProxySelector.uninstall()
            ProxySelector.setDefault(saved)
        }
    }

    @Test
    fun `invalid provider proxy values and provider exceptions fail closed to the dead proxy`() {
        val saved = ProxySelector.getDefault()
        ProxySelector.setDefault(recordingSelector())
        try {
            val cases = listOf(
                KunDefaultProxyDecision.Proxy("evil.example", 8080),
                KunDefaultProxyDecision.Proxy(relayHost, 0),
                KunDefaultProxyDecision.Proxy(relayHost, 65536),
            )
            for (decision in cases) {
                KunDefaultProxySelector.uninstall()
                KunDefaultProxySelector.install(provider(decision))
                val selected = ProxySelector.getDefault()!!.select(URI("http://example.com/"))
                val address = selected.single().address() as InetSocketAddress
                assertEquals(KunDefaultProxySelector.LOOPBACK_HOST, address.hostString, "$decision")
                assertEquals(KunDefaultProxySelector.DEAD_PORT, address.port, "$decision")
            }

            KunDefaultProxySelector.uninstall()
            KunDefaultProxySelector.install(KunDefaultProxyDecisionProvider { throw IllegalStateException("boom") })
            val selected = ProxySelector.getDefault()!!.select(URI("http://example.com/"))
            assertEquals(KunDefaultProxySelector.DEAD_PORT, (selected.single().address() as InetSocketAddress).port)
        } finally {
            KunDefaultProxySelector.uninstall()
            ProxySelector.setDefault(saved)
        }
    }

    @Test
    fun `unsupported schemes delegate and a null URI is an IllegalArgumentException`() {
        val saved = ProxySelector.getDefault()
        val previous = recordingSelector(listOf(systemProxy()))
        ProxySelector.setDefault(previous)
        try {
            val provider = provider(KunDefaultProxyDecision.Fail)
            KunDefaultProxySelector.install(provider)
            val wrapper = ProxySelector.getDefault()!!

            for (uri in listOf("ftp://example.com/", "file:///tmp/x", "ws://example.com/", "wss://example.com/")) {
                assertEquals(listOf(systemProxy()), wrapper.select(URI(uri)), uri)
            }
            assertEquals(4, previous.selectedUris.size)

            assertThrows(IllegalArgumentException::class.java) { wrapper.select(null) }
        } finally {
            KunDefaultProxySelector.uninstall()
            ProxySelector.setDefault(saved)
        }
    }

    @Test
    fun `connectFailed is forwarded only for system-delegated results`() {
        val saved = ProxySelector.getDefault()
        val previous = recordingSelector()
        ProxySelector.setDefault(previous)
        try {
            var decision: KunDefaultProxyDecision = KunDefaultProxyDecision.DelegateSystem
            KunDefaultProxySelector.install(KunDefaultProxyDecisionProvider { decision })
            val wrapper = ProxySelector.getDefault()!!
            val uri = URI("https://example.com/")

            wrapper.connectFailed(uri, null, IOException("system"))
            assertEquals(listOf(uri), previous.failedUris)

            decision = KunDefaultProxyDecision.Proxy(relayHost, relayPort)
            wrapper.connectFailed(uri, null, IOException("relay"))
            decision = KunDefaultProxyDecision.Fail
            wrapper.connectFailed(uri, null, IOException("dead"))
            assertEquals(1, previous.failedUris.size, "relay/dead failures must stay internal")

            // Unsupported scheme still delegates the diagnostic.
            val ftp = URI("ftp://example.com/")
            wrapper.connectFailed(ftp, null, IOException("ftp"))
            assertEquals(listOf(uri, ftp), previous.failedUris)
        } finally {
            KunDefaultProxySelector.uninstall()
            ProxySelector.setDefault(saved)
        }
    }

    @Test
    fun `system selector ignores the vpn wrapper but keeps the real previous system proxy`() {
        val saved = ProxySelector.getDefault()
        val mutableProxies = mutableListOf<Proxy>(systemProxy())
        val previous = object : ProxySelector() {
            override fun select(uri: URI?): List<Proxy> = mutableProxies.toList()
            override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
        }
        ProxySelector.setDefault(previous)
        try {
            KunDefaultProxySelector.install(provider(KunDefaultProxyDecision.Proxy(relayHost, relayPort)))
            val wrapper = ProxySelector.getDefault()!!
            // The VPN wrapper is active and selects the relay...
            assertEquals(relayPort, (wrapper.select(URI("https://example.com/")).single().address() as InetSocketAddress).port)
            // ...but system selection still returns the real system proxy, live.
            assertEquals(listOf(systemProxy()), KunDefaultProxySelector.selectSystemProxies(URI("https://example.com/")))
            val system = KunDefaultProxySelector.systemProxySelector()
            assertEquals(listOf(systemProxy()), system.select(URI("https://example.com/")))

            val changed = Proxy(Proxy.Type.HTTP, InetSocketAddress("corp2.proxy.example", 3129))
            mutableProxies.clear()
            mutableProxies += changed
            assertEquals(listOf(changed), KunDefaultProxySelector.selectSystemProxies(URI("https://example.com/")))
            assertEquals(listOf(changed), system.select(URI("https://example.com/")))
        } finally {
            KunDefaultProxySelector.uninstall()
            ProxySelector.setDefault(saved)
        }
    }

    @Test
    fun `system selector reports NO_PROXY when only the vpn wrapper would proxy`() {
        val saved = ProxySelector.getDefault()
        ProxySelector.setDefault(recordingSelector(emptyList()))
        try {
            KunDefaultProxySelector.install(provider(KunDefaultProxyDecision.Proxy(relayHost, relayPort)))
            // A relay-selecting wrapper must not look like a system proxy to detection code.
            assertEquals(listOf(Proxy.NO_PROXY), KunDefaultProxySelector.selectSystemProxies(URI("https://example.com/")))
            assertEquals(
                listOf(Proxy.NO_PROXY),
                KunDefaultProxySelector.systemProxySelector().select(URI("https://example.com/")),
            )
        } finally {
            KunDefaultProxySelector.uninstall()
            ProxySelector.setDefault(saved)
        }
    }

    @Test
    fun `wrapper identity is stable across runtime toggles and concurrent updates are safe`() {
        val saved = ProxySelector.getDefault()
        ProxySelector.setDefault(recordingSelector())
        try {
            val delegate = KunDefaultProxyDecisionProvider { KunDefaultProxyDecision.DelegateSystem }
            KunDefaultProxySelector.install(delegate)
            val wrapper = ProxySelector.getDefault()!!
            repeat(10) {
                KunDefaultProxySelector.install(delegate)
                assertSame(wrapper, ProxySelector.getDefault())
            }

            val liveProvider = AtomicReference<KunDefaultProxyDecision>(
                KunDefaultProxyDecision.Proxy(relayHost, relayPort),
            )
            KunDefaultProxySelector.install(KunDefaultProxyDecisionProvider { liveProvider.get() })
            val uri = URI("https://example.com/")
            val latch = CountDownLatch(2)
            val failures = AtomicReference<Throwable?>(null)
            val toggler = Thread {
                try {
                    repeat(500) {
                        liveProvider.set(
                            if (it % 2 == 0) {
                                KunDefaultProxyDecision.Proxy(relayHost, relayPort)
                            } else {
                                KunDefaultProxyDecision.Fail
                            },
                        )
                    }
                } catch (t: Throwable) {
                    failures.compareAndSet(null, t)
                } finally {
                    latch.countDown()
                }
            }
            val reader = Thread {
                try {
                    repeat(500) {
                        val proxies = wrapper.select(uri)
                        assertTrue(proxies.size == 1, "always exactly one proxy")
                        val proxy = proxies.single()
                        assertTrue(proxy.type() == Proxy.Type.HTTP)
                        val port = (proxy.address() as InetSocketAddress).port
                        assertTrue(port == relayPort || port == KunDefaultProxySelector.DEAD_PORT)
                    }
                } catch (t: Throwable) {
                    failures.compareAndSet(null, t)
                } finally {
                    latch.countDown()
                }
            }
            toggler.start()
            reader.start()
            assertTrue(latch.await(10, TimeUnit.SECONDS), "concurrent select/update finished")
            failures.get()?.let { throw AssertionError("concurrent selector failure", it) }
        } finally {
            KunDefaultProxySelector.uninstall()
            ProxySelector.setDefault(saved)
        }
    }
}
