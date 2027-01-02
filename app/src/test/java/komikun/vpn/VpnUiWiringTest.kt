// SPDX-License-Identifier: Apache-2.0
package komikun.vpn

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.fail
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Source-level wiring checks for the user-facing layer of the in-app VPN feature (Phase 3C):
 * the settings screen exists and is registered everywhere a screen must be, every mutation goes
 * through the controller (no consent/foreign-VPN flow, no ViewModel), config import is bounded by
 * the repository cap, the per-source section offers a USE_VPN/DIRECT routing mode plus a separate
 * INHERIT/ENABLED/DISABLED WebRTC mitigation tri-state override, route-target toggles are
 * limited to the four configurable targets, WebView Option C gates every WebView (main, login and
 * the hidden Cloudflare challenge WebView) before creating/loading it, the failure mapping is
 * exhaustive over `VpnFailure`, and every `KUNMR` string the UI references exists in `base` and
 * in the four locales this fork translates itself (ja, ko, zh-rCN, zh-rTW) with matching
 * placeholders. Runtime behaviour lives in `:core:vpn` tests and device validation.
 */
class VpnUiWiringTest {

    // Paths are relative to the app module's working directory.
    private fun app(path: String): String = File("src/main/java/$path").readText()

    private fun vpnSourceFiles(): List<File> {
        val root = File("src/main/java/komikun/vpn")
        val files = root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        val extra = listOf(
            "eu/kanade/presentation/webview/WebViewScreenContent.kt",
            "eu/kanade/presentation/webview/EhLoginWebViewScreen.kt",
            "eu/kanade/tachiyomi/ui/setting/connections/DiscordLoginScreen.kt",
            "eu/kanade/tachiyomi/ui/webview/WebViewScreen.kt",
            "eu/kanade/tachiyomi/ui/webview/WebViewActivity.kt",
            "eu/kanade/tachiyomi/ui/browse/extension/details/SourcePreferencesScreen.kt",
        ).map { File("src/main/java/$it") }
        return files + extra
    }

    /** Walks up from the working directory to the directory holding `settings.gradle.kts`. */
    private fun repoRoot(): File {
        var dir: File = File("").absoluteFile
        while (true) {
            if (File(dir, "settings.gradle.kts").exists()) return dir
            val parent = dir.parentFile ?: fail("no settings.gradle.kts found above ${dir.absolutePath}")
            dir = parent
        }
    }

    private fun core(path: String): String = repoRoot().resolve(path).readText()

    private fun localeFile(locale: String): File =
        repoRoot().resolve("i18n-kun/src/commonMain/moko-resources/$locale/strings.xml")

    private fun stringElements(locale: String): List<Element> {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(localeFile(locale))
        return buildList {
            for (tag in listOf("string", "plurals")) {
                val nodes = document.getElementsByTagName(tag)
                for (i in 0 until nodes.length) {
                    add(nodes.item(i) as Element)
                }
            }
        }
    }

    private fun stringValues(locale: String): Map<String, String> =
        stringElements(locale)
            .filter { it.getAttribute("name").isNotEmpty() }
            .associate { it.getAttribute("name") to (it.textContent ?: "") }

    private fun stringNames(locale: String): Set<String> = stringValues(locale).keys

    private fun isVpnKey(key: String): Boolean =
        key.startsWith("vpn_") || key == "pref_category_vpn" || key == "pref_vpn_summary"

    /** Every `KUNMR.strings.<key>` referenced by the VPN UI/notification/WebView sources. */
    private fun usedVpnKeys(): Set<String> {
        val source = vpnSourceFiles().joinToString("\n") { it.readText() }
        val keys = Regex("""\bKUNMR\.strings\.([A-Za-z0-9_]+)""").findAll(source)
            .map { it.groupValues[1] }
            .filter { isVpnKey(it) }
            .toSet()
        // The extraction itself must not silently pass: if the regex stops matching, the
        // existence check below would be vacuously true.
        check("pref_category_vpn" in keys) { "the key extraction found no KUNMR usage at all" }
        return keys
    }

