// SPDX-License-Identifier: GPL-3.0-or-later
// KUN -->
// Ported from Chimahon (https://github.com/Chimahon/Chimahon, GPL-3.0-or-later),
// `chimahon/src/main/java/chimahon/ocr/MokuroPageResolver.kt` @ f85c063.
// KUN <--
package mihon.core.ocr.mokuro

data class ImageFileInfo(
    val name: String,
    val relativePath: String,
    val basename: String,
)

/**
 * Matches a chapter page to its `.mokuro` page: first by `img_path` suffix, then by basename, and
 * finally by position. Returns null when there is no chapter image at [pageIndex].
 *
 * [allowPositionalFallback] is what makes an **empty** [chapterImageFiles] mean "there is no name to
 * match with, because the chapter is a downloaded artifact whose pages come from its own archive
 * enumeration" — the only case where position is a sound mapping. It defaults to `false` on purpose:
 * an empty list can also mean "the page list has not loaded, or its URLs are blank", and mapping
 * positionally there would overlay a foreign or other-edition sidecar on every page. An index outside
 * the volume is null either way.
 */
fun resolveMokuroPage(
    mokuro: MokuroVolume,
    chapterImageFiles: List<ImageFileInfo>,
    pageIndex: Int,
    // KUN -->
    allowPositionalFallback: Boolean = false,
    // KUN <--
): MokuroPage? {
    // KUN -->
    // Only when the caller states the absence of names is intrinsic: a downloaded chapter has no page
    // URLs (`ReaderPage` comes off the archive enumeration), so there is nothing to match by and the
    // bake wrote the volume in that same order. Without this arm every downloaded chapter resolved
    // nothing and fell back to the engine for every page.
    if (chapterImageFiles.isEmpty()) {
        return if (allowPositionalFallback) mokuro.pages.getOrNull(pageIndex) else null
    }
    // KUN <--
    if (pageIndex !in chapterImageFiles.indices) return null
    val imageFile = chapterImageFiles[pageIndex]

    mokuro.pages.forEach { mokuroPage ->
        val mokuroPath = mokuroPage.imgPath
        val mokuroBasename = mokuroPath.substringAfterLast('/').substringBeforeLast('.')

        if (mokuroPath.endsWith(imageFile.name, ignoreCase = true)) {
            return mokuroPage
        }

        if (mokuroBasename.equals(imageFile.basename, ignoreCase = true)) {
            return mokuroPage
        }
    }

    if (pageIndex < mokuro.pages.size) {
        return mokuro.pages[pageIndex]
    }

    return null
}
