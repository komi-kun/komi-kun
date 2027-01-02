// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.routing

import komikun.network.KunDefaultProxyDecision
import komikun.vpn.policy.ExtensionRelayEndpoint
import komikun.vpn.relay.LoopbackHttpRelay
import komikun.vpn.tunnel.ProxyEndpoint
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private fun readHead(input: InputStream): String {
    val out = ByteArrayOutputStream()
    val terminator = byteArrayOf(13, 10, 13, 10)
    while (true) {
        val b = input.read()
        if (b < 0) break
        out.write(b)
        if (out.size() >= 4) {
            val bytes = out.toByteArray()
            val tail = bytes.sliceArray(bytes.size - 4 until bytes.size)
            if (tail.contentEquals(terminator)) break
        }
    }
    return out.toByteArray().toString(Charsets.ISO_8859_1)
}

class ExtensionProxyRelayManagerTest {

    private val publicUri = URI("https://example.com/page")

    private class FakeRelay : WebViewProxyRelay {
        var startFailure: Throwable? = null
        var nextEndpoint: WebViewRelayEndpoint? = null
        var nextPort: Int = 43210
        var endpointValue: WebViewRelayEndpoint? = null
            private set
        var starts: Int = 0
            private set
        var stops: Int = 0
            private set
        var onStop: (() -> Unit)? = null

        override val endpoint: WebViewRelayEndpoint?
            get() = endpointValue

        override fun start(): WebViewRelayEndpoint {
            starts++
            startFailure?.let { throw it }
            endpointValue?.let { return it }
            val bound = nextEndpoint ?: WebViewRelayEndpoint("127.0.0.1", nextPort)
            endpointValue = bound
            return bound
        }

        override fun stop() {
            stops++
            onStop?.invoke()
            endpointValue = null
        }
    }

    private fun expectDecision(manager: ExtensionProxyRelayManager, uri: URI, expected: KunDefaultProxyDecision) {
        assertEquals(expected, manager.decide(uri))
    }

    private fun proxyDecision(host: String, port: Int) = KunDefaultProxyDecision.Proxy(host, port)

    @Test
    fun `initial snapshot delegates and never starts a relay`() {
        val relay = FakeRelay()
        val manager = ExtensionProxyRelayManager(relay)

        assertEquals(ExtensionProxySnapshot(), manager.snapshot())
        expectDecision(manager, publicUri, KunDefaultProxyDecision.DelegateSystem)
        assertEquals(0, relay.starts)
        assertEquals(0, relay.stops)
    }

    @Test
    fun `ready state starts the relay once and publishes the proxy snapshot`() {
        val relay = FakeRelay()
        val manager = ExtensionProxyRelayManager(relay)

        manager.refresh(featureEnabled = true, activeProfileId = "p1", tunnelUpForActiveProfile = true)

        assertEquals(1, relay.starts)
        val snapshot = manager.snapshot()
        assertEquals(ExtensionRelayEndpoint("127.0.0.1", 43210), snapshot.relayEndpoint)
        assertTrue(snapshot.tunnelUpForActiveProfile)
        assertEquals("p1", snapshot.activeProfileId)
        assertTrue(snapshot.generation > 0L)
        expectDecision(manager, publicUri, proxyDecision("127.0.0.1", 43210))
        // Local destinations are excluded regardless of the ready relay.
        expectDecision(manager, URI("http://127.0.0.1:8080/"), KunDefaultProxyDecision.DelegateSystem)
        expectDecision(manager, URI("http://nas.local/"), KunDefaultProxyDecision.DelegateSystem)

        // Same state again: no relay restart and no snapshot generation churn.
        manager.refresh(featureEnabled = true, activeProfileId = "p1", tunnelUpForActiveProfile = true)
        assertEquals(1, relay.starts)
        assertEquals(snapshot, manager.snapshot())
    }