    @Test
    fun `the vpn screen is a stateless searchable settings screen wired to the controller`() {
        val screen = app("komikun/vpn/ui/SettingsVpnScreen.kt")
        screen shouldContainSource """@Serializable\s+data\s+object\s+SettingsVpnScreen\s*:\s*SearchableSettings"""
        // Stateless by design: no ViewModel, everything through the graph-scoped controller.
        screen shouldNotContainSource """metroViewModel|assistedMetroViewModel|ViewModel\("""
        screen shouldContainSource """override\s+fun\s+getTitleRes\(\)"""
        screen shouldContainSource """override\s+fun\s+getPreferences\(\)"""
        screen shouldContainSource """controller\.setEnabled\(newValue\)"""
        // No silent all-traffic fail state: enabling without an active profile is refused with a
        // localized message, and the switch cannot be toggled while already enabling.
        screen shouldContainSource """controller\.activeProfileId\(\)\.isBlank\(\)"""
        screen shouldContainSource """vpn_master_requires_profile"""
        screen shouldContainSource """enablingBusy"""
        // Every user action goes through a controller method.
        for (call in listOf(
            "controller\\.connect\\(\\)",
            "controller\\.disconnect\\(\\)",
            "controller\\.selectActiveProfile\\(",
            "controller\\.deleteProfile\\(",
            "controller\\.renameProfile\\(",
            "controller\\.importConfig\\(",
            "controller\\.setDnsOverride\\(",
            "controller\\.setMtuOverride\\(",
            "controller\\.setSystemVpnPolicy\\(",
            "controller\\.isTargetTunnelEnabled\\(",
            "controller\\.setTargetTunnelEnabled\\(",
            "controller\\.setWebViewTunneling\\(",
            "controller\\.webViewTunneling\\(\\)",
            "controller\\.setWebRtcMitigation\\(",
            "controller\\.webRtcMitigation\\(\\)",
            "controller\\.setOnDemand\\(",
            "controller\\.setIdleTimeoutSeconds\\(",
            "controller\\.setMinHoldSeconds\\(",
            "controller\\.localNetworkPermissionState\\(\\)",
            "controller\\.refreshLocalNetworkPermission\\(\\)",
        )) {
            screen shouldContainSource call
        }
        // No old OS-VpnService flow survives: no consent, no foreign-VPN policy/confirm, no
        // revoked phase, no raw failure text in the UI.
        screen shouldNotContainSource
            """consentIntent|userConfirmedForeignReplace|foreignConfirm|ForeignVpnPolicy|VpnService\.prepare|VpnFailure\.(FOREIGN|CONSENT|REVOKED)|TunnelPhase\.REVOKED|vpn_foreign_|vpn_failure_consent|vpn_failure_revoked"""
        screen shouldNotContainSource """\be\.message\b"""
        screen shouldNotContainSource """\b(Log\.|logcat\(|xLogE\(|xLog\(|println\()"""
    }

    @Test
    fun `the vpn screen is registered in the main list, search index and navigation registry`() {
        val main = app("eu/kanade/presentation/more/settings/screen/SettingsMainScreen.kt")
        main shouldContainSource """import\s+komikun\.vpn\.ui\.SettingsVpnScreen"""
        main shouldContainSource """screen\s*=\s*SettingsVpnScreen"""
        main shouldContainSource """KUNMR\.strings\.pref_category_vpn"""
        main shouldContainSource """KUNMR\.strings\.pref_vpn_summary"""

        val search = app("eu/kanade/presentation/more/settings/screen/SettingsSearchScreen.kt")
        search shouldContainSource """import\s+komikun\.vpn\.ui\.SettingsVpnScreen"""
        val kunBlock = search.substringAfter("// KUN -->").substringBefore("// KUN <--")
        check("SettingsVpnScreen" in kunBlock) {
            "SettingsVpnScreen must be listed in the KUN block of settingScreens"
        }

        val nav = app("mihon/core/navigation/AppNavGraph.kt")
        nav shouldContainSource """import\s+komikun\.vpn\.ui\.SettingsVpnScreen"""
        nav shouldContainSource """entry<SettingsVpnScreen>\s*\{\s*SettingsVpnScreen\.Content\(\)\s*\}"""
    }

    @Test
    fun `the failure mapping is exhaustive over VpnFailure and maps codes to localized strings`() {
        val enumSource = core("core/vpn/src/main/java/komikun/vpn/model/VpnExceptions.kt")
        val block = enumSource.substringAfter("enum class VpnFailure {").substringBefore("\n}")
        val failures = Regex("""^\s*([A-Z][A-Z0-9_]*),""", RegexOption.MULTILINE)
            .findAll(block)
            .map { it.groupValues[1] }
            .toList()
        check(failures.size >= 25) { "expected the full VpnFailure enum, parsed: $failures" }

        val helper = app("komikun/vpn/ui/VpnUiStrings.kt")
        for (failure in failures) {
            helper shouldContainSource """VpnFailure\.$failure\s*->\s*KUNMR\.strings\.vpn_failure_"""
        }
        helper shouldContainSource """null\s*->\s*KUNMR\.strings\.vpn_failure_generic"""
        // The WebView gate maps route/failure codes through the same localized table.
        val gate = app("komikun/vpn/webview/VpnWebViewGate.kt")
        gate shouldContainSource """vpnFailureResource\("""
        gate shouldNotContainSource """\be\.message\b"""
    }

    @Test
    fun `config import accepts a SAF file and a paste, both capped by the repository constant`() {
        val screen = app("komikun/vpn/ui/SettingsVpnScreen.kt")
        screen shouldContainSource """ActivityResultContracts\.OpenDocument\(\)"""
        screen shouldContainSource """fileLauncher\.launch\(arrayOf\("\*/\*"\)\)"""
        screen shouldContainSource """VpnProfileRepository\.MAX_IMPORT_BYTES"""
        screen shouldNotContainSource """private\s+const\s+val\s+MAX_IMPORT_BYTES"""
        screen shouldContainSource """withIOContext"""
        screen shouldContainSource """raw\.endsWith\("\.conf",\s*ignoreCase = true\)"""
        screen shouldContainSource """raw\.endsWith\("\.txt",\s*ignoreCase = true\)"""
        screen shouldContainSource """vpn_import_paste"""
        screen shouldContainSource """controller\.importConfig\("""
        // Paste is size-checked (UTF-8 bytes) before reaching the repository.
        screen shouldContainSource
            """rawText\.toByteArray\(Charsets\.UTF_8\)\.size\s*>\s*VpnProfileRepository\.MAX_IMPORT_BYTES"""
        // Neither import path activates or connects the imported profile.
        for (fn in listOf("fun importPaste(", "fun importFromFile(")) {
            val body = functionBody(screen, fn)
            body shouldNotContainSource """controller\.(connect|setEnabled|selectActiveProfile)\("""
        }
        // SAF read is bounded by reading at most cap+1 bytes and rejecting oversize input.
        val fileBody = functionBody(screen, "fun importFromFile(")
        fileBody shouldContainSource """ByteArray\(maxBytes \+ 1\)"""
        fileBody shouldContainSource """bytes\.size > maxBytes"""
        screen shouldContainSource """vpn_import_too_large"""
    }

