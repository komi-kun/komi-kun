// SPDX-License-Identifier: GPL-3.0-or-later
// KUN -->
// Runtime `.mokuro` path (fix B1): turn a chapter's `.mokuro` sidecar into the reader's OCR blocks.
//
// The file discovery (sibling file / downloaded chapter dir / CBZ sidecar) happens app-side over
// `UniFile`; this object keeps the pure, unit-testable half: sidecar-name selection and the
// parse → resolve → convert composition over the existing `mihon.core.ocr.mokuro` primitives.
// KUN <--
package mihon.core.ocr.cache

import mihon.core.ocr.model.OcrTextBlock
import mihon.core.ocr.mokuro.ImageFileInfo
import mihon.core.ocr.mokuro.Mokuro
import mihon.core.ocr.mokuro.MokuroProvenance
import mihon.core.ocr.mokuro.matchesProvenance

/**
 * Reads `.mokuro` sidecars into viewer blocks. See the module `mihon.core.ocr.mokuro` parser for
 * the JSON shape; this only glues [Mokuro] together with the cache's page selection.
 */
object MokuroChapterLoader {

    /** The `.mokuro` sidecar extension (case-insensitive match). */
    const val MOKURO_EXTENSION: String = ".mokuro"

    /**
     * Parses [content], resolves it against [imageFiles] and returns the blocks of [pageIndex], or
     * null when the JSON is malformed or the page cannot be resolved.
     *
     * A page the volume holds with `"blocks": []` answers an **empty list, not null** (the sidecar is
     * authoritative for it; null is reserved for "no data for this page"). [expectedProvenance] is
     * the current pipeline: a volume declaring a different generation/signature is refused so the
     * caller falls through for fresh results, while a volume declaring nothing (every foreign
     * `.mokuro`) is accepted.
     */
    fun blocksForPage(
        content: String,
        imageFiles: List<ImageFileInfo>,
        pageIndex: Int,
        // KUN -->
        allowPositionalFallback: Boolean = false,
        expectedProvenance: MokuroProvenance? = null,
        // KUN <--
    ): List<OcrTextBlock>? {
        val volume = Mokuro.parseMokuro(content) ?: return null
        // KUN -->
        if (expectedProvenance != null && !volume.matchesProvenance(expectedProvenance)) return null
        val page = Mokuro.resolveMokuroPage(volume, imageFiles, pageIndex, allowPositionalFallback) ?: return null
        // KUN <--
        return Mokuro.convertMokuroBlocks(page)
    }

    // KUN -->

    /**
     * Where a chapter's `.mokuro` lives: its name, whether it is inside the artifact, and whether its
     * name ties it to this chapter ([matchedOwnership]). The false case is the wildcard sibling arm,
     * which may be another volume in a local folder — a caller must not map it by position.
     */
    data class SidecarLocation(
        val name: String,
        val insideChapter: Boolean,
        val matchedOwnership: Boolean,
    )

    /**
     * Picks the `.mokuro` a chapter should be read from, preferring one **inside** the artifact:
     * exact chapter name → archive stem → any `.mokuro` (sorted), each arm resolved inside first,
     * beside second. Resolving arm by arm keeps an unrelated `foo.mokuro` inside the chapter from
     * outranking a correctly named sibling. This is the **only** sidecar selector.
     */
    fun selectSidecarLocation(
        chapterName: String,
        insideNames: Collection<String>,
        siblingNames: Collection<String>,
    ): SidecarLocation? {
        val stem = chapterName.substringBeforeLast('.', missingDelimiterValue = chapterName)
        val wantedNames = listOfNotNull(
            "$chapterName$MOKURO_EXTENSION",
            "$stem$MOKURO_EXTENSION".takeIf { stem.isNotEmpty() && !stem.equals(chapterName, ignoreCase = true) },
        )

        wantedNames.forEach { wanted ->
            insideNames.named(wanted)?.let {
                return SidecarLocation(it, insideChapter = true, matchedOwnership = true)
            }
            siblingNames.named(wanted)?.let {
                return SidecarLocation(it, insideChapter = false, matchedOwnership = true)
            }
        }

        insideNames.mokuroNames().minOrNull()?.let {
            return SidecarLocation(it, insideChapter = true, matchedOwnership = true)
        }
        siblingNames.mokuroNames().minOrNull()?.let {
            // The one arm without ownership: an arbitrary sibling may be another volume's.
            return SidecarLocation(it, insideChapter = false, matchedOwnership = false)
        }
        return null
    }

    private fun Collection<String>.named(wanted: String): String? =
        firstOrNull { it.equals(wanted, ignoreCase = true) }

    private fun Collection<String>.mokuroNames(): List<String> =
        filter { it.endsWith(MOKURO_EXTENSION, ignoreCase = true) }
    // KUN <--
}
