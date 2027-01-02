// SPDX-License-Identifier: Apache-2.0
// KUN -->
package eu.kanade.tachiyomi.network

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import komikun.network.KunDefaultProxyDecision
import komikun.network.KunDefaultProxyDecisionProvider
import komikun.network.KunDefaultProxySelector
import komikun.network.KunNetworkRouting
import komikun.network.KunNetworkRoutingProvider
import komikun.network.KunRouteAction
import komikun.network.KunRouteInfo
import komikun.network.KunRouteScope
import komikun.network.KunRouteTarget
import komikun.network.KunSessionLeaseType
import komikun.network.KunWebViewSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import okhttp3.Authenticator
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.dnsoverhttps.DnsOverHttps
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.DictionaryOcrPreferences
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

/**
 * Regression guard for the DoH bootstrap clients built inside [NetworkHelper.clientBuilder]:
 * those helper clients are constructed from the builder BEFORE `KunNetworkRouting.scopeClient`
 * runs, so without an explicit selector they captured the in-app VPN's process-default
 * ProxySelector wrapper and could route DNS through the extension wrapper (dead proxy when the
 * tunnel is not UP, or the tunnel when it is) regardless of the outer route.
 */
class NetworkHelperDohProxyTest {

    companion object {
        // NetworkHelper adds WebViewProxy.okHttpAddressRecorder, which initializes the Android
        // WebViewProxy object (Handler/Looper) at class load; stub those Android pieces for the JVM.
        @JvmStatic
        @BeforeAll
        fun stubMainLooper() {
            mockkStatic(Looper::class)
            every { Looper.getMainLooper() } returns mockk(relaxed = true)
            mockkConstructor(Handler::class)
        }

        @JvmStatic
        @AfterAll
        fun clearStubs() {
            unmockkAll()
        }
    }

    private val savedDefault: ProxySelector? = ProxySelector.getDefault()
    private val tempDir: File = File(System.getProperty("java.io.tmpdir"), "network-helper-test-${System.nanoTime()}")

    @AfterEach
    fun cleanup() {
        KunNetworkRouting.uninstall()
        KunDefaultProxySelector.uninstall()
        ProxySelector.setDefault(savedDefault)
        tempDir.deleteRecursively()
    }

