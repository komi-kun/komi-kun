// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.profile

import eu.kanade.tachiyomi.network.PREF_DOH_CLOUDFLARE
import komikun.vpn.config.TunnelDnsResolution
import komikun.vpn.model.VpnConfigException
import komikun.vpn.model.VpnFailure
import komikun.vpn.model.VpnProfileException
import komikun.vpn.prefs.VpnPreferences
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class VpnProfileRepositoryTest {

    private companion object {
        // Fixed 32-byte base64 keys: the WG Tunnel parser accepts any valid 32-byte base64.
        const val PRIVATE_KEY = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE="
        const val PEER_PUBLIC_KEY = "AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI="
    }

    private fun fixture() = TestFixture()

    private class TestFixture(val cipher: ProfileCipher = IdentityCipher()) {
        val store = InMemoryPreferenceStore()
        val prefs = VpnPreferences(store)
        val blobStore = MapBlobStore()
        val repository = VpnProfileRepository(
            prefs = prefs,
            cipher = cipher,
            storage = blobStore,
        )

        fun config(): String = buildString {
            appendLine("[Interface]")
            appendLine("PrivateKey = $PRIVATE_KEY")
            appendLine("Address = 10.0.0.2/32")
            appendLine("DNS = 1.1.1.1")
            appendLine()
            appendLine("[Peer]")
            appendLine("PublicKey = $PEER_PUBLIC_KEY")
            appendLine("AllowedIPs = 0.0.0.0/0, ::/0")
            appendLine("Endpoint = 198.51.100.1:51820")
            appendLine("PersistentKeepalive = 25")
        }
    }

    /** Test-only cipher: identity in, identity out. Production uses AndroidKeyStore + framing. */
    private class IdentityCipher : ProfileCipher {
        override fun encrypt(plaintext: ByteArray): ByteArray = plaintext
        override fun decrypt(payload: ByteArray): ByteArray = payload
    }

    /** Test-only blob storage backed by a map. */
    private class MapBlobStore : ProfileBlobStorage {
        val blobs = mutableMapOf<String, ByteArray>()
        override fun write(id: String, bytes: ByteArray) {
            blobs[id] = bytes
        }
        override fun read(id: String): ByteArray? = blobs[id]
        override fun delete(id: String) {
            blobs.remove(id)
        }
        override fun exists(id: String): Boolean = blobs.containsKey(id)
    }

    /** Thread-safe blob storage for the concurrency tests. */
    private class ConcurrentBlobStore : ProfileBlobStorage {
        val blobs = ConcurrentHashMap<String, ByteArray>()
        override fun write(id: String, bytes: ByteArray) {
            blobs[id] = bytes
        }
        override fun read(id: String): ByteArray? = blobs[id]
        override fun delete(id: String) {
            blobs.remove(id)
        }
        override fun exists(id: String): Boolean = blobs.containsKey(id)
    }

    @Test
    fun `import stores the blob and metadata but never activates`() {
        val f = fixture()
        val result = f.repository.importConfig(rawText = f.config(), displayName = "Home")

        assertEquals("Home", result.profile.name)
        assertTrue(result.profile.id.isNotBlank())
        assertTrue(result.warnings.isEmpty())
        assertTrue(f.blobStore.exists(result.profile.id))
        // Import must NOT activate: the active id stays empty until an explicit setActive.
        assertEquals("", f.repository.activeProfileId())
        assertNull(f.repository.activeProfile())
        assertEquals(listOf(result.profile.id), f.repository.list().map { it.id })
    }

    @Test
    fun `default name falls back to a numbered profile name`() {
        val f = fixture()
        val first = f.repository.importConfig(rawText = f.config())
        assertEquals("Profile 1", first.profile.name)
        val second = f.repository.importConfig(rawText = f.config(), displayName = "  ")
        assertEquals("Profile 2", second.profile.name)
    }

    @Test
    fun `import strips unsupported keys and records warnings`() {
        val f = fixture()
        val result = f.repository.importConfig(
            rawText = f.config() + "\nReserved = 1\nPostUp = echo hi\n",
        )
        assertEquals(
            listOf("ignored_unsupported:Reserved", "ignored_wg_quick:PostUp"),
            result.warnings.sorted(),
        )
        assertEquals(result.warnings.sorted(), result.profile.warnings.sorted())
        // The canonical (stripped) config is what got stored, not the raw text.
        val stored = f.blobStore.read(result.profile.id)!!.toString(Charsets.UTF_8)
        assertFalse(stored.contains("Reserved"))
        assertFalse(stored.contains("PostUp"))
    }

    @Test
    fun `import never leaks the raw config through parse errors`() {
        val f = fixture()
        // The WG Tunnel parser throws ConfigParseException WITH the raw value in its message;
        // ConfigProcessor must translate to errorType + field only, with no chained cause.
        val e = assertThrows(VpnConfigException::class.java) {
            f.repository.importConfig(rawText = "[Interface]\nPrivateKey = TOPSECRET\n")
        }
        assertEquals(VpnFailure.INVALID_CONFIG, e.failure)
        assertFalse(e.message!!.contains("TOPSECRET"), "raw directive value leaked into the message")
        assertFalse(e.message!!.contains(PRIVATE_KEY), "key material leaked into the message")
        assertNull(e.cause, "the parser exception must not be chained (its message carries raw values)")
    }

    @Test
    fun `import rejects oversized configs before parsing`() {
        val f = fixture()
        val huge = "# x\n\n" + "A".repeat(VpnProfileRepository.MAX_IMPORT_BYTES)
        val e = assertThrows(VpnProfileException::class.java) {
            f.repository.importConfig(rawText = huge)
        }
        assertEquals(VpnFailure.INVALID_CONFIG, e.failure)
        assertTrue(f.repository.list().isEmpty())
        assertTrue(f.blobStore.blobs.isEmpty())
    }

    @Test
    fun `load prepared config returns the stored material with overrides applied`() {
        val f = fixture()
        val imported = f.repository.importConfig(rawText = f.config(), displayName = "A")
        f.repository.setActive(imported.profile.id)

        val spec = f.repository.loadPreparedConfig(imported.profile.id, dnsOverride = "8.8.8.8", mtuOverride = 0)
        assertEquals(imported.profile.id, spec.profileId)
        assertEquals("A", spec.profileName)
        assertEquals(TunnelDnsResolution.Numeric(listOf("8.8.8.8")), spec.dns)
        assertEquals("8.8.8.8", spec.config.`interface`.dns)
        assertEquals(1, spec.config.peers.size)

        val active = f.repository.activeProfile()
        assertEquals(imported.profile.id, active?.id)
        assertEquals("A", active?.name)
    }

    @Test
    fun `load prepared config forwards the doh provider id and falls back for unknown ids`() {
        val f = fixture()
        val imported = f.repository.importConfig(rawText = f.config(), displayName = "A")

        val doh = f.repository.loadPreparedConfig(
            imported.profile.id,
            dnsOverride = "",
            mtuOverride = 0,
            dohProviderId = PREF_DOH_CLOUDFLARE,
        )
        assertTrue(doh.dns is TunnelDnsResolution.AppDoh, "expected AppDoh, got ${doh.dns}")
        assertEquals(PREF_DOH_CLOUDFLARE, (doh.dns as TunnelDnsResolution.AppDoh).descriptor.id)

        // Unknown provider id: falls through to the profile's own numeric DNS.
        val fallback = f.repository.loadPreparedConfig(
            imported.profile.id,
            dnsOverride = "",
            mtuOverride = 0,
            dohProviderId = 9999,
        )
        assertEquals(TunnelDnsResolution.Numeric(listOf("1.1.1.1")), fallback.dns)
    }

    @Test
    fun `import surfaces the missing_dns warning for a profile without numeric dns`() {
        val f = fixture()
        val noDnsConfig = f.config().replace("DNS = 1.1.1.1\n", "")
        val result = f.repository.importConfig(rawText = noDnsConfig, displayName = "NoDns")
        assertTrue(result.warnings.contains("missing_dns"), "warnings: ${result.warnings}")
        assertEquals(result.warnings.sorted(), result.profile.warnings.sorted())
        assertEquals(listOf("missing_dns"), result.profile.warnings)
    }

    @Test
    fun `unknown profile fails typed, corrupt blob fails typed and stays deletable`() {
        val f = fixture()
        assertEquals(
            VpnFailure.PROFILE_NOT_FOUND,
            assertThrows(VpnProfileException::class.java) {
                f.repository.loadPreparedConfig("missing", "", 0)
            }.failure,
        )

        // A corrupt-but-decryptable blob fails with INVALID_CONFIG (the repository re-sanitizes
        // the stored text), never deep inside the parser.
        val imported = f.repository.importConfig(rawText = f.config())
        f.blobStore.blobs[imported.profile.id] = "garbage".toByteArray()
        assertEquals(
            VpnFailure.INVALID_CONFIG,
            assertThrows(VpnConfigException::class.java) {
                f.repository.loadPreparedConfig(imported.profile.id, "", 0)
            }.failure,
        )
        assertFalse(f.repository.isReadable(imported.profile.id))
        // Still listed (and deletable) despite being unreadable.
        assertEquals(listOf(imported.profile.id), f.repository.list().map { it.id })
        assertTrue(f.repository.delete(imported.profile.id))

        // A cipher failure is typed PROFILE_UNDECRYPTABLE ("re-import it") and the profile
        // stays listed and deletable.
        val broken = TestFixture(
            cipher = object : ProfileCipher {
                override fun encrypt(plaintext: ByteArray) = plaintext
                override fun decrypt(payload: ByteArray): ByteArray =
                    throw IllegalStateException("keystore key unavailable")
            },
        )
        val brokenImport = broken.repository.importConfig(rawText = broken.config())
        assertEquals(
            VpnFailure.PROFILE_UNDECRYPTABLE,
            assertThrows(VpnProfileException::class.java) {
                broken.repository.loadPreparedConfig(brokenImport.profile.id, "", 0)
            }.failure,
        )
        assertFalse(broken.repository.isReadable(brokenImport.profile.id))
        assertEquals(listOf(brokenImport.profile.id), broken.repository.list().map { it.id })
        assertTrue(broken.repository.delete(brokenImport.profile.id))
    }

    @Test
    fun `blob storage write failure rolls back any partial blob and fails typed`() {
        val f = fixture()
        val prefs = VpnPreferences(InMemoryPreferenceStore())
        val blobs = mutableMapOf<String, ByteArray>()
        val storage = object : ProfileBlobStorage {
            override fun write(id: String, bytes: ByteArray) {
                blobs[id] = bytes // simulate a partial write before the failure
                throw IllegalStateException("disk full")
            }

            override fun read(id: String): ByteArray? = blobs[id]

            override fun delete(id: String) {
                blobs.remove(id)
            }

            override fun exists(id: String): Boolean = blobs.containsKey(id)
        }
        val repo = VpnProfileRepository(prefs, IdentityCipher(), storage)

        val e = assertThrows(VpnProfileException::class.java) { repo.importConfig(f.config()) }

        assertEquals(VpnFailure.PROFILE_STORAGE_ERROR, e.failure)
        assertTrue(repo.list().isEmpty(), "no metadata may be persisted when the blob write fails")
        assertTrue(blobs.isEmpty(), "the partial blob must be rolled back")
        assertFalse(e.message.orEmpty().contains(PRIVATE_KEY), "key material leaked into the message")
        assertFalse(e.cause?.message.orEmpty().contains(PRIVATE_KEY), "key material leaked into the cause")
    }

    @Test
    fun `cipher encryption failure stores neither metadata nor blob`() {
        val cipher = object : ProfileCipher {
            override fun encrypt(plaintext: ByteArray): ByteArray =
                throw IllegalStateException("keystore unavailable")

            override fun decrypt(payload: ByteArray): ByteArray = payload
        }
        val f = TestFixture(cipher = cipher)

        val e = assertThrows(VpnProfileException::class.java) { f.repository.importConfig(f.config()) }

        assertEquals(VpnFailure.PROFILE_STORAGE_ERROR, e.failure)
        assertTrue(f.repository.list().isEmpty(), "no metadata may be persisted when encryption fails")
        assertTrue(f.blobStore.blobs.isEmpty(), "no blob may be stored when encryption fails")
        assertFalse(e.message.orEmpty().contains(PRIVATE_KEY), "key material leaked into the message")
        assertFalse(e.cause?.message.orEmpty().contains(PRIVATE_KEY), "key material leaked into the cause")
    }

    @Test
    fun `metadata persist failure rolls back the stored blob`() {
        val delegate = InMemoryPreferenceStore()
        val failingStore = object : PreferenceStore by delegate {
            override fun getString(key: String, defaultValue: String): Preference<String> {
                val pref = delegate.getString(key, defaultValue)
                if (key != "pref_vpn_profiles") return pref
                return object : Preference<String> by pref {
                    override fun set(value: String) {
                        throw IllegalStateException("preferences write failed")
                    }
                }
            }
        }
        val prefs = VpnPreferences(failingStore)
        val blobs = MapBlobStore()
        val repo = VpnProfileRepository(prefs, IdentityCipher(), blobs)
        val f = fixture()

        val e = assertThrows(VpnProfileException::class.java) { repo.importConfig(f.config()) }

        assertEquals(VpnFailure.PROFILE_STORAGE_ERROR, e.failure)
        assertTrue(blobs.blobs.isEmpty(), "the stored blob must be rolled back when metadata persistence fails")
        assertTrue(repo.list().isEmpty())
        assertFalse(e.message.orEmpty().contains(PRIVATE_KEY), "key material leaked into the message")
        assertFalse(e.cause?.message.orEmpty().contains(PRIVATE_KEY), "key material leaked into the cause")
    }

    @Test
    fun `rename updates metadata and returns false for unknown ids`() {
        val f = fixture()
        val imported = f.repository.importConfig(rawText = f.config(), displayName = "old")
        assertTrue(f.repository.rename(imported.profile.id, "new"))
        assertEquals("new", f.repository.list().single().name)
        assertEquals("new", f.repository.loadPreparedConfig(imported.profile.id, "", 0).profileName)
        assertFalse(f.repository.rename("nope", "x"))
        // Invalid names are refused without touching anything.
        assertThrows(VpnProfileException::class.java) { f.repository.rename(imported.profile.id, "   ") }
        assertEquals("new", f.repository.list().single().name)
    }

    @Test
    fun `setActive validates existence and blank clears`() {
        val f = fixture()
        val imported = f.repository.importConfig(rawText = f.config())
        f.repository.setActive(imported.profile.id)
        assertEquals(imported.profile.id, f.repository.activeProfileId())
        assertEquals(
            VpnFailure.PROFILE_NOT_FOUND,
            assertThrows(VpnProfileException::class.java) { f.repository.setActive("nope") }.failure,
        )
        // A failed setActive leaves the previous active id alone.
        assertEquals(imported.profile.id, f.repository.activeProfileId())
        f.repository.setActive("")
        assertEquals("", f.repository.activeProfileId())
        assertNull(f.repository.activeProfile())
    }

    @Test
    fun `delete drops blob and metadata and deactivates when it was active`() {
        val f = fixture()
        val a = f.repository.importConfig(rawText = f.config())
        val b = f.repository.importConfig(rawText = f.config())
        f.repository.setActive(a.profile.id)

        assertTrue(f.repository.delete(a.profile.id))
        assertFalse(f.blobStore.exists(a.profile.id))
        assertEquals(listOf(b.profile.id), f.repository.list().map { it.id })
        assertEquals("", f.repository.activeProfileId())

        // Deleting the other profile leaves no active id and no residue.
        assertTrue(f.repository.delete(b.profile.id))
        assertEquals(emptyList<String>(), f.repository.list().map { it.id })
        // Idempotent: deleting an unknown id reports false and changes nothing.
        assertFalse(f.repository.delete("never-existed"))
    }

    @Test
    fun `metadata roundtrips without carrying key material`() {
        val f = fixture()
        val imported = f.repository.importConfig(rawText = f.config())
        val json = f.prefs.profilesMetadata.get()
        assertTrue(json.contains(imported.profile.id))
        assertTrue(json.contains("\"name\":\"Profile 1\""))
        assertFalse(json.contains(PRIVATE_KEY), "key material leaked into the metadata JSON")
        assertEquals(listOf(imported.profile.id), f.repository.list().map { it.id })
    }

    @Test
    fun `corrupt metadata json yields an empty list instead of crashing`() {
        val f = fixture()
        f.prefs.profilesMetadata.set("{not json")
        assertEquals(emptyList<komikun.vpn.profile.VpnProfileMetadata>(), f.repository.list())
    }

    @Test
    fun `concurrent imports keep every profile and every blob`() {
        val prefs = VpnPreferences(InMemoryPreferenceStore())
        val blobs = ConcurrentBlobStore()
        // A slow encrypt widens the read-modify-write window between readProfilesLocked() and
        // persist(): without serialization concurrent imports overwrite each other's metadata.
        val slowCipher = object : ProfileCipher {
            override fun encrypt(plaintext: ByteArray): ByteArray {
                Thread.sleep(5)
                return plaintext
            }
            override fun decrypt(payload: ByteArray): ByteArray = payload
        }
        val repo = VpnProfileRepository(prefs, slowCipher, blobs)
        val config = fixture().config()
        val threadCount = 8
        val perThread = 4
        val ready = CountDownLatch(threadCount)
        val go = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threadCount)
        try {
            val futures = (0 until threadCount).map { thread ->
                pool.submit {
                    ready.countDown()
                    go.await()
                    repeat(perThread) { i ->
                        repo.importConfig(rawText = config, displayName = "T$thread-$i")
                    }
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            go.countDown()
            futures.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        val profiles = repo.list()
        val expectedCount = threadCount * perThread
        assertEquals(expectedCount, profiles.size, "concurrent imports lost metadata")
        assertEquals(expectedCount, profiles.map { it.id }.toSet().size)
        assertEquals(expectedCount, profiles.map { it.name }.toSet().size)
        assertEquals(profiles.map { it.id }.toSet(), blobs.blobs.keys, "blobs and metadata must match (no orphan)")
    }

    @Test
    fun `concurrent delete and import never resurrect metadata or orphan a blob`() {
        val prefs = VpnPreferences(InMemoryPreferenceStore())
        val blobs = ConcurrentBlobStore()
        val secondEncryptEntered = CountDownLatch(1)
        val releaseSecondEncrypt = CountDownLatch(1)
        val encryptCalls = AtomicInteger(0)
        val cipher = object : ProfileCipher {
            override fun encrypt(plaintext: ByteArray): ByteArray {
                if (encryptCalls.incrementAndGet() >= 2) {
                    secondEncryptEntered.countDown()
                    releaseSecondEncrypt.await(5, TimeUnit.SECONDS)
                }
                return plaintext
            }
            override fun decrypt(payload: ByteArray): ByteArray = payload
        }
        val repo = VpnProfileRepository(prefs, cipher, blobs)
        val config = fixture().config()
        val existing = repo.importConfig(rawText = config, displayName = "Existing")

        val pool = Executors.newFixedThreadPool(2)
        try {
            val importer = pool.submit<ProfileImportResult> {
                repo.importConfig(rawText = config, displayName = "New")
            }
            assertTrue(secondEncryptEntered.await(5, TimeUnit.SECONDS))
            // The import is now inside encrypt (after reading the metadata snapshot). Delete runs
            // concurrently; it must not be overwritten by the stale import snapshot.
            val deleter = pool.submit<Boolean> { repo.delete(existing.profile.id) }
            Thread.sleep(100)
            releaseSecondEncrypt.countDown()
            val imported = importer.get(10, TimeUnit.SECONDS)
            assertTrue(deleter.get(10, TimeUnit.SECONDS))

            val ids = repo.list().map { it.id }
            assertFalse(ids.contains(existing.profile.id), "deleted metadata was resurrected")
            assertEquals(listOf(imported.profile.id), ids)
            assertFalse(blobs.exists(existing.profile.id), "deleted blob still present")
            assertTrue(blobs.exists(imported.profile.id))
            assertEquals(ids.toSet(), blobs.blobs.keys, "blobs and metadata must match (no orphan)")
        } finally {
            pool.shutdownNow()
        }
    }
}
