// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.routing

import komikun.network.KunDefaultProxyDecision
import komikun.network.KunDefaultProxyDecisionProvider
import komikun.network.KunDefaultProxySelector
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
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.fail
import org.junit.jupiter.api.io.TempDir
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.Base64
import java.util.Collections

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

    private class LocalProxyServer : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port: Int = server.localPort
        val requests: MutableList<List<String>> = Collections.synchronizedList(mutableListOf())
        private val thread = Thread({
            var index = 0
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (_: Exception) {
                    break
                }
                try {
                    val lines = mutableListOf<String>()
                    val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.ISO_8859_1))
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        lines += line
                    }
                    requests += lines
                    val response = if (index++ == 0) {
                        "HTTP/1.1 407 Proxy Authentication Required\r\n" +
                            "Proxy-Authenticate: Basic realm=\"wireproxy\"\r\n" +
                            "Content-Length: 0\r\nConnection: close\r\n\r\n"
                    } else {
                        "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"
                    }
                    socket.getOutputStream().apply {
                        write(response.toByteArray(Charsets.ISO_8859_1))
                        flush()
                    }
                } catch (_: Throwable) {
                } finally {
                    runCatching { socket.close() }
                }
            }
        }, "local-test-proxy").apply {
            isDaemon = true
            start()
        }

        override fun close() {
            runCatching { server.close() }
        }
    }

    @Test
    fun `direct client preserves system proxy settings, keeps cache and puts guard at index 0`() {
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
            assertNull(client.proxy)
            // DIRECT opts out of the process-default wrapper through a fresh, per-client selector
            // that delegates live to the real system selector.
            assertNotSame(KunDefaultProxySelector.systemProxySelector(), client.proxySelector)
            assertNotSame(selector, client.proxySelector)
            assertEquals(
                KunDefaultProxySelector.selectSystemProxies(URI("https://example.com")),
                client.proxySelector.select(URI("https://example.com")),
            )
            assertSame(Authenticator.NONE, client.proxyAuthenticator)
            assertSame(cache, client.cache)
            assertTrue(client.interceptors.first() is KunDirectRouteGuardInterceptor)
            assertEquals(1, client.interceptors.count { it.isRouting() })
            assertEquals(1, pools.size)
            assertEquals(KunRouteAction.DIRECT, pools.single().second)
            assertSame(client.connectionPool, pools.single().first)
        }
    }

    @Test
    fun `direct route falls back to the platform default ProxySelector like an upstream client`() {
        val previous = ProxySelector.getDefault()
        val systemProxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("corp.proxy.example", 3128))
        val selector = object : ProxySelector() {
            override fun select(uri: URI?): List<Proxy> = listOf(systemProxy)
            override fun connectFailed(uri: URI?, sa: java.net.SocketAddress?, ioe: java.io.IOException?) =
                Unit
        }
        ProxySelector.setDefault(selector)
        try {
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

            assertNull(client.proxy)
            assertNotSame(KunDefaultProxySelector.systemProxySelector(), client.proxySelector)
            assertNotSame(selector, client.proxySelector)
            assertEquals(
                listOf(systemProxy),
                client.proxySelector.select(URI("https://example.com")),
            )
        } finally {
            ProxySelector.setDefault(previous)
        }
    }

    @Test
    fun `direct client opts out of an installed vpn wrapper while keeping the real system proxy`() {
        val previous = ProxySelector.getDefault()
        val systemProxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("corp.proxy.example", 3128))
        val systemSelector = object : ProxySelector() {
            override fun select(uri: URI?): List<Proxy> = listOf(systemProxy)
            override fun connectFailed(uri: URI?, sa: java.net.SocketAddress?, ioe: java.io.IOException?) =
                Unit
        }
        ProxySelector.setDefault(systemSelector)
        val relayProxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 43210))
        val provider = KunDefaultProxyDecisionProvider {
            KunDefaultProxyDecision.Proxy("127.0.0.1", 43210)
        }
        KunDefaultProxySelector.install(provider)
        try {
            // A bare extension-style client picks the VPN wrapper (what the seam is for).
            val bareClient = OkHttpClient.Builder().build()
            assertEquals(listOf(relayProxy), bareClient.proxySelector.select(URI("https://example.com")))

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

            assertNull(client.proxy)
            assertNotSame(KunDefaultProxySelector.systemProxySelector(), client.proxySelector)
            assertFalse(client.proxySelector === ProxySelector.getDefault())
            assertEquals(
                listOf(systemProxy),
                client.proxySelector.select(URI("https://example.com")),
            )
            // A newBuilder-derived client inherits the same opt-out selector, never the wrapper.
            val child = client.newBuilder().build()
            assertSame(client.proxySelector, child.proxySelector)
            assertEquals(
                listOf(systemProxy),
                child.proxySelector.select(URI("https://example.com")),
            )
        } finally {
            KunDefaultProxySelector.uninstall(provider)
            ProxySelector.setDefault(previous)
        }
    }

    @Test
    fun `direct route clears an explicit builder proxy and selects through the unique system selector`() {
        val previous = ProxySelector.getDefault()
        val explicitProxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("corp.proxy.example", 3128))
        val systemProxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("system.proxy.example", 3129))
        val systemSelector = object : ProxySelector() {
            override fun select(uri: URI?): List<Proxy> = listOf(systemProxy)
            override fun connectFailed(uri: URI?, sa: java.net.SocketAddress?, ioe: java.io.IOException?) =
                Unit
        }
        ProxySelector.setDefault(systemSelector)
        try {
            val gateway = TestRoutingGateway().apply {
                route = KunRouteInfo(KunRouteAction.DIRECT)
                token = 0L
            }
            val client = KunRoutedClientFactory.configureClient(
                OkHttpClient.Builder().proxy(explicitProxy),
                scope,
                gateway,
                null,
                LoopbackProxyAuthenticator { endpoint() },
            ).build()

            assertNull(client.proxy)
            assertNotSame(systemSelector, client.proxySelector)
            assertEquals(
                listOf(systemProxy),
                client.proxySelector.select(URI("https://example.com")),
                "the explicit builder proxy is cleared; the system selector decides the proxy",
            )
        } finally {
            ProxySelector.setDefault(previous)
        }
    }

    @Test
    fun `reconfiguring a proxy builder to direct clears the stale VPN proxy and authenticator`() {
        val proxyGateway = TestRoutingGateway().apply {
            route = KunRouteInfo(KunRouteAction.PROXY, profileId = "p")
            token = 3L
        }
        val directGateway = TestRoutingGateway().apply {
            route = KunRouteInfo(KunRouteAction.DIRECT)
            token = 0L
        }
        val auth = LoopbackProxyAuthenticator { endpoint() }
        val selector = object : ProxySelector() {
            override fun select(uri: URI?): List<Proxy> = emptyList()
            override fun connectFailed(uri: URI?, sa: java.net.SocketAddress?, ioe: java.io.IOException?) =
                Unit
        }
        val builder = OkHttpClient.Builder().proxySelector(selector)

        val proxyClient = KunRoutedClientFactory.configureClient(
            builder,
            scope,
            proxyGateway,
            endpoint(),
            auth,
        ).build()
        assertNull(proxyClient.proxy)
        assertEquals(
            listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 18080))),
            proxyClient.proxySelector.select(URI("https://example.com")),
        )
        val proxySelector = proxyClient.proxySelector
        assertSame(auth, proxyClient.proxyAuthenticator)

        val directClient = KunRoutedClientFactory.configureClient(
            builder,
            scope,
            directGateway,
            null,
            auth,
        ).build()

        assertNull(directClient.proxy)
        assertNotSame(proxySelector, directClient.proxySelector)
        assertNotSame(KunDefaultProxySelector.systemProxySelector(), directClient.proxySelector)
        assertSame(Authenticator.NONE, directClient.proxyAuthenticator)
        assertTrue(directClient.interceptors.first() is KunDirectRouteGuardInterceptor)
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
        assertNotSame(first.proxySelector, second.proxySelector)
        assertNotSame(first.proxySelector, direct.proxySelector)
        assertNotSame(second.proxySelector, direct.proxySelector)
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

        // An explicit OkHttp proxy field would make OkHttp swap in the shared NullProxySelector;
        // routed clients carry the proxy solely through their unique fixed selector.
        assertNull(client.proxy)
        val selected = client.proxySelector.select(URI("https://example.com"))
        assertEquals(1, selected.size)
        val proxy = selected.single()
        assertFalse(proxy === Proxy.NO_PROXY)
        assertEquals(Proxy.Type.HTTP, proxy.type())
        val address = proxy.address() as InetSocketAddress
        assertEquals(ep.httpHost, address.hostString)
        assertEquals(ep.httpPort, address.port)
        assertSame(sharedAuth, client.proxyAuthenticator)
        assertNull(client.cache)
        assertFalse(client.proxySelector === selector)
        assertNotSame(KunDefaultProxySelector.systemProxySelector(), client.proxySelector)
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

        assertNull(client.proxy)
        val selected = client.proxySelector.select(URI("https://example.com"))
        assertEquals(1, selected.size)
        val proxy = selected.single()
        assertEquals(Proxy.Type.HTTP, proxy.type())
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

        assertNull(client.proxy)
        val selected = client.proxySelector.select(URI("https://example.com"))
        assertEquals(1, selected.size)
        val proxy = selected.single()
        assertFalse(proxy === Proxy.NO_PROXY)
        assertEquals(Proxy.Type.HTTP, proxy.type())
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
        assertNull(client.proxy)
        assertEquals(
            listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress(ProxyEndpointStore.HOST, 1))),
            client.proxySelector.select(URI("https://example.com")),
        )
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
        assertNull(client.proxy)
        val proxy = client.proxySelector.select(URI("http://probe.invalid/")).single()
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

    @Test
    fun `requests use the selector-chosen proxy and the live authenticator answers a 407`() {
        val server = LocalProxyServer()
        try {
            val ep = endpoint().copy(httpPort = server.port)
            val gateway = TestRoutingGateway().apply {
                route = KunRouteInfo(KunRouteAction.PROXY, profileId = "p")
                token = 3L
            }
            val auth = LoopbackProxyAuthenticator { ep }
            val client = KunRoutedClientFactory.configureClient(
                OkHttpClient.Builder().callTimeout(10, java.util.concurrent.TimeUnit.SECONDS),
                scope,
                gateway,
                ep,
                auth,
            ).build()
            assertNull(client.proxy)

            client.newCall(Request.Builder().url("http://probe.invalid/").build()).execute().use { response ->
                assertEquals(200, response.code)
                assertEquals("ok", response.body.string())
            }

            val requests = server.requests.toList()
            assertEquals(2, requests.size)
            assertEquals("GET http://probe.invalid/ HTTP/1.1", requests[0].first())
            assertFalse(
                requests[0].any { it.startsWith("Proxy-Authorization:", ignoreCase = true) },
                "the first request must be unauthenticated so the proxy challenges it",
            )
            assertTrue(
                requests[1].any {
                    it.equals("Proxy-Authorization: ${basic(ep.username, ep.password)}", ignoreCase = true)
                },
                "the live authenticator must answer the 407 through the selector-chosen proxy",
            )
        } finally {
            server.close()
        }
    }

    @Test
    fun `every routed client gets a unique selector identity across routes and scopes`() {
        val sourceScope = KunRouteScope.Source { 42L }
        val ep = endpoint()
        val auth = LoopbackProxyAuthenticator { ep }

        fun build(
            action: KunRouteAction,
            clientScope: KunRouteScope,
            token: Long,
        ): OkHttpClient {
            val gateway = TestRoutingGateway().apply {
                route = when (action) {
                    KunRouteAction.DIRECT -> KunRouteInfo(action)
                    KunRouteAction.PROXY -> KunRouteInfo(action, profileId = "p")
                    KunRouteAction.FAIL -> KunRouteInfo(
                        action,
                        failureCode = VpnFailure.NO_ACTIVE_PROFILE.name,
                        failureMessage = "none",
                    )
                }
                this.token = token
            }
            return KunRoutedClientFactory.configureClient(
                OkHttpClient.Builder(),
                clientScope,
                gateway,
                if (action == KunRouteAction.DIRECT) null else ep,
                auth,
            ).build()
        }

        for (action in KunRouteAction.entries) {
            val token = if (action == KunRouteAction.DIRECT) 0L else 3L
            val appDefault = build(action, scope, token)
            val sourceFirst = build(action, sourceScope, token)
            val sourceRebuild = build(action, sourceScope, token)

            assertNull(appDefault.proxy)
            assertNull(sourceFirst.proxy)
            assertNull(sourceRebuild.proxy)
            assertNotSame(appDefault.proxySelector, sourceFirst.proxySelector)
            assertNotSame(sourceFirst.proxySelector, sourceRebuild.proxySelector)
            assertNotSame(appDefault.proxySelector, sourceRebuild.proxySelector)
            assertNotSame(KunDefaultProxySelector.systemProxySelector(), appDefault.proxySelector)
            assertNotSame(KunDefaultProxySelector.systemProxySelector(), sourceFirst.proxySelector)
        }
    }

    @Test
    fun `reconfiguring the same builder yields a fresh selector and prior selectors stay immutable`() {
        val proxyGateway = TestRoutingGateway().apply {
            route = KunRouteInfo(KunRouteAction.PROXY, profileId = "p")
            token = 3L
        }
        val failGateway = TestRoutingGateway().apply {
            route = KunRouteInfo(
                KunRouteAction.FAIL,
                failureCode = VpnFailure.NO_ACTIVE_PROFILE.name,
                failureMessage = "none",
            )
            token = 4L
        }
        val ep = endpoint()
        val auth = LoopbackProxyAuthenticator { ep }
        val builder = OkHttpClient.Builder()

        val proxyClient = KunRoutedClientFactory.configureClient(
            builder,
            scope,
            proxyGateway,
            ep,
            auth,
        ).build()
        val proxySelector = proxyClient.proxySelector
        val failClient = KunRoutedClientFactory.configureClient(
            builder,
            scope,
            failGateway,
            ep,
            auth,
        ).build()
        val failSelector = failClient.proxySelector

        assertNotSame(proxySelector, failSelector)
        assertNull(failClient.proxy)
        assertEquals(
            listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress(ProxyEndpointStore.HOST, 1))),
            failSelector.select(URI("https://example.com")),
            "FAIL always selects the dead placeholder",
        )
        // The earlier selector is not mutated by the builder's reconfigure: it still selects the
        // endpoint the proxy client was built for.
        assertEquals(
            listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress(ep.httpHost, ep.httpPort))),
            proxySelector.select(URI("https://example.com")),
        )
    }

    @Test
    fun `proxy route with an invalid endpoint normalizes to the dead selector`() {
        val gateway = TestRoutingGateway().apply {
            route = KunRouteInfo(KunRouteAction.PROXY, profileId = "p")
            token = 3L
        }
        val auth = LoopbackProxyAuthenticator { endpoint() }
        val dead = listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress(ProxyEndpointStore.HOST, 1)))

        val badPort = KunRoutedClientFactory.configureClient(
            OkHttpClient.Builder(),
            scope,
            gateway,
            endpoint().copy(httpPort = 0),
            auth,
        ).build()
        val badHost = KunRoutedClientFactory.configureClient(
            OkHttpClient.Builder(),
            scope,
            gateway,
            endpoint().copy(httpHost = "192.0.2.1"),
            auth,
        ).build()

        assertNull(badPort.proxy)
        assertEquals(dead, badPort.proxySelector.select(URI("https://example.com")))
        assertNull(badHost.proxy)
        assertEquals(dead, badHost.proxySelector.select(URI("https://example.com")))
    }

    @Test
    fun `unique selector identity makes every routed source client fail the Cronet guard`() {
        val sourceScope = KunRouteScope.Source { 42L }
        val ep = endpoint()
        val auth = LoopbackProxyAuthenticator { ep }

        fun build(
            action: KunRouteAction,
            clientScope: KunRouteScope,
        ): OkHttpClient {
            val gateway = TestRoutingGateway().apply {
                route = when (action) {
                    KunRouteAction.DIRECT -> KunRouteInfo(action)
                    KunRouteAction.PROXY -> KunRouteInfo(action, profileId = "p")
                    KunRouteAction.FAIL -> KunRouteInfo(
                        action,
                        failureCode = VpnFailure.NO_ACTIVE_PROFILE.name,
                        failureMessage = "none",
                    )
                }
                token = if (action == KunRouteAction.DIRECT) 0L else 3L
            }
            return KunRoutedClientFactory.configureClient(
                OkHttpClient.Builder(),
                clientScope,
                gateway,
                if (action == KunRouteAction.DIRECT) null else ep,
                auth,
            ).build()
        }

        // KeiSource builds its source client as `network.client.newBuilder()...build()` and adds
        // CronetInterceptor, which compares the call client with app-default NetworkHelper.client.
        // The guard must reject Cronet (fall back to OkHttp) for every route action.
        fun cronetGuardRejects(client: OkHttpClient, appDefault: OkHttpClient): Boolean =
            client.proxy != appDefault.proxy ||
                client.proxySelector !== appDefault.proxySelector ||
                client.proxyAuthenticator !== Authenticator.NONE ||
                client.authenticator !== Authenticator.NONE

        for (action in KunRouteAction.entries) {
            val appDefault = build(action, scope)
            val sourceClient = build(action, sourceScope)
            val sourceDerived = sourceClient.newBuilder().build()

            assertNull(sourceClient.proxy)
            assertNull(sourceDerived.proxy)
            assertSame(sourceClient.proxySelector, sourceDerived.proxySelector)
            assertTrue(
                sourceClient.proxySelector !== appDefault.proxySelector,
                "source and app-default selectors must differ on $action",
            )
            assertTrue(
                cronetGuardRejects(sourceClient, appDefault),
                "source client must fall back to OkHttp on $action",
            )
            assertTrue(
                cronetGuardRejects(sourceDerived, appDefault),
                "newBuilder-derived source client must fall back to OkHttp on $action",
            )
        }
    }
}
