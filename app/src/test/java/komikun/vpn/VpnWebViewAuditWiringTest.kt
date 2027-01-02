// SPDX-License-Identifier: Apache-2.0
package komikun.vpn

import komikun.vpn.webview.VpnWebViewBackgroundReleasePolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.fail
import java.io.File

/**
 * Guards the P9d/P9e WebView lifecycle and network-surface audit:
 * - `VpnWebViewGate` releases the app WebView session lease after a bounded background grace
 *   period (and re-acquires on return), instead of keeping the app session's tunnel lease alive
 *   until process death; under global-only routing the loopback HTTP relay and process-wide
 *   proxy override stay bound while global mode is active (owned by the session manager, not
 *   this screen);
 * - every production WebView creation path is either VPN-gated (main browser, login screens,
 *   hidden Cloudflare challenge), network-blocked (dictionary shell, clear-data helper), or a
 *   throwaway never-loading UA probe.
 */
class VpnWebViewAuditWiringTest {

    private fun app(path: String): String = File("src/main/java/$path").readText()

    private fun repoFile(path: String): File {
        var dir: File = File("").absoluteFile
        while (true) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, path)
            dir = dir.parentFile ?: fail("no settings.gradle.kts found above ${File("").absolutePath}")
        }
    }

    private fun core(path: String): String = repoFile(path).readText()

    @Test
    fun `webview gate releases the app session lease after a bounded background grace and reacquires on return`() {
        val gate = app("komikun/vpn/webview/VpnWebViewGate.kt")
        gate shouldContain """import\s+androidx\.lifecycle\.Lifecycle"""
        gate shouldContain """import\s+androidx\.lifecycle\.LifecycleEventObserver"""
        gate shouldContain """import\s+androidx\.lifecycle\.compose\.LocalLifecycleOwner"""
        gate shouldContain """val\s+lifecycleOwner\s*=\s*LocalLifecycleOwner\.current"""
        gate shouldContain """val\s+backgroundReleasePolicy\s*=\s*remember\(sourceId\)\s*\{\s*VpnWebViewBackgroundReleasePolicy\(\)\s*\}"""
        gate shouldContain """val\s+backgroundScope\s*=\s*rememberCoroutineScope\(\)"""
        gate shouldContain """Lifecycle\.Event\.ON_STOP\s*->"""
        gate shouldContain """backgroundReleasePolicy\.onStop\(monotonicMillis\(\)\)"""
        gate shouldContain """scheduleBackgroundRelease\(delayMillis\)"""
        gate shouldContain """Lifecycle\.Event\.ON_START\s*->"""
        gate shouldContain """cancelBackgroundRelease\(\)"""
        gate shouldContain """backgroundReleasePolicy\.onStart\(\)"""
        gate shouldContain """sessionState\.value\?\.close\(\)"""
        gate shouldContain """gateState\.value\s*=\s*VpnWebViewGateState\.Loading"""
        gate shouldContain """retryToken\+\+"""
        gate shouldContain """lifecycleOwner\.lifecycle\.addObserver\(observer\)"""
        gate shouldContain """lifecycleOwner\.lifecycle\.removeObserver\(observer\)"""
        gate shouldContain """backgroundReleasePolicy\.onDispose\(\)"""
        gate shouldContain """delay\(waitMillis\)"""
        // The timer reschedules when it fires early and no longer waits on an unbounded lifetime.
        gate shouldContain """is\s+VpnWebViewBackgroundReleasePolicy\.TimerDecision\.Reschedule"""
        gate shouldContain """VpnWebViewBackgroundReleasePolicy\.TimerDecision\.Release"""
        // Dispose remains immediate (closes the session synchronously).
        val dispose = gate.substringAfter("DisposableEffect(sourceId) {")
        dispose shouldContain """sessionState\.value\?\.close\(\)"""

        // Grace is bounded: long enough for rotation/quick switch, short enough that a
        // backgrounded app does not keep the app session's tunnel lease alive. The pure policy
        // test covers the transitions (the global relay/override stay bound while global mode is
        // active, regardless of this timer).
        check(VpnWebViewBackgroundReleasePolicy.DEFAULT_GRACE_MILLIS in 1_000L..15_000L) {
            "background grace must be bounded, got ${VpnWebViewBackgroundReleasePolicy.DEFAULT_GRACE_MILLIS}"
        }
    }

    @Test
    fun `dictionary entry and popup warmup paths always prepare the network-blocked shell`() {
        val dictionaryView = core("core/dictionary/src/main/java/mihon/core/dictionary/ui/DictionaryWebView.kt")
        dictionaryView shouldContain """settings\.blockNetworkLoads\s*=\s*true"""
        dictionaryView shouldContain """loadDataWithBaseURL\("https://komikun\.local/popup/""""
        dictionaryView shouldNotContain """\.loadUrl\("""
        dictionaryView shouldNotContain """\.postUrl\("""

        val entry = app("eu/kanade/tachiyomi/ui/dictionary/DictionaryEntryWebView.kt")
        entry shouldContain """import\s+mihon\.core\.dictionary\.ui\.prepareDictionaryWebViewShell"""
        val factory = entry.substringAfter("val webView = webViewProvider?.invoke(ctx) ?: WebView(ctx)")
        check(factory.isNotEmpty()) { "DictionaryEntryWebView factory WebView creation not found" }
        val prepareAt = factory.indexOf("prepareDictionaryWebViewShell(ctx, webView, bootstrapHtml")
        check(prepareAt >= 0) {
            "DictionaryEntryWebView must prepare the network-blocked shell for every new WebView"
        }
        entry shouldNotContain """\.loadUrl\("""
        entry shouldNotContain """\.postUrl\("""

        val warmup = app("eu/kanade/tachiyomi/ui/dictionary/DictionaryPopupWebViewWarmup.kt")
        warmup shouldContain """import\s+mihon\.core\.dictionary\.ui\.prepareDictionaryWebViewShell"""
        val prepareCalls = Regex("""prepareDictionaryWebViewShell\(""").findAll(warmup).count()
        check(prepareCalls >= 2) {
            "warmup warm() and acquire() must both prepare the network-blocked shell (found $prepareCalls)"
        }
        // Both the cached warm WebView and a freshly created one are configured before return.
        check(warmup.indexOf("prepareDictionaryWebViewShell") < warmup.indexOf("private fun buildWarmShell")) {
            "prepareDictionaryWebViewShell must run before any shell is built"
        }
        warmup shouldNotContain """\.loadUrl\("""
        warmup shouldNotContain """\.postUrl\("""
    }

    @Test
    fun `clear data helper WebView blocks network loads and never loads a URL`() {
        val screen = app("eu/kanade/presentation/more/settings/screen/SettingsAdvancedScreen.kt")
        val block = screen.substringAfter("WebView(context).run {").substringBefore("}", missingDelimiterValue = screen)
        block shouldContain """// KUN -->"""
        block shouldContain """settings\.blockNetworkLoads\s*=\s*true"""
        block shouldContain """// KUN <--"""
        check(block.indexOf("blockNetworkLoads") < block.indexOf("clearCache(true)")) {
            "blockNetworkLoads must be set before clearing the temporary WebView"
        }
        val around = screen.substringAfter("pref_clear_webview_data").substringBefore("WebStorage.getInstance()")
        around shouldNotContain """\.loadUrl\("""
        around shouldNotContain """\.postUrl\("""
    }

    @Test
    fun `every production Android WebView creation file is gated or network-blocked`() {
        // Files that import android.webkit.WebView and construct one (comments stripped).
        val roots = listOf(
            "app/src/main",
            "core/common/src/main",
            "core/vpn/src/main",
            "core/dictionary/src/main",
        )
        val found = roots.flatMap { root ->
            repoFile(root).walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .toList()
        }.filter { file ->
            val text = stripComments(file.readText())
            text.contains("import android.webkit.WebView") &&
                Regex("""\bWebView\s*\(""").containsMatchIn(text)
        }.map { it.relativeTo(projectRoot()).invariantSeparatorsPath }
            .sorted()

        val gated = setOf(
            "app/src/main/java/eu/kanade/presentation/webview/EhLoginWebViewScreen.kt",
            "app/src/main/java/eu/kanade/presentation/webview/WebViewScreenContent.kt",
            "app/src/main/java/eu/kanade/tachiyomi/ui/setting/connections/DiscordLoginScreen.kt",
            "core/common/src/main/kotlin/eu/kanade/tachiyomi/network/interceptor/WebViewInterceptor.kt",
        )
        val networkBlocked = setOf(
            "app/src/main/java/eu/kanade/tachiyomi/ui/dictionary/DictionaryEntryWebView.kt",
            "app/src/main/java/eu/kanade/tachiyomi/ui/dictionary/DictionaryPopupWebViewWarmup.kt",
            "core/dictionary/src/main/java/mihon/core/dictionary/ui/DictionaryWebView.kt",
            "app/src/main/java/eu/kanade/presentation/more/settings/screen/SettingsAdvancedScreen.kt",
            "core/common/src/main/kotlin/eu/kanade/tachiyomi/util/system/WebViewUtil.kt",
        )
        val expected = (gated + networkBlocked).sorted()
        assertEquals(expected, found) {
            "a new Android WebView creation path appeared (or one moved); classify it as VPN-gated " +
                "or network-blocked in this audit"
        }

        // The gated screen files must gate before they create a WebView.
        for (path in gated - "core/common/src/main/kotlin/eu/kanade/tachiyomi/network/interceptor/WebViewInterceptor.kt") {
            val text = repoFile(path).readText()
            val gateAt = text.indexOf("rememberVpnWebViewGate(")
            check(gateAt >= 0) { "$path must call rememberVpnWebViewGate" }
        }
        // The hidden WebView factory is only reached after the Cloudflare interceptor acquires a
        // route session (maintained by VpnUiWiringTest / VpnWebRtcMitigationTest).
        val interceptor = core("core/common/src/main/kotlin/eu/kanade/tachiyomi/network/interceptor/WebViewInterceptor.kt")
        interceptor shouldContain """fun\s+createWebView\(request:\s+Request\):\s+WebView"""
        // WebViewUtil's throwaway WebView only reads the default UA (never loads anything).
        val webViewUtil = core("core/common/src/main/kotlin/eu/kanade/tachiyomi/util/system/WebViewUtil.kt")
        webViewUtil shouldNotContain """\.loadUrl\("""
        webViewUtil shouldNotContain """loadDataWithBaseURL"""
        webViewUtil shouldNotContain """\.postUrl\("""
    }

    private fun projectRoot(): File {
        var dir: File = File("").absoluteFile
        while (true) {
            if (File(dir, "settings.gradle.kts").exists()) return dir
            dir = dir.parentFile ?: fail("no settings.gradle.kts found above ${File("").absolutePath}")
        }
    }

    private fun stripComments(source: String): String = source
        .replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
        .replace(Regex("""//[^\n]*"""), "")

    private infix fun String.shouldContain(pattern: String) {
        if (!Regex(pattern).containsMatchIn(this)) {
            fail("expected the source to contain /$pattern/")
        }
    }

    private infix fun String.shouldNotContain(pattern: String) {
        if (!Regex(pattern).containsMatchIn(this)) return
        fail("expected the source not to match /$pattern/")
    }
}
