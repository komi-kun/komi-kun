// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.profile

/**
 * Pure payload framing for encrypted VPN profiles — no cryptography, no Android.
 *
 * Format (versioned, so a future format change can be told apart from corruption):
 * `[version:1 byte][ivLen:1 byte][iv:ivLen bytes][ciphertext + GCM tag]`.
 *
 * [AndroidKeyStoreProfileCipher] frames its AES-GCM payloads with this helper so the format
 * validation is unit-testable without the keystore; the crypto itself stays in the cipher.
 */
object ProfilePayloadFraming {

    /** The only payload version this codec reads and writes. */
    const val PAYLOAD_VERSION: Byte = 0x01

    /** Fixed header size: the version byte plus the iv-length byte. */
    const val HEADER_SIZE = 2

    /** A validated framing split: the initialization vector and the ciphertext (incl. GCM tag). */
    data class FramedPayload(
        val iv: ByteArray,
        val ciphertext: ByteArray,
    )

    /**
     * Encodes `[version][ivLen][iv][ciphertext]`.
     *
     * @throws IllegalArgumentException when the IV is empty or longer than one length byte can
     *   record (the decoder could not frame it back).
     */
    fun encode(
        iv: ByteArray,
        ciphertext: ByteArray,
    ): ByteArray {
        require(iv.isNotEmpty()) { "The initialization vector must not be empty" }
        require(iv.size <= 0xFF) { "The initialization vector is too long to frame" }
        return byteArrayOf(PAYLOAD_VERSION, iv.size.toByte()) + iv + ciphertext
    }

    /**
     * Validates the framing and splits it into a [FramedPayload].
     *
     * @throws ProfileCipherException when the payload is truncated, carries an unknown version,
     *   declares an unusable IV length, or holds no ciphertext after the IV.
     */
    fun decode(payload: ByteArray): FramedPayload {
        if (payload.size <= HEADER_SIZE) {
            throw ProfileCipherException("The VPN profile payload is truncated")
        }
        if (payload[0] != PAYLOAD_VERSION) {
            throw ProfileCipherException("Unsupported VPN profile payload version")
        }
        val ivLength = payload[1].toInt() and 0xFF
        if (ivLength < 1 || payload.size <= HEADER_SIZE + ivLength) {
            throw ProfileCipherException("The VPN profile payload is corrupted")
        }
        return FramedPayload(
            iv = payload.copyOfRange(HEADER_SIZE, HEADER_SIZE + ivLength),
            ciphertext = payload.copyOfRange(HEADER_SIZE + ivLength, payload.size),
        )
    }
}
