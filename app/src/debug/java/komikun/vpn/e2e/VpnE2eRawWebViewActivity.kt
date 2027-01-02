// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.e2e

import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Bundle
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Debug-only, non-exported host for an UNMANAGED, extension-style WebView used by the
 * `komikun.vpn.e2e` instrumentation suite.
 *
 * Unlike [VpnE2eWebViewActivity] this activity deliberately does NOT use the production
 * `VpnWebViewGate`, does NOT acquire a `KunWebViewSession`/lease and does NOT apply the WebRTC
 * document-start mitigation. It mirrors an extension-created plain `WebView(context)`: the only
 * thing routing it is the process-wide WebView proxy override installed by the in-app VPN's
 * global mode. JavaScript is enabled so the test can read the loaded body/probe globals; no
 * production hook is used and the activity lives only in the debug variant.
 */
class VpnE2eRawWebViewActivity : ComponentActivity() {

    companion object {
        const val EXTRA_URL = "url"
    }

    @Volatile var webView: WebView? = null

    @Volatile var pageFinished: Boolean = false

    @Volatile var pageFinishedUrl: String? = null

    @Volatile var loadErrorCode: Int? = null

    @Volatile var loadErrorDescription: String? = null

    @Volatile var httpErrorCode: Int? = null

    @Volatile var httpErrorDescription: String? = null

    @Volatile var lastRequestedUrl: String? = null

    @Volatile var loadStarted: Boolean = false

    private val destroyed = AtomicBoolean(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val url = intent.getStringExtra(EXTRA_URL)
        if (url.isNullOrBlank()) return
        lastRequestedUrl = url
        val created = WebView(this)
        // Only rendering/test-readability settings: no gate, no session, no lease, no mitigation.
        created.settings.javaScriptEnabled = true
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

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?,
            ) {
                if (request == null || request.isForMainFrame) {
                    httpErrorCode = errorResponse?.statusCode
                    httpErrorDescription = errorResponse?.reasonPhrase
                }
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
        if (destroyed.get()) {
            runCatching { created.destroy() }
            return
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
        httpErrorCode = null
        httpErrorDescription = null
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

    fun close() {
        if (!destroyed.compareAndSet(false, true)) return
        val created = webView
        webView = null
        if (created != null) {
            runCatching { created.stopLoading() }
            runCatching { (created.parent as? android.view.ViewGroup)?.removeView(created) }
            runCatching { created.destroy() }
        }
    }

    override fun onDestroy() {
        close()
        super.onDestroy()
    }
}
