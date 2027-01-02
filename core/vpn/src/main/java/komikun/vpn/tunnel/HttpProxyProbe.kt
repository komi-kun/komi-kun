// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.tunnel

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Base64

/** Why an [HttpProxyProbe] attempt did not pass (static, secret-free detail). */
enum class HttpProxyProbeFailure {
    INVALID_ENDPOINT,
    CONNECT_FAILED,
    TIMEOUT,
    IO_FAILED,
    PROTOCOL_ERROR,
    BAD_CHALLENGE,
    AUTH_REJECTED,
}

/** Outcome of one synchronous [HttpProxyProbe] attempt. */
sealed interface HttpProxyProbeResult {
    data object Accepted : HttpProxyProbeResult

    data class Failed(
        val reason: HttpProxyProbeFailure,
        val detail: String,
    ) : HttpProxyProbeResult
}

/**
 * Pure JVM HTTP-proxy liveness/authentication probe for one loopback [ProxyEndpoint].
 *
 * The probe never sends traffic to a real origin:
 * 1. an unauthenticated `GET http://probe.invalid/` through the HTTP proxy must be answered with
 *    `407` and a `Proxy-Authenticate` header offering `Basic` (the listener challenges before
 *    forwarding anything);
 * 2. the same request carrying the endpoint's `Proxy-Authorization: Basic …` must get a valid
 *    HTTP status other than `407` (any code — 502/504/400/200 — proves the proxy accepted the
 *    credentials and tried to forward; the response body is never read).
 *
 * Secrets: the `Proxy-Authorization` header value is only ever written to the socket. No result,
 * detail, exception message or [toString] includes a credential or a header value. Every failure
 * is returned as [HttpProxyProbeResult.Failed] — the probe never throws.
 *
 * The listener may still be binding right after the engine reports UP, so callers retry the probe
 * within their own deadline (transient connect failures are ordinary failures).
 */
