// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.routing

import komikun.network.KunRouteAction
import komikun.network.KunRouteException
import komikun.network.KunRouteInfo
import komikun.network.KunRouteScope
import komikun.vpn.model.VpnFailure
import komikun.vpn.tunnel.ProxyEndpoint
import komikun.vpn.tunnel.ProxyEndpointStore
import okhttp3.Address
import okhttp3.Authenticator
import okhttp3.Cache
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Route
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.fail
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI
import java.util.Base64

class KunRoutedClientFactoryTest {

    @TempDir
    lateinit var tempDir: File

    private val scope = KunRouteScope.AppDefault

    private fun endpoint(
        username: String = "userAAA_12345678",
        password: String = "passAAA_12345678",
    ) = ProxyEndpoint(
        httpHost = "127.0.0.1",
        httpPort = 18080,
        webViewHost = "127.0.0.1",
        webViewPort = 18081,
        username = username,
        password = password,
        portGeneration = 1L,
        credentialGeneration = 1L,
    )

    private fun basic(username: String, password: String): String =
        "Basic " + Base64.getEncoder().encodeToString("$username:$password".toByteArray(Charsets.UTF_8))

    private fun routeForProxy(proxy: Proxy): Route {
        val client = OkHttpClient.Builder().proxy(proxy).build()
        val address = Address(
            uriHost = "probe.invalid",
            uriPort = 80,
            dns = client.dns,
            socketFactory = client.socketFactory,
            sslSocketFactory = client.sslSocketFactory,
            hostnameVerifier = client.hostnameVerifier,
            certificatePinner = client.certificatePinner,
            proxyAuthenticator = client.proxyAuthenticator,
            proxy = proxy,
            protocols = client.protocols,
            connectionSpecs = client.connectionSpecs,
            proxySelector = client.proxySelector,
        )
        val socketAddress = (proxy.address() as? InetSocketAddress) ?: InetSocketAddress("127.0.0.1", 80)
        return Route(address, proxy, socketAddress)
    }

    private fun expectRouteFailureSync(block: () -> Unit): KunRouteException {
        try {
            block()
        } catch (e: KunRouteException) {
            return e
        }
        fail("expected KunRouteException")
    }

    @Test
    fun `direct client binds NO_PROXY, NONE authenticator, keeps cache and puts guard at index 0`() {
        val gateway = TestRoutingGateway().apply {
            route = KunRouteInfo(KunRouteAction.DIRECT)
            token = 0L
        }
        val cache = Cache(tempDir, 1024L * 1024L)
        val selector = object : ProxySelector() {
            override fun select(uri: URI?): List<Proxy> = emptyList()
            override fun connectFailed(uri: URI?, sa: java.net.SocketAddress?, ioe: java.io.IOException?) =
                Unit
        }
        val builder = OkHttpClient.Builder().cache(cache).proxySelector(selector)
        val pools = mutableListOf<Pair<okhttp3.ConnectionPool, KunRouteAction>>()

        KunRoutedClientFactory.configureClient(
            builder = builder,
            scope = scope,
            gateway = gateway,
            endpoint = endpoint(),
            liveAuthenticator = LoopbackProxyAuthenticator { endpoint() },
            onPoolCreated = { pool, action -> pools += pool to action },
        ).build().let { client ->
            assertSame(Proxy.NO_PROXY, client.proxy)
            assertSame(Authenticator.NONE, client.proxyAuthenticator)
            assertSame(cache, client.cache)
            assertFalse(client.proxySelector === selector)
            assertTrue(client.interceptors.first() is KunDirectRouteGuardInterceptor)
            assertEquals(1, client.interceptors.count { it.isRouting() })
            assertEquals(1, pools.size)
            assertEquals(KunRouteAction.DIRECT, pools.single().second)
            assertSame(client.connectionPool, pools.single().first)
        }
    }

    @Test
    fun `every configure call creates a fresh connection pool`() {
        val gateway = TestRoutingGateway().apply {
            route = KunRouteInfo(KunRouteAction.PROXY, profileId = "p")
            token = 3L
        }
        val auth = LoopbackProxyAuthenticator { endpoint() }
        val first = KunRoutedClientFactory.configureClient(
            OkHttpClient.Builder(),
            scope,
            gateway,
            endpoint(),
            auth,
        ).build()
        val second = KunRoutedClientFactory.configureClient(
            OkHttpClient.Builder(),
            scope,
            gateway,
            endpoint(),
            auth,
        ).build()
        val direct = KunRoutedClientFactory.configureClient(
            OkHttpClient.Builder(),
            scope,
            TestRoutingGateway().apply {
                route = KunRouteInfo(KunRouteAction.DIRECT)
                token = 0L
            },
            null,
            auth,
        ).build()

        assertFalse(first.connectionPool === second.connectionPool)
        assertFalse(first.connectionPool === direct.connectionPool)
    }

