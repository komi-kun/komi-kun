// SPDX-License-Identifier: GPL-3.0-or-later
// KUN -->
// The device-only half of the inline-OCR bake: `InlineChapterOcr.bake` writes
// `<chapterDirName>.mokuro` into the download's temp directory, and the chapter is then either
// archived (`Downloader.archiveChapter` → `ZipWriter`, plain or AES-encrypted through `CbzCrypto`)
// or renamed into place (`saveChaptersAsCBZ = false`). None of that can be a JVM unit test:
// `ZipWriter`/`ArchiveReader` drive libarchive over a `ParcelFileDescriptor`, `CbzCrypto` wraps the
// CBZ password with an AndroidKeyStore key, and `UniFile` goes through a `ContentResolver`.
//
// This test therefore reproduces those exact steps on a device and reads the artifact back through
// the seams the reader itself uses — `UniFile.archiveReader(context)` (the page loader) and
// `ArchiveChapterAccess` (the `.mokuro` lookup) — so a bake whose sidecar never reaches the artifact,
// or reaches it unreadable, fails here instead of on a user's chapter.
//
// Not covered here: the OCR engine, the bake's own decisions (page count, permit pool, provenance)
// and the reader overlay UI; those are the JVM tests next to their classes.
// KUN <--
package eu.kanade.tachiyomi.ui.reader.ocr.impl

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.Downloader
import mihon.app.di.appGraph
import mihon.core.archive.CbzCrypto
import mihon.core.archive.ZipWriter
import mihon.core.archive.archiveReader
import mihon.core.ocr.OcrLineGeometry
import mihon.core.ocr.model.OcrTextBlock
import mihon.core.ocr.mokuro.MokuroWriter
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.util.system.ImageUtil
import java.io.File