    @Test
    fun `tunnel stop publishes a fail-closed snapshot before stopping the relay`() {
        val relay = FakeRelay()
        val manager = ExtensionProxyRelayManager(relay)
        manager.refresh(featureEnabled = true, activeProfileId = "p1", tunnelUpForActiveProfile = true)
        val ready = manager.snapshot()
        val atStop = AtomicReference<ExtensionProxySnapshot>()
        relay.onStop = { atStop.set(manager.snapshot()) }

        manager.refresh(featureEnabled = true, activeProfileId = "p1", tunnelUpForActiveProfile = false)

        assertEquals(1, relay.stops)
        val observed = atStop.get()
        assertNotNull(observed, "relay.stop was invoked")
        assertNull(observed!!.relayEndpoint, "the fail-closed snapshot must be published before stop")
        assertTrue(observed.generation > ready.generation)
        assertNull(manager.snapshot().relayEndpoint)
        expectDecision(manager, publicUri, KunDefaultProxyDecision.Fail)
        // Local destinations still delegate even when the route fails closed.
        expectDecision(manager, URI("http://localhost/"), KunDefaultProxyDecision.DelegateSystem)
    }

    @Test
    fun `feature disable publishes the delegated snapshot before stopping the relay`() {
        val relay = FakeRelay()
        val manager = ExtensionProxyRelayManager(relay)
        manager.refresh(featureEnabled = true, activeProfileId = "p1", tunnelUpForActiveProfile = true)
        val atStop = AtomicReference<ExtensionProxySnapshot>()
        relay.onStop = { atStop.set(manager.snapshot()) }

        manager.refresh(featureEnabled = false, activeProfileId = "p1", tunnelUpForActiveProfile = false)

        assertEquals(1, relay.stops)
        val observed = atStop.get()!!
        assertNull(observed.relayEndpoint)
        assertTrue(!observed.featureEnabled)
        expectDecision(manager, publicUri, KunDefaultProxyDecision.DelegateSystem)
    }

    @Test
    fun `profile change fails closed until the new profile's tunnel is up, then proxies again`() {
        val relay = FakeRelay()
        val manager = ExtensionProxyRelayManager(relay)
        manager.refresh(featureEnabled = true, activeProfileId = "p1", tunnelUpForActiveProfile = true)
        expectDecision(manager, publicUri, proxyDecision("127.0.0.1", 43210))

        // Active profile switched while the old tunnel is still serving p1: not up for p2.
        manager.refresh(featureEnabled = true, activeProfileId = "p2", tunnelUpForActiveProfile = false)
        assertEquals(1, relay.stops)
        expectDecision(manager, publicUri, KunDefaultProxyDecision.Fail)
        assertEquals("p2", manager.snapshot().activeProfileId)
        assertNull(manager.snapshot().relayEndpoint)

        // New tunnel is UP for p2: relay starts again and proxies.
        manager.refresh(featureEnabled = true, activeProfileId = "p2", tunnelUpForActiveProfile = true)
        assertEquals(2, relay.starts)
        expectDecision(manager, publicUri, proxyDecision("127.0.0.1", 43210))
        assertEquals("p2", manager.snapshot().activeProfileId)
    }

    @Test
    fun `relay bind failure fails closed to the dead proxy and recovers on a later start`() {
        val relay = FakeRelay()
        relay.startFailure = IllegalStateException("bind failed")
        val manager = ExtensionProxyRelayManager(relay)

        manager.refresh(featureEnabled = true, activeProfileId = "p1", tunnelUpForActiveProfile = true)

        assertEquals(1, relay.starts)
        assertEquals(0, relay.stops, "a bind failure must not stop anything else")
        assertNull(manager.snapshot().relayEndpoint)
        expectDecision(manager, publicUri, KunDefaultProxyDecision.Fail)

        relay.startFailure = null
        manager.refresh(featureEnabled = true, activeProfileId = "p1", tunnelUpForActiveProfile = true)
        assertEquals(2, relay.starts)
        expectDecision(manager, publicUri, proxyDecision("127.0.0.1", 43210))
    }

    @Test
    fun `a non-loopback relay endpoint fails closed and stops the relay`() {
        val relay = FakeRelay()
        relay.nextEndpoint = WebViewRelayEndpoint("10.0.0.5", 43210)
        val manager = ExtensionProxyRelayManager(relay)

        manager.refresh(featureEnabled = true, activeProfileId = "p1", tunnelUpForActiveProfile = true)

        assertEquals(1, relay.starts)
        assertEquals(1, relay.stops)
        assertNull(manager.snapshot().relayEndpoint)
        expectDecision(manager, publicUri, KunDefaultProxyDecision.Fail)
    }