    @Test
    fun `proxy client binds explicit loopback HTTP proxy, shared authenticator, no cache and lease interceptor`() {
        val gateway = TestRoutingGateway().apply {
            route = KunRouteInfo(KunRouteAction.PROXY, profileId = "p")
            token = 3L
        }
        val ep = endpoint()
        val sharedAuth = LoopbackProxyAuthenticator { ep }
        val cache = Cache(tempDir, 1024L * 1024L)
        val selector = object : ProxySelector() {
            override fun select(uri: URI?): List<Proxy> = emptyList()
            override fun connectFailed(uri: URI?, sa: java.net.SocketAddress?, ioe: java.io.IOException?) =
                Unit
        }
        val builder = OkHttpClient.Builder().cache(cache).proxySelector(selector)
        val pools = mutableListOf<Pair<okhttp3.ConnectionPool, KunRouteAction>>()

        val client = KunRoutedClientFactory.configureClient(
            builder = builder,
            scope = scope,
            gateway = gateway,
            endpoint = ep,
            liveAuthenticator = sharedAuth,
            onPoolCreated = { pool, action -> pools += pool to action },
        ).build()

        val proxy = client.proxy
        assertNotNull(proxy)
        assertEquals(Proxy.Type.HTTP, proxy!!.type())
        val address = proxy.address() as InetSocketAddress
        assertEquals(ep.httpHost, address.hostString)
        assertEquals(ep.httpPort, address.port)
        assertSame(sharedAuth, client.proxyAuthenticator)
        assertNull(client.cache)
        assertFalse(client.proxySelector === selector)
        assertTrue(client.interceptors.first() is KunTunnelLeaseInterceptor)
        assertEquals(1, client.interceptors.count { it.isRouting() })
        assertSame(client.connectionPool, pools.single().first)
        assertEquals(KunRouteAction.PROXY, pools.single().second)
    }

    @Test
    fun `reconfiguring a builder removes prior routing interceptors and keeps non-routing ones`() {
        val gateway = TestRoutingGateway().apply {
            route = KunRouteInfo(KunRouteAction.DIRECT)
            token = 0L
        }
        val auth = LoopbackProxyAuthenticator { endpoint() }
        val oldDirect = KunDirectRouteGuardInterceptor(scope, gateway, 99L)
        val oldTunnel = KunTunnelLeaseInterceptor(scope, gateway, 99L)
        val keep = Interceptor { chain -> chain.proceed(chain.request()) }
        val builder = OkHttpClient.Builder()
            .addInterceptor(oldDirect)
            .addInterceptor(keep)
            .addInterceptor(oldTunnel)

        val client = KunRoutedClientFactory.configureClient(
            builder,
            scope,
            gateway,
            null,
            auth,
        ).build()

        assertEquals(2, client.interceptors.size)
        assertTrue(client.interceptors[0] is KunDirectRouteGuardInterceptor)
        assertSame(keep, client.interceptors[1])
        assertFalse(client.interceptors.any { it === oldDirect || it === oldTunnel })
    }

    @Test
    fun `explicit snapshot route and token drive transport instead of the gateway`() {
        // Gateway claims DIRECT/0, but the caller-supplied snapshot is PROXY/7 on a real endpoint:
        // the factory must bind the proxy transport from the snapshot.
        val gateway = TestRoutingGateway().apply {
            route = KunRouteInfo(KunRouteAction.DIRECT)
            token = 0L
        }
        val ep = endpoint()
        val auth = LoopbackProxyAuthenticator { ep }
        val client = KunRoutedClientFactory.configureClient(
            builder = OkHttpClient.Builder(),
            scope = scope,
            gateway = gateway,
            endpoint = ep,
            liveAuthenticator = auth,
            route = KunRouteInfo(KunRouteAction.PROXY, profileId = "p"),
            tokenAtConfig = 7L,
        ).build()

        val proxy = client.proxy
        assertNotNull(proxy)
        assertEquals(Proxy.Type.HTTP, proxy!!.type())
        val address = proxy.address() as InetSocketAddress
        assertEquals(ep.httpPort, address.port)
        assertSame(auth, client.proxyAuthenticator)
        assertNull(client.cache)
        assertTrue(client.interceptors.first() is KunTunnelLeaseInterceptor)
    }

