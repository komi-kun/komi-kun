// SPDX-License-Identifier: Apache-2.0
package komikun.vpn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.fail
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Source-level wiring checks for the app-level integration of the in-app VPN feature
 * (:core:vpn): the routing provider is installed once from the main process before any client
 * exists, the controller wires the host to the app's DoH provider and exposes the v1 API, the
 * backup/sync exclusion sits at the single export funnel and on every restore path, the manifest
 * strips the WG Tunnel backend's VpnService components while keeping the special-use service
 * permission, the removed TUN-era keep rules are gone, and Coil uses a dynamic Call.Factory
 * instead of a cached client. The runtime behaviour lives in :core:vpn's own tests and in
 * VpnBackupExclusionTest; these guards pin the wiring only.
 */
class VpnAppWiringTest {

    // Paths are relative to the app module's working directory.
    private fun app(path: String): String = File("src/main/java/$path").readText()

    @Test
    fun `the routing provider is installed once from the main process only`() {
        val source = app("eu/kanade/tachiyomi/App.kt")
        // The API 28+ getProcessName() check used to fall back to `true` on API 26/27; the
        // detector resolves the real process there and fails closed for secondary processes.
        source shouldContainSource """MainProcessDetector\.isMainProcess\(packageName\)"""
        source shouldNotContainSource """packageName\s*==\s*getProcessName\(\)"""
        source shouldNotContainSource """else\s*\{\s*true\s*\}"""
        source shouldContainSource
            """if\s*\(isMainProcess\)\s*\{\s*graph\.vpnController\.installRouting\(\)\s*\}"""
        // Installation happens after member injection (the graph must exist) and before any
        // Injekt import / client creation.
        val injectAt = source.indexOf("graph.inject(this)")
        val installAt = source.indexOf("graph.vpnController.installRouting()")
        val firstInjektImport = source.indexOf("Injekt.importModule(")
        check(injectAt >= 0) { "missing graph.inject(this) in App.onCreate" }
        check(firstInjektImport >= 0) { "missing Injekt.importModule( in App.onCreate" }
        check(installAt > injectAt) { "installRouting() must run after graph.inject(this)" }
        check(installAt < firstInjektImport) { "installRouting() must run before Injekt.importModule(" }
        // The controller is touched only inside the main-process guard, so a secondary process
        // never constructs a VpnHost.
        assertEquals(1, Regex("""graph\.vpnController""").findAll(source).count())

        val controller = app("komikun/vpn/VpnController.kt")
        controller shouldContainSource """fun\s+installRouting\(\)\s*\{\s*host\.installRouting\(\)"""

        val graph = app("mihon/app/di/AppGraph.kt")
        graph shouldContainSource """import\s+komikun\.vpn\.VpnController"""
        graph shouldContainSource """val\s+vpnController:\s*VpnController"""
    }

