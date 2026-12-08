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
 * Matches a chapter page to its `.mokuro` page: by `img_path` suffix, then basename, then position.
 * [allowPositionalFallback] lets an **empty** [chapterImageFiles] mean "the pages have no names" (a
 * downloaded artifact enumerated from its own archive); it defaults to `false` because an empty list
 * can also mean the page list is not loaded, where a positional match would overlay a foreign
 * sidecar. An index outside the volume is null either way.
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
    // URLs, so nothing can be matched by name and the bake wrote the volume in that order.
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
