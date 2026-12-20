// SPDX-License-Identifier: Apache-2.0
// KUN -->
// Source-level guards for the in-app VPN WebView follow-up mitigation: tunnel-required WebViews
// get a document-start script that shadows RTCPeerConnection/webkitRTCPeerConnection/
// RTCDataChannel/WebTransport on globalThis, while direct-route WebViews are untouched and normal
// page JavaScript/media APIs are not disabled. These pin wiring and ordering, not runtime WebView
// behaviour (device validation owns that).
// KUN <--
package komikun.vpn

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.fail
import java.io.File

class VpnWebRtcMitigationTest {

    // Paths are relative to the app module's working directory.
    private fun app(path: String): String = File("src/main/java/$path").readText()

    private fun coreCommon(path: String): String =
        File("../core/common/src/main/kotlin/$path").readText()

    private fun coreVpn(path: String): String =
        File("../core/vpn/src/main/java/$path").readText()

    private fun mitigationSource(): String =
        coreCommon("komikun/webview/KunWebViewDocumentMitigation.kt")

    private fun mitigationScript(): String {
        val source = mitigationSource()
        val startMarker = "KUN_VPN_WEBRTC_MITIGATION_JS: String = \"\"\""
        val start = source.indexOf(startMarker)
        check(start >= 0) { "missing KUN_VPN_WEBRTC_MITIGATION_JS script constant" }
        val bodyStart = start + startMarker.length
        val end = source.indexOf("\"\"\".trimIndent()", bodyStart)
        check(end > bodyStart) { "unterminated KUN_VPN_WEBRTC_MITIGATION_JS script constant" }
        return source.substring(bodyStart, end).also {
            check(it.isNotBlank()) { "KUN_VPN_WEBRTC_MITIGATION_JS script is blank" }
        }
    }

    @Test
    fun `the document start script shadows every WebRTC and WebTransport entry point without touching media APIs`() {
        val script = mitigationScript()

        // Each target is named literally so the script covers legacy and modern entry points.
        for (name in listOf(
            "RTCPeerConnection",
            "webkitRTCPeerConnection",
            "RTCDataChannel",
            "WebTransport",
        )) {
            script shouldContainSource "\"$name\""
        }

        // Every binding becomes undefined, non-writable and non-configurable.
        script shouldContainSource """Object\.defineProperty\(\s*root,\s*name,\s*\{"""
        script shouldContainSource """\bvalue:\s*undefined\b"""
        script shouldContainSource """\bwritable:\s*false\b"""
        script shouldContainSource """\bconfigurable:\s*false\b"""

        // Individual try/catch per target with a delete fallback.
        script shouldContainSource """for\s*\([^)]*names\.length[^)]*\)\s*\{[\s\S]*?try\s*\{[\s\S]*?Object\.defineProperty"""
        script shouldContainSource """catch\s*\([^)]*\)\s*\{[\s\S]*?delete\s+root\[name\]"""
        script shouldContainSource """catch\s*\([^)]*\)\s*\{[\s\S]*?delete\s+root\[name\][\s\S]*?catch\s*\([^)]*\)"""
        // Uses globalThis (with a safe fallback root) and never an external script.
        script shouldContainSource """typeof\s+globalThis"""
        script shouldNotContainSource """https?://|import\s+"""

        // Normal media and networking APIs must not be disabled by this mitigation.
        script shouldNotContainSource """MediaStream|getUserMedia|mediaDevices|RTCRtpSender|RTCRtpReceiver"""
        script shouldNotContainSource """\bfetch\b|XMLHttpRequest|\bWebSocket\b|ServiceWorker|document\.cookie|sendBeacon"""
    }

    @Test
    fun `the helper is feature guarded, uses the wildcard origin rule and skips direct or unsupported WebViews`() {
        val source = mitigationSource()
        source shouldContainSource
            """fun\s+WebView\.applyVpnWebRtcMitigation\(tunnelRequired:\s*Boolean\):\s*Boolean"""
        // Direct-route sessions are not touched.
        source shouldContainSource """if\s*\(!tunnelRequired\)\s*return\s+false"""
        // Guarded by the exact feature and called through WebViewCompat with a wildcard origin.
        source shouldContainSource
            """WebViewFeature\.isFeatureSupported\(WebViewFeature\.DOCUMENT_START_SCRIPT\)"""
        source shouldContainSource
            """WebViewCompat\.addDocumentStartJavaScript\(this,\s*KUN_VPN_WEBRTC_MITIGATION_JS,\s*setOf\("\*"\)\)"""
        // Unsupported/registration failure returns false instead of crashing the page load.
        source shouldContainSource """catch\s*\([^)]*\)\s*\{[\s\S]{0,80}false"""
        // No logs, no secret content, no concrete-origin allow list.
        source shouldNotContainSource """\b(Log\.|logcat\(|xLogE\(|xLog\(|println\()"""
        source shouldContainSource """setOf\("\*"\)"""
        source shouldNotContainSource """setOf\("https?://"""

        val guardAt = source.indexOf("if (!tunnelRequired) return false")
        val featureAt = source.indexOf("WebViewFeature.DOCUMENT_START_SCRIPT", guardAt)
        val addAt = source.indexOf("WebViewCompat.addDocumentStartJavaScript", featureAt)
        check(guardAt >= 0 && featureAt > guardAt && addAt > featureAt) {
            "the helper must check tunnelRequired, then the feature, before adding the script"
        }
    }