    @Test
    fun `only the four configurable route targets get toggles and Google Drive is disabled`() {
        val screen = app("komikun/vpn/ui/SettingsVpnScreen.kt")
        for (target in listOf("SYNC_YOMI", "SYNC_WEBDAV", "OCR_MODELS", "DICTIONARY_AUDIO")) {
            screen shouldContainSource """KunRouteTarget\.$target"""
        }
        // Unwired targets are never exposed as toggles.
        for (target in listOf("EXTENSION_UPDATES", "APP_UPDATES", "DISCORD_RPC")) {
            screen shouldNotContainSource """KunRouteTarget\.$target"""
        }
        screen shouldContainSource """KunRouteTarget\.SYNC_GOOGLE_DRIVE|vpn_target_google_drive"""
        screen shouldContainSource """enabled = false"""
        screen shouldContainSource """vpn_target_google_drive_summary"""
        // Info says targets default direct / fail closed and other traffic defaults via the tunnel.
        screen shouldContainSource """vpn_targets_info"""
        // Google Drive copy is direct-only / not routed through the tunnel, never "blocked".
        val base = stringValues("base")
        val driveSummary = base.getValue("vpn_target_google_drive_summary")
        check(driveSummary.contains("Direct only")) { "Drive summary must say Direct only: $driveSummary" }
        check(!driveSummary.contains("blocked", ignoreCase = true)) {
            "Drive summary must not claim Drive sync is blocked: $driveSummary"
        }
        val targetsInfo = base.getValue("vpn_targets_info")
        check(!targetsInfo.contains("blocked", ignoreCase = true)) {
            "targets info must not claim Drive sync is blocked: $targetsInfo"
        }
        check(targetsInfo.contains("not routed through the tunnel")) {
            "targets info must explain Drive sync is not routed through the tunnel"
        }
    }

    @Test
    fun `the per-source section offers USE_VPN or DIRECT plus a tri-state WebRTC mitigation override and is wired to the controller`() {
        val screen = app("eu/kanade/tachiyomi/ui/browse/extension/details/SourcePreferencesScreen.kt")
        screen shouldContainSource """import\s+komikun\.vpn\.ui\.VpnSourceSection"""
        screen shouldContainSource """VpnSourceSection\("""
        screen shouldContainSource """controller = vpnController"""
        screen shouldNotContainSource """availableProfiles\s*=|activeProfileId\s*=|vpnPreferences"""
        check(screen.indexOf("""item(key = "vpn")""") > screen.indexOf("""item(key = "title-filter")""")) {
            "the vpn item must follow the title-filter item"
        }
        val kunBlocks = screen.split("// KUN -->").drop(1).map { it.substringBefore("// KUN <--") }
        check(kunBlocks.any { """item(key = "vpn")""" in it }) {
            "the vpn item must sit inside a KUN block"
        }

        val section = app("komikun/vpn/ui/VpnSourceSection.kt")
        section shouldContainSource """fun\s+VpnSourceSection\(\s*sourceId:\s*Long,\s*controller:\s*VpnController"""
        section shouldContainSource """controller\.preferences\.enabled\.collectAsState\(\)"""
        section shouldContainSource """if\s*\(!featureEnabled\)\s*return"""
        section shouldContainSource """SourceVpnMode\.USE_VPN\.name"""
        section shouldContainSource """SourceVpnMode\.DIRECT\.name"""
        section shouldContainSource """controller\.sourceMode\(sourceId\)"""
        section shouldContainSource """controller\.setSourceMode\(sourceId,\s*next\)"""
        // Per-source WebRTC mitigation tri-state override (INHERIT/ENABLED/DISABLED).
        section shouldContainSource """SourceWebRtcMitigation\.INHERIT\.name"""
        section shouldContainSource """SourceWebRtcMitigation\.ENABLED\.name"""
        section shouldContainSource """SourceWebRtcMitigation\.DISABLED\.name"""
        section shouldContainSource """controller\.sourceWebRtcMitigation\(sourceId\)"""
        section shouldContainSource """controller\.setSourceWebRtcMitigation\(sourceId,\s*next\)"""
        section shouldContainSource
            """val\s+next\s*=\s*SourceWebRtcMitigation\.entries\.firstOrNull"""
        // No per-source profile selector / TUNNEL mode remains.
        section shouldNotContainSource
            """SourceVpnMode\.(TUNNEL|INHERIT)|sourceProfileId|setSourceProfileId|availableProfiles|VpnProfileMetadata|vpn_source_profile|vpn_source_no_profiles"""
        section shouldContainSource """vpn_source_mode_use_vpn"""
        section shouldContainSource """vpn_source_mode_direct"""
        section shouldContainSource """vpn_source_webview_note"""
        section shouldContainSource """vpn_source_webrtc_mitigation"""
        section shouldContainSource """vpn_source_webrtc_mitigation_summary"""
        section shouldContainSource """vpn_source_webrtc_inherit"""
        section shouldContainSource """vpn_source_webrtc_enabled"""
        section shouldContainSource """vpn_source_webrtc_disabled"""
    }