@RunWith(AndroidJUnit4::class)
class OcrBakeArchiveTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private lateinit var workDir: File

    /** The chapter directory name the downloader would use; the bake names the sidecar after it. */
    private val chapterName = "Solo Leveling Ch. 1"

    private val mokuroName = "$chapterName${MOKURO_EXTENSION}"

    private val pageNames = listOf("0001.jpg", "0002.jpg", "0003.jpg")

    /** A real volume from the writer the bake uses — never a hand-typed string. */
    private val mokuroJson = MokuroWriter.encode(
        MokuroWriter.volume(
            title = "Solo Leveling",
            volume = "Ch. 1",
            titleUuid = MokuroWriter.deterministicUuid("title:test"),
            volumeUuid = MokuroWriter.deterministicUuid("volume:test"),
            pages = listOf(
                MokuroWriter.page(pageNames[0], 1000, 2000, listOf(BLOCK)),
                MokuroWriter.page(pageNames[1], 1200, 1800, emptyList()),
                MokuroWriter.page(pageNames[2], 1000, 2000, emptyList()),
            ),
        ),
    )

    private val comicInfo = """
        <?xml version="1.0" encoding="utf-8"?>
        <ComicInfo>
            <Title>$chapterName</Title>
        </ComicInfo>
    """.trimIndent()

    @Before
    fun setUp() {
        workDir = File(context.cacheDir, "ocr-bake-archive-test").apply {
            deleteRecursively()
            mkdirs()
        }
    }

    @After
    fun tearDown() {
        workDir.deleteRecursively()
    }

    /**
     * `Downloader.archiveChapter` with `encrypt = false`: every temp-directory file becomes an entry,
     * the baked `.mokuro` included, and the reader reads it back byte for byte.
     */
    @Test
    fun plainCbzRoundTripKeepsTheBakedMokuro() {
        val cbz = File(workDir, "$chapterName.cbz")
        writeChapter(cbz, encrypt = false)

        cbz.uniFile().archiveReader(context).use { reader ->
            assertFalse("a plain CBZ must not report itself encrypted", reader.encrypted)
            assertNull("a plain CBZ has no password verdict", reader.wrongPassword)

            val names = reader.useEntries { entries ->
                entries.filter { it.isFile }.map { it.name }.toList()
            }
            assertEquals(
                "the archive must hold the three pages, the baked .mokuro and ComicInfo.xml",
                (pageNames + mokuroName + "ComicInfo.xml").sorted(),
                names.sorted(),
            )

            val baked = reader.getInputStream(mokuroName)?.use { it.readBytes() }
            assertArrayEquals(
                "the .mokuro must survive the archive byte for byte",
                mokuroJson.encodeToByteArray(),
                baked,
            )
        }
    }

    /**
     * The same with the CBZ password configured the way the Settings screen configures it
     * (`SecurityPreferences.cbzPassword` ← `CbzCrypto.encryptCbz`), which is what
     * `Downloader.archiveChapter` reads back for `ZipWriter(encrypt = true)`.
     */
    @Test
    fun encryptedCbzRoundTripKeepsTheBakedMokuro() {
        withCbzPassword(CORRECT_PASSWORD) {
            val cbz = File(workDir, "$chapterName-encrypted.cbz")
            writeChapter(cbz, encrypt = true)

            cbz.uniFile().archiveReader(context).use { reader ->
                assertTrue("the encrypted archive must report itself encrypted", reader.encrypted)
                assertEquals(
                    "the configured CBZ password must not be reported as wrong",
                    false,
                    reader.wrongPassword,
                )
                assertArrayEquals(
                    "the .mokuro must survive the encrypted archive byte for byte",
                    mokuroJson.encodeToByteArray(),
                    reader.getInputStream(mokuroName)?.use { it.readBytes() },
                )
            }
        }
    }

    /**
     * Without the passphrase the reader must **refuse** the archive: the page loader turns
     * `wrongPassword` into an error, so a wrong password that looked like success would serve the
     * decryption garbage of the sidecar as if it were JSON.
     */
    @Test
    fun encryptedCbzReportsAWrongPassphrase() {
        withCbzPassword(CORRECT_PASSWORD) {
            val cbz = File(workDir, "$chapterName-encrypted.cbz")
            writeChapter(cbz, encrypt = true)

            context.appGraph.securityPreferences.cbzPassword.set(CbzCrypto.encryptCbz("not the password"))

            cbz.uniFile().archiveReader(context).use { reader ->
                assertTrue("the encrypted archive must report itself encrypted", reader.encrypted)
                assertEquals("a wrong CBZ password must be reported", true, reader.wrongPassword)
            }
        }
    }

    /** `ReaderOcrBlockLoader` finds the baked volume through exactly this seam. */
    @Test
    fun chapterArchiveAccessReadsTheBakedMokuro() {
        val access = ArchiveChapterAccess(context)

        val plain = File(workDir, "plain.cbz")
        writeChapter(plain, encrypt = false)
        val plainFile = plain.uniFile()
        assertEquals(
            "the reader seam must list the baked .mokuro entry",
            (pageNames + mokuroName + "ComicInfo.xml").sorted(),
            access.entryNames(plainFile).sorted(),
        )
        assertEquals(
            "the reader seam must return the baked volume's JSON",
            mokuroJson,
            access.readEntryText(plainFile, mokuroName),
        )
    }

    /** The encrypted artifact is read by the same seam, through one passphrase-configured open. */
    @Test
    fun chapterArchiveAccessReadsTheBakedMokuroOfAnEncryptedCbz() {
        withCbzPassword(CORRECT_PASSWORD) {
            val cbz = File(workDir, "$chapterName-encrypted.cbz")
            writeChapter(cbz, encrypt = true)
            val encryptedFile = cbz.uniFile()

            val access = ArchiveChapterAccess(context)
            assertTrue(
                "the reader seam must list the baked .mokuro of an encrypted CBZ",
                access.entryNames(encryptedFile).contains(mokuroName),
            )
            assertEquals(
                "the reader seam must decrypt and return the baked volume's JSON",
                mokuroJson,
                access.readEntryText(encryptedFile, mokuroName),
            )
        }
    }

    /**
     * `ArchivePageLoader` keeps an entry only when `ImageUtil.isImage(name) { … }` says so, so the
     * baked volume must never become a page — neither by its extension nor by its content.
     */
    @Test
    fun theBakedVolumeIsNotAPageEntry() {
        val cbz = File(workDir, "$chapterName.cbz")
        writeChapter(cbz, encrypt = false)

        assertFalse("a .mokuro name must not pass the name check", ImageUtil.isImage(mokuroName))
        assertTrue("a page name must still pass", ImageUtil.isImage(pageNames[0]))

        cbz.uniFile().archiveReader(context).use { reader ->
            assertFalse(
                "a .mokuro must not pass the page loader's extension-or-decode check",
                ImageUtil.isImage(mokuroName) { reader.getInputStream(mokuroName)!! },
            )
            assertTrue(
                "a page must pass the page loader's extension-or-decode check",
                ImageUtil.isImage(pageNames[0]) { reader.getInputStream(pageNames[0])!! },
            )
        }
    }

    /**
     * `saveChaptersAsCBZ = false`: `Downloader` renames the temp directory into place and the baked
     * volume comes along; the reader then lists it as a file **inside** the chapter directory.
     */
    @Test
    fun folderModeKeepsTheBakedMokuroAfterTheRename() {
        val tmpDir = File(workDir, chapterName + Downloader.TMP_DIR_SUFFIX).apply { mkdirs() }
        pageNames.forEach { name -> File(tmpDir, name).writeBytes(JPEG_BYTES) }
        File(tmpDir, mokuroName).writeText(mokuroJson)

        val renamed = tmpDir.uniFile().renameTo(chapterName)
        assertTrue("the temp directory must rename into place", renamed)

        val chapterDir = File(workDir, chapterName)
        assertTrue("the renamed directory must be the chapter directory", chapterDir.isDirectory)
        assertEquals(
            "the renamed directory must hold the pages and the baked .mokuro",
            (pageNames + mokuroName).sorted(),
            chapterDir.listFiles()!!.map { it.name }.sorted(),
        )

        val chapterUniFile = chapterDir.uniFile()
        assertTrue("the reader must see a directory artifact", chapterUniFile.isDirectory)
        val baked = chapterUniFile.findFile(mokuroName)
        assertTrue("the baked .mokuro must be a file inside the chapter directory", baked?.isFile == true)
        assertEquals(
            "the baked volume must be readable as text from the chapter directory",
            mokuroJson,
            baked!!.openInputStream().use { it.readBytes().decodeToString() },
        )
    }

    /** A `UniFile` over a real file, the way `DownloadManager` hands chapter files around. */
    private fun File.uniFile(): UniFile = requireNotNull(UniFile.fromFile(this)) { "cannot open $this" }

    /** Mirrors `Downloader.archiveChapter`'s write loop over the download's temp directory. */
    private fun writeChapter(cbzFile: File, encrypt: Boolean) {
        val zip = cbzFile.uniFile()
        ZipWriter(context, zip, encrypt = encrypt).use { writer ->
            pageNames.forEach { name -> writer.write(JPEG_BYTES, name) }
            writer.write(mokuroJson.encodeToByteArray(), mokuroName)
            writer.write(comicInfo.encodeToByteArray(), "ComicInfo.xml")
        }
    }

    /**
     * Runs [block] with [password] configured as the CBZ password, the way
     * `SettingsSecurityScreen` stores it, and restores the previous value afterwards.
     */
    private fun withCbzPassword(password: String, block: () -> Unit) {
        val securityPreferences = context.appGraph.securityPreferences
        val previous = securityPreferences.cbzPassword.get()
        securityPreferences.cbzPassword.set(CbzCrypto.encryptCbz(password))
        try {
            block()
        } finally {
            securityPreferences.cbzPassword.set(previous)
        }
    }

    private companion object {
        const val MOKURO_EXTENSION = ".mokuro"
        const val CORRECT_PASSWORD = "correct horse battery staple"

        /** JPEG SOI + EOI: enough for a name check, which is all the page filter uses here. */
        val JPEG_BYTES = byteArrayOf(
            0xFF.toByte(),
            0xD8.toByte(),
            0xFF.toByte(),
            0xD9.toByte(),
        )

        val BLOCK = OcrTextBlock(
            xmin = 0.1f,
            ymin = 0.2f,
            xmax = 0.3f,
            ymax = 0.4f,
            lines = listOf("あい"),
            vertical = true,
            lineGeometries = listOf(OcrLineGeometry(xmin = 0.1f, ymin = 0.2f, xmax = 0.2f, ymax = 0.4f)),
            language = "ja",
        )
    }
}
