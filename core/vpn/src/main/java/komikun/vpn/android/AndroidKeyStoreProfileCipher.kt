// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.android

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import komikun.vpn.profile.ProfileCipher
import komikun.vpn.profile.ProfileCipherException
import komikun.vpn.profile.ProfilePayloadFraming
import java.security.Key
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

/**
 * Testable seam over the keystore key lifecycle: returns the existing profile key (creating it on
 * first use). The production implementation talks to AndroidKeyStore; the JVM test injects a
 * fake so the concurrency behavior around key creation can be proven without Android classes.
 */
internal interface ProfileKeyProvider {
    fun getOrCreateKey(): Key
}

/**
 * AndroidKeyStore-backed [ProfileCipher]: AES-256-GCM with a randomized IV per encryption, the
 * key non-exportable inside the keystore under [KEY_ALIAS]. The payload format is the versioned
 * [ProfilePayloadFraming] frame (`[version][ivLen][iv][ciphertext+tag]`).
 *
 * Key creation is serialized under one shared process-wide lock: without it two concurrent first
 * encrypts could both observe "no key" and both generate one, the second replacing the first and
 * rendering the first blob undecryptable. Every failure surfaces as [ProfileCipherException] with
 * a static message — the keystore and cipher exceptions never carry config material, but the
 * cause chain is kept for diagnostics while nothing is ever logged here.
 */
class AndroidKeyStoreProfileCipher internal constructor(
    private val keyProvider: ProfileKeyProvider,
) : ProfileCipher {

    constructor() : this(AndroidKeyStoreProfileKeyProvider())

    companion object {
        const val KEY_ALIAS: String = "komikun_vpn_profiles_v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_LENGTH_BITS = 128

        /** Shared by every cipher instance in the process: first-time key creation is once-only. */
        private val keyCreationLock = Any()
    }

    private fun getOrCreateKey(): Key = synchronized(keyCreationLock) {
        keyProvider.getOrCreateKey()
    }

    private class AndroidKeyStoreProfileKeyProvider : ProfileKeyProvider {
        override fun getOrCreateKey(): Key {
            val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            store.getKey(KEY_ALIAS, null)?.let { return it }
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
                .apply { init(spec) }
                .generateKey()
        }
    }

    override fun encrypt(plaintext: ByteArray): ByteArray {
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            // GCM init in encrypt mode draws a fresh random IV from the provider every call.
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val ciphertext = cipher.doFinal(plaintext)
            val iv = cipher.iv
                ?: throw ProfileCipherException("The cipher returned no initialization vector")
            ProfilePayloadFraming.encode(iv, ciphertext)
        } catch (e: ProfileCipherException) {
            throw e
        } catch (e: Exception) {
            throw ProfileCipherException("Profile encryption failed", e)
        }
    }

    override fun decrypt(payload: ByteArray): ByteArray {
        return try {
            val framed = ProfilePayloadFraming.decode(payload)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                getOrCreateKey(),
                GCMParameterSpec(GCM_TAG_LENGTH_BITS, framed.iv),
            )
            cipher.doFinal(framed.ciphertext)
        } catch (e: ProfileCipherException) {
            throw e
        } catch (e: Exception) {
            throw ProfileCipherException("Profile decryption failed; re-import the profile", e)
        }
    }
}