class HttpProxyProbe(
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
    private val socketFactory: (host: String, port: Int, connectTimeoutMs: Int) -> Socket =
        { host, port, timeout ->
            Socket().apply { connect(InetSocketAddress(host, port), timeout) }
        },
) {

    companion object {
        const val PROBE_HOST: String = "probe.invalid"
        const val DEFAULT_CONNECT_TIMEOUT_MS: Int = 2_000
        const val DEFAULT_READ_TIMEOUT_MS: Int = 2_000

        private const val MAX_LINE_BYTES = 8 * 1024
        private const val MAX_HEADER_BYTES = 32 * 1024
        private const val PROXY_AUTH_HEADER = "Proxy-Authorization"
        private val BASIC_SCHEME = Regex("(?i)(^|[,\\s])basic($|[,\\s])")
    }

    fun probe(endpoint: ProxyEndpoint): HttpProxyProbeResult {
        if (!ProxyEndpointStore.isValidLoopbackHost(endpoint.httpHost) ||
            endpoint.httpPort !in ProxyEndpointStore.PORT_MIN..ProxyEndpointStore.PORT_MAX
        ) {
            return HttpProxyProbeResult.Failed(
                HttpProxyProbeFailure.INVALID_ENDPOINT,
                "The proxy endpoint is not a loopback HTTP listener",
            )
        }
        val first = exchange(
            host = endpoint.httpHost,
            port = endpoint.httpPort,
            proxyAuthorization = null,
            readHeaders = true,
        )
        val challenge = when (first) {
            is ProbeExchange.Failure -> return first.failed
            is ProbeExchange.Response -> first
        }
        if (challenge.code != 407) {
            return HttpProxyProbeResult.Failed(
                HttpProxyProbeFailure.BAD_CHALLENGE,
                "The local proxy did not answer the unauthenticated probe with 407",
            )
        }
        val offersBasic = challenge.headers.any { (name, value) ->
            name.equals("Proxy-Authenticate", ignoreCase = true) && BASIC_SCHEME.containsMatchIn(value)
        }
        if (!offersBasic) {
            return HttpProxyProbeResult.Failed(
                HttpProxyProbeFailure.BAD_CHALLENGE,
                "The local proxy challenge did not offer Basic authentication",
            )
        }

        val authorization = "Basic " + Base64.getEncoder().encodeToString(
            "${endpoint.username}:${endpoint.password}".toByteArray(Charsets.UTF_8),
        )
        val second = exchange(
            host = endpoint.httpHost,
            port = endpoint.httpPort,
            proxyAuthorization = authorization,
            readHeaders = false,
        )
        return when (second) {
            is ProbeExchange.Failure -> second.failed
            is ProbeExchange.Response -> when (second.code) {
                407 -> HttpProxyProbeResult.Failed(
                    HttpProxyProbeFailure.AUTH_REJECTED,
                    "The local proxy rejected the authentication credentials",
                )

                else -> HttpProxyProbeResult.Accepted
            }
        }
    }

    private sealed interface ProbeExchange {
        data class Response(
            val code: Int,
            val headers: List<Pair<String, String>>,
        ) : ProbeExchange

        data class Failure(
            val failed: HttpProxyProbeResult.Failed,
        ) : ProbeExchange
    }

    private fun exchange(
        host: String,
        port: Int,
        proxyAuthorization: String?,
        readHeaders: Boolean,
    ): ProbeExchange {
        var socket: Socket? = null
        try {
            socket = socketFactory(host, port, connectTimeoutMs)
            socket.soTimeout = readTimeoutMs
            val request = buildString {
                append("GET http://").append(PROBE_HOST).append("/ HTTP/1.1\r\n")
                append("Host: ").append(PROBE_HOST).append("\r\n")
                if (proxyAuthorization != null) {
                    append(PROXY_AUTH_HEADER).append(": ").append(proxyAuthorization).append("\r\n")
                }
                append("Proxy-Connection: close\r\n")
                append("\r\n")
            }
            socket.getOutputStream().apply {
                write(request.toByteArray(Charsets.US_ASCII))
                flush()
            }
            val input = BufferedInputStream(socket.getInputStream())
            val statusLine = readLineLimited(input, MAX_LINE_BYTES)
                ?: return failure(
                    HttpProxyProbeFailure.IO_FAILED,
                    "The local proxy closed the connection before replying",
                )
            val code = parseStatusCode(statusLine)
                ?: return failure(
                    HttpProxyProbeFailure.PROTOCOL_ERROR,
                    "The local proxy did not send a valid HTTP status line",
                )
            val headers = mutableListOf<Pair<String, String>>()
            if (readHeaders) {
                var total = 0
                while (true) {
                    val line = readLineLimited(input, MAX_LINE_BYTES)
                        ?: return failure(
                            HttpProxyProbeFailure.IO_FAILED,
                            "The local proxy closed the connection during its challenge",
                        )
                    total += line.length + 2
                    if (total > MAX_HEADER_BYTES) {
                        return failure(
                            HttpProxyProbeFailure.PROTOCOL_ERROR,
                            "The local proxy sent an oversized challenge response",
                        )
                    }
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    if (colon <= 0) {
                        return failure(
                            HttpProxyProbeFailure.PROTOCOL_ERROR,
                            "The local proxy sent a malformed challenge header",
                        )
                    }
                    headers += line.substring(0, colon).trim() to line.substring(colon + 1).trim()
                }
            }
            return ProbeExchange.Response(code, headers)
        } catch (_: SocketTimeoutException) {
            return failure(HttpProxyProbeFailure.TIMEOUT, "The local proxy probe timed out")
        } catch (_: ConnectException) {
            return failure(
                HttpProxyProbeFailure.CONNECT_FAILED,
                "Could not connect to the local proxy listener",
            )
        } catch (_: IOException) {
            return failure(HttpProxyProbeFailure.IO_FAILED, "The local proxy connection failed")
        } catch (_: Exception) {
            return failure(HttpProxyProbeFailure.IO_FAILED, "The local proxy probe failed")
        } finally {
            runCatching { socket?.close() }
        }
    }

    private fun failure(
        reason: HttpProxyProbeFailure,
        detail: String,
    ): ProbeExchange = ProbeExchange.Failure(HttpProxyProbeResult.Failed(reason, detail))

    private fun parseStatusCode(statusLine: String): Int? {
        val trimmed = statusLine.trim()
        if (!trimmed.startsWith("HTTP/")) return null
        val rest = trimmed.substringAfter(' ', missingDelimiterValue = "").trimStart()
        val codeToken = rest.substringBefore(' ', missingDelimiterValue = rest)
        if (codeToken.length != 3 || !codeToken.all { it.isDigit() }) return null
        val code = codeToken.toIntOrNull() ?: return null
        return code.takeIf { it in 100..599 }
    }

    private fun readLineLimited(
        input: InputStream,
        maxBytes: Int,
    ): String? {
        val bytes = ByteArrayOutputStream()
        var sawAny = false
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (sawAny) bytes.toByteArray().toString(Charsets.ISO_8859_1) else null
            }
            sawAny = true
            if (b == '\n'.code) break
            if (bytes.size() >= maxBytes) {
                throw IOException("Line too long")
            }
            bytes.write(b)
        }
        var line = bytes.toByteArray().toString(Charsets.ISO_8859_1)
        if (line.endsWith("\r")) line = line.dropLast(1)
        return line
    }
}