    @Test
    fun `the global webrtc mitigation switch lives in visible compatibility settings with explicit copy`() {
        val screen = app("komikun/vpn/ui/SettingsVpnScreen.kt")
        screen shouldContainSource """vpn_compatibility_title"""
        screen shouldContainSource """vpn_webview_webrtc_mitigation"""
        screen shouldContainSource """vpn_webview_webrtc_mitigation_summary"""
        screen shouldContainSource """controller\.webRtcMitigation\(\)"""
        screen shouldContainSource """controller\.setWebRtcMitigation\("""
        val groupStart = screen.indexOf("vpn_compatibility_title")
        check(groupStart >= 0) { "missing compatibility group" }
        val visibleAt = screen.indexOf("visible = featureEnabled", groupStart)
        val webrtcTitleAt = screen.indexOf("vpn_webview_webrtc_mitigation", groupStart)
        check(visibleAt in (groupStart + 1) until webrtcTitleAt) {
            "the compatibility group must be gated by visible = featureEnabled"
        }

        val base = stringValues("base")
        val label = base.getValue("vpn_webview_webrtc_mitigation")
        check(label.contains("WebRTC mitigation in tunneled WebViews")) {
            "unexpected WebRTC mitigation label: $label"
        }
        val summary = base.getValue("vpn_webview_webrtc_mitigation_summary")
        for (term in listOf(
            "RTCPeerConnection",
            "webkitRTCPeerConnection",
            "RTCDataChannel",
            "WebTransport",
            "fingerprinting",
            "bot checks",
            "Advanced compatibility",
        )) {
            check(term in summary) { "webrtc mitigation summary must mention $term: $summary" }
        }
    }

    @Test
    fun `webview screens gate before creating a WebView and unmount on invalidation`() {
        val gate = app("komikun/vpn/webview/VpnWebViewGate.kt")
        gate shouldContainSource """fun\s+rememberVpnWebViewGate\(sourceId:\s*Long\?\)"""
        gate shouldContainSource """KunNetworkRouting\.acquireWebViewSession\(sourceId\)"""
        gate shouldContainSource """withContext\(Dispatchers\.IO\)"""
        gate shouldContainSource """\.isValid"""
        gate shouldContainSource """\.close\(\)"""
        gate shouldContainSource """blockedFailureCode|KunRouteAction\.FAIL"""
        gate shouldContainSource """VpnWebViewBlockedPane"""
        gate shouldContainSource """VpnWebViewBlockedScreen"""
        // A session that survives an unrelated policy bump adopts the new key, so a later
        // tunnel drop stays Blocked (explicit Retry) instead of auto-reacquiring.
        gate shouldContainSource """acquiredPolicyKey\s*=\s*policyKey\b"""
        gate shouldNotContainSource """acquireKeepAliveLease|webViewBlockReason"""
        gate shouldNotContainSource """\be\.message\b"""

        val content = app("eu/kanade/presentation/webview/WebViewScreenContent.kt")
        content shouldContainSource """rememberVpnWebViewGate\(sourceId\)"""
        content shouldContainSource """sourceId:\s*Long\?\s*=\s*null"""
        content shouldContainSource """if\s*\(session == null \|\| !session\.isValid\)\s*return true"""
        content shouldContainSource """webViewSession == null -> VpnWebViewBlockedPane\("""
        content shouldContainSource """vpnGate\.isLoading -> VpnWebViewLoadingPane\("""
        // Transitioning to blocked must stop AND destroy retained WebViews (windowStack retains
        // WebView objects across recomposition/window switches).
        content shouldContainSource """fun\s+stopRetainedWebViews\(\)"""
        content shouldContainSource """stopLoading\(\)"""
        content shouldContainSource """destroy\(\)"""
        content shouldContainSource """windowStack\.forEach"""
        content shouldNotContainSource """webViewBlockReason|VpnWebViewKeepAliveLease|KunNetworkRouting"""

        val webViewScreen = app("eu/kanade/tachiyomi/ui/webview/WebViewScreen.kt")
        webViewScreen shouldContainSource """sourceId\s*=\s*route\.sourceId"""

        val eh = app("eu/kanade/presentation/webview/EhLoginWebViewScreen.kt")
        eh shouldContainSource """rememberVpnWebViewGate\(sourceId = null\)"""
        eh shouldContainSource """VpnWebViewBlockedScreen\("""
        eh shouldContainSource """!session\.isValid"""
        eh shouldContainSource """onDispose\s*=\s*\{\s*webView\s*->"""
        eh shouldNotContainSource """webViewBlockReason|VpnWebViewKeepAliveLease|KunNetworkRouting"""
        check(eh.indexOf("rememberVpnWebViewGate(") < eh.indexOf("rememberWebViewState(")) {
            "the EH login gate must run before rememberWebViewState"
        }

        val discord = app("eu/kanade/tachiyomi/ui/setting/connections/DiscordLoginScreen.kt")
        discord shouldContainSource """rememberVpnWebViewGate\(sourceId = null\)"""
        discord shouldContainSource """VpnWebViewBlockedScreen\("""
        discord shouldContainSource """!session\.isValid"""
        discord shouldContainSource """onDispose\s*=\s*\{\s*webView\s*->"""
        discord shouldNotContainSource """webViewBlockReason|VpnWebViewKeepAliveLease|KunNetworkRouting"""
        check(discord.indexOf("rememberVpnWebViewGate(") < discord.indexOf("rememberWebViewState(")) {
            "the Discord login gate must run before rememberWebViewState"
        }
    }

