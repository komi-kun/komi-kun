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
 * When [chapterImageFiles] is empty — a downloaded chapter, whose pages carry no URL — the page is
 * resolved **only** by position, and an index outside the volume is null.
 */
fun resolveMokuroPage(
    mokuro: MokuroVolume,
    chapterImageFiles: List<ImageFileInfo>,
    pageIndex: Int,
): MokuroPage? {
    // KUN -->
    // A downloaded chapter has no page URLs (`ReaderPage` comes off the archive enumeration), so the
    // caller has no name to match against and passes an empty list. The `.mokuro` is written by the
    // download bake in the same page order the archive enumerates, so position is the correct
    // mapping — without this arm every downloaded chapter resolved nothing and fell back to the
    // engine for every page.
    if (chapterImageFiles.isEmpty()) return mokuro.pages.getOrNull(pageIndex)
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
