// SPDX-License-Identifier: GPL-3.0-or-later
// KUN -->
// Tests for the reader OCR block-loader watchdog (F2) and cancellation propagation (F1).
//
// The loader resolves a page through the source policy inside `withTimeoutOrNull`; if that call
// outlives the watchdog it must be treated exactly like "not resolvable yet" (retry later, never
// cache an empty result), and a `CancellationException` must be rethrown rather than logged and
// retried. Both are observable purely through the loader's public `blocks` state plus how many
// times the (mocked) `GetManga.await` is entered — no `Context` is needed: every collaborator is
// mocked and the load never gets past `GetManga.await`.
// KUN <--
package eu.kanade.tachiyomi.ui.reader.ocr.impl

import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.ocr.OcrLanguageResolver
import eu.kanade.tachiyomi.ui.dictionary.DictionaryPreferences
import eu.kanade.tachiyomi.ui.reader.RedoOcrResult
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import mihon.core.ocr.OcrEngine
import mihon.core.ocr.cache.OcrCacheKey
import mihon.core.ocr.cache.OcrManager
import mihon.core.ocr.cache.OcrQueueItem
import mihon.core.ocr.model.OcrTextBlock
import mihon.core.ocr.mokuro.MokuroProvenance
import mihon.core.ocr.paddle.PaddleOcrEngine
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.fail
import tachiyomi.core.common.ocr.ReaderOcrSource
import tachiyomi.core.common.preference.DictionaryOcrPreferences
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.source.local.LocalSource
import java.io.ByteArrayInputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ReaderOcrBlockLoaderTest {

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val getManga = mockk<GetManga>()
    private val awaitCalls = AtomicInteger(0)

    /**
     * Every loader this test built, so [tearDown] can stop the page-work scope each one owns. Each
     * loader allocates its own `SupervisorJob` on `Dispatchers.IO` (`newWorkScope`), separate from
     * the injected [scope], so cancelling [scope] alone leaks a live job tree per test.
     */
    private val loaders = mutableListOf<ReaderOcrBlockLoader>()

    private val chapterModel = Chapter.create().copy(id = 42L, mangaId = 7L, name = "chapter", url = "url")
    private val page = ReaderPage(index = 3, url = "page").apply {
        this.chapter = ReaderChapter(chapterModel)
    }

    private val block = OcrTextBlock(
        xmin = 0.1f,
        ymin = 0.2f,
        xmax = 0.3f,
        ymax = 0.4f,
        lines = listOf("こんにちは"),
        vertical = true,
        language = "ja",
    )

    private fun loader(
        loadTimeoutMs: Long,
        enabled: Boolean = true,
        ocrManager: OcrManager = mockk(relaxed = true) {
            every { queueState } returns MutableStateFlow(emptyList<OcrQueueItem>())
        },
        dictionaryOcr: DictionaryOcrPreferences = DictionaryOcrPreferences(InMemoryPreferenceStore()).apply {
            choose(enabled)
        },
        // KUN -->
        engine: OcrEngine = mockk(relaxed = true),
        archiveAccess: ChapterArchiveAccess = NoArchiveAccess,
        downloadProvider: DownloadProvider = mockk(relaxed = true),
        sourceManager: SourceManager = mockk(relaxed = true),
        // KUN <--
    ): ReaderOcrBlockLoader = ReaderOcrBlockLoader(
        ocrManager = ocrManager,
        engine = engine,
        getManga = getManga,
        // KUN -->
        downloadProvider = downloadProvider,
        sourceManager = sourceManager,
        languageResolver = OcrLanguageResolver(mockk<DictionaryPreferences>(relaxed = true)),
        // KUN <--
        scope = scope,
        // KUN -->
        dictionaryOcrPreferences = dictionaryOcr,
        archiveAccess = archiveAccess,
        // KUN <--
        loadTimeoutMs = loadTimeoutMs,
    ).also { loaders += it }

    @AfterEach
    fun tearDown() {
        // `detach()` is what cancels a loader's own page-work scope; without it every loader built
        // here keeps a `SupervisorJob` (and whatever it launched) alive past its test.
        loaders.forEach { it.detach() }
        loaders.clear()
        scope.cancel()
    }

    @Test
    fun `a hung load is watchdogged into the retry path instead of being cached`(): Unit = runBlocking {
        coEvery { getManga.await(any()) } coAnswers {
            awaitCalls.incrementAndGet()
            awaitCancellation() // a suspension that never completes: the watchdog must fire
        }
        val loader = loader(loadTimeoutMs = WATCHDOG_MS)

        loader.ensureLoaded(listOf(page))
        delay(WATCHDOG_MS + 400) // the 100 ms watchdog has fired; attempt 1 timed out
        awaitCalls.get() shouldBe 1
        // A timed-out load is treated like "not resolvable yet": nothing is cached (not even empty).
        loader.blocks.value.keys shouldBe emptySet<OcrPageKey>()

        delay(RETRY_BACKOFF_MS + 300) // past the retry backoff: the page must be retried, not stuck
        loader.ensureLoaded(listOf(page))
        delay(WATCHDOG_MS + 400)
        awaitCalls.get() shouldBe 2
        loader.blocks.value.keys shouldBe emptySet<OcrPageKey>()
    }

    @Test
    fun `a disabled opt-in never enters the load path`(): Unit = runBlocking {
        coEvery { getManga.await(any()) } coAnswers {
            awaitCalls.incrementAndGet()
            null
        }
        // The master switch is off: neither a page drive nor a forced re-run may touch the source
        // policy (mokuro sidecar, persisted cache or engine).
        val loader = loader(loadTimeoutMs = WATCHDOG_MS, enabled = false)

        loader.ensureLoaded(listOf(page))
        loader.redoOcr(page)
        delay(WATCHDOG_MS + 200)

        awaitCalls.get() shouldBe 0
        loader.blocks.value.keys shouldBe emptySet<OcrPageKey>()
    }

    @Test
    fun `a cancelled load propagates instead of being logged and retried`(): Unit = runBlocking {
        coEvery { getManga.await(any()) } coAnswers {
            awaitCalls.incrementAndGet()
            throw CancellationException("reader scope cancelled")
        }
        val loader = loader(loadTimeoutMs = WATCHDOG_MS)

        loader.ensureLoaded(listOf(page))
        delay(WATCHDOG_MS + 200)
        // The CancellationException was rethrown (not swallowed): the page's single-flight slot is
        // still held, so a second drive is a no-op instead of scheduling a retry.
        loader.ensureLoaded(listOf(page))
        delay(RETRY_BACKOFF_MS + WATCHDOG_MS + 400)

        awaitCalls.get() shouldBe 1
        loader.blocks.value.keys shouldBe emptySet<OcrPageKey>()
    }

    /**
     * The switch can be turned off **while a page's load is already suspended**. The manager then
     * answers with no blocks at all — an opt-out is inert, not "this page has no text" — and caching
     * that empty list as a resolved entry would hide the page from a later re-enable in the same
     * reader session (an implementation that stores it never calls `recognizeAndCache` again and
     * leaves `blocks` empty here).
     */
    @Test
    fun `an opt-out during a load does not cache the page as resolved-empty`(): Unit = runBlocking {
        val preferences = DictionaryOcrPreferences(InMemoryPreferenceStore()).apply { choose(true) }
        val ocrManager = mockk<OcrManager>(relaxed = true) {
            every { queueState } returns MutableStateFlow(emptyList<OcrQueueItem>())
            every { sourceFor(any()) } returns ReaderOcrSource.PADDLE
            every { cacheKey(any(), any(), any()) } returns OcrCacheKey(sourceId = 1L, mangaId = 7L, chapterId = 42L)
        }
        val recognitions = AtomicInteger(0)
        coEvery { ocrManager.cachedBlocks(any(), any(), any()) } returns null
        // Mirrors `OcrManager.recognizeAndCache`: with the opt-in off it is inert and returns no
        // blocks at all; enabled, it returns the page's blocks.
        coEvery { ocrManager.recognizeAndCache(any(), any(), any(), any(), any()) } coAnswers {
            recognitions.incrementAndGet()
            if (preferences.isEnabled()) listOf(block) else emptyList()
        }
        coEvery { getManga.await(any()) } coAnswers {
            // The user turns the feature off while the *first* page load is already in flight.
            if (awaitCalls.incrementAndGet() == 1) preferences.choose(false)
            Manga.create().copy(id = 7L, source = 1L)
        }
        page.stream = { ByteArrayInputStream(ByteArray(8)) }
        val loader = loader(LOAD_TIMEOUT_MS, ocrManager = ocrManager, dictionaryOcr = preferences)

        loader.ensureLoaded(listOf(page))
        awaitSettled { recognitions.get() == 1 }
        recognitions.get() shouldBe 1
        // Nothing is cached for a page whose load was cut short by the opt-out.
        loader.blocks.value shouldBe emptyMap<OcrPageKey, List<OcrTextBlock>>()

        // Re-enabled in the same reader session: the page must be resolved, not treated as cached.
        preferences.choose(true)
        loader.ensureLoaded(listOf(page))
        awaitSettled { recognitions.get() == 2 }

        recognitions.get() shouldBe 2
        loader.blocks.value shouldBe mapOf(page.ocrKey() to listOf(block))
    }

    /**
     * An engine that is not up (models not downloaded yet, a native init failure, a device whose ABI
     * has no artifact) produces no lines, so the manager answers with an **empty** block list — from
     * the loader's side indistinguishable from "this page has no text". Caching that empty list as a
     * resolved page is the defect: `ensureLoaded` skips pages already in `_blocks`, so the page stays
     * blank until the reader is reopened, even after the models land mid-session.
     */
    @Test
    fun `an engine that never came up leaves the page unresolved instead of caching it empty`(): Unit = runBlocking {
        // The concrete engine carries `isInitialized()`; the loader keys its "unavailable" branch on
        // exactly that type.
        val engine = mockk<PaddleOcrEngine>(relaxed = true)
        var initialized = false
        every { engine.isInitialized() } answers { initialized }
        val ocrManager = mockk<OcrManager>(relaxed = true) {
            every { queueState } returns MutableStateFlow(emptyList<OcrQueueItem>())
            every { sourceFor(any()) } returns ReaderOcrSource.PADDLE
            every { cacheKey(any(), any(), any()) } returns OcrCacheKey(sourceId = 1L, mangaId = 7L, chapterId = 42L)
        }
        val recognitions = AtomicInteger(0)
        coEvery { ocrManager.cachedBlocks(any(), any(), any()) } returns null
        // Mirrors `OcrManager.recognizeAndCache`: with no engine up there are no lines and no blocks;
        // once it is up the page has text.
        coEvery { ocrManager.recognizeAndCache(any(), any(), any(), any(), any()) } coAnswers {
            recognitions.incrementAndGet()
            if (initialized) listOf(block) else emptyList()
        }
        coEvery { getManga.await(any()) } returns Manga.create().copy(id = 7L, source = 1L)
        page.stream = { ByteArrayInputStream(ByteArray(8)) }
        val loader = loader(LOAD_TIMEOUT_MS, ocrManager = ocrManager, engine = engine)

        loader.ensureLoaded(listOf(page))
        awaitSettled { recognitions.get() == 1 }
        recognitions.get() shouldBe 1
        // The attempt left the engine uninitialised: the page is *not* resolved (and not "empty").
        loader.blocks.value shouldBe emptyMap<OcrPageKey, List<OcrTextBlock>>()

        // The models finish downloading during the same reader session. Past the bounded retry
        // window the page must be OCRed again and resolve; an implementation that cached the empty
        // result never re-runs it (`recognitions` stays 1) and `blocks` keeps the empty entry.
        initialized = true
        delay(RETRY_BACKOFF_MS + 300)
        loader.ensureLoaded(listOf(page))
        awaitSettled { loader.blocks.value.isNotEmpty() }

        recognitions.get() shouldBe 2
        loader.blocks.value shouldBe mapOf(page.ocrKey() to listOf(block))
    }

    /**
     * The reader's page work must not outlive the reader: `detach()` (called when the reader
     * activity goes away) has to cancel a load that is still running, because that load reads the
     * chapter's page bytes out of the archive the reader unmaps on the way out — an in-flight read
     * of a freed mapping is a native `SIGSEGV`, not an exception. Launched on the app-lifetime
     * scope, nothing cancels it and the flag below never flips.
     */
    @Test
    fun `detach cancels the page load that is in flight`(): Unit = runBlocking {
        val cancelled = CountDownLatch(1)
        coEvery { getManga.await(any()) } coAnswers {
            awaitCalls.incrementAndGet()
            try {
                awaitCancellation()
            } finally {
                cancelled.countDown()
            }
        }
        val loader = loader(loadTimeoutMs = LOAD_TIMEOUT_MS)

        loader.ensureLoaded(listOf(page))
        awaitSettled { awaitCalls.get() == 1 }

        loader.detach()

        cancelled.await(2, TimeUnit.SECONDS) shouldBe true
    }

    // KUN -->
    // ---------------------------------------------------------------- embedded `.mokuro`

    /**
     * The chapter artifact's size and modification time, answerable **per call** so a test can
     * simulate the same chapter being re-downloaded (the reader's `.mokuro` memo is keyed on them).
     */
    private var chapterSize = 100L
    private var chapterModified = 1L

    /**
     * A CBZ-shaped chapter (`Chapter 1.cbz`): not a directory, so a `.mokuro` is only reachable
     * through the archive. [siblings] maps the names listed next to it to their text.
     */
    private fun cbzChapter(name: String = "Chapter 1.cbz", siblings: Map<String, String> = emptyMap()): UniFile {
        val siblingFiles = siblings.map { (name, content) ->
            name to mockk<UniFile>().also { file ->
                every { file.name } returns name
                every { file.isDirectory } returns false
                every { file.openInputStream() } returns ByteArrayInputStream(content.encodeToByteArray())
            }
        }.toMap()

        val parent = mockk<UniFile>()
        every { parent.listFiles() } returns siblingFiles.values.toTypedArray()
        every { parent.findFile(any()) } answers { siblingFiles[firstArg<String>()] }

        val chapter = mockk<UniFile>()
        every { chapter.name } returns name
        every { chapter.isDirectory } returns false
        every { chapter.parentFile } returns parent
        every { chapter.length() } answers { chapterSize }
        every { chapter.lastModified() } answers { chapterModified }
        // `Uri` is an android.jar stub: a relaxed mock is the memo key's stable stand-in.
        every { chapter.uri } returns mockk(relaxed = true)
        return chapter
    }

    /** A `.mokuro` volume with one horizontal text block on each of [pageCount] pages. */
    private fun mokuroVolume(pageCount: Int): String = buildString {
        append("""{"version":"1.0","title":"T","title_uuid":"t","volume":"1","volume_uuid":"v","pages":[""")
        append(
            (0 until pageCount).joinToString(",") { index ->
                """{"img_path":"000${index + 1}.jpg","img_width":1000,"img_height":2000,""" +
                    """"blocks":[{"box":[100,200,300,400],"vertical":false,"lines":["embedded-$index"]}]}"""
            },
        )
        append("]}")
    }

    /** A one-page volume whose page is recorded with no blocks (a silent page the bake wrote). */
    private fun silentVolume(): String =
        """{"version":"0.2.0","title":"T","title_uuid":"t","volume":"1","volume_uuid":"v","pages":""" +
            """[{"version":"0.2.0","img_path":"0001.jpg","img_width":1000,"img_height":2000,"blocks":[]}]}"""

    /**
     * The pipeline the app is running, as the loader asks the manager for it. Every volume in these
     * tests that declares nothing is accepted, so a plain (relaxed) answer would work — the explicit
     * stub keeps the comparison meaningful.
     */
    private fun ocrManagerReadingMokuro(provenance: MokuroProvenance = RUNNING_PROVENANCE) = mockk<OcrManager>(relaxed = true) {
        every { queueState } returns MutableStateFlow(emptyList<OcrQueueItem>())
        every { sourceFor(any()) } returns ReaderOcrSource.AUTOMATIC
        every { cacheKey(any(), any(), any()) } returns OcrCacheKey(sourceId = 1L, mangaId = 7L, chapterId = 42L)
        every { currentProvenance() } returns provenance
    }

    /**
     * A sidecar that declares the pipeline it was produced by (what `InlineOcrSession.bake` writes),
     * so the reader can refuse a stale one.
     */
    private fun provenancedVolume(
        pageCount: Int,
        generation: String,
        signature: String,
        identity: String = RUNNING_PROVENANCE.modelIdentity.orEmpty(),
    ): String = mokuroVolume(pageCount).replace(
        """"volume_uuid":"v",""",
        """"volume_uuid":"v","komi_cache_generation":"$generation",""" +
            """"komi_cache_signature":"$signature","komi_model_identity":"$identity",""",
    )

    private fun downloadedPage(index: Int): ReaderPage {
        val chapter = ReaderChapter(chapterModel)
        return ReaderPage(index = index, url = "https://example.org/$index").apply { this.chapter = chapter }
    }

    private fun downloadProviderReturning(chapter: UniFile): DownloadProvider =
        mockk<DownloadProvider>(relaxed = true) {
            coEvery { findChapterDir(any(), any(), any(), any(), any()) } returns chapter
        }

    /**
     * `SourceManager.get` is suspending, so it needs `coEvery`. The source's **id** is what
     * `Source.isLocal()` reads, and a relaxed mock would answer `0` — the local source's id — so a
     * remote source has to be stubbed explicitly.
     */
    private fun sourceManagerReturning(sourceId: Long = REMOTE_SOURCE_ID): SourceManager {
        val manager = mockk<SourceManager>(relaxed = true)
        coEvery { manager.get(any()) } returns mockk(relaxed = true) { every { id } returns sourceId }
        return manager
    }

    /**
     * The sidecar a bake writes lives **inside** the chapter artifact, and no page of a downloaded
     * chapter carries a URL to name a sibling file after — so the loader has to read the archive.
     */
    @Test
    fun `an embedded mokuro is read out of the chapter archive`(): Unit = runBlocking {
        coEvery { getManga.await(any()) } returns Manga.create().copy(id = 7L, source = 1L)
        val ocrManager = ocrManagerReadingMokuro()
        coEvery { ocrManager.cachedBlocks(any(), any(), any()) } returns null
        val chapter = cbzChapter()
        val archiveAccess = mockk<ChapterArchiveAccess>()
        every { archiveAccess.entryNames(chapter) } returns listOf("0001.jpg", "Chapter 1.mokuro")
        every { archiveAccess.readEntryText(chapter, "Chapter 1.mokuro") } returns mokuroVolume(1)
        val loader = loader(
            LOAD_TIMEOUT_MS,
            ocrManager = ocrManager,
            archiveAccess = archiveAccess,
            downloadProvider = downloadProviderReturning(chapter),
            sourceManager = sourceManagerReturning(),
        )

        val first = downloadedPage(index = 0)
        loader.ensureLoaded(listOf(first))
        awaitSettled { loader.blocksFor(first).isNotEmpty() }

        loader.blocksFor(first).map { it.lines } shouldBe listOf(listOf("embedded-0"))
        verify(exactly = 1) { archiveAccess.entryNames(chapter) }
    }

    /**
     * A chapter whose artifact holds no `.mokuro` still uses the sibling beside it: the discovery
     * order is inside **then** out, not inside *instead of* out.
     */
    @Test
    fun `a sibling mokuro is used when the artifact holds none`(): Unit = runBlocking {
        coEvery { getManga.await(any()) } returns Manga.create().copy(id = 7L, source = 1L)
        val ocrManager = ocrManagerReadingMokuro()
        coEvery { ocrManager.cachedBlocks(any(), any(), any()) } returns null
        val chapter = cbzChapter(siblings = mapOf("Chapter 1.cbz" to "", "Chapter 1.mokuro" to mokuroVolume(1)))
        val archiveAccess = mockk<ChapterArchiveAccess>()
        every { archiveAccess.entryNames(chapter) } returns listOf("0001.jpg", "0002.jpg")
        val loader = loader(
            LOAD_TIMEOUT_MS,
            ocrManager = ocrManager,
            archiveAccess = archiveAccess,
            downloadProvider = downloadProviderReturning(chapter),
            sourceManager = sourceManagerReturning(),
        )

        val first = downloadedPage(index = 0)
        loader.ensureLoaded(listOf(first))
        awaitSettled { loader.blocksFor(first).isNotEmpty() }

        loader.blocksFor(first).map { it.lines } shouldBe listOf(listOf("embedded-0"))
        verify(exactly = 0) { archiveAccess.readEntryText(any(), any()) }
    }

    /**
     * An unrelated `.mokuro` inside the artifact must not outrank a correctly named sibling: the
     * exact name and the archive stem are resolved across both sets before "any `.mokuro`" is.
     */
    @Test
    fun `a correctly named sibling beats an unrelated mokuro inside the artifact`(): Unit = runBlocking {
        coEvery { getManga.await(any()) } returns Manga.create().copy(id = 7L, source = 1L)
        val ocrManager = ocrManagerReadingMokuro()
        coEvery { ocrManager.cachedBlocks(any(), any(), any()) } returns null
        val chapter = cbzChapter(siblings = mapOf("Chapter 1.mokuro" to mokuroVolume(1)))
        val archiveAccess = mockk<ChapterArchiveAccess>()
        every { archiveAccess.entryNames(chapter) } returns listOf("0001.jpg", "foo.mokuro")
        val loader = loader(
            LOAD_TIMEOUT_MS,
            ocrManager = ocrManager,
            archiveAccess = archiveAccess,
            downloadProvider = downloadProviderReturning(chapter),
            sourceManager = sourceManagerReturning(),
        )

        val first = downloadedPage(index = 0)
        loader.ensureLoaded(listOf(first))
        awaitSettled { loader.blocksFor(first).isNotEmpty() }

        loader.blocksFor(first).map { it.lines } shouldBe listOf(listOf("embedded-0"))
        // The sibling was read; the unrelated entry inside the archive was not.
        verify(exactly = 0) { archiveAccess.readEntryText(any(), any()) }
    }

    /**
     * The archive is opened **once per chapter artifact**, not once per page — and `invalidate()`
     * (the queue observer, a finished re-download) drops the memo so a newly baked `.mokuro` is read.
     *
     * The two pages are driven **sequentially**: the memo is a plain get→put, so two concurrent loads
     * of one chapter may legally both miss it. What this pins is the steady state, which is what the
     * per-frame reader drive produces.
     */
    @Test
    fun `the archive is consulted once per chapter and again after invalidate`(): Unit = runBlocking {
        coEvery { getManga.await(any()) } returns Manga.create().copy(id = 7L, source = 1L)
        val ocrManager = ocrManagerReadingMokuro()
        coEvery { ocrManager.cachedBlocks(any(), any(), any()) } returns null
        val chapter = cbzChapter()
        val archiveAccess = mockk<ChapterArchiveAccess>()
        every { archiveAccess.entryNames(chapter) } returns listOf("0001.jpg", "0002.jpg", "Chapter 1.mokuro")
        every { archiveAccess.readEntryText(chapter, "Chapter 1.mokuro") } returns mokuroVolume(2)
        val loader = loader(
            LOAD_TIMEOUT_MS,
            ocrManager = ocrManager,
            archiveAccess = archiveAccess,
            downloadProvider = downloadProviderReturning(chapter),
            sourceManager = sourceManagerReturning(),
        )

        val first = downloadedPage(index = 0)
        loader.ensureLoaded(listOf(first))
        awaitSettled { loader.blocksFor(first).isNotEmpty() }
        verify(exactly = 1) { archiveAccess.entryNames(chapter) }

        val second = downloadedPage(index = 1)
        loader.ensureLoaded(listOf(second))
        awaitSettled { loader.blocksFor(second).isNotEmpty() }

        loader.blocksFor(second).map { it.lines } shouldBe listOf(listOf("embedded-1"))
        verify(exactly = 1) { archiveAccess.entryNames(chapter) }

        loader.invalidate()
        loader.ensureLoaded(listOf(first))
        awaitSettled { loader.blocksFor(first).isNotEmpty() }

        verify(exactly = 2) { archiveAccess.entryNames(chapter) }
    }

    /**
     * Two pages of one chapter that are loaded **concurrently** must still open the archive once: the
     * lookup is single-flight, so the second joins the first instead of repeating the (expensive)
     * `entryNames`/`readEntryText` pair. Without it every first page of a chapter paid one archive
     * open — which is the cost the memo exists to remove.
     */
    @Test
    fun `concurrent first pages of one chapter open the archive once`(): Unit = runBlocking {
        coEvery { getManga.await(any()) } returns Manga.create().copy(id = 7L, source = 1L)
        val ocrManager = ocrManagerReadingMokuro()
        coEvery { ocrManager.cachedBlocks(any(), any(), any()) } returns null
        val chapter = cbzChapter()
        val entries = AtomicInteger(0)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val archiveAccess = mockk<ChapterArchiveAccess>()
        every { archiveAccess.entryNames(chapter) } answers {
            entries.incrementAndGet()
            entered.countDown()
            // Held until the test has driven both pages, so the second load is provably concurrent.
            release.await(5, TimeUnit.SECONDS)
            listOf("0001.jpg", "0002.jpg", "Chapter 1.mokuro")
        }
        every { archiveAccess.readEntryText(chapter, "Chapter 1.mokuro") } returns mokuroVolume(2)
        val loader = loader(
            LOAD_TIMEOUT_MS,
            ocrManager = ocrManager,
            archiveAccess = archiveAccess,
            downloadProvider = downloadProviderReturning(chapter),
            sourceManager = sourceManagerReturning(),
        )

        val first = downloadedPage(index = 0)
        val second = downloadedPage(index = 1)
        loader.ensureLoaded(listOf(first, second))
        entered.await(2, TimeUnit.SECONDS) shouldBe true
        release.countDown()

        awaitSettled { loader.blocksFor(first).isNotEmpty() && loader.blocksFor(second).isNotEmpty() }

        loader.blocksFor(second).map { it.lines } shouldBe listOf(listOf("embedded-1"))
        entries.get() shouldBe 1
        verify(exactly = 1) { archiveAccess.entryNames(chapter) }
    }

    /**
     * A **cancelled** lookup is not an answer. Swallowing the `CancellationException` and memoising
     * `""` would record "this chapter has no `.mokuro`" for the rest of the session — the exact
     * moment a sidecar is most likely to appear (mid re-download) — and no later page would open the
     * archive again. The next page of the chapter must still consult it.
     */
    @Test
    fun `a cancelled lookup does not memoise a negative`(): Unit = runBlocking {
        coEvery { getManga.await(any()) } returns Manga.create().copy(id = 7L, source = 1L)
        val ocrManager = ocrManagerReadingMokuro()
        coEvery { ocrManager.cachedBlocks(any(), any(), any()) } returns null
        val chapter = cbzChapter()
        val calls = AtomicInteger(0)
        val archiveAccess = mockk<ChapterArchiveAccess>()
        val names = listOf("0001.jpg", "0002.jpg", "Chapter 1.mokuro")
        every { archiveAccess.entryNames(chapter) } answers {
            // The first owner is cancelled mid-lookup, like a page job torn down while it works.
            if (calls.incrementAndGet() == 1) throw CancellationException("page work cancelled") else names
        }
        every { archiveAccess.readEntryText(chapter, "Chapter 1.mokuro") } returns mokuroVolume(2)
        val loader = loader(
            LOAD_TIMEOUT_MS,
            ocrManager = ocrManager,
            archiveAccess = archiveAccess,
            downloadProvider = downloadProviderReturning(chapter),
            sourceManager = sourceManagerReturning(),
        )

        val first = downloadedPage(index = 0)
        loader.ensureLoaded(listOf(first))
        awaitSettled { calls.get() == 1 }

        val second = downloadedPage(index = 1)
        loader.ensureLoaded(listOf(second))
        awaitSettled { loader.blocksFor(second).isNotEmpty() }

        loader.blocksFor(second).map { it.lines } shouldBe listOf(listOf("embedded-1"))
        verify(exactly = 2) { archiveAccess.entryNames(chapter) }
    }

    /**
     * A **local-source** chapter lives in a folder that normally holds a whole series of
     * `Vol N.mokuro` files beside the archives. `DownloadProvider.findChapterDir` answers for that
     * directory, so treating every answer as a downloaded artifact let the wildcard arm pick
     * `Vol 1.mokuro` for `Vol 2.cbz` and map it **positionally** — the user saw another volume's
     * text. Only a chapter saved by the downloader may fall back to position.
     */
    @Test
    fun `a local chapter is not mapped onto an unrelated sidecar`(): Unit = runBlocking {
        coEvery { getManga.await(any()) } returns Manga.create().copy(id = 7L, source = LocalSource.ID)
        val ocrManager = ocrManagerReadingMokuro()
        coEvery { ocrManager.cachedBlocks(any(), any(), any()) } returns null
        val engineBlock = OcrTextBlock(0.1f, 0.1f, 0.2f, 0.2f, lines = listOf("engine"), vertical = false)
        coEvery { ocrManager.recognizeAndCache(any(), any(), any(), any(), any()) } returns listOf(engineBlock)
        // The chapter is `Vol 2.cbz`; the folder also holds `Vol 1.mokuro`, another volume's sidecar.
        val chapter = cbzChapter(name = "Vol 2.cbz", siblings = mapOf("Vol 1.mokuro" to mokuroVolume(2)))
        val archiveAccess = mockk<ChapterArchiveAccess>()
        every { archiveAccess.entryNames(chapter) } returns listOf("0001.jpg", "0002.jpg")
        val loader = loader(
            LOAD_TIMEOUT_MS,
            ocrManager = ocrManager,
            archiveAccess = archiveAccess,
            downloadProvider = downloadProviderReturning(chapter),
            sourceManager = sourceManagerReturning(sourceId = LocalSource.ID),
        )

        val first = downloadedPage(index = 0).apply { stream = { ByteArrayInputStream(ByteArray(8)) } }
        loader.ensureLoaded(listOf(first))
        awaitSettled { loader.blocksFor(first).isNotEmpty() }

        loader.blocksFor(first).map { it.lines } shouldBe listOf(listOf("engine"))
        coVerify(exactly = 1) { ocrManager.recognizeAndCache(any(), any(), any(), any(), any()) }
    }

    /**
     * ...while the sidecar that **is** this chapter's — matched by name (`Vol 1.cbz` → `Vol 1.mokuro`)
     * — is still used for a local chapter: the name proves the volume, so position is sound there.
     */
    @Test
    fun `a local chapter still uses the sidecar named after it`(): Unit = runBlocking {
        coEvery { getManga.await(any()) } returns Manga.create().copy(id = 7L, source = LocalSource.ID)
        val ocrManager = ocrManagerReadingMokuro()
        coEvery { ocrManager.cachedBlocks(any(), any(), any()) } returns null
        val chapter = cbzChapter(name = "Vol 1.cbz", siblings = mapOf("Vol 1.mokuro" to mokuroVolume(2)))
        val archiveAccess = mockk<ChapterArchiveAccess>()
        every { archiveAccess.entryNames(chapter) } returns listOf("0001.jpg", "0002.jpg")
        val loader = loader(
            LOAD_TIMEOUT_MS,
            ocrManager = ocrManager,
            archiveAccess = archiveAccess,
            downloadProvider = downloadProviderReturning(chapter),
            sourceManager = sourceManagerReturning(sourceId = LocalSource.ID),
        )

        val second = downloadedPage(index = 1)
        loader.ensureLoaded(listOf(second))
        awaitSettled { loader.blocksFor(second).isNotEmpty() }

        loader.blocksFor(second).map { it.lines } shouldBe listOf(listOf("embedded-1"))
        coVerify(exactly = 0) { ocrManager.recognizeAndCache(any(), any(), any(), any(), any()) }
    }

    /**
     * The memo is keyed by the artifact's **size and modification time**, not just its uri: a
     * re-download that bakes a `.mokuro` into the same path must be read again, without waiting for
     * `invalidate()`. A uri-only key answers the stale (negative) result here.
     */
    @Test
    fun `a re-downloaded chapter is looked up again without invalidate`(): Unit = runBlocking {
        coEvery { getManga.await(any()) } returns Manga.create().copy(id = 7L, source = 1L)
        val ocrManager = ocrManagerReadingMokuro()
        coEvery { ocrManager.cachedBlocks(any(), any(), any()) } returns null
        val chapter = cbzChapter()
        val archiveAccess = mockk<ChapterArchiveAccess>()
        every { archiveAccess.entryNames(chapter) } returns listOf("0001.jpg", "0002.jpg", "Chapter 1.mokuro")
        every { archiveAccess.readEntryText(chapter, "Chapter 1.mokuro") } returns mokuroVolume(2)
        val loader = loader(
            LOAD_TIMEOUT_MS,
            ocrManager = ocrManager,
            archiveAccess = archiveAccess,
            downloadProvider = downloadProviderReturning(chapter),
            sourceManager = sourceManagerReturning(),
        )

        val first = downloadedPage(index = 0)
        loader.ensureLoaded(listOf(first))
        awaitSettled { loader.blocksFor(first).isNotEmpty() }
        verify(exactly = 1) { archiveAccess.entryNames(chapter) }

        // The same chapter is downloaded again (a bigger file with a new mtime).
        chapterSize = 250L
        chapterModified = 2L
        val second = downloadedPage(index = 1)
        loader.ensureLoaded(listOf(second))
        awaitSettled { loader.blocksFor(second).isNotEmpty() }

        loader.blocksFor(second).map { it.lines } shouldBe listOf(listOf("embedded-1"))
        verify(exactly = 2) { archiveAccess.entryNames(chapter) }
    }
    // KUN <--

    /**
     * `detach()` must not brick the loader: it is an app-graph singleton and the next reader session
     * reuses it. An implementation that cancels the injected app scope, or that cancels the work but
     * leaves the page's single-flight slot held, silently stops OCR for every later reader.
     */
    @Test
    fun `a page load started after detach still runs`(): Unit = runBlocking {
        val firstCancelled = CountDownLatch(1)
        coEvery { getManga.await(any()) } coAnswers {
            if (awaitCalls.incrementAndGet() == 1) {
                try {
                    awaitCancellation()
                } finally {
                    firstCancelled.countDown()
                }
            } else {
                // Unresolvable: enough to prove the second drive reached the load path at all.
                null
            }
        }
        val loader = loader(loadTimeoutMs = LOAD_TIMEOUT_MS)

        loader.ensureLoaded(listOf(page))
        awaitSettled { awaitCalls.get() == 1 }
        loader.detach()
        awaitSettled { firstCancelled.count == 0L }

        loader.ensureLoaded(listOf(page))
        awaitSettled { awaitCalls.get() == 2 }

        awaitCalls.get() shouldBe 2
    }

    /**
     * A forced re-run supersedes the page's ordinary load: the old load must be cancelled rather
     * than left running beside it (two reads of the same page, and the loser can overwrite the
     * winner's blocks). This is the "a new load cancels the previous load" invariant.
     *
     * It must also hold **for the whole redo**, not just at its start: the reader re-drives
     * `ensureLoaded` every frame with the visible pages and their neighbours, so a redo that
     * released the page's single-flight slot while it worked was read and inferred a second time by
     * a normal load a frame later. The redo is parked in `forceRecognizeAndCache` below while
     * `ensureLoaded` is re-driven, which the released-slot implementation answers with a second
     * `GetManga` call (and a `recognizeAndCache`).
     */
    @Test
    fun `a forced redo cancels the load already in flight for the page`(): Unit = runBlocking {
        val initialLoadCancelled = CountDownLatch(1)
        val redoStarted = CountDownLatch(1)
        val releaseRedo = CountDownLatch(1)
        val forced = AtomicInteger(0)
        val ordinaryRuns = AtomicInteger(0)
        val forcedBlock = block.copy(lines = listOf("強制再実行"))
        val ocrManager = mockk<OcrManager>(relaxed = true) {
            every { queueState } returns MutableStateFlow(emptyList<OcrQueueItem>())
            every { sourceFor(any()) } returns ReaderOcrSource.PADDLE
            every { cacheKey(any(), any(), any()) } returns OcrCacheKey(sourceId = 1L, mangaId = 7L, chapterId = 42L)
        }
        coEvery { getManga.await(any()) } coAnswers {
            if (awaitCalls.incrementAndGet() == 1) {
                try {
                    awaitCancellation()
                } finally {
                    initialLoadCancelled.countDown()
                }
            } else {
                Manga.create().copy(id = 7L, source = 1L)
            }
        }
        coEvery { ocrManager.cachedBlocks(any(), any(), any()) } returns null
        coEvery { ocrManager.recognizeAndCache(any(), any(), any(), any(), any()) } coAnswers {
            ordinaryRuns.incrementAndGet()
            listOf(block)
        }
        coEvery { ocrManager.forceRecognizeAndCache(any(), any(), any(), any(), any()) } coAnswers {
            forced.incrementAndGet()
            redoStarted.countDown()
            releaseRedo.await(5, TimeUnit.SECONDS)
            listOf(forcedBlock)
        }
        page.stream = { ByteArrayInputStream(ByteArray(8)) }
        val loader = loader(LOAD_TIMEOUT_MS, ocrManager = ocrManager)

        loader.ensureLoaded(listOf(page))
        awaitSettled { awaitCalls.get() == 1 }

        loader.redoOcr(page)
        redoStarted.await(2, TimeUnit.SECONDS) shouldBe true
        initialLoadCancelled.await(2, TimeUnit.SECONDS) shouldBe true

        // The per-frame driver, re-driven while the redo is still working. A wrongly-started load is
        // caught the moment it reaches `GetManga`; a fixed `repeat(3) { delay(50) }` only gave it
        // 150 ms to get there, and a loaded machine can exceed that — the test then passed with the
        // defect present.
        awaitNoViolation(
            drive = { loader.ensureLoaded(listOf(page)) },
            violation = { ordinaryRuns.get() != 0 },
        )
        awaitCalls.get() shouldBe 2 // the ordinary load's (cancelled) one, plus the redo's own
        forced.get() shouldBe 1

        releaseRedo.countDown()
        awaitSettled { loader.blocks.value.isNotEmpty() }
        // The redo's result stands: no ordinary load ran to overwrite it.
        loader.blocks.value shouldBe mapOf(page.ocrKey() to listOf(forcedBlock))
        forced.get() shouldBe 1
        ordinaryRuns.get() shouldBe 0
    }

    /**
     * A page load must not release a claim that a **newer** drive registered for the same page.
     * `invalidate()` — reached from the OCR queue observer whenever a cached chapter advances —
     * drops every claim while a load of that page can still be in flight. With an unconditional
     * `inFlight.remove(key)` its late release deletes the claim the re-drive just took, so the page
     * is read and OCRed twice (and the loser can overwrite `_blocks[key]`).
     *
     * The first load is parked in `GetManga.await`; `invalidate()` drops its claim, the re-drive
     * claims the page and parks there too, and only then is the first load released — so its release
     * runs strictly after the second claim. Its own outcome is "not resolvable yet", which also arms
     * the retry backoff; that is waited out below, so the third drive can only be stopped by the
     * claim itself.
     */
    @Test
    fun `a finishing load does not clear the claim a newer drive registered`(): Unit = runBlocking {
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val secondEntered = CountDownLatch(1)
        coEvery { getManga.await(any()) } coAnswers {
            when (awaitCalls.incrementAndGet()) {
                1 -> {
                    firstEntered.countDown()
                    releaseFirst.await(5, TimeUnit.SECONDS)
                    null
                }
                2 -> {
                    secondEntered.countDown()
                    awaitCancellation()
                }
                else -> null
            }
        }
        val loader = loader(loadTimeoutMs = LOAD_TIMEOUT_MS)

        // The first load starts and parks in the source lookup.
        loader.ensureLoaded(listOf(page))
        firstEntered.await(2, TimeUnit.SECONDS) shouldBe true

        // The queue observer clears the cache (and the claims); the page is re-driven and claimed.
        loader.invalidate()
        loader.ensureLoaded(listOf(page))
        secondEntered.await(2, TimeUnit.SECONDS) shouldBe true

        // The first load finishes only now, i.e. strictly after the re-drive claimed the page.
        releaseFirst.countDown()
        delay(RETRY_BACKOFF_MS + 300)

        // The re-drive is still suspended in `GetManga`, so every further drive must be a no-op.
        // Driven over a window rather than once, so a duplicate started on a loaded machine is still
        // caught.
        val deadline = System.currentTimeMillis() + NEGATIVE_WINDOW_MS
        while (true) {
            loader.ensureLoaded(listOf(page))
            awaitCalls.get() shouldBe 2
            if (System.currentTimeMillis() >= deadline) break
            delay(10)
        }
    }

    /**
     * A forced re-run in which **every** page fails — models not downloaded, engine load failure, no
     * page bytes — must be reported as [RedoOcrResult.FAILED]. The reader turns a success into
     * "OCR updated for page N", so an unconditional success told the user the OCR had been updated by
     * a run that changed nothing at all.
     */
    @Test
    fun `a redo where every page fails reports failure instead of success`(): Unit = runBlocking {
        val ocrManager = mockk<OcrManager>(relaxed = true) {
            every { queueState } returns MutableStateFlow(emptyList<OcrQueueItem>())
            every { sourceFor(any()) } returns ReaderOcrSource.PADDLE
            every { cacheKey(any(), any(), any()) } returns OcrCacheKey(sourceId = 1L, mangaId = 7L, chapterId = 42L)
        }
        coEvery { getManga.await(any()) } returns Manga.create().copy(id = 7L, source = 1L)
        // The engine is down (models not downloaded): the forced re-run throws for every page.
        coEvery { ocrManager.forceRecognizeAndCache(any(), any(), any(), any(), any()) } coAnswers {
            throw IllegalStateException("OCR models are not downloaded")
        }
        page.stream = { ByteArrayInputStream(ByteArray(8)) }
        val loader = loader(LOAD_TIMEOUT_MS, ocrManager = ocrManager)

        val results = CopyOnWriteArrayList<RedoOcrResult>()
        loader.redoOcr(page) { results += it }
        awaitSettled { results.isNotEmpty() }

        results.toList() shouldBe listOf(RedoOcrResult.FAILED)
        loader.blocks.value shouldBe emptyMap<OcrPageKey, List<OcrTextBlock>>()
    }

    /**
     * A **partial** success still counts as a success: one page of the chapter failed and one had no
     * readable bytes, but a page was re-OCR'd, so the reader must report "OCR updated" (and the
     * re-OCRed page's blocks are cached). The mirror of the test above: an implementation that
     * reports failure as soon as *any* page failed fails here.
     */
    @Test
    fun `a chapter redo reports success when at least one page was re-OCRed`(): Unit = runBlocking {
        val chapter = ReaderChapter(chapterModel)
        val failing = ReaderPage(index = 0, url = "page0").apply { this.chapter = chapter }
        val unreadable = ReaderPage(index = 1, url = "page1").apply { this.chapter = chapter }
        val succeeding = ReaderPage(index = 2, url = "page2").apply { this.chapter = chapter }
        chapter.state = ReaderChapter.State.Loaded(listOf(failing, unreadable, succeeding))

        val ocrManager = mockk<OcrManager>(relaxed = true) {
            every { queueState } returns MutableStateFlow(emptyList<OcrQueueItem>())
            every { sourceFor(any()) } returns ReaderOcrSource.PADDLE
            every { cacheKey(any(), any(), any()) } returns OcrCacheKey(sourceId = 1L, mangaId = 7L, chapterId = 42L)
        }
        coEvery { getManga.await(any()) } returns Manga.create().copy(id = 7L, source = 1L)
        // Page 0 fails inside the engine (it has bytes), page 1 has no bytes at all, page 2 succeeds.
        failing.stream = { ByteArrayInputStream(ByteArray(8)) }
        unreadable.stream = null
        succeeding.stream = { ByteArrayInputStream(ByteArray(8)) }
        coEvery { ocrManager.forceRecognizeAndCache(any(), any(), any(), any(), any()) } coAnswers {
            if (args[1] == 0) throw IllegalStateException("page 0 failed") else listOf(block)
        }
        val loader = loader(LOAD_TIMEOUT_MS, ocrManager = ocrManager)

        val results = CopyOnWriteArrayList<RedoOcrResult>()
        loader.redoOcr(failing, chapter = true) { results += it }
        awaitSettled { results.isNotEmpty() }

        results.toList() shouldBe listOf(RedoOcrResult.UPDATED)
        // Exactly the page that was re-OCRed got its blocks; the failed and unreadable ones did not.
        loader.blocks.value shouldBe mapOf(succeeding.ocrKey() to listOf(block))
    }

    /**
     * The two early returns used to skip the completion callback entirely, so the reader kept
     * "Re-running OCR…" as the last thing it told the user and never settled the state. Both now
     * report [RedoOcrResult.NOTHING_TO_REDO].
     */
    @Test
    fun `a redo with nothing to run reports that instead of leaving the reader waiting`(): Unit = runBlocking {
        // (a) the chapter has no loaded pages at all.
        val emptyChapter = ReaderChapter(chapterModel)
        val noPages = ReaderPage(index = 0, url = "page").apply { this.chapter = emptyChapter }
        // (b) the manga row is gone, so no page can be resolved into a cache key.
        coEvery { getManga.await(any()) } returns null
        val loader = loader(LOAD_TIMEOUT_MS)

        val results = CopyOnWriteArrayList<RedoOcrResult>()
        loader.redoOcr(noPages, chapter = true) { results += it }
        awaitSettled { results.size == 1 }
        loader.redoOcr(page) { results += it }
        awaitSettled { results.size == 2 }

        results.toList() shouldBe listOf(RedoOcrResult.NOTHING_TO_REDO, RedoOcrResult.NOTHING_TO_REDO)
    }

    /**
     * The opt-out twin of the early returns above: with the feature off, `redoOcr` returns before
     * its work is launched, so `onComplete` used to never fire and the reader kept whatever it had
     * already told the user as the last word. The gate is a "nothing ran" outcome like any other.
     */
    @Test
    fun `a redo while the feature is off reports that nothing ran`(): Unit = runBlocking {
        val loader = loader(LOAD_TIMEOUT_MS, enabled = false)

        val results = CopyOnWriteArrayList<RedoOcrResult>()
        loader.redoOcr(page) { results += it }

        // Reported synchronously, before any work is launched ...
        results.toList() shouldBe listOf(RedoOcrResult.NOTHING_TO_REDO)
        // ... and nothing ran: no manga lookup, hence no page bytes and no engine.
        awaitCalls.get() shouldBe 0
    }

    /**
     * Reading chapter A and then opening chapter B must leave **one** on-demand OCR session: A's
     * page jobs still read A's archive (which the reader recycles on the chapter switch) and race B's
     * session over the engine and the cache. Only `detach()` ended a session, and the reader switches
     * chapter inside the same activity, so A's load used to run to completion beside B's.
     *
     * The first chapter's load is parked in `GetManga.await`; driving the second chapter's page must
     * cancel it. The cancelled load is what the latch reports — an implementation that starts B
     * beside A still calls `GetManga` twice, so only the cancellation proves the switch.
     */
    @Test
    fun `opening another chapter cancels the previous chapter's on-demand load`(): Unit = runBlocking {
        val chapterB = chapterModel.copy(id = 43L, name = "chapter-b", url = "url-b")
        val pageB = ReaderPage(index = 0, url = "page-b").apply {
            this.chapter = ReaderChapter(chapterB)
        }
        val firstCancelled = CountDownLatch(1)
        coEvery { getManga.await(any()) } coAnswers {
            if (awaitCalls.incrementAndGet() == 1) {
                try {
                    awaitCancellation()
                } finally {
                    firstCancelled.countDown()
                }
            } else {
                null // chapter B is "not resolvable yet": enough to prove its load started
            }
        }
        val loader = loader(loadTimeoutMs = LOAD_TIMEOUT_MS)

        loader.ensureLoaded(listOf(page))
        awaitSettled { awaitCalls.get() == 1 }

        loader.ensureLoaded(listOf(pageB))

        firstCancelled.await(2, TimeUnit.SECONDS) shouldBe true
        awaitSettled { awaitCalls.get() == 2 }
    }

    /**
     * The download-triggered queue is **not** on-demand work and must survive an on-demand chapter
     * switch. Its only link to an open reader is `observeOcrQueue`, which collects the queue on the
     * injected app-lifetime scope; cancelling that scope instead of the page-work scope would leave
     * the queue running but the reader frozen (blocks the worker persists stop appearing).
     *
     * Chapter B's page is resolved and cached, the session switches to it, and then the queue
     * advances for B — the observer must still be collecting, so it must invalidate the cache.
     */
    @Test
    fun `a chapter switch leaves the download-triggered queue observer running`(): Unit = runBlocking {
        // The queue is already OCRing chapter B (the download-triggered path) when the reader opens.
        val queue = MutableStateFlow(
            listOf(OcrQueueItem(mangaId = 7L, chapterId = 43L, progress = 0f, currentPage = 0, totalPages = 3)),
        )
        val subscribed = CountDownLatch(1)
        val ocrManager = mockk<OcrManager>(relaxed = true) {
            every { queueState } answers {
                subscribed.countDown()
                queue
            }
            every { sourceFor(any()) } returns ReaderOcrSource.PADDLE
            every { cacheKey(any(), any(), any()) } returns OcrCacheKey(sourceId = 1L, mangaId = 7L, chapterId = 42L)
        }
        coEvery { ocrManager.cachedBlocks(any(), any(), any()) } returns null
        coEvery { ocrManager.recognizeAndCache(any(), any(), any(), any(), any()) } returns listOf(block)
        coEvery { getManga.await(any()) } returns Manga.create().copy(id = 7L, source = 1L)
        page.stream = { ByteArrayInputStream(ByteArray(8)) }
        val chapterB = chapterModel.copy(id = 43L, name = "chapter-b", url = "url-b")
        val pageB = ReaderPage(index = 0, url = "page-b").apply {
            this.chapter = ReaderChapter(chapterB)
        }
        pageB.stream = { ByteArrayInputStream(ByteArray(8)) }
        val loader = loader(LOAD_TIMEOUT_MS, ocrManager = ocrManager)

        // The observer is collecting (on the injected app-lifetime scope) before anything switches.
        subscribed.await(2, TimeUnit.SECONDS) shouldBe true
        delay(SETTLE_MS)

        loader.ensureLoaded(listOf(page))
        awaitSettled { loader.blocks.value.containsKey(page.ocrKey()) }

        loader.ensureLoaded(listOf(pageB))
        awaitSettled { loader.blocks.value.containsKey(pageB.ocrKey()) }

        // The download-triggered queue advances for chapter B. A live observer invalidates the
        // in-memory cache so the freshly persisted blocks are re-read by the open reader; a dead one
        // never does, and the reader keeps showing the pre-switch result.
        queue.value = listOf(OcrQueueItem(mangaId = 7L, chapterId = 43L, progress = 0.3f, currentPage = 1, totalPages = 3))
        delay(SETTLE_MS)
        queue.value = listOf(OcrQueueItem(mangaId = 7L, chapterId = 43L, progress = 0.6f, currentPage = 2, totalPages = 3))

        awaitSettled { loader.blocks.value.isEmpty() }
        loader.blocks.value shouldBe emptyMap<OcrPageKey, List<OcrTextBlock>>()
    }

    /**
     * The last-wins rule must not fire on the session's **own** chapter: the reader re-drives
     * `ensureLoaded` every frame with the visible pages and their neighbours, and a page turn inside
     * the chapter drives new pages. An implementation that ends the session whenever it is driven
     * cancels the load it just started, and OCR of the open chapter never completes.
     */
    @Test
    fun `re-driving the same chapter does not cancel its own session`(): Unit = runBlocking {
        val neighbour = ReaderPage(index = 4, url = "page-next").apply {
            this.chapter = page.chapter
        }
        val firstCancelled = CountDownLatch(1)
        coEvery { getManga.await(any()) } coAnswers {
            awaitCalls.incrementAndGet()
            try {
                awaitCancellation()
            } finally {
                firstCancelled.countDown()
            }
        }
        val loader = loader(loadTimeoutMs = LOAD_TIMEOUT_MS)

        loader.ensureLoaded(listOf(page))
        awaitSettled { awaitCalls.get() == 1 }

        // A turn inside the same chapter, re-driven over a window (the per-frame driver).
        awaitNoViolation(
            drive = { loader.ensureLoaded(listOf(neighbour, page)) },
            violation = { firstCancelled.count == 0L },
            violationMessage = "a page turn inside the chapter cancelled the session it belongs to",
        )
        // Both pages are still owned by the same, still-live session.
        awaitSettled { awaitCalls.get() == 2 }

        loader.detach()
        firstCancelled.await(2, TimeUnit.SECONDS) shouldBe true
    }

    /**
     * The negative twin of [awaitSettled]: re-runs [drive] for [windowMs] and fails the moment
     * [violation] holds, so a wrongly-started load is caught whenever it reaches its first suspension
     * point instead of only when it happens to win a fixed sleep. [windowMs] is a bound on how long
     * the absence is demonstrated, not a delay that must be out-raced.
     */
    private suspend fun awaitNoViolation(
        windowMs: Long = NEGATIVE_WINDOW_MS,
        drive: () -> Unit,
        violation: () -> Boolean,
        violationMessage: String = "a page load reached GetManga while the redo was still in flight",
    ) {
        val deadline = System.currentTimeMillis() + windowMs
        while (true) {
            drive()
            if (violation()) fail(violationMessage)
            if (System.currentTimeMillis() >= deadline) return
            delay(10)
        }
    }

    /**
     * Waits (in real time; the loader launches its work on `Dispatchers.IO`) until [condition] holds,
     * then lets the bookkeeping that follows it — which does not suspend — run before assertions.
     */
    private suspend fun awaitSettled(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) delay(10)
        condition() shouldBe true
        delay(SETTLE_MS)
    }

    // KUN -->
    /**
     * A baked `.mokuro` is a **result** of the engine, but unlike the internal cache it survives an
     * engine or model change. Without the provenance check the reader served the old boxes for good —
     * `cachedBlocks` misses on the new variant, falls to the sidecar, and never re-runs the engine.
     */
    @Test
    fun `a stale sidecar is ignored so the engine produces fresh blocks`(): Unit = runBlocking {
        coEvery { getManga.await(any()) } returns Manga.create().copy(id = 7L, source = 1L)
        val ocrManager = ocrManagerReadingMokuro()
        coEvery { ocrManager.cachedBlocks(any(), any(), any()) } returns null
        val engineBlock = OcrTextBlock(
            xmin = 0.5f,
            ymin = 0.5f,
            xmax = 0.6f,
            ymax = 0.6f,
            lines = listOf("fresh"),
            vertical = false,
        )
        coEvery { ocrManager.recognizeAndCache(any(), any(), any(), any(), any()) } returns listOf(engineBlock)
        val chapter = cbzChapter()
        val archiveAccess = mockk<ChapterArchiveAccess>()
        every { archiveAccess.entryNames(chapter) } returns listOf("0001.jpg", "Chapter 1.mokuro")
        // Written by a different engine generation than the one running now.
        every { archiveAccess.readEntryText(chapter, "Chapter 1.mokuro") } returns
            provenancedVolume(1, generation = "v9", signature = RUNNING_PROVENANCE.cacheSignature)
        val loader = loader(
            LOAD_TIMEOUT_MS,
            ocrManager = ocrManager,
            archiveAccess = archiveAccess,
            downloadProvider = downloadProviderReturning(chapter),
            sourceManager = sourceManagerReturning(),
        )

        val first = downloadedPage(index = 0).apply { stream = { ByteArrayInputStream(ByteArray(8)) } }
        loader.ensureLoaded(listOf(first))
        awaitSettled { loader.blocksFor(first).isNotEmpty() }

        loader.blocksFor(first).map { it.lines } shouldBe listOf(listOf("fresh"))
        coVerify(exactly = 1) { ocrManager.recognizeAndCache(any(), any(), any(), any(), any()) }
    }

    /**
     * The weights were replaced while the selection (and so the signature) stayed the same — a
     * re-fetch of the same release, a hand-staged replacement, the launch migration. The internal
     * cache invalidates on the model identity, so the sidecar has to be stale too, or the reader
     * serves boxes from retired weights and never re-runs the engine.
     */
    @Test
    fun `a sidecar from replaced model files is ignored so the engine re-runs`(): Unit = runBlocking {
        coEvery { getManga.await(any()) } returns Manga.create().copy(id = 7L, source = 1L)
        val ocrManager = ocrManagerReadingMokuro()
        coEvery { ocrManager.cachedBlocks(any(), any(), any()) } returns null
        val engineBlock = OcrTextBlock(
            xmin = 0.5f,
            ymin = 0.5f,
            xmax = 0.6f,
            ymax = 0.6f,
            lines = listOf("new-weights"),
            vertical = false,
        )
        coEvery { ocrManager.recognizeAndCache(any(), any(), any(), any(), any()) } returns listOf(engineBlock)
        val chapter = cbzChapter()
        val archiveAccess = mockk<ChapterArchiveAccess>()
        every { archiveAccess.entryNames(chapter) } returns listOf("0001.jpg", "Chapter 1.mokuro")
        every { archiveAccess.readEntryText(chapter, "Chapter 1.mokuro") } returns provenancedVolume(
            1,
            generation = RUNNING_PROVENANCE.cacheGeneration,
            signature = RUNNING_PROVENANCE.cacheSignature,
            identity = "ocr-manga-v4|det:100:200-REPLACED",
        )
        val loader = loader(
            LOAD_TIMEOUT_MS,
            ocrManager = ocrManager,
            archiveAccess = archiveAccess,
            downloadProvider = downloadProviderReturning(chapter),
            sourceManager = sourceManagerReturning(),
        )

        val first = downloadedPage(index = 0).apply { stream = { ByteArrayInputStream(ByteArray(8)) } }
        loader.ensureLoaded(listOf(first))
        awaitSettled { loader.blocksFor(first).isNotEmpty() }

        loader.blocksFor(first).map { it.lines } shouldBe listOf(listOf("new-weights"))
        coVerify(exactly = 1) { ocrManager.recognizeAndCache(any(), any(), any(), any(), any()) }
    }

    /**
     * A page the sidecar **holds** with no text (`"blocks": []`, what the bake writes for a silent
     * page) is a resolved page: the reader must not re-run the engine for it on every chapter open,
     * which is exactly the cost the bake exists to remove. The internal cache path never persists an
     * empty result, so the sidecar is the only place that answer can come from.
     */
    @Test
    fun `a silent page in the sidecar is honoured without running the engine`(): Unit = runBlocking {
        coEvery { getManga.await(any()) } returns Manga.create().copy(id = 7L, source = 1L)
        val ocrManager = ocrManagerReadingMokuro()
        coEvery { ocrManager.cachedBlocks(any(), any(), any()) } returns null
        val chapter = cbzChapter()
        val archiveAccess = mockk<ChapterArchiveAccess>()
        every { archiveAccess.entryNames(chapter) } returns listOf("0001.jpg", "Chapter 1.mokuro")
        every { archiveAccess.readEntryText(chapter, "Chapter 1.mokuro") } returns silentVolume()
        val loader = loader(
            LOAD_TIMEOUT_MS,
            ocrManager = ocrManager,
            archiveAccess = archiveAccess,
            downloadProvider = downloadProviderReturning(chapter),
            sourceManager = sourceManagerReturning(),
        )

        val first = downloadedPage(index = 0)
        loader.ensureLoaded(listOf(first))
        awaitSettled { loader.blocks.value.containsKey(first.ocrKey()) }

        loader.blocksFor(first) shouldBe emptyList()
        coVerify(exactly = 0) { ocrManager.recognizeAndCache(any(), any(), any(), any(), any()) }
    }

    /**
     * A page the sidecar does **not** hold is "no answer", not "no text": the engine still runs, so a
     * sidecar that covers only part of a chapter cannot hide the rest of it.
     */
    @Test
    fun `a page missing from the sidecar falls through to the engine`(): Unit = runBlocking {
        coEvery { getManga.await(any()) } returns Manga.create().copy(id = 7L, source = 1L)
        val ocrManager = ocrManagerReadingMokuro()
        coEvery { ocrManager.cachedBlocks(any(), any(), any()) } returns null
        val engineBlock = OcrTextBlock(0.1f, 0.1f, 0.2f, 0.2f, lines = listOf("engine"), vertical = false)
        coEvery { ocrManager.recognizeAndCache(any(), any(), any(), any(), any()) } returns listOf(engineBlock)
        val chapter = cbzChapter()
        val archiveAccess = mockk<ChapterArchiveAccess>()
        every { archiveAccess.entryNames(chapter) } returns listOf("0001.jpg", "0002.jpg", "Chapter 1.mokuro")
        // A one-page volume; page 1 is simply not in it.
        every { archiveAccess.readEntryText(chapter, "Chapter 1.mokuro") } returns mokuroVolume(1)
        val loader = loader(
            LOAD_TIMEOUT_MS,
            ocrManager = ocrManager,
            archiveAccess = archiveAccess,
            downloadProvider = downloadProviderReturning(chapter),
            sourceManager = sourceManagerReturning(),
        )

        val second = downloadedPage(index = 1).apply { stream = { ByteArrayInputStream(ByteArray(8)) } }
        loader.ensureLoaded(listOf(second))
        awaitSettled { loader.blocksFor(second).isNotEmpty() }

        loader.blocksFor(second).map { it.lines } shouldBe listOf(listOf("engine"))
        coVerify(exactly = 1) { ocrManager.recognizeAndCache(any(), any(), any(), any(), any()) }
    }

    /**
     * A sidecar from the **current** pipeline is used, and the engine is not consulted: that is what
     * makes the provenance check a filter rather than a cost on every chapter.
     */
    @Test
    fun `a sidecar from the current pipeline is used without running the engine`(): Unit = runBlocking {
        coEvery { getManga.await(any()) } returns Manga.create().copy(id = 7L, source = 1L)
        val ocrManager = ocrManagerReadingMokuro()
        coEvery { ocrManager.cachedBlocks(any(), any(), any()) } returns null
        val chapter = cbzChapter()
        val archiveAccess = mockk<ChapterArchiveAccess>()
        every { archiveAccess.entryNames(chapter) } returns listOf("0001.jpg", "Chapter 1.mokuro")
        every { archiveAccess.readEntryText(chapter, "Chapter 1.mokuro") } returns
            provenancedVolume(
                1,
                generation = RUNNING_PROVENANCE.cacheGeneration,
                signature = RUNNING_PROVENANCE.cacheSignature,
            )
        val loader = loader(
            LOAD_TIMEOUT_MS,
            ocrManager = ocrManager,
            archiveAccess = archiveAccess,
            downloadProvider = downloadProviderReturning(chapter),
            sourceManager = sourceManagerReturning(),
        )

        val first = downloadedPage(index = 0)
        loader.ensureLoaded(listOf(first))
        awaitSettled { loader.blocksFor(first).isNotEmpty() }

        loader.blocksFor(first).map { it.lines } shouldBe listOf(listOf("embedded-0"))
        coVerify(exactly = 0) { ocrManager.recognizeAndCache(any(), any(), any(), any(), any()) }
    }
    // KUN <--

    private companion object {
        /** Margin for the loader's post-resolution state write (it has no suspension point left). */
        private const val SETTLE_MS = 250L

        /** Generous watchdog for the opt-out test: it must not time out (a hang is not the defect). */
        private const val LOAD_TIMEOUT_MS = 5_000L
        /** Keeps the real-time test short while staying well inside the production default. */
        private const val WATCHDOG_MS = 100L

        /** Mirrors `ReaderOcrBlockLoader.RETRY_INTERVAL_NANOS` (1 s) plus a margin. */
        private const val RETRY_BACKOFF_MS = 1_000L

        /**
         * How long a negative expectation is demonstrated for. Long enough that a wrongly-started
         * load on `Dispatchers.IO` reaches `GetManga` on a loaded machine, short enough to keep the
         * suite fast.
         */
        private const val NEGATIVE_WINDOW_MS = 1_000L

        // KUN -->
        /** A non-local source id: `Source.isLocal()` is `id == LocalSource.ID` (which is `0`). */
        private const val REMOTE_SOURCE_ID = 7L

        /** The pipeline the app is running in these tests; see [ocrManagerReadingMokuro]. */
        private val RUNNING_PROVENANCE = MokuroProvenance(
            cacheGeneration = "v10",
            cacheSignature = "ocr-manga-v4t15",
            modelIdentity = "ocr-manga-v4|det:100:200",
        )
        // KUN <--
    }
}

// KUN -->
/**
 * No archive behind the loader: every test here stops at `GetManga.await`, long before a chapter
 * artifact is opened, so this stands in for the real (archive-backed) access.
 */
private object NoArchiveAccess : ChapterArchiveAccess {
    override fun entryNames(chapterFile: UniFile): List<String> = emptyList()

    override fun readEntryText(chapterFile: UniFile, entryName: String): String? = null
}
// KUN <--
