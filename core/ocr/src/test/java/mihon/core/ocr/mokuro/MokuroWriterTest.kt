// SPDX-License-Identifier: GPL-3.0-or-later
// KUN -->
// The `.mokuro` writer must produce exactly what the parser/resolver/converter read back: pixel
// boxes against the page size, `img_path` naming the archived page, deterministic ids, and a page
// with no text that still keeps its position.
// KUN <--
package mihon.core.ocr.mokuro

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import mihon.core.ocr.OcrLineGeometry
import mihon.core.ocr.model.OcrTextBlock
import org.junit.jupiter.api.Test
import kotlin.math.abs

class MokuroWriterTest {

    private val block = OcrTextBlock(
        xmin = 0.1f,
        ymin = 0.2f,
        xmax = 0.3f,
        ymax = 0.4f,
        lines = listOf("あ", "い"),
        vertical = true,
        lineGeometries = listOf(
            OcrLineGeometry(xmin = 0.1f, ymin = 0.2f, xmax = 0.2f, ymax = 0.3f),
            OcrLineGeometry(xmin = 0.21f, ymin = 0.2f, xmax = 0.3f, ymax = 0.4f),
        ),
        language = "ja",
    )

    private val horizontalBlock = OcrTextBlock(
        xmin = 0.5f,
        ymin = 0.6f,
        xmax = 0.9f,
        ymax = 0.7f,
        lines = listOf("hello"),
        vertical = false,
        language = "ja",
    )

    private fun volume(pages: List<MokuroPage>) = MokuroWriter.volume(
        title = "My Title",
        volume = "Chapter 1",
        titleUuid = MokuroWriter.deterministicUuid("title:s1/m2"),
        volumeUuid = MokuroWriter.deterministicUuid("volume:s1/m2/c3"),
        pages = pages,
    )

    /**
     * The form the download bake writes: one page per chapter page, in page order. The pages carry
     * **different** sizes on purpose — a writer that reused one page's dimensions for the whole
     * volume would scale every box of the second page wrongly.
     */
    private fun encodedVolume() = MokuroWriter.encode(
        volume(
            listOf(
                MokuroWriter.page("0001.jpg", 1000, 2000, listOf(block, horizontalBlock)),
                MokuroWriter.page("0002.jpg", 1200, 1800, emptyList()),
            ),
        ),
    )

    @Test
    fun `a written volume parses back with the same page order and image paths`() {
        val parsed = parseMokuro(encodedVolume())

        parsed.shouldNotBeNull()
        parsed.pages shouldHaveSize 2
        parsed.pages.map { it.imgPath } shouldBe listOf("0001.jpg", "0002.jpg")
        parsed.pages.map { it.imgWidth to it.imgHeight } shouldBe listOf(1000 to 2000, 1200 to 1800)
    }

    @Test
    fun `boxes are written in pixel space and convert back to the same normalized blocks`() {
        val written = MokuroWriter.page("0001.jpg", 1000, 2000, listOf(block, horizontalBlock))

        // Pixel space, against the page's own size — the unit `.mokuro` stores and the converter
        // divides by. A writer that kept the normalized value would emit box [0.1, 0.2, 0.3, 0.4].
        written.blocks[0].box shouldBe listOf(100f, 400f, 300f, 800f)
        written.blocks[0].vertical shouldBe true
        written.blocks[0].lines shouldBe listOf("あ", "い")
        written.blocks[0].linesCoords shouldHaveSize 2
        written.blocks[0].linesCoords[0] shouldBe listOf(
            listOf(100f, 400f),
            listOf(200f, 400f),
            listOf(200f, 600f),
            listOf(100f, 600f),
        )
        written.blocks[1].box shouldBe listOf(500f, 1200f, 900f, 1400f)
        written.blocks[1].vertical shouldBe false

        // ...and back: the normalized blocks the reader overlays are the ones the engine produced.
        val roundTripped = convertMokuroBlocks(parseMokuro(encodedVolume())!!.pages[0])

        roundTripped shouldHaveSize 2
        roundTripped[0].xmin.almost(block.xmin)
        roundTripped[0].ymin.almost(block.ymin)
        roundTripped[0].xmax.almost(block.xmax)
        roundTripped[0].ymax.almost(block.ymax)
        roundTripped[0].vertical shouldBe true
        roundTripped[0].lines shouldBe listOf("あ", "い")
        val lines = roundTripped[0].lineGeometries.orEmpty()
        lines shouldHaveSize 2
        lines[0].xmin.almost(0.1f)
        lines[1].ymax.almost(0.4f)
        roundTripped[1].xmin.almost(horizontalBlock.xmin)
        roundTripped[1].ymax.almost(horizontalBlock.ymax)
        roundTripped[1].vertical shouldBe false
    }

