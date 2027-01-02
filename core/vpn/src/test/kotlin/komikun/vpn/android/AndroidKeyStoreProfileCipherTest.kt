// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.android

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.security.Key
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.spec.SecretKeySpec

/**
 * Concurrency proof for first-time profile key creation: two cipher instances (sharing the
 * process-wide key-creation lock) encrypting concurrently must use the SAME generated key.
 *
 * Uses the internal [ProfileKeyProvider] seam so the test runs on the JVM (no AndroidKeyStore);
 * the cipher/framing code under test is the production one. The fake provider intentionally does
 * the non-atomic "read, sleep, generate" sequence an unsynchronized AndroidKeyStore get-or-create
 * would perform, so a missing lock makes both threads generate and overwrite the key.
 */
class AndroidKeyStoreProfileCipherTest {

    private class FakeKeyProvider(private val generationDelayMs: Long = 50) : ProfileKeyProvider {
        @Volatile
        private var stored: Key? = null
        val generateCount = AtomicInteger(0)

        override fun getOrCreateKey(): Key {
            stored?.let { return it }
            if (generationDelayMs > 0) Thread.sleep(generationDelayMs)
            val generation = generateCount.incrementAndGet()
            val secret = ByteArray(32) { (generation * 31 + it).toByte() }
            val generated = SecretKeySpec(secret, "AES")
            stored = generated
            return generated
        }
    }

    @Test
    fun `two concurrent first encrypts create one key and both payloads decrypt`() {
        val provider = FakeKeyProvider()
        val cipherA = AndroidKeyStoreProfileCipher(provider)
        val cipherB = AndroidKeyStoreProfileCipher(provider)
        val plaintexts = listOf("first-profile-config", "second-profile-config")
        val payloads = arrayOfNulls<ByteArray>(2)

        val ready = CountDownLatch(2)
        val go = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val futures = listOf(cipherA, cipherB).mapIndexed { index, cipher ->
                pool.submit {
                    ready.countDown()
                    go.await()
                    payloads[index] = cipher.encrypt(plaintexts[index].toByteArray(Charsets.UTF_8))
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            go.countDown()
            futures.forEach { it.get(15, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        assertEquals(1, provider.generateCount.get(), "concurrent first encrypts generated more than one key")
        val decrypter = AndroidKeyStoreProfileCipher(provider)
        assertEquals(
            plaintexts[0],
            decrypter.decrypt(payloads[0]!!).toString(Charsets.UTF_8),
            "the first ciphertext was encrypted with a key that was replaced",
        )
        assertEquals(
            plaintexts[1],
            decrypter.decrypt(payloads[1]!!).toString(Charsets.UTF_8),
        )
    }

    @Test
    fun `later encrypts and decrypts reuse the first key`() {
        val provider = FakeKeyProvider(generationDelayMs = 0)
        val cipher = AndroidKeyStoreProfileCipher(provider)
        val encrypted = cipher.encrypt("hello".toByteArray(Charsets.UTF_8))
        val again = AndroidKeyStoreProfileCipher(provider).encrypt("world".toByteArray(Charsets.UTF_8))

        assertEquals(1, provider.generateCount.get())
        val decrypter = AndroidKeyStoreProfileCipher(provider)
        assertEquals("hello", decrypter.decrypt(encrypted).toString(Charsets.UTF_8))
        assertEquals("world", decrypter.decrypt(again).toString(Charsets.UTF_8))
        assertEquals(1, provider.generateCount.get())
    }
}
