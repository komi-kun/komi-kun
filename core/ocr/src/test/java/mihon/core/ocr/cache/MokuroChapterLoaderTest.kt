// SPDX-License-Identifier: GPL-3.0-or-later
// KUN -->
// Unit tests for the runtime `.mokuro` path (fix B1): sidecar selection + page parsing.
// KUN <--
package mihon.core.ocr.cache

import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import mihon.core.ocr.mokuro.ImageFileInfo
import mihon.core.ocr.mokuro.MokuroProvenance
import org.junit.jupiter.api.Test

class MokuroChapterLoaderTest {

    private val volumeJson = """
        {
          "version": "1.0",
          "title": "T",
          "title_uuid": "t",
          "volume": "1",
          "volume_uuid": "v",
          "pages": [
            {
              "img_path": "T/1/001.jpg",
              "img_width": 1000,
              "img_height": 2000,
              "blocks": [
                { "box": [100, 200, 300, 400], "vertical": true, "lines": ["あ"], "lines_coords": [] }
              ]
            },
            {
              "img_path": "T/1/002.jpg",
              "img_width": 1000,
              "img_height": 2000,
              "blocks": [
                { "box": [10, 20, 30, 40], "vertical": false, "lines": ["b"] }
              ]
            }
          ]
        }
    """.trimIndent()

    private val images = listOf(
        ImageFileInfo(name = "001.jpg", relativePath = "001.jpg", basename = "001"),
        ImageFileInfo(name = "002.jpg", relativePath = "002.jpg", basename = "002"),
    )

    @Test
    fun `parses and resolves the requested page`() {
        val blocks = MokuroChapterLoader.blocksForPage(volumeJson, images, 1)

        blocks.shouldNotBeNull()
        blocks shouldHaveSize 1
        blocks.first().vertical shouldBe false
        blocks.first().lines shouldBe listOf("b")
    }

    @Test
    fun `returns null for malformed content`() {
        MokuroChapterLoader.blocksForPage("{ not json", images, 0).shouldBeNull()
    }

    // KUN -->
    @Test
    fun `resolves a downloaded chapter positionally only when the caller allows it`() {
        // A downloaded chapter has no page URLs, so it passes an empty image list **and** the flag:
        // the arm the resolver gained for exactly this case.
        val blocks = MokuroChapterLoader.blocksForPage(volumeJson, emptyList(), 1, allowPositionalFallback = true)

        blocks.shouldNotBeNull()
        blocks.first().lines shouldBe listOf("b")
    }
    // KUN <--

    @Test
    fun `returns null when the page cannot be resolved`() {
        // KUN -->
        // An empty image list **without** the flag maps nothing: it can also mean "the page list has
        // not loaded", and mapping positionally there would overlay a foreign sidecar.
        MokuroChapterLoader.blocksForPage(volumeJson, emptyList(), 2).shouldBeNull()
        MokuroChapterLoader.blocksForPage(volumeJson, emptyList(), 0).shouldBeNull()
        // KUN <--
        MokuroChapterLoader.blocksForPage(volumeJson, images, 9).shouldBeNull()
    }

    // KUN -->
    @Test
    fun `a sidecar from a current pipeline is used`() {
        val blocks = MokuroChapterLoader.blocksForPage(
            content = provenanceJson(generation = "v10", signature = "sig-a"),
            imageFiles = images,
            pageIndex = 0,
            expectedProvenance = MokuroProvenance("v10", "sig-a"),
        )

        blocks.shouldNotBeNull()
        blocks.first().lines shouldBe listOf("あ")
    }

    @Test
    fun `a sidecar from an older engine generation is ignored`() {
        // The boxes were produced by an engine generation the app no longer runs; serving them would
        // keep the stale text forever, because nothing re-runs a sidecar.
        MokuroChapterLoader.blocksForPage(
            content = provenanceJson(generation = "v9", signature = "sig-a"),
            imageFiles = images,
            pageIndex = 0,
            expectedProvenance = MokuroProvenance("v10", "sig-a"),
        ).shouldBeNull()
    }

    @Test
    fun `a sidecar from different model or threshold settings is ignored`() {
        MokuroChapterLoader.blocksForPage(
            content = provenanceJson(generation = "v10", signature = "sig-b"),
            imageFiles = images,
            pageIndex = 0,
            expectedProvenance = MokuroProvenance("v10", "sig-a"),
        ).shouldBeNull()
    }

