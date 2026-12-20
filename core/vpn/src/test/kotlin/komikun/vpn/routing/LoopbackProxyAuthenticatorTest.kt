// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.routing

import komikun.vpn.tunnel.ProxyEndpoint
import komikun.vpn.tunnel.ProxyEndpointStore
import okhttp3.Address
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.Base64

class LoopbackProxyAuthenticatorTest {

    private fun endpoint(
        host: String = "127.0.0.1",
        port: Int = 18080,
        username: String = "u".repeat(16),
        password: String = "p".repeat(16),
    ) = ProxyEndpoint(
        httpHost = host,
        httpPort = port,
        webViewHost = host,
        webViewPort = port + 1,
        username = username,
        password = password,
    )

    private fun request(): Request =
        Request.Builder().url("http://probe.invalid/").header("X-Test", "kept").build()

    private fun routeFor(proxy: Proxy): Route {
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
        val socketAddress = (proxy.address() as? InetSocketAddress)
            ?: InetSocketAddress("127.0.0.1", 80)
        return Route(address, proxy, socketAddress)
    }

    private fun httpRoute(host: String, port: Int): Route =
        routeFor(Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port)))

    private fun basic(username: String, password: String): String =
        "Basic " + Base64.getEncoder().encodeToString("$username:$password".toByteArray(Charsets.UTF_8))

    @Test
    fun `answers a 407 challenge with the expected Basic header and preserves the request`() {
        val ep = endpoint()
        val auth = LoopbackProxyAuthenticator { ep }
        val response = responseWith(request(), code = 407)

        val retried = auth.authenticate(httpRoute(ep.httpHost, ep.httpPort), response)

        assertNotNull(retried)
        assertEquals(basic(ep.username, ep.password), retried!!.header(LoopbackProxyAuthenticator.PROXY_AUTH_HEADER))
        assertEquals("http://probe.invalid/", retried.url.toString())
        assertEquals("kept", retried.header("X-Test"))
    }

    @Test
    fun `non-407 response is never answered`() {
        val ep = endpoint()
        val auth = LoopbackProxyAuthenticator { ep }
        val response = responseWith(request(), code = 200)

        assertNull(auth.authenticate(httpRoute(ep.httpHost, ep.httpPort), response))
    }

    @Test
    fun `Basic header uses the RFC 7617 known vector`() {
        val ep = endpoint(username = "Aladdin", password = "open sesame")
        val auth = LoopbackProxyAuthenticator { ep }

        val retried = auth.authenticate(httpRoute("127.0.0.1", 18080), responseWith(request(), code = 407))

        assertEquals(
            "Basic QWxhZGRpbjpvcGVuIHNlc2FtZQ==",
            retried?.header(LoopbackProxyAuthenticator.PROXY_AUTH_HEADER),
        )
    }

    @Test
    fun `rotation behind the same authenticator produces the new credentials header`() {
        val credentials = ArrayDeque(
            listOf(
                "userAAA_12345678" to "passAAA_12345678",
                "userBBB_12345678" to "passBBB_12345678",
            ),
        )
        val store = ProxyEndpointStore(
            portAllocator = { 20000 to 20001 },
            credentialGenerator = { credentials.removeFirst() },
        )
        val auth = LoopbackProxyAuthenticator { store.currentOrNull() }
        val firstEndpoint = store.ensureEndpoint()
        val route = httpRoute(firstEndpoint.httpHost, firstEndpoint.httpPort)

        val first = auth.authenticate(route, responseWith(request(), code = 407))
        assertNotNull(first)
        assertEquals(
            basic(firstEndpoint.username, firstEndpoint.password),
            first!!.header(LoopbackProxyAuthenticator.PROXY_AUTH_HEADER),
        )

        val rotated = store.rotateCredentials()
        assertEquals(firstEndpoint.portGeneration, rotated.portGeneration)
        assertTrue(rotated.credentialGeneration > firstEndpoint.credentialGeneration)

        val second = auth.authenticate(route, responseWith(request(), code = 407))
        assertNotNull(second)
        assertEquals(
            basic(rotated.username, rotated.password),
            second!!.header(LoopbackProxyAuthenticator.PROXY_AUTH_HEADER),
        )
        assertNotEquals(
            first.header(LoopbackProxyAuthenticator.PROXY_AUTH_HEADER),
            second.header(LoopbackProxyAuthenticator.PROXY_AUTH_HEADER),
        )
    }

    @Test
    fun `stale failed credentials header fails closed without a retry`() {
        val current = endpoint(username = "newUser_12345678", password = "newPass_12345678")
        val auth = LoopbackProxyAuthenticator { current }
        val failedRequest = request().newBuilder()
            .header(
                LoopbackProxyAuthenticator.PROXY_AUTH_HEADER,
                basic("oldUser_12345678", "oldPass_12345678"),
            )
            .build()

        assertNull(
            auth.authenticate(
                httpRoute(current.httpHost, current.httpPort),
                responseWith(failedRequest, code = 407),
            ),
        )
    }

    @Test
    fun `a request that already carries the matching header may still be answered while under the cap`() {
        val ep = endpoint()
        val auth = LoopbackProxyAuthenticator { ep }
        val alreadyAuthorized = request().newBuilder()
            .header(LoopbackProxyAuthenticator.PROXY_AUTH_HEADER, basic(ep.username, ep.password))
            .build()

        val retried = auth.authenticate(
            httpRoute(ep.httpHost, ep.httpPort),
            responseWith(alreadyAuthorized, code = 407),
        )

        assertNotNull(retried)
        assertEquals(
            basic(ep.username, ep.password),
            retried!!.header(LoopbackProxyAuthenticator.PROXY_AUTH_HEADER),
        )
    }

    @Test
    fun `retry cap stops a stubborn challenge loop`() {
        val ep = endpoint()
        val auth = LoopbackProxyAuthenticator { ep }
        val route = httpRoute(ep.httpHost, ep.httpPort)

        val firstResponse = responseWith(request(), code = 407)
        val firstRetry = auth.authenticate(route, firstResponse)
        assertNotNull(firstRetry)

        // The proxy answers the retried request with another 407: the response chain now has a
        // prior response and the current request already carried the header (cap reached).
        val secondResponse = responseWith(firstRetry!!, code = 407, prior = firstResponse)
        assertNull(auth.authenticate(route, secondResponse))
    }

    @Test
    fun `wrong host port proxy type null route or missing endpoint returns null`() {
        val ep = endpoint(host = "127.0.0.1", port = 18080)
        val auth = LoopbackProxyAuthenticator { ep }
        val response = responseWith(request(), code = 407)

        assertNull(auth.authenticate(httpRoute("127.0.0.1", 18081), response))
        assertNull(auth.authenticate(httpRoute("10.0.0.1", 18080), response))
        assertNull(auth.authenticate(httpRoute("localhost", 18080), response))
        assertNull(auth.authenticate(routeFor(Proxy.NO_PROXY), response))
        assertNull(
            auth.authenticate(
                routeFor(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", 18080))),
                response,
            ),
        )
        assertNull(auth.authenticate(null, response))

        val missingEndpoint = LoopbackProxyAuthenticator { null }
        assertNull(missingEndpoint.authenticate(httpRoute("127.0.0.1", 18080), response))
    }

    @Test
    fun `IPv6 loopback literal matches its expanded host string`() {
        val ep = endpoint(host = "::1", port = 18080)
        val auth = LoopbackProxyAuthenticator { ep }

        val retried = auth.authenticate(httpRoute("::1", 18080), responseWith(request(), code = 407))

        assertNotNull(retried)
        assertEquals(
            basic(ep.username, ep.password),
            retried!!.header(LoopbackProxyAuthenticator.PROXY_AUTH_HEADER),
        )
    }

    @Test
    fun `authenticator tostring never carries credentials`() {
        val ep = endpoint(username = "SecretUser_123456", password = "SecretPass_123456")
        val auth = LoopbackProxyAuthenticator { ep }
        val text = auth.toString()
        assertFalse(text.contains(ep.username))
        assertFalse(text.contains(ep.password))
        assertFalse(text.contains(basic(ep.username, ep.password)))
    }
}
