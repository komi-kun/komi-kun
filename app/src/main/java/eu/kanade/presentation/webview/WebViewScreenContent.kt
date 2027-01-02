package eu.kanade.presentation.webview

import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.os.Message
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.kevinnzou.web.AccompanistWebChromeClient
import com.kevinnzou.web.AccompanistWebViewClient
import com.kevinnzou.web.LoadingState
import com.kevinnzou.web.WebContent
import com.kevinnzou.web.WebView
import com.kevinnzou.web.WebViewNavigator
import com.kevinnzou.web.WebViewState
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.AppBarActions
import eu.kanade.presentation.components.WarningBanner
import eu.kanade.tachiyomi.network.WebViewProxy
import eu.kanade.tachiyomi.util.system.getHtml
import eu.kanade.tachiyomi.util.system.isDebugBuildType
import eu.kanade.tachiyomi.util.system.setDefaultSettings
import eu.kanade.tachiyomi.util.system.setUserAgent
import eu.kanade.tachiyomi.util.system.toast
import komikun.vpn.webview.VpnWebViewBlockedPane
import komikun.vpn.webview.VpnWebViewLoadingPane
import komikun.vpn.webview.rememberVpnWebRtcMitigationEnabled
import komikun.vpn.webview.rememberVpnWebViewGate
import komikun.webview.applyVpnWebRtcMitigation
import kotlinx.coroutines.launch
import logcat.LogPriority
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.automirroredrounded.ArrowBack
import mihon.icons.materialsymbols.automirroredrounded.ArrowForward
import mihon.icons.materialsymbols.rounded.Close
import mihon.icons.materialsymbols.rounded.TabClose
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource

class WebViewWindow(webContent: WebContent, val navigator: WebViewNavigator) {
    var state by mutableStateOf(WebViewState(webContent))
    var popupMessage: Message? = null
        private set
    var webView: WebView? = null

    constructor(popupMessage: Message, navigator: WebViewNavigator) : this(WebContent.NavigatorOnly, navigator) {
        this.popupMessage = popupMessage
    }
}

