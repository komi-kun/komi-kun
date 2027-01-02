package eu.kanade.tachiyomi.network

import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.logging.HttpLoggingInterceptor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Pins the debug HTTP logging redaction: the in-app VPN's loopback proxy adds `Proxy-Authorization`
 * on its 407 retry path (LoopbackProxyAuthenticator), so a HEADERS-level log must never print that
 * value (or the credentials it carries). Uses a real loopback HTTP proxy server so the OkHttp
 * authenticator retry path actually runs end to end.
 */
class SensitiveHeaderRedactionTest {

    @Test
    fun `proxy credentials added on a 407 retry never appear in debug logs`() {
        val logs = mutableListOf<String>()
        val logger = HttpLoggingInterceptor.Logger { message -> synchronized(logs) { logs += message } }
        val interceptor = HttpLoggingInterceptor(logger)
            .configureForNetworkHelper(redactSensitiveHeaders = true)

        val username = "tunnel-user"
        val password = "s3cr3t-pa55"
        val expectedHeader = Credentials.basic(username, password)
        val expectedToken = expectedHeader.removePrefix("Basic ")

        FakeProxyServer().use { proxy ->
            val client = OkHttpClient.Builder()
                .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxy.port)))
                .proxyAuthenticator { _, response ->
                    if (response.request.header("Proxy-Authorization") == null) {
                        response.request.newBuilder()
                            .header("Proxy-Authorization", expectedHeader)
                            .build()
                    } else {
                        null
                    }
                }
                .addNetworkInterceptor(interceptor)
                .callTimeout(10, TimeUnit.SECONDS)
                .build()

            client.newCall(Request.Builder().url("http://example.test/").build()).execute().use { response ->
                assertEquals(200, response.code)
            }
        }

        val logged = synchronized(logs) { logs.joinToString("\n") }
        assertTrue(logged.contains("--> GET"), "the request headers must have been logged: $logged")
        assertTrue(
            logged.contains("Proxy-Authorization"),
            "the retry request with Proxy-Authorization must have passed the logging interceptor: $logged",
        )
        assertFalse(logged.contains(expectedHeader), "the Proxy-Authorization value leaked into debug logs")
        assertFalse(logged.contains(expectedToken), "the base64 proxy credentials leaked into debug logs")
        assertFalse(logged.contains(password), "the raw proxy password leaked into debug logs")
    }

    @Test
    fun `sensitive header list covers app auth and proxy auth`() {
        assertEquals(
            listOf("Authorization", "Auth", "Proxy-Authorization", "Proxy-Authenticate"),
            SENSITIVE_HTTP_LOG_HEADERS,
        )
    }

    /** Minimal HTTP proxy: answers 407 (with a Basic challenge) until Proxy-Authorization is sent. */
    private class FakeProxyServer : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port: Int = server.localPort

        private val worker = thread(isDaemon = true, name = "fake-http-proxy") {
            try {
                while (!server.isClosed) {
                    val client = server.accept()
                    try {
                        client.use { socket ->
                            val input = socket.getInputStream()
                            val output = socket.getOutputStream()
                            val headers = mutableListOf<String>()
                            val requestLine = readLine(input) ?: return@use
                            headers += requestLine
                            while (true) {
                                val line = readLine(input) ?: return@use
                                if (line.isEmpty()) break
                                headers += line
                            }
                            val hasProxyAuth = headers.any {
                                it.startsWith("Proxy-Authorization:", ignoreCase = true)
                            }
                            val response = if (hasProxyAuth) {
                                "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"
                            } else {
                                "HTTP/1.1 407 Proxy Authentication Required\r\n" +
                                    "Proxy-Authenticate: Basic realm=\"test\"\r\n" +
                                    "Content-Length: 0\r\nConnection: close\r\n\r\n"
                            }
                            output.write(response.toByteArray(Charsets.ISO_8859_1))
                            output.flush()
                        }
                    } catch (_: Exception) {
                        // Connection aborted by the client; keep serving.
                    }
                }
            } catch (_: Exception) {
                // Server socket closed by close().
            }
        }

        private fun readLine(input: InputStream): String? {
            val bytes = mutableListOf<Byte>()
            while (true) {
                val next = try {
                    input.read()
                } catch (_: Exception) {
                    return null
                }
                if (next == -1) return if (bytes.isEmpty()) null else String(bytes.toByteArray(), Charsets.ISO_8859_1)
                if (next == '\n'.code) {
                    val line = String(bytes.toByteArray(), Charsets.ISO_8859_1)
                    return line.removeSuffix("\r")
                }
                bytes += next.toByte()
            }
        }

        override fun close() {
            runCatching { server.close() }
            worker.join(2_000)
        }
    }
}
