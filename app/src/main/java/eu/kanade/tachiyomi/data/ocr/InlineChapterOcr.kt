// SPDX-License-Identifier: GPL-3.0-or-later
// KUN -->
// Inline OCR of a chapter **while its pages are still downloading** (03 §4/§5).
//
// Today's pipeline recognises a chapter only after the fact: `OcrWorker` re-opens the finished CBZ
// and runs the engine over it a second time. This runs the engine on each page as it lands on disk
// instead — the recognition of page N overlapping the download of page N+1 — and, once the download
// has validated, bakes the results into a `.mokuro` **inside** the chapter artifact
// (`<chapterDirName>.mokuro`), where the reader finds it without any extra pass over the archive.
//
// The gate is `OcrPreferences.autoOnDownload` (the existing switch; there is no new UI): the user who
// asked for "OCR on download" gets the chapter recognised during its download instead of after it.
// Everything here is best-effort — a failure leaves today's queue behaviour untouched, so the
// chapter is still recognised later by the worker, just without a baked `.mokuro`.
// KUN <--
package eu.kanade.tachiyomi.data.ocr

import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.source.model.Page
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import mihon.core.ocr.OcrEngine
import mihon.core.ocr.OcrLanguage
import mihon.core.ocr.OcrPreferences
import mihon.core.ocr.cache.MokuroChapterLoader
import mihon.core.ocr.cache.OcrCacheKey
import mihon.core.ocr.cache.OcrManager
import mihon.core.ocr.mokuro.MokuroPage
import mihon.core.ocr.mokuro.MokuroProvenance
import mihon.core.ocr.mokuro.MokuroWriter
import mihon.core.ocr.paddle.ModelDownloader
import tachiyomi.core.common.ocr.ReaderOcrSource
import tachiyomi.core.common.preference.DictionaryOcrPreferences
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/**
 * Starts the inline OCR run of one chapter download.
 *
 * Builds the per-download [InlineOcrSession] the downloader feeds each finished page to, or answers
 * null when the gate is closed — which is the normal case, and means the download is exactly what it
 * was before this feature existed.
 */
