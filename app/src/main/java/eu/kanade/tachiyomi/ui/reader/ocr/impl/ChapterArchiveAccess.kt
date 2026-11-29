// SPDX-License-Identifier: GPL-3.0-or-later
// KUN -->
// Reads a chapter artifact's entries, so `.mokuro` discovery can look **inside** a downloaded CBZ
// (the bake writes `<chapterDirName>.mokuro` into the archive) instead of only beside it.
//
// Kept behind an interface so `ReaderOcrBlockLoader` needs no `Context` and its discovery order is
// testable without an archive: the real implementation is `ArchiveReader` — the libarchive-backed
// reader the reader itself uses, which also handles the encrypted CBZs `CbzCrypto` produces.
// KUN <--
package eu.kanade.tachiyomi.ui.reader.ocr.impl

import android.content.Context
import com.hippo.unifile.UniFile
import logcat.LogPriority
import mihon.core.archive.archiveReader
import tachiyomi.core.common.util.system.logcat

/** The entry names a chapter artifact holds, and read access to one of them. */
interface ChapterArchiveAccess {
    /** Every file entry name of [chapterFile], or empty when it cannot be opened as an archive. */
    fun entryNames(chapterFile: UniFile): List<String>

    /** The text of [entryName] inside [chapterFile], or null when it cannot be read. */
    fun readEntryText(chapterFile: UniFile, entryName: String): String?
}

/** [ChapterArchiveAccess] over the libarchive-backed reader the reader pages also come from. */
class ArchiveChapterAccess(
    private val context: Context,
) : ChapterArchiveAccess {

    override fun entryNames(chapterFile: UniFile): List<String> = runCatching {
        chapterFile.archiveReader(context).use { reader ->
            reader.useEntries { entries -> entries.filter { it.isFile }.map { it.name }.toList() }
        }
    }.getOrElse { e ->
        // Logged rather than answered with empty: a chapter that cannot be opened must not look like
        // "holds no `.mokuro`" with the cause invisible.
        logcat(LogPriority.WARN, e) { "ReaderOcr: cannot list the entries of ${chapterFile.name}" }
        emptyList()
    }

    override fun readEntryText(chapterFile: UniFile, entryName: String): String? = runCatching {
        chapterFile.archiveReader(context).use { reader ->
            reader.getInputStream(entryName)?.use { it.readBytes().decodeToString() }
        }
    }.getOrElse { e ->
        logcat(LogPriority.WARN, e) { "ReaderOcr: cannot read $entryName from ${chapterFile.name}" }
        null
    }
}
