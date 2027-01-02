package eu.kanade.tachiyomi.network

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.network.interceptor.CloudflareInterceptor
import eu.kanade.tachiyomi.network.interceptor.MangaDexUserAgentInterceptor
import eu.kanade.tachiyomi.network.interceptor.UncaughtExceptionInterceptor
import eu.kanade.tachiyomi.network.interceptor.UserAgentInterceptor
import eu.kanade.tachiyomi.network.interceptor.isAndroidChrome
import eu.kanade.tachiyomi.util.lang.Hash
import exh.log.EHLogLevel
import komikun.network.KunDefaultProxySelector
import komikun.network.KunNetworkRouting
import komikun.network.KunRouteScope
import komikun.network.KunRouteTarget
import komikun.network.KunScopedClientCache
import kotlinx.coroutines.CoroutineScope
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import okhttp3.Cache
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.logging.HttpLoggingInterceptor
import okio.IOException
import tachiyomi.core.common.mokuro.MokuroOcrInterceptor
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.core.common.preference.DictionaryOcrPreferences
import tachiyomi.core.common.util.system.logcat
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.pow
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds

@Inject
@SingleIn(AppScope::class)
/* SY --> */
open /* SY <-- */ class NetworkHelper(
    @AppCoroutineScope private val scope: CoroutineScope,
    private val context: Context,
    private val preferences: NetworkPreferences,
    // KUN -->
    // The immersion opt-in the `.mokuro` cache is gated on. Defaulted so the extension-facing
    // `HttpSource` subclass (three arguments) keeps compiling; the app graph injects the AppScope
    // singleton, and both read the same stored key.
    private val dictionaryOcrPreferences: DictionaryOcrPreferences =
        DictionaryOcrPreferences(AndroidPreferenceStore(context)),
    // KUN <--
) {

    /* SY --> */ open /* SY <-- */val cookieJar = AndroidCookieJar()

    // KUN -->
    // ONE shared OkHttp cache per NetworkHelper: every client stack (app-default/scoped/source/
    // target) now builds concurrently, and multiple Cache instances over the same directory can
    // corrupt each other. Proxy/FAIL clients still clear the cache on their own builder (see
    // KunRoutedClientFactory); direct clients share this single object.
    private val networkCache: Cache by lazy {
        Cache(
            directory = File(context.cacheDir, "network_cache"),
            maxSize = 5L * 1024 * 1024, // 5 MiB
        )
    }
    // KUN <--

    /**
     * Timeout in unit of seconds.
     */
    private /* KMK --> */ fun /* KMK <-- */ clientBuilder(
        // KMK -->
        connectTimeout: Long = 30,
        readTimeout: Long = 30,
        callTimeout: Long = 120,
        // KMK <--
        // KUN -->
        scope: KunRouteScope = KunRouteScope.AppDefault,
        applyScope: Boolean = true,
        // KUN <--
    ): OkHttpClient.Builder = run {
        val builder = OkHttpClient.Builder()
            .cookieJar(cookieJar)
            // KMK -->
            .connectTimeout(connectTimeout.seconds)
            .readTimeout(readTimeout.seconds)
            .callTimeout(callTimeout.seconds)
            // KMK <--
            .cache(networkCache)
            .addInterceptor(UncaughtExceptionInterceptor())
            // KMK -->
            // Adds MangaDexUserAgentInterceptor ahead of UserAgentInterceptor.
            .addUserAgentInterceptors(::defaultUserAgentProvider)
            // KMK <--
            // KUN -->
            // Cache any `.mokuro` OCR sidecar fetched through this client so the reader can use a
            // source-provided sidecar without downloading it again (03 §4). Generic + Apache: it
            // only recognises the extension and stores a copy (see MokuroOcrInterceptor).
            // Gated on the immersion switch *inside* the interceptor (read per request), not here:
            // the client outlives a switch flip, so a construction-time check would need a restart.
            .addInterceptor(MokuroOcrInterceptor(context, dictionaryOcrPreferences::isEnabled))
        // KUN <--

        // KMK -->
        builder.addNetworkInterceptor(WebViewProxy.okHttpAddressRecorder)
        // KMK <--

        // KMK -->
        if (EHLogLevel.isExtraLogging()) {
            // KMK <--
            // KUN -->
            // Shared configuration (also used by the redaction test): HEADERS level and, when
            // enabled, redaction of auth AND proxy-auth headers — the in-app VPN's loopback proxy
            // adds `Proxy-Authorization` on the 407 retry path (LoopbackProxyAuthenticator), so
            // logging it verbatim would leak the tunnel credentials into debug logs.
            val httpLoggingInterceptor = HttpLoggingInterceptor()
                .configureForNetworkHelper(redactSensitiveHeaders = preferences.redactSensitiveHeaders.get())
            // KUN <--
            builder.addNetworkInterceptor(httpLoggingInterceptor)
        }

        // KUN -->
        // The `doh*` helpers construct their internal DoH bootstrap OkHttpClient from this
        // builder mid-configuration, BEFORE the routing hook runs at the bottom.
        // Pin the underlying system selector first so those helper clients can never capture the
        // in-app VPN's process-default ProxySelector wrapper (which would route a DIRECT client's
        // DoH bootstrap through the tunnel wrapper, or let a PROXY route race it). The routing
        // hook below still overrides with the explicit loopback proxy for PROXY/FAIL routes.
        // (Do not spell the hook call here: a wiring guard searches for its first occurrence.)
        builder.proxySelector(KunDefaultProxySelector.systemProxySelector())
        // KUN <--
        when (preferences.dohProvider.get()) {
            PREF_DOH_CLOUDFLARE -> builder.dohCloudflare()
            PREF_DOH_GOOGLE -> builder.dohGoogle()
            PREF_DOH_ADGUARD -> builder.dohAdGuard()
            PREF_DOH_QUAD9 -> builder.dohQuad9()
            PREF_DOH_ALIDNS -> builder.dohAliDNS()
            PREF_DOH_DNSPOD -> builder.dohDNSPod()
            PREF_DOH_360 -> builder.doh360()
            PREF_DOH_QUAD101 -> builder.dohQuad101()
            PREF_DOH_MULLVAD -> builder.dohMullvad()
            PREF_DOH_CONTROLD -> builder.dohControlD()
            PREF_DOH_NJALLA -> builder.dohNajalla()
            PREF_DOH_SHECAN -> builder.dohShecan()
            else -> builder
        }

        // KUN -->
        // In-app VPN routing hook: attach the scope's fixed proxy/connection policy and routing
        // interceptor as the last step, after the cache/interceptors/DoH setup. DoH stays
        // configured on direct routes; proxy routes resolve the target host through the fixed
        // loopback proxy. No-op (builder untouched) while no provider is installed.
        if (applyScope) KunNetworkRouting.scopeClient(builder, scope) else builder
        // KUN <--
    }

    // KUN -->
    /**
     * Test seam: the shared client stack for [scope], including the routing hook (production
     * callers only add their Cloudflare interceptor on top). Never used by production code.
     */
    internal fun buildScopedClientBuilder(scope: KunRouteScope): OkHttpClient.Builder =
        clientBuilder(scope = scope, applyScope = true)

    /**
     * A fresh scoped client with the same stack as [client] (cookie jar, timeouts, cache,
     * interceptors, Cloudflare, DoH) for a caller that needs its own [scope] (e.g. [HttpSource]
     * caching one client per source). [configure] runs before the routing hook, which is always
     * applied last.
     */
    fun scopedClient(
        scope: KunRouteScope,
        configure: OkHttpClient.Builder.() -> OkHttpClient.Builder = { this },
    ): OkHttpClient {
        val builder = clientBuilder(applyScope = false)
            .addInterceptor(
                CloudflareInterceptor(
                    context,
                    cookieJar,
                    this.scope,
                    ::defaultUserAgentProvider,
                    ::androidUserAgentProvider,
                ),
            )
            .configure()
        return KunNetworkRouting.scopeClient(builder, scope).build()
    }

    /**
     * A generation-aware client for one named [target] (dedicated cache/pool per target). Built
     * from the same stack as [client]; rebuilt when the target's routing token changes (master
     * enable/disable, target toggle, profile/port change).
     */
    fun targetClient(target: KunRouteTarget): OkHttpClient {
        val cache = targetClientCaches.computeIfAbsent(target) {
            KunScopedClientCache(KunRouteScope.Target(target)) {
                clientBuilder(applyScope = false)
                    .addInterceptor(
                        CloudflareInterceptor(
                            context,
                            cookieJar,
                            scope,
                            ::defaultUserAgentProvider,
                            ::androidUserAgentProvider,
                        ),
                    )
            }
        }
        return cache.get()
    }

    private val targetClientCaches = ConcurrentHashMap<KunRouteTarget, KunScopedClientCache>()

    private val appDefaultClientCache = KunScopedClientCache(KunRouteScope.AppDefault) {
        clientBuilder(applyScope = false)
            .addInterceptor(
                CloudflareInterceptor(
                    context,
                    cookieJar,
                    scope,
                    ::defaultUserAgentProvider,
                    ::androidUserAgentProvider,
                ),
            )
    }
    // KUN <--

    // KUN -->
    /* SY --> */ open /* SY <-- */ val client: OkHttpClient
        get() = appDefaultClientCache.get()
    // KUN <--

    // KMK -->
    /**
     * Timeout in unit of seconds.
     */
    private fun clientWithTimeOut(
        connectTimeout: Long = 30,
        readTimeout: Long = 30,
        callTimeout: Long = 120,
    ) = clientBuilder(connectTimeout, readTimeout, callTimeout)
        .addInterceptor(
            CloudflareInterceptor(
                context,
                cookieJar,
                scope,
                ::defaultUserAgentProvider,
                // KMK -->
                ::androidUserAgentProvider,
                // KMK <--
            ),
        )
        .build()

    /**
     * Allow to download a big file with retry & resume capability because
     * normally it would get a Timeout exception.
     */
    fun downloadFileWithResume(
        url: String,
        outputFile: File,
        progressListener: ProgressListener,
        // KUN -->
        expectedDigest: String? = null,
        // KUN <--
    ) {
        val client = clientWithTimeOut(
            callTimeout = 120,
        )

        // KUN -->
        val expectedSha256 = Hash.extractSha256(expectedDigest)
        // KUN <--
        var downloadedBytes: Long

        var attempt = 0

        while (attempt < MAX_RETRY) {
            try {
                // Check how much has already been downloaded
                downloadedBytes = outputFile.length()
                // Set up request with Range header to resume from the last byte
                val request = GET(
                    url = url,
                    headers = Headers.Builder()
                        .add("Range", "bytes=$downloadedBytes-")
                        .build(),
                )

                var failed = false
                client.newCachelessCallWithProgress(request, progressListener).execute().use { response ->
                    val isPartial = response.code == 206
                    if (response.isSuccessful || isPartial) { // 206 indicates partial content
                        // KUN -->
                        val contentType = response.header("Content-Type")?.lowercase()
                        if (contentType?.contains("text/html") == true) {
                            logcat(LogPriority.ERROR) { "Unexpected HTML response for APK download. Deleting and retrying..." }
                            outputFile.delete()
                            attempt++
                            failed = true
                            return@use
                        }

                        val startPosition = if (isPartial) downloadedBytes else 0L
                        saveResponseToFile(response, outputFile, startPosition)

                        // Verify integrity if expected hash is known
                        if (expectedSha256 != null) {
                            val actualSha256 = Hash.sha256(outputFile)
                            if (!actualSha256.equals(expectedSha256, ignoreCase = true)) {
                                logcat(LogPriority.ERROR) {
                                    "Downloaded file checksum mismatch: expected $expectedSha256, got $actualSha256. Deleting and retrying..."
                                }
                                outputFile.delete()
                                attempt++
                                failed = true
                                return@use
                            }
                        }

                        // Full content (200) or completed range resumption (206) write succeeded
                        return
                        // KUN <--
                    } else {
                        attempt++
                        logcat(LogPriority.ERROR) { "Unexpected response code: ${response.code}. Retrying..." }
                        if (response.code == 416) {
                            // 416: Range Not Satisfiable
                            outputFile.delete()
                        }
                        failed = true
                    }
                }
                if (failed) exponentialBackoff(attempt - 1)
            } catch (e: IOException) {
                logcat(LogPriority.ERROR) { "Download interrupted: ${e.message}. Retrying..." }
                // Wait or handle as needed before retrying
                attempt++
                exponentialBackoff(attempt - 1)
            }
        }
        // KUN -->
        outputFile.delete()
        val errorMsg = if (expectedSha256 != null) {
            "Max retry attempts reached. Downloaded APK failed SHA-256 verification ($expectedSha256)."
        } else {
            "Max retry attempts reached."
        }
        throw IOException(errorMsg)
        // KUN <--
    }

    // Helper function to save data incrementally
    private fun saveResponseToFile(response: Response, outputFile: File, startPosition: Long) {
        val body = response.body

        // Use RandomAccessFile to write from specific position
        RandomAccessFile(outputFile, "rw").use { file ->
            // KUN -->
            if (startPosition == 0L) {
                file.setLength(0)
            }
            // KUN <--
            file.seek(startPosition)
            body.byteStream().use { input ->
                val buffer = ByteArray(8 * 1024)
                var bytesRead: Int
                while (input.read(buffer).also { bytesRead = it } != -1) {
                    file.write(buffer, 0, bytesRead)
                }
            }
        }
    }

    // Increment attempt and apply exponential backoff
    private fun exponentialBackoff(attempt: Int) {
        val backoffDelay = calculateExponentialBackoff(attempt)
        Thread.sleep(backoffDelay)
    }

    // Helper function to calculate exponential backoff with jitter
    private fun calculateExponentialBackoff(attempt: Int, baseDelay: Long = 1000L, maxDelay: Long = 32000L): Long {
        // Calculate the exponential delay
        val delay = baseDelay * 2.0.pow(attempt).toLong()
        logcat(LogPriority.ERROR) { "Exponential backoff delay: $delay ms" }
        // Apply jitter by adding a random value to avoid synchronized retries in distributed systems
        return (delay + Random.nextLong(0, 1000)).coerceAtMost(maxDelay)
    }
    // KMK <--

    /**
     * @deprecated Since extension-lib 1.5
     */
    @Deprecated("The regular client handles Cloudflare by default", ReplaceWith("client"))
    @Suppress("UNUSED")
    /* SY --> */
    open /* SY <-- */val cloudflareClient: OkHttpClient
        get() = client

    fun defaultUserAgentProvider() = preferences.defaultUserAgent.get().trim()

    // KMK -->
    /** The default user agent, or the one the app comes with if the user changed it to another browser's. */
    private fun androidUserAgentProvider(): String {
        return defaultUserAgentProvider().takeIf(::isAndroidChrome) ?: preferences.defaultUserAgent.defaultValue()
    }
    // KMK <--

    companion object {
        // KMK -->
        private const val MAX_RETRY = 5

        /**
         * Adds the User-Agent interceptors in the order the shared client needs: [MangaDexUserAgentInterceptor]
         * first, because MangaDex challenges the default browser User-Agent and [UserAgentInterceptor] only fills
         * in a User-Agent that is still missing.
         */
        internal fun OkHttpClient.Builder.addUserAgentInterceptors(
            defaultUserAgentProvider: () -> String,
        ): OkHttpClient.Builder = this
            .addInterceptor(MangaDexUserAgentInterceptor())
            .addInterceptor(UserAgentInterceptor(defaultUserAgentProvider))
        // KMK <--
    }
}

// KUN -->
/**
 * Headers whose values must never reach an HTTP debug log: the app's auth headers plus the proxy
 * credentials the in-app VPN's loopback proxy adds on the 407 retry path (`Proxy-Authorization`)
 * and the proxy's challenge (`Proxy-Authenticate`).
 */
internal val SENSITIVE_HTTP_LOG_HEADERS: List<String> = listOf(
    "Authorization",
    "Auth",
    "Proxy-Authorization",
    "Proxy-Authenticate",
)

/** Redacts every header in [SENSITIVE_HTTP_LOG_HEADERS] from an [HttpLoggingInterceptor]'s output. */
internal fun HttpLoggingInterceptor.redactSensitiveLogHeaders() {
    SENSITIVE_HTTP_LOG_HEADERS.forEach { redactHeader(it) }
}

/** The exact logging-interceptor configuration [NetworkHelper] installs when extra logging is on. */
internal fun HttpLoggingInterceptor.configureForNetworkHelper(
    redactSensitiveHeaders: Boolean,
): HttpLoggingInterceptor = apply {
    level = HttpLoggingInterceptor.Level.HEADERS
    if (redactSensitiveHeaders) redactSensitiveLogHeaders()
}
// KUN <--
