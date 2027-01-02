// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.relay

import komikun.vpn.tunnel.ProxyEndpoint
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

private val USERNAME = "SecretUser_123456"
private val PASSWORD = "SecretPass_123456"

private fun expectedBasic(
    username: String = USERNAME,
    password: String = PASSWORD,
): String = "Basic " + Base64.getEncoder().encodeToString("$username:$password".toByteArray(Charsets.UTF_8))

private fun endpoint(
    port: Int,
    username: String = USERNAME,
    password: String = PASSWORD,
    portGeneration: Long = 1L,
): ProxyEndpoint = ProxyEndpoint(
    httpHost = "127.0.0.1",
    httpPort = port,
    username = username,
    password = password,
    portGeneration = portGeneration,
    credentialGeneration = portGeneration,
)

private class Head(
    val firstLine: String,
    val headers: List<Pair<String, String>>,
) {
    val method: String get() = firstLine.substringBefore(' ')
    val target: String get() = firstLine.split(' ').getOrElse(1) { "" }

    fun values(name: String): List<String> =
        headers.filter { it.first.equals(name, ignoreCase = true) }.map { it.second }

    fun value(name: String): String? = values(name).firstOrNull()
}

private fun readLine(input: InputStream): String {
    val out = ByteArrayOutputStream()
    while (true) {
        val b = input.read()
        if (b == -1) break
        if (b == '\n'.code) break
        if (b != '\r'.code) out.write(b)
    }
    return out.toByteArray().toString(Charsets.ISO_8859_1)
}

private fun readHead(input: InputStream): Head {
    val first = readLine(input)
    val headers = mutableListOf<Pair<String, String>>()
    if (first.isEmpty()) return Head("", headers)
    while (true) {
        val line = readLine(input)
        if (line.isEmpty()) break
        val colon = line.indexOf(':')
        if (colon <= 0) throw IOException("Malformed test header: $line")
        headers += line.substring(0, colon).trim() to line.substring(colon + 1).trim()
    }
    return Head(first, headers)
}

private fun readExactly(input: InputStream, count: Long): ByteArray {
    val out = ByteArray(count.toInt())
    var offset = 0
    while (offset < out.size) {
        val read = input.read(out, offset, out.size - offset)
        if (read < 0) throw EOFException("Unexpected EOF after $offset of ${out.size} bytes")
        offset += read
    }
    return out
}

private fun readUntilEof(input: InputStream): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val read = try {
            input.read(buffer)
        } catch (_: SocketException) {
            -1
        }
        if (read < 0) break
        if (read > 0) out.write(buffer, 0, read)
    }
    return out.toByteArray()
}

private fun readChunkedBody(input: InputStream): ByteArray {
    val out = ByteArrayOutputStream()
    while (true) {
        val sizeLine = readLine(input)
        val size = sizeLine.substringBefore(';').trim().toInt(16)
        if (size == 0) {
            while (true) {
                val trailer = readLine(input)
                if (trailer.isEmpty()) break
            }
            return out.toByteArray()
        }
        out.write(readExactly(input, size.toLong()))
        val crlf = readExactly(input, 2)
        assertEquals("\r\n", String(crlf, Charsets.ISO_8859_1))
    }
}

private fun writeResponse(
    output: OutputStream,
    statusLine: String,
    headers: List<Pair<String, String>> = emptyList(),
    body: ByteArray = ByteArray(0),
) {
    val builder = StringBuilder(statusLine).append("\r\n")
    for ((name, value) in headers) builder.append(name).append(": ").append(value).append("\r\n")
    if (headers.none { it.first.equals("Content-Length", true) || it.first.equals("Transfer-Encoding", true) }) {
        builder.append("Content-Length: ").append(body.size).append("\r\n")
    }
    builder.append("\r\n")
    output.write(builder.toString().toByteArray(Charsets.ISO_8859_1))
    if (body.isNotEmpty()) output.write(body)
    output.flush()
}

private fun echoAfterHead(
    input: InputStream,
    output: OutputStream,
    responseHead: String = "HTTP/1.1 200 Connection Established\r\n\r\n",
    greeting: String = "",
    onClosed: (() -> Unit)? = null,
) {
    try {
        output.write((responseHead + greeting).toByteArray(Charsets.ISO_8859_1))
        output.flush()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val read = try {
                input.read(buffer)
            } catch (_: Exception) {
                break
            }
            if (read < 0) break
            if (read == 0) continue
            try {
                output.write(buffer, 0, read)
                output.flush()
            } catch (_: Exception) {
                break
            }
        }
    } finally {
        onClosed?.invoke()
    }
}

private class TestServer(private val handler: (Socket) -> Unit) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val port: Int = server.localPort
    val accepted = AtomicInteger(0)
    private val sockets: MutableSet<Socket> = Collections.synchronizedSet(mutableSetOf())

    private val acceptThread = Thread({
        while (!server.isClosed) {
            val socket = try {
                server.accept()
            } catch (_: Exception) {
                break
            }
            accepted.incrementAndGet()
            sockets += socket
            Thread({
                try {
                    handler(socket)
                } catch (_: Throwable) {
                } finally {
                    sockets -= socket
                    runCatching { socket.close() }
                }
            }, "test-server-$port").apply {
                isDaemon = true
                start()
            }
        }
    }, "test-accept-$port").apply {
        isDaemon = true
        start()
    }

    override fun close() {
        runCatching { server.close() }
        val snapshot = synchronized(sockets) { sockets.toList().also { sockets.clear() } }
        snapshot.forEach { runCatching { it.close() } }
        runCatching { acceptThread.join(500) }
    }
}

private fun startAuthenticatedProxy(
    expectedAuth: () -> String,
    observed: MutableList<Head> = Collections.synchronizedList(mutableListOf()),
    handler: (Head, BufferedInputStream, OutputStream, Socket) -> Unit,
): TestServer = TestServer { socket ->
    val input = BufferedInputStream(socket.getInputStream())
    val output = socket.getOutputStream()
    val head = readHead(input)
    if (head.firstLine.isNotEmpty()) {
        observed += head
        val auths = head.values("Proxy-Authorization")
        if (auths.size != 1 || auths.single() != expectedAuth()) {
            writeResponse(
                output,
                "HTTP/1.1 407 Proxy Authentication Required",
                listOf(
                    "Proxy-Authenticate" to "Basic realm=\"wireproxy\"",
                    "Connection" to "close",
                ),
                "denied".toByteArray(Charsets.ISO_8859_1),
            )
        } else {
            handler(head, input, output, socket)
        }
    }
}

private class RawClient(port: Int) : AutoCloseable {
    val socket: Socket = Socket().apply {
        soTimeout = 5_000
        tcpNoDelay = true
        connect(InetSocketAddress("127.0.0.1", port), 2_000)
    }
    val input = BufferedInputStream(socket.getInputStream())
    val output: OutputStream = socket.getOutputStream()

    fun send(text: String) {
        output.write(text.toByteArray(Charsets.ISO_8859_1))
        output.flush()
    }

    fun send(bytes: ByteArray) {
        output.write(bytes)
        output.flush()
    }

    fun readHead(): Head = readHead(input)

    fun readExactly(count: Int): ByteArray = readExactly(input, count.toLong())

    fun readUntilEof(): ByteArray = readUntilEof(input)

    fun readChunkedBody(): ByteArray = readChunkedBody(input)

    override fun close() {
        runCatching { socket.close() }
    }
}

class LoopbackHttpRelayTest {

