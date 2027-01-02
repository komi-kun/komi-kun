package eu.kanade.tachiyomi

import android.annotation.SuppressLint
import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.BitmapFactory
import android.os.Build
import android.webkit.WebView
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.preference.PreferenceManager
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.key.Keyer
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.allowRgb565
import coil3.request.crossfade
import coil3.util.DebugLogger
import com.elvishew.xlog.LogConfiguration
import com.elvishew.xlog.LogLevel
import com.elvishew.xlog.XLog
import com.elvishew.xlog.printer.AndroidPrinter
import com.elvishew.xlog.printer.Printer
import com.elvishew.xlog.printer.file.backup.NeverBackupStrategy
import com.elvishew.xlog.printer.file.naming.DateFileNameGenerator
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.createGraphFactory
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.manga.interactor.RefreshMangaCover
import eu.kanade.domain.sync.SyncPreferences
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.domain.ui.model.setAppCompatDelegateThemeMode
import eu.kanade.tachiyomi.core.security.PrivacyPreferences
import eu.kanade.tachiyomi.crash.CrashActivity
import eu.kanade.tachiyomi.crash.GlobalExceptionHandler
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.cache.PagePreviewCache
import eu.kanade.tachiyomi.data.coil.BufferedSourceFetcher
import eu.kanade.tachiyomi.data.coil.ChapterThumbnailImage
import eu.kanade.tachiyomi.data.coil.CoverRequestInterceptor
import eu.kanade.tachiyomi.data.coil.ExtensionIconFetcher
import eu.kanade.tachiyomi.data.coil.ImageDecoder
import eu.kanade.tachiyomi.data.coil.InstalledExtensionIconKeyer
import eu.kanade.tachiyomi.data.coil.InstalledSourceIconKeyer
import eu.kanade.tachiyomi.data.coil.MangaCoverFetcher
import eu.kanade.tachiyomi.data.coil.MangaCoverKeyer
import eu.kanade.tachiyomi.data.coil.MangaCoverMetadata
import eu.kanade.tachiyomi.data.coil.MangaKeyer
import eu.kanade.tachiyomi.data.coil.PagePreviewFetcher
import eu.kanade.tachiyomi.data.coil.PagePreviewKeyer
import eu.kanade.tachiyomi.data.connections.discord.DiscordRPCService
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.data.ocr.OcrChapterResolver
import eu.kanade.tachiyomi.data.ocr.OcrQueueWorkProbe
import eu.kanade.tachiyomi.data.ocr.OcrWorker
import eu.kanade.tachiyomi.data.sync.SyncDataJob
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.NetworkPreferences
import eu.kanade.tachiyomi.ui.base.delegate.SecureActivityDelegate
import eu.kanade.tachiyomi.util.CrashLogUtil
import eu.kanade.tachiyomi.util.system.DeviceUtil
import eu.kanade.tachiyomi.util.system.WebViewUtil
import eu.kanade.tachiyomi.util.system.animatorDurationScale
import eu.kanade.tachiyomi.util.system.cancelNotification
import eu.kanade.tachiyomi.util.system.isDebugBuildType
import eu.kanade.tachiyomi.util.system.isNightlyBuildType
import eu.kanade.tachiyomi.util.system.notify
import eu.kanade.tachiyomi.util.system.telemetryIncluded
import exh.log.CrashlyticsPrinter
import exh.log.EHLogLevel
import exh.log.EnhancedFilePrinter
import exh.log.XLogLogcatLogger
import exh.log.xLogD
import komikun.vpn.MainProcessDetector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import logcat.AndroidLogcatLogger
import logcat.LogPriority
import logcat.LogcatLogger
import mihon.app.di.AppGraph
import mihon.app.di.injekt.KMKMetroInteropModule
import mihon.app.di.injekt.MetroInjektRegistrar
import mihon.app.di.injekt.MetroInteropModule
import mihon.core.metro.AppCoroutineScope
import mihon.core.metro.GraphProvider
import mihon.core.migration.Migration
import mihon.core.migration.MigrationContext
import mihon.core.migration.Migrator
import mihon.core.migration.migrations.CustomInfoJsonToDbMigration
import mihon.core.migration.nextMigrationTarget
import mihon.core.ocr.cache.OcrJob
import mihon.dictionary.host.DictionarySessionOwner
import mihon.telemetry.TelemetryConfig
import okhttp3.Call
import org.conscrypt.Conscrypt
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.DictionaryOcrPreferences
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.i18n.MR
import tachiyomi.presentation.widget.WidgetManager
import timber.log.Timber
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.get
import java.io.File
import java.security.Security
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.concurrent.thread

