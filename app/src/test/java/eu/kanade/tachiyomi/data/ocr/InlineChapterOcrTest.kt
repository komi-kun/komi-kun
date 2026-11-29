// SPDX-License-Identifier: GPL-3.0-or-later
// KUN -->
// The download-time OCR run and its bake.
//
// What this pins, and why each arm exists:
//  * a chapter whose **every** page was recognised gets a `<chapterDirName>.mokuro` that the reader's
//    parser reads back, with the pages in chapter order (a volume built from the wrong order would
//    put page 1's text on page 2);
//  * a single failed page bakes **nothing** — the volume is mapped by position, so a missing page
//    would shift every page after it;
//  * a split page (more image files than source pages) bakes nothing, for the same reason;
//  * a cancelled session writes nothing;
//  * a stuck recognition cannot hold the download queue forever (`bake` is bounded);
//  * while the feature is off the gate does not even *ask* whether the engine is up, because that
//    initialises the native engine on every chapter download.
// KUN <--
package eu.kanade.tachiyomi.data.ocr

import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.dictionary.DictionaryPreferences
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import mihon.core.ocr.OcrEngine
import mihon.core.ocr.OcrLanguage
import mihon.core.ocr.OcrPreferences
import mihon.core.ocr.cache.OcrCacheKey
import mihon.core.ocr.cache.OcrManager
import mihon.core.ocr.mokuro.MokuroBlock
import mihon.core.ocr.mokuro.MokuroPage
import mihon.core.ocr.mokuro.convertMokuroBlocks
import mihon.core.ocr.mokuro.parseMokuro
import mihon.core.ocr.paddle.ModelDownloader
import org.junit.jupiter.api.Test
import tachiyomi.core.common.ocr.ReaderOcrSource
import tachiyomi.core.common.preference.DictionaryOcrPreferences
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream

class InlineChapterOcrTest {

    private val ocrManager = mockk<OcrManager>(relaxed = true) {
        every { sourceFor(any()) } returns ReaderOcrSource.AUTOMATIC
        every { cacheKey(any(), any(), any()) } returns KEY
    }

    // ------------------------------------------------------------------ the session

    /**
     * The download's temp directory: [images] are the page files it lists (`0001.jpg`, …) and
     * `createFile` records whatever the bake writes, so a test can assert both "was anything
     * written" and its content.
     */
    private class FakeDir(images: List<String>) {
        private val sinks = mutableMapOf<String, ByteArrayOutputStream>()

        private val files: List<UniFile> = images.map { name ->
            val file = mockk<UniFile>()
            every { file.name } returns name
            every { file.isDirectory } returns false
            every { file.openInputStream() } returns ByteArrayInputStream(ByteArray(8))
            file
        }

        val dir: UniFile = mockk {
            every { name } returns "Chapter 1_tmp"
            every { isDirectory } returns true
            every { listFiles() } returns files.toTypedArray()
            every { createFile(any()) } answers {
                val name = firstArg<String>()
                val sink = ByteArrayOutputStream().also { sinks[name] = it }
                val created = mockk<UniFile>()
                every { created.name } returns name
                every { created.openOutputStream() } answers {
                    object : OutputStream() {
                        override fun write(b: Int) = sink.write(b)

                        override fun write(b: ByteArray, off: Int, len: Int) = sink.write(b, off, len)
                    }
                }
                created
            }
        }

        /** The page file the downloader would hand to `submit`. */
        fun file(name: String): UniFile = files.first { it.name == name }

        /** The text written to [name], or null when the bake created no such file. */
        fun textOf(name: String): String? = sinks[name]?.toByteArray()?.decodeToString()
    }

    private fun session(
        bakeTimeoutMs: (Int) -> Long = { 5_000L },
    ) = InlineOcrSession(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        permits = Semaphore(2),
        ocrManager = ocrManager,
        key = KEY,
        source = ReaderOcrSource.AUTOMATIC,
        language = OcrLanguage.JAPANESE,
        title = "My Title",
        volume = "Chapter 1",
        titleUuid = "11111111-1111-1111-1111-111111111111",
        volumeUuid = "22222222-2222-2222-2222-222222222222",
        bakeTimeoutMs = bakeTimeoutMs,
    )

    private fun page(index: Int) = Page(index = index, url = "https://example.org/$index")