    @Test
    fun `fail-closed unstable snapshot configures a ROUTE_CHANGED client`() {
        val gateway = TestRoutingGateway().apply {
            route = KunRouteInfo(KunRouteAction.PROXY, profileId = "p")
            token = 3L
            acquireLeaseDelayMillis = 0L
        }
        val client = KunRoutedClientFactory.configureClient(
            builder = OkHttpClient.Builder(),
            scope = scope,
            gateway = gateway,
            endpoint = null,
            liveAuthenticator = LoopbackProxyAuthenticator { endpoint() },
            route = KunRouteInfo(
                action = KunRouteAction.FAIL,
                failureCode = VpnFailure.ROUTE_CHANGED.name,
                failureMessage = "unstable snapshot",
            ),
            tokenAtConfig = ClientRouteSnapshotPolicy.UNSTABLE_TOKEN,
        ).build()
        val chain = TestChain(Request.Builder().url("http://probe.invalid/").build())

        val error = expectRouteFailureSync { client.interceptors.first().intercept(chain) }

        // Token mismatch (UNSTABLE_TOKEN != live token) wins and fails closed before any lease.
        assertEquals(VpnFailure.ROUTE_CHANGED.name, error.code)
        assertEquals(0, gateway.leaseAcquisitions)
        assertEquals(0, chain.proceedCount)
    }

    @Test
    fun `direct guard releases the handle exactly once when proceed throws`() {
        val gateway = TestRoutingGateway().apply {
            route = KunRouteInfo(KunRouteAction.DIRECT)
            token = 0L
        }
        val client = KunRoutedClientFactory.configureClient(
            OkHttpClient.Builder(),
            scope,
            gateway,
            null,
            LoopbackProxyAuthenticator { endpoint() },
        ).build()
        val boom = IOException("proceed failed")
        val chain = TestChain(Request.Builder().url("http://probe.invalid/").build()).apply {
            proceedError = boom
        }

        try {
            client.interceptors.first().intercept(chain)
            fail("expected IOException")
        } catch (e: IOException) {
            assertSame(boom, e)
        }

        val handle = gateway.directCallHandles.single()
        assertTrue(handle.closed)
        assertEquals(1, handle.closeCount)
    }

    @Test
    fun `direct guard releases the handle exactly once when reading the body fails`() {
        val gateway = TestRoutingGateway().apply {
            route = KunRouteInfo(KunRouteAction.DIRECT)
            token = 0L
        }
        val client = KunRoutedClientFactory.configureClient(
            OkHttpClient.Builder(),
            scope,
            gateway,
            null,
            LoopbackProxyAuthenticator { endpoint() },
        ).build()
        val chain = TestChain(
            Request.Builder().url("http://probe.invalid/").build(),
            onProceed = { req ->
                okResponse(req, code = 200, body = "").newBuilder()
                    .body(FailingResponseBody(IOException("body boom")))
                    .build()
            },
        )

        val response = client.interceptors.first().intercept(chain)
        try {
            response.body!!.string()
            fail("expected IOException")
        } catch (_: IOException) {
        }
        runCatching { response.body!!.close() }

        val handle = gateway.directCallHandles.single()
        assertTrue(handle.closed)
        assertEquals(1, handle.closeCount)
    }

    @Test
    fun `stale token on a direct client fails closed before proceeding`() {
        val gateway = TestRoutingGateway().apply {
            route = KunRouteInfo(KunRouteAction.DIRECT)
            token = 0L
        }
        val client = KunRoutedClientFactory.configureClient(
            OkHttpClient.Builder(),
            scope,
            gateway,
            null,
            LoopbackProxyAuthenticator { endpoint() },
        ).build()
        gateway.token = 7L
        val chain = TestChain(Request.Builder().url("http://probe.invalid/").build())

        val error = expectRouteFailureSync { client.interceptors.first().intercept(chain) }

        assertEquals(VpnFailure.ROUTE_CHANGED.name, error.code)
        assertEquals(0, chain.proceedCount)
    }

    @Test
    fun `direct client throws the route failure when its route turns FAIL`() {
        val gateway = TestRoutingGateway().apply {
            route = KunRouteInfo(KunRouteAction.DIRECT)
            token = 0L
        }
        val client = KunRoutedClientFactory.configureClient(
            OkHttpClient.Builder(),
            scope,
            gateway,
            null,
            LoopbackProxyAuthenticator { endpoint() },
        ).build()
        gateway.route = KunRouteInfo(
            action = KunRouteAction.FAIL,
            failureCode = VpnFailure.NO_ACTIVE_PROFILE.name,
            failureMessage = "no profile",
        )
        val chain = TestChain(Request.Builder().url("http://probe.invalid/").build())

        val error = expectRouteFailureSync { client.interceptors.first().intercept(chain) }

        assertEquals(VpnFailure.NO_ACTIVE_PROFILE.name, error.code)
        assertEquals("no profile", error.message)
        assertEquals(0, chain.proceedCount)
    }

