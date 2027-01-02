// SPDX-License-Identifier: Apache-2.0
// KUN -->
// **Network-egress wiring guards — source-level, not behavioural tests.**
//
// The in-app VPN hook (komikun.network.KunNetworkRouting) must be attached at every OkHttp
// client-creation site with a v1 scope: AppDefault for app-wide clients (NetworkHelper,
// EH configurator), named Target scopes for Discord/dictionary audio/sync, a lazily-resolved
// Source scope for catalogue sources (HttpSource), and a session lease held for the whole
// Discord websocket. The tunnel is a userspace proxy: no site may use an OS-level VPN service, a
// TUN slot, process-wide network binding, or a global proxy selector except the one dedicated
// GPL-free process-default seam (KunDefaultProxySelector) used for unscoped extension clients.
// These guards pin the wiring, not the runtime behaviour (the latter lives in :core:vpn's own
// tests).
// KUN <--
package komikun.vpn

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.fail
import java.io.File

/**
 * Source-level wiring checks for the in-app VPN egress hook ([komikun.network.KunNetworkRouting]):
 * every OkHttp client-creation site must attach the routing hook with the v1 scope, the sync
 * services must use their named target scopes, the Discord websocket must hold a session lease
 * before opening, and no site may bypass OkHttp with a forbidden network-binding API or the
 * removed TUN-era entry points.
 */
class NetworkEgressWiringTest {

    // Paths are relative to the app module's working directory.
    private fun app(path: String): String = File("src/main/java/$path").readText()

    private fun coreCommon(path: String): String =
        File("../core/common/src/main/kotlin/$path").readText()

    private fun sourceApi(path: String): String =
        File("../source-api/src/main/kotlin/$path").readText()

    private fun coreDictionary(path: String): String =
        File("../core/dictionary/src/main/java/$path").readText()

    private val egressRoots: List<File> = listOf(
        File("src/main"),
        File("../core/common/src/main"),
        File("../core/vpn/src/main"),
        File("../core/dictionary/src/main"),
        File("../source-api/src/main"),
        File("../core/ocr/src/main"),
    )

    private fun productionSources(): List<File> {
        val files = mutableListOf<File>()
        for (root in egressRoots) {
            check(root.isDirectory) { "missing egress root: ${root.path}" }
            root.walkTopDown()
                .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
                .forEach { files += it }
        }
        check(files.isNotEmpty()) { "no production sources were scanned" }
        return files
    }

    @Test
    fun `NetworkHelper routes clients through the hook after the DoH setup`() {
        val source = coreCommon("eu/kanade/tachiyomi/network/NetworkHelper.kt")
        // Every builder stack applies the scope's routing hook as its last step; the
        // app-default cache scopes AppDefault traffic.
        source shouldContainSource """KunNetworkRouting\.scopeClient\(\s*builder,\s*scope\s*\)"""
        source shouldContainSource """KunScopedClientCache\(KunRouteScope\.AppDefault\)"""
        // The hook must stay after the DoH provider selection: both direct and proxy routes
        // build on the selected DNS.
        val doh = source.indexOf("PREF_DOH_SHECAN")
        val hook = source.indexOf("KunNetworkRouting.scopeClient")
        check(doh >= 0) { "missing DoH setup in NetworkHelper" }
        check(hook > doh) { "the routing hook must come after the DoH setup" }
    }

    @Test
    fun `HttpSource scopes every source client with a lazily-resolved source id`() {
        val source = sourceApi("eu/kanade/tachiyomi/source/online/HttpSource.kt")
        // The scope must resolve `id` only at request time: `network` can build a client before a
        // subclass initializes name/lang (which `id` is derived from), so nothing may read `id`
        // eagerly here.
        source shouldContainSource
            """private\s+val\s+vpnRoutingScope:\s*KunRouteScope\.Source\s+by\s+lazy\s*\{\s*KunRouteScope\.Source\s*\{\s*id\s*\}\s*\}"""
        // The source client is generation-aware (rebuilt when the source's routing token moves)
        // and built through NetworkHelper's scoped factory with that source scope.
        source shouldContainSource """KunNetworkRouting\.routingToken\(scope\)"""
        source shouldContainSource """network\.scopedClient\(scope\)"""
    }

