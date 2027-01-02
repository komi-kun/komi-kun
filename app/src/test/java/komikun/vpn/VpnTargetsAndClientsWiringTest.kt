// SPDX-License-Identifier: Apache-2.0
// **In-app VPN target/client wiring guards — source-level plus one behavioral cache check.**
//
// Phase 3A moved routing from the old TUN-era hooks to generation-aware clients, named target
// routes, source regeneration on source-route changes, and keep-alive/conditional leases. These
// checks pin that wiring at the source level (the runtime routing behaviour lives in :core:vpn's
// own tests) and pin the tracker API rebinding cache behaviorally.
package komikun.vpn

import eu.kanade.tachiyomi.data.track.ClientBoundApi
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.fail
import java.io.File

class VpnTargetsAndClientsWiringTest {

    private fun app(path: String): String = File("src/main/java/$path").readText()

    private fun coreCommon(path: String): String =
        File("../core/common/src/main/kotlin/$path").readText()

    private fun sourceApi(path: String): String =
        File("../source-api/src/main/kotlin/$path").readText()

    private fun coreDictionary(path: String): String =
        File("../core/dictionary/src/main/java/$path").readText()

    private fun coreOcr(path: String): String =
        File("../core/ocr/src/main/java/$path").readText()

    @Test
    fun `ClientBoundApi rebuilds its API when the client instance changes`() {
        val cache = ClientBoundApi<Any>()
        val firstClient = OkHttpClient()
        val secondClient = OkHttpClient()
        var builds = 0

        val first = cache.get(firstClient) {
            builds++
            Any()
        }
        assertSame(
            first,
            cache.get(firstClient) {
                builds++
                Any()
            },
        )
        check(builds == 1) { "same client must reuse the bound API" }

        val second = cache.get(secondClient) {
            builds++
            Any()
        }
        assertNotSame(first, second)
        check(builds == 2) { "a new client instance must rebuild the API" }
    }

    @Test
    fun `NetworkHelper exposes generation-aware app-default, source and target clients`() {
        val source = coreCommon("eu/kanade/tachiyomi/network/NetworkHelper.kt")

        source shouldContain """KunScopedClientCache\(\s*KunRouteScope\.AppDefault\s*\)"""
        source shouldContain """appDefaultClientCache\.get\(\)"""
        source shouldContain """fun\s+scopedClient\(\s*scope:\s*KunRouteScope,\s*configure:"""
        source shouldContain """scopeClient\(builder,\s*scope\)"""
        source shouldContain """fun\s+targetClient\(target:\s*KunRouteTarget\)"""
        source shouldContain """KunScopedClientCache\(\s*KunRouteScope\.Target\(target\)\s*\)"""
        source shouldContain """ConcurrentHashMap<KunRouteTarget,\s*KunScopedClientCache>"""

        // The app-default client is a getter, not a lazy field capturing one generation.
        source shouldNotContain """val\s+client[\s\S]{0,40}by\s+lazy"""
        // One shared OkHttp Cache per NetworkHelper: every client stack reuses the same object
        // instead of creating a new Cache over the same directory per builder.
        source shouldContain """private\s+val\s+networkCache:\s*Cache\s+by\s+lazy"""
        source shouldContain """\.cache\(networkCache\)"""
        check(Regex("""\bCache\(""").findAll(source).count() == 1) {
            "NetworkHelper must create exactly one Cache instance (shared by every client builder)"
        }
        // Old TUN-era hook/comments and the removed DirectOnly scope must be gone.
        source shouldNotContain """DirectOnly"""
        source shouldNotContain """TUN captures"""
        source shouldNotContain """unbound so the TUN"""
    }

