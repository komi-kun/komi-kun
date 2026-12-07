// SPDX-License-Identifier: GPL-3.0-or-later
// KUN -->
// The two decisions the downloader's lifecycle makes about a chapter that is **post-processing**:
// its pages are all on disk, and what remains is the metadata, the archive step and the inline OCR
// bake. Both are pure so they can be pinned on the JVM — `Downloader` and `DownloadNotifier` are
// `Context`-bound and have no test harness here.
//
// Why it matters: the bake can take minutes per chapter (`parallelOcrLimit` defaults to 1), and
// before this the chapter kept presenting as a determinate 100 % transfer, and a network drop during
// that window failed it as `ERROR` with a "no network" reason it does not have.
// KUN <--
package eu.kanade.tachiyomi.data.download

import eu.kanade.tachiyomi.data.download.model.Download

/** The lifecycle decisions for a downloading chapter; see the file header. */
object DownloadLifecyclePolicy {

    /**
     * The status a `DOWNLOADING` chapter is left in when the downloader is stopped.
     *
     * A post-processing chapter has **not failed**: its pages are on disk and it is only waiting on
     * work that the stop interrupted. Marking it `ERROR` reported a network problem it does not have
     * (the network watchdog stops the downloader when the connection drops) and threw away a chapter
     * that only needed to finish. `QUEUE` puts it back for the next start, which reuses the temp
     * directory and skips the pages already downloaded.
     */
    fun statusWhenStopped(postProcessing: Boolean): Download.State =
        if (postProcessing) Download.State.QUEUE else Download.State.ERROR

    /**
     * Whether the ongoing notification must show **indeterminate** progress. A post-processing
     * chapter has `downloadedImages == pages.size`, which renders as a frozen determinate 100 % for
     * the whole OCR tail; the indeterminate form says "still working" without needing a new string.
     */
    fun isProgressIndeterminate(postProcessing: Boolean): Boolean = postProcessing
}
