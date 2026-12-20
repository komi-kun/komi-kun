// SPDX-License-Identifier: Apache-2.0
package komikun.network

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class KunNetworkRoutingTest {

    @AfterEach
    fun tearDown() {
        KunNetworkRouting.uninstall()
    }

    @Test
    fun `no provider - every hook is a no-op`() = runTest {
        assertFalse(KunNetworkRouting.isInstalled())

        val builder = OkHttpClient.Builder()
        assertSame(builder, KunNetworkRouting.scopeClient(builder, KunRouteScope.AppDefault))
        assertSame(KunLease.Noop, KunNetworkRouting.acquireSessionLease(KunSessionLeaseType.WEBVIEW))
        assertSame(KunLease.Noop, KunNetworkRouting.acquireKeepAliveLease(KunSessionLeaseType.READER, 42L))
        assertSame(KunWebViewSession.Noop, KunNetworkRouting.acquireWebViewSession())
        assertFalse(KunNetworkRouting.isTunnelRouteRequiredForSource(1L))
        assertFalse(KunNetworkRouting.isSystemVpnActive())
        assertFalse(KunNetworkRouting.isWebRtcMitigationEnabled())
        assertFalse(KunNetworkRouting.isWebRtcMitigationEnabled(1L))
        // No routing: token 0, DIRECT routes everywhere.
        assertEquals(0L, KunNetworkRouting.routingToken(KunRouteScope.AppDefault))
        assertEquals(0L, KunNetworkRouting.routingToken(KunRouteScope.Source { 1L }))
        assertEquals(0L, KunNetworkRouting.routingToken(KunRouteScope.Target(KunRouteTarget.DISCORD_RPC)))
        assertEquals(KunRouteInfo(KunRouteAction.DIRECT), KunNetworkRouting.appRoute())
        assertEquals(KunRouteInfo(KunRouteAction.DIRECT), KunNetworkRouting.sourceRoute(1L))
        assertEquals(KunRouteInfo(KunRouteAction.DIRECT), KunNetworkRouting.targetRoute(KunRouteTarget.SYNC_YOMI))
        assertEquals(KunRouteInfo(KunRouteAction.DIRECT), KunNetworkRouting.webViewRoute())
        assertEquals(KunRouteInfo(KunRouteAction.DIRECT), KunNetworkRouting.webViewRoute(1L))
    }

    @Test
    fun `target scope carries its target and classifies as Target`() {
        val scope = KunRouteScope.Target(KunRouteTarget.OCR_MODELS)
        assertEquals(KunRouteTarget.OCR_MODELS, scope.target)
        assertEquals("Target", scope.toString())
        // Every enum name maps to a distinct pref_vpn_target_ key on the feature side.
        assertEquals(
            KunRouteTarget.entries.map { "pref_vpn_target_${it.name.lowercase()}" },
            listOf(
                "pref_vpn_target_sync_yomi",
                "pref_vpn_target_sync_webdav",
                "pref_vpn_target_sync_google_drive",
                "pref_vpn_target_ocr_models",
                "pref_vpn_target_dictionary_audio",
                "pref_vpn_target_extension_updates",
                "pref_vpn_target_app_updates",
                "pref_vpn_target_discord_rpc",
            ),
        )
    }

    @Test
    fun `install and uninstall replace or clear the provider`() {
        val first = FakeProvider()
        val second = FakeProvider()

        KunNetworkRouting.install(first)
        assertTrue(KunNetworkRouting.isInstalled())

        // A stale uninstall (different instance) must not drop the newer provider.
        KunNetworkRouting.uninstall(second)
        assertTrue(KunNetworkRouting.isInstalled())
        KunNetworkRouting.install(second)
        KunNetworkRouting.uninstall(expected = second)
        assertFalse(KunNetworkRouting.isInstalled())

        KunNetworkRouting.install(first)
        KunNetworkRouting.uninstall()
        assertFalse(KunNetworkRouting.isInstalled())
    }

    @Test
    fun `scopeClient delegates to the installed provider with the same scope`() {
        val provider = FakeProvider()
        KunNetworkRouting.install(provider)

        val builder = OkHttpClient.Builder()
        val sourceScope = KunRouteScope.Source { 9L }
        val result = KunNetworkRouting.scopeClient(builder, sourceScope)

        assertSame(builder, result)
        assertSame(builder, provider.lastClientBuilder)
        assertSame(sourceScope, provider.lastScope)
    }

    @Test
    fun `routing and lease hooks delegate to the installed provider`() = runTest {
        val provider = FakeProvider()
        provider.sessionLease = NamedLease("session")
        provider.keepAliveLease = NamedLease("keepalive")
        provider.webViewSession = NamedWebViewSession("webview")
        provider.tunnelRouteRequired = true
        provider.systemVpnActive = true
        provider.token = 77L
        provider.route = KunRouteInfo(KunRouteAction.PROXY, profileId = "p1")
        KunNetworkRouting.install(provider)

        assertSame(provider.sessionLease, KunNetworkRouting.acquireSessionLease(KunSessionLeaseType.WEBVIEW, 7L))
        assertEquals(listOf(KunSessionLeaseType.WEBVIEW to 7L), provider.sessionCalls)

        assertSame(provider.keepAliveLease, KunNetworkRouting.acquireKeepAliveLease(KunSessionLeaseType.DOWNLOAD_BATCH))
        assertEquals(listOf(KunSessionLeaseType.DOWNLOAD_BATCH to null), provider.keepAliveCalls)

        assertSame(provider.webViewSession, KunNetworkRouting.acquireWebViewSession(3L))
        assertEquals(listOf(3L), provider.webViewSessionCalls)

        assertTrue(KunNetworkRouting.isTunnelRouteRequiredForSource(7L))
        assertEquals(listOf(7L), provider.tunnelRouteCalls)
        assertTrue(KunNetworkRouting.isSystemVpnActive())

        assertEquals(77L, KunNetworkRouting.routingToken(KunRouteScope.AppDefault))
        assertEquals(KunRouteInfo(KunRouteAction.PROXY, profileId = "p1"), KunNetworkRouting.appRoute())
        assertEquals(KunRouteInfo(KunRouteAction.PROXY, profileId = "p1"), KunNetworkRouting.sourceRoute(5L))
        assertEquals(listOf(5L), provider.sourceRouteCalls)
        assertEquals(KunRouteInfo(KunRouteAction.PROXY, profileId = "p1"), KunNetworkRouting.targetRoute(KunRouteTarget.OCR_MODELS))
        assertEquals(listOf(KunRouteTarget.OCR_MODELS), provider.targetRouteCalls)
        assertEquals(KunRouteInfo(KunRouteAction.PROXY, profileId = "p1"), KunNetworkRouting.webViewRoute(3L))
        assertEquals(listOf(3L), provider.webViewRouteCalls)
    }

    @Test
    fun `webViewRoute delegates fail-closed routes verbatim`() {
        val provider = FakeProvider()
        provider.route = KunRouteInfo(
            KunRouteAction.FAIL,
            failureCode = "PROFILE_MISMATCH",
            failureMessage = "mismatch",
        )
        KunNetworkRouting.install(provider)

        val route = KunNetworkRouting.webViewRoute(5L)
        assertEquals(KunRouteAction.FAIL, route.action)
        assertEquals("PROFILE_MISMATCH", route.failureCode)
        assertEquals("mismatch", route.failureMessage)
        assertEquals(listOf(5L), provider.webViewRouteCalls)
    }

    @Test
    fun `webrtc mitigation hook defaults false and delegates to an overriding provider`() {
        // A provider that does not model the setting (existing fakes) is safe: defaults false.
        KunNetworkRouting.install(FakeProvider())
        assertFalse(KunNetworkRouting.isWebRtcMitigationEnabled())
        assertFalse(KunNetworkRouting.isWebRtcMitigationEnabled(7L))

        val provider = WebRtcProvider()
        KunNetworkRouting.install(provider)
        assertFalse(KunNetworkRouting.isWebRtcMitigationEnabled())
        assertEquals(listOf<Long?>(null), provider.calls)

        provider.enabled = true
        assertTrue(KunNetworkRouting.isWebRtcMitigationEnabled())
        assertTrue(KunNetworkRouting.isWebRtcMitigationEnabled(7L))
        assertEquals(listOf<Long?>(null, null, 7L), provider.calls)
    }

    private class WebRtcProvider : KunNetworkRoutingProvider by FakeProvider() {
        var enabled = false
        val calls = mutableListOf<Long?>()

        override fun isWebRtcMitigationEnabled(sourceId: Long?): Boolean {
            calls += sourceId
            return enabled
        }
    }

    private class NamedLease(private val name: String) : KunLease {
        var closes = 0
            private set

        override fun close() {
            closes++
        }

        override fun toString(): String = name
    }

    private class NamedWebViewSession(private val name: String) : KunWebViewSession {
        override val usesProxy: Boolean = true
        override val isValid: Boolean = true
        var closes = 0
            private set

        override fun close() {
            closes++
        }

        override fun toString(): String = name
    }

    private class FakeProvider : KunNetworkRoutingProvider {
        var lastClientBuilder: OkHttpClient.Builder? = null
        var lastScope: KunRouteScope? = null
        var sessionLease: KunLease = KunLease.Noop
        var keepAliveLease: KunLease = KunLease.Noop
        var webViewSession: KunWebViewSession = KunWebViewSession.Noop
        val sessionCalls = mutableListOf<Pair<KunSessionLeaseType, Long?>>()
        val keepAliveCalls = mutableListOf<Pair<KunSessionLeaseType, Long?>>()
        val webViewSessionCalls = mutableListOf<Long?>()
        val tunnelRouteCalls = mutableListOf<Long>()
        val sourceRouteCalls = mutableListOf<Long>()
        val targetRouteCalls = mutableListOf<KunRouteTarget>()
        val webViewRouteCalls = mutableListOf<Long?>()
        var tunnelRouteRequired = false
        var systemVpnActive = false
        var token = 0L
        var route: KunRouteInfo = KunRouteInfo(KunRouteAction.DIRECT)

        override fun configureClient(builder: OkHttpClient.Builder, scope: KunRouteScope): OkHttpClient.Builder {
            lastClientBuilder = builder
            lastScope = scope
            return builder
        }

        override fun routingToken(scope: KunRouteScope): Long = token

        override fun sourceRoute(sourceId: Long): KunRouteInfo {
            sourceRouteCalls += sourceId
            return route
        }

        override fun appRoute(): KunRouteInfo = route

        override fun targetRoute(target: KunRouteTarget): KunRouteInfo {
            targetRouteCalls += target
            return route
        }

        override suspend fun acquireSessionLease(type: KunSessionLeaseType, sourceId: Long?): KunLease {
            sessionCalls += type to sourceId
            return sessionLease
        }

        override suspend fun acquireKeepAliveLease(type: KunSessionLeaseType, sourceId: Long?): KunLease {
            keepAliveCalls += type to sourceId
            return keepAliveLease
        }

        override fun isTunnelRouteRequiredForSource(sourceId: Long): Boolean {
            tunnelRouteCalls += sourceId
            return tunnelRouteRequired
        }

        override fun isSystemVpnActive(): Boolean = systemVpnActive

        override suspend fun acquireWebViewSession(sourceId: Long?): KunWebViewSession {
            webViewSessionCalls += sourceId
            return webViewSession
        }

        override fun webViewRoute(sourceId: Long?): KunRouteInfo {
            webViewRouteCalls += sourceId
            return route
        }
    }
}