    /** Answers each page with a `.mokuro` page named after the file the session passed in. */
    private fun recogniseWith(recognisable: Set<Int>) {
        coEvery {
            ocrManager.recognizeDownloadedPage(any(), any(), any(), any(), any(), any())
        } coAnswers {
            val pageIndex = secondArg<Int>()
            if (pageIndex !in recognisable) {
                null
            } else {
                MokuroPage(
                    imgPath = thirdArg(),
                    imgWidth = 1000,
                    imgHeight = 2000,
                    blocks = listOf(
                        MokuroBlock(
                            box = listOf(100f, 200f, 300f, 400f),
                            vertical = false,
                            lines = listOf("page-$pageIndex"),
                        ),
                    ),
                )
            }
        }
    }

    @Test
    fun `a complete run bakes a mokuro the reader parses back in page order`(): Unit = runBlocking {
        recogniseWith(recognisable = setOf(0, 1))
        val fake = FakeDir(listOf("0001.jpg", "0002.jpg"))
        val session = session()

        session.submit(page(0), fake.file("0001.jpg"))
        session.submit(page(1), fake.file("0002.jpg"))
        session.bake(fake.dir, "Chapter 1", pageCount = 2) shouldBe true

        val volume = parseMokuro(fake.textOf("Chapter 1.mokuro").shouldNotBeNull()).shouldNotBeNull()
        volume.pages shouldHaveSize 2
        // `img_path` is the page's file inside the artifact, and the pages are in chapter order.
        volume.pages.map { it.imgPath } shouldBe listOf("0001.jpg", "0002.jpg")
        // The blocks come back normalized, per page.
        convertMokuroBlocks(volume.pages[0]).single().lines shouldBe listOf("page-0")
        convertMokuroBlocks(volume.pages[1]).single().lines shouldBe listOf("page-1")
    }

    @Test
    fun `one unrecognised page bakes nothing`(): Unit = runBlocking {
        // Page 1 could not be recognised (an unavailable engine, an unreadable file): a one-page
        // volume would shift page 1's text onto page 2.
        recogniseWith(recognisable = setOf(0))
        val fake = FakeDir(listOf("0001.jpg", "0002.jpg"))
        val session = session()

        session.submit(page(0), fake.file("0001.jpg"))
        session.submit(page(1), fake.file("0002.jpg"))
        session.bake(fake.dir, "Chapter 1", pageCount = 2) shouldBe false

        fake.textOf("Chapter 1.mokuro").shouldBeNull()
        verify(exactly = 0) { fake.dir.createFile(any()) }
    }

    @Test
    fun `a split page bakes nothing`(): Unit = runBlocking {
        // Three image files for two source pages: the reader enumerates all three, so a two-page
        // volume would map the third image onto the second source page.
        recogniseWith(recognisable = setOf(0, 1))
        val fake = FakeDir(listOf("0001.jpg", "0002__001.jpg", "0002__002.jpg"))
        val session = session()

        session.submit(page(0), fake.file("0001.jpg"))
        session.submit(page(1), fake.file("0002__001.jpg"))
        session.bake(fake.dir, "Chapter 1", pageCount = 2) shouldBe false

        verify(exactly = 0) { fake.dir.createFile(any()) }
    }

    @Test
    fun `a cancelled session writes nothing`(): Unit = runBlocking {
        // The recognition is parked until the test releases it, so the session is cancelled **while a
        // page is in flight** and the result arrives afterwards. Without the cancel the page would be
        // stored and baked (see the complete-run test), so this discriminates.
        val recognitionStarted = CompletableDeferred<Unit>()
        val pageResult = CompletableDeferred<MokuroPage?>()
        coEvery {
            ocrManager.recognizeDownloadedPage(any(), any(), any(), any(), any(), any())
        } coAnswers {
            recognitionStarted.complete(Unit)
            pageResult.await()
        }
        val fake = FakeDir(listOf("0001.jpg"))
        val session = session()

        session.submit(page(0), fake.file("0001.jpg"))
        recognitionStarted.await()
        session.cancel()
        pageResult.complete(
            MokuroPage("0001.jpg", 1000, 2000, listOf(MokuroBlock(listOf(1f, 2f, 3f, 4f), false, listOf("late")))),
        )

        session.bake(fake.dir, "Chapter 1", pageCount = 1) shouldBe false
        verify(exactly = 0) { fake.dir.createFile(any()) }
    }

    @Test
    fun `a bake that cannot write its file fails without throwing`(): Unit = runBlocking {
        // A provider that refuses the new file (or throws while opening its stream) must not escape
        // into `downloadChapter`: the download stays successful, it just has no baked sidecar.
        recogniseWith(recognisable = setOf(0))
        val fake = FakeDir(listOf("0001.jpg"))
        every { fake.dir.createFile(any()) } returns null
        val session = session()

        session.submit(page(0), fake.file("0001.jpg"))

        session.bake(fake.dir, "Chapter 1", pageCount = 1) shouldBe false
    }

