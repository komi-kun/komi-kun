// KUN -->
package eu.kanade.tachiyomi.data.library

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import org.junit.jupiter.api.Test
import java.io.IOException

class LibraryUpdateCancellationTest {

    @Test
    fun `a CancellationException counts as cancellation only while the worker is inactive`() {
        isLibraryUpdateCancellation(CancellationException("extension timeout"), isActive = true) shouldBe false
        isLibraryUpdateCancellation(CancellationException("cancelled"), isActive = false) shouldBe true
    }

    @Test
    fun `other failures are never treated as cancellation`() {
        isLibraryUpdateCancellation(IOException("offline"), isActive = true) shouldBe false
        isLibraryUpdateCancellation(IOException("offline"), isActive = false) shouldBe false
    }
}
// KUN <--
