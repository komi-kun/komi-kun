// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.profile

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Encrypts a profile blob at rest. Implementations live outside this pure module (AndroidKeyStore). */
interface ProfileCipher {
    /** @throws ProfileCipherException when encryption fails. */
    fun encrypt(plaintext: ByteArray): ByteArray

    /** @throws ProfileCipherException when decryption fails (wrong key, corrupted payload). */
    fun decrypt(payload: ByteArray): ByteArray
}

class ProfileCipherException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/** Stores profile blobs by id. The pure tests use an in-memory map; production uses app storage. */
interface ProfileBlobStorage {
    fun write(id: String, bytes: ByteArray)

    /** Null when the blob does not exist. */
    fun read(id: String): ByteArray?

    fun delete(id: String)

    fun exists(id: String): Boolean
}

@Serializable
data class VpnProfileMetadata(
    val id: String,
    val name: String,
    val createdAtEpochMs: Long,
    val warnings: List<String> = emptyList(),
)

data class ProfileImportResult(
    val profile: VpnProfileMetadata,
    val warnings: List<String>,
)

/**
 * Profile repository: metadata (JSON in [komikun.vpn.prefs.VpnPreferences.profilesMetadata]) plus
 * encrypted blobs in [ProfileBlobStorage]. Importing never activates or connects a profile.
 *
 * Pure: no Android classes; cipher/storage/clock are injected so every path is unit-testable.
 */