    @Test
    fun `the controller wires the host with the app DoH provider and exposes the v1 API`() {
        val controller = app("komikun/vpn/VpnController.kt")
        controller shouldContainSource """@SingleIn\(AppScope::class\)\s*@Inject\s*class\s+VpnController\("""
        controller shouldContainSource """context:\s*Context"""
        controller shouldContainSource """preferenceStore:\s*PreferenceStore"""
        controller shouldContainSource """@AppCoroutineScope\s+appScope:\s*CoroutineScope"""
        controller shouldContainSource """networkPreferences:\s*NetworkPreferences"""

        // The host receives the app's DoH selection (never the feature's own copy) and the
        // application coroutine scope, so a start-time config build honours the network setting.
        controller shouldContainSource
            """val\s+host:\s+VpnHost\s*=\s*VpnHost\([\s\S]*?AndroidVpnNotificationStrings\(context\)[\s\S]*?dohProviderId\s*=\s*\{\s*networkPreferences\.dohProvider\.get\(\)\s*\}[\s\S]*?appScope\s*=\s*appScope"""
        controller shouldContainSource """val\s+preferences:\s+VpnPreferences\s*=\s*host\.preferences"""
        controller shouldContainSource """val\s+profiles:\s+VpnProfileRepository\s*=\s*host\.profiles"""
        controller shouldContainSource """val\s+manager:\s+VpnTunnelManager\s*=\s*host\.manager"""
        controller shouldContainSource """val\s+state:\s+StateFlow<VpnTunnelState>\s*=\s*manager\.state"""
        controller shouldContainSource """val\s+routeGeneration:\s+StateFlow<Long>\s*=\s*host\.routeGeneration"""
        controller shouldContainSource
            """val\s+sourceRouteGeneration:\s+StateFlow<Long>\s*=\s*host\.sourceRouteGeneration"""
        controller shouldContainSource
            """val\s+systemVpnActive:\s+StateFlow<Boolean>\s*=\s*host\.systemVpnActive"""
        controller shouldContainSource
            """val\s+proxyEndpoint:\s+StateFlow<ProxyEndpoint\?>\s*=\s*host\.proxyEndpoint"""

        val functions = listOf(
            "installRouting", "connect", "disconnect", "setEnabled", "selectActiveProfile",
            "deleteProfile", "renameProfile", "importConfig", "listProfiles", "isProfileReadable",
            "activeProfileId", "sourceMode", "setSourceMode", "isTargetTunnelEnabled",
            "setTargetTunnelEnabled", "webViewTunneling", "setWebViewTunneling", "webRtcMitigation",
            "setWebRtcMitigation", "sourceWebRtcMitigation", "setSourceWebRtcMitigation",
            "isWebRtcMitigationEnabled", "setDnsOverride",
            "setMtuOverride", "setSystemVpnPolicy", "setOnDemand", "setIdleTimeoutSeconds",
            "setMinHoldSeconds", "localNetworkPermissionState", "refreshLocalNetworkPermission",
        )
        for (name in functions) {
            controller shouldContainSource """fun\s+$name\s*\("""
        }
        for (name in listOf(
            "connect",
            "disconnect",
            "setEnabled",
            "selectActiveProfile",
            "deleteProfile",
            "setWebViewTunneling",
            "setDnsOverride",
            "setMtuOverride",
            "setSystemVpnPolicy",
            "refreshLocalNetworkPermission",
        )) {
            controller shouldContainSource """suspend\s+fun\s+$name\s*\("""
            // UI calls from rememberCoroutineScope() (Main): every suspend manager/repository
            // operation runs on Dispatchers.IO and is NonCancellable, so a cancelled screen scope
            // can never stop between persisting a preference and applying its manager/host effect.
            val body = functionBody(controller, "suspend fun $name(")
            body shouldContainSource """withContext\(Dispatchers\.IO \+ NonCancellable\)"""
            body shouldNotContainSource """withContext\(Dispatchers\.IO\)"""
        }
        controller shouldContainSource """import\s+kotlinx\.coroutines\.NonCancellable"""
        controller shouldNotContainSource """withContext\(Dispatchers\.IO\)"""

        // Local Network Protection state is read non-suspendingly from the host and refreshed
        // off the main thread under NonCancellable; the refresh is best effort (a long transition
        // can refuse it) and the controller never prompts or logs by itself.
        controller shouldContainSource
            """fun\s+localNetworkPermissionState\(\):\s*LocalNetworkPermissionState\s*=\s*host\.localNetworkPermissionState\(\)"""
        val refreshLocalNetwork = functionBody(controller, "suspend fun refreshLocalNetworkPermission()")
        refreshLocalNetwork shouldContainSource """withContext\(Dispatchers\.IO \+ NonCancellable\)"""
        refreshLocalNetwork shouldContainSource """host\.refreshLocalNetworkPermission\(\)"""
        refreshLocalNetwork shouldContainSource """catch\s*\(_:\s*VpnException\)|catch\s*\(_:\s*Exception\)|runCatching"""
        refreshLocalNetwork shouldNotContainSource
            """\be\.message\b|\b(Log\.|logcat\(|xLogE\(|xLog\(|println\()"""
        controller shouldNotContainSource
            """RequestPermission|rememberLauncherForActivityResult|ACCESS_LOCAL_NETWORK"""

        // No system-consent / foreign-VPN / VPN-service flow survives from the TUN era.
        controller shouldNotContainSource
            """android\.net\.VpnService|VpnService\.prepare\s*\(|consentIntent|userConfirmedForeignReplace|FOREIGN_VPN"""
    }

