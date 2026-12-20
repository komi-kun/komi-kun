package eu.kanade.tachiyomi.network.interceptor

import android.content.Context
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import eu.kanade.tachiyomi.network.AndroidCookieJar
import eu.kanade.tachiyomi.util.system.isOutdated
import eu.kanade.tachiyomi.util.system.toWebViewHeaders
import eu.kanade.tachiyomi.util.system.toast
import komikun.network.KunNetworkRouting
import komikun.network.KunRequestRouteTag
import komikun.webview.applyVpnWebRtcMitigation
import kotlinx.coroutines.CoroutineScope
import logcat.LogPriority
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

class CloudflareInterceptor(
    private val context: Context,
    private val cookieManager: AndroidCookieJar,
    scope: CoroutineScope,
    defaultUserAgentProvider: () -> String,
) : WebViewInterceptor(context, scope, defaultUserAgentProvider) {

    private val executor = ContextCompat.getMainExecutor(context)

    // Requests to a host share its lock while a challenge is solved under it alone, so concurrent requests wait for
    // one WebView instead of each opening their own
    private val hostLocks = ConcurrentHashMap<String, ReentrantReadWriteLock>()

    // KMK -->
    // How many times a challenge was solved, or failed, for each host. Only changed under the host's write lock.
    private val solveAttempts = ConcurrentHashMap<String, Int>()
    // KMK <--

    private val listenerScript = """
        addEventListener("message", ({data}) => {
            if (data?.source === "cloudflare-challenge") {
                mihon?.postMessage(data.event);
            }
        })
    """.trimIndent()

    override fun shouldIntercept(response: Response): Boolean {
        // Check if Cloudflare anti-bot is on
        // Checking the cf-mitigated header is the official way to detect a Cloudflare challenge:
        // https://developers.cloudflare.com/cloudflare-challenges/challenge-types/challenge-pages/detect-response/
        return response.header("cf-mitigated") == "challenge" && response.header("Server") in SERVER_CHECK
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val lock = hostLocks.computeIfAbsent(request.url.host) { ReentrantReadWriteLock() }

        // KMK -->
        val host = request.url.host
        val (response, clearance, attempt) = lock.read {
            val response = chain.proceed(request)
            if (!shouldIntercept(response)) return response
            Triple(response, clearance(request.url), solveAttempts[host])
        }
        // KMK <--

        // write releases the read hold of a request made from within another to the same host, like an extension
        // refreshing a token, which would otherwise wait on itself
        lock.write {
            // Another request may have solved the challenge while this one waited
            if (isCleared(request.url, clearance)) {
                response.close()
            } else {
                // KMK -->
                // Another request tried to solve it while this one waited and failed, so opening another WebView for
                // the same challenge would only fail again after keeping every request to the host waiting
                if (solveAttempts[host] != attempt) {
                    response.close()
                    throw IOException(context.stringResource(MR.strings.information_cloudflare_bypass_failure))
                }
                // KMK <--
                if (!prepareWebView()) return response
                // KMK -->
                try {
                    solve(request, response, clearance)
                } finally {
                    solveAttempts.merge(host, 1, Int::plus)
                }
                // KMK <--
            }
        }

        return chain.proceed(request)
    }

    override fun intercept(chain: Interceptor.Chain, request: Request, response: Response): Response {
        solve(request, response, clearance(request.url))
        return chain.proceed(request)
    }

    private fun clearance(url: HttpUrl): String? {
        return cookieManager.get(url).firstOrNull { it.name == "cf_clearance" }?.value
    }

    private fun isCleared(url: HttpUrl, previousClearance: String?): Boolean {
        val clearance = clearance(url)
        return !clearance.isNullOrBlank() && clearance != previousClearance
    }

    private fun solve(request: Request, response: Response, clearance: String?) {
        try {
            response.close()
            cookieManager.remove(request.url, COOKIE_NAMES, 0)
            resolveWithWebView(request, clearance)
        }
        // Because OkHttp's enqueue only handles IOExceptions, wrap the exception so that
        // we don't crash the entire app
        catch (e: CloudflareBypassException) {
            throw IOException(context.stringResource(MR.strings.information_cloudflare_bypass_failure), e)
        } catch (e: Exception) {
            throw IOException(e)
        }
    }

    private fun resolveWithWebView(originalRequest: Request, originalClearance: String?) {
        // KUN -->
        // The hidden Cloudflare challenge WebView must not bypass the fail-closed WebView route
        // while the in-app VPN is armed: acquire the request's WebView session (source/app route)
        // BEFORE creating any WebView. A FAIL route, a busy direct/tunneled WebView conflict, an
        // unsupported WebView engine or a missing endpoint throws here and the request fails —
        // it never falls back to a direct WebView load. The session stays held until the hidden
        // WebView is destroyed below (and is closed on timeout/cancel/exception paths too).
        val routeSession = try {
            acquireWebViewRouteSession(originalRequest)
        } catch (e: Exception) {
            throw IOException(e)
        }
        val routeSessionClosed = AtomicBoolean(false)
        fun closeRouteSessionOnce() {
            if (routeSessionClosed.compareAndSet(false, true)) {
                runCatching { routeSession.close() }
            }
        }
        // The mitigation is resolved from the request's route tag (source override when known,
        // else the global setting) and only applies when the acquired session uses the proxy.
        val vpnMitigationRequired = routeSession.usesProxy &&
            KunNetworkRouting.isWebRtcMitigationEnabled(
                originalRequest.tag(KunRequestRouteTag::class.java)?.sourceId,
            )
        // KUN <--

        // We need to lock this thread until the WebView finds the challenge solution url, because
        // OkHttp doesn't support asynchronous interceptors.
        val latch = CountDownLatch(1)

        var webview: WebView? = null
        var listenerScriptHandler: ScriptHandler? = null
        val useIsolatedWorld = WebViewFeature.isFeatureSupported(WebViewFeature.JS_INJECTION_IN_FRAME_AND_WORLD)

        var challengeFound = false
        var cloudflareBypassed = false
        var challengeFailed = false
        var isRenderProcessGone = false

        val origRequestUrl = originalRequest.url.toString()
        // A WebView can only load a page with GET, and loading the url of another method usually reaches an
        // endpoint that answers GET without a challenge to solve. The clearance covers the whole site, so it's
        // earned on the site's root page instead.
        val challengeUrl = if (originalRequest.method == "GET") {
            origRequestUrl
        } else {
            originalRequest.url.newBuilder().encodedPath("/").query(null).fragment(null).build().toString()
        }
        val headers = originalRequest.headers.toWebViewHeaders()

        // KUN -->
        var teardownPosted = false
        try {
            // KUN <--
            executor.execute {
                // KUN -->
                try {
                    // KUN <--
                    val wv = createWebView(originalRequest)
                    webview = wv
                    // KUN -->
                    // In-app VPN follow-up: install the WebRTC/WebTransport document-start
                    // mitigation before the hidden challenge WebView loads anything, only when
                    // the acquired session routes through the proxy and the resolved mitigation
                    // setting is enabled (direct stays untouched; proxying continues when off).
                    wv.applyVpnWebRtcMitigation(vpnMitigationRequired)
                    // KUN <--

                    fun onChallengeEvent(event: String) {
                        when (event) {
                            // The challenge cannot be solved non-interactively, abort.
                            "interactiveBegin" -> latch.countDown()
                            "fail" -> {
                                challengeFailed = true
                                latch.countDown()
                            }
                        }
                    }

                    if (useIsolatedWorld) {
                        // An isolated world keeps the bridge out of the page's reach
                        val world = WebViewCompat.getExecutionWorld(wv, "mihon")
                        val origins = setOf(originalRequest.url.origin())
                        WebViewCompat.addWebMessageListener(wv, "mihon", origins, world) { _, message, _, isMainFrame, _ ->
                            if (isMainFrame) message.data?.let(::onChallengeEvent)
                        }
                        listenerScriptHandler = WebViewCompat.addJavaScriptOnEvent(
                            wv,
                            listenerScript,
                            WebViewCompat.INJECTION_EVENT_DOCUMENT_START,
                            origins,
                            world,
                        )
                    } else {
                        wv.addJavascriptInterface(
                            object {
                                @Suppress("unused")
                                @JavascriptInterface
                                fun postMessage(event: String) {
                                    // KMK -->
                                    // WebView calls this on its JavaBridge thread: handle the event on the main thread, as
                                    // the isolated-world listener does, so onPageFinished sees what it sets
                                    executor.execute { onChallengeEvent(event) }
                                    // KMK <--
                                }
                            },
                            "mihon",
                        )
                    }

                    wv.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, url: String) {
                            if (!challengeFailed && isCleared(originalRequest.url, originalClearance)) {
                                cloudflareBypassed = true
                                latch.countDown()
                            }

                            if (url == challengeUrl) {
                                if (!challengeFound) {
                                    // The first request didn't return the challenge, abort.
                                    latch.countDown()
                                } else if (!useIsolatedWorld) {
                                    view.evaluateJavascript(listenerScript, null)
                                }
                            }
                        }

                        override fun onReceivedHttpError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            errorResponse: WebResourceResponse?,
                        ) {
                            if (request?.isForMainFrame == true) {
                                if (errorResponse?.responseHeaders["cf-mitigated"] == "challenge") {
                                    // Found the Cloudflare challenge page.
                                    challengeFound = true
                                } else {
                                    // Unlock thread, the challenge wasn't found.
                                    latch.countDown()
                                }
                            }
                        }

                        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                            // Not handling it kills the app, failing the bypass is enough
                            logcat(LogPriority.ERROR) {
                                "WebView renderer gone during Cloudflare bypass: crashed=${detail.didCrash()}, " +
                                    "priority=${detail.rendererPriorityAtExit()}, url=$origRequestUrl"
                            }
                            isRenderProcessGone = true
                            latch.countDown()
                            return true
                        }
                    }

                    wv.loadUrl(challengeUrl, headers)
                    // KUN -->
                } catch (t: Throwable) {
                    // Setup/load failed before the latch could count down: release the waiter, stop and
                    // destroy any half-created WebView, and close the WebView session so it never leaks.
                    logcat(LogPriority.ERROR, t) { "Cloudflare challenge WebView setup failed" }
                    latch.countDown()
                    val created = webview
                    webview = null
                    if (created != null) {
                        runCatching { created.stopLoading() }
                        runCatching { created.destroy() }
                    }
                    closeRouteSessionOnce()
                }
                // KUN <--
            }

            latch.awaitFor30Seconds()

            executor.execute {
                // KUN -->
                try {
                    // KUN <--
                    // Only destroy can be called on a WebView whose renderer is gone
                    if (!cloudflareBypassed && !isRenderProcessGone && webview?.isOutdated() == true) {
                        // Prompt user to update WebView if it seems too outdated
                        context.toast(MR.strings.information_webview_outdated, Toast.LENGTH_LONG)
                    }

                    webview?.run {
                        if (!isRenderProcessGone) {
                            if (useIsolatedWorld) {
                                WebViewCompat.removeWebMessageListener(
                                    this,
                                    WebViewCompat.getExecutionWorld(this, "mihon"),
                                    "mihon",
                                )
                            } else {
                                removeJavascriptInterface("mihon")
                            }
                            listenerScriptHandler?.remove()
                            stopLoading()
                        }
                        destroy()
                    }
                    // KUN -->
                } finally {
                    // Close only after the hidden WebView is destroyed, so the process-wide proxy
                    // override stays applied for the whole challenge load.
                    closeRouteSessionOnce()
                }
                // KUN <--
            }
            // KUN -->
            teardownPosted = true
            // KUN <--

            // Throw exception if we failed to bypass Cloudflare
            if (!cloudflareBypassed) {
                // A clearance from a failed challenge would only be rejected again
                cookieManager.remove(originalRequest.url, COOKIE_NAMES, 0)
                throw CloudflareBypassException()
            }
            // KUN -->
        } catch (t: Throwable) {
            if (!teardownPosted) {
                // No teardown task will close the session: queue a cleanup on the same main
                // executor (ordered after any WebView-creation task) that destroys whatever
                // WebView exists and closes the session; if the executor is unusable, close now.
                val posted = runCatching {
                    executor.execute {
                        val created = webview
                        webview = null
                        if (created != null) {
                            runCatching { created.stopLoading() }
                            runCatching { created.destroy() }
                        }
                        closeRouteSessionOnce()
                    }
                }.isSuccess
                if (!posted) closeRouteSessionOnce()
            }
            throw t
        }
        // KUN <--
    }
}

// An origin rule without a port only matches the scheme's default one
private fun HttpUrl.origin(): String {
    return if (port == HttpUrl.defaultPort(scheme)) "$scheme://$host" else "$scheme://$host:$port"
}

private val SERVER_CHECK = arrayOf("cloudflare-nginx", "cloudflare")
private val COOKIE_NAMES = listOf("cf_clearance")

private class CloudflareBypassException : Exception()