    @Test
    fun `HttpSource caches its client per routing token and builds it through scopedClient`() {
        val source = sourceApi("eu/kanade/tachiyomi/source/online/HttpSource.kt")

        source shouldContain """KunNetworkRouting\.routingToken\(scope\)"""
        source shouldContain """network\.scopedClient\(scope\)\s*\{\s*maybeInjectEHLogger\(\)\s*\}"""
        source shouldContain """private\s+val\s+vpnRoutingScope:\s*KunRouteScope\.Source\s+by\s+lazy"""
        source shouldContain """delegate\?\.networkHttpClient\s*\?:\s*sourceClient\(vpnRoutingScope\)"""
        source shouldContain """synchronized\(sourceClientLock\)"""
        // No per-access rebuilding / direct scopeClient call in the source getter anymore.
        source shouldNotContain """KunNetworkRouting\.scopeClient\("""
    }

    @Test
    fun `sync clients use their named targets and Google Drive stays plain upstream`() {
        val syncHttp = app("eu/kanade/tachiyomi/data/sync/service/SyncHttp.kt")
        syncHttp shouldContain """KunRouteScope\.Target\(KunRouteTarget\.SYNC_YOMI\)"""
        syncHttp shouldContain """internal\s+fun\s+buildSyncClient\("""
        syncHttp shouldNotContain """DirectOnly"""

        val syncYomi = app("eu/kanade/tachiyomi/data/sync/service/SyncYomiSyncService.kt")
        syncYomi shouldContain """KunScopedClientCache\(KunRouteScope\.Target\(KunRouteTarget\.SYNC_YOMI\)\)"""
        syncYomi shouldContain """KunRouteTarget\.SYNC_YOMI"""
        syncYomi shouldContain """syncHttpCache"""
        syncYomi shouldNotContain """DirectOnly"""
        syncYomi shouldNotContain """private\s+val\s+syncHttp\s+by\s+lazy"""

        val webdav = app("eu/kanade/tachiyomi/data/sync/service/WebDavSyncService.kt")
        webdav shouldContain """KunScopedClientCache\(KunRouteScope\.Target\(KunRouteTarget\.SYNC_WEBDAV\)\)"""
        webdav shouldContain """connectionPool\(ConnectionPool\(5,\s*5,\s*TimeUnit\.MINUTES\)\)"""
        webdav shouldContain """private\s+val\s+client:\s*OkHttpClient\s+get\(\)\s*=\s*clientCache\.get\(\)"""
        webdav shouldNotContain """DirectOnly"""
        webdav shouldNotContain """private\s+val\s+client:\s*OkHttpClient\s+by\s+lazy"""

        val drive = app("eu/kanade/tachiyomi/data/sync/service/GoogleDriveSyncService.kt")
        drive shouldNotContain """directTransportBlockReason"""
        drive shouldNotContain """KunNetworkRouting"""
        drive shouldNotContain """KunRouteScope"""
        // Direct-only, not blocked: the policy/doc must not claim an app-side Drive block.
        val policy = File("../core/vpn/src/main/java/komikun/vpn/policy/RoutePolicy.kt").readText()
        policy shouldNotContain """blocks\s+Google\s+Drive"""
        policy shouldContain """no\s+app-side\s+block"""

        val anki = coreDictionary("mihon/core/dictionary/anki/AnkiDroidBridge.kt")
        anki shouldContain """KunScopedClientCache\(\s*KunRouteScope\.AppDefault\s*\)"""
        anki shouldContain """mediaHttpClientCache\.get\(\)\.newCall"""
        anki shouldContain """response\.body\.byteStream\(\)"""
        anki shouldNotContain """HttpURLConnection|java\.net\.URL\b|\.openConnection\s*\("""
    }

