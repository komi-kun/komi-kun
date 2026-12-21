// KUN -->
package eu.kanade.tachiyomi.data.download

import androidx.work.NetworkType
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Guards the download worker's lifecycle decisions: a transient network issue retries instead of
 * failing forever, an empty queue is a success, and a REPLACE'd old worker cannot stop the newer
 * worker's downloader.
 */
class DownloadWorkerLifecycleTest {

    @Test
    fun `only an offline network issue retries, not a wifi-only mismatch`() {
        DownloadWorkerPolicy.networkIssue(isOnline = false, wifiOnly = true, isWifi = false) shouldBe
            DownloadNetworkIssue.OFFLINE
        DownloadWorkerPolicy.networkIssue(isOnline = true, wifiOnly = true, isWifi = false) shouldBe
            DownloadNetworkIssue.WIFI_ONLY
        DownloadWorkerPolicy.networkIssue(isOnline = true, wifiOnly = true, isWifi = true) shouldBe null
        DownloadWorkerPolicy.networkIssue(isOnline = true, wifiOnly = false, isWifi = false) shouldBe null

        // The old code returned retry for both issues; Wi-Fi-only on mobile must not spin forever.
        DownloadWorkerPolicy.shouldRetryForNetwork(DownloadNetworkIssue.OFFLINE) shouldBe true
        DownloadWorkerPolicy.shouldRetryForNetwork(DownloadNetworkIssue.WIFI_ONLY) shouldBe false
        DownloadWorkerPolicy.shouldRetryForNetwork(null) shouldBe false
        DownloadWorkerPolicy.shouldRetryDeferredStart(true) shouldBe true
        DownloadWorkerPolicy.shouldRetryDeferredStart(false) shouldBe false
    }

    @Test
    fun `the request network constraint follows the wifi-only preference`() {
        DownloadWorkerPolicy.networkConstraint(wifiOnly = true) shouldBe NetworkType.UNMETERED
        DownloadWorkerPolicy.networkConstraint(wifiOnly = false) shouldBe NetworkType.CONNECTED
    }

    @Test
    fun `an unstarted empty run is nothing to do while an already running downloader is monitored`() {
        // Both false: start() awaited the restore and found no queued downloads — success, not failure.
        DownloadWorkerPolicy.shouldMonitorAfterStart(started = false, isRunning = false) shouldBe false
        // A REPLACE'd worker can find the previous downloader still running and must monitor it.
        DownloadWorkerPolicy.shouldMonitorAfterStart(started = false, isRunning = true) shouldBe true
        DownloadWorkerPolicy.shouldMonitorAfterStart(started = true, isRunning = false) shouldBe true
        DownloadWorkerPolicy.shouldMonitorAfterStart(started = true, isRunning = true) shouldBe true
    }

    @Test
    fun `a canceled old worker does not stop a downloader another worker owns`() = kotlinx.coroutines.runBlocking<Unit> {
        // The REPLACE race: new worker claimed ownership, old worker's finally runs with isStopped.
        val ownership = DownloadWorkerOwnership()
        val old = ownership.claim()
        val new = ownership.claim()
        var oldStopped = false
        ownership.finish(old) { oldStopped = true }
        oldStopped shouldBe false
        ownership.isOwner(new) shouldBe true

        // Still the owner: a network watchdog stop must run while the downloader is running.
        var networkStopped = false
        ownership.finish(new) {
            if (DownloadWorkerPolicy.shouldStopOnFinish(
                    isRunning = true,
                    networkIssue = DownloadNetworkIssue.OFFLINE,
                    isStopped = false,
                )
            ) {
                networkStopped = true
            }
        }
        networkStopped shouldBe true
        ownership.isOwner(new) shouldBe false
    }

    @Test
    fun `stop on finish only stops a running downloader, as before`() {
        DownloadWorkerPolicy.shouldStopOnFinish(
            isRunning = true,
            networkIssue = DownloadNetworkIssue.OFFLINE,
            isStopped = false,
        ) shouldBe true
        DownloadWorkerPolicy.shouldStopOnFinish(
            isRunning = true,
            networkIssue = DownloadNetworkIssue.WIFI_ONLY,
            isStopped = false,
        ) shouldBe true
        DownloadWorkerPolicy.shouldStopOnFinish(
            isRunning = true,
            networkIssue = null,
            isStopped = true,
        ) shouldBe true
        // The old `isRunning &&` guard: a non-running downloader must not be stopped from finally.
        DownloadWorkerPolicy.shouldStopOnFinish(
            isRunning = false,
            networkIssue = DownloadNetworkIssue.OFFLINE,
            isStopped = false,
        ) shouldBe false
        DownloadWorkerPolicy.shouldStopOnFinish(
            isRunning = false,
            networkIssue = DownloadNetworkIssue.WIFI_ONLY,
            isStopped = false,
        ) shouldBe false
        // Paused/stopped by the user is not an error stop and must not stop a newer run.
        DownloadWorkerPolicy.shouldStopOnFinish(
            isRunning = false,
            networkIssue = null,
            isStopped = true,
        ) shouldBe false
        DownloadWorkerPolicy.shouldStopOnFinish(
            isRunning = true,
            networkIssue = null,
            isStopped = false,
        ) shouldBe false
    }