    @Test
    fun `stale token on a proxy client fails closed before lease or connect`() {
        val gateway = TestRoutingGateway().apply {
            route = KunRouteInfo(KunRouteAction.PROXY, profileId = "p")
            token = 3L
            acquireLeaseDelayMillis = 0L
        }
        val client = KunRoutedClientFactory.configureClient(
            OkHttpClient.Builder(),
            scope,
            gateway,
            endpoint(),
            LoopbackProxyAuthenticator { endpoint() },
        ).build()
        gateway.token = 5L
        val chain = TestChain(Request.Builder().url("http://probe.invalid/").build())

        val error = expectRouteFailureSync { client.interceptors.first().intercept(chain) }

        assertEquals(VpnFailure.ROUTE_CHANGED.name, error.code)
        assertEquals(0, gateway.leaseAcquisitions)
        assertEquals(0, chain.proceedCount)
    }

    @Test
    fun `fail route with no endpoint still binds a dead loopback proxy and throws before connecting`() {
        val gateway = TestRoutingGateway().apply {
            route = KunRouteInfo(
                action = KunRouteAction.FAIL,
                failureCode = VpnFailure.PROXY_PORT_UNAVAILABLE.name,
                failureMessage = "no endpoint",
            )
            token = RoutingTokenPolicy.FAILED_ENDPOINT_TOKEN
            acquireLeaseDelayMillis = 0L
        }
        val sharedAuth = LoopbackProxyAuthenticator { endpoint() }
        val client = KunRoutedClientFactory.configureClient(
            OkHttpClient.Builder(),
            scope,
            gateway,
            endpoint = null,
            liveAuthenticator = sharedAuth,
        ).build()

        val proxy = client.proxy
        assertNotNull(proxy)
        assertEquals(Proxy.Type.HTTP, proxy!!.type())
        val address = proxy.address() as InetSocketAddress
        assertEquals(ProxyEndpointStore.HOST, address.hostString)
        assertEquals(1, address.port)
        assertSame(sharedAuth, client.proxyAuthenticator)
        assertNull(client.cache)
        assertTrue(client.interceptors.first() is KunTunnelLeaseInterceptor)

        val chain = TestChain(Request.Builder().url("http://probe.invalid/").build())
        val error = expectRouteFailureSync { client.interceptors.first().intercept(chain) }
        assertEquals(VpnFailure.PROXY_PORT_UNAVAILABLE.name, error.code)
        assertEquals("no endpoint", error.message)
        assertEquals(0, gateway.leaseAcquisitions)
        assertEquals(0, chain.proceedCount)
    }

    @Test
    fun `proxy route with null endpoint is forced to PROXY_PORT_UNAVAILABLE`() {
        val gateway = TestRoutingGateway().apply {
            route = KunRouteInfo(KunRouteAction.PROXY, profileId = "p")
            token = 3L
            acquireLeaseDelayMillis = 0L
        }
        val client = KunRoutedClientFactory.configureClient(
            OkHttpClient.Builder(),
            scope,
            gateway,
            endpoint = null,
            liveAuthenticator = LoopbackProxyAuthenticator { endpoint() },
        ).build()
        val chain = TestChain(Request.Builder().url("http://probe.invalid/").build())

        val error = expectRouteFailureSync { client.interceptors.first().intercept(chain) }

        assertEquals(VpnFailure.PROXY_PORT_UNAVAILABLE.name, error.code)
        assertEquals(0, gateway.leaseAcquisitions)
        assertEquals(0, chain.proceedCount)
    }

    @Test
    fun `credential rotation behind the built client's shared authenticator yields the new header`() {
        var current = endpoint()
        val sharedAuth = LoopbackProxyAuthenticator { current }
        val gateway = TestRoutingGateway().apply {
            route = KunRouteInfo(KunRouteAction.PROXY, profileId = "p")
            token = 3L
        }
        val client = KunRoutedClientFactory.configureClient(
            OkHttpClient.Builder(),
            scope,
            gateway,
            current,
            sharedAuth,
        ).build()
        assertSame(sharedAuth, client.proxyAuthenticator)

        val rotated = current.copy(
            username = "userBBB_12345678",
            password = "passBBB_12345678",
            credentialGeneration = 2L,
        )
        current = rotated
        val proxy = client.proxy!!
        val route = routeForProxy(proxy)
        val response = responseWith(
            Request.Builder().url("http://probe.invalid/").build(),
            code = 407,
        )

        val retried = client.proxyAuthenticator.authenticate(route, response)

        assertNotNull(retried)
        assertEquals(
            basic(rotated.username, rotated.password),
            retried!!.header(LoopbackProxyAuthenticator.PROXY_AUTH_HEADER),
        )
    }

