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

    @Test
    fun `resolves a downloaded chapter positionally`() {
        // A downloaded chapter has no page URLs, so it passes an empty image list — the arm the
        // resolver gained for exactly this case.
        val blocks = MokuroChapterLoader.blocksForPage(volumeJson, emptyList(), 1)

        blocks.shouldNotBeNull()
        blocks.first().lines shouldBe listOf("b")
    }

    @Test
    fun `returns null when the page cannot be resolved`() {
        MokuroChapterLoader.blocksForPage(volumeJson, emptyList(), 2).shouldBeNull()
        MokuroChapterLoader.blocksForPage(volumeJson, images, 9).shouldBeNull()
    }

    @Test
    fun `prefers the exact chapter sidecar name`() {
        val present = listOf("other.mokuro", "Chapter 1.mokuro", "Chapter 1.cbz.mokuro")

        MokuroChapterLoader.selectSidecar("Chapter 1.cbz", present) shouldBe "Chapter 1.cbz.mokuro"
    }

    @Test
    fun `falls back to the archive stem`() {
        val present = listOf("other.mokuro", "Chapter 1.mokuro")

        MokuroChapterLoader.selectSidecar("Chapter 1.cbz", present) shouldBe "Chapter 1.mokuro"
    }

    @Test
    fun `falls back to any sidecar deterministically`() {
        val present = listOf("zzz.mokuro", "aaa.mokuro", "cover.jpg")

        MokuroChapterLoader.selectSidecar("Chapter 1", present) shouldBe "aaa.mokuro"
    }

    @Test
    fun `matches sidecar names case-insensitively`() {
        val present = listOf("CHAPTER 1.CBZ.MOKURO")

        MokuroChapterLoader.selectSidecar("chapter 1.cbz", present) shouldBe "CHAPTER 1.CBZ.MOKURO"
    }

    @Test
    fun `returns null when no sidecar is present`() {
        MokuroChapterLoader.selectSidecar("Chapter 1", emptyList()).shouldBeNull()
        MokuroChapterLoader.selectSidecar("Chapter 1", listOf("cover.jpg")).shouldBeNull()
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
}
