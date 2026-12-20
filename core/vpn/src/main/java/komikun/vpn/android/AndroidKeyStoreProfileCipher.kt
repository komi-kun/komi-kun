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
 * AndroidKeyStore-backed [ProfileCipher]: AES-256-GCM with a randomized IV per encryption, the
 * key non-exportable inside the keystore under [KEY_ALIAS]. The payload format is the versioned
 * [ProfilePayloadFraming] frame (`[version][ivLen][iv][ciphertext+tag]`).
 *
 * Every failure surfaces as [ProfileCipherException] with a static message — the keystore and
 * cipher exceptions never carry config material, but the cause chain is kept for diagnostics
 * while nothing is ever logged here.
 */
class AndroidKeyStoreProfileCipher : ProfileCipher {

    companion object {
        const val KEY_ALIAS: String = "komikun_vpn_profiles_v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_LENGTH_BITS = 128
    }

    private fun getOrCreateKey(): Key {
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