    @Test
    fun `a page with no blocks keeps its position as an empty blocks array`() {
        val written = MokuroWriter.page("0002.jpg", 1200, 1800, emptyList())

        written.blocks.shouldBeEmpty()
        // The JSON the parser sees: `"blocks": []`, not an omitted key (which would not parse) and
        // not a shorter `pages` array (which would shift every later page).
        val json = MokuroWriter.encode(
            volume(listOf(written, MokuroWriter.page("0003.jpg", 1200, 1800, emptyList()))),
        )

        json shouldContain "\"img_path\":\"0002.jpg\""
        json shouldContain "\"blocks\":[]"

        val parsed = parseMokuro(json)
        parsed.shouldNotBeNull()
        parsed.pages shouldHaveSize 2
        parsed.pages[1].imgPath shouldBe "0003.jpg"
        parsed.pages[1].blocks.shouldBeEmpty()
        convertMokuroBlocks(parsed.pages[0]).shouldBeEmpty()
    }

    @Test
    fun `blocks with no text or a degenerate box are not written`() {
        val written = MokuroWriter.page(
            "0001.jpg",
            1000,
            2000,
            listOf(
                // The reader would drop these: a box with no area, and one with no non-blank line.
                block.copy(xmax = 0.1f),
                horizontalBlock.copy(lines = listOf(" ", "")),
                block,
            ),
        )

        written.blocks shouldHaveSize 1
        written.blocks.single().lines shouldBe listOf("あ", "い")
    }

    /**
     * A blank line is dropped **with its polygon**, so the file's `lines` and `lines_coords` stay the
     * same length — the reader's converter filters blank `lines` and maps `linesCoords`
     * unconditionally, so a polygon without its text line made it read back more geometries than
     * lines and its geometry-derived line order bailed out.
     */
    @Test
    fun `a blank line is dropped together with its polygon`() {
        val mixed = block.copy(
            lines = listOf("あ", "   ", "", "い"),
            lineGeometries = listOf(
                OcrLineGeometry(xmin = 0.1f, ymin = 0.2f, xmax = 0.2f, ymax = 0.3f),
                // Blank text with a real box: dropped, and so is this polygon.
                OcrLineGeometry(xmin = 0.21f, ymin = 0.2f, xmax = 0.3f, ymax = 0.3f),
                // Neither: dropped.
                OcrLineGeometry(xmin = 0.1f, ymin = 0.2f, xmax = 0.1f, ymax = 0.2f),
                OcrLineGeometry(xmin = 0.1f, ymin = 0.31f, xmax = 0.3f, ymax = 0.4f),
            ),
        )

        val written = MokuroWriter.page("0001.jpg", 1000, 2000, listOf(mixed)).blocks.single()

        written.lines shouldBe listOf("あ", "い")
        // One polygon per kept line, in the same order.
        written.linesCoords shouldHaveSize written.lines.size
        written.linesCoords[0] shouldBe listOf(
            listOf(100f, 400f),
            listOf(200f, 400f),
            listOf(200f, 600f),
            listOf(100f, 600f),
        )
        written.linesCoords[1][1] shouldBe listOf(300f, 620f)
    }

