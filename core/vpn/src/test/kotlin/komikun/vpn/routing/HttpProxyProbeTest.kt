// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.routing

import komikun.vpn.tunnel.HttpProxyProbe
import komikun.vpn.tunnel.HttpProxyProbeFailure
import komikun.vpn.tunnel.HttpProxyProbeResult
import komikun.vpn.tunnel.ProxyEndpoint
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.Collections

class HttpProxyProbeTest {

    private class FakeProxyServer(
        handler: (Socket, Int) -> Unit,
    ) : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port: Int = server.localPort
        private val thread = Thread({
            var index = 0
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (_: Exception) {
                    break
                }
                try {
                    handler(socket, index++)
                } catch (_: Throwable) {
                } finally {
                    runCatching { socket.close() }
                }
            }
        }, "fake-proxy").apply {
            isDaemon = true
            start()
        }

        override fun close() {
            runCatching { server.close() }
        }
    }

    private fun readRequest(socket: Socket): List<String> {
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.ISO_8859_1))
        val lines = mutableListOf<String>()
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
            lines += line
        }
        return lines
    }

    private fun write(
        socket: Socket,
        text: String,
    ) {
        socket.getOutputStream().apply {
            write(text.toByteArray(Charsets.ISO_8859_1))
            flush()
        }
    }

    private val username = "SecretUser_123456"
    private val password = "SecretPass_123456"

    private fun endpoint(
        port: Int,
        host: String = "127.0.0.1",
    ) = ProxyEndpoint(
        httpHost = host,
        httpPort = port,
        webViewHost = host,
        webViewPort = if (port == 65535) port else port + 1,
        username = username,
        password = password,
    )

    private fun expectedBasic(): String =
        "Basic " + Base64.getEncoder().encodeToString("$username:$password".toByteArray(Charsets.UTF_8))

    private fun challenge407(authenticate: String = "Basic realm=\"wireproxy\""): String =
        "HTTP/1.1 407 Proxy Authentication Required\r\n" +
            "Proxy-Authenticate: $authenticate\r\n" +
            "Content-Length: 0\r\n" +
            "Connection: close\r\n\r\n"

    private fun status(code: Int): String =
        "HTTP/1.1 $code Status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"

    @Test
    fun `407 with Basic challenge then authenticated non-407 answers accepted`() {
        val requests = Collections.synchronizedList(mutableListOf<List<String>>())
        val server = FakeProxyServer { socket, index ->
            requests += readRequest(socket)
            if (index == 0) {
                write(socket, challenge407())
            } else {
                write(socket, status(502))
            }
        }
        try {
            val result = HttpProxyProbe(connectTimeoutMs = 1_000, readTimeoutMs = 1_000)
                .probe(endpoint(server.port))

            assertEquals(HttpProxyProbeResult.Accepted, result)
            assertEquals(2, requests.size)
            val unauthenticated = requests[0]
            assertEquals("GET http://probe.invalid/ HTTP/1.1", unauthenticated.first())
            assertTrue(unauthenticated.any { it.equals("Host: probe.invalid", ignoreCase = true) })
            assertTrue(unauthenticated.any { it.equals("Proxy-Connection: close", ignoreCase = true) })
            assertFalse(unauthenticated.any { it.startsWith("Proxy-Authorization:", ignoreCase = true) })
            val authenticated = requests[1]
            assertTrue(
                authenticated.any { it.equals("Proxy-Authorization: ${expectedBasic()}", ignoreCase = true) },
                "expected the Basic credential header on the authenticated request",
            )
        } finally {
            server.close()
        }
    }

    @Test
    fun `authenticated response accepts any non-407 valid status code`() {
        for (code in listOf(200, 204, 400, 502, 504)) {
            val server = FakeProxyServer { socket, index ->
                readRequest(socket)
                write(socket, if (index == 0) challenge407() else status(code))
            }
            try {
                val result = HttpProxyProbe(connectTimeoutMs = 1_000, readTimeoutMs = 1_000)
                    .probe(endpoint(server.port))
                assertEquals(HttpProxyProbeResult.Accepted, result, "code $code")
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun `authenticated 407 is rejected immediately`() {
        val requests = Collections.synchronizedList(mutableListOf<List<String>>())
        val server = FakeProxyServer { socket, index ->
            requests += readRequest(socket)
            write(socket, challenge407())
        }
        try {
            val result = HttpProxyProbe(connectTimeoutMs = 1_000, readTimeoutMs = 1_000)
                .probe(endpoint(server.port))

            assertTrue(result is HttpProxyProbeResult.Failed)
            assertEquals(HttpProxyProbeFailure.AUTH_REJECTED, (result as HttpProxyProbeResult.Failed).reason)
            assertEquals(2, requests.size)
        } finally {
            server.close()
        }
    }

    @Test
    fun `407 without a Basic challenge is rejected`() {
        val server = FakeProxyServer { socket, _ ->
            readRequest(socket)
            write(socket, challenge407(authenticate = "Digest realm=\"proxy\", nonce=\"x\""))
        }
        try {
            val result = HttpProxyProbe(connectTimeoutMs = 1_000, readTimeoutMs = 1_000)
                .probe(endpoint(server.port))

            assertTrue(result is HttpProxyProbeResult.Failed)
            assertEquals(HttpProxyProbeFailure.BAD_CHALLENGE, (result as HttpProxyProbeResult.Failed).reason)
        } finally {
            server.close()
        }
    }

    @Test
    fun `unauthenticated non-407 answer is a failed challenge`() {
        val server = FakeProxyServer { socket, _ ->
            readRequest(socket)
            write(socket, status(200))
        }
        try {
            val result = HttpProxyProbe(connectTimeoutMs = 1_000, readTimeoutMs = 1_000)
                .probe(endpoint(server.port))

            assertTrue(result is HttpProxyProbeResult.Failed)
            assertEquals(HttpProxyProbeFailure.BAD_CHALLENGE, (result as HttpProxyProbeResult.Failed).reason)
        } finally {
            server.close()
        }
    }

    @Test
    fun `connect refused is reported as CONNECT_FAILED`() {
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val result = HttpProxyProbe(connectTimeoutMs = 200, readTimeoutMs = 200)
            .probe(endpoint(port))

        assertTrue(result is HttpProxyProbeResult.Failed)
        assertEquals(HttpProxyProbeFailure.CONNECT_FAILED, (result as HttpProxyProbeResult.Failed).reason)
    }

    @Test
    fun `EOF before a status line is IO_FAILED`() {
        val server = FakeProxyServer { socket, _ ->
            readRequest(socket)
            // Close without writing anything.
        }
        try {
            val result = HttpProxyProbe(connectTimeoutMs = 1_000, readTimeoutMs = 1_000)
                .probe(endpoint(server.port))

            assertTrue(result is HttpProxyProbeResult.Failed)
            assertEquals(HttpProxyProbeFailure.IO_FAILED, (result as HttpProxyProbeResult.Failed).reason)
        } finally {
            server.close()
        }
    }

    @Test
    fun `garbage status line is PROTOCOL_ERROR`() {
        val server = FakeProxyServer { socket, _ ->
            readRequest(socket)
            write(socket, "THIS IS NOT HTTP\r\n\r\n")
        }
        try {
            val result = HttpProxyProbe(connectTimeoutMs = 1_000, readTimeoutMs = 1_000)
                .probe(endpoint(server.port))

            assertTrue(result is HttpProxyProbeResult.Failed)
            assertEquals(HttpProxyProbeFailure.PROTOCOL_ERROR, (result as HttpProxyProbeResult.Failed).reason)
        } finally {
            server.close()
        }
    }

    @Test
    fun `read timeout is reported as TIMEOUT`() {
        val server = FakeProxyServer { socket, _ ->
            readRequest(socket)
            Thread.sleep(350)
            runCatching { write(socket, challenge407()) }
        }
        try {
            val result = HttpProxyProbe(connectTimeoutMs = 1_000, readTimeoutMs = 100)
                .probe(endpoint(server.port))

            assertTrue(result is HttpProxyProbeResult.Failed)
            assertEquals(HttpProxyProbeFailure.TIMEOUT, (result as HttpProxyProbeResult.Failed).reason)
        } finally {
            server.close()
        }
    }

    @Test
    fun `non-loopback endpoint is rejected without connecting`() {
        val result = HttpProxyProbe().probe(endpoint(port = 18080, host = "10.0.0.1"))

        assertTrue(result is HttpProxyProbeResult.Failed)
        assertEquals(HttpProxyProbeFailure.INVALID_ENDPOINT, (result as HttpProxyProbeResult.Failed).reason)
    }

    @Test
    fun `no failure detail or tostring leaks credentials or authorization header value`() {
        val server = FakeProxyServer { socket, index ->
            readRequest(socket)
            write(socket, challenge407())
        }
        try {
            val probe = HttpProxyProbe(connectTimeoutMs = 1_000, readTimeoutMs = 1_000)
            val result = probe.probe(endpoint(server.port))
            val failed = result as HttpProxyProbeResult.Failed
            assertNotNull(failed.detail)
            val text = "$failed|${failed.detail}|$probe"
            assertFalse(text.contains(username), "username leaked: $text")
            assertFalse(text.contains(password), "password leaked: $text")
            assertFalse(text.contains(expectedBasic()), "basic header leaked: $text")
            assertFalse(text.contains(Base64.getEncoder().encodeToString("$username:$password".toByteArray())), "base64 leaked: $text")
        } finally {
            server.close()
        }
    }
}
