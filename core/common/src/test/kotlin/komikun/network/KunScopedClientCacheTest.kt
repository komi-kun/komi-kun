// SPDX-License-Identifier: Apache-2.0
package komikun.network

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class KunScopedClientCacheTest {

    @AfterEach
    fun tearDown() {
        KunNetworkRouting.uninstall()
    }

    @Test
    fun `no provider caches the token-0 client and builds the factory only once`() {
        assertFalse(KunNetworkRouting.isInstalled())
        val factoryCalls = AtomicInteger()
        val cache = KunScopedClientCache(KunRouteScope.AppDefault) {
            factoryCalls.incrementAndGet()
            OkHttpClient.Builder()
        }

        val first = cache.get()
        val second = cache.get()

        assertSame(first, second)
        assertEquals(1, factoryCalls.get())
        assertEquals(0L, KunNetworkRouting.routingToken(KunRouteScope.AppDefault))
    }

    @Test
    fun `a token change rebuilds the client and re-applies the scope hook`() {
        val provider = FakeProvider(token = 5L)
        KunNetworkRouting.install(provider)
        val factoryCalls = AtomicInteger()
        val scope = KunRouteScope.Source { 42L }
        val cache = KunScopedClientCache(scope) {
            factoryCalls.incrementAndGet()
            OkHttpClient.Builder()
        }

        val first = cache.get()
        assertEquals(1, factoryCalls.get())
        assertEquals(listOf(FakeProvider.ConfigureCall(scope, 5L)), provider.configureCalls.toList())

        // Same token: same instance, no rebuild, no extra configureClient call.
        assertSame(first, cache.get())
        assertEquals(1, factoryCalls.get())
        assertEquals(1, provider.configureCalls.size)

        // Token moves: a new client is built and scoped again.
        provider.token = 9L
        val second = cache.get()
        assertNotSame(first, second)
        assertEquals(2, factoryCalls.get())
        assertEquals(2, provider.configureCalls.size)
        assertEquals(FakeProvider.ConfigureCall(scope, 9L), provider.configureCalls.last())

        // And the new generation is cached until it changes again.
        assertSame(second, cache.get())
        assertEquals(2, factoryCalls.get())
    }

    @Test
    fun `provider configureClient is applied after the factory output`() {
        val marker = Interceptor { chain -> chain.proceed(chain.request()) }
        val provider = FakeProvider(token = 3L, interceptor = marker)
        KunNetworkRouting.install(provider)
        val cache = KunScopedClientCache(KunRouteScope.Target(KunRouteTarget.DISCORD_RPC)) {
            OkHttpClient.Builder()
        }

        val client = cache.get()

        assertTrue(client.interceptors.contains(marker))
        assertEquals(1, provider.configureCalls.size)
    }

    @Test
    fun `a failing builder is never cached`() {
        val factoryCalls = AtomicInteger()
        val cache = KunScopedClientCache(KunRouteScope.AppDefault) {
            if (factoryCalls.incrementAndGet() == 1) {
                throw IllegalStateException("broken builder")
            }
            OkHttpClient.Builder()
        }

        assertThrows(IllegalStateException::class.java) { cache.get() }

        val client = cache.get()
        assertEquals(2, factoryCalls.get())
        assertSame(client, cache.get())
        assertEquals(2, factoryCalls.get())
    }

    @Test
    fun `a failing scope hook is never cached and does not resurrect an older generation`() {
        val provider = FakeProvider(token = 1L)
        KunNetworkRouting.install(provider)
        val factoryCalls = AtomicInteger()
        val cache = KunScopedClientCache(KunRouteScope.AppDefault) {
            factoryCalls.incrementAndGet()
            OkHttpClient.Builder()
        }
        val first = cache.get()

        // Move the generation and make the scope hook fail for that build.
        provider.token = 2L
        provider.failConfigure = true
        assertThrows(IllegalStateException::class.java) { cache.get() }

        // The next attempt retries the build; it must not return the old generation's client.
        provider.failConfigure = false
        val second = cache.get()
        assertNotSame(first, second)
        assertEquals(3, factoryCalls.get())
        assertSame(second, cache.get())
        assertEquals(3, factoryCalls.get())
        // first build + failed hook attempt + successful retry
        assertEquals(3, provider.configureCalls.size)
    }

    @Test
    fun `a token that moves during build is discarded and retried until stable`() {
        val provider = FakeProvider(token = 1L)
        KunNetworkRouting.install(provider)
        val factoryCalls = AtomicInteger()
        val cache = KunScopedClientCache(KunRouteScope.AppDefault) {
            val n = factoryCalls.incrementAndGet()
            if (n == 1) provider.token = 2L // move the token during the first build
            OkHttpClient.Builder()
        }

        val client = cache.get()

        // First build was taken under token 1 but finished under token 2: discarded, rebuilt
        // under token 2 and cached under that effective token.
        assertEquals(2, factoryCalls.get())
        assertEquals(2, provider.configureCalls.size)
        assertEquals(2L, provider.configureCalls.last().token)
        assertSame(client, cache.get())
        assertEquals(2, factoryCalls.get())
    }

    @Test
    fun `a token that never settles retries a bounded number of times and is not cached`() {
        val provider = FakeProvider(token = 1L)
        KunNetworkRouting.install(provider)
        val factoryCalls = AtomicInteger()
        val cache = KunScopedClientCache(KunRouteScope.AppDefault) {
            factoryCalls.incrementAndGet()
            provider.token += 1L
            OkHttpClient.Builder()
        }

        val first = cache.get()

        assertEquals(3, factoryCalls.get())
        assertEquals(3, provider.configureCalls.size)
        val second = cache.get()
        assertNotSame(first, second)
        assertEquals(6, factoryCalls.get())
    }

    @Test
    fun `concurrent gets for one token build exactly one client`() {
        val provider = FakeProvider(token = 11L)
        KunNetworkRouting.install(provider)
        val factoryCalls = AtomicInteger()
        val cache = KunScopedClientCache(KunRouteScope.Target(KunRouteTarget.OCR_MODELS)) {
            factoryCalls.incrementAndGet()
            Thread.sleep(20)
            OkHttpClient.Builder()
        }

        val threads = 8
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        val results = Collections.synchronizedList(mutableListOf<OkHttpClient>())
        try {
            repeat(threads) {
                pool.execute {
                    start.await()
                    results += cache.get()
                }
            }
            start.countDown()
            pool.shutdown()
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }

        assertEquals(threads, results.size)
        assertEquals(1, results.distinct().size)
        assertEquals(1, factoryCalls.get())
        assertSame(results.first(), results.last())
    }

    @Test
    fun `invalidate rebuilds even when the token is unchanged`() {
        val factoryCalls = AtomicInteger()
        val cache = KunScopedClientCache(KunRouteScope.AppDefault) {
            factoryCalls.incrementAndGet()
            OkHttpClient.Builder()
        }

        val first = cache.get()
        cache.invalidate()
        val second = cache.get()

        assertNotSame(first, second)
        assertEquals(2, factoryCalls.get())
    }

    private class FakeProvider(
        @Volatile var token: Long = 0L,
        private val interceptor: Interceptor? = null,
    ) : KunNetworkRoutingProvider {
        data class ConfigureCall(val scope: KunRouteScope, val token: Long)
        val configureCalls: MutableList<ConfigureCall> = Collections.synchronizedList(mutableListOf<ConfigureCall>())

        @Volatile var failConfigure: Boolean = false

        override fun configureClient(builder: OkHttpClient.Builder, scope: KunRouteScope): OkHttpClient.Builder {
            configureCalls += ConfigureCall(scope, token)
            if (failConfigure) throw IllegalStateException("scope hook failed")
            if (interceptor != null) builder.addInterceptor(interceptor)
            return builder
        }

        override fun routingToken(scope: KunRouteScope): Long = token

        override fun sourceRoute(sourceId: Long): KunRouteInfo = KunRouteInfo(KunRouteAction.DIRECT)

        override fun appRoute(): KunRouteInfo = KunRouteInfo(KunRouteAction.DIRECT)

        override fun targetRoute(target: KunRouteTarget): KunRouteInfo = KunRouteInfo(KunRouteAction.DIRECT)

        override suspend fun acquireSessionLease(type: KunSessionLeaseType, sourceId: Long?): KunLease = KunLease.Noop

        override suspend fun acquireKeepAliveLease(type: KunSessionLeaseType, sourceId: Long?): KunLease = KunLease.Noop

        override fun isTunnelRouteRequiredForSource(sourceId: Long): Boolean = false

        override fun isSystemVpnActive(): Boolean = false

        override suspend fun acquireWebViewSession(sourceId: Long?): KunWebViewSession = KunWebViewSession.Noop

        override fun webViewRoute(sourceId: Long?): KunRouteInfo = KunRouteInfo(KunRouteAction.DIRECT)
    }
}
