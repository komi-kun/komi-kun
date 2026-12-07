// SPDX-License-Identifier: GPL-3.0-or-later
// KUN -->
// The write half of the `.mokuro` format: bake engine results into a sidecar that
// `parseMokuro`/`resolveMokuroPage`/`convertMokuroBlocks` (the read half) can consume unchanged.
//
// A `.mokuro` stores **pixel** coordinates (box + per-line polygons) against the page's own
// `img_width`/`img_height`, while the engine pipeline works in normalized viewer blocks
// (`OcrTextBlock`, 0..1). The writer therefore multiplies back by the decoded page size — the same
// size `convertMokuroBlocks` divides by — so a write → parse → convert round trip reproduces the
// blocks the engine produced.
// KUN <--
package mihon.core.ocr.mokuro

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import mihon.core.ocr.OcrLineGeometry
import mihon.core.ocr.model.OcrTextBlock
import java.util.UUID

/**
 * Builds `.mokuro` volumes from per-page OCR results and serializes them the way [parseMokuro] reads
 * them back (UTF-8 JSON, snake_case field names, `lines_coords` always present).
 */
object MokuroWriter {

    /**
     * The **format revision** this writer emits, not a package komi-kun ships: `mokuro` has never had
     * a 1.x release (0.2.5 is current), and a consumer that prints the value as a producer version
     * would label our files with a version that does not exist. `0.2.0` is the value this port's
     * upstream (Chimahon) writes and a revision every 0.2.x consumer accepts.
     */
    const val VERSION: String = "0.2.0"

    /**
     * `encodeDefaults` so `lines_coords` is always written, even for a block whose per-line polygons
     * the engine did not provide: the field is part of the format, not an optional extra.
     * `explicitNulls = false` so the nullable provenance keys are **omitted** (not written as
     * `null`) when a volume is encoded without them.
     */
    private val json = Json {
        encodeDefaults = true
        explicitNulls = false
    }

    /**
     * One page in `.mokuro` shape: [imgPath] is the page's file name inside the artifact (e.g.
     * `0001.jpg`), [imgWidth]/[imgHeight] the **decoded** (orientation-applied) page size the
     * normalized [blocks] are relative to.
     *
     * Driven boxes are converted to pixel space, and a block the reader would drop (a degenerate box
     * or no non-blank line) is dropped here too, so the file never carries data the parser discards.
     * A page with no text is still a page: it keeps its position with `"blocks": []`.
     */
    fun page(
        imgPath: String,
        imgWidth: Int,
        imgHeight: Int,
        blocks: List<OcrTextBlock>,
    ): MokuroPage {
        val width = imgWidth.toFloat()
        val height = imgHeight.toFloat()
        return MokuroPage(
            imgPath = imgPath,
            imgWidth = imgWidth,
            imgHeight = imgHeight,
            blocks = blocks.mapNotNull { it.toMokuroBlock(width, height) },
            // Every real mokuro page carries the producer version; ours is the same value as the
            // volume's, because that is the revision this writer emits.
            version = VERSION,
        )
    }

    /**
     * Assembles a volume from already-converted [pages], in chapter page order.
     *
     * [provenance] is the [MokuroProvenance] of the run that produced the pages; its keys are omitted
     * from the JSON when null (a volume written without provenance, or an engine that cannot report
     * its model bytes).
     */
    fun volume(
        title: String,
        volume: String,
        titleUuid: String,
        volumeUuid: String,
        pages: List<MokuroPage>,
        // KUN -->
        provenance: MokuroProvenance? = null,
        // KUN <--
    ): MokuroVolume = MokuroVolume(
        version = VERSION,
        title = title,
        titleUuid = titleUuid,
        volume = volume,
        volumeUuid = volumeUuid,
        pages = pages,
        // KUN -->
        komiCacheGeneration = provenance?.cacheGeneration,
        komiCacheSignature = provenance?.cacheSignature,
        komiModelIdentity = provenance?.modelIdentity,
        // KUN <--
    )

    /** Serializes [volume] to the JSON a `.mokuro` file holds. */
    fun encode(volume: MokuroVolume): String = json.encodeToString(volume)

