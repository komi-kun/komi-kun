// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.profile

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class ProfilePayloadFramingTest {

    private companion object {
        val IV = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12) // GCM-typical 12 bytes
        val CIPHERTEXT = byteArrayOf(0x0F, 0x42, 0x77, 0x11) // stands in for ciphertext + GCM tag
    }

    @Test
    fun `encode prepends version and iv length`() {
        val encoded = ProfilePayloadFraming.encode(IV, CIPHERTEXT)
        assertEquals(2 + IV.size + CIPHERTEXT.size, encoded.size)
        assertEquals(ProfilePayloadFraming.PAYLOAD_VERSION, encoded[0])
        assertEquals(IV.size.toByte(), encoded[1])
        assertArrayEquals(IV, encoded.copyOfRange(2, 2 + IV.size))
        assertArrayEquals(CIPHERTEXT, encoded.copyOfRange(2 + IV.size, encoded.size))
    }

    @Test
    fun `encode rejects an empty iv`() {
        assertThrows(IllegalArgumentException::class.java) {
            ProfilePayloadFraming.encode(ByteArray(0), CIPHERTEXT)
        }
    }

    @Test
    fun `encode rejects an iv longer than one length byte`() {
        assertThrows(IllegalArgumentException::class.java) {
            ProfilePayloadFraming.encode(ByteArray(256), CIPHERTEXT)
        }
    }

    @Test
    fun `decode roundtrips an encoded payload`() {
        val framed = ProfilePayloadFraming.decode(ProfilePayloadFraming.encode(IV, CIPHERTEXT))
        assertArrayEquals(IV, framed.iv)
        assertArrayEquals(CIPHERTEXT, framed.ciphertext)
    }

    @Test
    fun `decode roundtrips a single byte iv and single byte ciphertext`() {
        // Framing is purely structural: any non-empty IV and any non-empty ciphertext tail.
        // (A zero-length tail is "missing ciphertext" and rejected — see the corrupted test.)
        val framed = ProfilePayloadFraming.decode(ProfilePayloadFraming.encode(byteArrayOf(7), byteArrayOf(9)))
        assertArrayEquals(byteArrayOf(7), framed.iv)
        assertArrayEquals(byteArrayOf(9), framed.ciphertext)
    }

    @Test
    fun `decode rejects a payload shorter than the header`() {
        for (size in 0..ProfilePayloadFraming.HEADER_SIZE) {
            val e =
                assertThrows(ProfileCipherException::class.java) {
                    ProfilePayloadFraming.decode(ByteArray(size))
                }
            assertEquals("The VPN profile payload is truncated", e.message)
        }
    }

    @Test
    fun `decode rejects an unknown version`() {
        val payload = byteArrayOf(0x02, IV.size.toByte()) + IV + CIPHERTEXT
        val e =
            assertThrows(ProfileCipherException::class.java) {
                ProfilePayloadFraming.decode(payload)
            }
        assertEquals("Unsupported VPN profile payload version", e.message)
    }

    @Test
    fun `decode rejects a zero iv length`() {
        val payload = byteArrayOf(ProfilePayloadFraming.PAYLOAD_VERSION, 0) + CIPHERTEXT
        val e =
            assertThrows(ProfileCipherException::class.java) {
                ProfilePayloadFraming.decode(payload)
            }
        assertEquals("The VPN profile payload is corrupted", e.message)
    }

    @Test
    fun `decode rejects a payload with no ciphertext after the iv`() {
        // Header + full IV and nothing else: the declared ciphertext region is missing.
        val payload = byteArrayOf(ProfilePayloadFraming.PAYLOAD_VERSION, IV.size.toByte()) + IV
        val e =
            assertThrows(ProfileCipherException::class.java) {
                ProfilePayloadFraming.decode(payload)
            }
        assertEquals("The VPN profile payload is corrupted", e.message)
    }

    @Test
    fun `decode rejects an iv length that overruns the payload`() {
        // Declared ivLen (200) exceeds what the payload actually holds.
        val payload = byteArrayOf(ProfilePayloadFraming.PAYLOAD_VERSION, 200.toByte()) + IV + CIPHERTEXT
        val e =
            assertThrows(ProfileCipherException::class.java) {
                ProfilePayloadFraming.decode(payload)
            }
        assertEquals("The VPN profile payload is corrupted", e.message)
    }
}
