// SPDX-License-Identifier: Apache-2.0
package komikun.vpn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.fail
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Guards the global-only WebView routing copy: WebView routing is process-wide, so a source set
 * to Direct must NOT claim its WebViews go direct. Per-source Direct is OkHttp/source-only;
 * global WebView tunneling covers every WebView including extension-created ones.
 */
class VpnStringCopyTest {

    private val locales = listOf("base", "ja", "ko", "zh-rCN", "zh-rTW")

    private fun repoRoot(): File {
        var dir: File = File("").absoluteFile
        while (true) {
            if (File(dir, "settings.gradle.kts").exists()) return dir
            val parent = dir.parentFile ?: fail("no settings.gradle.kts found above ${dir.absolutePath}")
            dir = parent
        }
    }

    private fun stringValues(locale: String): Map<String, String> {
        val file = repoRoot().resolve("i18n-kun/src/commonMain/moko-resources/$locale/strings.xml")
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        return buildMap {
            for (tag in listOf("string", "plurals")) {
                val nodes = document.getElementsByTagName(tag)
                for (i in 0 until nodes.length) {
                    val element = nodes.item(i) as Element
                    val name = element.getAttribute("name")
                    if (name.isNotEmpty()) put(name, element.textContent ?: "")
                }
            }
        }
    }

    private fun placeholders(value: String): List<String> =
        Regex("""%(?:\d+\$)?[A-Za-z]""").findAll(value).map { it.value }.sorted().toList()

    @Test
    fun `vpn keys are present in every translated locale`() {
        val baseVpnKeys = stringValues("base").keys.filter { it.startsWith("vpn_") }.toSet()
        assertTrue("vpn_source_webview_note" in baseVpnKeys)
        for (locale in locales.drop(1)) {
            val localeVpnKeys = stringValues(locale).keys.filter { it.startsWith("vpn_") }.toSet()
            assertEquals(baseVpnKeys, localeVpnKeys, "VPN key set mismatch in $locale")
        }
    }

    @Test
    fun `per-source webview note states per-source Direct does not affect WebViews in every locale`() {
        val base = stringValues("base")["vpn_source_webview_note"]
            ?: fail("missing vpn_source_webview_note in base")
        assertTrue(base.contains("Per-source Direct applies only"), "base copy must limit per-source Direct")
        assertTrue(base.contains("WebViews are routed globally"))
        assertTrue(base.contains("never follow the per-source setting"))
        assertTrue(base.contains("extension-created WebViews"))
        assertFalse(base.contains("follows that source"))
        assertFalse(base.contains("opens its WebViews directly"))

        val expectedPhrases = mapOf(
            "ja" to listOf("WebView はグローバルにルーティング", "ソースごとの Direct はそのソースの OkHttp"),
            "ko" to listOf("WebView는 전역으로 라우팅", "소스별 Direct는 해당 소스의 OkHttp"),
            "zh-rCN" to listOf("WebView 采用全局路由", "仅适用于该来源的 OkHttp"),
            "zh-rTW" to listOf("WebView 採全域路由", "僅適用於該來源的 OkHttp"),
        )
        for (locale in locales.drop(1)) {
            val values = stringValues(locale)
            val text = values["vpn_source_webview_note"] ?: fail("missing vpn_source_webview_note in $locale")
            assertTrue(text.isNotBlank(), "blank vpn_source_webview_note in $locale")
            assertEquals(
                placeholders(base),
                placeholders(text),
                "placeholder mismatch for vpn_source_webview_note in $locale",
            )
            for (phrase in expectedPhrases.getValue(locale)) {
                assertTrue(
                    text.contains(phrase),
                    "$locale vpn_source_webview_note does not describe global-only WebView routing ($phrase)",
                )
            }
        }
    }

    @Test
    fun `webview caveats describe the global override relay and scope unsupported or unapplied extension WebViews`() {
        val base = stringValues("base").getValue("vpn_webview_caveats")
        for (phrase in listOf(
            "routed globally",
            "tries to keep the process-wide Android WebView proxy override",
            "HTTP relay",
            "whole enabled period",
            "after a successful apply",
            "fails closed (HTTP 502)",
            "Extension-created WebViews",
            "no app gate, session or lease",
            "cannot be blocked",
            "PROXY_OVERRIDE",
            "may load directly",
            "app-owned WebViews always wait for the apply",
            "no WebRTC/WebTransport mitigation",
            "local DoS",
            "cold start",
        )) {
            assertTrue(phrase in base, "vpn_webview_caveats must mention $phrase")
        }
        // The old unscoped claim (all unsupported WebViews fail closed) is wrong: unmanaged
        // extension WebViews cannot be blocked and may load directly when PROXY_OVERRIDE is
        // unsupported or before the cold-start apply completes.
        assertFalse(
            "unsupported WebView versions fail closed" in base,
            "vpn_webview_caveats must not claim unsupported WebView versions universally fail closed",
        )
        val oldUnscopedClaims = mapOf(
            "ja" to "非対応の WebView バージョンはフェイルクローズ",
            "ko" to "지원되지 않는 WebView 버전은 페일 클로즈",
            "zh-rCN" to "不支持该特性的 WebView 版本会失败关闭",
            "zh-rTW" to "不支援此功能的 WebView 版本會失敗關閉",
        )
        for (locale in locales.drop(1)) {
            val text = stringValues(locale)["vpn_webview_caveats"]
                ?: fail("missing vpn_webview_caveats in $locale")
            assertTrue(text.isNotBlank(), "blank vpn_webview_caveats in $locale")
            assertEquals(placeholders(base), placeholders(text), "placeholder mismatch in $locale")
            assertTrue(
                "PROXY_OVERRIDE" in text,
                "$locale vpn_webview_caveats must scope the unsupported override claim to PROXY_OVERRIDE",
            )
            assertFalse(
                oldUnscopedClaims.getValue(locale) in text,
                "$locale vpn_webview_caveats still claims unsupported WebViews always fail closed",
            )
        }
    }

    @Test
    fun `limitation copy qualifies the relay lifetime and extension WebView support`() {
        val values = stringValues("base")
        val localProxy = values.getValue("vpn_limitation_local_proxy")
        assertTrue(
            "after a successful apply" in localProxy,
            "relay lifetime must be qualified by a successful apply",
        )
        assertTrue(
            "failed activation is retried" in localProxy,
            "relay copy must mention the bounded activation retry",
        )
        val extensionClients = values.getValue("vpn_limitation_extension_clients")
        assertTrue(
            "once the global WebView proxy override has been applied" in extensionClients,
            "extension WebView routing must be qualified by the applied override",
        )
        assertTrue(
            "PROXY_OVERRIDE is unsupported" in extensionClients && "may load directly" in extensionClients,
            "extension WebView copy must state they may load directly when PROXY_OVERRIDE is unsupported",
        )
        for (locale in locales.drop(1)) {
            val ext = stringValues(locale)["vpn_limitation_extension_clients"]
                ?: fail("missing vpn_limitation_extension_clients in $locale")
            assertTrue(
                "PROXY_OVERRIDE" in ext,
                "$locale vpn_limitation_extension_clients must mention PROXY_OVERRIDE",
            )
        }
    }
}
