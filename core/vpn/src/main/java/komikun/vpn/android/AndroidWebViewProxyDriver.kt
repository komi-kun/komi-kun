// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.android

import android.content.Context
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import komikun.vpn.routing.WebViewProxyDriver
import komikun.vpn.routing.WebViewProxyDriverException
import komikun.vpn.tunnel.ProxyEndpointStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Stock androidx.webkit `PROXY_OVERRIDE` driver: points the process-wide WebView proxy at the
 * tunnel's unauthenticated loopback SOCKS5 listener.
 *
 * - Only loopback literal hosts are accepted (the listener is loopback-only; no bypass rules and
 *   no implicit direct rules are configured).
 * - The rule is `socks5://<host>:<port>` (IPv6 literals bracketed) — the locked v1 scheme. A
 *   device whose WebView rejects the scheme throws and the manager fails closed
 *   (`WEBVIEW_PROXY_FAILED`).
 * - Every callback waits on a dedicated single-thread daemon executor with a fresh generation
 *   token and a bounded timeout; stale callbacks from a timed-out/previous operation are ignored,
 *   and all platform exceptions are wrapped in [WebViewProxyDriverException] (no secrets exist in
 *   this unauthenticated socks override).
 */
class AndroidWebViewProxyDriver(
    @Suppress("UNUSED_PARAMETER") context: Context,
    private val callbackTimeoutMillis: Long = DEFAULT_CALLBACK_TIMEOUT_MS,
) : WebViewProxyDriver {

    companion object {
        const val DEFAULT_CALLBACK_TIMEOUT_MS: Long = 5_000L
        private const val THREAD_NAME = "komikun-webview-proxy"
    }

    private val callbackGeneration = AtomicLong(0L)
    private val closed = AtomicBoolean(false)
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, THREAD_NAME).apply { isDaemon = true }
    }

    override fun isSupported(): Boolean =
        try {
            WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)
        } catch (_: Throwable) {
            false
        }

    override suspend fun setProxy(
        host: String,
        port: Int,
    ) {
        if (closed.get()) {
            throw WebViewProxyDriverException("The WebView proxy driver is closed")
        }
        if (!ProxyEndpointStore.isValidLoopbackHost(host) ||
            port !in ProxyEndpointStore.PORT_MIN..ProxyEndpointStore.PORT_MAX
        ) {
            throw WebViewProxyDriverException("The WebView proxy endpoint is not a loopback listener")
        }
        val safeHost = if (host.contains(':')) "[$host]" else host
        val config = try {
            ProxyConfig.Builder()
                .addProxyRule("socks5://$safeHost:$port")
                .removeImplicitRules()
                .build()
        } catch (e: Exception) {
            throw WebViewProxyDriverException("The WebView proxy override could not be configured", e)
        }
        awaitCallback("The WebView proxy override was not applied") { callback ->
            ProxyController.getInstance().setProxyOverride(config, executor, callback)
        }
    }

    override suspend fun clearProxy() {
        if (closed.get()) {
            throw WebViewProxyDriverException("The WebView proxy driver is closed")
        }
        awaitCallback("The WebView proxy override was not cleared") { callback ->
            ProxyController.getInstance().clearProxyOverride(executor, callback)
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { executor.shutdownNow() }
        }
    }

    private suspend fun awaitCallback(
        failureMessage: String,
        start: (Runnable) -> Unit,
    ) {
        val token = callbackGeneration.incrementAndGet()
        val completed = try {
            withTimeoutOrNull(callbackTimeoutMillis) {
                suspendCancellableCoroutine<Unit> { continuation ->
                    val callback = Runnable {
                        if (callbackGeneration.get() == token && continuation.isActive) {
                            runCatching { continuation.resume(Unit) }
                        }
                    }
                    try {
                        start(callback)
                    } catch (t: Throwable) {
                        if (continuation.isActive) {
                            runCatching { continuation.resumeWithException(t) }
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: WebViewProxyDriverException) {
            throw e
        } catch (e: Throwable) {
            throw WebViewProxyDriverException(failureMessage, e)
        }
        if (completed == null) {
            throw WebViewProxyDriverException(failureMessage)
        }
    }

    override fun toString(): String = "AndroidWebViewProxyDriver"
}