class VpnProfileRepository(
    private val prefs: komikun.vpn.prefs.VpnPreferences,
    private val cipher: ProfileCipher,
    private val storage: ProfileBlobStorage,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {

    private val json = Json { ignoreUnknownKeys = true }

    // Serializes every metadata read-modify-write (import/rename/delete/setActive) and the metadata
    // reads so concurrent callers cannot lose each other's updates or leave an orphan blob. All
    // public methods stay synchronous; the lock is reentrant so helpers can call each other.
    private val mutationLock = Any()

    companion object {
        /** Hard cap on an imported config's size, measured in UTF-8 bytes (256 KiB). */
        const val MAX_IMPORT_BYTES = 256 * 1024
    }

    /** Profiles in creation/insertion order. Corrupt metadata JSON yields an empty list (never crashes). */
    fun list(): List<VpnProfileMetadata> = synchronized(mutationLock) { readProfilesLocked() }

    private fun readProfilesLocked(): List<VpnProfileMetadata> {
        val raw = prefs.profilesMetadata.get()
        if (raw.isBlank()) return emptyList()
        return try {
            json.decodeFromString<List<VpnProfileMetadata>>(raw)
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Sanitize/parse [rawText] first (errors surface, nothing is stored), then encrypt the
     * canonical config and persist it under a fresh UUID. Does NOT activate or auto-connect.
     */
    fun importConfig(
        rawText: String,
        displayName: String? = null,
    ): ProfileImportResult {
        // Cap before anything else: a giant (or hostile) paste must not reach the parser or
        // memory. Measured in UTF-8 bytes, not characters — multi-byte text counts by bytes.
        // The message carries no content or size details (no secrets, no oracle).
        if (rawText.toByteArray(Charsets.UTF_8).size > MAX_IMPORT_BYTES) {
            throw komikun.vpn.model.VpnProfileException(
                komikun.vpn.model.VpnFailure.INVALID_CONFIG,
                "Config is too large (max 256 KiB)",
            )
        }

        // Sanitize first: a VpnConfigException here means nothing was written anywhere.
        val sanitized = komikun.vpn.config.ConfigProcessor.sanitizeAndParse(rawText)

        return synchronized(mutationLock) {
            val existing = readProfilesLocked()
            val id = java.util.UUID.randomUUID().toString()
            val name = sanitizeName(displayName).take(komikun.vpn.prefs.VpnPreferences.PROFILE_NAME_MAX_LENGTH)
                .takeIf { it.isNotBlank() }
                ?: "Profile ${existing.size + 1}"

            val metadata = VpnProfileMetadata(
                id = id,
                name = name,
                createdAtEpochMs = clock(),
                warnings = sanitized.warnings.toList(),
            )

            val ciphertext = try {
                cipher.encrypt(sanitized.canonicalConfig.toByteArray(Charsets.UTF_8))
            } catch (e: Exception) {
                throw komikun.vpn.model.VpnProfileException(
                    komikun.vpn.model.VpnFailure.PROFILE_STORAGE_ERROR,
                    "Profile could not be encrypted; nothing was stored",
                    e,
                )
            }

            try {
                storage.write(id, ciphertext)
            } catch (e: Exception) {
                // Roll back a partial write so no orphan ciphertext remains.
                runCatching { storage.delete(id) }
                throw komikun.vpn.model.VpnProfileException(
                    komikun.vpn.model.VpnFailure.PROFILE_STORAGE_ERROR,
                    "Profile blob could not be stored; nothing was stored",
                    e,
                )
            }

            try {
                persist(existing + metadata)
            } catch (e: Exception) {
                // Rollback the blob so no orphan ciphertext remains.
                runCatching { storage.delete(id) }
                throw komikun.vpn.model.VpnProfileException(
                    komikun.vpn.model.VpnFailure.PROFILE_STORAGE_ERROR,
                    "Profile metadata could not be persisted; the blob was rolled back",
                    e,
                )
            }

            ProfileImportResult(profile = metadata, warnings = sanitized.warnings.toList())
        }
    }

    /** Updates the display name. Returns false when [id] is unknown; invalid names throw. */
    fun rename(id: String, name: String): Boolean {
        val clean = sanitizeName(name)
        if (clean.isBlank() || clean.length > komikun.vpn.prefs.VpnPreferences.PROFILE_NAME_MAX_LENGTH) {
            throw komikun.vpn.model.VpnProfileException(
                komikun.vpn.model.VpnFailure.INVALID_PROFILE_NAME,
                "Profile name must not be blank and must be at most " +
                    "${komikun.vpn.prefs.VpnPreferences.PROFILE_NAME_MAX_LENGTH} characters",
            )
        }
        return synchronized(mutationLock) {
            val existing = readProfilesLocked()
            val index = existing.indexOfFirst { it.id == id }
            if (index < 0) return@synchronized false
            persist(existing.toMutableList().also { it[index] = existing[index].copy(name = clean) })
            true
        }
    }

    /** Removes metadata + blob; clears the active profile when it was the deleted one. Idempotent. */
    fun delete(id: String): Boolean = synchronized(mutationLock) {
        val existing = readProfilesLocked()
        val hadMetadata = existing.any { it.id == id }
        val hadBlob = storage.exists(id)
        persist(existing.filterNot { it.id == id })
        storage.delete(id)
        if (prefs.activeProfileId.get() == id) {
            prefs.activeProfileId.set("")
        }
        hadMetadata || hadBlob
    }

    /** Null/blank clears the active profile; a non-blank id must exist. */
    fun setActive(id: String?): Unit = synchronized(mutationLock) {
        if (id.isNullOrBlank()) {
            prefs.activeProfileId.set("")
            return@synchronized
        }
        if (readProfilesLocked().none { it.id == id }) {
            throw komikun.vpn.model.VpnProfileException(
                komikun.vpn.model.VpnFailure.PROFILE_NOT_FOUND,
                "Profile '$id' does not exist",
            )
        }
        prefs.activeProfileId.set(id)
    }

    fun activeProfileId(): String = synchronized(mutationLock) { prefs.activeProfileId.get() }

    fun activeProfile(): VpnProfileMetadata? = synchronized(mutationLock) {
        val id = prefs.activeProfileId.get()
        if (id.isBlank()) return@synchronized null
        readProfilesLocked().firstOrNull { it.id == id }
    }

    fun hasStoredBlob(id: String): Boolean = storage.exists(id)

    /**
     * Decrypts and builds the prepared spec for [id]. [dohProviderId] is the app's DoH provider
     * selection (-1 = none / the app default DNS path); it reaches [komikun.vpn.config.ConfigProcessor]'s
     * DNS precedence. Any cipher failure becomes PROFILE_UNDECRYPTABLE ("re-import it"); the
     * config/plaintext is never logged.
     */
    fun loadPreparedConfig(
        id: String,
        dnsOverride: String,
        mtuOverride: Int,
        dohProviderId: Int = -1,
    ): komikun.vpn.config.PreparedTunnelSpec {
        val metadata = list().firstOrNull { it.id == id }
            ?: throw komikun.vpn.model.VpnProfileException(
                komikun.vpn.model.VpnFailure.PROFILE_NOT_FOUND,
                "Profile '$id' does not exist",
            )
        val plaintext = decryptBlob(id)
        val rawText = plaintext.toString(Charsets.UTF_8)
        // The stored blob is already canonical, but re-sanitize so warnings stay consistent and
        // a corrupted-but-decryptable blob still fails with INVALID_CONFIG rather than deep inside.
        val sanitized = komikun.vpn.config.ConfigProcessor.sanitizeAndParse(rawText)
        return komikun.vpn.config.ConfigProcessor.buildPreparedTunnelSpec(
            profileId = metadata.id,
            profileName = metadata.name,
            canonicalConfig = sanitized.canonicalConfig,
            dnsOverride = dnsOverride,
            mtuOverride = mtuOverride,
            dohProviderId = dohProviderId,
            warnings = (metadata.warnings + sanitized.warnings).toSet(),
        )
    }

    /** True when the stored blob decrypts and parses; used by the UI to show "re-import needed". */
    fun isReadable(id: String): Boolean {
        return try {
            val rawText = decryptBlob(id).toString(Charsets.UTF_8)
            komikun.vpn.config.ConfigProcessor.sanitizeAndParse(rawText)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun decryptBlob(id: String): ByteArray {
        val ciphertext = storage.read(id)
            ?: throw komikun.vpn.model.VpnProfileException(
                komikun.vpn.model.VpnFailure.PROFILE_NOT_FOUND,
                "Profile '$id' has no stored config",
            )
        return try {
            cipher.decrypt(ciphertext)
        } catch (e: Exception) {
            throw komikun.vpn.model.VpnProfileException(
                komikun.vpn.model.VpnFailure.PROFILE_UNDECRYPTABLE,
                "Profile cannot be decrypted; re-import it",
                e,
            )
        }
    }

    private fun persist(profiles: List<VpnProfileMetadata>) {
        prefs.profilesMetadata.set(json.encodeToString(profiles))
    }

    private fun sanitizeName(name: String?): String =
        name.orEmpty()
            .filter { !it.isISOControl() }
            .trim()
}