    @Test
    fun `the hidden cloudflare webview acquires a fail-closed session before creation`() {
        val base = core("core/common/src/main/kotlin/eu/kanade/tachiyomi/network/interceptor/WebViewInterceptor.kt")
        base shouldContainSource """protected fun acquireWebViewRouteSession\(request:\s*Request\):\s*KunWebViewSession"""
        base shouldContainSource """request\.tag\(KunRequestRouteTag::class\.java\)"""
        base shouldContainSource """tag\?\.action == KunRouteAction\.FAIL"""
        base shouldContainSource """KunNetworkRouting\.acquireWebViewSession\(tag\?\.sourceId\)"""
        base shouldContainSource """runBlocking"""
        base shouldContainSource """// KUN -->"""
        base shouldContainSource """// KUN <--"""

        val cf = core("core/common/src/main/kotlin/eu/kanade/tachiyomi/network/interceptor/CloudflareInterceptor.kt")
        cf shouldContainSource """// KUN -->"""
        cf shouldContainSource """// KUN <--"""
        cf shouldContainSource """acquireWebViewRouteSession\(originalRequest\)"""
        cf shouldContainSource """closeRouteSessionOnce\(\)"""
        cf shouldContainSource """routeSession\.close\(\)"""
        // Session acquisition happens before any WebView is created; failure is wrapped as an
        // IOException (no direct WebView fallback).
        val acquireAt = cf.indexOf("acquireWebViewRouteSession(originalRequest)")
        val createAt = cf.indexOf("createWebView(originalRequest)")
        check(acquireAt >= 0 && createAt >= 0 && acquireAt < createAt) {
            "the Cloudflare WebView session must be acquired before createWebView"
        }
        cf shouldContainSource """acquireWebViewRouteSession\(originalRequest\)[\s\S]{0,300}throw IOException"""
        // Teardown closes the session in a finally, after the hidden WebView is destroyed.
        cf shouldContainSource
            """destroy\(\)[\s\S]{0,300}finally\s*\{[\s\S]{0,250}closeRouteSessionOnce\(\)"""
    }

