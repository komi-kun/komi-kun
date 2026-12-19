package eu.kanade.tachiyomi.data.sync

import eu.kanade.domain.sync.SyncPreferences
import eu.kanade.tachiyomi.data.backup.create.BackupCreator
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaRestorer
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import komikun.hitomi.HitomiIdentity
import komikun.hitomi.coalesceHitomiBackupMangas
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.sync.repository.SyncRepository
import kotlin.time.Instant

/**
 * Hitomi URL normalization used by the sync favorite/non-favorite lookup: a legacy remote URL or
 * the old in-app source id must match the canonical local row, while two Hitomi language sources
 * and every non-Hitomi source stay distinct.
 */
class SyncManagerHitomiTest {

    private fun local(source: Long, url: String) = Manga.create().copy(source = source, url = url)

    private fun remote(source: Long, url: String) = BackupManga(source = source, url = url, title = "M")

    @Test
    fun `a canonical local favorite matches a legacy remote url and the remote converges`() {
        val delegated = HitomiIdentity.SOURCE_IDS.first()
        val canonical = "https://hitomi.la/galleries/123.html"
        val index = localMangaIndexByNormalizedKey(listOf(local(delegated, canonical)))
        val remote = remote(delegated, "/doujinshi/slug-123.html")

        val key = normalizedRemoteMangaKey(remote)

        assertEquals(local(delegated, canonical), index[key])
        assertEquals(delegated, remote.source)
        assertEquals(canonical, remote.url)
    }

    @Test
    fun `a legacy local row matches a canonical remote url`() {
        val delegated = HitomiIdentity.SOURCE_IDS.first()
        val canonical = "https://hitomi.la/galleries/123.html"
        val index = localMangaIndexByNormalizedKey(
            listOf(local(delegated, "/manga/legacy-slug-123.html")),
        )
        val remote = remote(delegated, canonical)

        val key = normalizedRemoteMangaKey(remote)

        assertNotNull(index[key])
        assertEquals("/manga/legacy-slug-123.html", index.getValue(key).url)
        assertEquals(canonical, remote.url)
    }

    @Test
    fun `nonfavorite lookup uses the same normalized identity and converges`() {
        val delegated = HitomiIdentity.SOURCE_IDS.first()
        val canonical = "https://hitomi.la/galleries/123.html"
        val index = localMangaIndexByNormalizedKey(
            listOf(local(delegated, "/imageset/legacy-slug-123.html")),
        )
        val remote = remote(delegated, canonical)

        val key = normalizedRemoteMangaKey(remote)

        assertNotNull(index[key])
        assertEquals(canonical, remote.url)
    }

    @Test
    fun `the old hitomi source id maps to the first delegated source when matching`() {
        val delegated = HitomiIdentity.SOURCE_IDS.first()
        val canonical = "https://hitomi.la/galleries/123.html"
        val index = localMangaIndexByNormalizedKey(listOf(local(delegated, canonical)))
        val remote = remote(HitomiIdentity.OLD_SOURCE_ID, "/doujinshi/slug-123.html")

        val key = normalizedRemoteMangaKey(remote)

        assertNotNull(index[key])
        assertEquals(delegated, remote.source)
        assertEquals(canonical, remote.url)
    }

    @Test
    fun `two hitomi language sources never match each other`() {
        val all = HitomiIdentity.SOURCE_IDS.first()
        val english = HitomiIdentity.SOURCE_IDS[1]
        val canonical = "https://hitomi.la/galleries/123.html"
        val index = localMangaIndexByNormalizedKey(listOf(local(all, canonical)))
        val remote = remote(english, "/doujinshi/slug-123.html")

        val key = normalizedRemoteMangaKey(remote)

        assertNull(index[key])
        // The remote still converges its own URL while keeping its language source.
        assertEquals(english, remote.source)
        assertEquals(canonical, remote.url)
    }

