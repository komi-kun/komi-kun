// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.e2e

import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Bundle
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import eu.kanade.tachiyomi.util.system.setDefaultSettings
import komikun.network.KunWebViewSession
import komikun.vpn.VpnController
import komikun.vpn.webview.VpnWebViewBlockedPane
import komikun.vpn.webview.VpnWebViewGate
import komikun.vpn.webview.VpnWebViewLoadingPane
import komikun.vpn.webview.rememberVpnWebRtcMitigationEnabled
import komikun.vpn.webview.rememberVpnWebViewGate
import komikun.webview.applyVpnWebRtcMitigation
import mihon.app.di.appGraph
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Debug-only, non-exported WebView host used by the `komikun.vpn.e2e` instrumentation suite to
 * exercise a real WebView through the production in-app VPN seam without driving the full app UI.
 *
 * Since the E2E harness review it hosts the PRODUCTION Compose gate
 * (`rememberVpnWebViewGate` / `VpnWebViewGate`) and the production mitigation setting
 * (`rememberVpnWebRtcMitigationEnabled`) inside a `ComponentActivity`:
 *  - the session is acquired off-main by the production gate before any WebView exists;
 *  - loading and blocked states render the production `VpnWebViewLoadingPane` /
 *    `VpnWebViewBlockedPane` (including the production Retry action);
 *  - a WebView is created only while the gate holds a valid session, and the production
 *    `applyVpnWebRtcMitigation(session.usesProxy && mitigationSetting)` runs before the first
 *    load (mirroring `WebViewScreenContent`'s factory);
 *  - navigation is swallowed when the held session is invalid.
 *
 * It still exposes volatile state/methods to the same-process instrumentation tests (page
 * completion markers, JS evaluation, teardown). It contains no production hook and lives only in
 * the debug variant.
 */
class VpnE2eWebViewActivity : ComponentActivity() {

    companion object {
        const val EXTRA_URL = "url"
        const val EXTRA_SOURCE_ID = "sourceId"
    }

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

    private val destroyed = AtomicBoolean(false)

    private val currentGate = AtomicReference<VpnWebViewGate?>(null)

    private var controllerRef: VpnController? = null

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
        controllerRef = applicationContext.appGraph.vpnController
        val activitySourceId = sourceId
        setContent {
            MaterialTheme {
                VpnE2eGateHost(activitySourceId, url)
            }
        }
    }

    @Composable
    private fun VpnE2eGateHost(activitySourceId: Long?, url: String) {
        // THE production gate: acquires off-main, watches session validity/route changes,
        // handles background release and exposes Loading/Allowed/Blocked + Retry.
        val gate = rememberVpnWebViewGate(activitySourceId)
        // THE production mitigation setting (global + per-source tri-state, live-observable).
        val mitigationSetting = rememberVpnWebRtcMitigationEnabled(activitySourceId)
        val currentUrl = rememberUpdatedState(url)

        SideEffect {
            currentGate.set(gate)
            recordGateState(gate)
        }

        val session = gate.session
        when {
            gate.isLoading -> VpnWebViewLoadingPane(modifier = Modifier.fillMaxSize())
            session == null -> VpnWebViewBlockedPane(
                failureCode = gate.failureCode,
                onRetry = gate::retry,
                modifier = Modifier.fillMaxSize(),
            )
            else -> key(session) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { context ->
                        createWebView(context, session, mitigationSetting, currentUrl.value)
                    },
                    update = { /* the WebView is driven imperatively by loadUrlAndReset/evaluateJs */ },
                )
            }
        }
    }

    private fun recordGateState(gate: VpnWebViewGate) {
        val held = gate.session
        if (held != null) {
            // A new session (retry/re-acquire) invalidates the previous ready signal; the
            // AndroidView factory's createWebView() marks acquireSucceeded only after webView and
            // mitigationApplied are assigned. The factory can run before this SideEffect (it sets
            // `session` there too), so only clear the flag when the session actually changed.
            if (session !== held) {
                acquireSucceeded = false
            }
            acquireFailureCode = null
            acquireFailureMessage = null
            sessionUsesProxy = held.usesProxy
            sessionValidAtAcquire = held.isValid
            session = held
        } else {
            acquireSucceeded = false
            session = null
            if (gate.isLoading) {
                acquireFailureCode = null
                acquireFailureMessage = null
            } else {
                // The production gate's blocked state carries the typed route/acquire failure
                // code when there is one (e.g. USER_DISCONNECTED); a generic blocked state is
                // reported as BLOCKED so the instrumentation waiters can observe termination.
                acquireFailureCode = gate.failureCode ?: "BLOCKED"
                acquireFailureMessage = gate.failureCode
            }
        }
    }

    private fun createWebView(
        context: android.content.Context,
        session: KunWebViewSession,
        mitigationSetting: Boolean,
        url: String,
    ): WebView {
        // Mirrors WebViewScreenContent/VpnWebViewGate: mitigation is installed before the first
        // loadUrl, only when the session actually proxy-routes and the resolved setting is on.
        val tunnelRequired = session.usesProxy && mitigationSetting
        val created = WebView(context)
        created.setDefaultSettings()
        val applied = created.applyVpnWebRtcMitigation(tunnelRequired)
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
        if (destroyed.get()) {
            runCatching { created.destroy() }
            return created
        }
        // Publish the session + WebView readiness fields before acquireSucceeded so waiters that
        // observe acquireSucceeded=true can rely on webView/mitigationApplied/session metadata.
        this.session = session
        sessionUsesProxy = session.usesProxy
        sessionValidAtAcquire = session.isValid
        acquireFailureCode = null
        acquireFailureMessage = null
        mitigationApplied = applied
        webView = created
        lastRequestedUrl = url
        acquireSucceeded = true
        if (session.isValid) {
            created.loadUrl(url)
        }
        return created
    }

    /** Retries a blocked production gate (the blocked pane's Retry action). Main thread only. */
    fun retryGate() {
        currentGate.get()?.retry()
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

    /**
     * Rejects further loads and destroys the WebView; the production gate's composition
     * disposal closes the held session (closing it here as well is idempotent).
     */
    fun closeSession() {
        if (!destroyed.compareAndSet(false, true)) {
            session?.let { runCatching { it.close() } }
            session = null
            return
        }
        val held = session
        session = null
        sessionUsesProxy = false
        acquireSucceeded = false
        runCatching { held?.close() }
        val created = webView
        webView = null
        if (created != null) {
            runCatching { created.stopLoading() }
            runCatching { (created.parent as? android.view.ViewGroup)?.removeView(created) }
            runCatching { created.destroy() }
        }
        currentGate.set(null)
    }

    override fun onDestroy() {
        closeSession()
        super.onDestroy()
    }
}
