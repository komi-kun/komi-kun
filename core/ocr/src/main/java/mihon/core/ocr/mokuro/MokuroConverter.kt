// SPDX-License-Identifier: GPL-3.0-or-later
// KUN -->
// Ported from Chimahon (https://github.com/Chimahon/Chimahon, GPL-3.0-or-later),
// `chimahon/src/main/java/chimahon/ocr/MokuroConverter.kt` @ f85c063.
// Emits the unified `mihon.core.ocr.model.OcrTextBlock` (03 §3.3) instead of Chimahon's DTO.
// KUN <--
package mihon.core.ocr.mokuro

import mihon.core.ocr.OcrLineGeometry
import mihon.core.ocr.model.OcrTextBlock

/** Converts one `.mokuro` page's pixel-space blocks into normalized [OcrTextBlock]s. */
fun convertMokuroBlocks(page: MokuroPage): List<OcrTextBlock> {
    val imgWidth = page.imgWidth.toFloat()
    val imgHeight = page.imgHeight.toFloat()

    if (imgWidth <= 0f || imgHeight <= 0f) return emptyList()

    return page.blocks.mapNotNull { block ->
        toOcrTextBlock(block, imgWidth, imgHeight)
    }
}

private fun toOcrTextBlock(block: MokuroBlock, imgWidth: Float, imgHeight: Float): OcrTextBlock? {
    if (block.box.size < 4) return null

    val x1 = block.box[0]
    val y1 = block.box[1]
    val x2 = block.box[2]
    val y2 = block.box[3]

    if (x2 <= x1 || y2 <= y1) return null

    val xmin = (x1 / imgWidth).coerceIn(0f, 1f)
    val ymin = (y1 / imgHeight).coerceIn(0f, 1f)
    val xmax = (x2 / imgWidth).coerceIn(0f, 1f)
    val ymax = (y2 / imgHeight).coerceIn(0f, 1f)

    // Text and geometry are filtered **together**, index by index: a real file can carry a blank
    // line next to a degenerate quad, and filtering the two lists independently paired the surviving
    // text with the wrong polygon whenever the counts happened to coincide. Same all-or-nothing rule
    // the writer applies, so a converted block's `lines` and `lineGeometries` always agree.
    val kept = block.lines.indices.filter { block.lines[it].isNotBlank() }
    if (kept.isEmpty()) return null

    val alignedGeometries = if (block.linesCoords.size == block.lines.size) {
        kept.mapNotNull { index -> toLineGeometry(block.linesCoords[index], imgWidth, imgHeight) }
    } else {
        // No index alignment exists in the file itself; guessing which quad belongs to which line is
        // exactly the drift this guards against, so the block keeps its box and text only.
        emptyList()
    }

    return OcrTextBlock(
        xmin = xmin,
        ymin = ymin,
        xmax = xmax,
        ymax = ymax,
        lines = kept.map { block.lines[it] },
        vertical = block.vertical,
        lineGeometries = alignedGeometries.takeIf { it.size == kept.size && it.isNotEmpty() },
    )
}

private fun toLineGeometry(polygon: List<List<Float>>, imgWidth: Float, imgHeight: Float): OcrLineGeometry? {
    if (polygon.isEmpty()) return null

    var minX = Float.POSITIVE_INFINITY
    var minY = Float.POSITIVE_INFINITY
    var maxX = Float.NEGATIVE_INFINITY
    var maxY = Float.NEGATIVE_INFINITY

    for (point in polygon) {
        if (point.size >= 2) {
            val x = point[0]
            val y = point[1]
            if (x < minX) minX = x
            if (y < minY) minY = y
            if (x > maxX) maxX = x
            if (y > maxY) maxY = y
        }
    }

    if (maxX <= minX || maxY <= minY) return null

    return OcrLineGeometry(
        xmin = (minX / imgWidth).coerceIn(0f, 1f),
        ymin = (minY / imgHeight).coerceIn(0f, 1f),
        xmax = (maxX / imgWidth).coerceIn(0f, 1f),
        ymax = (maxY / imgHeight).coerceIn(0f, 1f),
    )
}
