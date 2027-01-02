// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.relay

import komikun.vpn.routing.WebViewProxyRelay
import komikun.vpn.routing.WebViewRelayEndpoint
import komikun.vpn.tunnel.ProxyEndpoint
import komikun.vpn.tunnel.ProxyEndpointStore
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.channels.AsynchronousCloseException
import java.nio.channels.ClosedChannelException
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.Base64
import java.util.Collections
import java.util.concurrent.ExecutorService
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * App-owned loopback HTTP relay for tunneled WebViews.
 *
 * Stock WebView `PROXY_OVERRIDE` cannot answer proxy authentication challenges, and the tunnel
 * backend's SOCKS5 listener is intentionally not used for WebView (Chromium always sends
 * IP-literal hosts as a SOCKS5 DOMAINNAME, which the backend's resolver cannot resolve). This
 * relay is the narrow seam instead:
 *
 * - binds ONLY the loopback literal `127.0.0.1` on an unallocated ephemeral port (`start()`);
 * - accepts unauthenticated WebView proxy requests, strips every caller
 *   `Proxy-Authorization` header and injects the current tunnel HTTP proxy credentials;
 * - resolves the upstream endpoint and credentials per connection/request from the endpoint
 *   provider, so credential rotation works without restarting the relay;
 * - forwards to the tunnel's authenticated HTTP listener on loopback, supporting `CONNECT`
 *   (IPv4, bracketed IPv6, hostnames) and plain absolute-form HTTP methods, streaming request
 *   and response bodies (Content-Length, chunked, EOF-delimited) and splicing `CONNECT`/101
 *   Upgrade (WebSocket) connections with half-close after forwarding response/request headers;
 * - forces one upstream request per plain connection (`Connection: close`) so each request
 *   gets fresh credentials; upgrades preserve `Connection: Upgrade`;
 * - fails closed (no direct connection, 502 to the client) when no loopback endpoint or tunnel
 *   is available or the upstream connect fails;
 * - never logs credentials and never includes them in exceptions or [toString].
 *
 * Threading: `start()` only binds the server socket and starts a daemon accept thread; each
 * client connection is handled on a daemon worker thread from a bounded pool (at most the
 * configured connection cap); excess connections are rejected and closed fail-closed.
 * Established tunnels pump each direction on daemon threads from a separate bounded splice pool of
 * the same size, so connection workers and splice tasks can never starve each other. No call
 * blocks the main thread and nothing uses `runBlocking`. `stop()` is idempotent: it closes the NIO
 * server channel and every active client/upstream socket so blocked reads unblock immediately.
 * When no `accept()` is blocked the channel close closes the listening fd synchronously; when an
 * `accept()` IS blocked, the JDK's blocking-mode channel close only signals that thread and
 * defers the fd close until the woken `accept()` returns, so `stop()` waits (bounded) for that
 * in-flight accept to finish before returning — the listener is then really closed when `stop()`
 * returns. `stop()` never waits on a stalled accept loop that has not entered `accept()`, nor on
 * the worker/splice pools, so it is safe while a caller holds a lock or on the main thread.
 * Request heads share one total handshake deadline
 * (a slow-trickling local socket cannot pin a slot), and spliced tunnels are bounded by the
 * stream idle timeout. Excess connections over the cap are rejected fail-closed.
 */
