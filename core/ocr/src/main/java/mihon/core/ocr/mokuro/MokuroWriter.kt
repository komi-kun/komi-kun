// SPDX-License-Identifier: GPL-3.0-or-later
// KUN -->
// The write half of the `.mokuro` format: bake engine results into a sidecar the read half consumes
// unchanged. `.mokuro` stores **pixel** coordinates against the page's own size, while the engine
// works in normalized 0..1 blocks, so the writer multiplies back by the decoded size — a
// write → parse → convert round trip reproduces the blocks.
// KUN <--
package mihon.core.ocr.mokuro

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import mihon.core.ocr.OcrLineGeometry
import mihon.core.ocr.model.OcrTextBlock
import java.util.UUID

/** Builds `.mokuro` volumes from per-page OCR results, serialized the way [parseMokuro] reads them. */
object MokuroWriter {

    /**
     * The format revision this writer emits, not a shipped package: `mokuro` has no 1.x, so `0.2.0`
     * (what Chimahon writes and every 0.2.x consumer accepts) avoids labelling files with a version
     * that does not exist.
     */
    const val VERSION: String = "0.2.0"

    /**
     * `encodeDefaults` so `lines_coords` is always present; `explicitNulls = false` so provenance
     * keys are omitted, not written as null.
     */
    private val json = Json {
        encodeDefaults = true
        explicitNulls = false
    }

    /**
     * One page in `.mokuro` shape: [imgPath] is the artifact-relative file name, [imgWidth]/[imgHeight]
     * the decoded size the normalized [blocks] are relative to. Blocks the reader would drop are
     * dropped here too; a text-less page keeps its position with `"blocks": []`.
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
            // Every real mokuro page carries the producer version.
            version = VERSION,
        )
    }

    /**
     * Assembles a volume from already-converted [pages] in chapter order; [provenance]'s keys are
     * omitted from the JSON when null.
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
     * A deterministic, name-based UUID for [identity]: a re-download of the same manga/chapter must
     * reproduce the ids, or anything keying on them sees a different volume.
     */
    fun deterministicUuid(identity: String): String =
        UUID.nameUUIDFromBytes("komi-kun:mokuro:$identity".encodeToByteArray()).toString()
}

/**
 * One block in `.mokuro` shape, or null when the reader would discard it. `lines` and `lines_coords`
 * must stay index-aligned (a blank line is dropped with its polygon); `lines_coords` is emitted only
 * when every kept line has usable geometry, since a shorter array misaligns them.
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
 * The block's glyph size in pixels, which `mokuro` requires. It is a per-line text extent (line
 * height for horizontal, width for vertical), but the statistic differs from upstream: it takes the
 * **mean**, we take the **median**, which is robust to one bad quad and not claimed to reproduce
 * upstream's numbers. Clamped to `1 .. max(w, h)`. Returns upstream's `-1` "unknown" sentinel when
 * there is no usable geometry (the `lines_coords: []` case), without inventing quads to fill it in.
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
