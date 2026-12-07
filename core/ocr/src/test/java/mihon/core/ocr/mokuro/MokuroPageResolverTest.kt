// SPDX-License-Identifier: GPL-3.0-or-later
// KUN -->
// Page → `.mokuro` mapping. The empty-name arm is the one a **downloaded** chapter uses: its pages
// come off the archive enumeration and carry no URL, so nothing can be matched by name and the
// volume must be walked positionally — without it every downloaded page resolved null and the
// overlay fell back to the engine for every page. It fires only when the caller *says* the absence
// of names is intrinsic (`allowPositionalFallback`); an empty list for any other reason maps nothing.
// KUN <--
package mihon.core.ocr.mokuro

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class MokuroPageResolverTest {

    private val volume = MokuroVolume(
        version = "1.0",
        title = "T",
        titleUuid = "t",
        volume = "1",
        volumeUuid = "v",
        pages = listOf(
            MokuroPage("T/1/001.jpg", 1000, 2000, emptyList()),
            MokuroPage("T/1/002.jpg", 1000, 2000, emptyList()),
            MokuroPage("T/1/003.jpg", 1000, 2000, emptyList()),
        ),
    )

    @Test
    fun `an empty image list resolves positionally only when the caller allows it`() {
        // What a downloaded chapter passes: a page index is the position inside the archive, and the
        // bake wrote the volume in that same order.
        resolveMokuroPage(volume, emptyList(), 0, allowPositionalFallback = true)?.imgPath shouldBe "T/1/001.jpg"
        resolveMokuroPage(volume, emptyList(), 2, allowPositionalFallback = true)?.imgPath shouldBe "T/1/003.jpg"
    }

    @Test
    fun `an empty image list without the flag resolves nothing`() {
        // An empty list also means "the page list has not loaded, or its URLs are blank": mapping
        // positionally there would overlay a foreign or other-edition sidecar on every page.
        resolveMokuroPage(volume, emptyList(), 0).shouldBeNull()
        resolveMokuroPage(volume, emptyList(), 2).shouldBeNull()
    }

    @Test
    fun `an allowed empty image list still answers null past the end of the volume`() {
        resolveMokuroPage(volume, emptyList(), 3, allowPositionalFallback = true).shouldBeNull()
        resolveMokuroPage(volume, emptyList(), -1, allowPositionalFallback = true).shouldBeNull()
    }

    @Test
    fun `a named image list still matches by name before falling back to position`() {
        val files = listOf(ImageFileInfo(name = "001.jpg", relativePath = "001.jpg", basename = "001"))

        // The names win over the position: page 0 holds the *last* volume page here.
        val shuffled = volume.copy(pages = volume.pages.reversed())
        resolveMokuroPage(shuffled, files, 0)?.imgPath shouldBe "T/1/001.jpg"

        // Unknown names fall back to the page's position in the volume, as before.
        val unknown = listOf(
            ImageFileInfo(name = "zzz.jpg", relativePath = "zzz.jpg", basename = "zzz"),
            ImageFileInfo(name = "yyy.jpg", relativePath = "yyy.jpg", basename = "yyy"),
        )
        resolveMokuroPage(volume, unknown, 1)?.imgPath shouldBe "T/1/002.jpg"
    }

    @Test
    fun `a named image list answers null for an index it does not hold`() {
        val files = listOf(ImageFileInfo(name = "001.jpg", relativePath = "001.jpg", basename = "001"))

        resolveMokuroPage(volume, files, 1).shouldBeNull()
    }
}