    /**
     * The assertion that would have caught the blank-line defect: the file must **round-trip** —
     * `parseMokuro` then `convertMokuroBlocks` — with `lines` and the per-line geometry of the same
     * length (or no geometry at all), never more polygons than lines.
     */
    @Test
    fun `a mixed block round-trips through the parser with aligned lines and geometry`() {
        val mixed = block.copy(
            vertical = false,
            lines = listOf("あ", "   ", "い"),
            lineGeometries = listOf(
                OcrLineGeometry(xmin = 0.1f, ymin = 0.2f, xmax = 0.2f, ymax = 0.3f),
                OcrLineGeometry(xmin = 0.21f, ymin = 0.2f, xmax = 0.3f, ymax = 0.3f),
                OcrLineGeometry(xmin = 0.1f, ymin = 0.31f, xmax = 0.3f, ymax = 0.4f),
            ),
        )
        val json = MokuroWriter.encode(
            volume(listOf(MokuroWriter.page("0001.jpg", 1000, 2000, listOf(mixed)))),
        )

        val readBack = convertMokuroBlocks(parseMokuro(json).shouldNotBeNull().pages.single()).single()

        readBack.lines shouldBe listOf("あ", "い")
        val geometries = readBack.lineGeometries.orEmpty()
        // Either no per-line geometry at all, or exactly one box per line — never more boxes than
        // lines (which is what a kept-together blank line produced).
        geometries shouldHaveSize readBack.lines.size
        // ...and the geometry-derived reading order still works over it.
        readBack.orderedLineIndices() shouldBe listOf(0, 1)
    }

    /**
     * The all-or-nothing half of the rule: one kept line without usable geometry drops
     * `lines_coords` for the whole block (a shorter polygon array would misalign it), while the text
     * of every line survives.
     */
    @Test
    fun `a non-blank line without usable geometry keeps its text and drops the coords`() {
        val partlyDegenerate = block.copy(
            lines = listOf("あ", "い"),
            lineGeometries = listOf(
                OcrLineGeometry(xmin = 0.1f, ymin = 0.2f, xmax = 0.2f, ymax = 0.3f),
                // Zero-width: unusable.
                OcrLineGeometry(xmin = 0.21f, ymin = 0.2f, xmax = 0.21f, ymax = 0.3f),
            ),
        )

        val written = MokuroWriter.page("0001.jpg", 1000, 2000, listOf(partlyDegenerate)).blocks.single()

        written.lines shouldBe listOf("あ", "い")
        written.linesCoords.shouldBeEmpty()
    }

    @Test
    fun `a block whose lines and geometries disagree emits no per-line coords instead of misaligned ones`() {
        // Two line texts but three geometries: no index alignment exists, so the block keeps its box
        // and text and drops `lines_coords` rather than pairing line 2 with the wrong polygon.
        val unaligned = block.copy(
            lines = listOf("あ", "い"),
            lineGeometries = listOf(
                OcrLineGeometry(xmin = 0.1f, ymin = 0.2f, xmax = 0.2f, ymax = 0.3f),
                OcrLineGeometry(xmin = 0.21f, ymin = 0.2f, xmax = 0.3f, ymax = 0.3f),
                OcrLineGeometry(xmin = 0.1f, ymin = 0.31f, xmax = 0.3f, ymax = 0.4f),
            ),
        )

        val written = MokuroWriter.page("0001.jpg", 1000, 2000, listOf(unaligned)).blocks.single()

        written.lines shouldBe listOf("あ", "い")
        written.linesCoords.shouldBeEmpty()
    }

