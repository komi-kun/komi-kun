// SPDX-License-Identifier: GPL-3.0-or-later
// KUN -->
// Format conformance against what `mokuro` (kha-white/mokuro, `_version.py` = 0.2.5) and
// mokuro-reader write and read: the fixture is hand-written here (upstream test data's licence is
// unknown), and it keeps the extra keys real files carry (`chars`, `spine_width`, an object-valued
// `ocr_engine`) plus integer `box`/`font_size`, which a lenient parser must ignore/load.
// KUN <--
package mihon.core.ocr.mokuro

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import mihon.core.ocr.cache.MokuroChapterLoader
import org.junit.jupiter.api.Test

class MokuroConformanceTest {

    /** A volume shaped the way `mokuro` 0.2.5 writes one, with the extra keys real files carry. */
    private val realShapedJson = """
        {
          "version": "0.2.5",
          "title": "Kimi wa Houkago Insomnia",
          "title_uuid": "0a1b2c3d-4e5f-4a6b-8c9d-0e1f2a3b4c5d",
          "volume": "1",
          "volume_uuid": "9f8e7d6c-5b4a-4392-8170-6f5e4d3c2b1a",
          "pages": [
            {
              "version": "0.2.5",
              "img_path": "Kimi wa Houkago Insomnia/1/0001.jpg",
              "img_width": 1414,
              "img_height": 2000,
              "blocks": [
                {
                  "box": [139.0, 96.0, 654.0, 1100.0],
                  "vertical": true,
                  "font_size": 30.5,
                  "lines": ["そういう", "ことか"],
                  "lines_coords": [
                    [[139.0, 96.0], [282.0, 96.0], [282.0, 1100.0], [139.0, 1100.0]],
                    [[283.0, 96.0], [426.0, 96.0], [426.0, 1100.0], [283.0, 1100.0]]
                  ]
                },
                {
                  "box": [700.0, 1200.0, 1300.0, 1400.0],
                  "vertical": false,
                  "font_size": 18.0,
                  "lines": ["セリフ"],
                  "lines_coords": [
                    [[700.0, 1200.0], [1300.0, 1200.0], [1300.0, 1400.0], [700.0, 1400.0]]
                  ]
                },
                {
                  "box": [37, 0, 863, 235],
                  "vertical": false,
                  "font_size": 24,
                  "lines": ["整数の箱"],
                  "lines_coords": [
                    [[37, 0], [863, 0], [863, 235], [37, 235]]
                  ]
                }
              ]
            },
            {
              "version": "0.2.5",
              "img_path": "Kimi wa Houkago Insomnia/1/0002.jpg",
              "img_width": 1414,
              "img_height": 2000,
              "blocks": []
            }
          ],
          "chars": 1234,
          "spine_width": 12.5,
          "ocr_engine": {"name": "manga-ocr", "version": "0.1.13"}
        }
    """.trimIndent()

    @Test
    fun `a real mokuro shaped volume parses with its block fields intact`() {
        val volume = parseMokuro(realShapedJson).shouldNotBeNull()

        volume.version shouldBe "0.2.5"
        volume.title shouldBe "Kimi wa Houkago Insomnia"
        volume.pages shouldHaveSize 2
        volume.pages[0].version shouldBe "0.2.5"
        volume.pages[0].imgWidth shouldBe 1414

        val block = volume.pages[0].blocks.first()
        block.vertical shouldBe true
        // `font_size` is what `mokuro`'s overlay pass reads unconditionally.
        block.fontSize shouldBe 30.5f
        block.lines shouldBe listOf("そういう", "ことか")
        block.linesCoords shouldHaveSize block.lines.size
        volume.pages[0].blocks[1].fontSize shouldBe 18.0f

        // Upstream's sample writes boxes/font_size as integers: int vs float must load into the same model.
        val integerBlock = volume.pages[0].blocks[2]
        integerBlock.box shouldBe listOf(37f, 0f, 863f, 235f)
        integerBlock.fontSize shouldBe 24f
        integerBlock.lines shouldBe listOf("整数の箱")

        // The silent page is a real page with no blocks, not a missing page.
        volume.pages[1].blocks.shouldBeEmpty()
    }

    @Test
    fun `a real mokuro shaped volume converts to normalized blocks with aligned geometry`() {
        val page = parseMokuro(realShapedJson).shouldNotBeNull().pages.first()

        val blocks = convertMokuroBlocks(page)

        blocks shouldHaveSize 3
        blocks[0].vertical shouldBe true
        blocks[0].xmin shouldBe 139f / 1414f
        blocks[0].lines shouldBe listOf("そういう", "ことか")
        blocks[0].lineGeometries.orEmpty() shouldHaveSize 2
        blocks[0].lineGeometries!![1].xmin shouldBe 283f / 1414f
        blocks[1].vertical shouldBe false
        blocks[1].lineGeometries.orEmpty() shouldHaveSize 1
        // The integer-valued block normalizes the same way as the float-valued ones.
        blocks[2].xmin shouldBe 37f / 1414f
        blocks[2].ymin shouldBe 0f
        blocks[2].ymax shouldBe 235f / 2000f
        blocks[2].lines shouldBe listOf("整数の箱")
    }

    @Test
    fun `a real mokuro shaped volume resolves by name and positionally for a downloaded artifact`() {
        val volume = parseMokuro(realShapedJson).shouldNotBeNull()
        val names = listOf(
            ImageFileInfo(name = "0001.jpg", relativePath = "0001.jpg", basename = "0001"),
            ImageFileInfo(name = "0002.jpg", relativePath = "0002.jpg", basename = "0002"),
        )

        resolveMokuroPage(volume, names, 0)?.imgPath shouldBe "Kimi wa Houkago Insomnia/1/0001.jpg"
        resolveMokuroPage(volume, names, 1)?.imgPath shouldBe "Kimi wa Houkago Insomnia/1/0002.jpg"
        // A downloaded chapter has no names: position only, and only when the caller says so.
        resolveMokuroPage(volume, emptyList(), 1, allowPositionalFallback = true)?.imgPath shouldBe
            "Kimi wa Houkago Insomnia/1/0002.jpg"
        resolveMokuroPage(volume, emptyList(), 1).shouldBeNull()
    }

    @Test
    fun `the silent page answers an empty block list, not null`() {
        // The sidecar is authoritative for a page it holds: null made the reader re-run the engine for it.
        val blocks = MokuroChapterLoader.blocksForPage(
            content = realShapedJson,
            imageFiles = emptyList(),
            pageIndex = 1,
            allowPositionalFallback = true,
        )

        blocks.shouldNotBeNull().shouldBeEmpty()
    }

    @Test
    fun `a block without font_size still parses`() {
        // Consumers tolerate its absence and older files have none, but omitting it must not fail to load.
        val withoutFontSize = realShapedJson.replace("\"font_size\": 30.5,", "")

        val block = parseMokuro(withoutFontSize).shouldNotBeNull().pages[0].blocks.first()

        block.fontSize.shouldBeNull()
        block.lines shouldBe listOf("そういう", "ことか")
    }
}
