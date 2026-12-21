package eu.kanade.tachiyomi.data.download

import android.content.Context
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.asFlow
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.util.system.activeNetworkState
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mihon.app.di.AppGraph
import mihon.core.metro.metroGraph
import tachiyomi.domain.download.service.DownloadPreferences
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds
import tachiyomi.i18n.R as I18nR

/**
 * This worker owns the lifecycle of the downloader: it starts the downloader and stops it when the
 * worker is stopped by the system or there's no suitable network available.
 */
class DownloadWorker(private val context: Context, workerParams: WorkerParameters) : CoroutineWorker(context, workerParams) {

    private val graph: AppGraph = context.metroGraph()

    @Inject private lateinit var downloadManager: DownloadManager

    // KUN -->
    @Inject private lateinit var downloader: Downloader
    // KUN <--

    @Inject private lateinit var downloadPreferences: DownloadPreferences

    init {
        graph.inject(this)
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val notification = applicationContext.notificationBuilder(Notifications.CHANNEL_DOWNLOADER_PROGRESS) {
            setContentTitle(applicationContext.getString(I18nR.string.download_notifier_downloader_title))
            setSmallIcon(android.R.drawable.stat_sys_download)
            setColor(ContextCompat.getColor(applicationContext, R.color.ic_launcher))
            // KUN -->
            setLargeIcon(BitmapFactory.decodeResource(context.resources, R.drawable.ic_notification_large))
            // KUN <--
        }.build()
        return ForegroundInfo(
            Notifications.ID_DOWNLOAD_CHAPTER_PROGRESS,
            notification,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            },
        )
    }

    override suspend fun doWork(): Result {
        // KUN -->
        // Claim this run before anything else: a REPLACE'd old worker's finally must not stop a
        // downloader a newer worker already owns or started (see `DownloadWorkerOwnership.finish`).
        val workerId = ownership.claim()
        var networkIssue: DownloadNetworkIssue? = null
        try {
            networkIssue = networkIssue()
            if (networkIssue != null) {
                // KUN -->
                // Stop/warn once here even when the downloader is not running (the old top branch did
                // the same); ownership makes that stop safe against a concurrently started worker.
                val message = networkIssueMessage(networkIssue)
                withContext(NonCancellable) {
                    ownership.finish(workerId) { downloadManager.downloaderStop(message) }
                }
                // KUN <--
                // Offline is transient and retries; Wi-Fi-only on a non-Wi-Fi network does not loop
                // retries (the UNMETERED constraint normally prevents reaching this at all).
                return if (DownloadWorkerPolicy.shouldRetryForNetwork(networkIssue)) {
                    Result.retry()
                } else {
                    Result.success()
                }
            }

            val started = downloadManager.downloaderStart()
            if (!DownloadWorkerPolicy.shouldMonitorAfterStart(started, downloadManager.isRunning)) {
                // `start()` waits for the persisted queue restore; false with nothing running means
                // there is genuinely nothing queued (not a failure worth retrying).
                return Result.success()
            }

            setForegroundSafely()

            while (networkIssue == null && downloadManager.isRunning) {
                delay(1.seconds)
                networkIssue = networkIssue()
            }

            return when {
                networkIssue != null -> if (DownloadWorkerPolicy.shouldRetryForNetwork(networkIssue)) {
                    Result.retry()
                } else {
                    Result.success()
                }
                // The downloader's start was deferred behind a stuck previous run; retry with
                // WorkManager backoff instead of silently leaving queued chapters untouched.
                DownloadWorkerPolicy.shouldRetryDeferredStart(downloader.isStartDeferred) -> Result.retry()
                else -> Result.success()
            }
        } finally {
            // Stopped by WorkManager means already canceled; NonCancellable still reaches the stop.
            // `finish` runs the ownership check and the stop under one lock so a concurrently
            // claiming replacement cannot have its newly started downloader stopped by this worker.
            withContext(NonCancellable) {
                ownership.finish(workerId) {
                    if (DownloadWorkerPolicy.shouldStopOnFinish(
                            isRunning = downloadManager.isRunning,
                            networkIssue = networkIssue,
                            isStopped = isStopped,
                        )
                    ) {
                        downloadManager.downloaderStop(networkIssue?.let(::networkIssueMessage))
                    }
                }
            }
        }
        // KUN <--
    }

    // KUN -->
    private fun networkIssue(): DownloadNetworkIssue? {
        val state = applicationContext.activeNetworkState()
        return DownloadWorkerPolicy.networkIssue(
            isOnline = state.isOnline,
            wifiOnly = downloadPreferences.downloadOnlyOverWifi.get(),
            isWifi = state.isWifi,
        )
    }

    private fun networkIssueMessage(issue: DownloadNetworkIssue): String = when (issue) {
        DownloadNetworkIssue.OFFLINE -> applicationContext.getString(I18nR.string.download_notifier_no_network)
        DownloadNetworkIssue.WIFI_ONLY -> applicationContext.getString(I18nR.string.download_notifier_text_only_wifi)
    }
    // KUN <--

    companion object {
        private const val TAG = "Downloader"

        // KUN -->
        private val ownership = DownloadWorkerOwnership()
        // KUN <--

        fun start(context: Context) {
            // KUN -->
            // Match the WorkManager constraint to the user's Wi-Fi-only preference: UNMETERED keeps
            // the worker from running on metered mobile data at all, instead of spinning retries
            // through the runtime network check. CONNECTED still allows normal mobile downloads.
            val graph: AppGraph = context.metroGraph()
            val networkType = DownloadWorkerPolicy.networkConstraint(
                wifiOnly = graph.downloadPreferences.downloadOnlyOverWifi.get(),
            )
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(networkType)
                .build()
            // KUN <--
            val request = OneTimeWorkRequestBuilder<DownloadWorker>()
                .addTag(TAG)
                // KUN -->
                .setConstraints(constraints)
                // KUN <--
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(TAG, ExistingWorkPolicy.REPLACE, request)
        }

        fun isRunningFlow(context: Context): Flow<Boolean> {
            return WorkManager.getInstance(context)
                .getWorkInfosForUniqueWorkLiveData(TAG)
                .asFlow()
                .map { list -> list.count { it.state == WorkInfo.State.RUNNING } == 1 }
        }
    }
}

