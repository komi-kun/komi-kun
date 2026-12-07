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
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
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
import java.util.concurrent.atomic.AtomicInteger

class InlineChapterOcrTest {

    private val ocrManager = mockk<OcrManager>(relaxed = true) {
        every { sourceFor(any()) } returns ReaderOcrSource.AUTOMATIC
        every { cacheKey(any(), any(), any()) } returns KEY
    }

    // ------------------------------------------------------------------ the session

    /**
     * The download's temp directory. [images] are the page files it lists; [seed] are files a previous
     * attempt left behind (e.g. its `.mokuro`), which the bake may delete but never lists as a page.
     * `createFile` records whatever the bake writes, so a test can assert both "was anything written"
     * and its content.
     */
    private class FakeDir(images: List<String>, seed: List<String> = emptyList()) {
        private val sinks = mutableMapOf<String, ByteArrayOutputStream>()
        private val present = seed.toMutableSet()

        private val files: List<UniFile> = images.map { name ->
            val file = mockk<UniFile>()
            every { file.name } returns name
            every { file.isDirectory } returns false
            every { file.openInputStream() } returns ByteArrayInputStream(ByteArray(8))
            file
        }

        private val seeded: Map<String, UniFile> = seed.associateWith { name ->
            val file = mockk<UniFile>()
            every { file.name } returns name
            every { file.delete() } answers { present.remove(name) }
            file
        }

