// SPDX-License-Identifier: GPL-3.0-or-later
// KUN -->
// The post-download OCR hook decisions and the OCR worker's run gate, as pure functions.
//
// Two different rules live here on purpose, because they must not be confused:
//
//  * the queue **metadata** (`OcrManager.markChapterReadyForOcr`) is always maintained, even while
//    the combined dictionary/OCR opt-in is off, so a chapter queued before the user switched the
//    feature off is promoted from `WAITING_DOWNLOAD` to `PENDING` as soon as its download finishes
//    instead of being stranded there;
//  * the **actions** (auto-queue, starting the worker) are gated: while off, nothing is queued and
//    no worker run is started.
//
// Keeping the action truth table here (rather than inline in `Downloader`/`OcrWorker`, whose
// Android construction is not unit-testable) is what makes "promotion does not bypass the switch"
// an executable test. The other half — "metadata does not depend on the switch" — is pinned by
// `OcrManager.markChapterReadyForOcr` being ungated (`OcrManagerOptInTest`) and by the call-site
// guard that `Downloader` calls it unconditionally (`OcrPolicySourceWiringTest`).
// KUN <--
package eu.kanade.tachiyomi.data.ocr

/** What the download pipeline may do after a chapter finished downloading. */
data class DownloadOcrActions(
    /** Queue this chapter for OCR now (`OcrPreferences.autoOnDownload`). */
    val queue: Boolean,
    /** Kick [OcrWorker] so a promoted/queued task drains. */
    val startWorker: Boolean,
    // KUN -->
    /**
     * Drop the chapter's queue task: the inline run already recognised every page, so the task
     * would only re-read a chapter whose results (and baked `.mokuro`) are already there.
     */
    val dropTask: Boolean = false,
    // KUN <--
)

/** What a failed queue run reports back to WorkManager (see [OcrRuntimePolicy.workerFailureDisposition]). */
enum class OcrWorkerFailure {
    /** Ask WorkManager to run the worker again; the queue is left runnable for that run. */
    RETRY,

    /** Terminal: the run has used every attempt, so the failure stands. */
    FAIL,
}

object OcrRuntimePolicy {

    /**
     * How many attempts one queue run may take before a failure is terminal.
     *
     * Failures used to be terminal on the first exception: `OcrWorker` returned a terminal result,
     * the tasks the run had not reached stayed `ERROR`, and nothing ran them again until the user
     * retried by hand. A transient cause (a lock held by the download, a full disk, a decoder
     * hiccup) then cost the whole queue. The cap keeps a permanently broken chapter from retrying
     * forever — WorkManager would otherwise back off and re-run it for the life of the app.
     */
    const val OCR_WORKER_MAX_ATTEMPTS = 3

    /**
     * The retry decision for a failed run: [OcrWorkerFailure.RETRY] while the attempt count is below
     * [OCR_WORKER_MAX_ATTEMPTS] (`0` on the first run), then [OcrWorkerFailure.FAIL]. The queue
     * status follows it: only a terminal failure leaves the failed tasks `ERROR`; on a retry they are
     * requeued (`OcrManager.requeueFailedTasks`), because an `ERROR` task is not runnable and the
     * retried run would otherwise have nothing to do.
     */
    fun workerFailureDisposition(runAttemptCount: Int): OcrWorkerFailure =
        if (runAttemptCount < OCR_WORKER_MAX_ATTEMPTS) OcrWorkerFailure.RETRY else OcrWorkerFailure.FAIL

    /**
     * The download hook's action truth table. It is evaluated **after**
     * `OcrManager.markChapterReadyForOcr` was called unconditionally: that promotion is queue
     * metadata, not a policy decision (there is deliberately no `enabled` argument here that could
     * gate it, and `OcrManagerOptInTest` pins that it still works while off). [promoted] is that
     * call's result; [autoOnDownload] is the user's queue-on-download preference.
     *
     * [inlineBaked] is the inline run's outcome (`InlineOcrSession.bake`): true means every page of
     * the chapter was already recognised during its download and baked into it. Nothing is left for
     * the queue to do, so the task the metadata just promoted is dropped instead of being run a
     * second time.
     */
    fun downloadActions(
        enabled: Boolean,
        promoted: Boolean,
        autoOnDownload: Boolean,
        // KUN -->
        inlineBaked: Boolean = false,
        // KUN <--
    ): DownloadOcrActions = when {
        // KUN -->
        // A complete inline run supersedes every other rule: re-running the queue over a chapter that
        // is already fully recognised (and baked) would only spend the engine on cache hits.
        inlineBaked -> DownloadOcrActions(queue = false, startWorker = false, dropTask = enabled)
        // KUN <--
        // Off: the metadata was already updated, but nothing may run.
        !enabled -> DownloadOcrActions(queue = false, startWorker = false)
        // A task queued earlier is now ready: it is already in the queue, just drain it.
        promoted -> DownloadOcrActions(queue = false, startWorker = true)
        autoOnDownload -> DownloadOcrActions(queue = true, startWorker = true)
        else -> DownloadOcrActions(queue = false, startWorker = false)
    }