    @Test
    fun `webview lease errors preserve typed failure codes across the host adapter and session manager`() {
        val host = File("../core/vpn/src/main/java/komikun/vpn/android/VpnHost.kt").readText()
        host shouldContainSource
            """override\s+suspend\s+fun\s+acquireLease\(sourceId:\s*Long\?\):\s*KunLease\s*=\s*try\s*\{[\s\S]{0,250}catch\s*\(e:\s*VpnException\)\s*\{\s*throw\s+e\.toKunRouteException\(\)\s*\}"""
        val manager =
            File("../core/vpn/src/main/java/komikun/vpn/routing/WebViewProxySessionManager.kt").readText()
        manager shouldContainSource
            """catch\s*\(e:\s*KunRouteException\)\s*\{\s*throw\s+e\s*\}\s*catch\s*\(e:\s*VpnException\)\s*\{\s*throw\s+KunRouteException\(e\.message\s*\?:\s*e\.failure\.name,\s*e\.failure\.name,\s*e\)\s*\}"""
        manager shouldContainSource """VpnFailure\.TUNNEL_ERROR\.name"""
    }

    @Test
    fun `route-affecting preferences persist first and notify the routing generations`() {
        val controller = app("komikun/vpn/VpnController.kt")

        val setEnabled = functionBody(controller, "suspend fun setEnabled(enabled: Boolean)")
        setEnabled shouldContainSource """preferences\.setEnabled\(enabled\)"""
        setEnabled shouldContainSource """manager\.onFeatureEnabled\(\)"""
        setEnabled shouldContainSource """manager\.onFeatureDisabled\(\)"""
        setEnabled shouldContainSource
            """host\.notifyRoutingPolicyChanged\(affectsSources\s*=\s*true\)"""
        setEnabled shouldContainSource """host\.syncWebViewGlobalMode\(\)"""
        check(
            setEnabled.indexOf("preferences.setEnabled(enabled)") <
                setEnabled.indexOf("manager.onFeatureEnabled()"),
        ) { "setEnabled must persist the switch before telling the manager" }
        check(
            setEnabled.indexOf("host.syncWebViewGlobalMode()") <
                setEnabled.indexOf("host.notifyRoutingPolicyChanged"),
        ) { "setEnabled must await the global WebView mode before notifying routing" }

        val setSourceMode = functionBody(controller, "fun setSourceMode(sourceId: Long, mode: SourceVpnMode)")
        setSourceMode shouldContainSource """preferences\.setSourceMode\(sourceId,\s*mode\)"""
        setSourceMode shouldContainSource
            """host\.notifyRoutingPolicyChanged\(affectsSources\s*=\s*true\)"""

        val setTarget = functionBody(controller, "fun setTargetTunnelEnabled(target: KunRouteTarget, enabled: Boolean)")
        setTarget shouldContainSource """preferences\.setTargetTunnelEnabled\(target,\s*enabled\)"""
        setTarget shouldContainSource
            """host\.notifyRoutingPolicyChanged\(affectsSources\s*=\s*false\)"""

        val setWebView = functionBody(controller, "suspend fun setWebViewTunneling(enabled: Boolean)")
        setWebView shouldContainSource """preferences\.setWebViewTunneling\(enabled\)"""
        setWebView shouldContainSource """host\.syncWebViewGlobalMode\(\)"""
        setWebView shouldContainSource
            """host\.notifyRoutingPolicyChanged\(affectsSources\s*=\s*false\)"""
        check(
            setWebView.indexOf("preferences.setWebViewTunneling(enabled)") <
                setWebView.indexOf("host.syncWebViewGlobalMode()"),
        ) { "setWebViewTunneling must persist before syncing the global WebView mode" }

        // WebRTC mitigation is a compatibility setting, not a route: it persists but never
        // bumps routing generations or evicts clients.
        val setWebRtc = functionBody(controller, "fun setWebRtcMitigation(enabled: Boolean)")
        setWebRtc shouldContainSource """preferences\.setWebRtcMitigation\(enabled\)"""
        setWebRtc shouldNotContainSource """notifyRoutingPolicyChanged|withContext|suspend"""
        val setSourceWebRtc = functionBody(
            controller,
            "fun setSourceWebRtcMitigation(sourceId: Long, mode: SourceWebRtcMitigation)",
        )
        setSourceWebRtc shouldContainSource """preferences\.setSourceWebRtcMitigation\(sourceId,\s*mode\)"""
        setSourceWebRtc shouldNotContainSource """notifyRoutingPolicyChanged|withContext|suspend"""
        controller shouldContainSource
            """fun\s+webRtcMitigation\(\):\s*Boolean\s*=\s*preferences\.isWebRtcMitigationEnabled\(\)"""
        controller shouldContainSource
            """fun\s+sourceWebRtcMitigation\(sourceId:\s*Long\):\s*SourceWebRtcMitigation\s*=\s*preferences\.sourceWebRtcMitigation\(sourceId\)"""
        controller shouldContainSource
            """fun\s+isWebRtcMitigationEnabled\(sourceId:\s*Long\?\):\s*Boolean\s*=\s*preferences\.isWebRtcMitigationEnabled\(sourceId\)"""

        val setDns = functionBody(controller, "suspend fun setDnsOverride(value: String)")
        setDns shouldContainSource """preferences\.dnsOverride\.set\(value\.trim\(\)\)"""
        setDns shouldContainSource """manager\.onProfileConfigChanged\(\)"""

        val setMtu = functionBody(controller, "suspend fun setMtuOverride(value: Int)")
        setMtu shouldContainSource """preferences\.setMtuOverride\(value\)"""
        setMtu shouldContainSource """manager\.onProfileConfigChanged\(\)"""

        val setSystemVpn = functionBody(controller, "suspend fun setSystemVpnPolicy(policy: SystemVpnPolicy)")
        setSystemVpn shouldContainSource """preferences\.setSystemVpnPolicy\(policy\)"""
        setSystemVpn shouldContainSource """manager\.onSystemVpnChanged\(systemVpnActive\.value\)"""
    }

