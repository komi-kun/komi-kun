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
     * Parses [content], resolves it against the chapter's [imageFiles] and returns the blocks of
     * [pageIndex], or null when the JSON is malformed or the page cannot be resolved at all.
     *
     * A page the volume **holds** with no blocks (a silent page the bake recorded as `"blocks": []`)
     * answers an **empty list, not null**: the sidecar is authoritative for that page, and returning
     * null made the reader re-run the engine for it on every chapter open — the cost the bake exists
     * to remove. Null stays reserved for "this volume says nothing about this page".
     *
     * [allowPositionalFallback] is passed straight to [Mokuro.resolveMokuroPage]: `true` only for a
     * downloaded artifact, whose pages carry no URL at all, so position is the only mapping.
     *
     * [expectedProvenance] is the pipeline that is current **now**. A volume that declares a
     * different generation or signature was produced by an engine/model the app no longer runs, so it
     * is refused here (answered as if there were no sidecar) and the caller falls through to the
     * cache or the engine for fresh results. A volume that declares nothing — every foreign
     * `.mokuro`, and our own files from before the keys existed — is accepted.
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
     * Where a chapter's `.mokuro` lives: its name, whether it is *inside* the chapter artifact (a CBZ
     * entry, or a file in the chapter directory) rather than beside it, and whether its **name** ties
     * it to this chapter ([matchedOwnership]).
     *
     * [matchedOwnership] is false only for the "any `.mokuro`" arm on a *sibling*: such a file may
     * belong to a different chapter of the same folder — the normal shape of a local manga folder
     * (`Vol 1.cbz` + `Vol 1.mokuro` beside `Vol 2.cbz`) — so a caller must not map it onto this
     * chapter's pages by position. A file **inside** the artifact is always this chapter's.
     */
    data class SidecarLocation(
        val name: String,
        val insideChapter: Boolean,
        val matchedOwnership: Boolean,
    )

    /**
     * Picks the `.mokuro` a chapter should be read from, preferring one **inside** the artifact.
     *
     * [insideNames] are the names the artifact itself holds (a CBZ's entries, or the files of a
     * chapter directory) and [siblingNames] the names beside it. A bake writes `<stem>.mokuro` into
     * the chapter, which matches by stem for a CBZ (`Chapter 1.cbz` → `Chapter 1.mokuro`) or exactly
     * for a directory, so the embedded copy wins over a stale sibling the user dropped next to it.
     *
     * The priority is **exact chapter name → archive stem → any `.mokuro`** (the last arm sorted, so a
     * directory holding a single sidecar resolves deterministically), and each arm is resolved inside
     * the artifact first and beside it second. Resolving arm by arm is what keeps an unrelated
     * `foo.mokuro` inside the chapter from outranking a correctly named `Chapter 1.mokuro` sibling.
     *
     * This is the **only** sidecar selector: it used to sit beside a single-set `selectSidecar` that
     * re-implemented the same three arms, and the two disagreed about that priority.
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
            // The one arm without ownership: an arbitrary `.mokuro` beside the chapter, which may be
            // another volume's.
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