    @Test
    fun `sync clients are scoped to their named targets, never DirectOnly`() {
        val syncHttp = app("eu/kanade/tachiyomi/data/sync/service/SyncHttp.kt")
        syncHttp shouldContainSource
            """KunRouteScope\.Target\(\s*KunRouteTarget\.SYNC_(?:YOMI|WEBDAV)\s*\)"""

        val syncYomi = app("eu/kanade/tachiyomi/data/sync/service/SyncYomiSyncService.kt")
        syncYomi shouldContainSource
            """KunRouteScope\.Target\(\s*KunRouteTarget\.SYNC_(?:YOMI|WEBDAV)\s*\)"""

        val webdav = app("eu/kanade/tachiyomi/data/sync/service/WebDavSyncService.kt")
        webdav shouldContainSource
            """KunRouteScope\.Target\(\s*KunRouteTarget\.SYNC_WEBDAV\s*\)"""
    }

    @Test
    fun `app-default outliers route through a generation-aware scoped cache`() {
        val eh = app("exh/uconfig/EHConfigurator.kt")
        eh shouldContainSource """KunScopedClientCache\("""
        eh shouldContainSource """KunRouteScope\."""

        val audio = coreDictionary("mihon/core/dictionary/audio/OkHttpAudioHttp.kt")
        audio shouldContainSource """KunScopedClientCache\("""
        audio shouldContainSource """KunRouteScope\."""
    }

    @Test
    fun `Discord websocket opens only under a session lease and releases it on every teardown`() {
        val source = app("eu/kanade/tachiyomi/data/connections/discord/DiscordWebsocket.kt")
        // The socket's client is a generation-aware cache in the Discord RPC target scope.
        source shouldContainSource """KunScopedClientCache\("""
        source shouldContainSource
            """KunRouteScope\.Target\(\s*KunRouteTarget\.DISCORD_RPC\s*\)"""
        // The socket must never be opened eagerly (field initializer/constructor): lease
        // acquisition is suspend, so opening can only happen inside a suspend function.
        source shouldNotContainSource """(val|var)\s+webSocket\s*:\s*WebSocket\??\s*=\s*client\.newWebSocket"""
        // Exactly one socket-opening call site, inside ensureConnected, after the lease.
        Regex("""client\.newWebSocket""").findAll(source).count() shouldBe 1
        val ensure = functionBody(source, "private suspend fun ensureConnected()")
        ensure shouldContainSource """acquireSessionLease\(\s*KunSessionLeaseType\.WEBSOCKET\s*\)"""
        ensure shouldContainSource """client\.newWebSocket\(request,\s*Listener\(\)\)"""
        check(ensure.indexOf("acquireSessionLease") < ensure.indexOf("client.newWebSocket")) {
            "the session lease must be acquired before the socket opens"
        }
        // The lease+socket install and a losing race against close() are handled atomically:
        // closed/concurrent-winner cannot leave the socket or lease open after the loser exits.
        ensure shouldContainSource """val\s+installed\s*=\s*synchronized\(stateLock\)"""
        ensure shouldContainSource
            """if\s*\(!installed\)\s*\{[\s\S]{0,150}socket\.cancel\(\)[\s\S]{0,100}lease\.close\(\)"""
        // sendActivity opens the socket under the lease before waiting for/sending anything.
        val sendActivity = functionBody(source, "override suspend fun sendActivity(")
        val ensureAt = sendActivity.indexOf("ensureConnected()")
        val timeoutAt = sendActivity.indexOf("withTimeout")
        check(ensureAt >= 0) { "sendActivity must open the socket via ensureConnected" }
        check(timeoutAt > ensureAt) { "ensureConnected must run before the connection wait" }
        // close() detaches socket/lease and marks the instance closed under the state lock.
        val close = functionBody(source, "override fun close()")
        close shouldContainSource """synchronized\(stateLock\)"""
        close shouldContainSource """closed\s*=\s*true"""
        close shouldContainSource """sessionLease\s*=\s*null"""
        close shouldContainSource """lease\?\.close\(\)"""
        // onFailure releases the failed socket's lease and reopens under a fresh one, never
        // opening a socket synchronously (fail closed when the lease cannot be acquired).
        val onFailure = functionBody(source, "override fun onFailure(")
        onFailure shouldContainSource """clearFailedSocket\(webSocket\)"""
        onFailure shouldContainSource """launch\s*\{[\s\S]*?ensureConnected\(\)"""
        onFailure shouldNotContainSource """client\.newWebSocket"""
    }

