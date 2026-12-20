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
        content shouldContainSource
            """import\s+komikun\.vpn\.webview\.rememberVpnWebRtcMitigationEnabled"""
        // Positive resolution wiring: the setting is remembered, the required flag is the
        // proxy-route test AND the setting (never negated or OR-bypassed).
        content shouldContainSource
            """val\s+vpnMitigationSetting\s*=\s*rememberVpnWebRtcMitigationEnabled\(sourceId\)"""
        content shouldContainSource
            """val\s+vpnMitigationRequired\s*=\s*webViewSession\?\.usesProxy\s*==\s*true\s*&&\s*vpnMitigationSetting"""
        content shouldNotContainSource """!\s*rememberVpnWebRtcMitigationEnabled"""
        content shouldNotContainSource """vpnMitigationSetting\s*=\s*!"""
        content shouldNotContainSource """vpnMitigationRequired\s*=[^\n]*\|\|"""
        content shouldContainSource """webView\.applyVpnWebRtcMitigation\(vpnMitigationRequired\)"""
        content shouldNotContainSource """applyVpnWebRtcMitigation\((true|false)\)"""
        content shouldNotContainSource """applyVpnWebRtcMitigation\([^)]*(\|\||!)"""
        content shouldNotContainSource """KunNetworkRouting"""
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
        eh shouldContainSource
            """import\s+komikun\.vpn\.webview\.rememberVpnWebRtcMitigationEnabled"""
        eh shouldContainSource
            """val\s+vpnMitigationSetting\s*=\s*rememberVpnWebRtcMitigationEnabled\(sourceId\s*=\s*null\)"""
        eh shouldContainSource """webView\.applyVpnWebRtcMitigation\(session\.usesProxy\s*&&\s*vpnMitigationSetting\)"""
        eh shouldNotContainSource """!\s*rememberVpnWebRtcMitigationEnabled"""
        eh shouldNotContainSource """vpnMitigationSetting\s*=\s*!"""
        eh shouldNotContainSource """applyVpnWebRtcMitigation\((true|false)\)"""
        eh shouldNotContainSource """applyVpnWebRtcMitigation\(session\.usesProxy\)"""
        eh shouldNotContainSource """applyVpnWebRtcMitigation\([^)]*(\|\||!)"""
        eh shouldNotContainSource """KunNetworkRouting"""
        val ehOnCreatedAt = eh.indexOf("onCreated = { webView ->")
        val ehMitigationAt = eh.indexOf("webView.applyVpnWebRtcMitigation(")
        val ehSettingsAt = eh.indexOf("webView.setDefaultSettings()")
        check(ehOnCreatedAt >= 0 && ehMitigationAt > ehOnCreatedAt && ehMitigationAt < ehSettingsAt) {
            "EhLoginWebViewScreen must apply the mitigation at the start of onCreated before loading"
        }

        val discord = app("eu/kanade/tachiyomi/ui/setting/connections/DiscordLoginScreen.kt")
        discord shouldContainSource """import\s+komikun\.webview\.applyVpnWebRtcMitigation"""
        discord shouldContainSource
            """import\s+komikun\.vpn\.webview\.rememberVpnWebRtcMitigationEnabled"""
        discord shouldContainSource
            """val\s+vpnMitigationSetting\s*=\s*rememberVpnWebRtcMitigationEnabled\(sourceId\s*=\s*null\)"""
        discord shouldContainSource
            """webView\.applyVpnWebRtcMitigation\(session\.usesProxy\s*&&\s*vpnMitigationSetting\)"""
        discord shouldNotContainSource """!\s*rememberVpnWebRtcMitigationEnabled"""
        discord shouldNotContainSource """vpnMitigationSetting\s*=\s*!"""
        discord shouldNotContainSource """applyVpnWebRtcMitigation\((true|false)\)"""
        discord shouldNotContainSource """applyVpnWebRtcMitigation\(session\.usesProxy\)"""
        discord shouldNotContainSource """applyVpnWebRtcMitigation\([^)]*(\|\||!)"""
        discord shouldNotContainSource """KunNetworkRouting"""
        val discordOnCreatedAt = discord.indexOf("onCreated = { webView ->")
        val discordMitigationAt = discord.indexOf("webView.applyVpnWebRtcMitigation(")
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
        cf shouldContainSource """originalRequest\.tag\(KunRequestRouteTag::class\.java\)\?\.sourceId"""
        cf shouldContainSource """KunNetworkRouting\.isWebRtcMitigationEnabled\("""
        // Positive resolution wiring: proxy session AND the resolved per-source/global setting,
        // with neither side negated and no OR bypass.
        cf shouldContainSource
            """val\s+vpnMitigationRequired\s*=\s*routeSession\.usesProxy\s*&&\s*KunNetworkRouting\.isWebRtcMitigationEnabled\(\s*originalRequest\.tag\(KunRequestRouteTag::class\.java\)\?\.sourceId,?\s*\)"""
        cf shouldNotContainSource """vpnMitigationRequired\s*=[^\n]*\|\|"""
        cf shouldNotContainSource """!\s*(?:routeSession\.usesProxy|KunNetworkRouting\.isWebRtcMitigationEnabled)"""
        cf shouldContainSource """wv\.applyVpnWebRtcMitigation\(vpnMitigationRequired\)"""
        cf shouldNotContainSource """applyVpnWebRtcMitigation\((true|false)\)"""
        cf shouldNotContainSource """wv\.applyVpnWebRtcMitigation\(routeSession\.usesProxy\)"""

        val acquireAt = cf.indexOf("acquireWebViewRouteSession(originalRequest)")
        val createAt = cf.indexOf("val wv = createWebView(originalRequest)")
        val mitigateAt = cf.indexOf("wv.applyVpnWebRtcMitigation(vpnMitigationRequired)")
        val loadAt = cf.indexOf("wv.loadUrl(challengeUrl, headers)")
        check(
            acquireAt >= 0 &&
                createAt > acquireAt &&
                mitigateAt > createAt &&
                loadAt > mitigateAt,
        ) {
            "CloudflareInterceptor must acquire the session, create the WebView, apply the " +
                "mitigation from routeSession.usesProxy and the resolved setting, and only then " +
                "load the challenge URL"
        }
    }

    @Test
    fun `the mitigation setting is resolved per source and defaults to the global setting`() {
        val gate = app("komikun/vpn/webview/VpnWebViewGate.kt")
        gate shouldContainSource
            """fun\s+rememberVpnWebRtcMitigationEnabled\(sourceId:\s*Long\?\):\s*Boolean"""
        gate shouldContainSource
            """return\s+controller\.isWebRtcMitigationEnabled\(sourceId\)"""
        gate shouldNotContainSource """!\s*controller\.isWebRtcMitigationEnabled"""
        gate shouldContainSource """context\.appGraph\.vpnController"""
        gate shouldNotContainSource """\be\.message\b"""

        val prefs = coreVpn("komikun/vpn/prefs/VpnPreferences.kt")
        prefs shouldContainSource """enum\s+class\s+SourceWebRtcMitigation"""
        prefs shouldContainSource """INHERIT"""
        prefs shouldContainSource """ENABLED"""
        prefs shouldContainSource """DISABLED"""
        prefs shouldContainSource
            """preferenceStore\.getBoolean\(KEY_WEBVIEW_WEBRTC_MITIGATION,\s*true\)"""
        prefs shouldContainSource
            """fun\s+isWebRtcMitigationEnabled\(\):\s*Boolean\s*=\s*webViewWebRtcMitigationRaw\.get\(\)"""
        prefs shouldNotContainSource """!\s*webViewWebRtcMitigationRaw\.get\(\)"""
        prefs shouldContainSource
            """fun\s+isWebRtcMitigationEnabled\(sourceId:\s*Long\?\):\s*Boolean\s*=\s*when\s*\("""
        // The resolver combines the source override with the global setting positively (both
        // directions) and INHERIT follows the global getter un-negated.
        prefs shouldContainSource """SourceWebRtcMitigation\.INHERIT\s*->\s*isWebRtcMitigationEnabled\(\)"""
        prefs shouldContainSource """SourceWebRtcMitigation\.ENABLED\s*->\s*true"""
        prefs shouldContainSource """SourceWebRtcMitigation\.DISABLED\s*->\s*false"""
        prefs shouldNotContainSource """!\s*isWebRtcMitigationEnabled\(\)"""
        prefs shouldNotContainSource """SourceWebRtcMitigation\.(ENABLED|DISABLED)\s*->\s*!"""

        val provider = coreCommon("komikun/network/KunNetworkRouting.kt")
        provider shouldContainSource
            """fun\s+isWebRtcMitigationEnabled\(sourceId:\s*Long\?\s*=\s*null\):\s*Boolean\s*=\s*false"""
        provider shouldContainSource
            """fun\s+isWebRtcMitigationEnabled\(sourceId:\s*Long\?\s*=\s*null\):\s*Boolean\s*\{\s*val\s+current\s*=\s*provider\s*\?:\s*return\s+false\s*return\s+current\.isWebRtcMitigationEnabled\(sourceId\)\s*\}"""
        provider shouldNotContainSource """!\s*current\.isWebRtcMitigationEnabled"""

        val host = coreVpn("komikun/vpn/android/VpnHost.kt")
        host shouldContainSource
            """override\s+fun\s+isWebRtcMitigationEnabled\(sourceId:\s*Long\?\):\s*Boolean\s*=\s*preferences\.isWebRtcMitigationEnabled\(sourceId\)"""
        host shouldNotContainSource """!\s*preferences\.isWebRtcMitigationEnabled"""
    }

    @Test
    fun `the proxy override keeps no implicit bypass and JavaScript stays enabled`() {
        val driver = coreVpn("komikun/vpn/android/AndroidWebViewProxyDriver.kt")
        driver shouldContainSource """\.removeImplicitRules\(\)"""
        driver shouldNotContainSource """\.addDirect\(\)"""
        // WebView points at the app-owned loopback HTTP relay (which injects proxy auth), never
        // at an unauthenticated SOCKS listener.
        driver shouldNotContainSource """socks5"""
        if (!driver.contains("addProxyRule(\"http://\$safeHost:\$port\")")) {
            fail("expected the WebView proxy rule to target the loopback HTTP relay")
        }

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
