// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.e2e

import android.app.Activity
import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ViewGroup
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import eu.kanade.tachiyomi.util.system.setDefaultSettings
import komikun.network.KunNetworkRouting
import komikun.network.KunRouteException
import komikun.network.KunWebViewSession
import komikun.vpn.VpnController
import komikun.webview.applyVpnWebRtcMitigation
import kotlinx.coroutines.runBlocking
import mihon.app.di.appGraph
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Debug-only, non-exported WebView host used by the `komikun.vpn.e2e` instrumentation suite to
 * exercise a real WebView through the production in-app VPN seam without driving the full app UI.
 *
 * It acquires a [KunWebViewSession] on a background thread before creating/loading any WebView
 * (mirroring `VpnWebViewGate`), installs the WebRTC/WebTransport mitigation via the production
 * helper when the session uses the proxy and the resolved setting is on (mirroring
 * `WebViewScreenContent`), and exposes its state/methods to the same-process instrumentation tests.
 * It contains no production hook and lives only in the debug variant.
 */
class VpnE2eWebViewActivity : Activity() {

    companion object {
        const val EXTRA_URL = "url"
        const val EXTRA_SOURCE_ID = "sourceId"
        private const val TAG = "VpnE2eWebView"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val destroyed = AtomicBoolean(false)

    @Volatile var sourceId: Long? = null

    @Volatile var session: KunWebViewSession? = null

    @Volatile var acquireSucceeded: Boolean = false

    @Volatile var acquireFailureCode: String? = null

    @Volatile var acquireFailureMessage: String? = null

    @Volatile var sessionUsesProxy: Boolean = false

    @Volatile var sessionValidAtAcquire: Boolean = false

    @Volatile var webView: WebView? = null

    @Volatile var mitigationApplied: Boolean = false

    @Volatile var pageFinished: Boolean = false

    @Volatile var pageFinishedUrl: String? = null

    @Volatile var loadErrorCode: Int? = null

    @Volatile var loadErrorDescription: String? = null

    @Volatile var lastRequestedUrl: String? = null

    @Volatile var loadStarted: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sourceId = if (intent.hasExtra(EXTRA_SOURCE_ID)) {
            intent.getLongExtra(EXTRA_SOURCE_ID, -1L).takeIf { it >= 0L }
        } else {
            null
        }
        val url = intent.getStringExtra(EXTRA_URL)
        if (url.isNullOrBlank()) {
            acquireFailureCode = "MISSING_URL"
            acquireFailureMessage = "url extra is required"
            return
        }
        lastRequestedUrl = url
        val controller = applicationContext.appGraph.vpnController
        Thread({
            try {
                val acquired = runBlocking { KunNetworkRouting.acquireWebViewSession(sourceId) }
                if (!acquired.isValid) {
                    runCatching { acquired.close() }
                    mainHandler.post {
                        acquireFailureCode = "SESSION_INVALID"
                        acquireFailureMessage = "the acquired WebView session is not valid"
                    }
                    return@Thread
                }
                mainHandler.post { onSessionAcquired(acquired, url, controller) }
            } catch (e: KunRouteException) {
                Log.i(TAG, "WebView session acquire failed code=${e.code}")
                mainHandler.post {
                    acquireFailureCode = e.code ?: "UNKNOWN"
                    acquireFailureMessage = e.message
                }
            } catch (t: Throwable) {
                Log.i(TAG, "WebView session acquire threw ${t.javaClass.simpleName}")
                mainHandler.post {
                    acquireFailureCode = "ERROR"
                    acquireFailureMessage = "${t.javaClass.simpleName}: ${t.message}"
                }
            }
        }, "vpn-e2e-webview-acquire").start()
    }

    private fun onSessionAcquired(
        session: KunWebViewSession,
        url: String,
        controller: VpnController,
    ) {
        if (destroyed.get()) {
            runCatching { session.close() }
            return
        }
        this.session = session
        sessionUsesProxy = session.usesProxy
        sessionValidAtAcquire = session.isValid
        acquireSucceeded = true

        // Mirrors WebViewScreenContent/VpnWebViewGate: mitigation is installed before the first
        // loadUrl, only when the session actually proxy-routes and the resolved setting is on.
        val tunnelRequired = session.usesProxy && controller.isWebRtcMitigationEnabled(sourceId)
        val created = WebView(this)
        created.setDefaultSettings()
        mitigationApplied = created.applyVpnWebRtcMitigation(tunnelRequired)
        created.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                loadStarted = true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                pageFinished = true
                pageFinishedUrl = url
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                if (request == null || request.isForMainFrame) {
                    loadErrorCode = error?.errorCode
                    loadErrorDescription = error?.description?.toString()
                }
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?,
            ): Boolean {
                val held = this@VpnE2eWebViewActivity.session
                return held == null || !held.isValid
            }

            override fun onReceivedSslError(
                view: WebView?,
                handler: SslErrorHandler?,
                error: SslError?,
            ) {
                loadErrorCode = -1
                loadErrorDescription = "SSL_ERROR primary=${error?.primaryError}"
                handler?.cancel()
            }
        }
        webView = created
        setContentView(created)
        created.loadUrl(url)
    }

    /** Resets completion/error markers and loads [url]; must be called on the main thread. */
    fun loadUrlAndReset(url: String) {
        val created = webView ?: return
        if (destroyed.get()) return
        pageFinished = false
        pageFinishedUrl = null
        loadErrorCode = null
        loadErrorDescription = null
        loadStarted = false
        lastRequestedUrl = url
        created.loadUrl(url)
    }

    /** Evaluates [script] in the page; must be called on the main thread. */
    fun evaluateJs(script: String, onResult: (String?) -> Unit) {
        val created = webView
        if (created == null || destroyed.get()) {
            onResult(null)
            return
        }
        created.evaluateJavascript(script) { value -> onResult(value) }
    }

    /** Closes the session and destroys the WebView; must be called on the main thread. */
    fun closeSession() {
        if (!destroyed.compareAndSet(false, true)) {
            session?.let { runCatching { it.close() } }
            session = null
            return
        }
        val held = session
        session = null
        sessionUsesProxy = false
        runCatching { held?.close() }
        val created = webView
        webView = null
        if (created != null) {
            runCatching { created.stopLoading() }
            runCatching { (created.parent as? ViewGroup)?.removeView(created) }
            runCatching { created.destroy() }
        }
    }

    override fun onDestroy() {
        closeSession()
        super.onDestroy()
    }
}