    @Test
    fun `no network site bypasses OkHttp with a forbidden or removed TUN-era API`() {
        val banned = Regex(
            listOf(
                "android\\.net\\.VpnService",
                "VpnService\\.prepare\\s*\\(",
                "bindProcessToNetwork",
                "withConnectionPool",
                "java\\.net\\.HttpURLConnection",
                "java\\.net\\.URLConnection",
                "\\.openConnection\\s*\\(",
                "KunRouteScope\\.DirectOnly",
                "webViewBlockReason",
                "directTransportBlockReason",
                "allowBypass",
                "GoBackend",
                "libwg-go",
            ).joinToString("|"),
        )
        for (file in productionSources()) {
            val hit = banned.find(file.readText())
            if (hit != null) {
                fail("${file.path} uses a forbidden or removed API: ${hit.value}")
            }
        }
    }

    @Test
    fun `only the GPL-free default proxy selector seam sets the process ProxySelector default`() {
        // Extension-created OkHttp/URLConnection clients consult ProxySelector.getDefault(); one
        // stable wrapper in the dedicated seam installs it early in the main process. Every other
        // production site must stay off ProxySelector.setDefault.
        val allowed = setOf("core/common/src/main/kotlin/komikun/network/KunDefaultProxySelector.kt")
        val setDefaultUse = Regex("""(?<![A-Za-z0-9_])ProxySelector\s*\.\s*setDefault""")
        val allowedHits = mutableSetOf<String>()
        for (file in productionSources()) {
            if (!setDefaultUse.containsMatchIn(file.readText())) continue
            val path = file.invariantSeparatorsPath
            val match = allowed.firstOrNull { path.endsWith(it) }
            if (match != null) {
                allowedHits += match
            } else {
                fail("${file.path} uses ProxySelector.setDefault; only $allowed may")
            }
        }
        check(allowedHits == allowed) {
            "expected only the default proxy selector seam to use ProxySelector.setDefault, got $allowedHits"
        }
        val seam = coreCommon("komikun/network/KunDefaultProxySelector.kt")
        seam shouldContainSource """fun\s+install\(\s*provider:\s*KunDefaultProxyDecisionProvider\s*\)"""
        seam shouldContainSource """ProxySelector\.setDefault\(wrapper\)"""
        seam shouldContainSource """fun\s+uninstall\(\s*expected:\s*KunDefaultProxyDecisionProvider\?\s*=\s*null\s*\)"""
        seam shouldContainSource """fun\s+systemProxySelector\(\):\s*ProxySelector"""
        seam shouldContainSource """fun\s+selectSystemProxies\(\s*uri:\s*URI\s*\):\s*List<Proxy>"""
        // The seam is part of the GPL-free set.
        val gplGuard = File("../scripts/verify-gpl-free.sh").readText()
        gplGuard shouldContainSource """core/common/src/main/kotlin/komikun/network/KunDefaultProxySelector\.kt"""
    }

