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
     * The **shared** recognition permit pool, keyed by the `parallelOcrLimit` it was sized for.
     *
     * One session exists per chapter and `Downloader.launchSourceJob` runs one chapter per source
     * concurrently, so a per-session semaphore made the real native concurrency
     * `parallelOcrLimit × active sources` — while the preference reads as a global cap. The pool
     * therefore lives on this app-scoped singleton and every session borrows it.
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
     * The app-wide recognition pool ([InlineChapterOcr.permitsFor]) every session borrows — **not**
     * one per chapter, or the effective concurrency would be `parallelOcrLimit × active sources`.
     * Visible to tests so they can assert sessions share the instance.
     */
    internal val permits: Semaphore,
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
     * How long [bake] may wait for the submitted pages. Overridable so tests can shrink it.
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
                    ocrManager.recognizeDownloadedPage(
                        key = key,
                        pageIndex = pageIndex,
                        imgPath = imgPath,
                        bytes = bytes,
                        language = language,
                        source = source,
                    )
                } catch (e: CancellationException) {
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
     */
    suspend fun bake(dir: UniFile, baseName: String, pageCount: Int): Boolean {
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
                    "${timeoutMs}ms; not baked"
            }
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
 * How long [InlineOcrSession.bake] may wait for a chapter's pages: one
 * [PER_PAGE_BAKE_BUDGET_MS] per page — the same order as the reader's per-page OCR watchdog — capped
 * at [MAX_BAKE_TIMEOUT_MS] so a 300-page chapter cannot hold the download queue for hours.
 *
 * Generous on purpose: the first page of a cold process pays for native engine init and model load,
 * and a legitimate chapter is processed `parallelOcrLimit` pages at a time. Exceeding it means
 * something is stuck, and the answer is to give up on the bake (the queue still owns the chapter),
 * never to keep the download waiting.
 */
internal fun defaultBakeTimeoutMs(pageCount: Int): Long =
    (pageCount.coerceAtLeast(1).toLong() * PER_PAGE_BAKE_BUDGET_MS).coerceAtMost(MAX_BAKE_TIMEOUT_MS)

/** Per-page time `bake` allows a submitted recognition (60 s, like the reader's page watchdog). */
private const val PER_PAGE_BAKE_BUDGET_MS = 60_000L

/** Hard cap on one chapter's bake wait (15 min). */
private const val MAX_BAKE_TIMEOUT_MS = 15 * 60_000L
// KUN <--