    @Test
    fun `named targets are wired at their client sites`() {
        val installer = app("eu/kanade/tachiyomi/extension/util/ExtensionInstaller.kt")
        installer shouldContain """targetClient\(KunRouteTarget\.EXTENSION_UPDATES\)"""
        installer shouldNotContain """by\s+lazy\s*\{\s*networkHelper\.client\s*\}"""

        val discordSocket = app("eu/kanade/tachiyomi/data/connections/discord/DiscordWebsocket.kt")
        discordSocket shouldContain """KunScopedClientCache\(KunRouteScope\.Target\(KunRouteTarget\.DISCORD_RPC\)\)"""
        discordSocket shouldContain """acquireSessionLease\(\s*KunSessionLeaseType\.WEBSOCKET"""
        discordSocket shouldContain """private\s+val\s+client:\s*OkHttpClient\s+get\(\)\s*=\s*clientCache\.get\(\)"""
        // Lease/socket installation and teardown are atomic under stateLock: a concurrent close()
        // can never be overwritten by an ensureConnected() resuming from lease acquisition.
        discordSocket shouldContain """private\s+val\s+stateLock\s*=\s*Any\(\)"""
        discordSocket shouldContain """@Volatile\s+private\s+var\s+webSocket"""
        discordSocket shouldContain """@Volatile\s+private\s+var\s+sessionLease"""
        discordSocket shouldContain """@Volatile\s+private\s+var\s+closed"""
        discordSocket shouldContain """val\s+installed\s*=\s*synchronized\(stateLock\)\s*\{[\s\S]{0,300}webSocket\s*=\s*socket"""
        discordSocket shouldContain """if\s*\(!installed\)\s*\{[\s\S]{0,150}socket\.cancel\(\)[\s\S]{0,100}lease\.close\(\)"""
        discordSocket shouldContain """synchronized\(stateLock\)\s*\{[\s\S]{0,120}closed\s*=\s*true[\s\S]{0,200}webSocket\s*=\s*null[\s\S]{0,120}sessionLease\s*=\s*null"""

        val discordRpc = app("eu/kanade/tachiyomi/data/connections/discord/DiscordRPCService.kt")
        discordRpc shouldContain """targetClient\(KunRouteTarget\.DISCORD_RPC\)"""

        val eh = app("exh/uconfig/EHConfigurator.kt")
        eh shouldContain """KunScopedClientCache\(KunRouteScope\.AppDefault\)"""
        eh shouldContain """maybeInjectEHLogger\(\)"""
        eh shouldContain """configuratorClientCache\.get\(\)"""
        eh shouldNotContain """private\s+val\s+configuratorClient\s*="""

        val audio = coreDictionary("mihon/core/dictionary/audio/OkHttpAudioHttp.kt")
        audio shouldContain """KunScopedClientCache\(\s*KunRouteScope\.Target\(KunRouteTarget\.DICTIONARY_AUDIO\)"""
        audio shouldContain """val\s+sharedClient:\s*OkHttpClient\s+get\(\)\s*=\s*sharedClientCache\.get\(\)"""
        audio shouldContain """private\s+val\s+clientProvider:"""
        audio shouldNotContain """sharedClient:\s*OkHttpClient\s+by\s+lazy"""

        val ocrBindings = coreOcr("mihon/core/ocr/di/OcrBindings.kt")
        ocrBindings shouldContain """targetClient\(KunRouteTarget\.OCR_MODELS\)"""

        val downloader = coreOcr("mihon/core/ocr/paddle/ModelDownloader.kt")
        downloader shouldContain """private\s+val\s+clientProvider:\s*\(\)\s*->\s*OkHttpClient"""
        downloader shouldContain """clientProvider\(\)\.newCall"""
        downloader shouldNotContain """httpClient\.newCall"""
    }

    @Test
    fun `extension reload and source map rebuild on source route generation`() {
        val manager = app("eu/kanade/tachiyomi/extension/ExtensionManager.kt")
        manager shouldContain """import komikun\.vpn\.VpnController"""
        manager shouldContain """private\s+val\s+vpnController:\s*VpnController"""
        manager shouldContain """vpnController\.sourceRouteGeneration\.drop\(1\)"""
        manager shouldContain """private suspend fun loadExtensions\(forceReload: Boolean = false\)"""
        manager shouldContain """if \(forceReload\) emptyMap\(\) else loadedExtensionMapFlow\.value"""
        manager shouldContain """ExtensionLoader\.loadExtensions\(context, alreadyLoaded\)"""
        manager shouldContain """if \(forceReload && loaded == previousLoaded\)"""
        manager shouldContain """loadedExtensionsRevision\.update"""

        val sourceManager = app("eu/kanade/tachiyomi/source/AndroidSourceManager.kt")
        sourceManager shouldContain """extensionManager\.loadedExtensionsFlow"""
        sourceManager shouldContain """collectLatest"""
        sourceManager shouldContain """sourcesMapFlow\.value = mutableMap"""
    }

