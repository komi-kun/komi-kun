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
import eu.kanade.tachiyomi.ui.dictionary.DictionaryPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import logcat.LogPriority
import mihon.core.ocr.OcrEngine
import mihon.core.ocr.OcrLanguage
import mihon.core.ocr.OcrPreferences
import mihon.core.ocr.cache.MokuroChapterLoader
import mihon.core.ocr.cache.OcrCacheKey
import mihon.core.ocr.cache.OcrManager
import mihon.core.ocr.mokuro.MokuroPage
import mihon.core.ocr.mokuro.MokuroWriter
import mihon.core.ocr.paddle.ModelDownloader
import tachiyomi.core.common.ocr.ReaderOcrSource
import tachiyomi.core.common.preference.DictionaryOcrPreferences
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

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
    private val dictionaryPreferences: DictionaryPreferences,
    private val dictionaryOcrPreferences: DictionaryOcrPreferences,
    private val modelDownloader: ModelDownloader,
    private val engine: OcrEngine,
) {

    /**
     * Opens a session for one chapter, or null when inline OCR must not run.
     *
     * The gate (see [OcrRuntimePolicy.shouldOcrInline]) needs the combined opt-in, the user's
     * OCR-on-download preference, a source policy that persists results (a MOKURO-only policy means
     * "read the sidecar, never run the engine"), the selected model release actually installed, and
     * a working engine. It is read **once per download**: the switch can change mid-chapter, and
     * every page is re-checked inside [OcrManager.recognizeDownloadedPage] anyway.
     */
    fun start(
        mangaId: Long,
        sourceId: Long,
        chapterId: Long,
        mangaTitle: String,
        chapterName: String,
    ): InlineOcrSession? {
        val source = ocrManager.sourceFor(mangaId)
        val modelsReady = modelDownloader.isPaddleDownloaded
        val gateOpen = OcrRuntimePolicy.shouldOcrInline(
            enabled = dictionaryOcrPreferences.isEnabled(),
            autoOnDownload = ocrPreferences.autoOnDownload.get(),
            persistsResults = source.persistsOcrResults,
            modelsReady = modelsReady,
            // Short-circuited on the models: `isAvailable()` inits the engine (models + `.so`).
            engineAvailable = modelsReady && engine.isAvailable(),
        )
        if (!gateOpen) return null

        val identity = "s$sourceId/m$mangaId/c$chapterId"
        logcat(LogPriority.INFO) { "InlineChapterOcr: recognising chapter=$chapterId during its download" }
        return InlineOcrSession(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            permits = Semaphore(ocrPreferences.parallelOcrLimit.get().coerceAtLeast(1)),
            ocrManager = ocrManager,
            key = ocrManager.cacheKey(sourceId = sourceId, mangaId = mangaId, chapterId = chapterId),
            source = source,
            language = resolveLanguage(mangaId, sourceId),
            title = mangaTitle,
            volume = chapterName,
            titleUuid = MokuroWriter.deterministicUuid("title:$identity"),
            volumeUuid = MokuroWriter.deterministicUuid("volume:$identity"),
        )
    }

    private fun resolveLanguage(mangaId: Long, sourceId: Long): OcrLanguage {
        val profile = dictionaryPreferences.profileResolver.resolve(mangaId = mangaId, sourceId = sourceId)
        return OcrLanguage.entries.firstOrNull { it.bcp47.equals(profile.languageCode, ignoreCase = true) }
            ?: OcrLanguage.JAPANESE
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
    private val permits: Semaphore,
    private val ocrManager: OcrManager,
    private val key: OcrCacheKey,
    private val source: ReaderOcrSource,
    private val language: OcrLanguage,
    private val title: String,
    private val volume: String,
    private val titleUuid: String,
    private val volumeUuid: String,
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
        jobs.toList().forEach { it.join() }

        val ordered = if (pageCount <= 0 || failedPages.isNotEmpty() || pages.size != pageCount) {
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