    @Test
    fun `backup drops the vpn prefix at the single export funnel`() {
        val source = app("eu/kanade/tachiyomi/data/backup/create/creators/PreferenceBackupCreator.kt")
        source shouldContainSource
            """\.filterKeys\s*\{\s*!Preference\.isAppState\(it\)\s*&&\s*!it\.startsWith\(VpnPreferences\.KEY_PREFIX\)\s*\}"""
        // The drop must run before the payload entries are built — every export path funnels
        // through toBackupPreferences().
        check(source.indexOf("filterKeys") < source.indexOf(".mapNotNull")) {
            "the vpn filter must run before the payload mapping"
        }

        // Sync filter/merge/diff paths drop the same prefix, not only the backup export funnel.
        val backupCreator = app("eu/kanade/tachiyomi/data/backup/create/BackupCreator.kt")
        backupCreator shouldContainSource
            """key\.startsWith\(VpnPreferences\.KEY_PREFIX\)\s*->\s*false"""
        val syncService = app("eu/kanade/tachiyomi/data/sync/service/SyncService.kt")
        syncService shouldContainSource """filterNot\s*\{\s*it\.key\.startsWith\(VpnPreferences\.KEY_PREFIX\)\s*\}"""

        // WgTunnelRuntime re-checks readiness after the probe before publishing readyGeneration.
        val runtime = File("../core/vpn/src/main/java/komikun/vpn/android/WgTunnelRuntime.kt").readText()
        runtime shouldContainSource """TunnelReadinessPolicy\.isReady\(backend\.status\.value\.activeTunnels"""
        check(
            runtime.indexOf("startAttempt(resolvedSpec, endpoint)") <
                runtime.indexOf("TunnelReadinessPolicy.isReady(backend.status.value.activeTunnels"),
        ) { "the post-probe readiness re-check must follow startAttempt" }
    }

    @Test
    fun `restore drops the vpn prefix unconditionally on every path`() {
        val source = app("eu/kanade/tachiyomi/data/backup/restore/restorers/PreferenceRestorer.kt")
        // Exactly `if (key.startsWith(...))` — gating it on isAppPreferences would let a
        // source-settings restore smuggle the keys back in.
        source shouldContainSource
            """if\s*\(key\.startsWith\(VpnPreferences\.KEY_PREFIX\)\)\s*return@forEach"""
        // The skip sits before the value writes, and restoreApp/restoreSourceTitleFilters both
        // route through restorePreferences, so one check covers every restore path.
        check(
            source.indexOf("key.startsWith(VpnPreferences.KEY_PREFIX)") <
                source.indexOf("when (value)"),
        ) { "the vpn skip must run before the payload is applied" }
    }