    @Test
    fun `ownership belongs only to the newest worker and an old finish cannot clear it`() =
        kotlinx.coroutines.runBlocking<Unit> {
            val ownership = DownloadWorkerOwnership()

            val old = ownership.claim()
            ownership.isOwner(old) shouldBe true
            val new = ownership.claim()

            // New claim takes over; old worker's finally must be a no-op.
            ownership.isOwner(old) shouldBe false
            ownership.isOwner(new) shouldBe true
            var oldRan = false
            ownership.finish(old) { oldRan = true }
            oldRan shouldBe false
            ownership.isOwner(new) shouldBe true
            var newRan = false
            ownership.finish(new) { newRan = true }
            newRan shouldBe true
            ownership.isOwner(new) shouldBe false
        }

    @Test
    fun `the worker source enforces constraints, retry and ownership`() {
        val worker = File("src/main/java/eu/kanade/tachiyomi/data/download/DownloadWorker.kt").readText()
        val doWork = functionBody(worker, "override suspend fun doWork()")

        // Network retry instead of permanent failure.
        doWork shouldContainSource """DownloadWorkerPolicy\.shouldRetryForNetwork\("""
        doWork shouldContainSource """Result\.retry\(\)"""
        worker shouldNotContain "Result.failure()"
        // Wait/takeover rules.
        doWork shouldContainSource """DownloadWorkerPolicy\.shouldMonitorAfterStart\("""
        doWork shouldContainSource """DownloadWorkerPolicy\.shouldStopOnFinish\("""
        doWork shouldContainSource """DownloadWorkerPolicy\.shouldRetryDeferredStart\(downloader\.isStartDeferred\)"""
        doWork shouldContainSource """ownership\.finish\(workerId\)"""
        // Network constraint on the request, selected from the Wi-Fi-only preference.
        val start = functionBody(worker, "fun start(context: Context)")
        start shouldContainSource """DownloadWorkerPolicy\.networkConstraint\("""
        start shouldContainSource """downloadOnlyOverWifi\.get\(\)"""
        start shouldContainSource """\.setRequiredNetworkType\(\s*networkType\s*\)"""
    }

    @Test
    fun `the downloader source awaits restore, commits after installing, and uses the bounded handoff`() {
        val downloader = File("src/main/java/eu/kanade/tachiyomi/data/download/Downloader.kt").readText()

        val start = functionBody(downloader, "suspend fun start()")
        start shouldContainSource """awaitRestore\(\)"""
        val queueChapters = functionBody(downloader, "suspend fun queueChapters(")
        queueChapters shouldContainSource """wasEmpty\s*\|\|\s*!hasStarted"""
        downloader shouldContainSource """installRestoredDownloads\(restored\.downloads\)"""
        downloader shouldContainSource """store\.commitRestored\(restored,\s*kept\)"""
        val launch = functionBody(downloader, "private fun launchDownloaderJob()")
        launch shouldContainSource """runHandoff\.withRun\s*\{"""
        launch shouldContainSource """isStartDeferred\s*=\s*true"""
        launch shouldContainSource """logged|logcat|not starting another"""
        val updateQueue = functionBody(downloader, "suspend fun updateQueue(")
        updateQueue shouldContainSource """store\.replaceQueue\(previous\s*=\s*queue,\s*downloads\s*=\s*downloads\)"""
        updateQueue shouldNotContain "store.clear()"
        // The old unbounded NonCancellable join must not come back.
        downloader shouldNotContain "withContext(NonCancellable) { previousJob?.join() }"
    }

    private fun functionBody(source: String, marker: String): String {
        val at = source.indexOf(marker)
        check(at >= 0) { "missing function marker: $marker" }
        val open = source.indexOf('{', at)
        check(open > at) { "missing function body: $marker" }
        var depth = 0
        for (i in open until source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(open, i + 1)
                }
            }
        }
        error("unterminated function body: $marker")
    }

    private infix fun String.shouldContainSource(pattern: String) {
        if (!Regex(pattern).containsMatchIn(this)) {
            throw AssertionError("expected source to contain /$pattern/")
        }
    }

    private infix fun String.shouldNotContain(literal: String) {
        if (contains(literal)) {
            throw AssertionError("expected source not to contain \"$literal\"")
        }
    }
}
// KUN <--