    @Test
    fun `only the shared WebView proxy coordinator touches ProxyController`() {
        // Upstream's WebViewProxy aligns the WebView's address with OkHttp's for a direct route;
        // the VPN relay driver owns the override for a tunneled WebView. Both route every
        // ProxyController mutation through the one shared serialized coordinator (in core:common)
        // so neither can clear or replace the other's process-wide override.
        val allowedFiles = setOf(
            "core/common/src/main/kotlin/komikun/network/KunWebViewProxyController.kt",
        )
        val proxyControllerUse = Regex(
            """(?<![A-Za-z0-9_])ProxyController\s*\.|import\s+androidx\.webkit\.ProxyController""",
        )
        val allowedHits = mutableSetOf<String>()
        for (file in productionSources()) {
            if (!proxyControllerUse.containsMatchIn(file.readText())) continue
            val path = file.invariantSeparatorsPath
            val allowed = allowedFiles.firstOrNull { path.endsWith(it) }
            if (allowed != null) {
                allowedHits += allowed
            } else {
                fail("${file.path} uses ProxyController; only $allowedFiles may")
            }
        }
        check(allowedHits == allowedFiles) {
            "expected only the shared WebView proxy coordinator to use ProxyController, got $allowedHits"
        }
        // The coordinator itself must keep both ownership directions: VPN over direct.
        val coordinator = coreCommon("komikun/network/KunWebViewProxyCoordinator.kt")
        coordinator shouldContainSource """KunWebViewProxyOwner\.DIRECT_ALIGNMENT"""
        coordinator shouldContainSource """KunWebViewProxyOwner\.VPN_RELAY"""
        coordinator shouldContainSource """fun\s+requestSet\(\s*owner:\s*KunWebViewProxyOwner"""
        coordinator shouldContainSource """fun\s+requestClear\(\s*owner:\s*KunWebViewProxyOwner"""
        coordinator shouldContainSource """fun\s+isOwnerActive\(owner:\s*KunWebViewProxyOwner\)"""
        // Both existing owners call the coordinator instead of ProxyController directly.
        val upstreamProxy = coreCommon("eu/kanade/tachiyomi/network/WebViewProxy.kt")
        upstreamProxy shouldNotContainSource """(?<![A-Za-z0-9_])ProxyController"""
        upstreamProxy shouldContainSource
            """KunWebViewProxyController\.requestSet\(\s*KunWebViewProxyOwner\.DIRECT_ALIGNMENT"""
        upstreamProxy shouldContainSource
            """KunWebViewProxyController\.requestClear\(KunWebViewProxyOwner\.DIRECT_ALIGNMENT"""
        val driver = File("../core/vpn/src/main/java/komikun/vpn/android/AndroidWebViewProxyDriver.kt").readText()
        driver shouldNotContainSource """(?<![A-Za-z0-9_])ProxyController"""
        driver shouldContainSource
            """KunWebViewProxyController\.requestSet\(KunWebViewProxyOwner\.VPN_RELAY"""
        driver shouldContainSource
            """KunWebViewProxyController\.requestClear\(KunWebViewProxyOwner\.VPN_RELAY"""
        driver shouldContainSource """KunWebViewProxyController\.isOwnerActive\(KunWebViewProxyOwner\.VPN_RELAY\)"""
        // The hidden Cloudflare WebView only takes the upstream direct-flow alignment proxy when
        // the VPN session is direct; a tunneled session keeps the VPN relay override.
        val cloudflare = coreCommon("eu/kanade/tachiyomi/network/interceptor/CloudflareInterceptor.kt")
        cloudflare shouldContainSource
            """val\s+cloudflareProxy\s*=\s*if\s*\(routeSession\.usesProxy\)\s*\{\s*null\s*\}"""
        cloudflare shouldContainSource
            """WebViewProxy\.acquireBlocking\(\)"""
        // The hidden challenge acquires its VPN route session before creating the WebView and
        // closes it on every path (fail closed on FAIL/busy; no direct fallback).
        val hidden = coreCommon("eu/kanade/tachiyomi/network/interceptor/WebViewInterceptor.kt")
        hidden shouldContainSource """tag\?\.action\s*==\s*KunRouteAction\.FAIL"""
        hidden shouldContainSource """KunNetworkRouting\.acquireWebViewSession\(tag\?\.sourceId\)"""
        cloudflare shouldContainSource
            """acquireWebViewRouteSession\(originalRequest\)[\s\S]{0,300}throw IOException"""
        cloudflare shouldContainSource """closeRouteSessionOnce\(\)"""
        app("eu/kanade/presentation/webview/WebViewScreenContent.kt") shouldContainSource
            """if\s*\(webViewSession\?\.usesProxy\s*==\s*false\)\s*\{"""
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