    @Test
    fun `webview traffic uses the loopback relay to the authenticated HTTP-only tunnel listener`() {
        val runtime = File("../core/vpn/src/main/java/komikun/vpn/android/WgTunnelRuntime.kt").readText()
        // WG Tunnel is configured with ONLY its authenticated HTTP proxy listener; the
        // unauthenticated SOCKS5 listener is disabled.
        runtime shouldContainSource """socks5\s*=\s*null"""
        runtime shouldNotContainSource """ProxyConfig\.Socks5"""
        runtime shouldContainSource """http\s*=\s*ProxyConfig\.Http\("""
        runtime shouldContainSource """username\s*=\s*endpoint\.username"""
        runtime shouldContainSource """password\s*=\s*endpoint\.password"""

        val driver = File("../core/vpn/src/main/java/komikun/vpn/android/AndroidWebViewProxyDriver.kt").readText()
        driver shouldContainSource """addProxyRule\("http://"""
        driver shouldNotContainSource """socks5"""

        val host = File("../core/vpn/src/main/java/komikun/vpn/android/VpnHost.kt").readText()
        host shouldContainSource """webViewRelay\s*=\s*LoopbackHttpRelay\("""
        host shouldContainSource """endpointProvider\s*=\s*\{\s*endpointStore\.currentOrNull\(\)\s*\}"""
        host shouldContainSource """relay\s*=\s*webViewRelay"""
        // Global-only WebView routing: a tunnel stop never stops the relay or clears the
        // override; only deactivation does. There is no per-tunnel-stop relay teardown hook.
        host shouldNotContainSource """onTunnelStopped\(\)"""
        host shouldContainSource """webViewManager\.setGlobalMode\(active\)"""
        val close = functionBody(host, "override fun close()")
        val relayStopAt = close.indexOf("webViewRelay.stop()")
        val managerCloseAt = close.indexOf("manager.close()")
        val runtimeCloseAt = close.indexOf("runtime.close()")
        check(relayStopAt >= 0 && managerCloseAt > relayStopAt && runtimeCloseAt > managerCloseAt) {
            "VpnHost.close must clear the override and stop the relay before closing the manager/runtime"
        }
    }

    @Test
    fun `VpnHost installs the default proxy selector and owns a separate extension relay`() {
        val host = File("../core/vpn/src/main/java/komikun/vpn/android/VpnHost.kt").readText()

        val install = functionBody(host, "fun installRouting()")
        install shouldContainSource """KunNetworkRouting\.install\(this\)"""
        install shouldContainSource """KunDefaultProxySelector\.install\(defaultProxyDecisionProvider\)"""
        val uninstall = functionBody(host, "fun uninstallRouting()")
        uninstall shouldContainSource """KunNetworkRouting\.uninstall\(this\)"""
        uninstall shouldContainSource """KunDefaultProxySelector\.uninstall\(defaultProxyDecisionProvider\)"""
        uninstall shouldContainSource """extensionRelayManager\.deactivate\(\)"""

        // Only the seam installs the process default; the host never calls setDefault directly.
        host shouldNotContainSource """ProxySelector\s*\.\s*setDefault"""
        host shouldContainSource
            """defaultProxyDecisionProvider\s*=\s*KunDefaultProxyDecisionProvider\s*\{[\s\S]{0,200}extensionRelayManager\.decide\(uri\)"""
        host shouldContainSource
            """extensionRelay\s*=\s*LoopbackHttpRelay\([\s\S]{0,400}threadNamePrefix\s*=\s*"komikun-extension-relay""""
        host shouldContainSource """extensionRelayManager\s*=\s*ExtensionProxyRelayManager\(extensionRelay\)"""
        // Two independent LoopbackHttpRelay instances: the WebView relay and the extension relay.
        check(Regex("""LoopbackHttpRelay\(""").findAll(host).count() == 2) {
            "VpnHost must create a separate LoopbackHttpRelay for the extension selector"
        }
        // The extension snapshot only becomes proxy-capable when the feature is on, a profile
        // is active and the tunnel is UP for that profile (the pure wiring helper gates every
        // refresh on routing-installed/not-closed).
        host shouldContainSource
            """combine\([\s\S]{0,500}preferences\.enabled\.changes\(\)[\s\S]{0,200}preferences\.activeProfileId\.changes\(\)[\s\S]{0,120}managerInstance\.state"""
        // The collector re-reads the stored preferences on every trigger: the two preference
        // change flows are independent async listeners, so trusting the sibling flow's emitted
        // value can publish a stale featureEnabled=false while the feature is armed.
        host shouldContainSource
            """ExtensionProxyWiring\.state\([\s\S]{0,200}featureEnabled = preferences\.isEnabled\(\),[\s\S]{0,200}activeProfileId = preferences\.activeProfileId\.get\(\),[\s\S]{0,120}tunnelState = wiring\.state"""
        host shouldNotContainSource
            """featureEnabled = wiring\.enabled,[\s\S]{0,120}activeProfileId = wiring\.activeProfileId"""
        host shouldContainSource
            """ExtensionProxyWiring\.refreshIfActive\([\s\S]{0,160}routingInstalled = routingInstalled\.get\(\),[\s\S]{0,100}closed = closed\.get\(\)"""
        host shouldContainSource
            """extensionRelayManager\.refresh\([\s\S]{0,120}featureEnabled = state\.featureEnabled,[\s\S]{0,120}activeProfileId = state\.activeProfileId,[\s\S]{0,120}tunnelUpForActiveProfile = state\.tunnelUpForActiveProfile"""
        // Closing the host stops the extension relay before the manager/runtime close.
        val close = functionBody(host, "override fun close()")
        val extensionCloseAt = close.indexOf("extensionRelayManager.close()")
        val managerCloseAt = close.indexOf("manager.close()")
        val runtimeCloseAt = close.indexOf("runtime.close()")
        check(extensionCloseAt >= 0 && managerCloseAt > extensionCloseAt && runtimeCloseAt > managerCloseAt) {
            "VpnHost.close must close the extension relay before closing the manager/runtime"
        }
        // Weak pool registry extracted from the host and used for both pool classes.
        host shouldContainSource """private\s+val\s+directPools\s*=\s*WeakConnectionPoolRegistry\(\)"""
        host shouldContainSource """private\s+val\s+tunnelPools\s*=\s*WeakConnectionPoolRegistry\(\)"""
        host shouldNotContainSource """WeakHashMap"""
        host shouldNotContainSource """mutableListOf<WeakReference<ConnectionPool>>"""
    }