    private class RecordingSystemSelector : ProxySelector() {
        override fun select(uri: URI?): List<Proxy> = listOf(Proxy.NO_PROXY)

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: java.io.IOException?) = Unit
    }

    /** A fresh direct selector that delegates live to the underlying system selector. */
    private class UniqueDirectProxySelector : ProxySelector() {
        private val delegate = KunDefaultProxySelector.systemProxySelector()

        override fun select(uri: URI?): List<Proxy> = delegate.select(uri)

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: java.io.IOException?) =
            delegate.connectFailed(uri, sa, ioe)
    }

    /** A fresh fixed-proxy selector pinned to one HTTP proxy (or the dead placeholder). */
    private class UniqueFixedProxySelector(private val proxy: Proxy) : ProxySelector() {
        override fun select(uri: URI?): List<Proxy> = listOf(proxy)

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: java.io.IOException?) = Unit
    }

    /**
     * Mirrors the real `KunRoutedClientFactory` shape (which lives in `:core:vpn` and is not on
     * this module's test classpath): every configure call installs a NEW unique selector carrying
     * the route decision (`proxy(null)`, never an explicit OkHttp proxy, so OkHttp keeps the
     * selector instead of swapping in the shared `NullProxySelector`), resets the authenticator,
     * uses a fresh connection pool and disables the cache on proxy/fail routes. A fake using the
     * old explicit-`builder.proxy(...)`/shared-system-selector shape would let a regression in the
     * outer client pass this test.
     */
    private class FakeRoutingProvider(private val action: KunRouteAction) : KunNetworkRoutingProvider {
        val selectors = mutableListOf<ProxySelector>()

        override fun configureClient(builder: OkHttpClient.Builder, scope: KunRouteScope): OkHttpClient.Builder {
            builder.proxy(null)
            return when (action) {
                KunRouteAction.DIRECT -> builder.apply {
                    proxyAuthenticator(Authenticator.NONE)
                    val selector = UniqueDirectProxySelector()
                    selectors += selector
                    proxySelector(selector)
                    connectionPool(ConnectionPool())
                }

                KunRouteAction.PROXY,
                KunRouteAction.FAIL,
                -> {
                    val port = if (action == KunRouteAction.PROXY) 6500 else 1
                    val fixed = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port))
                    builder.apply {
                        proxyAuthenticator(Authenticator.NONE)
                        val selector = UniqueFixedProxySelector(fixed)
                        selectors += selector
                        proxySelector(selector)
                        connectionPool(ConnectionPool())
                        cache(null)
                    }
                }
            }
        }

        override fun routingToken(scope: KunRouteScope): Long = 7L

        override fun sourceRoute(sourceId: Long): KunRouteInfo = KunRouteInfo(action)

        override fun appRoute(): KunRouteInfo = KunRouteInfo(action)

        override fun targetRoute(target: KunRouteTarget): KunRouteInfo = KunRouteInfo(action)

        override suspend fun acquireSessionLease(type: KunSessionLeaseType, sourceId: Long?) =
            komikun.network.KunLease.Noop

        override suspend fun acquireKeepAliveLease(type: KunSessionLeaseType, sourceId: Long?) =
            komikun.network.KunLease.Noop

        override fun isTunnelRouteRequiredForSource(sourceId: Long): Boolean = false

        override fun isSystemVpnActive(): Boolean = false

        override suspend fun acquireWebViewSession(sourceId: Long?): KunWebViewSession = KunWebViewSession.Noop

        override fun webViewRoute(sourceId: Long?): KunRouteInfo = KunRouteInfo(action)
    }

    private fun networkHelper(): NetworkHelper {
        tempDir.mkdirs()
        val context = mockk<Context>(relaxed = true) {
            every { cacheDir } returns tempDir
        }
        val store = InMemoryPreferenceStore()
        val dohPref = store.getInt("doh_provider", PREF_DOH_GOOGLE).apply { set(PREF_DOH_GOOGLE) }
        val redactPref = store.getBoolean("redact_sensitive_headers", false)
        val preferences = mockk<NetworkPreferences>()
        every { preferences.dohProvider } returns dohPref
        every { preferences.redactSensitiveHeaders } returns redactPref
        return NetworkHelper(
            scope = CoroutineScope(Dispatchers.Unconfined),
            context = context,
            preferences = preferences,
            dictionaryOcrPreferences = DictionaryOcrPreferences(InMemoryPreferenceStore()),
        )
    }

    private fun assertDohChildIgnoresVpnWrapper(client: OkHttpClient, vpnProxy: Proxy) {
        val dns = client.dns as DnsOverHttps
        val dohClient = dns.client
        assertSame(
            KunDefaultProxySelector.systemProxySelector(),
            dohClient.proxySelector,
            "the DoH bootstrap client must use the captured underlying system selector",
        )
        val selected = dohClient.proxySelector.select(URI("https://dns.google/dns-query"))
        assertEquals(listOf(Proxy.NO_PROXY), selected, "DoH bootstrap must not select the VPN wrapper proxy")
        check(vpnProxy !in selected) { "DoH bootstrap selected through the VPN wrapper: $selected" }
    }

    @Test
    fun `NetworkHelper DoH client never captures the VPN wrapper on a direct route`() {
        ProxySelector.setDefault(RecordingSystemSelector())
        val vpnProxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 5555))
        val provider = KunDefaultProxyDecisionProvider { KunDefaultProxyDecision.Proxy("127.0.0.1", 5555) }
        KunDefaultProxySelector.install(provider)
        // Sanity: the process default really is the VPN wrapper and selects the relay proxy.
        assertEquals(listOf(vpnProxy), ProxySelector.getDefault()!!.select(URI("https://dns.google/dns-query")))

        val routing = FakeRoutingProvider(KunRouteAction.DIRECT)
        KunNetworkRouting.install(routing)
        val client = networkHelper().buildScopedClientBuilder(KunRouteScope.AppDefault).build()

        assertNull(client.proxy, "a direct-routed client must not have an explicit proxy")
        val selector = client.proxySelector
        assertSame(
            routing.selectors.single(),
            selector,
            "the direct client must carry the factory's unique route selector",
        )
        assertNotSame(
            KunDefaultProxySelector.systemProxySelector(),
            selector,
            "a direct client must not share the stable system-selector identity (Cronet check)",
        )
        assertEquals(
            listOf(Proxy.NO_PROXY),
            selector.select(URI("https://dns.google/dns-query")),
            "the direct selector must delegate to the underlying (non-VPN) system selector",
        )
        assertDohChildIgnoresVpnWrapper(client, vpnProxy)

        // Each client generation gets a distinct selector identity.
        val second = networkHelper().buildScopedClientBuilder(KunRouteScope.AppDefault).build()
        assertNull(second.proxy)
        assertSame(routing.selectors[1], second.proxySelector)
        assertNotSame(client.proxySelector, second.proxySelector)
    }

    @Test
    fun `NetworkHelper DoH client ignores the VPN wrapper while an explicit proxy route wins`() {
        ProxySelector.setDefault(RecordingSystemSelector())
        val vpnProxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 5555))
        val provider = KunDefaultProxyDecisionProvider { KunDefaultProxyDecision.Proxy("127.0.0.1", 5555) }
        KunDefaultProxySelector.install(provider)

        listOf(KunRouteAction.PROXY to 6500, KunRouteAction.FAIL to 1).forEach { (action, port) ->
            val routing = FakeRoutingProvider(action)
            KunNetworkRouting.install(routing)
            val expected = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port))
            val client = networkHelper().buildScopedClientBuilder(KunRouteScope.AppDefault).build()

            assertNull(
                client.proxy,
                "a $action route carries its proxy in the unique selector, never an explicit OkHttp proxy",
            )
            val selector = client.proxySelector
            assertSame(
                routing.selectors.single(),
                selector,
                "a $action client must carry the factory's unique route selector",
            )
            assertNotSame(
                KunDefaultProxySelector.systemProxySelector(),
                selector,
                "a $action client must not share the stable system-selector identity",
            )
            assertEquals(
                listOf(expected),
                selector.select(URI("https://dns.google/dns-query")),
                "the $action selector must select the fixed loopback proxy",
            )
            assertNull(client.cache, "a $action route must disable the cache")
            assertDohChildIgnoresVpnWrapper(client, vpnProxy)

            // Each configured client generation gets a distinct selector identity.
            val second = networkHelper().buildScopedClientBuilder(KunRouteScope.AppDefault).build()
            assertNull(second.proxy)
            assertSame(routing.selectors[1], second.proxySelector)
            assertNotSame(client.proxySelector, second.proxySelector)
        }
    }
}
// KUN <--