    @Test
    fun `the local network access row uses a permission launcher settings link lifecycle refresh and retry`() {
        val screen = app("komikun/vpn/ui/SettingsVpnScreen.kt")

        // The local network access status/actions live in their own PreferenceGroup that is
        // always visible, independent of the VPN master switch: targetSdk 37 gates all app LAN
        // traffic (direct LAN source URLs too), so a default-off feature still needs an in-app
        // grant path. The feature-gated network group no longer carries any local-network rows.
        val localTitleAt = screen.indexOf("vpn_local_network_permission_title")
        check(localTitleAt >= 0) { "missing the local network access group" }
        val localGroupStart = screen.lastIndexOf("Preference.PreferenceGroup(", localTitleAt)
        check(localGroupStart >= 0 && localGroupStart < localTitleAt) {
            "the local network access rows must live in a PreferenceGroup"
        }
        val localGroupHeader = screen.substring(localGroupStart, localTitleAt)
        localGroupHeader shouldNotContainSource """visible\s*=\s*(featureEnabled|false)"""
        val networkTitleAt = screen.indexOf("vpn_network_title")
        val networkGroupStart = screen.lastIndexOf("Preference.PreferenceGroup(", networkTitleAt)
        check(networkTitleAt >= 0 && networkGroupStart >= 0) { "missing the network group" }
        val nextGroupAfterNetwork = screen.indexOf("Preference.PreferenceGroup(", networkGroupStart + 1)
        val networkGroupBlock = if (nextGroupAfterNetwork > 0) {
            screen.substring(networkGroupStart, nextGroupAfterNetwork)
        } else {
            screen.substring(networkGroupStart)
        }
        networkGroupBlock shouldNotContainSource """vpn_local_network_permission_title"""
        check(localGroupStart != networkGroupStart) {
            "the local network access group must be separate from the feature-gated network group"
        }

        // State matrix: not enforced -> not required, enforced+granted -> granted, else denied.
        screen shouldContainSource """controller\.localNetworkPermissionState\(\)"""
        screen shouldContainSource """!localNetworkPermissionState\.enforced"""
        screen shouldContainSource """localNetworkPermissionState\.granted"""
        screen shouldContainSource """localNetworkPermissionState\.enforced\s*&&\s*!localNetworkPermissionState\.granted"""
        for (key in listOf(
            "vpn_local_network_permission_not_required",
            "vpn_local_network_permission_granted",
            "vpn_local_network_permission_not_granted",
            "vpn_local_network_permission_grant",
            "vpn_local_network_permission_open_settings",
            "vpn_local_network_permission_summary",
            "vpn_local_network_permission_background_hint",
        )) {
            screen shouldContainSource key
        }

        // Request uses the real Android permission contract for ACCESS_LOCAL_NETWORK.
        screen shouldContainSource """ActivityResultContracts\.RequestPermission\(\)"""
        screen shouldContainSource """Manifest\.permission\.ACCESS_LOCAL_NETWORK"""
        // Denial offers the app-details Settings screen for this app's own package.
        screen shouldContainSource """Intent\(Settings\.ACTION_APPLICATION_DETAILS_SETTINGS\)"""
        screen shouldContainSource """Uri\.fromParts\("package",\s*context\.packageName,\s*null\)"""
        screen shouldContainSource """startActivityOrToast\(appDetailsIntent\)"""

        // Returning to the screen re-evaluates the manager and reloads the displayed state; the
        // refresh is best effort so a refused transition (TUNNEL_SWITCHING) never crashes Compose.
        screen shouldContainSource """DisposableEffect\(lifecycleOwner\.lifecycle,\s*controller\)"""
        screen shouldContainSource """object\s*:\s*DefaultLifecycleObserver"""
        screen shouldContainSource """override\s+fun\s+onResume\(owner:\s*LifecycleOwner\)"""
        val onResume = functionBody(screen, "override fun onResume(owner: LifecycleOwner)")
        onResume shouldContainSource """runCatching\s*\{\s*controller\.refreshLocalNetworkPermission\(\)\s*\}"""
        onResume shouldContainSource """localNetworkPermissionState\s*=\s*controller\.localNetworkPermissionState\(\)"""
        screen shouldContainSource """controller\.refreshLocalNetworkPermission\(\)"""

        // Explicit Connect permission failure requests the permission, remembers the pending
        // retry across rotation (rememberSaveable), and the grant callback replays
        // connectNow(allowPermissionRequest = false) exactly once then clears it; denial clears
        // it and shows the localized permission failure (no raw e.message).
        screen shouldContainSource
            """pendingConnectAfterPermission\s+by\s+rememberSaveable\s*\{\s*mutableStateOf\(false\)\s*\}"""
        val connectBody = functionBody(screen, "fun connectNow(")
        screen shouldContainSource """fun connectNow\(allowPermissionRequest:\s*Boolean\s*=\s*true\)"""
        connectBody shouldContainSource """VpnFailure\.LOCAL_NETWORK_PERMISSION_REQUIRED"""
        connectBody shouldContainSource
            """if\s*\(allowPermissionRequest\)\s*\{[\s\S]{0,400}pendingConnectAfterPermission\s*=\s*true[\s\S]{0,200}requestLocalNetworkPermission\(\)"""
        val launcherCallback = functionBody(
            screen,
            "val localNetworkPermissionLauncher = rememberLauncherForActivityResult(",
        )
        launcherCallback shouldContainSource """runCatching\s*\{\s*controller\.refreshLocalNetworkPermission\(\)\s*\}"""
        launcherCallback shouldContainSource """localNetworkPermissionState\s*=\s*controller\.localNetworkPermissionState\(\)"""
        launcherCallback shouldContainSource
            """if\s*\(pendingConnectAfterPermission\)\s*\{[\s\S]{0,200}pendingConnectAfterPermission\s*=\s*false[\s\S]{0,400}connectNow\(allowPermissionRequest\s*=\s*false\)"""
        launcherCallback shouldContainSource
            """else\s*\{[\s\S]{0,400}pendingConnectAfterPermission\s*=\s*false[\s\S]{0,300}failureMessage\(VpnFailure\.LOCAL_NETWORK_PERMISSION_REQUIRED\)"""
        screen shouldContainSource
            """rememberLauncherForActivityResult\([\s\S]{0,120}ActivityResultContracts\.RequestPermission\(\)"""
        screen shouldContainSource
            """localNetworkPermissionLauncher\.launch\(Manifest\.permission\.ACCESS_LOCAL_NETWORK\)"""

        // No composition/background auto-prompt: no LaunchedEffect or DisposableEffect reaches
        // the permission launcher or contract; the only request call sites are the explicit
        // Connect path plus the always-visible Request row.
        val launchedBodies = effectBodies(screen, "LaunchedEffect")
        check(launchedBodies.isNotEmpty()) { "expected at least one LaunchedEffect in the screen" }
        for (body in launchedBodies + effectBodies(screen, "DisposableEffect")) {
            body shouldNotContainSource
                """localNetworkPermissionLauncher|requestLocalNetworkPermission|ACCESS_LOCAL_NETWORK|RequestPermission"""
        }
        val launcherAssignment = functionBody(screen, "requestLocalNetworkPermission = {")
        launcherAssignment shouldContainSource
            """localNetworkPermissionLauncher\.launch\(Manifest\.permission\.ACCESS_LOCAL_NETWORK\)"""
        val connectCalls = Regex("""requestLocalNetworkPermission\(\)""").findAll(connectBody).count()
        val totalCalls = Regex("""requestLocalNetworkPermission\(\)""").findAll(screen).count()
        check(connectCalls >= 1) { "connectNow must request the permission on an explicit Connect" }
        check(totalCalls == connectCalls + 1) {
            "the only other requestLocalNetworkPermission() call must be the Request row onClick " +
                "(total=$totalCalls, connectNow=$connectCalls)"
        }
        // No raw exception text or logging anywhere in the screen.
        screen shouldNotContainSource """\be\.message\b"""
        screen shouldNotContainSource """\b(Log\.|logcat\(|xLogE\(|xLog\(|println\()"""

        // Copy explains the platform contract, app-wide scope, loopback/public exemption, direct
        // LAN source URLs and fail-closed background/on-demand behavior; no endpoint/credentials.
        val base = stringValues("base")
        val failure = base.getValue("vpn_failure_local_network_permission_required")
        for (term in listOf("Local network access", "Nearby devices", "Settings")) {
            check(term in failure) { "permission failure copy must mention $term: $failure" }
        }
        check('%' !in failure) { "permission failure copy must not carry format args: $failure" }
        val summary = base.getValue("vpn_local_network_permission_summary")
        for (term in listOf(
            "Android 17",
            "API 37",
            "Nearby devices",
            "app-wide",
            "LAN",
            ".local",
            "Loopback",
            "public",
            "fail closed",
            "without prompting",
            "direct LAN source URLs",
        )) {
            check(term in summary) { "local network summary must mention $term: $summary" }
        }
        val hint = base.getValue("vpn_local_network_permission_background_hint")
        for (term in listOf(
            "Connect",
            "Request permission",
            "fail closed",
            "without prompting",
            "Settings",
            "Nearby devices",
        )) {
            check(term in hint) { "background hint must mention $term: $hint" }
        }
        check(base.getValue("vpn_local_network_permission_granted").isNotBlank())
        check(base.getValue("vpn_local_network_permission_not_granted").isNotBlank())
        check(base.getValue("vpn_local_network_permission_not_required").isNotBlank())
    }