    @Test
    fun `a sidecar from replaced model files is ignored`() {
        // The selection (and so the signature) did not change — only the weights on disk did. The
        // internal cache key invalidates on the model identity, so the sidecar must be just as stale.
        MokuroChapterLoader.blocksForPage(
            content = provenanceJson(generation = "v10", signature = "sig-a", identity = "id-b"),
            imageFiles = images,
            pageIndex = 0,
            expectedProvenance = MokuroProvenance("v10", "sig-a", modelIdentity = "id-a"),
        ).shouldBeNull()
    }

    @Test
    fun `a sidecar whose model identity cannot be compared is accepted`() {
        // An engine that cannot report its bytes ("unknown") must not invalidate every sidecar.
        MokuroChapterLoader.blocksForPage(
            content = provenanceJson(generation = "v10", signature = "sig-a", identity = "id-a"),
            imageFiles = images,
            pageIndex = 0,
            expectedProvenance = MokuroProvenance("v10", "sig-a", modelIdentity = null),
        ).shouldNotBeNull()
    }

    @Test
    fun `a sidecar that declares no provenance is accepted`() {
        // Every foreign `.mokuro` (mokuro.moe, a hand-made sidecar) and our own files from before the
        // keys existed declare nothing: refusing them would disable the feature for those sources.
        val blocks = MokuroChapterLoader.blocksForPage(
            content = volumeJson,
            imageFiles = images,
            pageIndex = 0,
            expectedProvenance = MokuroProvenance("v10", "sig-a"),
        )

        blocks.shouldNotBeNull()
        blocks.first().lines shouldBe listOf("あ")
    }

    /** [volumeJson] with the two provenance keys this app writes. */
    private fun provenanceJson(
        generation: String,
        signature: String,
        identity: String = "id-a",
    ): String = volumeJson.replace(
        """"volume_uuid": "v",""",
        """"volume_uuid": "v",
          "komi_cache_generation": "$generation",
          "komi_cache_signature": "$signature",
          "komi_model_identity": "$identity",""",
    )
    // KUN <--

    // KUN -->
    @Test
    fun `prefers the exact chapter sidecar name over the archive stem`() {
        // `Chapter 1.cbz.mokuro` is the exact name of the artifact; `Chapter 1.mokuro` is only its
        // stem. As a sibling, the exact name must win (the sidecar selector is the only one, so this
        // is where the old `selectSidecar` cases live now).
        val location = MokuroChapterLoader.selectSidecarLocation(
            chapterName = "Chapter 1.cbz",
            insideNames = emptyList(),
            siblingNames = listOf("other.mokuro", "Chapter 1.mokuro", "Chapter 1.cbz.mokuro"),
        )

        location?.name shouldBe "Chapter 1.cbz.mokuro"
        location?.insideChapter shouldBe false
    }

    @Test
    fun `falls back to the archive stem`() {
        val location = MokuroChapterLoader.selectSidecarLocation(
            chapterName = "Chapter 1.cbz",
            insideNames = emptyList(),
            siblingNames = listOf("other.mokuro", "Chapter 1.mokuro"),
        )

        location?.name shouldBe "Chapter 1.mokuro"
        location?.insideChapter shouldBe false
    }

    @Test
    fun `falls back to any sidecar deterministically`() {
        // Nothing named after the chapter: the wildcard arm picks the sorted first.
        val location = MokuroChapterLoader.selectSidecarLocation(
            chapterName = "Chapter 1",
            insideNames = emptyList(),
            siblingNames = listOf("zzz.mokuro", "aaa.mokuro", "cover.jpg"),
        )

        location?.name shouldBe "aaa.mokuro"
    }

    @Test
    fun `matches sidecar names case-insensitively`() {
        val location = MokuroChapterLoader.selectSidecarLocation(
            chapterName = "chapter 1.cbz",
            insideNames = listOf("CHAPTER 1.CBZ.MOKURO"),
            siblingNames = emptyList(),
        )

        location?.name shouldBe "CHAPTER 1.CBZ.MOKURO"
        location?.insideChapter shouldBe true
    }