    @Test
    fun `non-hitomi identities stay exact`() {
        val index = localMangaIndexByNormalizedKey(listOf(local(42L, "/doujinshi/slug-123.html")))
        val remote = remote(42L, "/doujinshi/slug-123.html")

        val key = normalizedRemoteMangaKey(remote)

        assertNotNull(index[key])
        assertEquals(42L, remote.source)
        assertEquals("/doujinshi/slug-123.html", remote.url)

        val canonicalLooking = remote(42L, "https://hitomi.la/galleries/123.html")
        val canonicalKey = normalizedRemoteMangaKey(canonicalLooking)
        assertNull(index[canonicalKey])
        assertEquals("https://hitomi.la/galleries/123.html", canonicalLooking.url)
    }

    // KUN -->
    @Test
    fun `coalescing duplicate hitomi favorites yields a single canonical favorite`() {
        val delegated = HitomiIdentity.SOURCE_IDS.first()
        val canonical = "https://hitomi.la/galleries/123.html"
        val legacyFavorite = BackupManga(
            source = HitomiIdentity.OLD_SOURCE_ID,
            url = "/doujinshi/slug-123.html",
            title = "Manga",
            favorite = true,
            favoriteModifiedAt = 100L,
            version = 2,
            lastModifiedAt = 20,
        )
        val canonicalFavorite = BackupManga(
            source = delegated,
            url = canonical,
            title = "Manga",
            favorite = true,
            favoriteModifiedAt = 200L,
            version = 5,
            lastModifiedAt = 100,
        )

        val coalesced = coalesceHitomiBackupMangas(listOf(legacyFavorite, canonicalFavorite))

        assertEquals(1, coalesced.size)
        val merged = coalesced.single()
        assertTrue(merged.favorite)
        assertEquals(delegated, merged.source)
        assertEquals(canonical, merged.url)
        assertEquals(5L, merged.version)
        assertEquals(200L, merged.favoriteModifiedAt)
    }

    @Test
    fun `a legacy hitomi alias nonfavorite cannot unfavorite a canonical local favorite`() {
        val delegated = HitomiIdentity.SOURCE_IDS.first()
        val canonical = "https://hitomi.la/galleries/123.html"

        assertFalse(
            nonFavoriteUnfavoriteAllowed(
                remoteSource = HitomiIdentity.OLD_SOURCE_ID,
                remoteUrl = "/doujinshi/slug-123.html",
                localSource = delegated,
                localUrl = canonical,
                localFavorite = true,
            ),
        )
        assertFalse(
            nonFavoriteUnfavoriteAllowed(
                remoteSource = delegated,
                remoteUrl = "/manga/legacy-slug-123.html",
                localSource = delegated,
                localUrl = canonical,
                localFavorite = true,
            ),
        )
    }

    @Test
    fun `a canonical hitomi nonfavorite may unfavorite a canonical local favorite`() {
        val delegated = HitomiIdentity.SOURCE_IDS.first()
        val canonical = "https://hitomi.la/galleries/123.html"

        assertTrue(
            nonFavoriteUnfavoriteAllowed(
                remoteSource = delegated,
                remoteUrl = canonical,
                localSource = delegated,
                localUrl = canonical,
                localFavorite = true,
            ),
        )
        // A legacy local row is not a live canonical favorite, so its exact alias may unfavorite it.
        assertTrue(
            nonFavoriteUnfavoriteAllowed(
                remoteSource = HitomiIdentity.OLD_SOURCE_ID,
                remoteUrl = "/doujinshi/slug-123.html",
                localSource = HitomiIdentity.OLD_SOURCE_ID,
                localUrl = "/doujinshi/slug-123.html",
                localFavorite = true,
            ),
        )
    }