    @Test
    fun `lease timeout and failure are surfaced as KunRouteException codes`() = kotlinx.coroutines.test.runTest {
        val gateway = TestRoutingGateway().apply {
            route = KunRouteInfo(KunRouteAction.PROXY, profileId = "p")
            token = 3L
            acquireLeaseDelayMillis = 0L
            acquireLeaseError = komikun.vpn.model.VpnRouteException(
                VpnFailure.PROFILE_MISMATCH,
                "profile mismatch",
            )
        }
        val client = KunRoutedClientFactory.configureClient(
            OkHttpClient.Builder(),
            scope,
            gateway,
            endpoint(),
            LoopbackProxyAuthenticator { endpoint() },
        ).build()
        val chain = TestChain(Request.Builder().url("http://probe.invalid/").build())
        val error = expectRouteFailureSync { client.interceptors.first().intercept(chain) }
        assertEquals(VpnFailure.PROFILE_MISMATCH.name, error.code)
        assertEquals(0, chain.proceedCount)
    }

    private fun Interceptor.isRouting(): Boolean =
        this is KunTunnelLeaseInterceptor || this is KunDirectRouteGuardInterceptor

    @Test
    fun `direct guard tags the forwarded request and releases tracking at body EOF`() {
        val gateway = TestRoutingGateway().apply {
            route = KunRouteInfo(KunRouteAction.DIRECT)
            token = 0L
        }
        val sourceScope = KunRouteScope.Source { 42L }
        val client = KunRoutedClientFactory.configureClient(
            OkHttpClient.Builder(),
            sourceScope,
            gateway,
            null,
            LoopbackProxyAuthenticator { endpoint() },
        ).build()
        val chain = TestChain(
            Request.Builder().url("http://probe.invalid/").build(),
            onProceed = { req -> okResponse(req, code = 200, body = "hello") },
        )

        val response = client.interceptors.first().intercept(chain)

        assertEquals(1, chain.proceedCount)
        assertEquals(
            komikun.network.KunRequestRouteTag(KunRouteAction.DIRECT, sourceId = 42L),
            chain.lastRequest!!.tag(komikun.network.KunRequestRouteTag::class.java),
        )
        val handle = gateway.directCallHandles.single()
        assertFalse(handle.closed)
        assertEquals("hello", response.body!!.string())
        response.body!!.close()
        assertTrue(handle.closed)
        assertEquals(1, handle.closeCount)
    }

    @Test
    fun `direct guard fails closed when the source id resolver throws`() {
        val gateway = TestRoutingGateway().apply {
            route = KunRouteInfo(KunRouteAction.DIRECT)
            token = 0L
        }
        val brokenScope = KunRouteScope.Source { throw IllegalStateException("no id") }
        val client = KunRoutedClientFactory.configureClient(
            OkHttpClient.Builder(),
            brokenScope,
            gateway,
            null,
            LoopbackProxyAuthenticator { endpoint() },
        ).build()
        val chain = TestChain(Request.Builder().url("http://probe.invalid/").build())

        val error = expectRouteFailureSync { client.interceptors.first().intercept(chain) }

        assertEquals(VpnFailure.ROUTE_CHANGED.name, error.code)
        assertEquals(0, chain.proceedCount)
        assertTrue(gateway.directCallHandles.isEmpty())
    }

    @Test
    fun `direct guard fails closed after cancelAllDirectCalls cancels an in-flight call`() {
        val gateway = TestRoutingGateway().apply {
            route = KunRouteInfo(KunRouteAction.DIRECT)
            token = 0L
        }
        val client = KunRoutedClientFactory.configureClient(
            OkHttpClient.Builder(),
            scope,
            gateway,
            null,
            LoopbackProxyAuthenticator { endpoint() },
        ).build()
        val chain = TestChain(
            Request.Builder().url("http://probe.invalid/").build(),
            onProceed = { req -> okResponse(req, code = 200, body = "hello") },
        )

        val response = client.interceptors.first().intercept(chain)
        gateway.cancelActiveDirectCalls()

        assertTrue(chain.call.isCanceled())
        response.body!!.close()
    }
}
