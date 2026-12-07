// SPDX-License-Identifier: GPL-3.0-or-later
// KUN -->
// The downloader's decisions for a chapter that is **post-processing** (every page on disk, only
// ComicInfo, the archive and the OCR bake left). Both are what `Downloader.stopLocked` and
// `DownloadNotifier.onProgressChange` consult; they are pure so the JVM can pin them, since both
// Android classes are `Context`-bound.
// KUN <--
package eu.kanade.tachiyomi.data.download

import eu.kanade.tachiyomi.data.download.model.Download
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class DownloadLifecyclePolicyTest {

    @Test
    fun `a stopped chapter that is only post-processing goes back to the queue`() {
        // It has not failed: its pages are on disk and the stop interrupted the tail. ERROR would
        // report a network problem it does not have (the watchdog stops the downloader when the
        // connection drops) and throw the chapter away; QUEUE has the next start finish it.
        DownloadLifecyclePolicy.statusWhenStopped(postProcessing = true) shouldBe Download.State.QUEUE
        // Everything else keeps the old behaviour: a chapter stopped mid-transfer is an error.
        DownloadLifecyclePolicy.statusWhenStopped(postProcessing = false) shouldBe Download.State.ERROR
    }

    @Test
    fun `the notification is indeterminate while post-processing`() {
        // `downloadedImages == pages.size` renders as a frozen determinate 100 % for the whole bake.
        DownloadLifecyclePolicy.isProgressIndeterminate(postProcessing = true) shouldBe true
        DownloadLifecyclePolicy.isProgressIndeterminate(postProcessing = false) shouldBe false
    }

    @Test
    fun `the flag starts clear on a new download`() {
        // A stale `true` would leave the notification indeterminate and send every stopped chapter
        // back to the queue.
        Download(
            source = io.mockk.mockk(relaxed = true),
            manga = io.mockk.mockk(relaxed = true),
            chapter = io.mockk.mockk(relaxed = true),
        ).postProcessing shouldBe false
    }
}
