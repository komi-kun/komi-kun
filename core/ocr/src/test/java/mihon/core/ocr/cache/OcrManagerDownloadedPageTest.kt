// SPDX-License-Identifier: GPL-3.0-or-later
// KUN -->
// `OcrManager.recognizeDownloadedPage`, the inline OCR of one page: a cached page is baked without
// re-inference and not re-saved; a miss is persisted under the same variant the reader/queue ask for;
// a non-persisting (MOKURO) policy and a dead engine are refused, never cached as "no text".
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
     * An engine whose availability the test decides and that counts inferences; [changeIdentityOnRecognize]
     * moves its identity during a recognition, like a model download landing mid-inference.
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

    /** Every variant the manager asked the cache for, in order (both paths persist, so never null). */
    private val loadedVariants = mutableListOf<String>()
    private val savedVariants = mutableListOf<String>()

    private val key = OcrCacheKey(sourceId = 1L, mangaId = 2L, chapterId = 3L)

    /** The Android decode surface, answered as a 1000x1000 page (below `TILE_TRIGGER_DIMENSION`). */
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
        // Cached: do not write it again.
        coVerify(exactly = 0) { cacheManager.save(any(), any(), any(), any(), any()) }
        val baked = page.shouldNotBeNull()
        baked.imgPath shouldBe "0005.jpg"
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
     * An empty recognition is either a silent page or a degraded engine; like `recognizeAndCache` it
     * is not cached (or it would hide the real result forever), but it is still returned to bake.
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

    /** The provenance is the manager's own generation + signature + model identity, the cache key's parts. */
    @Test
    fun `the current provenance is the engine generation and the release signature`(): Unit = runBlocking {
        val provenance = manager(FakeEngine()).currentProvenance()

        provenance.cacheGeneration.matches(Regex("v\\d+")) shouldBe true
        // The release-derived signature is never empty: SFX-detector pages are never served as dialogue.
        (provenance.cacheSignature.isNotEmpty()) shouldBe true
        provenance.cacheSignature.contains("ocr-manga") shouldBe true
        // Replacing weights without changing the selection only moves the model identity: that is what makes a sidecar stale.
        provenance.modelIdentity shouldBe FakeEngine.IDENTITY_A
    }

    @Test
    fun `the variant is pinned before the inference, not read after it`(): Unit = runBlocking {
        // The identity changes between the read and the write; a variant computed after would file
        // the page the old weights made under the new identity, permanently.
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