    @Test
    fun `a stuck recognition is bounded instead of stalling the download`(): Unit = runBlocking {
        // The recognition never returns. `bake` runs inside `downloadChapter`, so without a bound the
        // chapter would stay DOWNLOADING forever and the whole download queue would stall behind it.
        val neverRecognised = CompletableDeferred<MokuroPage?>()
        coEvery {
            ocrManager.recognizeDownloadedPage(any(), any(), any(), any(), any(), any())
        } coAnswers { neverRecognised.await() }
        val fake = FakeDir(listOf("0001.jpg"))
        val session = session(bakeTimeoutMs = { 200L })

        session.submit(page(0), fake.file("0001.jpg"))
        val started = System.currentTimeMillis()
        session.bake(fake.dir, "Chapter 1", pageCount = 1) shouldBe false

        (System.currentTimeMillis() - started < 5_000) shouldBe true
        verify(exactly = 0) { fake.dir.createFile(any()) }
    }

    // ------------------------------------------------------------------ the gate

    private class GateProbe(val models: ModelDownloader, val engine: OcrEngine, val session: InlineOcrSession?)

    private fun start(
        enabled: Boolean,
        autoOnDownload: Boolean = true,
        modelsReady: Boolean = true,
        engineAvailable: Boolean = true,
        source: ReaderOcrSource = ReaderOcrSource.AUTOMATIC,
    ): GateProbe {
        val preferences = OcrPreferences(InMemoryPreferenceStore()).apply { this.autoOnDownload.set(autoOnDownload) }
        val dictionaryOcr = DictionaryOcrPreferences(InMemoryPreferenceStore()).apply { choose(enabled) }
        val modelDownloader = mockk<ModelDownloader> { every { isPaddleDownloaded } returns modelsReady }
        val engine = mockk<OcrEngine>(relaxed = true) { every { isAvailable() } returns engineAvailable }
        every { ocrManager.sourceFor(any()) } returns source

        val session = InlineChapterOcr(
            ocrManager = ocrManager,
            ocrPreferences = preferences,
            languageResolver = OcrLanguageResolver(mockk<DictionaryPreferences>(relaxed = true)),
            dictionaryOcrPreferences = dictionaryOcr,
            modelDownloader = modelDownloader,
            engine = engine,
        ).start(mangaId = 2L, sourceId = 1L, chapterId = 3L, mangaTitle = "T", chapterName = "C")

        return GateProbe(modelDownloader, engine, session)
    }

    @Test
    fun `the gate never probes the engine or the models while the feature is off`() {
        // The defect: `isAvailable()` initialises the native engine (System.loadLibrary + nativeInit),
        // so probing it for a download that will not be OCR'd made "off" cost engine work per chapter.
        val off = start(enabled = false)
        off.session.shouldBeNull()
        verify(exactly = 0) { off.models.isPaddleDownloaded }
        verify(exactly = 0) { off.engine.isAvailable() }

        // Same for a download the user did not ask to OCR, and for a policy that cannot read a sidecar.
        val notAsked = start(enabled = true, autoOnDownload = false)
        notAsked.session.shouldBeNull()
        verify(exactly = 0) { notAsked.models.isPaddleDownloaded }
        verify(exactly = 0) { notAsked.engine.isAvailable() }

        val paddleOnly = start(enabled = true, source = ReaderOcrSource.PADDLE)
        paddleOnly.session.shouldBeNull()
        verify(exactly = 0) { paddleOnly.models.isPaddleDownloaded }
        verify(exactly = 0) { paddleOnly.engine.isAvailable() }
    }

    @Test
    fun `the gate does not initialise the engine when the models are not installed`() {
        val probe = start(enabled = true, modelsReady = false)

        probe.session.shouldBeNull()
        verify(exactly = 1) { probe.models.isPaddleDownloaded }
        verify(exactly = 0) { probe.engine.isAvailable() }
    }

    @Test
    fun `an open gate opens a session`() {
        val probe = start(enabled = true)

        probe.session.shouldNotBeNull()
        // The cache key is built from (sourceId, mangaId, chapterId) in that order: a swap would
        // file the chapter's pages under another manga's key, where the reader never looks.
        verify { ocrManager.cacheKey(1L, 2L, 3L) }
        probe.session?.cancel()
    }

    private companion object {
        private val KEY = OcrCacheKey(sourceId = 1L, mangaId = 2L, chapterId = 3L)
    }
}