    @Test
    fun `the WebView relay binds only loopback on an ephemeral port`() {
        val relay = File("../core/vpn/src/main/java/komikun/vpn/relay/LoopbackHttpRelay.kt").readText()
        // NIO channel bound to the loopback literal with an OS-assigned ephemeral port and no
        // wildcard listener; its close wakes a blocked accept without any join in stop().
        relay shouldContainSource
            """ServerSocketChannel\.open\(\)[\s\S]{0,300}bind\(InetSocketAddress\(InetAddress\.getByName\(LOOPBACK_HOST\),\s*0\),\s*BACKLOG\)"""
        relay shouldContainSource """const\s+val\s+LOOPBACK_HOST:\s*String\s*=\s*"127\.0\.0\.1"""
        relay shouldNotContainSource """ServerSocket\(0\)|INADDR_ANY|0\.0\.0\.0"""
        relay shouldNotContainSource """HttpURLConnection|URLConnection|\.openConnection\s*\("""
    }

    @Test
    fun `the manifest removes WG Tunnel VpnService components and keeps the special-use permission`() {
        val manifest = File("src/main/AndroidManifest.xml")
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val document = factory.newDocumentBuilder().parse(manifest)
        val androidNs = "http://schemas.android.com/apk/res/android"
        val toolsNs = "http://schemas.android.com/tools"

        val permissionNodes = document.getElementsByTagName("uses-permission")
        val permissions = (0 until permissionNodes.length).map {
            (permissionNodes.item(it) as Element).getAttributeNS(androidNs, "name")
        }
        check("android.permission.FOREGROUND_SERVICE_SPECIAL_USE" in permissions) {
            "the manifest must declare FOREGROUND_SERVICE_SPECIAL_USE for TunnelService"
        }
        check("android.permission.BIND_VPN_SERVICE" !in permissions) {
            "the app must not declare BIND_VPN_SERVICE"
        }
        // Android 17+ Local Network Protection: the app explicitly owns ACCESS_LOCAL_NETWORK
        // (LAN peer endpoints / direct LAN source URLs). Loopback is exempt, so the loopback
        // interface permission must never be declared.
        check("android.permission.ACCESS_LOCAL_NETWORK" in permissions) {
            "the manifest must explicitly declare ACCESS_LOCAL_NETWORK for API 37 LNP"
        }
        check("android.permission.USE_LOOPBACK_INTERFACE" !in permissions) {
            "loopback is exempt from LNP; USE_LOOPBACK_INTERFACE must not be declared"
        }

        val application = document.getElementsByTagName("application").item(0) as Element
        val serviceNodes = application.getElementsByTagName("service")
        val services = (0 until serviceNodes.length).map { serviceNodes.item(it) as Element }
        fun serviceNode(name: String): String? = services
            .firstOrNull { it.getAttributeNS(androidNs, "name") == name }
            ?.getAttributeNS(toolsNs, "node")

        // The WG Tunnel backend AAR merges a BIND_VPN_SERVICE VpnService and its companion
        // foreground service; the userspace proxy never uses them, so both are removed.
        assertEquals("remove", serviceNode("com.wgtunnel.backend.service.VpnService"))
        assertEquals("remove", serviceNode("com.wgtunnel.backend.service.VpnCompanionService"))
        // TunnelService is declared by the AAR (specialUse + subtype property); the app must
        // not remove it.
        val tunnelService = serviceNode("com.wgtunnel.backend.service.TunnelService")
        check(tunnelService != "remove") { "TunnelService must stay as declared by the AAR" }

        // No app-declared VPN service may remain active.
        val activeVpnServices = services.filter { element ->
            val name = element.getAttributeNS(androidNs, "name")
            val removed = element.getAttributeNS(toolsNs, "node") == "remove"
            !removed && (name.startsWith("komikun.vpn.") || name.endsWith(".VpnService"))
        }
        check(activeVpnServices.isEmpty()) {
            "the app must not declare an active VPN service: " +
                activeVpnServices.joinToString { it.getAttributeNS(androidNs, "name") }
        }
    }

