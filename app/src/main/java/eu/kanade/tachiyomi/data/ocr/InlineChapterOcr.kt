// SPDX-License-Identifier: GPL-3.0-or-later
// KUN -->
// Inline OCR of a chapter while its pages download (03 §4/§5): recognise each page as it lands
// instead of re-opening the finished CBZ in `OcrWorker`, then bake a `.mokuro` **inside** the
// artifact once the download validates. Gated by `autoOnDownload`; best-effort — a failure leaves
// the queue's after-the-fact recognition untouched.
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
 * Opens the inline OCR run of one chapter download, or null when the gate is closed (the normal
 * case: the download is then exactly what it was before this feature).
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
    // The **shared** page-work permit pool, keyed by the `parallelOcrLimit` it was sized for. It bounds
    // decoded page buffers + cache writes around the engine (inference itself is capped by
    // `PaddleOcrEngine.inferPermits`); only inline sessions take a permit. One pool for the app, not one
    // per session, so the cap is not `parallelOcrLimit × active sources`. Replaced only when the limit
    // changes; in-flight sessions finish on the old pool and nothing is acquired for the swap.
    private val permitPool = AtomicReference<PermitPool?>(null)

    private data class PermitPool(val limit: Int, val semaphore: Semaphore)

    /** The pool for [limit], replacing the live one only when that limit changed. */
    internal fun permitsFor(limit: Int): Semaphore = permitPool.updateAndGet { current ->
        current?.takeIf { it.limit == limit } ?: PermitPool(limit, Semaphore(limit))
    }!!.semaphore

    /**
     * Retires the live pool when it is still [permits], so the next session builds a fresh one. Called
     * from [InlineOcrSession.bake] when a permit is presumed lost: it is held across a blocking JNI
     * call nothing can release, so retiring the semaphore is the only way the rest keeps OCR-ing (at
     * the default limit of one, later chapters would otherwise suspend forever).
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
     * Opens a session for one chapter, or null when inline OCR must not run. The gate (see
     * [OcrRuntimePolicy.shouldOcrInline]) is read once per download; its two expensive inputs are
     * suppliers, asked only once every cheap input holds, so a download that will not be OCR'd never
     * pays for engine init.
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
        // `title_uuid` names the manga, `volume_uuid` the chapter: grouping by title must see one
        // title per manga. Both are name-based, so a re-download reproduces them.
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
            // Pinned at start: a model swap mid-download makes the volume stale (and a re-download
            // replaces it) rather than claiming mixed provenance is current.
            provenance = ocrManager.currentProvenance(),
            // KUN <--
        )
    }
}

/**
 * One chapter's inline OCR: pages are recognised as they finish downloading, on the session's own
 * scope and [permits] — never the downloader's page slots, so OCR does not delay the next download.
 */