@Inject
@SingleIn(AppScope::class)
class InlineChapterOcr(
    private val ocrManager: OcrManager,
    private val ocrPreferences: OcrPreferences,
    private val languageResolver: OcrLanguageResolver,
    private val dictionaryOcrPreferences: DictionaryOcrPreferences,
    private val modelDownloader: ModelDownloader,
    private val engine: OcrEngine,
) {
    // KUN -->
    /**
     * The **shared** page-work permit pool, keyed by the `parallelOcrLimit` it was sized for.
     *
     * What it bounds is the work this feature does **around** the engine, not the engine itself:
     * `PaddleOcrEngine` already caps native inference process-wide (`inferPermits`), so the permits
     * are what keep a download batch from holding `parallelSourceLimit × pages` decoded page buffers
     * in memory at once and from issuing that many `OcrCacheManager` writes in parallel. Only
     * **inline sessions** take a permit: the queue runner caps its own chapters with the same
     * `parallelOcrLimit` preference and the reader recognises pages on demand without one.
     *
     * One session exists per chapter and `Downloader.launchSourceJob` runs one chapter per source
     * concurrently, so a per-session semaphore made that bound `parallelOcrLimit × active sources`
     * while the preference reads as a global cap. The pool therefore lives on this app-scoped
     * singleton and every session borrows it.
     *
     * Replaced only when the preference value differs from the live one. Sessions that already
     * captured the previous pool finish on it (bounded drift: a limit change mid-download lets the
     * in-flight chapters over-subscribe until they end, instead of blocking on a pool they cannot
     * reach); nothing is acquired for the swap itself, so no permit can leak.
     */
    private val permitPool = AtomicReference<PermitPool?>(null)

    private data class PermitPool(val limit: Int, val semaphore: Semaphore)

    /** The pool for [limit], replacing the live one only when that limit changed. */
    internal fun permitsFor(limit: Int): Semaphore = permitPool.updateAndGet { current ->
        current?.takeIf { it.limit == limit } ?: PermitPool(limit, Semaphore(limit))
    }!!.semaphore

    /**
     * Retires the live pool when it is still [permits], so the next session builds a fresh one.
     *
     * Called from [InlineOcrSession.bake] in the one case where a permit is **presumed lost**: a
     * recognition that never returned at all. The permit is held across the blocking JNI call, so
     * neither `withTimeoutOrNull` nor cancelling the scope can release it — the `finally` that would
     * never runs. Retiring the semaphore is the only way the rest of the process keeps OCR-ing;
     * without it, with the default limit of one, every later chapter would suspend at `withPermit`
     * until its own bake net expired, silently dead for the life of the process. Sessions still
     * holding the old pool finish on it (it is theirs); the ordinary cancellation path never calls
     * this, so nothing leaks.
     */
    internal fun retirePermits(permits: Semaphore) {
        val current = permitPool.get() ?: return
        if (current.semaphore === permits && permitPool.compareAndSet(current, null)) {
            logcat(LogPriority.WARN) {
                "InlineChapterOcr: retiring the ${current.limit}-permit pool after a recognition that never returned"
            }
        }
    }
    // KUN <--

    /**
     * Opens a session for one chapter, or null when inline OCR must not run.
     *
     * The gate (see [OcrRuntimePolicy.shouldOcrInline]) needs the combined opt-in, the user's
     * OCR-on-download preference, a source policy that both persists results and reads a `.mokuro`,
     * the selected model release actually installed, and a working engine. It is read **once per
     * download**: the switch can change mid-chapter, and every page is re-checked inside
     * [OcrManager.recognizeDownloadedPage] anyway.
     *
     * The two expensive inputs are passed as suppliers; the policy only asks for them once every
     * cheap one holds, so a download that will not be OCR'd never pays for them (see the KDoc there).
     */
    fun start(
        mangaId: Long,
        sourceId: Long,
        chapterId: Long,
        mangaTitle: String,
        chapterName: String,
    ): InlineOcrSession? {
        val source = ocrManager.sourceFor(mangaId)
        val gateOpen = OcrRuntimePolicy.shouldOcrInline(
            enabled = dictionaryOcrPreferences.isEnabled(),
            autoOnDownload = ocrPreferences.autoOnDownload.get(),
            persistsResults = source.persistsOcrResults,
            usesMokuro = source.usesMokuro,
            // Parses the cached model manifest.
            modelsReady = { modelDownloader.isPaddleDownloaded },
            // Initialises the native engine (`.so` + weights).
            engineAvailable = { engine.isAvailable() },
        )
        if (!gateOpen) return null

        // KUN -->
        // `title_uuid` names the **manga**, `volume_uuid` the chapter: a consumer grouping volumes
        // by title must see one title per manga, not one per chapter. Both are name-based, so a
        // re-download of the same chapter reproduces them.
        val mangaIdentity = "s$sourceId/m$mangaId"
        val volumeIdentity = "$mangaIdentity/c$chapterId"
        // KUN <--
        logcat(LogPriority.INFO) { "InlineChapterOcr: recognising chapter=$chapterId during its download" }
        return InlineOcrSession(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            // KUN --> the app-wide pool, not one per chapter (see [permitPool]).
            permits = permitsFor(ocrPreferences.parallelOcrLimit.get().coerceAtLeast(1)),
            onPermitLost = ::retirePermits,
            // KUN <--
            ocrManager = ocrManager,
            key = ocrManager.cacheKey(sourceId = sourceId, mangaId = mangaId, chapterId = chapterId),
            source = source,
            language = languageResolver.resolve(mangaId = mangaId, sourceId = sourceId),
            title = mangaTitle,
            volume = chapterName,
            // KUN -->
            titleUuid = MokuroWriter.deterministicUuid("title:$mangaIdentity"),
            volumeUuid = MokuroWriter.deterministicUuid("volume:$volumeIdentity"),
            // Pinned at start: the run's provenance is the pipeline it began under, so a model swap
            // mid-download makes the whole volume stale (and a re-download replaces it) rather than
            // claiming a mixed-provenance file is current.
            provenance = ocrManager.currentProvenance(),
            // KUN <--
        )
    }
}

