// SPDX-License-Identifier: GPL-3.0-or-later
// KUN -->
// `OcrManager.recognizeDownloadedPage` is the inline (download-time) OCR of one page. What it must
// get right, and why each arm is here:
//  * a page that is already cached is **not** re-inferred (that is what makes a resumed/repeated
//    download cheap) and its cached blocks are still baked;
//  * a miss is persisted under the *same* cache key variant the reader and the queue ask for, or the
//    chapter would be recognised twice and the reader would see nothing;
//  * a policy that does not read results back (MOKURO-only) is refused outright instead of spending
//    the engine on output nothing consumes;
//  * an engine that cannot run answers `null`, never a cached "this page has no text".
// KUN <--
package mihon.core.ocr.cache

import android.graphics.BitmapFactory
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mihon.core.ocr.EngineLine
import mihon.core.ocr.NormalizedBBox
import mihon.core.ocr.OcrEngine
import mihon.core.ocr.OcrLanguage
import mihon.core.ocr.OcrPreferences
import mihon.core.ocr.WritingDirection
import mihon.core.ocr.merge.OcrLineMerger
import mihon.core.ocr.model.OcrTextBlock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tachiyomi.core.common.ocr.ReaderOcrSource
import tachiyomi.core.common.preference.DictionaryOcrPreferences
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import java.util.concurrent.atomic.AtomicInteger

class OcrManagerDownloadedPageTest {

    /**
     * An engine whose availability the test decides, and which counts its inferences.
     *
     * [identity] can be made to move **during** a recognition (`changeIdentityOnRecognize`), exactly
     * like a model download landing mid-inference: the cache variant must then still be the one the
     * engine had when the page was read, not the one it has afterwards.
     */
    private class FakeEngine(
        var available: Boolean = true,
        private val changeIdentityOnRecognize: Boolean = false,
        /** A silent page: the engine runs and answers no line at all (a blank panel). */
        private val silent: Boolean = false,
    ) : OcrEngine {
        val recognitions = AtomicInteger(0)

        /** The installed-weights identity, as `modelBytesIdentity()` reports it. */
        var identity: String = IDENTITY_A

        override suspend fun recognize(bytes: ByteArray, language: OcrLanguage): List<EngineLine> {
            recognitions.incrementAndGet()
            if (changeIdentityOnRecognize) identity = IDENTITY_B
            return if (silent) emptyList() else listOf(line)
        }

        override fun isAvailable(): Boolean = available

        override fun modelBytesIdentity(): String? = identity

        companion object {
            const val IDENTITY_A = "release-a|det:100:200"
            const val IDENTITY_B = "release-b|det:300:400"
        }
    }

    private val cacheManager = mockk<OcrCacheManager>(relaxed = true)
    private val store = mockk<OcrStore>(relaxed = true)
    private val merger = mockk<OcrLineMerger>(relaxed = true) {
        every { merge(any(), any(), any()) } returns listOf(block)
    }

    /**
     * Every variant the manager asked the cache for, in order. Non-null lists because MockK's
     * `capture` takes a `MutableList<T : Any>`; both paths here are a persisting source, so the
     * variant is never null.
     */
    private val loadedVariants = mutableListOf<String>()
    private val savedVariants = mutableListOf<String>()

    private val key = OcrCacheKey(sourceId = 1L, mangaId = 2L, chapterId = 3L)