    @Test
    fun `close publishes the delegated snapshot before stopping the relay and is idempotent`() {
        val relay = FakeRelay()
        val manager = ExtensionProxyRelayManager(relay)
        manager.refresh(featureEnabled = true, activeProfileId = "p1", tunnelUpForActiveProfile = true)
        val atStop = AtomicReference<ExtensionProxySnapshot>()
        relay.onStop = { atStop.set(manager.snapshot()) }

        manager.close()

        assertEquals(1, relay.stops)
        val observed = atStop.get()!!
        assertNull(observed.relayEndpoint)
        assertTrue(!observed.featureEnabled)
        expectDecision(manager, publicUri, KunDefaultProxyDecision.DelegateSystem)

        manager.close()
        manager.refresh(featureEnabled = true, activeProfileId = "p1", tunnelUpForActiveProfile = true)
        assertEquals(1, relay.stops)
        assertEquals(1, relay.starts)
        expectDecision(manager, publicUri, KunDefaultProxyDecision.DelegateSystem)
    }

    @Test
    fun `deactivate delegates and stops the relay but a later refresh can restart it`() {
        val relay = FakeRelay()
        val manager = ExtensionProxyRelayManager(relay)
        manager.refresh(featureEnabled = true, activeProfileId = "p1", tunnelUpForActiveProfile = true)

        manager.deactivate()
        assertEquals(1, relay.stops)
        assertNull(manager.snapshot().relayEndpoint)
        expectDecision(manager, publicUri, KunDefaultProxyDecision.DelegateSystem)

        manager.refresh(featureEnabled = true, activeProfileId = "p1", tunnelUpForActiveProfile = true)
        assertEquals(2, relay.starts)
        expectDecision(manager, publicUri, proxyDecision("127.0.0.1", 43210))
    }

    @Test
    fun `separate managers own independent relays`() {
        val relayOne = FakeRelay().apply { nextPort = 43210 }
        val relayTwo = FakeRelay().apply { nextPort = 43211 }
        val one = ExtensionProxyRelayManager(relayOne)
        val two = ExtensionProxyRelayManager(relayTwo)

        one.refresh(featureEnabled = true, activeProfileId = "p1", tunnelUpForActiveProfile = true)
        two.refresh(featureEnabled = true, activeProfileId = "p1", tunnelUpForActiveProfile = true)
        expectDecision(one, publicUri, proxyDecision("127.0.0.1", 43210))
        expectDecision(two, publicUri, proxyDecision("127.0.0.1", 43211))

        one.close()
        assertEquals(0, relayTwo.stops)
        expectDecision(one, publicUri, KunDefaultProxyDecision.DelegateSystem)
        expectDecision(two, publicUri, proxyDecision("127.0.0.1", 43211))
        assertEquals(ExtensionRelayEndpoint("127.0.0.1", 43211), two.snapshot().relayEndpoint)
    }