    @Test
    fun `the settings screen presents the required network, target, webview and limitation sections`() {
        val screen = app("komikun/vpn/ui/SettingsVpnScreen.kt")
        for (key in listOf(
            "vpn_network_info",
            "vpn_local_network_permission_title",
            "vpn_local_network_permission_summary",
            "vpn_local_network_permission_granted",
            "vpn_local_network_permission_not_granted",
            "vpn_local_network_permission_not_required",
            "vpn_local_network_permission_grant",
            "vpn_local_network_permission_open_settings",
            "vpn_local_network_permission_background_hint",
            "vpn_system_vpn_active_warning",
            "vpn_system_vpn_pause",
            "vpn_webview_tunneling",
            "vpn_webview_caveats",
            "vpn_compatibility_title",
            "vpn_webview_webrtc_mitigation",
            "vpn_webview_webrtc_mitigation_summary",
            "vpn_targets_info",
            "vpn_limitation_scope",
            "vpn_limitation_single_profile",
            "vpn_limitation_local_proxy",
            "vpn_limitation_dns",
            "vpn_limitation_ignored",
            "vpn_limitation_notification",
            "vpn_import_hint",
        )) {
            screen shouldContainSource key
        }
        // Info rows use the info widget (no 2-line title clipping of the long caveats).
        screen shouldContainSource """Preference\.PreferenceItem\.InfoPreference"""
        // DNS/MTU validation uses ConfigProcessor and saves through the controller.
        screen shouldContainSource """ConfigProcessor\.validateDnsOverride"""
        screen shouldContainSource """ConfigProcessor\.validateMtuOverride"""
    }

    @Test
    fun `the webview caveats and local proxy limitation describe the loopback HTTP relay without a SOCKS5 listener`() {
        val base = stringValues("base")
        for (key in listOf("vpn_webview_caveats", "vpn_limitation_local_proxy")) {
            val copy = base.getValue(key)
            check(copy.contains("HTTP relay")) {
                "$key must describe the loopback HTTP relay: $copy"
            }
            check(copy.contains("relay")) {
                "$key must mention the relay: $copy"
            }
            check(!copy.contains("SOCKS5 listener")) {
                "$key must not claim a SOCKS5 listener: $copy"
            }
            check(!copy.contains("unauthenticated SOCKS5")) {
                "$key must not describe an unauthenticated SOCKS5 endpoint: $copy"
            }
            // Honest residual exposure: a background grace release and local DoS contention.
            check(copy.contains("background")) {
                "$key must describe the background grace release: $copy"
            }
            check(copy.contains("DoS")) {
                "$key must mention residual local DoS contention: $copy"
            }
            check(copy.contains("capped")) {
                "$key must describe the connection cap: $copy"
            }
        }
        // The global override/relay lifetime is only claimed after a successful apply, and the
        // unsupported/unapplied extension WebView caveat must stay explicit.
        val caveats = base.getValue("vpn_webview_caveats")
        check(caveats.contains("PROXY_OVERRIDE")) {
            "vpn_webview_caveats must scope unsupported WebView behavior to PROXY_OVERRIDE: $caveats"
        }
        check(caveats.contains("may load directly")) {
            "vpn_webview_caveats must say unmanaged extension WebViews may load directly: $caveats"
        }
        check(base.getValue("vpn_limitation_local_proxy").contains("after a successful apply")) {
            "vpn_limitation_local_proxy must qualify the relay lifetime by a successful apply"
        }
    }

    @Test
    fun `the notification strings cover all tunnel phases without revoked or raw failure text`() {
        val phases = core("core/vpn/src/main/java/komikun/vpn/tunnel/TunnelTypes.kt")
            .substringAfter("enum class TunnelPhase {")
            .substringBefore("\n}")
            .let { block ->
                Regex("""^\s*([A-Z][A-Z0-9_]*),""", RegexOption.MULTILINE)
                    .findAll(block)
                    .map { it.groupValues[1] }
                    .toList()
            }
        check(phases.isNotEmpty()) { "could not parse TunnelPhase" }
        val strings = app("komikun/vpn/AndroidVpnNotificationStrings.kt")
        for (phase in phases) {
            strings shouldContainSource
                """TunnelPhase\.$phase\s*->\s*context\.stringResource\(KUNMR\.strings\.vpn_notification_title_"""
            if (phase == "UP") {
                // UP selects between the with-profile and plain text; both keys must be mapped.
                strings shouldContainSource """TunnelPhase\.UP\s*->[\s\S]{0,400}vpn_notification_text_up_profile"""
                strings shouldContainSource """vpn_notification_text_up"""
            } else {
                strings shouldContainSource
                    """TunnelPhase\.$phase\s*->\s*context\.stringResource\(KUNMR\.strings\.vpn_notification_text_"""
            }
        }
        strings shouldNotContainSource """REVOKED"""
        strings shouldNotContainSource """stringResource\([^)]*failureMessage"""
    }