    @Test
    fun `every tunneled app WebView applies the mitigation from its session proxy flag before loading`() {
        val content = app("eu/kanade/presentation/webview/WebViewScreenContent.kt")
        content shouldContainSource """import\s+komikun\.webview\.applyVpnWebRtcMitigation"""
        content shouldContainSource """webViewSession\?\.usesProxy\s*==\s*true"""
        content shouldContainSource """webView\.applyVpnWebRtcMitigation\(vpnMitigationRequired\)"""
        content shouldNotContainSource """applyVpnWebRtcMitigation\((true|false)\)"""
        val contentMitigationAt = content.indexOf("webView.applyVpnWebRtcMitigation(")
        // The injection must precede the popup transport wiring (which can start a load) and
        // the WebView factory's return to Accompanist (which loads the initial URL).
        val popupAt = content.indexOf("initializePopup(webView, it)")
        check(contentMitigationAt >= 0 && popupAt > contentMitigationAt) {
            "WebViewScreenContent must apply the mitigation before initializePopup"
        }
        check(contentMitigationAt < content.indexOf("currentWindow.webView = webView")) {
            "WebViewScreenContent must apply the mitigation immediately after creating the WebView"
        }

        val eh = app("eu/kanade/presentation/webview/EhLoginWebViewScreen.kt")
        eh shouldContainSource """import\s+komikun\.webview\.applyVpnWebRtcMitigation"""
        eh shouldContainSource """webView\.applyVpnWebRtcMitigation\(session\.usesProxy\)"""
        eh shouldNotContainSource """applyVpnWebRtcMitigation\((true|false)\)"""
        val ehOnCreatedAt = eh.indexOf("onCreated = { webView ->")
        val ehMitigationAt = eh.indexOf("webView.applyVpnWebRtcMitigation(session.usesProxy)")
        val ehSettingsAt = eh.indexOf("webView.setDefaultSettings()")
        check(ehOnCreatedAt >= 0 && ehMitigationAt > ehOnCreatedAt && ehMitigationAt < ehSettingsAt) {
            "EhLoginWebViewScreen must apply the mitigation at the start of onCreated before loading"
        }

        val discord = app("eu/kanade/tachiyomi/ui/setting/connections/DiscordLoginScreen.kt")
        discord shouldContainSource """import\s+komikun\.webview\.applyVpnWebRtcMitigation"""
        discord shouldContainSource """webView\.applyVpnWebRtcMitigation\(session\.usesProxy\)"""
        discord shouldNotContainSource """applyVpnWebRtcMitigation\((true|false)\)"""
        val discordOnCreatedAt = discord.indexOf("onCreated = { webView ->")
        val discordMitigationAt = discord.indexOf("webView.applyVpnWebRtcMitigation(session.usesProxy)")
        val discordSettingsAt = discord.indexOf("webView.setDefaultSettings()")
        check(
            discordOnCreatedAt >= 0 &&
                discordMitigationAt > discordOnCreatedAt &&
                discordMitigationAt < discordSettingsAt,
        ) {
            "DiscordLoginScreen must apply the mitigation at the start of onCreated before loading"
        }
    }

    @Test
    fun `the hidden cloudflare WebView applies the mitigation only for a proxy session and before loading`() {
        val cf = coreCommon("eu/kanade/tachiyomi/network/interceptor/CloudflareInterceptor.kt")
        cf shouldContainSource """import\s+komikun\.webview\.applyVpnWebRtcMitigation"""
        cf shouldContainSource """wv\.applyVpnWebRtcMitigation\(routeSession\.usesProxy\)"""
        cf shouldNotContainSource """applyVpnWebRtcMitigation\((true|false)\)"""

        val acquireAt = cf.indexOf("acquireWebViewRouteSession(originalRequest)")
        val createAt = cf.indexOf("val wv = createWebView(originalRequest)")
        val mitigateAt = cf.indexOf("wv.applyVpnWebRtcMitigation(routeSession.usesProxy)")
        val loadAt = cf.indexOf("wv.loadUrl(challengeUrl, headers)")
        check(
            acquireAt >= 0 &&
                createAt > acquireAt &&
                mitigateAt > createAt &&
                loadAt > mitigateAt,
        ) {
            "CloudflareInterceptor must acquire the session, create the WebView, apply the " +
                "mitigation from routeSession.usesProxy, and only then load the challenge URL"
        }
    }

    @Test
    fun `the proxy override keeps no implicit bypass and JavaScript stays enabled`() {
        val driver = coreVpn("komikun/vpn/android/AndroidWebViewProxyDriver.kt")
        driver shouldContainSource """\.removeImplicitRules\(\)"""
        driver shouldNotContainSource """\.addDirect\(\)"""

        val webViewUtil = coreCommon("eu/kanade/tachiyomi/util/system/WebViewUtil.kt")
        webViewUtil shouldContainSource """javaScriptEnabled\s*=\s*true"""
        for (path in listOf(
            "komikun/vpn/ui/SettingsVpnScreen.kt",
            "komikun/vpn/webview/VpnWebViewGate.kt",
            "eu/kanade/presentation/webview/WebViewScreenContent.kt",
            "eu/kanade/presentation/webview/EhLoginWebViewScreen.kt",
            "eu/kanade/tachiyomi/ui/setting/connections/DiscordLoginScreen.kt",
        )) {
            app(path) shouldNotContainSource """javaScriptEnabled\s*=\s*false"""
        }
        coreCommon("eu/kanade/tachiyomi/network/interceptor/CloudflareInterceptor.kt") shouldNotContainSource
            """javaScriptEnabled\s*=\s*false"""
        mitigationSource() shouldNotContainSource """javaScriptEnabled"""
    }

    private infix fun String.shouldContainSource(pattern: String) {
        if (!Regex(pattern).containsMatchIn(this)) {
            fail("expected the source to contain /$pattern/")
        }
    }

    private infix fun String.shouldNotContainSource(pattern: String) {
        if (!Regex(pattern).containsMatchIn(this)) return
        fail("expected the source not to match /$pattern/")
    }
}
