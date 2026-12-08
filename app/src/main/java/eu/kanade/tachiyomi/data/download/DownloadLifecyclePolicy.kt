// SPDX-License-Identifier: GPL-3.0-or-later
// KUN -->
// The downloader's two lifecycle decisions for a **post-processing** chapter (pages all on disk,
// only metadata/archive/OCR-bake left), kept pure to pin on the JVM. Without them a bake taking
// minutes presented as a frozen 100 % and a network drop failed it as `ERROR` with no network cause.
// KUN <--
package eu.kanade.tachiyomi.data.download

import eu.kanade.tachiyomi.data.download.model.Download

/** The lifecycle decisions for a downloading chapter; see the file header. */
object DownloadLifecyclePolicy {

    /**
     * The status a `DOWNLOADING` chapter is left in when the downloader is stopped. A post-processing
     * chapter has not failed, so it goes back to `QUEUE` (a network-drop watchdog must not `ERROR` a
     * chapter that only needs to finish); the next start reuses its temp dir and skips done pages.
     */
    fun statusWhenStopped(postProcessing: Boolean): Download.State =
        if (postProcessing) Download.State.QUEUE else Download.State.ERROR

    /**
     * Indeterminate progress: a post-processing chapter's `downloadedImages == pages.size` reads as a
     * frozen 100 %.
     */
    fun isProgressIndeterminate(postProcessing: Boolean): Boolean = postProcessing
}