    private fun newRelay(
        endpointProvider: () -> ProxyEndpoint?,
        tunnelAvailable: () -> Boolean = { true },
        handshakeTimeoutMillis: Int = 2_000,
        streamIdleTimeoutMillis: Int = 5_000,
        maxConnections: Int = LoopbackHttpRelay.DEFAULT_MAX_CONNECTIONS,
    ): LoopbackHttpRelay = LoopbackHttpRelay(
        endpointProvider = endpointProvider,
        tunnelAvailable = tunnelAvailable,
        connectTimeoutMillis = 2_000,
        handshakeTimeoutMillis = handshakeTimeoutMillis,
        streamIdleTimeoutMillis = streamIdleTimeoutMillis,
        maxConnections = maxConnections,
    )

    private fun firstNonLoopbackIpv4(): String? =
        NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress && !it.isAnyLocalAddress }
            ?.hostAddress

    @Test
    fun `relay binds only loopback on a real ephemeral port and stop closes the listener`() {
        val relay = newRelay(endpointProvider = { null })
        try {
            val first = relay.start()
            assertEquals("127.0.0.1", first.host)
            assertTrue(first.port in 1024..65535, "expected a real ephemeral port, got ${first.port}")
            assertEquals(first, relay.endpoint)

            val nonLoopback = firstNonLoopbackIpv4()
            if (nonLoopback != null) {
                assertThrows(IOException::class.java, {
                    Socket().use { it.connect(InetSocketAddress(nonLoopback, first.port), 500) }
                }, "relay must not bind a non-loopback interface ($nonLoopback)")
            }

            RawClient(first.port).use { client ->
                client.send("GET http://example.invalid/ HTTP/1.1\r\nHost: example.invalid\r\n\r\n")
                val head = client.readHead()
                assertEquals("HTTP/1.1 502 Bad Gateway", head.firstLine)
            }

            relay.stop()
            assertNull(relay.endpoint)
            relay.stop() // idempotent
            assertThrows(IOException::class.java, {
                Socket().use { it.connect(InetSocketAddress("127.0.0.1", first.port), 500) }
            }, "the listener must be closed after stop")

            val second = relay.start()
            assertTrue(second.port in 1024..65535)
            assertNotNull(relay.endpoint)
            relay.stop()
        } finally {
            relay.stop()
        }
    }

    private fun verifyConnectTunnel(authority: String) {
        val observed: MutableList<Head> = Collections.synchronizedList(mutableListOf())
        val proxy = startAuthenticatedProxy(
            expectedAuth = { expectedBasic() },
            observed = observed,
        ) { _, input, output, _ -> echoAfterHead(input, output) }
        val relay = newRelay(endpointProvider = { endpoint(proxy.port) })
        try {
            val relayEndpoint = relay.start()
            RawClient(relayEndpoint.port).use { client ->
                client.send(
                    "CONNECT $authority HTTP/1.1\r\n" +
                        "Host: $authority\r\n" +
                        "Proxy-Authorization: Basic AttackerValue\r\n" +
                        "Proxy-Connection: keep-alive\r\n" +
                        "\r\n",
                )
                val response = client.readHead()
                assertEquals("HTTP/1.1 200 Connection Established", response.firstLine)
                client.send("ping-$authority")
                val echoed = client.readExactly("ping-$authority".length)
                assertEquals("ping-$authority", String(echoed, Charsets.ISO_8859_1))
            }
            val head = observed.single()
            assertEquals("CONNECT $authority HTTP/1.1", head.firstLine)
            assertEquals("$authority", head.value("Host"))
            val auths = head.values("Proxy-Authorization")
            assertEquals(1, auths.size, "exactly one injected Proxy-Authorization expected")
            assertEquals(expectedBasic(), auths.single())
            assertFalse(head.headers.any { it.first.equals("Proxy-Connection", true) })
        } finally {
            relay.stop()
            proxy.close()
        }
    }

    @Test
    fun `CONNECT to a literal IPv4 authority injects auth and splices`() {
        verifyConnectTunnel("1.2.3.4:443")
    }

    @Test
    fun `CONNECT to a bracketed IPv6 authority preserves the literal and splices`() {
        verifyConnectTunnel("[2001:db8::1]:443")
    }

    @Test
    fun `CONNECT to a hostname authority injects auth and splices`() {
        verifyConnectTunnel("example.com:443")
    }

    @Test
    fun `CONNECT preserves bytes buffered after both request and response headers`() {
        val observed: MutableList<Head> = Collections.synchronizedList(mutableListOf())
        val proxy = startAuthenticatedProxy(
            expectedAuth = { expectedBasic() },
            observed = observed,
        ) { _, input, output, _ ->
            echoAfterHead(
                input,
                output,
                responseHead = "HTTP/1.1 200 Connection Established\r\n\r\n",
                greeting = "server-hello",
            )
        }
        val relay = newRelay(endpointProvider = { endpoint(proxy.port) })
        try {
            val relayEndpoint = relay.start()
            RawClient(relayEndpoint.port).use { client ->
                // Headers and the first payload bytes arrive in one client write.
                client.send(
                    "CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\nclient-early",
                )
                val response = client.readHead()
                assertEquals("HTTP/1.1 200 Connection Established", response.firstLine)
                // The proxy wrote headers + greeting in one write; the greeting must not be lost.
                val greeting = client.readExactly("server-hello".length)
                assertEquals("server-hello", String(greeting, Charsets.ISO_8859_1))
                val echoed = client.readExactly("client-early".length)
                assertEquals("client-early", String(echoed, Charsets.ISO_8859_1))
            }
            assertEquals(1, observed.size)
        } finally {
            relay.stop()
            proxy.close()
        }
    }

    @Test
    fun `plain GET strips caller auth injects tunnel auth and origin never sees proxy auth`() {
        val originObserved: MutableList<Head> = Collections.synchronizedList(mutableListOf())
        val origin = TestServer { socket ->
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            val head = readHead(input)
            originObserved += head
            writeResponse(
                output,
                "HTTP/1.1 200 OK",
                listOf("Connection" to "close"),
                "origin-ok".toByteArray(Charsets.ISO_8859_1),
            )
        }
        val proxyObserved: MutableList<Head> = Collections.synchronizedList(mutableListOf())
        val upstreamHeadersBeforeStrip: MutableList<List<Pair<String, String>>> =
            Collections.synchronizedList(mutableListOf())
        val proxy = startAuthenticatedProxy(
            expectedAuth = { expectedBasic() },
            observed = proxyObserved,
        ) { head, _, output, _ ->
            // Snapshot the headers the relay sent upstream before this fake proxy strips the
            // proxy-only headers, so the assertions prove the relay itself stripped the caller's
            // bogus Proxy-Authorization and injected exactly one tunnel credential.
            upstreamHeadersBeforeStrip += head.headers.toList()
            val target = head.target
            val rest = target.substringAfter("://", "")
            val path = rest.substring(rest.indexOf('/').coerceAtLeast(0)).ifEmpty { "/" }
            Socket().use { originSocket ->
                originSocket.connect(InetSocketAddress("127.0.0.1", origin.port), 2_000)
                val sb = StringBuilder("${head.method} $path HTTP/1.1\r\n")
                for ((name, value) in head.headers) {
                    if (name.equals("Proxy-Authorization", true) ||
                        name.equals("Proxy-Connection", true) ||
                        name.equals("Connection", true) ||
                        name.equals("Keep-Alive", true)
                    ) {
                        continue
                    }
                    sb.append(name).append(": ").append(value).append("\r\n")
                }
                sb.append("Connection: close\r\n\r\n")
                val originOut = originSocket.getOutputStream()
                originOut.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
                originOut.flush()
                val originResponse = readUntilEof(BufferedInputStream(originSocket.getInputStream()))
                output.write(originResponse)
                output.flush()
            }
        }
        val relay = newRelay(endpointProvider = { endpoint(proxy.port) })
        try {
            val relayEndpoint = relay.start()
            RawClient(relayEndpoint.port).use { client ->
                client.send(
                    "GET http://127.0.0.1:${origin.port}/hello HTTP/1.1\r\n" +
                        "Host: 127.0.0.1:${origin.port}\r\n" +
                        "Proxy-Authorization: Basic AttackerOne\r\n" +
                        "proxy-authorization: Basic AttackerTwo\r\n" +
                        "Proxy-Connection: keep-alive\r\n" +
                        "Connection: keep-alive\r\n" +
                        "X-Test: yes\r\n" +
                        "\r\n",
                )
                val response = client.readHead()
                assertEquals("HTTP/1.1 200 OK", response.firstLine)
                val body = client.readExactly("origin-ok".length)
                assertEquals("origin-ok", String(body, Charsets.ISO_8859_1))
                assertTrue(client.readUntilEof().isEmpty(), "relay must close the client after one request")
            }

            val proxyHead = proxyObserved.single()
            val auths = proxyHead.values("Proxy-Authorization")
            assertEquals(1, auths.size)
            assertEquals(expectedBasic(), auths.single())
            assertFalse(proxyHead.headers.any { it.second.contains("Attacker") })
            assertEquals("close", proxyHead.value("Connection"))
            assertEquals("yes", proxyHead.value("X-Test"))

            // Recorded at the fake proxy before it strips proxy headers: exactly one injected
            // credential, and the caller's two bogus Proxy-Authorization headers are gone.
            val receivedUpstream = upstreamHeadersBeforeStrip.single()
            val receivedAuth = receivedUpstream
                .filter { it.first.equals("Proxy-Authorization", ignoreCase = true) }
                .map { it.second }
            assertEquals(listOf(expectedBasic()), receivedAuth)
            assertFalse(receivedUpstream.any { it.second.contains("Attacker") })
            assertEquals(1, proxyObserved.size)

            val originHead = originObserved.single()
            assertTrue(originHead.values("Proxy-Authorization").isEmpty(), "origin must never see Proxy-Authorization")
            assertEquals("yes", originHead.value("X-Test"))
            assertEquals("127.0.0.1:${origin.port}", originHead.value("Host"))
        } finally {
            relay.stop()
            proxy.close()
            origin.close()
        }
    }

    @Test
    fun `relay toString never contains credentials`() {
        val relay = newRelay(endpointProvider = { endpoint(18080) })
        try {
            val text = relay.toString()
            assertFalse(text.contains(USERNAME), "username leaked into toString")
            assertFalse(text.contains(PASSWORD), "password leaked into toString")
            assertFalse(text.contains(expectedBasic()), "authorization header leaked into toString")
        } finally {
            relay.stop()
        }
    }

    @Test
    fun `credential rotation is resolved per connection without restarting the relay`() {
        val expectedAuth = AtomicReference(expectedBasic())
        val observed: MutableList<Head> = Collections.synchronizedList(mutableListOf())
        val proxy = startAuthenticatedProxy(
            expectedAuth = { expectedAuth.get() },
            observed = observed,
        ) { _, _, output, _ ->
            writeResponse(output, "HTTP/1.1 200 OK", listOf("Connection" to "close"), "ok".toByteArray())
        }
        val currentEndpoint = AtomicReference(endpoint(proxy.port))
        val relay = newRelay(endpointProvider = { currentEndpoint.get() })
        try {
            val relayEndpoint = relay.start()
            RawClient(relayEndpoint.port).use { client ->
                client.send("GET http://example.invalid/one HTTP/1.1\r\nHost: example.invalid\r\n\r\n")
                assertEquals("HTTP/1.1 200 OK", client.readHead().firstLine)
                assertEquals("ok", String(client.readExactly(2), Charsets.ISO_8859_1))
            }
            assertEquals(expectedBasic(), observed[0].values("Proxy-Authorization").single())

            val rotated = endpoint(
                proxy.port,
                username = "SecondUser_123456",
                password = "SecondPass_123456",
                portGeneration = 2L,
            )
            currentEndpoint.set(rotated)
            expectedAuth.set(expectedBasic("SecondUser_123456", "SecondPass_123456"))
            assertEquals(relayEndpoint, relay.endpoint, "the relay listener must not restart for credential rotation")
            RawClient(relayEndpoint.port).use { client ->
                client.send("GET http://example.invalid/two HTTP/1.1\r\nHost: example.invalid\r\n\r\n")
                val response = client.readHead()
                assertEquals("HTTP/1.1 200 OK", response.firstLine)
                assertEquals("ok", String(client.readExactly(2), Charsets.ISO_8859_1))
            }
            assertEquals(
                expectedBasic("SecondUser_123456", "SecondPass_123456"),
                observed[1].values("Proxy-Authorization").single(),
            )
        } finally {
            relay.stop()
            proxy.close()
        }
    }

    @Test
    fun `plain POST streams a large request body without full buffering`() {
        val total = 200_000
        val firstChunk = 32_768
        val proxyReadFirst = CountDownLatch(1)
        val proxy = startAuthenticatedProxy(expectedAuth = { expectedBasic() }) { head, input, output, _ ->
            assertEquals("POST", head.method)
            assertEquals("http://example.invalid/upload", head.target)
            assertEquals("close", head.value("Connection"))
            readExactly(input, firstChunk.toLong())
            proxyReadFirst.countDown()
            readExactly(input, (total - firstChunk).toLong())
            writeResponse(
                output,
                "HTTP/1.1 200 OK",
                listOf("Connection" to "close"),
                "received:$total".toByteArray(Charsets.ISO_8859_1),
            )
        }
        val relay = newRelay(endpointProvider = { endpoint(proxy.port) })
        try {
            val relayEndpoint = relay.start()
            RawClient(relayEndpoint.port).use { client ->
                val header = "POST http://example.invalid/upload HTTP/1.1\r\n" +
                    "Host: example.invalid\r\n" +
                    "Content-Length: $total\r\n" +
                    "Connection: keep-alive\r\n" +
                    "\r\n"
                client.send(header.toByteArray(Charsets.ISO_8859_1) + ByteArray(firstChunk) { 'a'.code.toByte() })
                assertTrue(
                    proxyReadFirst.await(5, TimeUnit.SECONDS),
                    "the proxy must receive the first request bytes before the whole body is sent",
                )
                client.send(ByteArray(total - firstChunk) { 'b'.code.toByte() })
                val response = client.readHead()
                assertEquals("HTTP/1.1 200 OK", response.firstLine)
                val body = client.readExactly("received:$total".length)
                assertEquals("received:$total", String(body, Charsets.ISO_8859_1))
            }
        } finally {
            relay.stop()
            proxy.close()
        }
    }

    @Test
    fun `plain response streams a large body progressively without full buffering`() {
        val total = 200_000
        val firstChunk = 32_768
        val firstChunkWritten = CountDownLatch(1)
        val clientReceivedFirst = CountDownLatch(1)
        val proxy = startAuthenticatedProxy(expectedAuth = { expectedBasic() }) { _, _, output, _ ->
            val header = "HTTP/1.1 200 OK\r\n" +
                "Content-Length: $total\r\n" +
                "Connection: close\r\n\r\n"
            output.write(header.toByteArray(Charsets.ISO_8859_1))
            output.write(ByteArray(firstChunk) { 'x'.code.toByte() })
            output.flush()
            firstChunkWritten.countDown()
            assertTrue(
                clientReceivedFirst.await(5, TimeUnit.SECONDS),
                "the client must receive the first response chunk before the proxy writes the rest",
            )
            output.write(ByteArray(total - firstChunk) { 'y'.code.toByte() })
            output.flush()
        }
        val relay = newRelay(endpointProvider = { endpoint(proxy.port) })
        try {
            val relayEndpoint = relay.start()
            RawClient(relayEndpoint.port).use { client ->
                client.send("GET http://example.invalid/large HTTP/1.1\r\nHost: example.invalid\r\n\r\n")
                val response = client.readHead()
                assertEquals("HTTP/1.1 200 OK", response.firstLine)
                assertEquals(total.toString(), response.value("Content-Length"))
                assertTrue(firstChunkWritten.await(5, TimeUnit.SECONDS))
                val first = client.readExactly(firstChunk)
                clientReceivedFirst.countDown()
                val rest = client.readExactly(total - firstChunk)
                assertArrayEquals(ByteArray(firstChunk) { 'x'.code.toByte() }, first)
                assertArrayEquals(ByteArray(total - firstChunk) { 'y'.code.toByte() }, rest)
            }
        } finally {
            relay.stop()
            proxy.close()
        }
    }

    @Test
    fun `chunked request and response bodies stream through verbatim`() {
        val requestBody = "hello chunked world"
        val requestChunked = "5\r\nhello\r\n8\r\n chunked\r\n6\r\n world\r\n0\r\n\r\n"
        val proxy = startAuthenticatedProxy(expectedAuth = { expectedBasic() }) { head, input, output, _ ->
            assertEquals("POST", head.method)
            val decoded = readChunkedBody(input)
            assertEquals(requestBody, String(decoded, Charsets.ISO_8859_1))
            val response = "HTTP/1.1 200 OK\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "Connection: close\r\n\r\n" +
                "4\r\nresp\r\n3\r\n-ok\r\n0\r\n\r\n"
            output.write(response.toByteArray(Charsets.ISO_8859_1))
            output.flush()
        }
        val relay = newRelay(endpointProvider = { endpoint(proxy.port) })
        try {
            val relayEndpoint = relay.start()
            RawClient(relayEndpoint.port).use { client ->
                client.send(
                    "POST http://example.invalid/chunk HTTP/1.1\r\n" +
                        "Host: example.invalid\r\n" +
                        "Transfer-Encoding: chunked\r\n" +
                        "Connection: keep-alive\r\n\r\n" +
                        requestChunked,
                )
                val response = client.readHead()
                assertEquals("HTTP/1.1 200 OK", response.firstLine)
                val body = client.readChunkedBody()
                assertEquals("resp-ok", String(body, Charsets.ISO_8859_1))
            }
        } finally {
            relay.stop()
            proxy.close()
        }
    }

    @Test
    fun `HTTP Upgrade 101 preserves Connection Upgrade and splices WebSocket bytes`() {
        val observed: MutableList<Head> = Collections.synchronizedList(mutableListOf())
        val proxy = startAuthenticatedProxy(
            expectedAuth = { expectedBasic() },
            observed = observed,
        ) { _, input, output, _ ->
            try {
                output.write(
                    (
                        "HTTP/1.1 101 Switching Protocols\r\n" +
                            "Upgrade: websocket\r\n" +
                            "Connection: Upgrade\r\n\r\n" +
                            "welcome"
                        ).toByteArray(Charsets.ISO_8859_1),
                )
                output.flush()
                val buffer = ByteArray(1024)
                while (true) {
                    val read = try {
                        input.read(buffer)
                    } catch (_: Exception) {
                        break
                    }
                    if (read < 0) break
                    if (read > 0) {
                        output.write(buffer, 0, read)
                        output.flush()
                    }
                }
            } catch (_: Exception) {
            }
        }
        val relay = newRelay(endpointProvider = { endpoint(proxy.port) })
        try {
            val relayEndpoint = relay.start()
            RawClient(relayEndpoint.port).use { client ->
                client.send(
                    "GET http://example.invalid/ws HTTP/1.1\r\n" +
                        "Host: example.invalid\r\n" +
                        "Connection: keep-alive, Upgrade\r\n" +
                        "Upgrade: websocket\r\n" +
                        "\r\n",
                )
                val response = client.readHead()
                assertEquals("HTTP/1.1 101 Switching Protocols", response.firstLine)
                assertEquals("Upgrade", response.value("Connection"))
                // Bytes the proxy sent after the 101 headers must survive the splice.
                assertEquals("welcome", String(client.readExactly("welcome".length), Charsets.ISO_8859_1))
                client.send("ws-frame")
                assertEquals("ws-frame", String(client.readExactly("ws-frame".length), Charsets.ISO_8859_1))
            }
            val head = observed.single()
            assertEquals("Upgrade", head.value("Connection"))
            assertEquals("websocket", head.value("Upgrade"))
            assertEquals(1, head.values("Proxy-Authorization").size)
            assertEquals(expectedBasic(), head.values("Proxy-Authorization").single())
        } finally {
            relay.stop()
            proxy.close()
        }
    }

    @Test
    fun `upstream 407 responses pass through for CONNECT and plain requests`() {
        val observed: MutableList<Head> = Collections.synchronizedList(mutableListOf())
        val proxy = startAuthenticatedProxy(
            expectedAuth = { expectedBasic("DifferentUser_123", "DifferentPass_123") },
            observed = observed,
        ) { _, _, _, _ -> }
        val relay = newRelay(endpointProvider = { endpoint(proxy.port) })
        try {
            val relayEndpoint = relay.start()
            RawClient(relayEndpoint.port).use { client ->
                client.send("CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\n")
                val response = client.readHead()
                assertEquals("HTTP/1.1 407 Proxy Authentication Required", response.firstLine)
                assertNotNull(response.value("Proxy-Authenticate"))
                assertEquals("denied", String(client.readExactly("denied".length), Charsets.ISO_8859_1))
            }
            RawClient(relayEndpoint.port).use { client ->
                client.send("GET http://example.invalid/ HTTP/1.1\r\nHost: example.invalid\r\n\r\n")
                val response = client.readHead()
                assertEquals("HTTP/1.1 407 Proxy Authentication Required", response.firstLine)
                assertNotNull(response.value("Proxy-Authenticate"))
                assertEquals("denied", String(client.readExactly("denied".length), Charsets.ISO_8859_1))
            }
            assertEquals(2, observed.size)
            assertEquals(1, observed[0].values("Proxy-Authorization").size)
            assertEquals(expectedBasic(), observed[0].values("Proxy-Authorization").single())
            assertEquals(expectedBasic(), observed[1].values("Proxy-Authorization").single())
        } finally {
            relay.stop()
            proxy.close()
        }
    }

    @Test
    fun `missing endpoint or unavailable tunnel fails closed with 502 and no upstream connect`() {
        val proxy = TestServer { socket ->
            // Should never be reached.
            socket.close()
        }
        val endpointValue = AtomicReference<ProxyEndpoint?>(endpoint(proxy.port))
        val available = AtomicReference(true)
        val relay = newRelay(endpointProvider = { endpointValue.get() }, tunnelAvailable = { available.get() })
        try {
            val relayEndpoint = relay.start()
            // Endpoint null: fail closed.
            endpointValue.set(null)
            RawClient(relayEndpoint.port).use { client ->
                client.send("CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\n")
                assertEquals("HTTP/1.1 502 Bad Gateway", client.readHead().firstLine)
            }
            RawClient(relayEndpoint.port).use { client ->
                client.send("GET http://example.invalid/ HTTP/1.1\r\nHost: example.invalid\r\n\r\n")
                assertEquals("HTTP/1.1 502 Bad Gateway", client.readHead().firstLine)
            }
            // Tunnel down: fail closed even with an endpoint.
            endpointValue.set(endpoint(proxy.port))
            available.set(false)
            RawClient(relayEndpoint.port).use { client ->
                client.send("CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\n")
                assertEquals("HTTP/1.1 502 Bad Gateway", client.readHead().firstLine)
            }
            // Non-loopback endpoint: fail closed.
            available.set(true)
            endpointValue.set(endpoint(proxy.port).copy(httpHost = "10.0.0.1"))
            RawClient(relayEndpoint.port).use { client ->
                client.send("GET http://example.invalid/ HTTP/1.1\r\nHost: example.invalid\r\n\r\n")
                assertEquals("HTTP/1.1 502 Bad Gateway", client.readHead().firstLine)
            }
            assertEquals(0, proxy.accepted.get(), "the relay must never connect upstream when unavailable")
        } finally {
            relay.stop()
            proxy.close()
        }
    }

    @Test
    fun `stop closes active tunnel connections and releases threads`() {
        val tunnelClosed = CountDownLatch(1)
        val proxy = startAuthenticatedProxy(expectedAuth = { expectedBasic() }) { _, input, output, _ ->
            echoAfterHead(input, output, onClosed = { tunnelClosed.countDown() })
        }
        val relay = newRelay(endpointProvider = { endpoint(proxy.port) })
        val relayEndpoint = relay.start()
        val client = RawClient(relayEndpoint.port)
        try {
            client.send("CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\n")
            assertEquals("HTTP/1.1 200 Connection Established", client.readHead().firstLine)
            client.send("ping")
            assertEquals("ping", String(client.readExactly(4), Charsets.ISO_8859_1))

            relay.stop()
            assertNull(relay.endpoint)
            assertTrue(
                tunnelClosed.await(5, TimeUnit.SECONDS),
                "stop must close the upstream tunnel connection",
            )
            client.socket.soTimeout = 1_000
            val afterStop = try {
                client.input.read()
            } catch (_: IOException) {
                -1
            }
            assertEquals(-1, afterStop, "the client connection must be closed after stop")
            relay.stop() // idempotent
        } finally {
            client.close()
            relay.stop()
            proxy.close()
        }
    }

    @Test
    fun `interim 103 Early Hints is forwarded before the final response`() {
        val proxy = startAuthenticatedProxy(expectedAuth = { expectedBasic() }) { _, _, output, _ ->
            val raw = "HTTP/1.1 103 Early Hints\r\n" +
                "Link: </style.css>; rel=preload\r\n\r\n" +
                "HTTP/1.1 200 OK\r\n" +
                "Content-Length: 4\r\n" +
                "Connection: close\r\n\r\n" +
                "done"
            output.write(raw.toByteArray(Charsets.ISO_8859_1))
            output.flush()
        }
        val relay = newRelay(endpointProvider = { endpoint(proxy.port) })
        try {
            val relayEndpoint = relay.start()
            RawClient(relayEndpoint.port).use { client ->
                client.send("GET http://example.invalid/hints HTTP/1.1\r\nHost: example.invalid\r\n\r\n")
                val interim = client.readHead()
                assertEquals("HTTP/1.1 103 Early Hints", interim.firstLine)
                assertEquals("</style.css>; rel=preload", interim.value("Link"))
                val final = client.readHead()
                assertEquals("HTTP/1.1 200 OK", final.firstLine)
                assertEquals("done", String(client.readExactly(4), Charsets.ISO_8859_1))
            }
        } finally {
            relay.stop()
            proxy.close()
        }
    }

    @Test
    fun `multiple interim responses are forwarded before the final response`() {
        val proxy = startAuthenticatedProxy(expectedAuth = { expectedBasic() }) { _, _, output, _ ->
            val raw = "HTTP/1.1 103 Early Hints\r\nLink: </a.js>; rel=preload\r\n\r\n" +
                "HTTP/1.1 102 Processing\r\n\r\n" +
                "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"
            output.write(raw.toByteArray(Charsets.ISO_8859_1))
            output.flush()
        }
        val relay = newRelay(endpointProvider = { endpoint(proxy.port) })
        try {
            val relayEndpoint = relay.start()
            RawClient(relayEndpoint.port).use { client ->
                client.send("GET http://example.invalid/multi HTTP/1.1\r\nHost: example.invalid\r\n\r\n")
                assertEquals("HTTP/1.1 103 Early Hints", client.readHead().firstLine)
                assertEquals("HTTP/1.1 102 Processing", client.readHead().firstLine)
                val final = client.readHead()
                assertEquals("HTTP/1.1 200 OK", final.firstLine)
                assertEquals("ok", String(client.readExactly(2), Charsets.ISO_8859_1))
            }
        } finally {
            relay.stop()
            proxy.close()
        }
    }

    @Test
    fun `Expect 100-continue forwards 100 then streams the request body`() {
        val payload = "hello-upload"
        val proxy = startAuthenticatedProxy(expectedAuth = { expectedBasic() }) { head, input, output, _ ->
            assertEquals("POST", head.method)
            assertEquals("100-continue", head.value("Expect"))
            output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            output.flush()
            val received = readExactly(input, payload.length.toLong())
            assertEquals(payload, String(received, Charsets.ISO_8859_1))
            writeResponse(
                output,
                "HTTP/1.1 200 OK",
                listOf("Connection" to "close"),
                "uploaded".toByteArray(Charsets.ISO_8859_1),
            )
        }
        val relay = newRelay(endpointProvider = { endpoint(proxy.port) })
        try {
            val relayEndpoint = relay.start()
            RawClient(relayEndpoint.port).use { client ->
                client.send(
                    "POST http://example.invalid/upload HTTP/1.1\r\n" +
                        "Host: example.invalid\r\n" +
                        "Content-Length: ${payload.length}\r\n" +
                        "Expect: 100-continue\r\n" +
                        "Connection: keep-alive\r\n\r\n",
                )
                val interim = client.readHead()
                assertEquals("HTTP/1.1 100 Continue", interim.firstLine)
                client.send(payload)
                val final = client.readHead()
                assertEquals("HTTP/1.1 200 OK", final.firstLine)
                assertEquals("uploaded", String(client.readExactly(8), Charsets.ISO_8859_1))
            }
        } finally {
            relay.stop()
            proxy.close()
        }
    }

    @Test
    fun `Expect 100-continue final response without 100 is forwarded and body is not read`() {
        val proxy = startAuthenticatedProxy(expectedAuth = { expectedBasic() }) { head, _, output, _ ->
            assertEquals("100-continue", head.value("Expect"))
            writeResponse(
                output,
                "HTTP/1.1 417 Expectation Failed",
                listOf("Connection" to "close"),
                "no-body".toByteArray(Charsets.ISO_8859_1),
            )
        }
        val relay = newRelay(endpointProvider = { endpoint(proxy.port) })
        try {
            val relayEndpoint = relay.start()
            RawClient(relayEndpoint.port).use { client ->
                client.send(
                    "POST http://example.invalid/upload HTTP/1.1\r\n" +
                        "Host: example.invalid\r\n" +
                        "Content-Length: 10\r\n" +
                        "Expect: 100-continue\r\n" +
                        "Connection: keep-alive\r\n\r\n",
                )
                val response = client.readHead()
                assertEquals("HTTP/1.1 417 Expectation Failed", response.firstLine)
                assertEquals("no-body", String(client.readExactly(7), Charsets.ISO_8859_1))
            }
        } finally {
            relay.stop()
            proxy.close()
        }
    }

    @Test
    fun `EOF-delimited response without Content-Length streams until upstream closes`() {
        val proxy = startAuthenticatedProxy(expectedAuth = { expectedBasic() }) { _, _, output, _ ->
            output.write("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\neof-body".toByteArray(Charsets.ISO_8859_1))
            output.flush()
        }
        val relay = newRelay(endpointProvider = { endpoint(proxy.port) })
        try {
            val relayEndpoint = relay.start()
            RawClient(relayEndpoint.port).use { client ->
                client.send("GET http://example.invalid/eof HTTP/1.1\r\nHost: example.invalid\r\n\r\n")
                val response = client.readHead()
                assertEquals("HTTP/1.1 200 OK", response.firstLine)
                assertNull(response.value("Content-Length"))
                assertEquals("eof-body", String(client.readUntilEof(), Charsets.ISO_8859_1))
            }
        } finally {
            relay.stop()
            proxy.close()
        }
    }

    @Test
    fun `HEAD 204 and 304 responses are forwarded without reading a body`() {
        // The fake upstream writes the head plus a body that must not be forwarded, then keeps
        // its socket open until the client read finishes. A relay that waits for a body cannot
        // produce EOF while upstream holds the socket open without sending a body (the client
        // read times out), and a relay that copies a body leaks the sentinel bytes to the client.
        val clientFinished = mapOf(
            "HEAD" to CountDownLatch(1),
            "204" to CountDownLatch(1),
            "304" to CountDownLatch(1),
        )
        val proxy = startAuthenticatedProxy(expectedAuth = { expectedBasic() }) { head, _, output, _ ->
            val key = when {
                head.method == "HEAD" -> "HEAD"
                head.target.endsWith("/204") -> "204"
                else -> "304"
            }
            val responseHead = when (key) {
                "HEAD" -> "HTTP/1.1 200 OK\r\nContent-Length: 16\r\nConnection: close\r\n\r\n"
                "204" -> "HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n"
                else -> "HTTP/1.1 304 Not Modified\r\nETag: \"v1\"\r\nConnection: close\r\n\r\n"
            }
            output.write((responseHead + "forbidden-body!!").toByteArray(Charsets.ISO_8859_1))
            output.flush()
            clientFinished.getValue(key).await(10, TimeUnit.SECONDS)
        }
        val relay = newRelay(endpointProvider = { endpoint(proxy.port) })
        try {
            val relayEndpoint = relay.start()
            RawClient(relayEndpoint.port).use { client ->
                try {
                    client.socket.soTimeout = 3_000
                    client.send("HEAD http://example.invalid/head HTTP/1.1\r\nHost: example.invalid\r\n\r\n")
                    val head = client.readHead()
                    assertEquals("HTTP/1.1 200 OK", head.firstLine)
                    assertEquals("16", head.value("Content-Length"))
                    assertTrue(client.readUntilEof().isEmpty(), "HEAD must not wait for or forward a body")
                } finally {
                    clientFinished.getValue("HEAD").countDown()
                }
            }
            RawClient(relayEndpoint.port).use { client ->
                try {
                    client.socket.soTimeout = 3_000
                    client.send("GET http://example.invalid/204 HTTP/1.1\r\nHost: example.invalid\r\n\r\n")
                    assertEquals("HTTP/1.1 204 No Content", client.readHead().firstLine)
                    assertTrue(client.readUntilEof().isEmpty(), "204 must not wait for or forward a body")
                } finally {
                    clientFinished.getValue("204").countDown()
                }
            }
            RawClient(relayEndpoint.port).use { client ->
                try {
                    client.socket.soTimeout = 3_000
                    client.send("GET http://example.invalid/304 HTTP/1.1\r\nHost: example.invalid\r\n\r\n")
                    val head = client.readHead()
                    assertEquals("HTTP/1.1 304 Not Modified", head.firstLine)
                    assertEquals("\"v1\"", head.value("ETag"))
                    assertTrue(client.readUntilEof().isEmpty(), "304 must not wait for or forward a body")
                } finally {
                    clientFinished.getValue("304").countDown()
                }
            }
        } finally {
            relay.stop()
            proxy.close()
        }
    }

    @Test
    fun `CONNECT splice preserves half-close in both directions`() {
        val proxy = startAuthenticatedProxy(expectedAuth = { expectedBasic() }) { _, input, output, _ ->
            output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            output.flush()
            val received = readUntilEof(input)
            assertEquals("client-half", String(received, Charsets.ISO_8859_1))
            output.write("server-reply".toByteArray(Charsets.ISO_8859_1))
            output.flush()
        }
        val relay = newRelay(endpointProvider = { endpoint(proxy.port) })
        try {
            val relayEndpoint = relay.start()
            RawClient(relayEndpoint.port).use { client ->
                client.send("CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\n")
                assertEquals("HTTP/1.1 200 Connection Established", client.readHead().firstLine)
                client.send("client-half")
                client.socket.shutdownOutput()
                assertEquals(
                    "server-reply",
                    String(client.readUntilEof(), Charsets.ISO_8859_1),
                )
            }
        } finally {
            relay.stop()
            proxy.close()
        }
    }

    @Test
    fun `chunked body with cumulative size-line bytes over 64 KiB streams successfully`() {
        val chunkCount = 12_000
        val chunkedBody = ByteArrayOutputStream().apply {
            repeat(chunkCount) {
                write("0001\r\n".toByteArray(Charsets.ISO_8859_1))
                write('a'.code)
                write("\r\n".toByteArray(Charsets.ISO_8859_1))
            }
            write("0\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
        }.toByteArray()
        assertTrue(chunkCount * 6 > 64 * 1024, "test must exceed the 64 KiB budget cumulatively")
        val proxy = startAuthenticatedProxy(expectedAuth = { expectedBasic() }) { head, input, output, _ ->
            assertEquals("POST", head.method)
            val requestBody = readChunkedBody(input)
            assertEquals(chunkCount, requestBody.size)
            assertTrue(requestBody.all { it == 'a'.code.toByte() })
            output.write(
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
                    .toByteArray(Charsets.ISO_8859_1),
            )
            output.write(chunkedBody)
            output.flush()
        }
        val relay = newRelay(endpointProvider = { endpoint(proxy.port) })
        try {
            val relayEndpoint = relay.start()
            RawClient(relayEndpoint.port).use { client ->
                client.send(
                    "POST http://example.invalid/many HTTP/1.1\r\n" +
                        "Host: example.invalid\r\n" +
                        "Transfer-Encoding: chunked\r\n" +
                        "Connection: keep-alive\r\n\r\n",
                )
                client.send(chunkedBody)
                val response = client.readHead()
                assertEquals("HTTP/1.1 200 OK", response.firstLine)
                val responseBody = client.readChunkedBody()
                assertEquals(chunkCount, responseBody.size)
                assertTrue(responseBody.all { it == 'a'.code.toByte() })
            }
        } finally {
            relay.stop()
            proxy.close()
        }
    }

    @Test
    fun `slow upstream response head uses stream idle timeout not handshake timeout`() {
        val proxy = startAuthenticatedProxy(expectedAuth = { expectedBasic() }) { _, _, output, _ ->
            Thread.sleep(500)
            writeResponse(
                output,
                "HTTP/1.1 200 OK",
                listOf("Connection" to "close"),
                "slow".toByteArray(Charsets.ISO_8859_1),
            )
        }
        val relay = newRelay(
            endpointProvider = { endpoint(proxy.port) },
            handshakeTimeoutMillis = 150,
            streamIdleTimeoutMillis = 3_000,
        )
        try {
            val relayEndpoint = relay.start()
            RawClient(relayEndpoint.port).use { client ->
                client.send("GET http://example.invalid/slow HTTP/1.1\r\nHost: example.invalid\r\n\r\n")
                val response = client.readHead()
                assertEquals("HTTP/1.1 200 OK", response.firstLine)
                assertEquals("slow", String(client.readExactly(4), Charsets.ISO_8859_1))
            }
        } finally {
            relay.stop()
            proxy.close()
        }
    }

    @Test
    fun `excess connections over the cap are closed fail-closed and slots recover`() {
        val relay = newRelay(
            endpointProvider = { null },
            handshakeTimeoutMillis = 5_000,
            streamIdleTimeoutMillis = 5_000,
            maxConnections = 4,
        )
        try {
            val relayEndpoint = relay.start()
            val idle = List(4) { RawClient(relayEndpoint.port) }
            try {
                Thread.sleep(500)
                val excess = RawClient(relayEndpoint.port)
                try {
                    val outcome = try {
                        runCatching {
                            excess.send("GET http://example.invalid/ HTTP/1.1\r\nHost: example.invalid\r\n\r\n")
                        }
                        val read = excess.input.read()
                        "eof:$read"
                    } catch (_: IOException) {
                        "closed"
                    }
                    assertTrue(
                        outcome == "closed" || outcome == "eof:-1",
                        "an excess connection must be closed fail-closed, got $outcome",
                    )
                } finally {
                    excess.close()
                }
            } finally {
                idle.forEach { it.close() }
            }
            var recovered = false
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!recovered && System.nanoTime() < deadline) {
                Thread.sleep(50)
                try {
                    RawClient(relayEndpoint.port).use { client ->
                        client.socket.soTimeout = 1_000
                        client.send("GET http://example.invalid/ HTTP/1.1\r\nHost: example.invalid\r\n\r\n")
                        if (client.readHead().firstLine == "HTTP/1.1 502 Bad Gateway") recovered = true
                    }
                } catch (_: IOException) {
                }
            }
            assertTrue(recovered, "the relay must recover once idle connections close")
        } finally {
            relay.stop()
        }
    }

    @Test
    fun `stop returns promptly without waiting for a stalled accept thread and clears the endpoint`() {
        val relay = newRelay(endpointProvider = { null })
        val hookEntered = CountDownLatch(1)
        val releaseHook = CountDownLatch(1)
        relay.acceptLoopTestHook = {
            hookEntered.countDown()
            releaseHook.await(5, TimeUnit.SECONDS)
        }
        val endpoint = relay.start()
        try {
            assertTrue(hookEntered.await(2, TimeUnit.SECONDS), "accept loop did not start")
            val began = System.nanoTime()
            relay.stop()
            val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)
            assertNull(relay.endpoint)
            assertTrue(
                elapsedMillis < 250,
                "stop() must not join a stalled accept thread (took ${elapsedMillis}ms)",
            )
            // No accept is in flight (the hook holds the loop before its first accept), so the NIO
            // channel close closed the listening fd synchronously.
            assertThrows(IOException::class.java, {
                Socket().use { it.connect(InetSocketAddress("127.0.0.1", endpoint.port), 500) }
            }, "the listener must be closed as soon as stop() returns")
            relay.stop() // idempotent while the accept thread is still stalled
        } finally {
            releaseHook.countDown()
            relay.stop()
        }
    }

    @Test
    fun `concurrent stop calls are idempotent and close active connections once`() {
        val proxy = startAuthenticatedProxy(expectedAuth = { expectedBasic() }) { _, input, output, _ ->
            echoAfterHead(input, output)
        }
        val relay = newRelay(endpointProvider = { endpoint(proxy.port) })
        val relayEndpoint = relay.start()
        val client = RawClient(relayEndpoint.port)
        try {
            client.send("CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\n")
            assertEquals("HTTP/1.1 200 Connection Established", client.readHead().firstLine)
            client.send("ping")
            assertEquals("ping", String(client.readExactly(4), Charsets.ISO_8859_1))

            val go = CountDownLatch(1)
            val errors = Collections.synchronizedList(mutableListOf<Throwable>())
            val stoppers = List(8) { index ->
                Thread({
                    go.await(2, TimeUnit.SECONDS)
                    try {
                        relay.stop()
                    } catch (t: Throwable) {
                        errors += t
                    }
                }, "relay-stop-$index").apply {
                    isDaemon = true
                    start()
                }
            }
            val began = System.nanoTime()
            go.countDown()
            stoppers.forEach { it.join(2_000) }
            val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)
            assertTrue(errors.isEmpty(), "concurrent stop calls threw: $errors")
            assertTrue(elapsedMillis < 1_000, "concurrent stop calls stalled for ${elapsedMillis}ms")
            assertNull(relay.endpoint)
            assertThrows(IOException::class.java, {
                Socket().use { it.connect(InetSocketAddress("127.0.0.1", relayEndpoint.port), 500) }
            })
            client.socket.soTimeout = 1_000
            val afterStop = try {
                client.input.read()
            } catch (_: IOException) {
                -1
            }
            assertEquals(-1, afterStop, "the active connection must be closed after concurrent stop")
        } finally {
            client.close()
            relay.stop()
            proxy.close()
        }
    }

    @Test
    fun `rapid start stop cycles do not stall and leave no listening port`() {
        val relay = newRelay(endpointProvider = { null })
        var previous = relay.start()
        var maxStopMillis = 0L
        try {
            repeat(30) {
                val began = System.nanoTime()
                relay.stop()
                maxStopMillis = maxOf(
                    maxStopMillis,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began),
                )
                assertNull(relay.endpoint)
                val closedPort = previous.port
                assertThrows(IOException::class.java, {
                    Socket().use { it.connect(InetSocketAddress("127.0.0.1", closedPort), 200) }
                }, "the previous listener must be closed immediately after stop")
                previous = relay.start()
            }
        } finally {
            relay.stop()
        }
        assertTrue(maxStopMillis < 250, "a stop in a rapid start/stop sequence took ${maxStopMillis}ms")
    }

    @Test
    fun `silent idle connection times out at the handshake deadline and releases capacity`() {
        val relay = newRelay(
            endpointProvider = { null },
            handshakeTimeoutMillis = 300,
            maxConnections = 1,
        )
        try {
            val relayEndpoint = relay.start()
            val idle = RawClient(relayEndpoint.port)
            try {
                idle.socket.soTimeout = 2_000
                val began = System.nanoTime()
                assertEquals("HTTP/1.1 400 Bad Request", idle.readHead().firstLine)
                val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)
                assertTrue(
                    elapsedMillis in 200..1_500,
                    "an idle connection must time out at the handshake deadline (took ${elapsedMillis}ms)",
                )
                assertEquals(-1, idle.input.read(), "the idle connection must be closed after the failure")
            } finally {
                idle.close()
            }
            // The single worker slot was released: a real request now succeeds.
            awaitRelayRecovery(relayEndpoint.port) { client ->
                client.send("GET http://example.invalid/ HTTP/1.1\r\nHost: example.invalid\r\n\r\n")
            }
        } finally {
            relay.stop()
        }
    }

    @Test
    fun `a trickling request head is cut off at the total handshake deadline`() {
        val relay = newRelay(
            endpointProvider = { null },
            handshakeTimeoutMillis = 400,
            maxConnections = 1,
        )
        val trickle = AtomicBoolean(true)
        try {
            val relayEndpoint = relay.start()
            val client = RawClient(relayEndpoint.port)
            val sender = Thread({
                var next = 'A'.code
                try {
                    while (trickle.get()) {
                        client.output.write(next)
                        client.output.flush()
                        next = if (next == 'Z'.code) 'A'.code else next + 1
                        Thread.sleep(150)
                    }
                } catch (_: Exception) {
                }
            }, "relay-trickle-sender").apply {
                isDaemon = true
                start()
            }
            try {
                client.socket.soTimeout = 1_000
                val began = System.nanoTime()
                val head = client.readHead()
                val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)
                assertEquals("HTTP/1.1 400 Bad Request", head.firstLine)
                assertTrue(
                    elapsedMillis < 1_000,
                    "a trickling request head extended the relay deadline (${elapsedMillis}ms)",
                )
                assertEquals(-1, client.input.read())
            } finally {
                trickle.set(false)
                client.close()
                sender.join(1_000)
            }
        } finally {
            relay.stop()
        }
    }

    @Test
    fun `an idle CONNECT splice times out at the stream idle timeout and releases capacity`() {
        val proxy = startAuthenticatedProxy(expectedAuth = { expectedBasic() }) { _, input, output, _ ->
            output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            output.flush()
            try {
                input.read()
            } catch (_: Exception) {
            }
        }
        val relay = newRelay(
            endpointProvider = { endpoint(proxy.port) },
            handshakeTimeoutMillis = 2_000,
            streamIdleTimeoutMillis = 300,
            maxConnections = 1,
        )
        try {
            val relayEndpoint = relay.start()
            val client = RawClient(relayEndpoint.port)
            try {
                client.socket.soTimeout = 2_000
                client.send("CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\n")
                assertEquals("HTTP/1.1 200 Connection Established", client.readHead().firstLine)
                val began = System.nanoTime()
                val next = try {
                    client.input.read()
                } catch (_: IOException) {
                    -1
                }
                val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)
                assertEquals(-1, next, "an idle splice must be closed at the stream idle timeout")
                assertTrue(
                    elapsedMillis in 200..1_800,
                    "idle splice closed after ${elapsedMillis}ms, expected the stream idle timeout",
                )
            } finally {
                client.close()
            }
            // The worker/splice slot was released: a fresh tunneled request is served.
            awaitRelayRecovery(relayEndpoint.port, expectedFirstLine = "HTTP/1.1 200 Connection Established") {
                it.send("CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\n")
            }
        } finally {
            relay.stop()
            proxy.close()
        }
    }

    @Test
    fun `upstream normal close ends the tunnel while the client stays open and releases capacity`() {
        val proxy = startAuthenticatedProxy(expectedAuth = { expectedBasic() }) { _, _, output, _ ->
            // Send the CONNECT response head and close normally (upstream EOF) while the client
            // never closes its socket.
            output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            output.flush()
        }
        val relay = newRelay(
            endpointProvider = { endpoint(proxy.port) },
            handshakeTimeoutMillis = 2_000,
            streamIdleTimeoutMillis = 30_000,
            maxConnections = 1,
        )
        try {
            val relayEndpoint = relay.start()
            val client = RawClient(relayEndpoint.port)
            try {
                client.socket.soTimeout = 2_000
                client.send("CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\n")
                assertEquals("HTTP/1.1 200 Connection Established", client.readHead().firstLine)
                val began = System.nanoTime()
                // The client keeps its write side open; the relay must still end the tunnel
                // promptly after upstream EOF instead of waiting for the 30s idle timeout.
                val next = try {
                    client.input.read()
                } catch (_: IOException) {
                    -1
                }
                val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)
                assertEquals(-1, next, "the tunnel must end after upstream EOF even with an open client")
                assertTrue(
                    elapsedMillis < 2_000,
                    "upstream EOF must end the tunnel promptly, took ${elapsedMillis}ms",
                )
            } finally {
                client.close()
            }
            // The single worker/splice slot was released: the next connection is served.
            awaitRelayRecovery(
                relayEndpoint.port,
                expectedFirstLine = "HTTP/1.1 200 Connection Established",
            ) {
                it.send("CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\n")
            }
        } finally {
            relay.stop()
            proxy.close()
        }
    }

    @Test
    fun `a non-reading client with upstream writing is closed at the stream idle timeout and capacity recovers`() {
        val flood = ByteArray(64 * 1024) { 'z'.code.toByte() }
        val proxy = startAuthenticatedProxy(expectedAuth = { expectedBasic() }) { head, _, output, _ ->
            if (head.method.equals("CONNECT", ignoreCase = true)) {
                output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                output.flush()
                try {
                    while (true) {
                        output.write(flood)
                        output.flush()
                    }
                } catch (_: Exception) {
                }
            } else {
                writeResponse(
                    output,
                    "HTTP/1.1 200 OK",
                    listOf("Connection" to "close"),
                    "ok".toByteArray(Charsets.ISO_8859_1),
                )
            }
        }
        val relay = newRelay(
            endpointProvider = { endpoint(proxy.port) },
            handshakeTimeoutMillis = 2_000,
            streamIdleTimeoutMillis = 400,
            maxConnections = 1,
        )
        try {
            val relayEndpoint = relay.start()
            val client = RawClient(relayEndpoint.port)
            try {
                client.socket.soTimeout = 2_000
                client.send("CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\n")
                assertEquals("HTTP/1.1 200 Connection Established", client.readHead().firstLine)
                // Do not read while upstream floods: the relay's client write blocks. The
                // activity watchdog must close both sockets after the stream idle timeout.
                Thread.sleep(400L + 600L)
                client.socket.soTimeout = 1_000
                val buffer = ByteArray(16 * 1024)
                var bytes = 0L
                var closed = false
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                while (System.nanoTime() < deadline) {
                    val n = try {
                        client.input.read(buffer)
                    } catch (_: IOException) {
                        -1
                    }
                    if (n < 0) {
                        closed = true
                        break
                    }
                    bytes += n
                    if (bytes > 4L * 1024 * 1024) break
                }
                assertTrue(
                    closed,
                    "a non-reading client must be closed at the idle timeout (read $bytes bytes without EOF)",
                )
            } finally {
                client.close()
            }
            // The worker/splice slot was released: a plain request is served on the single slot.
            awaitRelayRecovery(
                relayEndpoint.port,
                expectedFirstLine = "HTTP/1.1 200 OK",
            ) {
                it.send("GET http://example.invalid/ HTTP/1.1\r\nHost: example.invalid\r\n\r\n")
            }
        } finally {
            relay.stop()
            proxy.close()
        }
    }

    @Test
    fun `client half-close keeps upstream sending until it finishes within the idle timeout`() {
        val proxy = startAuthenticatedProxy(expectedAuth = { expectedBasic() }) { _, input, output, _ ->
            output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            output.flush()
            val received = readUntilEof(input)
            assertEquals("client-half", String(received, Charsets.ISO_8859_1))
            // Upstream keeps sending after the client half-closed, with a gap under the idle
            // timeout; both chunks must arrive before the upstream closes.
            Thread.sleep(300)
            output.write("late-1".toByteArray(Charsets.ISO_8859_1))
            output.flush()
            Thread.sleep(300)
            output.write("late-2".toByteArray(Charsets.ISO_8859_1))
            output.flush()
        }
        val relay = newRelay(
            endpointProvider = { endpoint(proxy.port) },
            handshakeTimeoutMillis = 2_000,
            streamIdleTimeoutMillis = 2_000,
        )
        try {
            val relayEndpoint = relay.start()
            RawClient(relayEndpoint.port).use { client ->
                client.socket.soTimeout = 3_000
                client.send("CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\n")
                assertEquals("HTTP/1.1 200 Connection Established", client.readHead().firstLine)
                client.send("client-half")
                client.socket.shutdownOutput()
                assertEquals(
                    "late-1late-2",
                    String(client.readUntilEof(), Charsets.ISO_8859_1),
                )
            }
        } finally {
            relay.stop()
            proxy.close()
        }
    }

    private fun awaitRelayRecovery(
        port: Int,
        expectedFirstLine: String = "HTTP/1.1 502 Bad Gateway",
        send: (RawClient) -> Unit,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < deadline) {
            try {
                RawClient(port).use { client ->
                    client.socket.soTimeout = 1_000
                    send(client)
                    if (client.readHead().firstLine == expectedFirstLine) return
                }
            } catch (_: IOException) {
            }
            Thread.sleep(30)
        }
        org.junit.jupiter.api.fail(
            "the relay did not recover to $expectedFirstLine within the deadline",
        )
    }
}