    @Test
    fun `non-hitomi unfavorite keeps its exact behavior`() {
        assertTrue(
            nonFavoriteUnfavoriteAllowed(
                remoteSource = 42L,
                remoteUrl = "/manga/1",
                localSource = 42L,
                localUrl = "/manga/1",
                localFavorite = true,
            ),
        )
        // A non-Hitomi source name that looks like a Hitomi URL is still not Hitomi.
        assertTrue(
            nonFavoriteUnfavoriteAllowed(
                remoteSource = 42L,
                remoteUrl = "/doujinshi/slug-123.html",
                localSource = 42L,
                localUrl = "/doujinshi/slug-123.html",
                localFavorite = true,
            ),
        )
    }

    // KUN <--
    @Test
    fun `updateNonFavorites does not unfavorite a canonical local favorite from a legacy alias`() = runBlocking {
        val delegated = HitomiIdentity.SOURCE_IDS.first()
        val canonical = "https://hitomi.la/galleries/123.html"
        val localFavorite = Manga.create().copy(
            id = 1L,
            source = delegated,
            url = canonical,
            favorite = true,
            dateAdded = Instant.fromEpochMilliseconds(1_000),
            favoriteModifiedAt = 100L,
            version = 2L,
        )
        val syncRepository = mockk<SyncRepository>()
        coEvery { syncRepository.getAllManga() } returns listOf(localFavorite)
        val mangaRestorer = mockk<MangaRestorer>(relaxed = true)
        val manager = syncManager(syncRepository, mangaRestorer)

        // The raw remote entry still carries the legacy alias, so its non-favorite cannot clear the
        // live canonical favorite even though the coalesced entry is canonical.
        val rawLegacy = BackupManga(
            source = HitomiIdentity.OLD_SOURCE_ID,
            url = "/doujinshi/slug-123.html",
            favorite = false,
            favoriteModifiedAt = 999L,
            version = 10L,
            lastModifiedAt = 200L,
        )
        val coalesced = BackupManga(
            source = delegated,
            url = canonical,
            favorite = false,
            favoriteModifiedAt = 999L,
            version = 10L,
            lastModifiedAt = 200L,
        )
        manager.updateNonFavorites(listOf(coalesced), listOf(rawLegacy))

        coVerify(exactly = 0) { mangaRestorer.updateManga(any()) }

        // A canonical raw entry is authoritative and does unfavorite a canonical favorite.
        val rawCanonical = BackupManga(
            source = delegated,
            url = canonical,
            favorite = false,
            favoriteModifiedAt = 999L,
            version = 10L,
            lastModifiedAt = 200L,
        )
        val coalescedCanonical = BackupManga(
            source = delegated,
            url = canonical,
            favorite = false,
            favoriteModifiedAt = 999L,
            version = 10L,
            lastModifiedAt = 200L,
        )
        manager.updateNonFavorites(listOf(coalescedCanonical), listOf(rawCanonical))

        coVerify(exactly = 1) {
            mangaRestorer.updateManga(match { it.id == 1L && !it.favorite })
        }
    }

    private fun syncManager(
        syncRepository: SyncRepository,
        mangaRestorer: MangaRestorer,
    ): SyncManager {
        val factory = mockk<BackupCreator.Factory>()
        every { factory.create(any()) } returns mockk(relaxed = true)
        return SyncManager(
            context = mockk(relaxed = true),
            syncRepository = syncRepository,
            chapterRepository = mockk(relaxed = true),
            historyRepository = mockk(relaxed = true),
            categoryRepository = mockk(relaxed = true),
            mangaRepository = mockk(relaxed = true),
            syncPreferences = SyncPreferences(InMemoryPreferenceStore()),
            getCategories = mockk(relaxed = true),
            pruneCategoryReferences = mockk(relaxed = true),
            downloadManager = mockk(relaxed = true),
            sourceManager = mockk(relaxed = true),
            savedSearchRepository = mockk(relaxed = true),
            sourceCategoryRepository = mockk(relaxed = true),
            backupCreatorFactory = factory,
            notifier = mockk(relaxed = true),
            restorer = mangaRestorer,
            pendingTombstones = mockk(relaxed = true),
            chapterActions = mockk(relaxed = true),
        )
    }
}