class App :
    Application(),
    DefaultLifecycleObserver,
    SingletonImageLoader.Factory,
    GraphProvider<AppGraph>,
    // KUN -->
    Configuration.Provider {
    // KUN <--

    override val graph: AppGraph by lazy {
        createGraphFactory<AppGraph.Factory>().create(context = this, isDebugBuild = isDebugBuildType)
    }

    // KUN -->
    /**
     * The WorkManager configuration, i.e. where this app installs its [KomikunWorkerFactory].
     *
     * WorkManager no longer initialises itself with a default configuration: the
     * `androidx.work.WorkManagerInitializer` startup entry is removed in `AndroidManifest.xml`, and
     * `WorkManager.getInstance` asks this app for its configuration on first use instead. Without
     * that removal the default initialiser runs (as a `ContentProvider`, i.e. *before* `onCreate`),
     * WorkManager is already initialised here, and the factory below is never installed —
     * which is fatal, because [OcrWorker] takes six constructor parameters and WorkManager's
     * reflection fallback only knows `(Context, WorkerParameters)`.
     *
     * The factory holds `Lazy<…>` values, so building this configuration (possibly from a headless
     * WorkManager process) constructs no OCR engine or service.
     */
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(
                KomikunWorkerFactory(
                    ocrJob,
                    ocrChapterResolver,
                    dictionaryOcrPreferences,
                    ocrQueueWorkProbe,
                ),
            )
            .build()
    // KUN <--

    @Inject private lateinit var preferenceStore: PreferenceStore

    @Inject private lateinit var basePreferences: BasePreferences

    @Inject private lateinit var privacyPreferences: PrivacyPreferences

    @Inject private lateinit var networkPreferences: NetworkPreferences

    @Inject private lateinit var uiPreferences: UiPreferences

    // Lazy: only the image loader uses these, and process starts without UI (workers, receivers) never build it
    @Inject private lateinit var coverCache: Lazy<CoverCache>

    @Inject private lateinit var networkHelper: Lazy<NetworkHelper>

    @Inject private lateinit var sourceManager: Lazy<SourceManager>

    // KUN -->
    @Inject private lateinit var pagePreviewCache: PagePreviewCache

    @Inject private lateinit var refreshMangaCover: Lazy<RefreshMangaCover>
    // KUN <--

    @Inject private lateinit var extensionManager: Lazy<ExtensionManager>

    @Inject private lateinit var widgetManager: WidgetManager

    @Inject private lateinit var storageManager: StorageManager

    @Inject private lateinit var crashLogUtil: CrashLogUtil

    @Inject private lateinit var injektMetroInteropModule: MetroInteropModule

    @Inject private lateinit var kmkMetroInteropModule: KMKMetroInteropModule

    @Inject private lateinit var migrations: Set<Migration>

    // KUN -->
    // Lazy so the OCR engine/services (and OcrManager) are only built when an OCR worker actually
    // runs, not on every process start (WorkManager also starts headless processes).
    @Inject private lateinit var ocrJob: Lazy<OcrJob>

    @Inject private lateinit var ocrChapterResolver: Lazy<OcrChapterResolver>

    @Inject private lateinit var dictionaryOcrPreferences: Lazy<DictionaryOcrPreferences>

    @Inject private lateinit var ocrQueueWorkProbe: Lazy<OcrQueueWorkProbe>
    // KUN <--

    @Inject @AppCoroutineScope
    private lateinit var scope: CoroutineScope

    private val disableIncognitoReceiver = DisableIncognitoReceiver()

    @SuppressLint("LaunchActivityFromNotification")
    override fun onCreate() {
        super<Application>.onCreate()

        // Must run before the graph is built, since injecting dependencies initializes WebView and the
        // suffix can't be set once a provider exists in the process. Secondary processes die otherwise.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val process = getProcessName()
            if (packageName != process) WebView.setDataDirectorySuffix(process)
        }

        // The graph and the code after it read the default preferences straight away. Loading them takes a disk
        // read, so start it on another thread while the graph is built; the first read then waits less or not at all
        thread(name = "PreferencesPreload") { PreferenceManager.getDefaultSharedPreferences(this) }
        // The first use of Dispatchers.Main finds its factory with a ServiceLoader, which reads the APK
        thread(name = "MainDispatcherPreload") { Dispatchers.Main }

        // Must be installed before member injection: injecting this constructs TrackerManager, whose
        // BaseTracker resolves Context through Injekt during construction.
        Injekt = InjektScope(MetroInjektRegistrar(application = this, graphProvider = this))

        graph.inject(this)
        // KUN -->
        // Drop MyAnimeList tokens issued to a different OAuth client before any tracker work starts.
        graph.trackerManager.myAnimeList.invalidateOAuthIfClientChanged()
        // In-app VPN: register the routing provider so every OkHttp client built from here on is
        // scoped — the interceptor and dedicated pool attach even while the feature is off, so a
        // client cached before enabling still routes afterwards. This is the userspace WG Tunnel
        // proxy (no OS-level VPN slot or VPN service). Main process only: the crash-handler
        // process (`:error_handler`) has no client traffic to route. Building the controller also
        // initializes the WG Tunnel backend runtime before any sticky `TunnelService` can run,
        // since Application.onCreate always runs first.
        // MainProcessDetector resolves the real process name on every supported API (API 28+ via
        // Application.getProcessName, API 26/27 via ActivityThread reflection and
        // /proc/self/cmdline) and fails closed when it cannot tell, so the `:error_handler`
        // crash process (or any other secondary process) never constructs VpnHost/WgTunnelRuntime
        // or installs routing there.
        val isMainProcess: Boolean = MainProcessDetector.isMainProcess(packageName)
        if (isMainProcess) {
            graph.vpnController.installRouting()
        }
        // KUN <--
        Injekt.importModule(injektMetroInteropModule)
        // KUN -->
        Injekt.importModule(kmkMetroInteropModule)
        // KUN <--

        TelemetryConfig.init(
            applicationContext,
            isNightlyBuildType,
            BuildConfig.COMMIT_COUNT,
        )

        // KMK -->
        if (isDebugBuildType) Timber.plant(Timber.DebugTree())
        // KMK <--

        GlobalExceptionHandler.initialize(applicationContext, CrashActivity::class.java)

        // TLS 1.3 support for Android < 10
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Security.insertProviderAt(Conscrypt.newProvider(), 1)
        }

        setupExhLogging() // EXH logging
        if (!LogcatLogger.isInstalled) {
            val minLogPriority = when {
                // KMK -->
                EHLogLevel.isExtraLogging() -> LogPriority.VERBOSE
                // KMK <--
                BuildConfig.DEBUG -> LogPriority.DEBUG
                else -> LogPriority.INFO
            }
            LogcatLogger.install()
            LogcatLogger.loggers += XLogLogcatLogger() // SY Redirect Logcat to XLog
            LogcatLogger.loggers += AndroidLogcatLogger(minLogPriority)
        }

        setupNotificationChannels()

        ProcessLifecycleOwner.get().lifecycle.addObserver(this)

        // Show notification to disable Incognito Mode when it's enabled
        basePreferences.incognitoMode.changes()
            .onEach { enabled ->
                if (enabled) {
                    disableIncognitoReceiver.register()
                    notify(
                        Notifications.ID_INCOGNITO_MODE,
                        Notifications.CHANNEL_INCOGNITO_MODE,
                    ) {
                        setContentTitle(stringResource(MR.strings.pref_incognito_mode))
                        setContentText(stringResource(MR.strings.notification_incognito_text))
                        setSmallIcon(R.drawable.ic_glasses_with_hat_24dp)
                        setColor(ContextCompat.getColor(applicationContext, R.color.ic_launcher))
                        // KUN -->
                        setLargeIcon(BitmapFactory.decodeResource(applicationContext.resources, R.drawable.ic_notification_large))
                        // KUN <--
                        setOngoing(true)

                        val pendingIntent = PendingIntent.getBroadcast(
                            this@App,
                            0,
                            Intent(ACTION_DISABLE_INCOGNITO_MODE).setPackage(BuildConfig.APPLICATION_ID),
                            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE,
                        )
                        setContentIntent(pendingIntent)
                    }
                } else {
                    disableIncognitoReceiver.unregister()
                    cancelNotification(Notifications.ID_INCOGNITO_MODE)
                }
            }
            .launchIn(scope)

        privacyPreferences.analytics
            .changes()
            .onEach(TelemetryConfig::setAnalyticsEnabled)
            .launchIn(scope)

        privacyPreferences.crashlytics
            .changes()
            .onEach(TelemetryConfig::setCrashlyticsEnabled)
            .launchIn(scope)

        setAppCompatDelegateThemeMode(uiPreferences.themeMode.get())

        // KMK -->
        MangaCoverMetadata.load(graph.libraryPreferences)
        // KMK <--

        // Updates widget update
        widgetManager.init(scope)

        // KUN -->
        // The dictionary repository owns the native session; the opt-in preference owns its release.
        // Turning the switch off closes an open session immediately (serialised inside the
        // repository); a background/foreground cycle deliberately does not — see `onTrimMemory`.
        DictionarySessionOwner(
            enabled = dictionaryOcrPreferences.value.enabled.changes(),
            closeSession = { graph.dictionaryRepository.close() },
        ).start(scope)
        // KUN <--

        // KUN -->
        // WorkManager is not initialised here: `workManagerConfiguration` above is consulted lazily
        // by `WorkManager.getInstance` (the default startup initialiser is removed in the manifest),
        // which is the only way to install `KomikunWorkerFactory` — by `onCreate` the default
        // initialiser had already won the race from a `ContentProvider`. See `workManagerConfiguration`.
        // KUN <--
        initializeMigrator()

        // KUN -->
        // A queued tombstone belongs to the server it was recorded for, and `PendingTombstones` owns
        // the invariant (drop every queue when the configured server changes) — but nothing had ever
        // installed that collector. Run it on the app scope next to the migrator, once the graph and
        // the preferences it reads are ready. It skips the server the app starts with, so a plain
        // start-up never drops the queues the app was closed with.
        graph.pendingTombstones.dropWhenServerChanges(scope)
        // KUN <--

        // KUN -->
        // The legacy edits.json import is a migration, but the migration framework folds a failure
        // into the previous chain result, so a failed write would be recorded as done while the file
        // (and the user's edits) are still there and nothing reads them any more. Run it once more
        // after the migrator, while the file exists.
        val legacyImport = scope.async {
            Migrator.await()
            importLegacyCustomInfoIfNeeded()
        }
        // KUN <--

        val syncPreferences: SyncPreferences = Injekt.get()
        val syncTriggerOpt = syncPreferences.getSyncTriggerOptions()
        if (syncPreferences.isSyncEnabled() && syncTriggerOpt.syncOnAppStart) {
            scope.launch {
                // KUN -->
                // A sync started before the import would upload the pre-import state (and could even
                // clear a peer's overrides), so both the migration and the import must land first.
                legacyImport.await()
                // KUN <--
                SyncDataJob.startNow(this@App)
            }
        }
    }

    // KUN -->
    private suspend fun importLegacyCustomInfoIfNeeded() {
        if (!File(getExternalFilesDir(null), "edits.json").exists()) return
        val migration = migrations.filterIsInstance<CustomInfoJsonToDbMigration>().firstOrNull() ?: return
        runCatching {
            migration.invoke(
                MigrationContext(
                    dryrun = false,
                    previousVersion = preferenceStore
                        .getInt(Preference.appStateKey("eh_last_migration_version"), 0)
                        .get(),
                ),
            )
        }.onFailure {
            // Keep the file: the next start tries again.
            logcat(LogPriority.ERROR, it) { "Importing the legacy manga edits failed" }
        }
    }
    // KUN <--

    private fun initializeMigrator() {
        // SY -->
        val legacyVersionCode = preferenceStore.getInt(Preference.appStateKey("eh_last_version_code"), 0)
        // SY <--
        // KUN -->
        // `versionCode` is pinned at 83 in this fork, so passing it as the target made
        // `MigrationStrategyFactory` short-circuit every migration added afterwards (`old >= new`).
        // Track the highest *applied migration version* instead, seeded from the stored version code
        // so builds that already ran migrations keep their history. Each migration then runs exactly
        // once, whatever the app version code does.
        val applied = preferenceStore.getInt(
            Preference.appStateKey("eh_last_migration_version"),
            legacyVersionCode.get(),
        )
        val target = nextMigrationTarget(applied.get(), migrations)
        // KUN <--
        logcat {
            "Migration from ${applied.get()} to $target with ${migrations.size} migration(s)"
        }
        Migrator.initialize(
            old = applied.get(),
            // KUN -->
            new = target,
            // KUN <--
            migrations = migrations.toList(),
            onMigrationComplete = {
                // KUN -->
                logcat { "Updating last migration version to $target" }
                applied.set(target)
                // KUN <--
            },
            // KUN -->
            // Persist each normal migration as it succeeds: a later failure stops the run, so the
            // stored version records the last contiguous success and the failed migration is
            // retried on the next launch instead of being skipped by `old >= new`.
            onMigrationApplied = { version ->
                logcat { "Updating last migration version to $version" }
                applied.set(version)
            },
            // KUN <--
        )
    }

    override fun newImageLoader(context: Context): ImageLoader {
        return ImageLoader.Builder(this).apply {
            // KUN -->
            // Dynamic Call.Factory: resolves the current app-default client per request, so a
            // routing-generation rollover (a source-mode / profile / tunnel change) is picked up
            // without rebuilding the image loader. Source-owned fetchers still prefer their
            // source's client; everything else rides the AppDefault route.
            val callFactory = Call.Factory { request -> networkHelper.value.client.newCall(request) }
            val callFactoryLazy: Lazy<Call.Factory> = lazyOf(callFactory)
            // KUN <--
            val coverCache = coverCache.value
            val sourceManager = sourceManager.value
            // KUN -->
            val coverRefresh = refreshMangaCover.value
            // KUN <--
            components {
                // NetworkFetcher.Factory
                add(OkHttpNetworkFetcherFactory(callFactoryLazy::value))
                // Decoder.Factory
                add(ImageDecoder.Factory(context))
                // Fetcher.Factory
                add(BufferedSourceFetcher.Factory())
                // KUN -->
                add(MangaCoverFetcher.MangaCoverFactory(callFactoryLazy, coverCache, sourceManager, uiPreferences, coverRefresh))
                add(MangaCoverFetcher.MangaFactory(callFactoryLazy, coverCache, sourceManager, uiPreferences, coverRefresh))
                add(MangaCoverFetcher.ChapterThumbnailFactory(callFactoryLazy, sourceManager, uiPreferences, coverCache))
                // KUN <--
                add(ExtensionIconFetcher.ExtensionFactory(context))
                add(ExtensionIconFetcher.SourceFactory(context, extensionManager))
                // Keyer
                add(MangaCoverKeyer(coverCache))
                add(MangaKeyer())
                add(Keyer<ChapterThumbnailImage> { data, _ -> data.url })
                add(InstalledExtensionIconKeyer())
                add(InstalledSourceIconKeyer())
                // SY -->
                add(PagePreviewKeyer())
                add(PagePreviewFetcher.Factory(callFactoryLazy, pagePreviewCache, sourceManager))
                // SY <--
                // Interceptor
                add(CoverRequestInterceptor())
            }

            diskCache(
                DiskCache.Builder()
                    .directory(context.cacheDir.resolve("image_cache"))
                    .maxSizePercent(0.02)
                    .build(),
            )

            memoryCache(
                MemoryCache.Builder()
                    .maxSizePercent(context)
                    .build(),
            )

            crossfade((300 * this@App.animatorDurationScale).toInt())
            allowRgb565(DeviceUtil.isLowRamDevice(this@App))
            // KMK -->
            if (EHLogLevel.isExtraLogging()) logger(DebugLogger())
            // KMK <--

            // Coil spawns a new thread for every image load by default
            fetcherCoroutineContext(Dispatchers.IO.limitedParallelism(8))
            decoderCoroutineContext(Dispatchers.IO.limitedParallelism(3))
        }
            .build()
    }

    override fun onStart(owner: LifecycleOwner) {
        SecureActivityDelegate.onApplicationStart(this)

        val syncPreferences: SyncPreferences = Injekt.get()
        val syncTriggerOpt = syncPreferences.getSyncTriggerOptions()
        if (syncPreferences.isSyncEnabled() && syncTriggerOpt.syncOnAppResume) {
            scope.launch { SyncDataJob.startNow(this@App) }
        }

        // AM (DISCORD) -->
        DiscordRPCService.start(applicationContext)
        // <-- AM (DISCORD)
    }

    override fun onStop(owner: LifecycleOwner) {
        SecureActivityDelegate.onApplicationStopped(this)

        // AM (DISCORD) -->
        DiscordRPCService.stop(applicationContext)
        // <-- AM (DISCORD)
    }

    // KUN -->
    /**
     * A background/foreground cycle does **not** drop the dictionary session: the parsed tree is
     * still valid, and rebuilding it costs seconds on every resume, so `onStop` no longer closes it.
     * The session is released when it is actually dead weight — the user opting out
     * ([DictionarySessionOwner], immediate and serialised) or the system asking for the memory back
     * ([ComponentCallbacks2.TRIM_MEMORY_COMPLETE]).
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level == ComponentCallbacks2.TRIM_MEMORY_COMPLETE) {
            // Off the main thread: `close()` waits for an in-flight lookup to release its monitor.
            scope.launch { graph.dictionaryRepository.close() }
        }
    }
    // KUN <--

    override fun getPackageName(): String {
        try {
            // Override the value passed as X-Requested-With in WebView requests
            val stackTrace = Thread.currentThread().stackTrace
            // KMK -->
            val chromiumClasses = setOf("org.chromium.base.buildinfo", "org.chromium.base.apkinfo")
            val chromiumMethods = setOf("getall", "getpackagename", "<init>")
            // KMK <--
            val isChromiumCall = stackTrace.any { trace ->
                trace.className.lowercase() in chromiumClasses &&
                    trace.methodName.lowercase() in chromiumMethods
            }

            if (isChromiumCall) return WebViewUtil.spoofedPackageName(applicationContext)
        } catch (_: Exception) {
        }

        return super.getPackageName()
    }

    private fun setupNotificationChannels() {
        try {
            Notifications.createChannels(this)
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to modify notification channels" }
        }
    }

    // EXH
    private fun setupExhLogging() {
        EHLogLevel.init(
            this,
            // KMK -->
            isDebugBuildType = isDebugBuildType,
            // KMK <--
        )

        val logLevel = when {
            // KMK -->
            EHLogLevel.isExtremeLogging() -> LogLevel.ALL
            EHLogLevel.isExtraLogging() -> LogLevel.DEBUG
            // KMK <--
            else -> LogLevel.WARN
        }

        val logConfig = LogConfiguration.Builder()
            .logLevel(logLevel)
            .disableStackTrace()
            .disableBorder()
            .build()

        val printers = mutableListOf<Printer>(AndroidPrinter())

        val logFolder = storageManager.getLogsDirectory()

        if (logFolder != null) {
            val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault())

            printers += EnhancedFilePrinter
                .Builder(logFolder) {
                    fileNameGenerator = object : DateFileNameGenerator() {
                        override fun generateFileName(logLevel: Int, timestamp: Long): String {
                            return super.generateFileName(
                                logLevel,
                                timestamp,
                            ) + "-${BuildConfig.BUILD_TYPE}.txt"
                        }
                    }
                    flattener { timeMillis, level, tag, message ->
                        "${dateFormat.format(timeMillis)} ${LogLevel.getShortLevelName(level)}/$tag: $message"
                    }
                    backupStrategy = NeverBackupStrategy()
                }
        }

        // Install Crashlytics in prod
        if (telemetryIncluded) {
            printers += CrashlyticsPrinter(LogLevel.ERROR)
        }

        XLog.init(
            logConfig,
            *printers.toTypedArray(),
        )

        xLogD("Application booting...")
        xLogD(crashLogUtil.getDebugInfo())
    }

    private inner class DisableIncognitoReceiver : BroadcastReceiver() {
        private var registered = false

        override fun onReceive(context: Context, intent: Intent) {
            basePreferences.incognitoMode.set(false)
        }

        fun register() {
            if (!registered) {
                ContextCompat.registerReceiver(
                    this@App,
                    this,
                    IntentFilter(ACTION_DISABLE_INCOGNITO_MODE),
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                registered = true
            }
        }

        fun unregister() {
            if (registered) {
                unregisterReceiver(this)
                registered = false
            }
        }
    }
}

private const val ACTION_DISABLE_INCOGNITO_MODE = "tachi.action.DISABLE_INCOGNITO_MODE"

// KUN -->
/**
 * Builds the app's WorkManager workers that need Metro-provided dependencies (contract §3.1).
 *
 * `:core:ocr`'s `OcrJob` is a plain coroutine runner (the module may not depend on WorkManager), so
 * the app wraps it in [OcrWorker] and supplies the Metro-built services here. Returning `null` for
 * every other worker delegates to WorkManager's default reflection factory, so existing workers are
 * untouched.
 */
private class KomikunWorkerFactory(
    private val ocrJob: Lazy<OcrJob>,
    private val ocrChapterResolver: Lazy<OcrChapterResolver>,
    // KUN -->
    // The combined dictionary/OCR opt-in gates a persisted queue run (see `OcrWorker.doWork`), and
    // the persisted queue itself decides whether there is anything to run at all.
    private val dictionaryOcrPreferences: Lazy<DictionaryOcrPreferences>,
    private val ocrQueueWorkProbe: Lazy<OcrQueueWorkProbe>,
    // KUN <--
) : WorkerFactory() {
    override fun createWorker(
        appContext: Context,
        workerClassName: String,
        workerParameters: WorkerParameters,
    ): ListenableWorker? = when (workerClassName) {
        OcrWorker::class.java.name -> OcrWorker(
            appContext,
            workerParameters,
            ocrJob.value,
            ocrChapterResolver.value,
            dictionaryOcrPreferences.value,
            ocrQueueWorkProbe.value,
        )
        else -> null
    }
}
// KUN <--