    @Test
    fun `concurrent refresh and snapshot readers only see consistent atomic snapshots`() {
        val relay = FakeRelay()
        val manager = ExtensionProxyRelayManager(relay)
        val start = CountDownLatch(1)
        val done = CountDownLatch(3)
        val failure = AtomicReference<Throwable?>()

        val writer = Thread {
            try {
                start.await()
                repeat(300) {
                    val ready = it % 2 == 0
                    manager.refresh(
                        featureEnabled = true,
                        activeProfileId = "p1",
                        tunnelUpForActiveProfile = ready,
                    )
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            } finally {
                done.countDown()
            }
        }
        val snapshotReader = Thread {
            try {
                start.await()
                var lastGeneration = -1L
                repeat(1_000) {
                    val snapshot = manager.snapshot()
                    assertTrue(snapshot.generation >= lastGeneration, "generation is monotonic")
                    lastGeneration = snapshot.generation
                    if (snapshot.relayEndpoint != null) {
                        assertTrue(snapshot.featureEnabled)
                        assertTrue(snapshot.activeProfileId.isNotBlank())
                        assertTrue(snapshot.tunnelUpForActiveProfile)
                        assertEquals(43210, snapshot.relayEndpoint.port)
                    }
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            } finally {
                done.countDown()
            }
        }
        val decisionReader = Thread {
            try {
                start.await()
                repeat(1_000) {
                    val decision = manager.decide(publicUri)
                    if (decision is KunDefaultProxyDecision.Proxy) {
                        assertEquals("127.0.0.1", decision.host)
                        assertEquals(43210, decision.port)
                    } else {
                        assertTrue(
                            decision == KunDefaultProxyDecision.Fail ||
                                decision == KunDefaultProxyDecision.DelegateSystem,
                        )
                    }
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            } finally {
                done.countDown()
            }
        }
        writer.start()
        snapshotReader.start()
        decisionReader.start()
        start.countDown()
        assertTrue(done.await(10, TimeUnit.SECONDS), "concurrent manager work finished")
        failure.get()?.let { throw AssertionError("concurrent manager failure", it) }
    }

    // --- Real relay integration: auth injection/stripping, credential rotation, active sockets ---

    private fun basic(username: String, password: String): String =
        "Basic " + Base64.getEncoder().encodeToString("$username:$password".toByteArray(Charsets.UTF_8))

    private fun endpoint(port: Int, username: String, password: String, generation: Long = 1L) = ProxyEndpoint(
        httpHost = "127.0.0.1",
        httpPort = port,
        username = username,
        password = password,
        portGeneration = 1L,
        credentialGeneration = generation,
    )

    private class RecordingUpstream(
        private val stall: Boolean = false,
    ) : AutoCloseable {
        val server: ServerSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val heads = CopyOnWriteArrayList<String>()
        val connectionAccepted = CountDownLatch(1)
        private val closed = AtomicBoolean(false)

        init {
            Thread({
                while (!closed.get()) {
                    val client = try {
                        server.accept()
                    } catch (_: Exception) {
                        break
                    }
                    connectionAccepted.countDown()
                    Thread({
                        client.use { socket ->
                            socket.soTimeout = 5_000
                            val head = readHead(socket.getInputStream())
                            heads += head
                            if (!stall) {
                                val response = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"
                                socket.getOutputStream().write(response.toByteArray(Charsets.ISO_8859_1))
                                socket.getOutputStream().flush()
                            } else {
                                try {
                                    Thread.sleep(3_000)
                                } catch (_: InterruptedException) {
                                }
                            }
                        }
                    }, "test-upstream-conn").apply { isDaemon = true }.start()
                }
            }, "test-upstream-accept").apply { isDaemon = true }.start()
        }

        override fun close() {
            closed.set(true)
            runCatching { server.close() }
        }
    }

    private fun sendPlainRequest(relayPort: Int): String {
        Socket("127.0.0.1", relayPort).use { socket ->
            socket.soTimeout = 5_000
            socket.getOutputStream().write(
                (
                    "GET http://example.test/page HTTP/1.1\r\n" +
                        "Host: example.test\r\n" +
                        "Proxy-Authorization: Basic ZXZpbA==\r\n" +
                        "Connection: close\r\n\r\n"
                    ).toByteArray(Charsets.ISO_8859_1),
            )
            socket.getOutputStream().flush()
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(1024)
            while (true) {
                val read = try {
                    socket.getInputStream().read(buffer)
                } catch (_: SocketException) {
                    -1
                }
                if (read < 0) break
                out.write(buffer, 0, read)
            }
            return out.toByteArray().toString(Charsets.ISO_8859_1)
        }
    }

    @Test
    fun `real relay injects current credentials, strips caller proxy auth, rotates without restart and closes active sockets on stop`() {
        RecordingUpstream(stall = false).use { upstream ->
            val current = AtomicReference(endpoint(upstream.server.localPort, "userAAA_12345678", "passAAA_12345678"))
            val relay = LoopbackHttpRelay(
                endpointProvider = { current.get() },
                tunnelAvailable = { true },
                threadNamePrefix = "test-extension-relay",
            )
            val manager = ExtensionProxyRelayManager(relay)
            try {
                manager.refresh(featureEnabled = true, activeProfileId = "p1", tunnelUpForActiveProfile = true)
                val relayEndpoint = manager.snapshot().relayEndpoint
                assertNotNull(relayEndpoint)
                val generationBefore = manager.snapshot().generation
                expectDecision(manager, publicUri, proxyDecision(relayEndpoint!!.host, relayEndpoint.port))

                val firstResponse = sendPlainRequest(relayEndpoint.port)
                assertTrue(firstResponse.startsWith("HTTP/1.1 200 OK"), firstResponse)
                val firstHead = upstream.heads.first()
                assertTrue(
                    firstHead.contains("Proxy-Authorization: ${basic("userAAA_12345678", "passAAA_12345678")}"),
                    firstHead,
                )
                assertTrue(!firstHead.contains("ZXZpbA=="), "caller Proxy-Authorization must be stripped")
                assertEquals("GET http://example.test/page HTTP/1.1", firstHead.lineSequence().first())

                // Credential rotation behind the same live endpoint: no relay restart, no
                // snapshot generation change, next connection gets the new Basic credentials.
                current.set(
                    endpoint(
                        upstream.server.localPort,
                        "userBBB_12345678",
                        "passBBB_12345678",
                        generation = 2L,
                    ),
                )
                val secondResponse = sendPlainRequest(relayEndpoint.port)
                assertTrue(secondResponse.startsWith("HTTP/1.1 200 OK"), secondResponse)
                val secondHead = upstream.heads[1]
                assertTrue(
                    secondHead.contains("Proxy-Authorization: ${basic("userBBB_12345678", "passBBB_12345678")}"),
                    secondHead,
                )
                assertTrue(!secondHead.contains("ZXZpbA=="), secondHead)
                assertEquals(relayEndpoint, manager.snapshot().relayEndpoint)
                assertEquals(generationBefore, manager.snapshot().generation)

                // Tunnel leaves UP: the relay stops and its snapshot goes fail-closed.
                manager.refresh(featureEnabled = true, activeProfileId = "p1", tunnelUpForActiveProfile = false)
                assertNull(relay.endpoint)
                assertNull(manager.snapshot().relayEndpoint)
                expectDecision(manager, publicUri, KunDefaultProxyDecision.Fail)
            } finally {
                manager.close()
                relay.stop()
            }
        }
    }

    @Test
    fun `stopping the extension relay closes an active extension connection`() {
        RecordingUpstream(stall = true).use { upstream ->
            val current = endpoint(upstream.server.localPort, "userCCC_12345678", "passCCC_12345678")
            val relay = LoopbackHttpRelay(
                endpointProvider = { current },
                tunnelAvailable = { true },
                threadNamePrefix = "test-extension-relay-active",
            )
            val manager = ExtensionProxyRelayManager(relay)
            try {
                manager.refresh(featureEnabled = true, activeProfileId = "p1", tunnelUpForActiveProfile = true)
                val relayEndpoint = manager.snapshot().relayEndpoint!!
                val client = Socket("127.0.0.1", relayEndpoint.port)
                client.soTimeout = 5_000
                client.getOutputStream().write(
                    "GET http://stall.test/ HTTP/1.1\r\nHost: stall.test\r\nConnection: close\r\n\r\n"
                        .toByteArray(Charsets.ISO_8859_1),
                )
                client.getOutputStream().flush()
                assertTrue(upstream.connectionAccepted.await(5, TimeUnit.SECONDS), "request reached upstream")

                manager.refresh(featureEnabled = true, activeProfileId = "p1", tunnelUpForActiveProfile = false)

                // The active socket must be closed by stop (read yields EOF or a socket error).
                val read = try {
                    client.getInputStream().read()
                } catch (_: SocketException) {
                    -1
                } catch (_: Exception) {
                    -1
                }
                assertTrue(read == -1, "relay stop must close active extension connections")
                runCatching { client.close() }
            } finally {
                manager.close()
                relay.stop()
            }
        }
    }
}
