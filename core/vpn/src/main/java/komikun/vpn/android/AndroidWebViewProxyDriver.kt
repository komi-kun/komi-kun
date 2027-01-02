// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.android

import android.content.Context
import androidx.webkit.ProxyConfig
import komikun.network.KunWebViewProxyController
import komikun.network.KunWebViewProxyOwner
import komikun.vpn.routing.WebViewProxyDriver
import komikun.vpn.routing.WebViewProxyDriverException
import komikun.vpn.tunnel.ProxyEndpointStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Stock androidx.webkit `PROXY_OVERRIDE` driver: points the process-wide WebView proxy at the
 * app-owned loopback HTTP relay, which injects the tunnel's authenticated HTTP proxy credentials.
 *
 * - Only loopback literal hosts are accepted (the relay is loopback-only; no bypass rules and
 *   no implicit direct rules are configured).
 * - The rule is `http://<host>:<port>` (IPv6 literals bracketed). A device whose WebView rejects
 *   the scheme throws and the manager fails closed (`WEBVIEW_PROXY_FAILED`).
 * - Every set/clear goes through the shared process-wide coordinator
 *   (`KunWebViewProxyController`), which serializes it with the upstream direct-flow alignment
 *   proxy: a direct clear can never clear an active VPN relay override and a pending direct
 *   clear completes before the VPN override is applied. Each request carries a bounded timeout;
 *   failures/timeouts are wrapped in [WebViewProxyDriverException] (the driver never sees or
 *   logs credentials).
 */
class AndroidWebViewProxyDriver(
    @Suppress("UNUSED_PARAMETER") context: Context,
    private val callbackTimeoutMillis: Long = DEFAULT_CALLBACK_TIMEOUT_MS,
) : WebViewProxyDriver {

    companion object {
        const val DEFAULT_CALLBACK_TIMEOUT_MS: Long = 5_000L
    }

    private val closed = AtomicBoolean(false)

    @Volatile
    private var appliedEndpoint: Pair<String, Int>? = null

    override fun isSupported(): Boolean =
        try {
            KunWebViewProxyController.isSupported()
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
                .addProxyRule("http://$safeHost:$port")
                .removeImplicitRules()
                .build()
        } catch (e: Exception) {
            throw WebViewProxyDriverException("The WebView proxy override could not be configured", e)
        }
        appliedEndpoint = null
        awaitCoordinator("The WebView proxy override was not applied") { onResult ->
            KunWebViewProxyController.requestSet(KunWebViewProxyOwner.VPN_RELAY, config, onResult)
        }
        appliedEndpoint = host to port
    }

    override suspend fun clearProxy() {
        if (closed.get()) {
            throw WebViewProxyDriverException("The WebView proxy driver is closed")
        }
        appliedEndpoint = null
        awaitCoordinator("The WebView proxy override was not cleared") { onResult ->
            KunWebViewProxyController.requestClear(KunWebViewProxyOwner.VPN_RELAY, onResult)
        }
    }

    override fun isProxyActive(host: String, port: Int): Boolean =
        appliedEndpoint == (host to port) &&
            try {
                KunWebViewProxyController.isOwnerActive(KunWebViewProxyOwner.VPN_RELAY)
            } catch (_: Throwable) {
                false
            }

    override fun close() {
        closed.set(true)
    }

    private suspend fun awaitCoordinator(
        failureMessage: String,
        start: ((Throwable?) -> Unit) -> Unit,
    ) {
        val completed = try {
            withTimeoutOrNull(callbackTimeoutMillis) {
                suspendCancellableCoroutine<Unit> { continuation ->
                    start { failure ->
                        if (continuation.isActive) {
                            if (failure == null) {
                                runCatching { continuation.resume(Unit) }
                            } else {
                                runCatching {
                                    continuation.resumeWithException(
                                        WebViewProxyDriverException(failureMessage, failure),
                                    )
                                }
                            }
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