    /**
     * A deterministic, name-based UUID for [identity].
     *
     * Re-running the bake for the same manga/chapter must produce the same ids, or every re-download
     * would look like a different volume to anything that keys on them (`UUID.nameUUIDFromBytes` is
     * the name-based v3 derivation: same name, same UUID, across processes and devices).
     */
    fun deterministicUuid(identity: String): String =
        UUID.nameUUIDFromBytes("komi-kun:mokuro:$identity".encodeToByteArray()).toString()
}

/**
 * One block in `.mokuro` shape, or null when the reader would discard it.
 *
 * `lines` and `lines_coords` must end up **index-aligned**: `MokuroConverter.convertMokuroBlocks`
 * filters `lines` for blanks and maps `linesCoords` unconditionally, so a polygon without its text
 * line made it emit more geometries than lines and the reader's geometry-derived line order bailed
 * out. A line is therefore dropped when its **text** is blank, together with its polygon, and
 * `lines_coords` is emitted only when **every** kept line has usable geometry (all-or-nothing) — a
 * polygon array shorter than `lines` would misalign them, which is worse than none at all.
 */
private fun OcrTextBlock.toMokuroBlock(width: Float, height: Float): MokuroBlock? {
    if (xmax <= xmin || ymax <= ymin) return null

    val geometries = lineGeometries.orEmpty()
    val kept = lines.indices.filter { lines[it].isNotBlank() }
    if (kept.isEmpty()) return null

    val polygons = if (geometries.size == lines.size) {
        kept.mapNotNull { i -> geometries[i].takeIf { it.isUsable() }?.toPolygon(width, height) }
    } else {
        emptyList()
    }

    return MokuroBlock(
        box = listOf(xmin * width, ymin * height, xmax * width, ymax * height),
        vertical = vertical,
        lines = kept.map { lines[it] },
        linesCoords = polygons.takeIf { it.size == kept.size }.orEmpty(),
        fontSize = fontSizePx(geometries, vertical, width, height),
    )
}

private fun OcrLineGeometry.isUsable(): Boolean = xmax > xmin && ymax > ymin

/**
 * The block's glyph size in **pixels**, which `mokuro` requires on every block.
 *
 * The quantity is the same one upstream stores — a per-line text extent in pixels, the line
 * **height** for horizontal text and the line **width** for vertical text — but the **statistic is
 * not**: upstream takes the **mean** of those extents over the block's lines
 * (`utils/textblock.py`: `norm_v / len(lines)` horizontal, `norm_h / len(lines)` vertical, then
 * averaged again when blocks merge), while we take the **median** of the usable line quads'
 * extents. Ours is robust to one badly detected quad and is not claimed to reproduce upstream's
 * numbers. Clamped to `1 .. max(imgWidth, imgHeight)` so a degenerate quad can never produce a zero
 * or absurd size.
 *
 * Returns upstream's own "unknown" sentinel, **`-1`** (`textblock.py`'s default), when the block has
 * no usable per-line geometry — the case where our writer emits `lines_coords: []`. We do not invent
 * quads to fill that in (see `03-ocr.md` §4); `-1` is what a consumer expects there.
 */
private fun fontSizePx(
    geometries: List<OcrLineGeometry>,
    vertical: Boolean,
    width: Float,
    height: Float,
): Float {
    val sizes = geometries
        .filter { it.isUsable() }
        .map { geometry -> if (vertical) (geometry.xmax - geometry.xmin) * width else (geometry.ymax - geometry.ymin) * height }
    if (sizes.isEmpty()) return UNKNOWN_FONT_SIZE

    val sorted = sizes.sorted()
    val median = sorted[sorted.size / 2]
    return median.coerceIn(1f, maxOf(width, height).coerceAtLeast(1f))
}

/** `mokuro`'s own default when a block's glyph size is not known (`textblock.py`). */
private const val UNKNOWN_FONT_SIZE = -1f

/** The four corners of a line box, clockwise from the top-left, in pixel space. */
private fun OcrLineGeometry.toPolygon(width: Float, height: Float): List<List<Float>> = listOf(
    listOf(xmin * width, ymin * height),
    listOf(xmax * width, ymin * height),
    listOf(xmax * width, ymax * height),
    listOf(xmin * width, ymax * height),
)