    @Test
    fun `the build declares the vpn module and the removed TUN-era keep rules are gone`() {
        // Target SDK 37 is the other half of the LNP enforcement decision (LocalNetworkPolicy
        // requires both platform API >= 37 and targetSdk >= 37).
        val androidConfig = File("../buildSrc/src/main/kotlin/mihon/buildlogic/AndroidConfig.kt").readText()
        androidConfig shouldContainSource """const\s+val\s+TARGET_SDK\s*=\s*37\b"""
        androidConfig shouldNotContainSource """const\s+val\s+TARGET_SDK\s*=\s*36\b"""

        val proguard = File("proguard-rules.pro").readText()
        // libwg-go / GoBackend are gone; WG Tunnel's AAR ships its own consumer ProGuard rules.
        proguard shouldNotContainSource
            """com\.wireguard|GoBackend|libwg-go|KunVpnService|AndroidTunnelRuntime|allowBypass"""

        val build = File("build.gradle.kts").readText()
        build shouldContainSource """implementation\(projects\.core\.vpn\)"""

        val settings = File("../settings.gradle.kts").readText()
        settings shouldContainSource """include\(":core:vpn"\)"""
    }

    @Test
    fun `Coil uses a dynamic app-default Call Factory instead of a cached client`() {
        val source = app("eu/kanade/tachiyomi/App.kt")
        source shouldContainSource
            """Call\.Factory\s*\{\s*request\s*->\s*networkHelper\.value\.client\.newCall\(request\)\s*\}"""
        // The old captured `lazy { networkHelper.value.client }` memoised one client for the
        // image loader's whole life; a routing-generation rollover would never reach it.
        source shouldNotContainSource """callFactoryLazy\s*=\s*lazy\s*\{\s*networkHelper\.value\.client\s*\}"""
        // Every Coil fetcher factory receives the dynamic factory (directly or via the
        // Lazy<Call.Factory> the fork-owned fetchers take).
        source shouldContainSource """OkHttpNetworkFetcherFactory\(callFactoryLazy::value\)"""
        source shouldContainSource """MangaCoverFetcher\.MangaCoverFactory\(callFactoryLazy,"""
        source shouldContainSource """MangaCoverFetcher\.MangaFactory\(callFactoryLazy,"""
        source shouldContainSource """MangaCoverFetcher\.ChapterThumbnailFactory\(callFactoryLazy,"""
        source shouldContainSource """PagePreviewFetcher\.Factory\(callFactoryLazy,"""
    }

    @Test
    fun `no app source references the OS VPN service or removed TUN APIs`() {
        val forbidden = Regex(
            """android\.net\.VpnService|VpnService\.prepare\s*\(|bindProcessToNetwork|KunVpnService|com\.wireguard|GoBackend""",
        )
        var scanned = 0
        File("src/main").walkTopDown()
            .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
            .forEach { file ->
                scanned++
                val hit = forbidden.find(file.readText())
                if (hit != null) {
                    fail("${file.path} references a removed OS-VPN/TUN API: ${hit.value}")
                }
            }
        check(scanned > 0) { "no app sources were scanned" }
    }