// KUN -->
/**
 * The worker's lifecycle decisions, kept pure so the JVM can pin them without an Android
 * WorkManager harness.
 */
internal enum class DownloadNetworkIssue {
    /** No validated network connection at all. */
    OFFLINE,

    /** Wi-Fi-only is on but the active network is not Wi-Fi. */
    WIFI_ONLY,
}

internal object DownloadWorkerPolicy {

    /** Which network problem blocks downloads, if any. */
    fun networkIssue(isOnline: Boolean, wifiOnly: Boolean, isWifi: Boolean): DownloadNetworkIssue? = when {
        !isOnline -> DownloadNetworkIssue.OFFLINE
        wifiOnly && !isWifi -> DownloadNetworkIssue.WIFI_ONLY
        else -> null
    }

    /**
     * Only an offline/transient issue retries. A Wi-Fi-only mismatch must not spin retries forever
     * (the request's UNMETERED constraint normally keeps the worker from running then).
     */
    fun shouldRetryForNetwork(issue: DownloadNetworkIssue?): Boolean = issue == DownloadNetworkIssue.OFFLINE

    /** The WorkManager network constraint matching the Wi-Fi-only preference. */
    fun networkConstraint(wifiOnly: Boolean): NetworkType =
        if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED

    /**
     * Whether a start that timed out waiting for the previous run should be retried. A user
     * pause/stop clears the deferred flag, so only a stuck handoff reaches this.
     */
    fun shouldRetryDeferredStart(startDeferred: Boolean): Boolean = startDeferred

    /**
     * Whether this worker should proceed to monitor the downloader. `started` means it launched a
     * run; `isRunning` means another (or a REPLACE'd) worker already has one running, which this
     * worker should monitor rather than fail with. Both false means there is nothing queued.
     */
    fun shouldMonitorAfterStart(started: Boolean, isRunning: Boolean): Boolean = started || isRunning

    /**
     * Whether this worker's final block should stop the downloader. Restored original semantics:
     * only a running downloader is stopped from `finally`; ownership itself (only the newest worker
     * reaches this block) is enforced by [DownloadWorkerOwnership.finish].
     */
    fun shouldStopOnFinish(
        isRunning: Boolean,
        networkIssue: DownloadNetworkIssue?,
        isStopped: Boolean,
    ): Boolean = isRunning && (networkIssue != null || isStopped)
}

/**
 * Identifies the newest DownloadWorker invocation in this process. Each worker claims an id at the
 * start of `doWork`; only the current owner may stop the shared downloader when finishing.
 *
 * [claim] and [finish] share one [Mutex] so a replacement cannot claim and start a new downloader
 * between an old worker's ownership check and its stop.
 */
internal class DownloadWorkerOwnership {
    private val mutex = Mutex()
    private val nextId = AtomicLong(0L)

    @Volatile
    private var owner = 0L

    suspend fun claim(): Long = mutex.withLock {
        nextId.incrementAndGet().also { owner = it }
    }

    fun isOwner(id: Long): Boolean = owner == id

    suspend fun finish(id: Long, block: suspend () -> Unit) {
        mutex.withLock {
            if (owner != id) return
            try {
                block()
            } finally {
                owner = 0L
            }
        }
    }
}
// KUN <--