    /**
     * The Android decode surface `imageDimensions`/`recognizePage` use, answered without native code:
     * a 1000x1000 page, far below `TILE_TRIGGER_DIMENSION`, so the engine sees the whole page at once.
     */
    @BeforeEach
    fun mockDecodingApi() {
        mockkStatic(BitmapFactory::class)
        mockkConstructor(BitmapFactory.Options::class)
        every {
            BitmapFactory.decodeByteArray(any<ByteArray>(), any<Int>(), any<Int>(), any())
        } answers {
            val options = arg<BitmapFactory.Options>(3)
            options.outWidth = 1000
            options.outHeight = 1000
            null
        }
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    private fun manager(engine: OcrEngine) = OcrManager(
        engine = engine,
        merger = merger,
        cacheManager = cacheManager,
        store = store,
        preferences = OcrPreferences(InMemoryPreferenceStore()),
        dictionaryOcr = DictionaryOcrPreferences(InMemoryPreferenceStore()).apply { choose(true) },
        scope = CoroutineScope(Dispatchers.Unconfined),
    )

    @Test
    fun `a cached page is baked without running the engine`(): Unit = runBlocking {
        val engine = FakeEngine()
        coEvery { cacheManager.load(any(), any(), any()) } returns listOf(block)
        coEvery { cacheManager.save(any(), any(), any(), any(), any()) } returns Unit

        val page = manager(engine).recognizeDownloadedPage(
            key = key,
            pageIndex = 4,
            imgPath = "0005.jpg",
            bytes = ByteArray(16),
            language = OcrLanguage.JAPANESE,
            source = ReaderOcrSource.AUTOMATIC,
        )

        engine.recognitions.get() shouldBe 0
        // The page was already cached: nothing is written a second time.
        coVerify(exactly = 0) { cacheManager.save(any(), any(), any(), any(), any()) }
        val baked = page.shouldNotBeNull()
        baked.imgPath shouldBe "0005.jpg"
        // The page is emitted in `.mokuro` pixel space, against the decoded page size.
        baked.imgWidth shouldBe 1000
        baked.blocks.single().box shouldBe listOf(100f, 200f, 300f, 400f)
        baked.blocks.single().lines shouldBe listOf("こんにちは")
    }

    @Test
    fun `a miss is recognised and saved under the variant the reader and the queue ask for`(): Unit = runBlocking {
        val engine = FakeEngine()
        coEvery { cacheManager.load(any(), any(), capture(loadedVariants)) } returns null
        coEvery { cacheManager.save(any(), any(), any(), any(), capture(savedVariants)) } returns Unit
        val manager = manager(engine)

        val page = manager.recognizeDownloadedPage(
            key = key,
            pageIndex = 0,
            imgPath = "0001.jpg",
            bytes = ByteArray(16),
            language = OcrLanguage.JAPANESE,
            source = ReaderOcrSource.AUTOMATIC,
        )

        engine.recognitions.get() shouldBe 1
        page.shouldNotBeNull().blocks shouldHaveSize 1
        savedVariants shouldHaveSize 1

        // The reader / queue lookup for the same chapter and source must hit the same entry.
        manager.cachedBlocks(key, pageIndex = 0, source = ReaderOcrSource.AUTOMATIC)
        savedVariants.single() shouldBe loadedVariants.last()
    }

    @Test
    fun `a policy that keeps no results is refused instead of run`(): Unit = runBlocking {
        val engine = FakeEngine()
        coEvery { cacheManager.load(any(), any(), any()) } returns null
        coEvery { cacheManager.save(any(), any(), any(), any(), any()) } returns Unit

        manager(engine).recognizeDownloadedPage(
            key = key,
            pageIndex = 0,
            imgPath = "0001.jpg",
            bytes = ByteArray(16),
            language = OcrLanguage.JAPANESE,
            source = ReaderOcrSource.MOKURO,
        ).shouldBeNull()

        engine.recognitions.get() shouldBe 0
        coVerify(exactly = 0) { cacheManager.save(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `an engine that cannot run answers null and saves nothing`(): Unit = runBlocking {
        val engine = FakeEngine(available = false)
        coEvery { cacheManager.load(any(), any(), any()) } returns null
        coEvery { cacheManager.save(any(), any(), any(), any(), any()) } returns Unit

        manager(engine).recognizeDownloadedPage(
            key = key,
            pageIndex = 0,
            imgPath = "0001.jpg",
            bytes = ByteArray(16),
            language = OcrLanguage.JAPANESE,
            source = ReaderOcrSource.AUTOMATIC,
        ).shouldBeNull()

        engine.recognitions.get() shouldBe 0
        // An empty answer from an engine that cannot run must never be persisted as "no text here".
        coVerify(exactly = 0) { cacheManager.save(any(), any(), any(), any(), any()) }
    }

    /**
     * An **empty** recognition is a page with no text — but it is also what a degraded engine answers
     * (models/`.so` missing, a failed init), which is why `recognizeAndCache` refuses to cache it. The
     * inline path has to do the same, or the empty answer is hidden from every later run forever. It
     * still counts as a recognised page for the bake (returned with no blocks), because a genuinely
     * silent page must still produce a sidecar.
     */
    @Test
    fun `a silent page is not cached but is still returned for the bake`(): Unit = runBlocking {
        val engine = FakeEngine(silent = true)
        coEvery { cacheManager.load(any(), any(), any()) } returns null
        coEvery { cacheManager.save(any(), any(), any(), any(), any()) } returns Unit
        every { merger.merge(any(), any(), any()) } returns emptyList()

        val page = manager(engine).recognizeDownloadedPage(
            key = key,
            pageIndex = 0,
            imgPath = "0001.jpg",
            bytes = ByteArray(16),
            language = OcrLanguage.JAPANESE,
            source = ReaderOcrSource.AUTOMATIC,
        )

        engine.recognitions.get() shouldBe 1
        coVerify(exactly = 0) { cacheManager.save(any(), any(), any(), any(), any()) }
        val baked = page.shouldNotBeNull()
        baked.blocks.shouldBeEmpty()
        baked.imgPath shouldBe "0001.jpg"
        baked.imgWidth shouldBe 1000
    }

    /**
     * The provenance a baked `.mokuro` records is the manager's own generation + signature + model
     * identity — the same three parts the cache key is built from, exposed so the reader cannot drift
     * onto its own copy.
     */
    @Test
    fun `the current provenance is the engine generation and the release signature`(): Unit = runBlocking {
        val provenance = manager(FakeEngine()).currentProvenance()

        provenance.cacheGeneration.matches(Regex("v\\d+")) shouldBe true
        // The release-derived signature is never empty: SFX-detector pages are never served as dialogue.
        (provenance.cacheSignature.isNotEmpty()) shouldBe true
        provenance.cacheSignature.contains("ocr-manga") shouldBe true
        // Replacing the weights without changing the selection only moves the model identity, which
        // is exactly what makes a baked sidecar stale (the cache key has the same three parts).
        provenance.modelIdentity shouldBe FakeEngine.IDENTITY_A
    }

    @Test
    fun `the variant is pinned before the inference, not read after it`(): Unit = runBlocking {
        // The model download lands *during* the recognition: `modelBytesIdentity()` changes between
        // the read that keys the page and the write that stores it. A variant computed afterwards
        // would file a page the old weights produced under the new identity — permanently.
        val engine = FakeEngine(changeIdentityOnRecognize = true)
        coEvery { cacheManager.load(any(), any(), any()) } returns null
        coEvery { cacheManager.save(any(), any(), any(), any(), capture(savedVariants)) } returns Unit

        manager(engine).recognizeDownloadedPage(
            key = key,
            pageIndex = 0,
            imgPath = "0001.jpg",
            bytes = ByteArray(16),
            language = OcrLanguage.JAPANESE,
            source = ReaderOcrSource.AUTOMATIC,
        ).shouldNotBeNull()

        savedVariants.single() shouldEndWith FakeEngine.IDENTITY_A
        savedVariants.single().shouldNotContain(FakeEngine.IDENTITY_B)
    }

    private companion object {
        private val line = EngineLine(
            text = "こんにちは",
            bbox = NormalizedBBox(left = 0.1, top = 0.2, right = 0.3, bottom = 0.4),
            writingDirection = WritingDirection.TTB,
            characterSize = 20.0,
            hasJpText = true,
            hasKanji = false,
        )

        private val block = OcrTextBlock(
            xmin = 0.1f,
            ymin = 0.2f,
            xmax = 0.3f,
            ymax = 0.4f,
            lines = listOf("こんにちは"),
            vertical = true,
            language = "ja",
        )
    }
}