    @Test
    fun `returns null when no sidecar is present on either side`() {
        MokuroChapterLoader.selectSidecarLocation("Chapter 1", emptyList(), emptyList()).shouldBeNull()
        MokuroChapterLoader.selectSidecarLocation(
            "Chapter 1",
            listOf("001.jpg"),
            listOf("cover.jpg"),
        ).shouldBeNull()
    }

    @Test
    fun `prefers a sidecar inside the chapter artifact over a sibling one`() {
        val location = MokuroChapterLoader.selectSidecarLocation(
            chapterName = "Chapter 1.cbz",
            insideNames = listOf("0001.jpg", "0002.jpg", "Chapter 1.mokuro"),
            siblingNames = listOf("Chapter 1.cbz", "Chapter 1.mokuro"),
        )

        // Same name in both places: the baked copy wins, a hand-dropped sibling can be stale.
        location?.name shouldBe "Chapter 1.mokuro"
        location?.insideChapter shouldBe true
    }

    @Test
    fun `falls back to the sibling sidecar when the artifact holds none`() {
        val location = MokuroChapterLoader.selectSidecarLocation(
            chapterName = "Chapter 1.cbz",
            insideNames = listOf("0001.jpg", "0002.jpg"),
            siblingNames = listOf("Chapter 1.cbz", "Chapter 1.mokuro"),
        )

        location?.name shouldBe "Chapter 1.mokuro"
        location?.insideChapter shouldBe false
    }

    @Test
    fun `a directory chapter finds the baked sidecar among its own files`() {
        // Folder mode: the bake writes `<chapterDirName>.mokuro` inside the chapter directory, whose
        // name carries no extension, so the exact-name arm matches it.
        val location = MokuroChapterLoader.selectSidecarLocation(
            chapterName = "Chapter 1",
            insideNames = listOf("001.jpg", "002.jpg", "Chapter 1.mokuro"),
            siblingNames = listOf("Chapter 1", "Other Chapter"),
        )

        location?.name shouldBe "Chapter 1.mokuro"
        location?.insideChapter shouldBe true
    }

    @Test
    fun `a correctly named sibling outranks an unrelated mokuro inside the artifact`() {
        // The order is exact name → archive stem → any `.mokuro`, each resolved inside first. Asking
        // for "any `.mokuro` inside" before the exact/stem arms let a stray `foo.mokuro` inside the
        // chapter beat the correctly named sibling beside it.
        val location = MokuroChapterLoader.selectSidecarLocation(
            chapterName = "Chapter 1.cbz",
            insideNames = listOf("0001.jpg", "foo.mokuro"),
            siblingNames = listOf("Chapter 1.cbz", "Chapter 1.mokuro"),
        )

        location?.name shouldBe "Chapter 1.mokuro"
        location?.insideChapter shouldBe false
    }

    @Test
    fun `an exact name inside still wins over a stem match beside it`() {
        // A directory chapter (`Chapter 1`, no extension): the exact arm matches its own sidecar,
        // while the sibling set only has a stem candidate.
        val location = MokuroChapterLoader.selectSidecarLocation(
            chapterName = "Chapter 1",
            insideNames = listOf("001.jpg", "Chapter 1.mokuro"),
            siblingNames = listOf("Chapter 1.mokuro", "Chapter 1.cbz.mokuro"),
        )

        location?.name shouldBe "Chapter 1.mokuro"
        location?.insideChapter shouldBe true
    }

    @Test
    fun `the wildcard arm still prefers the artifact's sidecar over a sibling one`() {
        val location = MokuroChapterLoader.selectSidecarLocation(
            chapterName = "Chapter 1.cbz",
            insideNames = listOf("0001.jpg", "zzz.mokuro"),
            siblingNames = listOf("aaa.mokuro"),
        )

        location?.name shouldBe "zzz.mokuro"
        location?.insideChapter shouldBe true
    }

    @Test
    fun `no sidecar anywhere resolves to null`() {
        MokuroChapterLoader.selectSidecarLocation(
            chapterName = "Chapter 1.cbz",
            insideNames = listOf("0001.jpg"),
            siblingNames = listOf("Chapter 1.cbz"),
        ).shouldBeNull()
    }
    // KUN <--
}
