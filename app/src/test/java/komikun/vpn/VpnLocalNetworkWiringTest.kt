// SPDX-License-Identifier: Apache-2.0
package komikun.vpn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.fail
import java.io.File

/**
 * Source-level wiring guards for Android Local Network Protection (API 37 + targetSdk 37) on
 * the app side: the manifest/targetSdk half of the enforcement decision, the app never
 * re-implements loopback gating itself, no background/interceptor path ever launches a
 * permission prompt, and the controller/settings screen wire state, best-effort refresh, the
 * permission launcher, Settings link and the single post-grant retry.
 *
 * Core invariants (pre-start/resolution/runtime mapping/host forwarding) are canonical in
 * :core:vpn's LocalNetworkProtectionWiringTest; behaviour lives in :core:vpn's
 * LocalNetworkPolicyTest / VpnTunnelManagerTest and in device validation.
 */
class VpnLocalNetworkWiringTest {

    private fun app(path: String): String = File("src/main/java/$path").readText()

    private fun core(path: String): String = File("../core/vpn/src/main/java/$path").readText()

    @Test
    fun `app manifest targetSdk and loopback paths wire local network protection`() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        manifest shouldContain """android\.permission\.ACCESS_LOCAL_NETWORK"""
        manifest shouldNotContain """android\.permission\.USE_LOOPBACK_INTERFACE"""

        // Target SDK 37 is the app half of the LNP enforcement decision (LocalNetworkPolicy
        // requires both platform API >= 37 and targetSdk >= 37).
        val androidConfig =
            File("../buildSrc/src/main/kotlin/mihon/buildlogic/AndroidConfig.kt").readText()
        androidConfig shouldContain """const\s+val\s+TARGET_SDK\s*=\s*37\b"""