/**
 * One chapter's inline OCR: pages are submitted as they finish downloading and recognised on the
 * session's own scope, bounded by [permits] — **not** by the downloader's page slots, so recognising
 * a page never delays the next download.
 *
 * Every entry point is safe to call from any thread: the downloader submits from its per-page
 * coroutines and bakes once the download has validated.
 */
class InlineOcrSession internal constructor(
    private val scope: CoroutineScope,
    /**
     * The app-wide page-work pool ([InlineChapterOcr.permitsFor]) every session borrows — **not** one
     * per chapter, or the number of decoded pages held and cache writes in flight would be
     * `parallelOcrLimit × active sources` (native inference itself is already capped process-wide by
     * `PaddleOcrEngine.inferPermits`). Visible to tests so they can assert sessions share the
     * instance.
     */
    internal val permits: Semaphore,
    /**
     * Called with [permits] when a recognition is presumed lost (a native call that never returns, so
     * its permit can never be released). The owner retires that pool — see
     * [InlineChapterOcr.retirePermits]. Defaulted so a test can observe it.
     */
    private val onPermitLost: (Semaphore) -> Unit = {},
    private val ocrManager: OcrManager,
    private val key: OcrCacheKey,
    private val source: ReaderOcrSource,
    private val language: OcrLanguage,
    private val title: String,
    private val volume: String,
    private val titleUuid: String,
    private val volumeUuid: String,
    /** The pipeline the run began under, written into the baked volume (see [MokuroProvenance]). */
    private val provenance: MokuroProvenance? = null,
    /**
     * How long one page may be **worked on** once it holds a permit: the engine call plus its cache
     * write. Time spent waiting for the permit is deliberately not charged — the pool is shared by
     * every inline session (one chapter per downloading source), so several chapters of one batch
     * queue behind each other. Overridable so tests can shrink it.
     */
    private val pageBudgetMs: Long = PER_PAGE_RECOGNITION_BUDGET_MS,
    /**
     * A safety net for [bake]'s join, not the primary bound: every page is already bounded by
     * [pageBudgetMs], so only a permit that is never released (a native call that never returns at
     * all, so that not even the timeout can run its `finally`) can keep this waiting. Overridable so
     * tests can shrink it.
     */
    private val bakeTimeoutMs: (pageCount: Int) -> Long = ::defaultBakeTimeoutMs,
) {
    /** Recognised pages by page index; a page with no text is stored with no blocks, not omitted. */
    private val pages = ConcurrentHashMap<Int, MokuroPage>()

    /** Page indexes whose recognition failed (read error, no engine answer, exception). */
    private val failedPages = ConcurrentHashMap.newKeySet<Int>()

    /** The submitted recognitions, so [bake] can wait for them. */
    private val jobs = CopyOnWriteArrayList<Job>()

    /**
     * Recognises [page] from [file] — the page image that was just written into the download's temp
     * directory. Returns immediately: the recognition runs on the session's own scope and permit.
     */
    fun submit(page: Page, file: UniFile) {
        val pageIndex = page.index
        val imgPath = file.name ?: return
        jobs += scope.launch {
            permits.withPermit {
                val bytes = runCatching { file.openInputStream().use { it.readBytes() } }
                    .getOrElse { e ->
                        if (e is CancellationException) throw e
                        logcat(LogPriority.WARN, e) { "InlineChapterOcr: cannot read page $pageIndex" }
                        null
                    }
                    ?.takeIf { it.isNotEmpty() }
                if (bytes == null) {
                    failedPages.add(pageIndex)
                    return@withPermit
                }
                val mokuroPage = try {
                    // The **work** is budgeted, not the queueing: this page waited for the app-wide
                    // pool like every other chapter of the batch, and that wait must not count
                    // against it. A timeout fails this page (so the chapter is not baked) and
                    // leaves the sibling pages alone; the permit is released by `withPermit`'s
                    // `finally` even when a cache write is cut short mid-way.
                    withTimeoutOrNull(pageBudgetMs) {
                        ocrManager.recognizeDownloadedPage(
                            key = key,
                            pageIndex = pageIndex,
                            imgPath = imgPath,
                            bytes = bytes,
                            language = language,
                            source = source,
                        )
                    }
                } catch (e: CancellationException) {
                    // The session itself was cancelled (`cancel()`), not this page's budget.
                    throw e
                } catch (e: Exception) {
                    logcat(LogPriority.WARN, e) { "InlineChapterOcr: OCR failed for page $pageIndex" }
                    null
                }
                if (mokuroPage == null) failedPages.add(pageIndex) else pages[pageIndex] = mokuroPage
            }
        }
    }

    /**
     * Waits for the submitted pages and writes `<baseName>.mokuro` into [dir] — the download's temp
     * directory, so the existing archive/folder step carries it inside the chapter artifact.
     *
     * Only a run that recognised **every** page of the chapter bakes: the reader maps a baked volume
     * by page position, so a missing page would shift every page after it. Returns true only when a
     * `.mokuro` was written; any failure is logged and answered with false, never thrown — a
     * download must not fail, or be marked `ERROR`, because OCR could not finish.
     *
     * When the run does **not** bake, a sidecar a previous attempt left in [dir] is deleted: the temp
     * directory **is** reused (a retry skips the pages already on disk), so a chapter that baked and
     * then failed before the archive step keeps its `.mokuro` there, and a later non-baking attempt
     * would package that stale volume through the ordinary archive/folder pass. `Downloader` repeats
     * this cleanup for the case this method cannot see — a retry whose gate is closed never gets a
     * session at all.
     */
    suspend fun bake(dir: UniFile, baseName: String, pageCount: Int): Boolean {
        val baked = bakePages(dir, baseName, pageCount)
        if (!baked) removeStaleSidecar(dir, baseName)
        return baked
    }

    /**
     * A previous attempt's `<baseName>.mokuro` in the temp directory, removed because this run did not
     * produce one. Deleting here — where the outcome is known — rather than at the start keeps a
     * successful re-bake as the winner. Contained: a provider that refuses the delete only leaves the
     * file it already had.
     */
    private fun removeStaleSidecar(dir: UniFile, baseName: String) {
        val name = "$baseName${MokuroChapterLoader.MOKURO_EXTENSION}"
        runCatching { dir.findFile(name)?.delete() }
            .onSuccess { deleted -> if (deleted == true) logcat(LogPriority.INFO) { "InlineChapterOcr: removed stale $name" } }
            .onFailure { e -> logcat(LogPriority.WARN, e) { "InlineChapterOcr: cannot remove stale $name" } }
    }

    /** The bake itself; [bake] wraps it to clean up when it declines. */
    private suspend fun bakePages(dir: UniFile, baseName: String, pageCount: Int): Boolean {
        // Bounded waiting is not optional: `bake` runs inside `Downloader.downloadChapter`, so a
        // recognition that never returns (a stalled native call, a deadlocked suspension point) would
        // leave the chapter `DOWNLOADING` forever — `areAllDownloadsFinished()` never turns true and
        // the whole download queue stalls behind it. A timeout is "no bake": logged, the session is
        // cancelled and false is returned, exactly like a failed page.
        val timeoutMs = bakeTimeoutMs(pageCount)
        val completed = withTimeoutOrNull(timeoutMs) {
            jobs.toList().forEach { it.join() }
            true
        } ?: false
        if (!completed) {
            logcat(LogPriority.WARN) {
                "InlineChapterOcr: chapter=${key.chapterId} did not finish within " +
                    "${timeoutMs}ms; not baked; retiring the permit pool " +
                    "(${permits.availablePermits} permit(s) still free)"
            }
            // The only place a permit is presumed lost: retire the pool so the next chapter is not
            // blocked behind a semaphore that will never be released (see [InlineChapterOcr.retirePermits]).
            onPermitLost(permits)
            cancel()
            return false
        }

        // A page lands in exactly one of the two collections, so `pages.size` alone decides: a
        // failed page is a page that was not stored. `failedPages` is kept for the log line below.
        val ordered = if (pageCount <= 0 || pages.size != pageCount) {
            emptyList()
        } else {
            (0 until pageCount).mapNotNull { pages[it] }
        }
        if (ordered.size != pageCount) {
            logcat(LogPriority.INFO) {
                "InlineChapterOcr: chapter=${key.chapterId} not baked " +
                    "(${pages.size}/$pageCount pages recognised, ${failedPages.size} failed)"
            }
            return false
        }
        // The reader maps a baked volume **by position** over the artifact's image entries, so the
        // volume's page count has to be the number of images the chapter will hold. A split page
        // leaves several image files for one source page (`0001__001.jpg`, `0001__002.jpg`), which
        // would shift every later page: such a chapter is not baked at all.
        val imageCount = dir.listFiles().orEmpty()
            .count { !it.isDirectory && ImageUtil.isImage(it.name) { it.openInputStream() } }
        if (imageCount != pageCount) {
            logcat(LogPriority.INFO) {
                "InlineChapterOcr: chapter=${key.chapterId} not baked " +
                    "($imageCount image files for $pageCount pages)"
            }
            return false
        }

        return try {
            val content = MokuroWriter.encode(
                MokuroWriter.volume(
                    title = title,
                    volume = volume,
                    titleUuid = titleUuid,
                    volumeUuid = volumeUuid,
                    pages = ordered,
                    provenance = provenance,
                ),
            )
            val file = dir.createFile("$baseName${MokuroChapterLoader.MOKURO_EXTENSION}") ?: return false
            file.openOutputStream().use { it.write(content.encodeToByteArray()) }
            logcat(LogPriority.INFO) { "InlineChapterOcr: baked ${file.name} for chapter=${key.chapterId}" }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "InlineChapterOcr: failed to bake the .mokuro of chapter ${key.chapterId}" }
            false
        }
    }

    /** Stops the session: a download that failed, was cancelled, or never reached [bake]. */
    fun cancel() {
        scope.cancel()
    }
}

