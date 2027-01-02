// SPDX-License-Identifier: Apache-2.0
// Android binding for the shared WebView proxy-override coordinator.
//
// This is the ONLY production file that touches AndroidX WebKit `ProxyController`: upstream's
// direct-flow `WebViewProxy` and the in-app VPN `AndroidWebViewProxyDriver` both go through the
// same serialized coordinator here, so neither can clear or replace the other's override.
// GPL-free (Apache-2.0); see `KunWebViewProxyCoordinator.kt` for the ordering/ownership rules.
package komikun.network

import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Process-wide entry point for the shared WebView proxy-override coordinator. Both the upstream
 * direct-flow alignment proxy and the in-app VPN relay driver use this singleton; it serializes
 * every `ProxyController` set/clear and enforces VPN-over-direct ownership.
 */
object KunWebViewProxyController {

    private val callbackExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "kun-webview-proxy-callback").apply { isDaemon = true }
    }

    private val platform: KunWebViewProxyPlatform<ProxyConfig> = object : KunWebViewProxyPlatform<ProxyConfig> {
        override fun isSupported(): Boolean =
            try {
                WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)
            } catch (_: Throwable) {
                false
            }

        override fun setProxy(config: ProxyConfig, onResult: (Throwable?) -> Unit) {
            try {
                ProxyController.getInstance().setProxyOverride(config, callbackExecutor) {
                    onResult(null)
                }
            } catch (t: Throwable) {
                onResult(t)
            }
        }

        override fun clearProxy(onResult: (Throwable?) -> Unit) {
            try {
                ProxyController.getInstance().clearProxyOverride(callbackExecutor) {
                    onResult(null)
                }
            } catch (t: Throwable) {
                onResult(t)
            }
        }
    }

    private val coordinator = KunWebViewProxyCoordinator(platform)

    fun isSupported(): Boolean = coordinator.isSupported()

    fun requestSet(
        owner: KunWebViewProxyOwner,
        config: ProxyConfig,
        onResult: (Throwable?) -> Unit,
    ) = coordinator.requestSet(owner, config, onResult)

    fun requestClear(
        owner: KunWebViewProxyOwner,
        onResult: (Throwable?) -> Unit,
    ) = coordinator.requestClear(owner, onResult)

    fun isOwnerActive(owner: KunWebViewProxyOwner): Boolean = coordinator.isOwnerActive(owner)
}