        // Loopback is exempt from LNP: the app never re-implements endpoint classification
        // (loopback/public exemption lives in :core:vpn's LocalNetworkPolicy). Only the settings
        // screen names the platform permission, for the launcher.
        val appSources = File("src/main/java/komikun/vpn").walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .toList()
        check(appSources.isNotEmpty()) { "no app vpn sources were scanned" }
        for (file in appSources) {
            if (file.name == "SettingsVpnScreen.kt") continue
            file.readText() shouldNotContain
                """ACCESS_LOCAL_NETWORK|LocalNetworkPolicy|isLoopbackHost|USE_LOOPBACK_INTERFACE"""
        }
    }

    @Test
    fun `background and interceptor paths never launch a permission prompt`() {
        // The permission prompt exists only in the settings screen (user-initiated Connect tap
        // or explicit Request action). Host/manager/runtime/interceptors/controller never prompt.
        val nonPromptCore = listOf(
            "komikun/vpn/android/VpnHost.kt",
            "komikun/vpn/android/WgTunnelRuntime.kt",
            "komikun/vpn/android/AndroidVpnEnvironment.kt",
            "komikun/vpn/android/AndroidWebViewProxyDriver.kt",
            "komikun/vpn/tunnel/VpnTunnelManager.kt",
            "komikun/vpn/relay/LoopbackHttpRelay.kt",
            "komikun/vpn/tunnel/HttpProxyProbe.kt",
            "komikun/vpn/tunnel/ProxyEndpointStore.kt",
            "komikun/vpn/tunnel/HostResolver.kt",
            "komikun/vpn/routing/KunRoutedClientFactory.kt",
            "komikun/vpn/routing/KunTunnelLeaseInterceptor.kt",
            "komikun/vpn/routing/KunDirectRouteGuardInterceptor.kt",
            "komikun/vpn/routing/WebViewProxySessionManager.kt",
        )
        for (path in nonPromptCore) {
            core(path) shouldNotContain
                """ActivityResultContracts|rememberLauncherForActivityResult|requestPermissions\(|ACCESS_LOCAL_NETWORK"""
        }
        val nonPromptApp = listOf(
            "komikun/vpn/VpnController.kt",
            "komikun/vpn/webview/VpnWebViewGate.kt",
            "komikun/vpn/AndroidVpnNotificationStrings.kt",
            "komikun/vpn/ui/VpnSourceSection.kt",
        )
        for (path in nonPromptApp) {
            app(path) shouldNotContain
                """ActivityResultContracts|rememberLauncherForActivityResult|requestPermissions\(|ACCESS_LOCAL_NETWORK"""
        }

        // Across the whole VPN surface only the settings screen requests the permission.
        val roots = listOf(
            File("../core/vpn/src/main/java/komikun/vpn"),
            File("src/main/java/komikun/vpn"),
        )
        val requesters = roots
            .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
            .filter { "ActivityResultContracts.RequestPermission" in it.readText() }
            .map { it.name }
            .sorted()
        assertEquals(listOf("SettingsVpnScreen.kt"), requesters) {
            "only SettingsVpnScreen may use ActivityResultContracts.RequestPermission: $requesters"
        }
    }

    @Test
    fun `controller forwards state and best-effort refresh and the screen wires launcher settings link and retry`() {
        val controller = app("komikun/vpn/VpnController.kt")
        controller shouldContain
            """fun\s+localNetworkPermissionState\(\):\s*LocalNetworkPermissionState\s*=\s*host\.localNetworkPermissionState\(\)"""
        val refresh = functionBody(controller, "suspend fun refreshLocalNetworkPermission()")
        refresh shouldContain """withContext\(Dispatchers\.IO \+ NonCancellable\)"""
        refresh shouldContain """host\.refreshLocalNetworkPermission\(\)"""
        // Best effort: a long transition can refuse the refresh (TUNNEL_SWITCHING); swallow it
        // without logging or surfacing raw text so the UI callback never crashes.
        refresh shouldContain """catch\s*\(_:\s*VpnException\)"""
        refresh shouldContain """catch\s*\(_:\s*Exception\)"""
        refresh shouldNotContain """\be\.message\b|\b(Log\.|logcat\(|xLogE\(|xLog\(|println\()"""
        controller shouldNotContain
            """ActivityResultContracts|rememberLauncherForActivityResult|requestPermissions\(|ACCESS_LOCAL_NETWORK"""

        val screen = app("komikun/vpn/ui/SettingsVpnScreen.kt")
        screen shouldContain """ActivityResultContracts\.RequestPermission\(\)"""
        screen shouldContain """Manifest\.permission\.ACCESS_LOCAL_NETWORK"""
        screen shouldContain """Intent\(Settings\.ACTION_APPLICATION_DETAILS_SETTINGS\)"""
        screen shouldContain """Uri\.fromParts\("package",\s*context\.packageName,\s*null\)"""
        screen shouldContain """startActivityOrToast\(appDetailsIntent\)"""
        screen shouldContain """DisposableEffect\(lifecycleOwner\.lifecycle,\s*controller\)"""
        screen shouldContain """DefaultLifecycleObserver"""

        // Both lifecycle and launcher refresh call sites are guarded so a refused refresh can
        // never crash the screen, while the state read still runs afterwards.
        val onResume = functionBody(screen, "override fun onResume(owner: LifecycleOwner)")
        onResume shouldContain """runCatching\s*\{\s*controller\.refreshLocalNetworkPermission\(\)\s*\}"""
        onResume shouldContain """localNetworkPermissionState\s*=\s*controller\.localNetworkPermissionState\(\)"""
        val callback = functionBody(
            screen,
            "val localNetworkPermissionLauncher = rememberLauncherForActivityResult(",
        )
        callback shouldContain """runCatching\s*\{\s*controller\.refreshLocalNetworkPermission\(\)\s*\}"""
        callback shouldContain """localNetworkPermissionState\s*=\s*controller\.localNetworkPermissionState\(\)"""

        // Pending-connect retry survives rotation, is replayed exactly once after a grant, and
        // the post-grant replay may not prompt again (no permission loop). Denial clears it.
        screen shouldContain
            """pendingConnectAfterPermission\s+by\s+rememberSaveable\s*\{\s*mutableStateOf\(false\)\s*\}"""
        val connectBody = functionBody(screen, "fun connectNow(")
        screen shouldContain """fun connectNow\(allowPermissionRequest:\s*Boolean\s*=\s*true\)"""
        connectBody shouldContain
            """if\s*\(allowPermissionRequest\)\s*\{[\s\S]{0,400}pendingConnectAfterPermission\s*=\s*true[\s\S]{0,200}requestLocalNetworkPermission\(\)"""
        callback shouldContain
            """if\s*\(pendingConnectAfterPermission\)\s*\{[\s\S]{0,200}pendingConnectAfterPermission\s*=\s*false[\s\S]{0,400}connectNow\(allowPermissionRequest\s*=\s*false\)"""
        callback shouldContain
            """else\s*\{[\s\S]{0,400}pendingConnectAfterPermission\s*=\s*false[\s\S]{0,300}failureMessage\(VpnFailure\.LOCAL_NETWORK_PERMISSION_REQUIRED\)"""

        // No composition/background auto-prompt: no LaunchedEffect or DisposableEffect reaches
        // the permission launcher or contract, and the only request call sites are the explicit
        // Connect path plus the always-visible Request row.
        for (body in effectBodies(screen, "LaunchedEffect") + effectBodies(screen, "DisposableEffect")) {
            body shouldNotContain
                """localNetworkPermissionLauncher|requestLocalNetworkPermission|ACCESS_LOCAL_NETWORK|RequestPermission"""
        }
        val launcherAssignment = functionBody(screen, "requestLocalNetworkPermission = {")
        launcherAssignment shouldContain
            """localNetworkPermissionLauncher\.launch\(Manifest\.permission\.ACCESS_LOCAL_NETWORK\)"""
        val connectCalls = Regex("""requestLocalNetworkPermission\(\)""").findAll(connectBody).count()
        val totalCalls = Regex("""requestLocalNetworkPermission\(\)""").findAll(screen).count()
        check(connectCalls >= 1) { "connectNow must request the permission on an explicit Connect" }
        check(totalCalls == connectCalls + 1) {
            "the only other requestLocalNetworkPermission() call must be the Request row onClick " +
                "(total=$totalCalls, connectNow=$connectCalls)"
        }
        screen shouldNotContain """\be\.message\b"""
        screen shouldNotContain """\b(Log\.|logcat\(|xLogE\(|xLog\(|println\()"""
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

    private infix fun String.shouldContain(pattern: String) {
        if (!Regex(pattern).containsMatchIn(this)) {
            fail("expected the source to contain /$pattern/")
        }
    }

    private infix fun String.shouldNotContain(pattern: String) {
        if (Regex(pattern).containsMatchIn(this)) {
            fail("expected the source not to match /$pattern/")
        }
    }
}