        val dir: UniFile = mockk {
            every { name } returns "Chapter 1_tmp"
            every { isDirectory } returns true
            every { listFiles() } returns files.toTypedArray()
            every { findFile(any()) } answers {
                val name = firstArg<String>()
                if (present.contains(name)) seeded[name] else null
            }
            every { createFile(any()) } answers {
                val name = firstArg<String>()
                val sink = ByteArrayOutputStream().also { sinks[name] = it }
                present.add(name)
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

        /** Whether the temp directory currently holds [name]. */
        fun holds(name: String): Boolean = present.contains(name)
    }

    private fun session(
        bakeTimeoutMs: (Int) -> Long = { 5_000L },
        permits: Semaphore = Semaphore(2),
        pageBudgetMs: Long = 60_000L,
        volumeUuid: String = "22222222-2222-2222-2222-222222222222",
        onPermitLost: (Semaphore) -> Unit = {},
    ) = InlineOcrSession(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        permits = permits,
        onPermitLost = onPermitLost,
        ocrManager = ocrManager,
        key = KEY,
        source = ReaderOcrSource.AUTOMATIC,
        language = OcrLanguage.JAPANESE,
        title = "My Title",
        volume = "Chapter 1",
        titleUuid = "11111111-1111-1111-1111-111111111111",
        volumeUuid = volumeUuid,
        pageBudgetMs = pageBudgetMs,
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

        fake.holds("Chapter 1.mokuro") shouldBe true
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

    /**
     * The budget bounds a page's **work**, not its queueing.
     *
     * The pool is app-wide: with `parallelOcrLimit` at its default of 1 and one chapter downloading
     * per source, several chapters of one batch wait behind each other. A per-chapter wall clock sized
     * for that contention expired on exactly those batches and silently disabled the bake, so the
     * budget now starts when the page takes a permit: waiting is free, and only the recognition
     * itself is bounded.
     *
     * Mutation check: charge the wait (move the timeout outside `withPermit`) and the second session
     * fails; drop the budget entirely and the first, parked recognition succeeds instead of failing.
     */
    @Test
    fun `the per-page budget charges the work, not the wait for a permit`(): Unit = runBlocking {
        val gate = start(enabled = true)
        val pool = gate.inline.permitsFor(1)
        val budgetMs = 200L
        val parked = CompletableDeferred<MokuroPage?>()
        val firstStarted = CompletableDeferred<Unit>()
        val calls = AtomicInteger(0)
        coEvery {
            ocrManager.recognizeDownloadedPage(any(), any(), any(), any(), any(), any())
        } coAnswers {
            when (calls.incrementAndGet()) {
                // The first chapter's page takes the only permit and parks there.
                1 -> {
                    firstStarted.complete(Unit)
                    parked.await()
                }
                else -> MokuroPage(thirdArg(), 1000, 2000, listOf(MokuroBlock(listOf(1f, 2f, 3f, 4f), false, listOf("waited"))))
            }
        }
        val waiting = session(permits = pool, pageBudgetMs = budgetMs, volumeUuid = "33333333-3333-3333-3333-333333333333")
        val parkedSession = session(permits = pool, pageBudgetMs = budgetMs)
        val parkedDir = FakeDir(listOf("0001.jpg"))
        val waitingDir = FakeDir(listOf("0001.jpg"))

        parkedSession.submit(page(0), parkedDir.file("0001.jpg"))
        firstStarted.await()
        // Queued behind the parked page for longer than the per-page budget: its *work* has not
        // started yet, so nothing may be charged to it.
        waiting.submit(page(0), waitingDir.file("0001.jpg"))
        delay(budgetMs * 3)

        // The parked page's work ran past its budget: that page fails, so its chapter is not baked.
        parked.complete(MokuroPage("0001.jpg", 1000, 2000, emptyList()))
        parkedSession.bake(parkedDir.dir, "Chapter 1", pageCount = 1) shouldBe false
        verify(exactly = 0) { parkedDir.dir.createFile(any()) }

        // ...while the page that only *waited* still succeeds — and the timeout released its permit.
        waiting.bake(waitingDir.dir, "Chapter 1", pageCount = 1) shouldBe true
        val volume = parseMokuro(waitingDir.textOf("Chapter 1.mokuro").shouldNotBeNull()).shouldNotBeNull()
        convertMokuroBlocks(volume.pages.single()).single().lines shouldBe listOf("waited")
        pool.availablePermits shouldBe 1

        waiting.cancel()
        parkedSession.cancel()
    }

    /**
     * The temp directory **is** reused between attempts (a retry skips the pages already on disk), so
     * a sidecar a **previous** attempt wrote is still there when a retry runs. A retry that does not
     * bake (a page failed, the gate closed, the engine unavailable) must not leave that stale volume
     * for `archiveChapter` to package — the chapter would ship boxes from a run that no longer
     * applies. (`Downloader` repeats the cleanup for the one case this method cannot see: a retry
     * whose gate is closed never gets a session to call `bake` on.)
     */
    @Test
    fun `a run that does not bake removes the previous attempt's sidecar`(): Unit = runBlocking {
        recogniseWith(recognisable = setOf(0))
        val fake = FakeDir(listOf("0001.jpg", "0002.jpg"), seed = listOf("Chapter 1.mokuro"))
        val session = session()

        session.submit(page(0), fake.file("0001.jpg"))
        session.submit(page(1), fake.file("0002.jpg"))
        session.bake(fake.dir, "Chapter 1", pageCount = 2) shouldBe false

        fake.holds("Chapter 1.mokuro") shouldBe false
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

    /** One `InlineChapterOcr` (the app-scoped singleton the downloader holds) plus its probes. */
    private class OpenGate(
        val inline: InlineChapterOcr,
        val models: ModelDownloader,
        val engine: OcrEngine,
        val preferences: OcrPreferences,
    ) {
        fun session(chapterId: Long = 3L): InlineOcrSession? = inline.start(
            mangaId = 2L,
            sourceId = 1L,
            chapterId = chapterId,
            mangaTitle = "T",
            chapterName = "C",
        )
    }

    private fun start(
        enabled: Boolean,
        autoOnDownload: Boolean = true,
        modelsReady: Boolean = true,
        engineAvailable: Boolean = true,
        source: ReaderOcrSource = ReaderOcrSource.AUTOMATIC,
        preferences: OcrPreferences = OcrPreferences(InMemoryPreferenceStore()).apply {
            this.autoOnDownload.set(autoOnDownload)
            this.parallelOcrLimit.set(2)
        },
    ): OpenGate {
        val dictionaryOcr = DictionaryOcrPreferences(InMemoryPreferenceStore()).apply { choose(enabled) }
        val modelDownloader = mockk<ModelDownloader> { every { isPaddleDownloaded } returns modelsReady }
        val engine = mockk<OcrEngine>(relaxed = true) { every { isAvailable() } returns engineAvailable }
        every { ocrManager.sourceFor(any()) } returns source

        return OpenGate(
            inline = InlineChapterOcr(
                ocrManager = ocrManager,
                ocrPreferences = preferences,
                languageResolver = OcrLanguageResolver(mockk<DictionaryPreferences>(relaxed = true)),
                dictionaryOcrPreferences = dictionaryOcr,
                modelDownloader = modelDownloader,
                engine = engine,
            ),
            models = modelDownloader,
            engine = engine,
            preferences = preferences,
        )
    }

    @Test
    fun `the gate never probes the engine or the models while the feature is off`() {
        // The defect: `isAvailable()` initialises the native engine (System.loadLibrary + nativeInit),
        // so probing it for a download that will not be OCR'd made "off" cost engine work per chapter.
        val off = start(enabled = false)
        off.session().shouldBeNull()
        verify(exactly = 0) { off.models.isPaddleDownloaded }
        verify(exactly = 0) { off.engine.isAvailable() }

        // Same for a download the user did not ask to OCR, and for a policy that cannot read a sidecar.
        val notAsked = start(enabled = true, autoOnDownload = false)
        notAsked.session().shouldBeNull()
        verify(exactly = 0) { notAsked.models.isPaddleDownloaded }
        verify(exactly = 0) { notAsked.engine.isAvailable() }

        val paddleOnly = start(enabled = true, source = ReaderOcrSource.PADDLE)
        paddleOnly.session().shouldBeNull()
        verify(exactly = 0) { paddleOnly.models.isPaddleDownloaded }
        verify(exactly = 0) { paddleOnly.engine.isAvailable() }
    }

    @Test
    fun `the gate does not initialise the engine when the models are not installed`() {
        val probe = start(enabled = true, modelsReady = false)

        probe.session().shouldBeNull()
        verify(exactly = 1) { probe.models.isPaddleDownloaded }
        verify(exactly = 0) { probe.engine.isAvailable() }
    }

    @Test
    fun `an open gate opens a session`() {
        val probe = start(enabled = true)

        val session = probe.session().shouldNotBeNull()
        // The cache key is built from (sourceId, mangaId, chapterId) in that order: a swap would
        // file the chapter's pages under another manga's key, where the reader never looks.
        verify { ocrManager.cacheKey(1L, 2L, 3L) }
        session.cancel()
    }

    /**
     * A native call that never returns cannot be interrupted, so its permit is never released —
     * `withTimeoutOrNull` cannot preempt non-suspending code and the `finally` that would release it
     * never runs. `bake`'s safety net is the one place that can presume a permit lost, and retiring
     * the pool is the only way the rest of the process keeps OCR-ing: with the default limit of one,
     * every later chapter would wait on a semaphore that never frees.
     *
     * Mutation check: drop the `onPermitLost` call and the second session gets the same drained pool.
     */
    @Test
    fun `a bake that times out retires the pool for the next session`(): Unit = runBlocking {
        val gate = start(enabled = true)
        val stuck = CompletableDeferred<MokuroPage?>()
        coEvery {
            ocrManager.recognizeDownloadedPage(any(), any(), any(), any(), any(), any())
        } coAnswers { stuck.await() }
        // The live pool, with one permit already in flight (the stuck recognition holds it).
        val pool = gate.inline.permitsFor(2)
        pool.tryAcquire() shouldBe true
        val stuckSession = session(
            permits = pool,
            bakeTimeoutMs = { 200L },
            onPermitLost = gate.inline::retirePermits,
        )
        val fake = FakeDir(listOf("0001.jpg"))

        stuckSession.submit(page(0), fake.file("0001.jpg"))
        stuckSession.bake(fake.dir, "Chapter 1", pageCount = 1) shouldBe false
        verify(exactly = 0) { fake.dir.createFile(any()) }

        // The next chapter gets a **fresh** pool with the full permit count, not the drained one.
        val next = gate.session(chapterId = 4L).shouldNotBeNull()
        (next.permits === pool) shouldBe false
        next.permits.availablePermits shouldBe 2
        next.cancel()
    }

    // ------------------------------------------------------------------ the permit pool

    /**
     * The defect this pins: the permit pool used to be created per session, and a session is one
     * chapter — while `Downloader.launchSourceJob` runs one chapter per source concurrently. The
     * number of decoded pages held and cache writes in flight was therefore
     * `parallelOcrLimit × active sources`, although the preference reads as the global cap (native
     * inference itself is capped separately, process-wide, by `PaddleOcrEngine.inferPermits`).
     */
    @Test
    fun `sessions of one app share one recognition permit pool`() {
        val gate = start(enabled = true)
        val first = gate.session(chapterId = 3L).shouldNotBeNull()
        val second = gate.session(chapterId = 4L).shouldNotBeNull()

        first.permits shouldBeSameInstanceAs second.permits
        // One pool, not one per session: every permit taken through one session blocks the other.
        repeat(2) { first.permits.tryAcquire() shouldBe true }
        second.permits.tryAcquire() shouldBe false

        repeat(2) { first.permits.release() }
        second.permits.tryAcquire() shouldBe true
        second.permits.release()
        first.cancel()
        second.cancel()
    }

    @Test
    fun `a changed parallel limit yields a pool of the new size`() {
        // The preference can change between downloads; the pool is swapped (never leaked) so the next
        // session is sized by the new value, while sessions already running finish on the old pool.
        val gate = start(enabled = true)
        val before = gate.session(chapterId = 3L).shouldNotBeNull()
        before.permits.availablePermits shouldBe 2

        gate.preferences.parallelOcrLimit.set(3)
        val after = gate.session(chapterId = 4L).shouldNotBeNull()

        (after.permits === before.permits) shouldBe false
        after.permits.availablePermits shouldBe 3
        repeat(3) { after.permits.tryAcquire() shouldBe true }
        after.permits.tryAcquire() shouldBe false
        repeat(3) { after.permits.release() }

        // The same limit again keeps the live pool instead of building one per chapter.
        val afterAgain = gate.session(chapterId = 5L).shouldNotBeNull()
        afterAgain.permits shouldBeSameInstanceAs after.permits

        before.cancel()
        after.cancel()
        afterAgain.cancel()
    }

    // ------------------------------------------------------------------ the baked volume

    /**
     * `title_uuid` names the **manga** and `volume_uuid` the chapter. Both used to be chapter-scoped,
     * so every chapter of one manga looked like a distinct title to a consumer grouping volumes.
     */
    @Test
    fun `volumes of one manga share a title uuid and differ by volume uuid`(): Unit = runBlocking {
        recogniseWith(recognisable = setOf(0))
        val gate = start(enabled = true)

        val firstChapter = gate.session(chapterId = 3L).shouldNotBeNull()
        val firstDir = FakeDir(listOf("0001.jpg"))
        firstChapter.submit(page(0), firstDir.file("0001.jpg"))
        firstChapter.bake(firstDir.dir, "Chapter 1", pageCount = 1) shouldBe true

        val secondChapter = gate.session(chapterId = 4L).shouldNotBeNull()
        val secondDir = FakeDir(listOf("0001.jpg"))
        secondChapter.submit(page(0), secondDir.file("0001.jpg"))
        secondChapter.bake(secondDir.dir, "Chapter 1", pageCount = 1) shouldBe true

        val first = parseMokuro(firstDir.textOf("Chapter 1.mokuro").shouldNotBeNull()).shouldNotBeNull()
        val second = parseMokuro(secondDir.textOf("Chapter 1.mokuro").shouldNotBeNull()).shouldNotBeNull()

        first.titleUuid shouldBe second.titleUuid
        (first.volumeUuid == second.volumeUuid) shouldBe false
    }

    /** A silent page is a recognised page: it bakes as `"blocks": []` instead of blocking the volume. */
    @Test
    fun `a page with no text still bakes as an empty blocks array`(): Unit = runBlocking {
        coEvery {
            ocrManager.recognizeDownloadedPage(any(), any(), any(), any(), any(), any())
        } coAnswers {
            val pageIndex = secondArg<Int>()
            MokuroPage(
                imgPath = thirdArg(),
                imgWidth = 1000,
                imgHeight = 2000,
                blocks = if (pageIndex == 0) {
                    listOf(MokuroBlock(box = listOf(100f, 200f, 300f, 400f), vertical = false, lines = listOf("text")))
                } else {
                    emptyList()
                },
            )
        }
        val fake = FakeDir(listOf("0001.jpg", "0002.jpg"))
        val session = session()

        session.submit(page(0), fake.file("0001.jpg"))
        session.submit(page(1), fake.file("0002.jpg"))
        session.bake(fake.dir, "Chapter 1", pageCount = 2) shouldBe true

        val volume = parseMokuro(fake.textOf("Chapter 1.mokuro").shouldNotBeNull()).shouldNotBeNull()
        volume.pages shouldHaveSize 2
        volume.pages[1].blocks.shouldBeEmpty()
        convertMokuroBlocks(volume.pages[1]).shouldBeEmpty()
        convertMokuroBlocks(volume.pages[0]).single().lines shouldBe listOf("text")
    }

    private companion object {
        private val KEY = OcrCacheKey(sourceId = 1L, mangaId = 2L, chapterId = 3L)
    }
}
