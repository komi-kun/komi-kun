// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.android

import android.content.Context
import komikun.vpn.profile.ProfileBlobStorage
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * [ProfileBlobStorage] over `noBackupFilesDir/vpn/profiles`: profile ciphertext must never
 * participate in cloud backup or device-transfer restore, and the directory lives in the
 * no-backup area to make that structural.
 *
 * Writes are atomic (temp file in the same directory + rename), so a crash mid-write can never
 * leave a half-written blob under a profile id. Ids are validated against [PROFILE_ID_REGEX]
 * before they ever touch the filesystem (no path traversal, no exotic names).
 */
class AndroidProfileBlobStorage(
    context: Context,
) : ProfileBlobStorage {

    private val directory: File = File(context.noBackupFilesDir, PROFILES_DIR)

    companion object {
        const val PROFILES_DIR: String = "vpn/profiles"

        /** Profile ids are UUIDs in practice; the regex is the hard filesystem-level contract. */
        val PROFILE_ID_REGEX: Regex = Regex("[A-Za-z0-9_-]{1,128}")

        private const val BLOB_EXTENSION = ".bin"
    }

    private fun blobFile(id: String): File {
        if (!PROFILE_ID_REGEX.matches(id)) {
            throw IllegalArgumentException("Invalid VPN profile id")
        }
        return File(directory, id + BLOB_EXTENSION)
    }

    override fun write(
        id: String,
        bytes: ByteArray,
    ) {
        val target = blobFile(id)
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, "${target.name}.tmp-${UUID.randomUUID()}")
        try {
            temp.writeBytes(bytes)
            if (!temp.renameTo(target)) {
                throw IOException("The VPN profile blob could not be moved into place")
            }
        } catch (e: IOException) {
            runCatching { temp.delete() }
            throw e
        }
    }

    override fun read(id: String): ByteArray? {
        val file = blobFile(id)
        if (!file.isFile) return null
        return runCatching { file.readBytes() }.getOrNull()
    }

    override fun delete(id: String) {
        runCatching { blobFile(id).delete() }
    }

    override fun exists(id: String): Boolean =
        runCatching { blobFile(id).isFile }.getOrDefault(false)
}