// KUN -->
/**
 * A **safety net** for [InlineOcrSession.bake]'s join — deliberately not the bound that keeps a
 * chapter from stalling.
 *
 * The real bound is per page ([PER_PAGE_RECOGNITION_BUDGET_MS], applied around the recognition
 * itself), so time spent waiting for the app-wide permit pool — which **every inline session**
 * shares, one chapter per downloading source — is not charged to a page. (The queue runner and the
 * reader are not in this pool: they do their own recognition under `OcrManager`, whose chapters are
 * capped by the same `parallelOcrLimit` preference, so the aggregate is
 * `parallelOcrLimit` inline pages + `parallelOcrLimit` queue chapters + the reader's own pages, with
 * `PaddleOcrEngine.inferPermits` as the only process-wide cap on inference.) Sizing a
 * *chapter-level* wall clock for that contention was the earlier defect: with
 * `parallelSourceLimit` (5 by default) chapters sharing one permit, a legitimate chapter takes
 * several times the per-page budget, and a fixed 15-minute cap expired on exactly the batch
 * downloads this feature targets.
 *
 * What this still catches is the one case per-page timeouts cannot: a native call that never returns
 * *at all*, so its timeout can never run and the permit is never released. The factor allows for the
 * sources queued ahead of this chapter, and the cap keeps a dead process from holding the downloader.
 */
internal fun defaultBakeTimeoutMs(pageCount: Int): Long =
    (pageCount.coerceAtLeast(1).toLong() * PER_PAGE_RECOGNITION_BUDGET_MS * PERMIT_CONTENTION_FACTOR)
        .coerceAtMost(MAX_BAKE_TIMEOUT_MS)

/**
 * Time one page's **recognition** may take once it holds a permit — 60 s, the same order as the
 * reader's per-page OCR watchdog. The first page of a cold process also pays native engine init and
 * model load inside this budget.
 */
private const val PER_PAGE_RECOGNITION_BUDGET_MS = 60_000L

/** Sources that may be queued ahead of one chapter on the shared pool (5 by default) plus slack. */
private const val PERMIT_CONTENTION_FACTOR = 6L

/** Hard cap on one chapter's bake wait (2 h): a deadlock breaker, not a work budget. */
private const val MAX_BAKE_TIMEOUT_MS = 2 * 60 * 60_000L
// KUN <--