class InlineOcrSession internal constructor(
    private val scope: CoroutineScope,
    /**
     * The app-wide page-work pool every session borrows (see [InlineChapterOcr.permitsFor]); internal
     * so tests can assert sessions share it.
     */
    internal val permits: Semaphore,
    /** Called with [permits] when a recognition is presumed lost; the owner retires that pool. */
    private val onPermitLost: (Semaphore) -> Unit = {},
    private val ocrManager: OcrManager,
    private val key: OcrCacheKey,
    private val source: ReaderOcrSource,
    private val language: OcrLanguage,
    private val title: String,
    private val volume: String,
    private val titleUuid: String,
    private val volumeUuid: String,
    /** The pipeline the run began under, written into the baked volume. */
    private val provenance: MokuroProvenance? = null,
    /**
     * How long one page may be worked on once it holds a permit (engine call + cache write). Permit
     * wait is not charged (the pool is shared across the batch). Overridable for tests.
     */
    private val pageBudgetMs: Long = PER_PAGE_RECOGNITION_BUDGET_MS,
    /**
     * A safety net for [bake]'s join, not the bound: pages are bounded individually, so only a
     * native call that never returns can keep this waiting. Overridable for tests.
     */
    private val bakeTimeoutMs: (pageCount: Int) -> Long = ::defaultBakeTimeoutMs,
) {
    /** Recognised pages by page index; a page with no text is stored with no blocks, not omitted. */
    private val pages = ConcurrentHashMap<Int, MokuroPage>()

    /** Page indexes whose recognition failed (read error, no engine answer, exception). */
    private val failedPages = ConcurrentHashMap.newKeySet<Int>()

    /** The submitted recognitions, so [bake] can wait for them. */
    private val jobs = CopyOnWriteArrayList<Job>()

    /** Recognises [page] from [file] (already written to the temp dir), on the session's own scope. */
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
                    // The work is budgeted, not the queueing: waiting for the shared pool must not
                    // count against this page. A timeout fails this page and leaves siblings alone.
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
                    // The session itself was cancelled, not this page's budget.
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
     * Waits for the submitted pages and writes `<baseName>.mokuro` into [dir] (the download's temp
     * dir, so the archive step carries it inside the artifact). Bakes only when **every** page was
     * recognised — the reader maps by position, so a gap would shift later pages — and returns true
     * only when written; a failure is logged, never thrown, because OCR must not fail the download.
     * When it declines, it removes a sidecar a previous attempt left behind (the temp dir is reused).
     */
    suspend fun bake(dir: UniFile, baseName: String, pageCount: Int): Boolean {
        val baked = bakePages(dir, baseName, pageCount)
        if (!baked) removeStaleSidecar(dir, baseName)
        return baked
    }

    /** Deletes a previous attempt's `<baseName>.mokuro`; contained, so a refused delete just leaves it. */
    private fun removeStaleSidecar(dir: UniFile, baseName: String) {
        val name = "$baseName${MokuroChapterLoader.MOKURO_EXTENSION}"
        runCatching { dir.findFile(name)?.delete() }
            .onSuccess { deleted -> if (deleted == true) logcat(LogPriority.INFO) { "InlineChapterOcr: removed stale $name" } }
            .onFailure { e -> logcat(LogPriority.WARN, e) { "InlineChapterOcr: cannot remove stale $name" } }
    }

    /** The bake itself; [bake] wraps it to clean up when it declines. */
    private suspend fun bakePages(dir: UniFile, baseName: String, pageCount: Int): Boolean {
        // Bounded waiting is mandatory: `bake` runs inside `downloadChapter`, so a recognition that
        // never returns would leave the chapter `DOWNLOADING` forever and stall the queue.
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
            // The one place a permit is presumed lost: retire the pool (see [InlineChapterOcr.retirePermits]).
            onPermitLost(permits)
            cancel()
            return false
        }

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
        // A baked volume is mapped by position, so its count must match: a split page leaves several
        // files for one source page and would shift later pages, so it is not baked.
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

    /** Stops the session: a download that failed, was cancelled or never reached [bake]. */
    fun cancel() {
        scope.cancel()
    }
}

// KUN -->
/**
 * A **safety net** for [InlineOcrSession.bake]'s join, not the bound that stops a chapter stalling —
 * pages are bounded individually, so permit waiting is never charged. What it still catches is the
 * one case per-page timeouts cannot: a native call that never returns at all, leaking its permit.
 * The factor allows for sources queued ahead of this chapter; the cap keeps a dead process from
 * holding the downloader.
 */
internal fun defaultBakeTimeoutMs(pageCount: Int): Long =
    (pageCount.coerceAtLeast(1).toLong() * PER_PAGE_RECOGNITION_BUDGET_MS * PERMIT_CONTENTION_FACTOR)
        .coerceAtMost(MAX_BAKE_TIMEOUT_MS)

/**
 * Time one page's recognition may take once it holds a permit (60 s); the first page also pays engine init.
 */
private const val PER_PAGE_RECOGNITION_BUDGET_MS = 60_000L

/** Sources that may be queued ahead of one chapter on the shared pool (5 by default) plus slack. */
private const val PERMIT_CONTENTION_FACTOR = 6L

/** Hard cap on one chapter's bake wait (2 h): a deadlock breaker, not a work budget. */
private const val MAX_BAKE_TIMEOUT_MS = 2 * 60 * 60_000L
// KUN <--