    @Test
    fun `every vpn string used exists in base and translated locales with placeholder parity and obsolete keys removed`() {
        val used = usedVpnKeys()
        check(used.size >= 120) {
            "expected the vpn ui to use at least 120 KUNMR keys, found ${used.size}"
        }
        val baseValues = stringValues("base")
        val baseVpn = baseValues.filterKeys { isVpnKey(it) }
        // Obsolete keys from the old OS-VpnService/foreign-VPN/per-source-profile design must be gone.
        val obsolete = listOf(
            "vpn_notification_title_revoked", "vpn_notification_text_revoked",
            "vpn_status_revoked", "vpn_failure_consent", "vpn_failure_foreign_confirm",
            "vpn_failure_foreign_only_if_none", "vpn_failure_revoked",
            "vpn_failure_direct_transport_blocked", "vpn_failure_webview_tunnel",
            "vpn_failure_physical_network",
            "vpn_foreign_policy", "vpn_foreign_policy_summary", "vpn_foreign_policy_confirm",
            "vpn_foreign_policy_only_if_none", "vpn_foreign_policy_replace_always",
            "vpn_foreign_confirm_title", "vpn_foreign_confirm_message",
            "vpn_limitation_slot", "vpn_limitation_kill_switch",
            "vpn_source_profile", "vpn_source_profile_summary", "vpn_source_profile_none",
            "vpn_source_profile_mismatch", "vpn_source_no_profiles",
            "vpn_source_mode_inherit", "vpn_source_mode_tunnel",
        )
        for (key in obsolete) {
            check(key !in baseValues) { "obsolete VPN string still exists in base: $key" }
        }
        val baseRaw = localeFile("base").readText()
        for (phrase in listOf(
            "Another VPN app took over",
            "VPN permission was not granted",
            "Replace another VPN",
            "single VPN slot of the system",
        )) {
            check(phrase !in baseRaw) { "obsolete old-design copy still in base: $phrase" }
        }

        val placeholders = Regex("""%(\d+[$])?[sd]""")
        for (locale in listOf("base", "ja", "zh-rCN", "zh-rTW", "ko")) {
            val elements = stringElements(locale)
            val named = elements.map { it.getAttribute("name") }.filter { it.isNotEmpty() }
            val duplicated = named.groupingBy { it }.eachCount().filterValues { it > 1 }
            check(duplicated.isEmpty()) { "duplicate string names in $locale: ${duplicated.keys}" }
            val values = stringValues(locale)
            val missingUsed = used.filterNot { it in values }.sorted()
            if (missingUsed.isNotEmpty()) {
                fail("the $locale locale is missing keys the vpn ui uses: $missingUsed")
            }
            val vpnKeys = values.keys.filter { isVpnKey(it) }.toSet()
            val missingVpn = baseVpn.keys.filterNot { it in vpnKeys }.sorted()
            val extraVpn = vpnKeys.filterNot { it in baseVpn }.sorted()
            check(missingVpn.isEmpty()) { "the $locale locale is missing VPN keys: $missingVpn" }
            check(extraVpn.isEmpty()) { "the $locale locale has extra VPN keys not in base: $extraVpn" }
            for ((key, baseText) in baseVpn) {
                val translated = values.getValue(key)
                val expected = placeholders.findAll(baseText).map { it.value }.toSet()
                val actual = placeholders.findAll(translated).map { it.value }.toSet()
                check(expected == actual) {
                    "placeholder mismatch for $key in $locale: base=$expected, $locale=$actual"
                }
                check(translated.isNotBlank()) { "$key is blank in $locale" }
            }
        }
    }

    private fun functionBody(source: String, signature: String): String {
        val start = source.indexOf(signature)
        check(start >= 0) { "missing declaration: $signature" }
        val open = source.indexOf('{', start)
        check(open > start) { "no block for: $signature" }
        return balancedBlock(source, open)
    }

    private fun effectBodies(source: String, marker: String): List<String> {
        val bodies = mutableListOf<String>()
        val regex = Regex("""(?<![A-Za-z0-9_])$marker\s*\(""")
        var searchFrom = 0
        while (true) {
            val match = regex.find(source, searchFrom) ?: break
            val parenOpen = source.indexOf('(', match.range.first)
            val parenClose = matchingDelimiter(source, parenOpen, '(', ')')
            val braceOpen = source.indexOf('{', parenClose + 1)
            check(braceOpen >= 0) { "missing { after $marker(...)" }
            bodies += balancedBlock(source, braceOpen)
            searchFrom = match.range.last + 1
        }
        return bodies
    }

    private fun matchingDelimiter(source: String, open: Int, openChar: Char, closeChar: Char): Int {
        var depth = 0
        for (i in open until source.length) {
            when (source[i]) {
                openChar -> depth++
                closeChar -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        error("unterminated $openChar starting at $open")
    }

    private fun balancedBlock(source: String, open: Int): String {
        val close = matchingDelimiter(source, open, '{', '}')
        return source.substring(open, close + 1)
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