    @Test
    fun `reader holds a conditional lease and downloader only keeps alive`() {
        val reader = app("eu/kanade/tachiyomi/ui/reader/ReaderViewModel.kt")
        reader shouldContain """pageLoader\?\.isLocal == false"""
        reader shouldContain """KunNetworkRouting\.isTunnelRouteRequiredForSource\(sourceId\)"""
        reader shouldContain """acquireSessionLease\(KunSessionLeaseType\.READER,\s*sourceId\)"""
        reader shouldContain """refreshRoutingLease\(newChapters\.currChapter\)"""
        reader shouldContain """releaseRoutingLease\(\)"""
        reader shouldContain """if \(readerCleared \|\| request != routingLeaseRequest\)"""
        reader shouldNotContain """acquireSessionLease\(KunSessionLeaseType\.READER\)"""
        // The old unconditional acquisition in init() is gone.
        reader shouldNotContain """if \(routingLeaseReleased\)"""

        val downloader = app("eu/kanade/tachiyomi/data/download/Downloader.kt")
        downloader shouldContain """acquireKeepAliveLease\(KunSessionLeaseType\.DOWNLOAD_BATCH\)"""
        downloader shouldContain """owner\.invokeOnCompletion \{ lease\.close\(\) \}"""
        downloader shouldNotContain """acquireSessionLease\(KunSessionLeaseType\.DOWNLOAD_BATCH\)"""
    }

    @Test
    fun `cached consumers no longer capture one network client generation`() {
        val trackers = listOf(
            "eu/kanade/tachiyomi/data/track/anilist/Anilist.kt",
            "eu/kanade/tachiyomi/data/track/bangumi/Bangumi.kt",
            "eu/kanade/tachiyomi/data/track/comick/Comick.kt",
            "eu/kanade/tachiyomi/data/track/hikka/Hikka.kt",
            "eu/kanade/tachiyomi/data/track/kavita/Kavita.kt",
            "eu/kanade/tachiyomi/data/track/kitsu/Kitsu.kt",
            "eu/kanade/tachiyomi/data/track/mangabaka/MangaBaka.kt",
            "eu/kanade/tachiyomi/data/track/mangaupdates/MangaUpdates.kt",
            "eu/kanade/tachiyomi/data/track/myanimelist/MyAnimeList.kt",
            "eu/kanade/tachiyomi/data/track/shikimori/Shikimori.kt",
        )
        for (path in trackers) {
            val tracker = app(path)
            tracker shouldContain """ClientBoundApi<"""
            tracker shouldNotContain """by\s+lazy\s*\{\s*\w+Api\("""
        }
        val base = app("eu/kanade/tachiyomi/data/track/BaseTracker.kt")
        base shouldContain """internal class ClientBoundApi<T : Any>"""
        base shouldContain """entry\?\.takeIf \{ it\.first === client \}"""
        base shouldContain """synchronized\(lock\)"""

        val paging = listOf(
            "exh/recs/sources/RecommendationPagingSource.kt",
            "exh/recs/sources/ComickPagingSource.kt",
            "exh/md/similar/MangaDexSimilarPagingSource.kt",
        )
        for (path in paging) {
            val source = app(path)
            source shouldContain """get\(\)\s*=\s*Injekt\.get<NetworkHelper>\(\)\.client"""
            source shouldNotContain """by\s+lazy\s*\{\s*Injekt\.get<NetworkHelper>\(\)\.client"""
        }

        val layoutSources = listOf(
            "eu/kanade/tachiyomi/data/coil/MangaCoverFetcher.kt",
            "eu/kanade/tachiyomi/data/coil/PagePreviewFetcher.kt",
        )
        for (path in layoutSources) {
            val fetcher = app(path)
            fetcher shouldContain """callFactoryLazy\.value"""
            fetcher shouldNotContain """networkHelper\.client"""
        }

        val suwayomi = app("eu/kanade/tachiyomi/data/track/suwayomi/SuwayomiApi.kt")
        suwayomi shouldContain """it\.client === currentClient"""
    }