@Composable
fun WebViewScreenContent(
    onNavigateUp: () -> Unit,
    initialTitle: String?,
    url: String,
    defaultUserAgentProvider: () -> String,
    onShare: (String) -> Unit,
    onOpenInBrowser: (String) -> Unit,
    onClearCookies: (String) -> Unit,
    headers: Map<String, String> = emptyMap(),
    onUrlChange: (String) -> Unit = {},
    sourceId: Long? = null,
) {
    val coroutineScope = rememberCoroutineScope()

    // KUN -->
    // In-app VPN Option C: the WebView proxy session is acquired before any WebView is mounted;
    // null means loading or blocked (the WebView is removed and its retained instances stopped
    // and destroyed below).
    val vpnGate = rememberVpnWebViewGate(sourceId)
    val webViewSession = vpnGate.session
    val vpnAllowed = webViewSession != null
    // Follow-up mitigation: only a tunnel-required WebView gets the document-start script, and
    // only while the resolved (per-source override or global) WebRTC mitigation setting is on;
    // a direct-route WebView or a disabled setting is left untouched while proxying continues.
    val vpnMitigationSetting = rememberVpnWebRtcMitigationEnabled(sourceId)
    val vpnMitigationRequired = webViewSession?.usesProxy == true && vpnMitigationSetting
    // KUN <--

    val windowStack = remember {
        mutableStateListOf(
            WebViewWindow(
                WebContent.Url(url = url, additionalHttpHeaders = headers),
                WebViewNavigator(coroutineScope),
            ),
        )
    }

    val currentWindow = windowStack.last()
    val navigator = currentWindow.navigator

    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()

    var currentUrl by remember { mutableStateOf(url) }
    var showCloudflareHelp by remember { mutableStateOf(false) }
    var isActive by remember { mutableStateOf(true) }
    // KMK -->
    var isRendererGone by remember { mutableStateOf(false) }
    // KMK <--

    DisposableEffect(Unit) {
        onDispose { isActive = false }
    }

    val headersHost = remember { url.toUri().host }

    // KUN -->
    // The screen keeps WebViews in `windowStack` for popup windows and tab retention. When the
    // VPN gate leaves the allowed state, every retained WebView must stop loading AND be
    // destroyed (removing the composable alone only detaches the view), otherwise page JS/XHR
    // could keep using the dead/direct network. Destruction is idempotent across the composable
    // disposal and this sweep.
    val vpnAllowedNow = rememberUpdatedState(vpnAllowed)
    val destroyedWebViews = remember { java.util.IdentityHashMap<WebView, Boolean>() }
    fun destroyWebViewOnce(view: WebView) {
        if (destroyedWebViews.put(view, true) == null) {
            runCatching { view.stopLoading() }
            runCatching { view.destroy() }
        }
    }
    fun stopRetainedWebViews() {
        windowStack.forEach { window ->
            val webView = window.webView ?: return@forEach
            val lastUrl = window.state.lastLoadedUrl ?: currentUrl
            window.webView = null
            destroyWebViewOnce(webView)
            // Preserve the page target so a later retry reloads instead of showing a blank view.
            window.state.content = WebContent.Url(lastUrl, headers)
        }
    }
    LaunchedEffect(vpnAllowed) {
        if (!vpnAllowed) stopRetainedWebViews()
    }
    // KUN <--

    // KMK -->
    // A Cloudflare clearance only works from the address it was earned from, so the WebView has to use OkHttp's
    var isProxyReady by remember { mutableStateOf(false) }
    // KUN -->
    // Only acquire the upstream proxy for a direct VPN WebView session: a tunneled WebView already
    // uses the VPN's process-wide loopback HTTP relay (and cannot stack a second override), while
    // loading/blocked panes mount no WebView and need no wait.
    DisposableEffect(webViewSession) {
        val proxy = if (webViewSession?.usesProxy == false) {
            isProxyReady = false
            WebViewProxy.acquire { isProxyReady = true }
        } else {
            isProxyReady = true
            null
        }
        onDispose { proxy?.close() }
    }
    // KUN <--
    // KMK <--

    // KUN -->
    // Option C: the client is keyed to the held session and swallows navigation when it is
    // absent or no longer valid.
    val webClient = remember(webViewSession) {
        val session = webViewSession
        // KUN <--
        object : AccompanistWebViewClient() {
            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                url?.let {
                    currentUrl = it
                    onUrlChange(it)
                }
            }

            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                scope.launch {
                    val html = view.getHtml()
                    showCloudflareHelp = "window._cf_chl_opt" in html || "Ray ID is" in html
                }
            }

            override fun doUpdateVisitedHistory(
                view: WebView,
                url: String?,
                isReload: Boolean,
            ) {
                super.doUpdateVisitedHistory(view, url, isReload)
                url?.let {
                    currentUrl = it
                    onUrlChange(it)
                }
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?,
            ): Boolean {
                val url = request?.url?.toString() ?: return false

                // KUN -->
                // In-app VPN Option C: the session is single-use; once it is invalid (tunnel
                // retired, route changed, port rotated) or absent, no navigation may load — fail
                // closed by swallowing every request (the WebView is also unmounted).
                if (session == null || !session.isValid) return true
                // KUN <--

                // Ignore intents urls
                if (url.startsWith("intent://")) return true

                // Only send source headers to the source itself
                if (/* KMK --> */!request.url.host.equals(headersHost, ignoreCase = true)/* KMK <-- */) return false

                // Only open valid web urls
                if (url.startsWith("http") || url.startsWith("https")) {
                    if (url != view?.url) {
                        view?.loadUrl(url, headers)
                        return true
                    }
                }

                return false
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                // KMK -->
                // The WebView outlives the screen, and navigating up then would close the screen the user is on now
                if (!isActive) return true
                // KMK <--
                // KMK -->
                // The WebViews of popup windows stay alive with this client and share the renderer, so each one
                // reports its death; close the screen only once
                if (isRendererGone) return true
                isRendererGone = true
                // KMK <--
                // Not handling it kills the app along with the page
                logcat(LogPriority.ERROR) {
                    "WebView renderer gone: crashed=${detail.didCrash()}, " +
                        "priority=${detail.rendererPriorityAtExit()}, url=$currentUrl"
                }
                view.context.toast(MR.strings.information_webview_crashed, Toast.LENGTH_LONG)
                onNavigateUp()
                return true
            }
        }
    }

    val webChromeClient = remember {
        object : AccompanistWebChromeClient() {
            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message,
            ): Boolean {
                // if it wasn't initiated by a user gesture, we should ignore it like a normal browser would
                if (isUserGesture) {
                    windowStack.add(WebViewWindow(resultMsg, WebViewNavigator(coroutineScope)))
                    return true
                }
                return false
            }

            override fun onJsAlert(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
                if (!isActive) {
                    result.confirm()
                    return true
                }
                return super.onJsAlert(view, url, message, result)
            }

            override fun onJsConfirm(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
                if (!isActive) {
                    result.cancel()
                    return true
                }
                return super.onJsConfirm(view, url, message, result)
            }

            override fun onJsPrompt(
                view: WebView,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: JsPromptResult,
            ): Boolean {
                if (!isActive) {
                    result.cancel()
                    return true
                }
                return super.onJsPrompt(view, url, message, defaultValue, result)
            }
        }
    }

    fun initializePopup(webView: WebView, message: Message): WebView {
        val transport = message.obj as WebView.WebViewTransport
        transport.webView = webView
        message.sendToTarget()
        return webView
    }

    val popState = remember<() -> Unit> {
        {
            if (windowStack.size == 1) {
                onNavigateUp()
            } else {
                windowStack.removeAt(windowStack.lastIndex)
            }
        }
    }

    BackHandler(windowStack.size > 1, popState)

    Scaffold(
        topBar = {
            Box {
                Column {
                    AppBar(
                        title = currentWindow.state.pageTitle ?: initialTitle,
                        subtitle = currentUrl,
                        navigateUp = onNavigateUp,
                        navigationIcon = MaterialSymbols.Rounded.Close,
                        actions = {
                            AppBarActions(
                                listOf(
                                    AppBar.Action(
                                        title = stringResource(MR.strings.action_webview_back),
                                        icon = MaterialSymbols.AutoMirroredRounded.ArrowBack,
                                        onClick = {
                                            if (navigator.canGoBack) {
                                                navigator.navigateBack()
                                            }
                                        },
                                        enabled = navigator.canGoBack,
                                    ),
                                    AppBar.Action(
                                        title = stringResource(MR.strings.action_webview_forward),
                                        icon = MaterialSymbols.AutoMirroredRounded.ArrowForward,
                                        onClick = {
                                            if (navigator.canGoForward) {
                                                navigator.navigateForward()
                                            }
                                        },
                                        enabled = navigator.canGoForward,
                                    ),
                                    AppBar.OverflowAction(
                                        title = stringResource(MR.strings.action_webview_refresh),
                                        onClick = { navigator.reload() },
                                    ),
                                    AppBar.OverflowAction(
                                        title = stringResource(MR.strings.action_share),
                                        onClick = { onShare(currentUrl) },
                                    ),
                                    AppBar.OverflowAction(
                                        title = stringResource(MR.strings.action_open_in_browser),
                                        onClick = { onOpenInBrowser(currentUrl) },
                                    ),
                                    AppBar.OverflowAction(
                                        title = stringResource(MR.strings.pref_clear_cookies),
                                        onClick = { onClearCookies(currentUrl) },
                                    ),
                                ).toMutableList().apply {
                                    if (windowStack.size > 1) {
                                        add(
                                            0,
                                            AppBar.Action(
                                                title = stringResource(MR.strings.action_webview_close_tab),
                                                icon = MaterialSymbols.Rounded.TabClose,
                                                onClick = popState,
                                            ),
                                        )
                                    }
                                },
                            )
                        },
                    )

                    if (showCloudflareHelp) {
                        Surface(
                            modifier = Modifier.padding(8.dp),
                        ) {
                            WarningBanner(
                                textRes = MR.strings.information_cloudflare_help,
                                modifier = Modifier
                                    .clip(MaterialTheme.shapes.small)
                                    .clickable {
                                        uriHandler.openUri(
                                            "https://komikku-app.github.io/docs/guides/troubleshooting/#cloudflare",
                                        )
                                    },
                            )
                        }
                    }
                }
                when (val loadingState = currentWindow.state.loadingState) {
                    is LoadingState.Initializing -> LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.BottomCenter),
                    )
                    is LoadingState.Loading -> LinearProgressIndicator(
                        progress = { loadingState.progress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.BottomCenter),
                    )
                    else -> {}
                }
            }
        },
    ) { contentPadding ->
        // KMK -->
        // The first page has to load through the proxy too
        if (!isProxyReady) return@Scaffold
        // KMK <--

        // KUN -->
        // In-app VPN Option C: no WebView composable is created while the session is loading or
        // blocked; the retained WebViews were swept/destroyed above, and navigation is also
        // swallowed client-side when the session is invalid (fail closed).
        when {
            vpnGate.isLoading -> VpnWebViewLoadingPane(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(contentPadding),
            )
            webViewSession == null -> VpnWebViewBlockedPane(
                failureCode = vpnGate.failureCode,
                onRetry = vpnGate::retry,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(contentPadding),
            )
            else -> {
                // We need to key the WebView composable to the window object since simply updating the WebView composable will
                // not cause it to re-invoke the WebView factory and render the new current window's WebView. This lets us
                // completely reset the WebView composable when the current window switches.
                key(currentWindow) {
                    WebView(
                        state = currentWindow.state,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(contentPadding),
                        navigator = navigator,
                        onCreated = { webView ->
                            webView.setDefaultSettings()

                            // Debug mode (chrome://inspect/#devices)
                            if (isDebugBuildType &&
                                0 != webView.context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE
                            ) {
                                WebView.setWebContentsDebuggingEnabled(true)
                            }

                            // KMK -->
                            // toWebViewHeaders keeps the source's own casing, usually "User-Agent"
                            val userAgent = headers.entries.firstOrNull { it.key.equals("user-agent", ignoreCase = true) }?.value
                            webView.setUserAgent(userAgent ?: defaultUserAgentProvider())
                            // KMK <--
                        },
                        onDispose = { webView ->
                            // KUN -->
                            if (!vpnAllowedNow.value) {
                                val window = windowStack.find { it.webView == webView }
                                if (window != null) {
                                    val lastUrl = window.state.lastLoadedUrl ?: currentUrl
                                    window.webView = null
                                    destroyWebViewOnce(webView)
                                    window.state.content = WebContent.Url(lastUrl, headers)
                                } else {
                                    destroyWebViewOnce(webView)
                                }
                            } else {
                                val window = windowStack.find { it.webView == webView }
                                if (window == null) {
                                    // If we couldn't find any window on the stack that owns this WebView, it means that we can
                                    // safely dispose of it because the window containing it has been closed.
                                    webView.destroy()
                                } else {
                                    // The composable is being disposed but the WebView object is not.
                                    // When the WebView element is recomposed, we will want the WebView to resume from its state
                                    // before it was unmounted, we won't want it to reset back to its original target.
                                    window.state.content = WebContent.NavigatorOnly
                                }
                            }
                            // KUN <--
                        },
                        client = webClient,
                        chromeClient = webChromeClient,
                        factory = { context ->
                            currentWindow.webView
                                ?: WebView(context).also { webView ->
                                    // KUN -->
                                    // In-app VPN follow-up: install the WebRTC/WebTransport
                                    // document-start mitigation before the popup transport is
                                    // wired or any page can load.
                                    webView.applyVpnWebRtcMitigation(vpnMitigationRequired)
                                    // KUN <--
                                    currentWindow.webView = webView
                                    currentWindow.popupMessage?.let {
                                        initializePopup(webView, it)
                                    }
                                }
                        },
                    )
                }
            }
        }
        // KUN <--
    }
}