    // KUN -->
    /**
     * Whether a chapter's pages may be OCR'd **while they download** and baked into the chapter as a
     * `.mokuro` (`InlineChapterOcr`).
     *
     * Every input is a hard requirement, and each one stands for a way the bake could go wrong:
     *  * [enabled] — the combined dictionary/OCR opt-in. Off means no engine work at all, so a
     *    download stays byte-for-byte what it was.
     *  * [autoOnDownload] — the user's "OCR on download" preference. It is the only place the user
     *    asks for a chapter to be recognised without opening it, and this is that recognition, one
     *    step earlier; no new setting is introduced.
     *  * [persistsResults] — the per-manga source policy. A `.mokuro`-only policy means "read the
     *    sidecar, never run the engine", so baking engine output would contradict the user's choice
     *    (and its pages could not be cached under the reader's variant either).
     *  * [usesMokuro] — the same policy must also **read** a sidecar. `PADDLE` persists results but
     *    never consults one (`ReaderOcrBlockLoader`: `if (source.usesMokuro)`), so baking for it
     *    would spend a whole recognition pass on a file nothing opens — and still drop the queue task.
     *  * [modelsReady] — `ModelDownloader.isPaddleDownloaded`: every release publishes identically
     *    named files, so only the marker proves the *selected* detector/recogniser is installed. A
     *    superseded install would bake chapters with the previous detector, permanently.
     *  * [engineAvailable] — the engine can actually run (its `.so` and weights initialise). Without
     *    it `recognizePage` answers an empty list, which must never be baked as "no text here".
     *
     * The last two are **suppliers**, not values, and they are asked only after every cheap input
     * already holds: `isPaddleDownloaded` parses the cached model manifest and `isAvailable()`
     * *initialises the native engine* (`System.loadLibrary` + `nativeInit`), so evaluating either one
     * for a download that will not be OCR'd would make "off" cost engine work on every chapter.
     */
    fun shouldOcrInline(
        enabled: Boolean,
        autoOnDownload: Boolean,
        persistsResults: Boolean,
        usesMokuro: Boolean,
        modelsReady: () -> Boolean,
        engineAvailable: () -> Boolean,
    ): Boolean = enabled && autoOnDownload && persistsResults && usesMokuro &&
        modelsReady() && engineAvailable()
    // KUN <--

    /**
     * Whether a queue run may be started ([OcrWorker.start] / `OcrWorker.doWork` / the launch-time
     * resume). Off means: no run, and the persisted queue is left untouched for when it is on.
     */
    fun shouldRunQueue(enabled: Boolean): Boolean = enabled

    /**
     * Whether to kick a queue run now: the feature must be on, there must be work a run would
     * process, **and** the models the engine will load must be the ones the current selection
     * resolves to. This is what keeps a launch/rotation from starting a foreground worker on an empty
     * queue, while still resuming a promoted `PENDING` task after the switch is turned back on.
     *
     * [runnableWork] comes from `OcrQueueWorkProbe` → `OcrStore.hasRunnableTasks`, i.e. the one
     * predicate in `:core:ocr` (`hasRunnableStatuses`); this policy only composes it with the switch.
     *
     * [modelsReady] is `ModelDownloader.isPaddleDownloaded` — the cheap, synchronous check that the
     * **installed** release is the selected one (a marker read plus a few `stat`s, never a download).
     * It is a hard input because every release publishes identically named files: an install whose
     * models are superseded by the selection (an upgrade across a detector change) would otherwise
     * OCR the first batch with the previous detector and mark those chapters `COMPLETED`, and nothing
     * re-runs a completed chapter. Declining here is not a dead end — `MainActivity`'s model
     * migration (or the Settings CTA) installs the selected release, and the next run picks the queue
     * up intact.
     */
    fun shouldResumeQueue(enabled: Boolean, runnableWork: Boolean, modelsReady: Boolean): Boolean =
        enabled && runnableWork && modelsReady

    /**
     * The one-shot upgrade migration: whether launch should fetch [selectedRelease] because the
     * models on disk are a **superseded or unidentifiable install**.
     *
     * Why it exists: every release publishes identically named files — the detector name is shared,
     * only its bytes differ — so a build that changed the selection left the previous installation in
     * place, and only the Settings status row ever noticed. Without this, an upgraded install kept
     * running whatever detector an older build installed, silently.
     *
     * The two guards keep it from changing first-run behaviour:
     *  * [enabled] — the combined dictionary/OCR opt-in. Off means nothing at all happens, exactly as
     *    for every other OCR action.
     *  * [modelFilesPresent] — a **fresh install has no model files**, so it keeps the manual download
     *    (the settings CTA); the migration must never turn a first launch into a ~31 MB download.
     *    Files with no marker at all ([installedRelease] null) still count as a legacy install.
     *
     * [installedRelease] is `ModelDownloader.installedRelease` (the release the last completed,
     * hash-verified install recorded); [selectedRelease] is the release the current selection
     * resolves to.
     */
    fun shouldMigrateModels(
        enabled: Boolean,
        installedRelease: String?,
        modelFilesPresent: Boolean,
        selectedRelease: String,
    ): Boolean {
        if (!enabled) return false
        // Already the selected release: nothing to migrate (the common case on every later launch).
        if (installedRelease == selectedRelease) return false
        // A marker naming another release is conclusive on its own; otherwise only real model files
        // (a pre-marker install) justify a download.
        return installedRelease != null || modelFilesPresent
    }
}