    @Test
    fun `Google Drive sync opts out of the VPN default selector wrapper explicitly`() {
        val drive = app("eu/kanade/tachiyomi/data/sync/service/GoogleDriveSyncService.kt")
        drive shouldContain """private\s+fun\s+directNetHttpTransport\(\):\s*NetHttpTransport"""
        drive shouldContain """NetHttpTransport\.Builder\(\)[\s\S]{0,120}setProxy\(Proxy\.NO_PROXY\)"""
        drive shouldContain """directNetHttpTransport\(\)"""
        check(Regex("""(?<![A-Za-z0-9_])NetHttpTransport\(\)""").findAll(drive).count() == 0) {
            "Google Drive must not construct a bare NetHttpTransport() (it would use the VPN wrapper)"
        }
        // Still no routing-seam usage: Drive stays documented direct-only.
        drive shouldNotContain """KunNetworkRouting|KunDefaultProxySelector|KunRouteScope"""
    }

    @Test
    fun `WebView system-proxy detection ignores the VPN default selector wrapper`() {
        val proxy = coreCommon("eu/kanade/tachiyomi/network/WebViewProxy.kt")
        proxy shouldContain
            """KunDefaultProxySelector\.selectSystemProxies\(URI\("https://example\.com"\)\)"""
        proxy shouldNotContain """ProxySelector\.getDefault\(\)"""
    }

    @Test
    fun `no owned network file uses forbidden binding APIs`() {
        val roots = listOf(
            File("src/main/java/eu/kanade/tachiyomi/data"),
            File("src/main/java/eu/kanade/tachiyomi/extension"),
            File("src/main/java/exh/recs"),
            File("src/main/java/exh/md"),
            File("src/main/java/exh/uconfig"),
            File("src/main/java/eu/kanade/tachiyomi/source/AndroidSourceManager.kt"),
            File("../core/common/src/main/kotlin/eu/kanade/tachiyomi/network"),
            File("../core/common/src/main/kotlin/komikun/network"),
            File("../source-api/src/main/kotlin/eu/kanade/tachiyomi/source/online"),
            File("../core/dictionary/src/main/java/mihon/core/dictionary/audio"),
            File("../core/ocr/src/main/java/mihon/core/ocr"),
        )
        // Upstream's direct-flow WebViewProxy reads the system ProxySelector via the VPN seam's
        // system view (never getDefault); mutating the process-wide default remains forbidden
        // everywhere except the one dedicated GPL-free seam file, as does any binding call.
        val banned = Regex("""bindProcessToNetwork|ProxySelector\s*\.\s*setDefault""")
        val allowedDefaultSelectorSeam = File(
            "../core/common/src/main/kotlin/komikun/network/KunDefaultProxySelector.kt",
        ).absoluteFile.normalize()
        for (root in roots) {
            check(root.exists()) { "missing egress root: ${root.path}" }
            val files = if (root.isDirectory) {
                root.walkTopDown().filter { it.isFile && it.extension == "kt" }
            } else {
                sequenceOf(root)
            }
            files.forEach { file ->
                if (file.absoluteFile.normalize() == allowedDefaultSelectorSeam) return@forEach
                if (banned.containsMatchIn(file.readText())) {
                    fail("${file.path} uses a forbidden network-binding API")
                }
            }
        }
    }
}

private infix fun String.shouldContain(pattern: String) {
    if (!Regex(pattern).containsMatchIn(this)) {
        fail("expected the source to contain /$pattern/")
    }
}

private infix fun String.shouldNotContain(pattern: String) {
    if (Regex(pattern).containsMatchIn(this)) {
        fail("expected the source not to contain /$pattern/")
    }
}