class LoopbackHttpRelay(
    private val endpointProvider: () -> ProxyEndpoint?,
    private val tunnelAvailable: () -> Boolean = { true },
    private val connectTimeoutMillis: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val handshakeTimeoutMillis: Int = DEFAULT_HANDSHAKE_TIMEOUT_MS,
    private val streamIdleTimeoutMillis: Int = DEFAULT_STREAM_IDLE_TIMEOUT_MS,
    private val threadNamePrefix: String = "komikun-webview-relay",
    private val maxConnections: Int = DEFAULT_MAX_CONNECTIONS,
) : WebViewProxyRelay {

    companion object {
        const val LOOPBACK_HOST: String = "127.0.0.1"
        const val DEFAULT_CONNECT_TIMEOUT_MS: Int = 5_000
        const val DEFAULT_HANDSHAKE_TIMEOUT_MS: Int = 30_000
        const val DEFAULT_STREAM_IDLE_TIMEOUT_MS: Int = 120_000
        const val DEFAULT_MAX_CONNECTIONS: Int = 64

        private const val BACKLOG = 50

        /**
         * Upper bound for `stop()` to wait for the woken accept thread to finish closing the
         * listening fd when an `accept()` was blocked (the signal wakes it immediately in
         * practice; this only bounds the wait, it never waits on a stalled accept loop).
         */
        private const val ACCEPTOR_JOIN_TIMEOUT_MS = 500L
        private const val BUFFER_SIZE = 16 * 1024
        private const val MAX_LINE_BYTES = 8 * 1024
        private const val MAX_HEADER_BYTES = 64 * 1024

        private const val PROXY_AUTHORIZATION = "Proxy-Authorization"
    }

    private class RelaySession(
        val server: ServerSocketChannel,
        val pool: ExecutorService,
        val splicePool: ExecutorService,
        val scheduler: ScheduledExecutorService,
    ) {
        val stopped = AtomicBoolean(false)
        val sockets: MutableSet<Socket> = Collections.synchronizedSet(mutableSetOf())

        /** True only while the accept thread is blocked in (or entering) `server.accept()`. */
        val acceptInFlight = AtomicBoolean(false)

        @Volatile
        var acceptThread: Thread? = null
    }

    private val lifecycleLock = Any()
    private var session: RelaySession? = null
    private var boundEndpoint: WebViewRelayEndpoint? = null

    /**
     * Test-only seam invoked once at the start of the accept loop before the first `accept()`.
     * Production code leaves it null; it lets tests hold the accept thread so they can observe
     * that [stop] never joins or waits on it.
     */
    internal var acceptLoopTestHook: (() -> Unit)? = null

    override val endpoint: WebViewRelayEndpoint?
        get() = synchronized(lifecycleLock) { boundEndpoint }

    /** Binds the loopback relay (idempotent) and returns its real bound ephemeral endpoint. */
    override fun start(): WebViewRelayEndpoint = synchronized(lifecycleLock) {
        boundEndpoint?.let { return it }
        val server = try {
            // Explicit loopback literal only: never a wildcard/all-interfaces listener. A
            // blocking NIO channel wakes a blocked accept immediately on another thread when
            // closed, and closes the listening fd synchronously when no accept is in flight (an
            // in-flight accept's fd close is deferred by the JDK until that accept returns; stop()
            // waits bounded for it, see ACCEPTOR_JOIN_TIMEOUT_MS).
            ServerSocketChannel.open().apply {
                configureBlocking(true)
                bind(InetSocketAddress(InetAddress.getByName(LOOPBACK_HOST), 0), BACKLOG)
            }
        } catch (e: IOException) {
            throw IllegalStateException("The WebView HTTP relay could not bind loopback", e)
        }
        val endpoint = WebViewRelayEndpoint(
            LOOPBACK_HOST,
            (server.localAddress as InetSocketAddress).port,
        )
        val pool = boundedPool("$threadNamePrefix-worker")
        val splicePool = boundedPool("$threadNamePrefix-splice")
        val scheduler = ScheduledThreadPoolExecutor(1) { runnable ->
            Thread(runnable, "$threadNamePrefix-timeout").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
        val newSession = RelaySession(server, pool, splicePool, scheduler)
        val acceptor = Thread({ acceptLoop(newSession) }, "$threadNamePrefix-accept").apply {
            isDaemon = true
        }
        newSession.acceptThread = acceptor
        session = newSession
        boundEndpoint = endpoint
        acceptor.start()
        endpoint
    }

    /**
     * Stops the listener and closes every active connection immediately. Idempotent: closing the
     * NIO channel wakes a blocked `accept()` immediately and closes the listening fd synchronously
     * when no accept is in flight. When an `accept()` IS blocked, the JDK defers the listening-fd
     * close until the woken accept returns, so this waits (bounded, [ACCEPTOR_JOIN_TIMEOUT_MS])
     * for that in-flight accept to finish and the listener to be really closed before returning;
     * it never waits on a stalled accept loop that has not entered `accept()` or on the
     * worker/splice pools, and is safe on the main thread.
     */
    override fun stop() {
        val oldSession: RelaySession?
        synchronized(lifecycleLock) {
            oldSession = session
            session = null
            boundEndpoint = null
        }
        oldSession?.stopped?.set(true)
        runCatching { oldSession?.server?.close() }
        if (oldSession?.acceptInFlight?.get() == true) {
            try {
                // The close above only signalled the blocked accept thread; the JDK closes the
                // listening fd when that accept returns. Wait bounded so the listener is closed
                // before stop() returns (a connect right after stop must be refused).
                oldSession.acceptThread?.join(ACCEPTOR_JOIN_TIMEOUT_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        val sockets = oldSession?.let { active ->
            synchronized(active.sockets) {
                active.sockets.toList().also { active.sockets.clear() }
            }
        }.orEmpty()
        sockets.forEach { runCatching { it.close() } }
        runCatching { oldSession?.pool?.shutdownNow() }
        runCatching { oldSession?.splicePool?.shutdownNow() }
        runCatching { oldSession?.scheduler?.shutdownNow() }
    }

    private fun boundedPool(name: String): ExecutorService {
        val size = maxOf(1, maxConnections)
        return ThreadPoolExecutor(
            size,
            size,
            60L,
            TimeUnit.SECONDS,
            SynchronousQueue(),
            { runnable -> Thread(runnable, name).apply { isDaemon = true } },
        )
    }

    override fun toString(): String = "LoopbackHttpRelay"

    // --- Accept / connection handling ----------------------------------------------------

    private fun acceptLoop(session: RelaySession) {
        val server = session.server
        runCatching { acceptLoopTestHook?.invoke() }
        while (server.isOpen) {
            val channel = try {
                session.acceptInFlight.set(true)
                server.accept()
            } catch (_: IOException) {
                break
            } catch (_: Exception) {
                break
            } finally {
                session.acceptInFlight.set(false)
            } ?: continue
            val client = channel.socket()
            if (session.stopped.get()) {
                runCatching { client.close() }
                break
            }
            session.sockets += client
            try {
                session.pool.execute { handleClient(channel, client, session) }
            } catch (_: Exception) {
                session.sockets -= client
                runCatching { client.close() }
            }
        }
    }

    private fun handleClient(channel: SocketChannel, client: Socket, session: RelaySession) {
        var upstream: Socket? = null
        try {
            if (session.stopped.get()) return
            runCatching { channel.configureBlocking(true) }
            // Do NOT use SocketAdaptor's input/output streams here: their read/write paths
            // synchronize on the channel's shared blockingLock for the whole blocking call, so a
            // bidirectional splice deadlocks (the reader holds the lock while blocked and the
            // writer can never acquire it). These direct channel streams touch only the channel's
            // per-direction locks; deadlines are enforced by shutting down the input side.
            val clientReader = ChannelReadStream(channel, session.scheduler)
            val clientIn = BufferedInputStream(clientReader, BUFFER_SIZE)
            val clientOut = ChannelWriteStream(channel)
            clientReader.absoluteDeadlineNanos = System.nanoTime() +
                TimeUnit.MILLISECONDS.toNanos(handshakeTimeoutMillis.toLong())
            val request = try {
                readRequest(clientIn)
            } catch (_: Exception) {
                null
            } finally {
                clientReader.absoluteDeadlineNanos = null
            }
            if (request == null) {
                runCatching { writeSimpleError(clientOut, 400, "Bad Request") }
                return
            }
            if (request.method.equals("CONNECT", ignoreCase = true)) {
                // CONNECT has no request body and its spliced tunnel must not time out on an idle
                // client read (the upstream side carries the stream idle timeout instead).
                clientReader.idleTimeoutMillis = 0
                if (!validConnectAuthority(request.target)) {
                    writeSimpleError(clientOut, 400, "Bad Request")
                    return
                }
                val endpoint = currentUpstreamEndpoint(session)
                if (endpoint == null) {
                    writeSimpleError(clientOut, 502, "Bad Gateway")
                    return
                }
                val socket = connectUpstream(endpoint, session)
                if (socket == null) {
                    writeSimpleError(clientOut, 502, "Bad Gateway")
                    return
                }
                upstream = socket
                socket.soTimeout = handshakeTimeoutMillis
                forwardConnect(session, client, clientIn, clientOut, socket, request, endpoint)
            } else {
                clientReader.idleTimeoutMillis = streamIdleTimeoutMillis
                val endpoint = currentUpstreamEndpoint(session)
                if (endpoint == null) {
                    writeSimpleError(clientOut, 502, "Bad Gateway")
                    return
                }
                val socket = connectUpstream(endpoint, session)
                if (socket == null) {
                    writeSimpleError(clientOut, 502, "Bad Gateway")
                    return
                }
                upstream = socket
                socket.soTimeout = handshakeTimeoutMillis
                forwardPlainHttp(
                    session = session,
                    client = client,
                    clientReader = clientReader,
                    clientIn = clientIn,
                    clientOut = clientOut,
                    upstream = socket,
                    request = request,
                    endpoint = endpoint,
                )
            }
        } catch (_: Exception) {
            // Fail closed: the sockets close in `finally`; nothing is logged (credentials are
            // never part of an exception message here).
        } finally {
            upstream?.let {
                session.sockets -= it
                runCatching { it.close() }
            }
            session.sockets -= client
            runCatching { client.close() }
        }
    }

    /** Resolves the tunnel HTTP listener and credentials for THIS connection/request. */
    private fun currentUpstreamEndpoint(session: RelaySession): ProxyEndpoint? {
        if (session.stopped.get()) return null
        val available = try {
            tunnelAvailable()
        } catch (_: Exception) {
            false
        }
        if (!available) return null
        val endpoint = try {
            endpointProvider()
        } catch (_: Exception) {
            null
        } ?: return null
        if (!ProxyEndpointStore.isValidLoopbackHost(endpoint.httpHost)) return null
        if (endpoint.httpPort !in ProxyEndpointStore.PORT_MIN..ProxyEndpointStore.PORT_MAX) return null
        return endpoint
    }

    private fun connectUpstream(endpoint: ProxyEndpoint, session: RelaySession): Socket? {
        val socket = try {
            Socket().apply {
                connect(InetSocketAddress(endpoint.httpHost, endpoint.httpPort), connectTimeoutMillis)
                tcpNoDelay = true
            }
        } catch (_: Exception) {
            return null
        }
        if (session.stopped.get()) {
            runCatching { socket.close() }
            return null
        }
        session.sockets += socket
        if (session.stopped.get()) {
            session.sockets -= socket
            runCatching { socket.close() }
            return null
        }
        return socket
    }

    // --- CONNECT -------------------------------------------------------------------------

    private fun forwardConnect(
        session: RelaySession,
        client: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
        upstream: Socket,
        request: ParsedRequest,
        endpoint: ProxyEndpoint,
    ) {
        val upstreamIn = BufferedInputStream(upstream.getInputStream(), BUFFER_SIZE)
        val upstreamOut = upstream.getOutputStream()
        writeConnectRequest(upstreamOut, request, endpoint)
        while (true) {
            val response = readResponseHead(upstreamIn)
            if (response == null) {
                runCatching { writeSimpleError(clientOut, 502, "Bad Gateway") }
                return
            }
            writeResponseHead(clientOut, response)
            val code = response.statusCode
            if (code in 200..299 || code == 101) {
                upstream.soTimeout = streamIdleTimeoutMillis
                upstreamOut.flush()
                splice(session, client, clientIn, clientOut, upstream, upstreamIn, upstreamOut)
                return
            }
            if (code in 100..199) {
                // Interim response: forward it and keep reading for the real head.
                continue
            }
            upstream.soTimeout = streamIdleTimeoutMillis
            copyResponseBody(upstreamIn, clientOut, response, requestMethod = "CONNECT")
            clientOut.flush()
            return
        }
    }

    private fun writeConnectRequest(
        out: OutputStream,
        request: ParsedRequest,
        endpoint: ProxyEndpoint,
    ) {
        val builder = StringBuilder()
        builder.append("CONNECT ").append(request.target).append(' ').append(request.version).append("\r\n")
        var hasHost = false
        for (header in request.headers) {
            if (isProxyOrHopByHop(header.name)) continue
            if (header.name.equals("Host", ignoreCase = true)) hasHost = true
            builder.append(header.name).append(": ").append(header.value).append("\r\n")
        }
        if (!hasHost) {
            builder.append("Host: ").append(request.target).append("\r\n")
        }
        builder.append(PROXY_AUTHORIZATION).append(": ").append(basicAuthorization(endpoint)).append("\r\n")
        builder.append("\r\n")
        out.write(builder.toString().toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    // --- Plain absolute-form HTTP --------------------------------------------------------

    private fun forwardPlainHttp(
        session: RelaySession,
        client: Socket,
        clientReader: ChannelReadStream,
        clientIn: InputStream,
        clientOut: OutputStream,
        upstream: Socket,
        request: ParsedRequest,
        endpoint: ProxyEndpoint,
    ) {
        val upstreamIn = BufferedInputStream(upstream.getInputStream(), BUFFER_SIZE)
        val upstreamOut = upstream.getOutputStream()
        writePlainRequestHeaders(upstreamOut, request, endpoint)
        upstreamOut.flush()
        // Once the request head is sent the upstream socket is waiting on origin work, not on a
        // connect/handshake exchange: use the (longer) stream idle timeout for the response head.
        upstream.soTimeout = streamIdleTimeoutMillis
        if (expectsContinue(request)) {
            // With `Expect: 100-continue` the client waits for a 100 (or a final response) before
            // sending the body, so read upstream's response head(s) before forwarding the body.
            while (true) {
                val response = readResponseHead(upstreamIn)
                if (response == null) {
                    runCatching { writeSimpleError(clientOut, 502, "Bad Gateway") }
                    return
                }
                writeResponseHead(clientOut, response)
                val code = response.statusCode
                if (code == 101) {
                    clientReader.idleTimeoutMillis = 0
                    upstream.soTimeout = streamIdleTimeoutMillis
                    splice(session, client, clientIn, clientOut, upstream, upstreamIn, upstreamOut)
                    return
                }
                if (code in 100..199) {
                    if (code == 100) {
                        forwardRequestBody(clientIn, upstreamOut, request)
                        upstreamOut.flush()
                        // Request body done: a spliced tunnel must not idle-timeout client reads.
                        clientReader.idleTimeoutMillis = 0
                        relayResponse(
                            session,
                            client,
                            clientIn,
                            clientOut,
                            upstream,
                            upstreamIn,
                            upstreamOut,
                            request.method,
                        )
                        return
                    }
                    // Other interim response (e.g. 103 Early Hints): forwarded above; keep reading.
                    continue
                }
                // Final response without 100 (e.g. 417 Expectation Failed): forward it and do
                // not send the request body.
                copyResponseBody(upstreamIn, clientOut, response, request.method)
                clientOut.flush()
                return
            }
        }
        forwardRequestBody(clientIn, upstreamOut, request)
        upstreamOut.flush()
        // Request body done: disable the client-read idle timeout before response/upgrade splice.
        clientReader.idleTimeoutMillis = 0
        relayResponse(session, client, clientIn, clientOut, upstream, upstreamIn, upstreamOut, request.method)
    }

    private fun expectsContinue(request: ParsedRequest): Boolean =
        request.headers.any { header ->
            header.name.equals("Expect", ignoreCase = true) &&
                header.value.split(',').any { it.trim().equals("100-continue", ignoreCase = true) }
        }

    /**
     * Reads upstream response heads until a final response or a 101 upgrade. Interim 1xx heads
     * (other than 101) are forwarded to the client and the next head is read; 101 enters the
     * bidirectional splice; a final response copies its body.
     */
    private fun relayResponse(
        session: RelaySession,
        client: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
        upstream: Socket,
        upstreamIn: InputStream,
        upstreamOut: OutputStream,
        requestMethod: String,
    ) {
        while (true) {
            val response = readResponseHead(upstreamIn)
            if (response == null) {
                runCatching { writeSimpleError(clientOut, 502, "Bad Gateway") }
                return
            }
            writeResponseHead(clientOut, response)
            val code = response.statusCode
            if (code == 101) {
                upstream.soTimeout = streamIdleTimeoutMillis
                splice(session, client, clientIn, clientOut, upstream, upstreamIn, upstreamOut)
                return
            }
            if (code in 100..199) {
                // Interim response: forward it and continue reading the next head.
                continue
            }
            upstream.soTimeout = streamIdleTimeoutMillis
            copyResponseBody(upstreamIn, clientOut, response, requestMethod)
            clientOut.flush()
            return
        }
    }

    private fun writePlainRequestHeaders(
        out: OutputStream,
        request: ParsedRequest,
        endpoint: ProxyEndpoint,
    ) {
        val builder = StringBuilder()
        builder.append(request.method).append(' ').append(request.target).append(' ').append(request.version)
            .append("\r\n")
        for (header in request.headers) {
            if (isProxyOrHopByHop(header.name)) continue
            if (header.name.equals("Connection", ignoreCase = true)) continue
            if (header.name.equals("Keep-Alive", ignoreCase = true)) continue
            builder.append(header.name).append(": ").append(header.value).append("\r\n")
        }
        if (request.isUpgrade) {
            builder.append("Connection: Upgrade\r\n")
        } else {
            // One upstream request per client connection, so each request gets fresh credentials.
            builder.append("Connection: close\r\n")
        }
        builder.append(PROXY_AUTHORIZATION).append(": ").append(basicAuthorization(endpoint)).append("\r\n")
        builder.append("\r\n")
        out.write(builder.toString().toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    private fun forwardRequestBody(
        input: InputStream,
        out: OutputStream,
        request: ParsedRequest,
    ) {
        val transferEncoding = request.headers
            .firstOrNull { it.name.equals("Transfer-Encoding", ignoreCase = true) }
            ?.value
        if (transferEncoding != null && isChunked(transferEncoding)) {
            copyChunked(input, out)
            return
        }
        val contentLengthHeader = request.headers
            .firstOrNull { it.name.equals("Content-Length", ignoreCase = true) }
            ?.value
            ?: return
        val contentLength = contentLengthHeader.trim().toLongOrNull()
            ?: throw IOException("Malformed Content-Length")
        if (contentLength < 0L) throw IOException("Negative Content-Length")
        if (contentLength > 0L) copyExactly(input, out, contentLength)
    }

    // --- Response ------------------------------------------------------------------------

    private fun writeResponseHead(out: OutputStream, response: ResponseHead) {
        val builder = StringBuilder()
        builder.append(response.statusLine).append("\r\n")
        for (header in response.headers) {
            builder.append(header.name).append(": ").append(header.value).append("\r\n")
        }
        builder.append("\r\n")
        out.write(builder.toString().toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    private fun copyResponseBody(
        input: InputStream,
        out: OutputStream,
        response: ResponseHead,
        requestMethod: String,
    ) {
        if (requestMethod.equals("HEAD", ignoreCase = true)) return
        val code = response.statusCode
        if (code in 100..199 || code == 204 || code == 304) return
        val transferEncoding = response.headers
            .firstOrNull { it.name.equals("Transfer-Encoding", ignoreCase = true) }
            ?.value
        if (transferEncoding != null && isChunked(transferEncoding)) {
            copyChunked(input, out)
            return
        }
        val contentLengthHeader = response.headers
            .firstOrNull { it.name.equals("Content-Length", ignoreCase = true) }
            ?.value
        if (contentLengthHeader != null) {
            val contentLength = contentLengthHeader.trim().toLongOrNull()
                ?: throw IOException("Malformed Content-Length")
            if (contentLength < 0L) throw IOException("Negative Content-Length")
            if (contentLength > 0L) copyExactly(input, out, contentLength)
            return
        }
        copyUntilEof(input, out)
    }

    private fun writeSimpleError(out: OutputStream, code: Int, reason: String) {
        val text = "HTTP/1.1 $code $reason\r\n" +
            "Content-Length: 0\r\n" +
            "Connection: close\r\n" +
            "\r\n"
        out.write(text.toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    // --- Bidirectional splice (CONNECT and Upgrade) --------------------------------------

    private fun splice(
        session: RelaySession,
        client: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
        upstream: Socket,
        upstreamIn: InputStream,
        upstreamOut: OutputStream,
    ) {
        // Idle splices (attacker-held CONNECT/upgrade sockets) and blocked writes must not pin
        // worker/splice slots forever. The upstream `soTimeout` bounds a silent upstream read,
        // and an activity watchdog closes BOTH sockets after `streamIdleTimeoutMillis` with no
        // progress in EITHER direction (progress = a chunk read from one side and fully written
        // to the other), which bounds a non-reading client while upstream keeps writing and a
        // client that keeps its socket open after the upstream end; a blocked `write` cannot be
        // bounded by a socket read timeout alone.
        //
        // The client side uses direct SocketChannel streams (never SocketAdaptor / Channels
        // streams, whose blockingLock is shared by a blocked read and every write, deadlocking a
        // concurrent bidirectional splice); the caller has disabled the client-read idle timeout
        // for the spliced lifetime.
        upstream.soTimeout = streamIdleTimeoutMillis
        val lastActivityNanos = AtomicLong(System.nanoTime())
        val idleTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(streamIdleTimeoutMillis.toLong())
        val watchdog = if (streamIdleTimeoutMillis > 0) {
            val checkIntervalMillis = (streamIdleTimeoutMillis / 4).toLong().coerceIn(10L, 1_000L)
            try {
                session.scheduler.scheduleAtFixedRate(
                    {
                        if (System.nanoTime() - lastActivityNanos.get() >= idleTimeoutNanos) {
                            runCatching { client.close() }
                            runCatching { upstream.close() }
                        }
                    },
                    checkIntervalMillis,
                    checkIntervalMillis,
                    TimeUnit.MILLISECONDS,
                )
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }
        val onProgress = { lastActivityNanos.set(System.nanoTime()) }
        val upstreamToClient = try {
            session.splicePool.submit {
                try {
                    pump(upstreamIn, clientOut, onProgress)
                    // Upstream EOF ends the tunnel in BOTH directions: signal the client, then
                    // close both sockets so the main client->upstream pump (whose client-read
                    // idle timeout is disabled for the splice) unblocks promptly instead of
                    // pinning the worker/splice slots on a client that keeps its socket open.
                    runCatching { client.shutdownOutput() }
                    runCatching { client.close() }
                    runCatching { upstream.close() }
                } catch (_: Throwable) {
                    runCatching { client.close() }
                    runCatching { upstream.close() }
                }
            }
        } catch (_: Exception) {
            // The bounded splice pool is full or shut down: fail closed.
            watchdog?.cancel(false)
            runCatching { client.close() }
            runCatching { upstream.close() }
            return
        }
        try {
            try {
                pump(clientIn, upstreamOut, onProgress)
                // Client EOF preserves the half-close: the upstream output is half-closed while
                // the upstream->client direction may keep delivering until its own EOF/idle.
                runCatching { upstream.shutdownOutput() }
            } catch (_: Throwable) {
                runCatching { client.close() }
                runCatching { upstream.close() }
            }
            try {
                upstreamToClient.get()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (_: Exception) {
                // The pump task closed the sockets on failure; nothing else to propagate.
            }
        } finally {
            watchdog?.cancel(false)
        }
    }

    private fun pump(input: InputStream, output: OutputStream, onProgress: () -> Unit = {}) {
        val buffer = ByteArray(BUFFER_SIZE)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            output.write(buffer, 0, read)
            output.flush()
            // Progress is a chunk delivered to the other side: a read whose write then blocks
            // must not refresh the idle watchdog.
            onProgress()
        }
    }

    // --- HTTP parsing / framing helpers --------------------------------------------------

    private class ParsedRequest(
        val method: String,
        val target: String,
        val version: String,
        val headers: List<HeaderLine>,
        val isUpgrade: Boolean,
    )

    private class HeaderLine(val name: String, val value: String)

    private class ResponseHead(
        val statusLine: String,
        val statusCode: Int,
        val headers: List<HeaderLine>,
    )

    private fun readRequest(input: InputStream): ParsedRequest? {
        val total = IntArray(1)
        val requestLine = readBoundedLine(input, total) ?: return null
        val parts = requestLine.split(' ').filter { it.isNotEmpty() }
        if (parts.size != 3) return null
        val method = parts[0]
        val target = parts[1]
        val version = parts[2]
        if (method.isEmpty() || target.isEmpty() || !version.startsWith("HTTP/")) return null
        val headers = readHeaders(input, total) ?: return null
        val isUpgrade = headers.any { it.name.equals("Upgrade", ignoreCase = true) && it.value.isNotBlank() }
        return ParsedRequest(method, target, version, headers, isUpgrade)
    }

    private fun readResponseHead(input: InputStream): ResponseHead? {
        val total = IntArray(1)
        val statusLine = readBoundedLine(input, total) ?: return null
        if (!statusLine.startsWith("HTTP/")) return null
        val rest = statusLine.substringAfter(' ', "").trim()
        val codeToken = rest.substringBefore(' ')
        if (codeToken.length != 3 || !codeToken.all { it.isDigit() }) return null
        val code = codeToken.toIntOrNull() ?: return null
        if (code !in 100..599) return null
        val headers = readHeaders(input, total) ?: return null
        return ResponseHead(statusLine, code, headers)
    }

    private fun readHeaders(input: InputStream, total: IntArray): List<HeaderLine>? {
        val headers = mutableListOf<HeaderLine>()
        while (true) {
            val line = readBoundedLine(input, total) ?: return null
            if (line.isEmpty()) return headers
            val colon = line.indexOf(':')
            if (colon <= 0) return null
            val name = line.substring(0, colon).trim()
            val value = line.substring(colon + 1).trim()
            if (name.isEmpty()) return null
            headers += HeaderLine(name, value)
        }
    }

    private fun readBoundedLine(input: InputStream, totalBytes: IntArray): String? {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) return null
            totalBytes[0] += 1
            if (totalBytes[0] > MAX_HEADER_BYTES) throw IOException("HTTP header block too large")
            if (b == '\n'.code) break
            if (b == '\r'.code) continue
            bytes.write(b)
            if (bytes.size() > MAX_LINE_BYTES) throw IOException("HTTP header line too long")
        }
        return bytes.toByteArray().toString(Charsets.ISO_8859_1)
    }

    private fun isChunked(transferEncoding: String): Boolean =
        transferEncoding.split(',').any { it.trim().equals("chunked", ignoreCase = true) }

    private fun isProxyOrHopByHop(name: String): Boolean = when {
        name.equals(PROXY_AUTHORIZATION, ignoreCase = true) -> true
        name.equals("Proxy-Connection", ignoreCase = true) -> true
        else -> false
    }

    private fun validConnectAuthority(authority: String): Boolean {
        if (authority.any { it.isWhitespace() || it.isISOControl() }) return false
        val colon = authority.lastIndexOf(':')
        if (colon <= 0 || colon == authority.length - 1) return false
        val hostPart = authority.substring(0, colon)
        val portPart = authority.substring(colon + 1)
        if (portPart.length > 5 || !portPart.all { it.isDigit() }) return false
        val port = portPart.toIntOrNull() ?: return false
        if (port !in 1..65535) return false
        return when {
            hostPart.startsWith('[') -> {
                hostPart.length > 2 &&
                    hostPart.endsWith(']') &&
                    hostPart.substring(1, hostPart.length - 1).contains(':')
            }

            hostPart.contains(':') -> false
            else -> hostPart.isNotEmpty()
        }
    }

    private fun basicAuthorization(endpoint: ProxyEndpoint): String {
        val raw = "${endpoint.username}:${endpoint.password}".toByteArray(Charsets.UTF_8)
        return "Basic " + Base64.getEncoder().encodeToString(raw)
    }

    // --- Byte copying --------------------------------------------------------------------

    private fun copyExactly(input: InputStream, out: OutputStream, count: Long) {
        val buffer = ByteArray(BUFFER_SIZE)
        var remaining = count
        while (remaining > 0L) {
            val want = minOf(remaining, buffer.size.toLong()).toInt()
            val read = input.read(buffer, 0, want)
            if (read < 0) throw IOException("Unexpected end of stream")
            if (read == 0) continue
            out.write(buffer, 0, read)
            remaining -= read.toLong()
        }
    }

    private fun copyUntilEof(input: InputStream, out: OutputStream) {
        val buffer = ByteArray(BUFFER_SIZE)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            out.write(buffer, 0, read)
            out.flush()
        }
    }

    private fun copyChunked(input: InputStream, out: OutputStream) {
        while (true) {
            // Each chunk-size line gets its own bounded-line budget; the header-size budget is
            // per line, never cumulative across the whole (possibly huge) chunked body.
            val sizeLine = readBoundedLine(input, IntArray(1))
                ?: throw IOException("Unexpected end of chunked stream")
            val sizeToken = sizeLine.substringBefore(';').trim()
            val size = sizeToken.toLongOrNull(16) ?: throw IOException("Malformed chunk size")
            if (size < 0L) throw IOException("Negative chunk size")
            out.write(sizeLine.toByteArray(Charsets.ISO_8859_1))
            out.write(crlfBytes)
            if (size == 0L) {
                // Trailer section: every header line until the empty terminator line, with one
                // shared budget for the trailer header block.
                val trailerBudget = IntArray(1)
                while (true) {
                    val trailer = readBoundedLine(input, trailerBudget)
                        ?: throw IOException("Unexpected end of chunked trailers")
                    if (trailer.isEmpty()) {
                        out.write(crlfBytes)
                        out.flush()
                        return
                    }
                    out.write(trailer.toByteArray(Charsets.ISO_8859_1))
                    out.write(crlfBytes)
                }
            }
            copyExactly(input, out, size)
            // Chunk data is followed by exactly CRLF; forward it verbatim.
            val cr = input.read()
            val lf = input.read()
            if (cr < 0 || lf < 0) throw IOException("Unexpected end of chunked body")
            out.write(cr)
            out.write(lf)
            out.flush()
        }
    }

    /**
     * Direct blocking-read stream over an accepted [SocketChannel]. It deliberately avoids
     * `SocketAdaptor`/`Channels.newInputStream` (both synchronize on the channel's shared
     * `blockingLock()` for the whole blocking read, which deadlocks against a concurrent write
     * that needs the same lock in the opposite splice direction).
     *
     * Deadlines are enforced by a watchdog task that shuts down the channel's input side:
     * - [absoluteDeadlineNanos] bounds the WHOLE request head (a trickling peer cannot extend it);
     * - [idleTimeoutMillis] bounds each read while reading a request body.
     */
    private class ChannelReadStream(
        private val channel: SocketChannel,
        private val scheduler: ScheduledExecutorService,
    ) : InputStream() {

        @Volatile
        var absoluteDeadlineNanos: Long? = null

        @Volatile
        var idleTimeoutMillis: Int = 0

        @Volatile
        private var timedOut: Boolean = false

        override fun read(): Int {
            val one = ByteArray(1)
            val n = read(one, 0, 1)
            return if (n <= 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val deadline = absoluteDeadlineNanos
            val timeoutMillis = if (deadline != null) {
                val remainingNanos = deadline - System.nanoTime()
                if (remainingNanos <= 0L) {
                    throw SocketTimeoutException("The relay request head deadline elapsed")
                }
                TimeUnit.NANOSECONDS.toMillis(remainingNanos)
                    .coerceAtLeast(1L)
                    .coerceAtMost(Int.MAX_VALUE.toLong())
                    .toInt()
            } else {
                idleTimeoutMillis
            }
            val watchdog = if (timeoutMillis > 0) {
                try {
                    scheduler.schedule(
                        {
                            timedOut = true
                            runCatching { channel.shutdownInput() }
                        },
                        timeoutMillis.toLong(),
                        TimeUnit.MILLISECONDS,
                    )
                } catch (_: Exception) {
                    null
                }
            } else {
                null
            }
            try {
                val buffer = ByteBuffer.wrap(b, off, len)
                while (true) {
                    val n = try {
                        channel.read(buffer)
                    } catch (_: AsynchronousCloseException) {
                        -1
                    } catch (_: ClosedChannelException) {
                        -1
                    }
                    if (timedOut) throw SocketTimeoutException("The relay read deadline elapsed")
                    if (n < 0) return -1
                    if (n > 0) return n
                    if (!channel.isOpen) return -1
                    // A blocking channel read should not return 0; loop on a spurious wakeup.
                }
            } finally {
                watchdog?.cancel(false)
            }
        }

        override fun close() {
            runCatching { channel.close() }
        }
    }

    /**
     * Direct blocking-write stream over an accepted [SocketChannel]; avoids
     * `Channels.newOutputStream` (which takes the channel's shared `blockingLock()` on every
     * write and therefore deadlocks against a concurrent blocking read in the splice).
     */
    private class ChannelWriteStream(
        private val channel: SocketChannel,
    ) : OutputStream() {

        override fun write(b: Int) {
            write(byteArrayOf(b.toByte()), 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len == 0) return
            val buffer = ByteBuffer.wrap(b, off, len)
            while (buffer.hasRemaining()) {
                val n = try {
                    channel.write(buffer)
                } catch (e: ClosedChannelException) {
                    throw IOException("The relay client channel is closed", e)
                }
                if (n < 0) throw IOException("The relay client write failed")
                if (n == 0 && !channel.isOpen) {
                    throw IOException("The relay client channel is closed")
                }
            }
        }

        override fun flush() = Unit

        override fun close() {
            runCatching { channel.close() }
        }
    }

    private val crlfBytes = "\r\n".toByteArray(Charsets.ISO_8859_1)
}