    /**
     * `mokuro`'s overlay pass reads `result_blk["font_size"]` unconditionally, so every block we write
     * must carry a number. Ours is the median line size in pixels (line height for horizontal text,
     * line width for vertical text) and `-1` — upstream's own "unknown" default — when the block has
     * no usable per-line geometry, because we do not invent quads to fill the gap.
     */
    @Test
    fun `every block carries a pixel font size, or the unknown sentinel`() {
        val written = MokuroWriter.page("0001.jpg", 1000, 2000, listOf(block, horizontalBlock, block.copy(lines = listOf("x"), lineGeometries = null)))

        // `block` is vertical: its two line quads are ~100 px and ~90 px wide -> median ~100.
        written.blocks[0].fontSize!!.almost(100f)
        // `horizontalBlock` carries no line geometry at all.
        written.blocks[1].fontSize shouldBe -1f
        // Same block, text but no geometry.
        written.blocks[2].fontSize shouldBe -1f
        // A horizontal block's size is its line height: 0.1 of 2000 px.
        val horizontalWithGeometry = block.copy(
            vertical = false,
            lines = listOf("a"),
            lineGeometries = listOf(OcrLineGeometry(xmin = 0.1f, ymin = 0.2f, xmax = 0.5f, ymax = 0.25f)),
        )
        MokuroWriter.page("0001.jpg", 1000, 2000, listOf(horizontalWithGeometry)).blocks.single().fontSize!!
            .almost(100f)
        // Degenerate quads are not usable geometry: the sentinel, never a zero size.
        val degenerate = block.copy(
            lines = listOf("a"),
            lineGeometries = listOf(OcrLineGeometry(xmin = 0.1f, ymin = 0.2f, xmax = 0.1f, ymax = 0.2f)),
        )
        MokuroWriter.page("0001.jpg", 1000, 2000, listOf(degenerate)).blocks.single().fontSize shouldBe -1f
    }

    @Test
    fun `the volume and every page declare the format revision`() {
        // `mokuro` has never had a 1.x release; a consumer prints this value as the producer version.
        MokuroWriter.VERSION shouldBe "0.2.0"
        val volume = parseMokuro(encodedVolume()).shouldNotBeNull()

        volume.version shouldBe "0.2.0"
        volume.pages.forEach { it.version shouldBe "0.2.0" }
    }

    @Test
    fun `the volume ids are deterministic per manga and chapter`() {
        val first = MokuroWriter.deterministicUuid("title:s1/m2/c3")

        // Re-baking the same chapter (a re-download) must not look like a different volume.
        MokuroWriter.deterministicUuid("title:s1/m2/c3") shouldBe first
        MokuroWriter.deterministicUuid("volume:s1/m2/c3") shouldNotBe first
        MokuroWriter.deterministicUuid("title:s1/m2/c4") shouldNotBe first
        // A UUID, not an opaque hash string: the format stores `title_uuid`/`volume_uuid` as UUIDs.
        first.length shouldBe 36
    }

    /**
     * The provenance keys are what lets the reader recognise a sidecar written by an engine/model it
     * no longer runs (see `MokuroProvenance`), so the writer has to emit them — and only when it has
     * them, or a provenance-less volume would look "current" forever.
     */
    @Test
    fun `the provenance is written when given and omitted when not`() {
        val withProvenance = MokuroWriter.encode(
            MokuroWriter.volume(
                title = "T",
                volume = "1",
                titleUuid = "t",
                volumeUuid = "v",
                pages = emptyList(),
                provenance = MokuroProvenance(
                    cacheGeneration = "v10",
                    cacheSignature = "ocr-manga-v4t15",
                    modelIdentity = "ocr-manga-v4|det:100:200|rec:300:400",
                ),
            ),
        )

        withProvenance shouldContain "\"komi_cache_generation\":\"v10\""
        withProvenance shouldContain "\"komi_cache_signature\":\"ocr-manga-v4t15\""
        // Replacing the model files without changing the selection keeps the signature identical, so
        // the model-byte identity is what makes such a volume stale.
        withProvenance shouldContain "\"komi_model_identity\":\"ocr-manga-v4|det:100:200|rec:300:400\""
        val parsed = parseMokuro(withProvenance).shouldNotBeNull()
        parsed.komiCacheGeneration shouldBe "v10"
        parsed.komiCacheSignature shouldBe "ocr-manga-v4t15"
        parsed.komiModelIdentity shouldBe "ocr-manga-v4|det:100:200|rec:300:400"

        // No provenance: the keys are absent, not `null` — a foreign `.mokuro` has none of them.
        val withoutProvenance = encodedVolume()
        listOf("komi_cache_generation", "komi_cache_signature", "komi_model_identity").forEach {
            (withoutProvenance.contains(it)) shouldBe false
        }
        val parsedPlain = parseMokuro(withoutProvenance).shouldNotBeNull()
        parsedPlain.komiCacheGeneration shouldBe null
        parsedPlain.komiCacheSignature shouldBe null
        parsedPlain.komiModelIdentity shouldBe null

        // An engine that cannot report its model bytes records no identity key at all.
        val noIdentity = MokuroWriter.encode(
            MokuroWriter.volume(
                title = "T",
                volume = "1",
                titleUuid = "t",
                volumeUuid = "v",
                pages = emptyList(),
                provenance = MokuroProvenance(cacheGeneration = "v10", cacheSignature = "sig", modelIdentity = null),
            ),
        )
        (noIdentity.contains("komi_model_identity")) shouldBe false
        noIdentity shouldContain "\"komi_cache_generation\":\"v10\""
    }