    @Test
    fun `webview routing is global-only and ignores per-source modes in the host and session lease`() {
        val routePolicy = File("../core/vpn/src/main/java/komikun/vpn/policy/RoutePolicy.kt").readText()
        routePolicy shouldContainSource
            """fun\s+resolveWebViewRoute\(\s*featureEnabled:\s*Boolean,\s*activeProfileId:\s*String,\s*webViewTunneling:\s*Boolean,?\s*\)"""
        routePolicy shouldNotContainSource
            """fun\s+resolveWebViewRoute\([^)]*sourceMode"""
        val webViewRouteBody = functionBody(routePolicy, "fun resolveWebViewRoute(")
        webViewRouteBody shouldContainSource """if\s*\(!webViewTunneling\)\s*return\s+RouteDecision\.Direct"""
        webViewRouteBody shouldContainSource """return\s+resolveAppRoute\(featureEnabled,\s*activeProfileId\)"""
        webViewRouteBody shouldNotContainSource """resolveSourceRoute|sourceMode"""

        val host = File("../core/vpn/src/main/java/komikun/vpn/android/VpnHost.kt").readText()
        val hostWebViewRoute = functionBody(host, "override fun webViewRoute(")
        hostWebViewRoute shouldNotContainSource """sourceMode|sourceId\s*!=\s*null"""
        hostWebViewRoute shouldContainSource """resolveWebViewRoute\([\s\S]{0,220}webViewTunneling\s*=\s*preferences\.isWebViewTunneling\(\)"""
        val acquireWebView = functionBody(host, "override suspend fun acquireWebViewSession(")
        acquireWebView shouldContainSource """webViewManager\.acquire\(null\)"""
        acquireWebView shouldNotContainSource """webViewManager\.acquire\(sourceId\)"""
        host shouldContainSource
            """acquireSessionLease\(KunSessionLeaseType\.WEBVIEW,\s*null\)"""
        host shouldNotContainSource
            """acquireSessionLease\(KunSessionLeaseType\.WEBVIEW,\s*sourceId\)"""
        // Startup restore and explicit enable/disable sync the global mode; enable/disable go
        // through one mutex reading persisted preferences, and startup applies it from installRouting.
        host shouldContainSource """suspend\s+fun\s+syncWebViewGlobalMode\(\)"""
        host shouldContainSource """webViewGlobalModeMutex\.withLock"""
        host shouldContainSource
            """preferences\.isEnabled\(\)\s*&&\s*preferences\.isWebViewTunneling\(\)"""
        val install = functionBody(host, "fun installRouting()")
        install shouldContainSource """appScope\.launch[\s\S]{0,200}syncWebViewGlobalMode\(\)"""
        val hostClose = functionBody(host, "override fun close()")
        hostClose shouldContainSource """webViewManager\.close\(\)"""

        val controller = app("komikun/vpn/VpnController.kt")
        functionBody(controller, "suspend fun setEnabled(") shouldContainSource
            """host\.syncWebViewGlobalMode\(\)"""
        functionBody(controller, "suspend fun setWebViewTunneling(") shouldContainSource
            """host\.syncWebViewGlobalMode\(\)"""

        val appInit = app("eu/kanade/tachiyomi/App.kt")
        appInit shouldContainSource """graph\.vpnController\.installRouting\(\)"""
    }

    private fun functionBody(source: String, signature: String): String {
        val start = source.indexOf(signature)
        check(start >= 0) { "missing declaration: $signature" }
        val open = source.indexOf('{', start)
        check(open > start) { "no block for: $signature" }
        return balanced(source, open)
    }

    private fun balanced(source: String, open: Int): String {
        val openChar = source[open]
        val closeChar = when (openChar) {
            '(' -> ')'
            '{' -> '}'
            else -> error("unexpected opening character: $openChar")
        }
        var depth = 0
        for (i in open until source.length) {
            when (source[i]) {
                openChar -> depth++
                closeChar -> {
                    depth--
                    if (depth == 0) return source.substring(open, i + 1)
                }
            }
        }
        error("unterminated block starting at $open")
    }
}

private infix fun String.shouldContainSource(pattern: String) {
    if (!Regex(pattern).containsMatchIn(this)) {
        fail("expected the source to contain /$pattern/")
    }
}

private infix fun String.shouldNotContainSource(pattern: String) {
    if (Regex(pattern).containsMatchIn(this)) {
        fail("expected the source not to contain /$pattern/")
    }
}
