package eu.kanade.tachiyomi.network.interceptor

import android.content.Context
import android.os.Build
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.Toast
import eu.kanade.tachiyomi.util.system.DeviceUtil
import eu.kanade.tachiyomi.util.system.WebViewUtil
import eu.kanade.tachiyomi.util.system.setDefaultSettings
import eu.kanade.tachiyomi.util.system.setUserAgent
import eu.kanade.tachiyomi.util.system.toast
import komikun.network.KunNetworkRouting
import komikun.network.KunRequestRouteTag
import komikun.network.KunRouteAction
import komikun.network.KunRouteException
import komikun.network.KunWebViewSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import tachiyomi.i18n.MR
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

abstract class WebViewInterceptor(
    private val context: Context,
    private val scope: CoroutineScope,
    private val defaultUserAgentProvider: () -> String,
) : Interceptor {

    /**
     * When this is called, it initializes the WebView if it wasn't already. We use this to avoid
     * blocking the main thread too much. If used too often we could consider moving it to the
     * Application class.
     */
    private val initWebView by lazy {
        // Crashes on some devices. We skip this in some cases since the only impact is slower
        // WebView init in those rare cases.
        // See https://bugs.chromium.org/p/chromium/issues/detail?id=1279562
        if (DeviceUtil.isMiui || (Build.VERSION.SDK_INT == Build.VERSION_CODES.S && DeviceUtil.isSamsung)) {
            return@lazy
        }

        try {
            WebSettings.getDefaultUserAgent(context)
        } catch (_: Exception) {
            // Avoid some crashes like when Chrome/WebView is being updated.
        }
    }

    abstract fun shouldIntercept(response: Response): Boolean

    abstract fun intercept(chain: Interceptor.Chain, request: Request, response: Response): Response

    @OptIn(DelicateCoroutinesApi::class)
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)
        if (!shouldIntercept(response)) {
            return response
        }

        if (!prepareWebView()) return response

        return intercept(chain, request, response)
    }

    /**
     * Returns whether a WebView can be used, initializing it if so.
     */
    protected fun prepareWebView(): Boolean {
        if (!WebViewUtil.supportsWebView(context)) {
            scope.launch(Dispatchers.Main) {
                context.toast(MR.strings.information_webview_required, Toast.LENGTH_LONG)
            }
            return false
        }
        initWebView
        return true
    }

    fun CountDownLatch.awaitFor30Seconds() {
        await(30, TimeUnit.SECONDS)
    }

    // KUN -->
    /**
     * Acquires the in-app VPN WebView session for a hidden WebView created by an interceptor
     * (the Cloudflare challenge WebView). Reads the request's [KunRequestRouteTag] to learn the
     * originating source/app route: a FAIL tag fails closed before any WebView is created, and
     * [KunNetworkRouting.acquireWebViewSession] returns either a proxy-bound session (shared
     * process-wide HTTP relay override) or a direct session (the manager clears/refuses conflicts).
     *
     * Runs on the intercepting OkHttp thread (the session acquisition is suspend, bridged here
     * with [runBlocking]); it must never be called on the main thread. The caller must keep the
     * returned session open until the hidden WebView is destroyed.
     *
     * Opposite-route conflicts (a hidden challenge needing the proxy while a direct WebView is
     * open, or needing direct while a tunneled WebView is open) are not a silent route change:
     * the session manager waits a bounded time for a short-lived opposite session to close and
     * otherwise throws a typed `WEBVIEW_BUSY` [KunRouteException] (an IOException), which the
     * Cloudflare interceptor surfaces to the source request. An open opposite WebView makes the
     * hidden challenge fail closed rather than loading through the wrong route.
     */
    protected fun acquireWebViewRouteSession(request: Request): KunWebViewSession {
        val tag = request.tag(KunRequestRouteTag::class.java)
        if (tag?.action == KunRouteAction.FAIL) {
            throw KunRouteException("The hidden WebView route is blocked while the in-app VPN is armed")
        }
        return runBlocking { KunNetworkRouting.acquireWebViewSession(tag?.sourceId) }
    }
    // KUN <--

    fun createWebView(request: Request): WebView {
        return WebView(context).apply {
            setDefaultSettings()
            // Avoid sending empty User-Agent, Chromium WebView will reset to default if empty
            setUserAgent(request.header("User-Agent") ?: defaultUserAgentProvider())
        }
    }
}