    @Test
    fun `provenance matches only what it declares`() {
        val current = MokuroProvenance(cacheGeneration = "v10", cacheSignature = "sig-a", modelIdentity = "id-a")

        fun volumeWith(generation: String?, signature: String?, identity: String? = "id-a") =
            parsedPlainVolume(generation, signature, identity)

        // Declared and current (all three): usable.
        volumeWith("v10", "sig-a").matchesProvenance(current) shouldBe true
        // Declared and different: an engine or model change, so the boxes are stale.
        volumeWith("v9", "sig-a").matchesProvenance(current) shouldBe false
        volumeWith("v10", "sig-b").matchesProvenance(current) shouldBe false
        // The model files were replaced while the selection (and so the signature) stayed the same.
        volumeWith("v10", "sig-a", identity = "id-b").matchesProvenance(current) shouldBe false
        // Nothing declared (a foreign or pre-provenance file): accepted.
        volumeWith(null, null, identity = null).matchesProvenance(current) shouldBe true
        // Half-declared: the key that is there still has to match.
        volumeWith("v10", null).matchesProvenance(current) shouldBe true
        volumeWith("v9", null).matchesProvenance(current) shouldBe false
        // An engine that cannot report its bytes now is "unknown", not "different".
        volumeWith("v10", "sig-a").matchesProvenance(
            MokuroProvenance(cacheGeneration = "v10", cacheSignature = "sig-a", modelIdentity = null),
        ) shouldBe true
    }

    private fun parsedPlainVolume(generation: String?, signature: String?, identity: String? = null) = MokuroVolume(
        version = MokuroWriter.VERSION,
        title = "T",
        titleUuid = "t",
        volume = "1",
        volumeUuid = "v",
        pages = emptyList(),
        komiCacheGeneration = generation,
        komiCacheSignature = signature,
        komiModelIdentity = identity,
    )

    @Test
    fun `the encoded volume carries every field the parser requires`() {
        val json = encodedVolume()

        listOf(
            "\"version\":\"${MokuroWriter.VERSION}\"",
            "\"title\":\"My Title\"",
            "\"title_uuid\":\"",
            "\"volume\":\"Chapter 1\"",
            "\"volume_uuid\":\"",
            "\"img_width\":1000",
            "\"img_height\":2000",
            "\"img_width\":1200",
            "\"img_height\":1800",
            "\"lines_coords\":",
        ).forEach { json shouldContain it }
        // The ids are the deterministic ones, not a random UUID per write.
        json shouldContain MokuroWriter.deterministicUuid("volume:s1/m2/c3")
    }
}

/** Float equality within the tolerance a pixel ↔ normalized round trip needs. */
private fun Float.almost(expected: Float) {
    (abs(this - expected) <= 1e-3f) shouldBe true
}
