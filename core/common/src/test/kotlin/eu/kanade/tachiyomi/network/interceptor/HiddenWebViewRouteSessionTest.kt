// SPDX-License-Identifier: Apache-2.0
package eu.kanade.tachiyomi.network.interceptor

import android.content.Context
import io.mockk.mockk
import komikun.network.KunLease
import komikun.network.KunNetworkRouting
import komikun.network.KunNetworkRoutingProvider
import komikun.network.KunRequestRouteTag
import komikun.network.KunRouteAction
import komikun.network.KunRouteException
import komikun.network.KunRouteInfo
import komikun.network.KunRouteScope
import komikun.network.KunRouteTarget
import komikun.network.KunSessionLeaseType
import komikun.network.KunWebViewSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Hidden Cloudflare challenge WebView route-session acquisition (`WebViewInterceptor`):
 * fail-closed on a FAIL tag, typed `WEBVIEW_BUSY` on an opposite-route conflict, and the
 * originating `sourceId` is passed to the VPN session manager without ever changing the route.
 */
class HiddenWebViewRouteSessionTest {

    private class FakeSession(override val usesProxy: Boolean) : KunWebViewSession {
        var closes: Int = 0
        override val isValid: Boolean = true
        override fun close() {
            closes++
        }
    }

    private class FakeProvider : KunNetworkRoutingProvider {
        var acquireCalls: Int = 0
        var acquiredSourceId: Long? = null
        var error: Throwable? = null
        var session: KunWebViewSession = FakeSession(true)

        override fun configureClient(builder: OkHttpClient.Builder, scope: KunRouteScope) = builder

        override fun routingToken(scope: KunRouteScope): Long = 0L

        override fun sourceRoute(sourceId: Long): KunRouteInfo = KunRouteInfo(KunRouteAction.DIRECT)

        override fun appRoute(): KunRouteInfo = KunRouteInfo(KunRouteAction.DIRECT)

        override fun targetRoute(target: KunRouteTarget): KunRouteInfo = KunRouteInfo(KunRouteAction.DIRECT)

        override suspend fun acquireSessionLease(type: KunSessionLeaseType, sourceId: Long?): KunLease = KunLease.Noop

        override suspend fun acquireKeepAliveLease(type: KunSessionLeaseType, sourceId: Long?): KunLease =
            KunLease.Noop

        override fun isTunnelRouteRequiredForSource(sourceId: Long): Boolean = false

        override fun isSystemVpnActive(): Boolean = false

        override suspend fun acquireWebViewSession(sourceId: Long?): KunWebViewSession {
            acquireCalls++
            acquiredSourceId = sourceId
            error?.let { throw it }
            return session
        }

        override fun webViewRoute(sourceId: Long?): KunRouteInfo = KunRouteInfo(KunRouteAction.DIRECT)
    }

    private class TestInterceptor(context: Context) : WebViewInterceptor(
        context,
        CoroutineScope(Dispatchers.Unconfined),
        { "test-ua" },
    ) {
        override fun shouldIntercept(response: Response): Boolean = false

        override fun intercept(chain: Interceptor.Chain, request: Request, response: Response): Response = response

        fun acquire(request: Request): KunWebViewSession = acquireWebViewRouteSession(request)
    }

    private val interceptor = TestInterceptor(mockk(relaxed = true))

    @AfterEach
    fun tearDown() {
        KunNetworkRouting.uninstall()
    }

    private fun requestWithTag(tag: KunRequestRouteTag?): Request {
        val builder = Request.Builder().url("https://example.com/challenge")
        if (tag != null) builder.tag(KunRequestRouteTag::class.java, tag)
        return builder.build()
    }

    @Test
    fun `proxy-tagged hidden challenge acquires the session for the originating source and closes it`() {
        val provider = FakeProvider()
        val session = FakeSession(usesProxy = true)
        provider.session = session
        KunNetworkRouting.install(provider)

        val acquired = interceptor.acquire(
            requestWithTag(KunRequestRouteTag(KunRouteAction.PROXY, sourceId = 42L)),
        )

        assertSame(session, acquired)
        assertEquals(1, provider.acquireCalls)
        assertEquals(42L, provider.acquiredSourceId)
        assertEquals(0, session.closes)
        acquired.close()
        assertEquals(1, session.closes)
    }

    @Test
    fun `app-wide hidden challenge without a tag passes a null source id`() {
        val provider = FakeProvider()
        val session = FakeSession(usesProxy = false)
        provider.session = session
        KunNetworkRouting.install(provider)

        val acquired = interceptor.acquire(requestWithTag(null))

        assertSame(session, acquired)
        assertEquals(1, provider.acquireCalls)
        assertNull(provider.acquiredSourceId)
        acquired.close()
    }

    @Test
    fun `FAIL-tagged hidden challenge throws before touching the session provider`() {
        val provider = FakeProvider()
        KunNetworkRouting.install(provider)

        val error = assertThrows<KunRouteException> {
            interceptor.acquire(requestWithTag(KunRequestRouteTag(KunRouteAction.FAIL, sourceId = 7L)))
        }

        assertEquals("The hidden WebView route is blocked while the in-app VPN is armed", error.message)
        assertEquals(0, provider.acquireCalls)
    }

    @Test
    fun `opposite-route conflict surfaces the typed WEBVIEW_BUSY failure without a fallback session`() {
        val provider = FakeProvider().apply {
            error = KunRouteException(
                "Close the direct WebView before opening a tunneled one",
                "WEBVIEW_BUSY",
            )
        }
        KunNetworkRouting.install(provider)

        val error = assertThrows<KunRouteException> {
            interceptor.acquire(requestWithTag(KunRequestRouteTag(KunRouteAction.PROXY, sourceId = 5L)))
        }

        assertEquals("WEBVIEW_BUSY", error.code)
        assertEquals("Close the direct WebView before opening a tunneled one", error.message)
        assertEquals(1, provider.acquireCalls)
        assertEquals(5L, provider.acquiredSourceId)
    }
}
