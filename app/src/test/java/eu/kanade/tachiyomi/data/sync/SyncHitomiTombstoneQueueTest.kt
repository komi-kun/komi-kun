package eu.kanade.tachiyomi.data.sync

import eu.kanade.domain.sync.SyncPreferences
import komikun.hitomi.HitomiIdentity
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore.InMemoryPreference
import tachiyomi.domain.manga.model.Manga

/**
 * The pending tombstone queues treat keys as opaque: nothing is normalized on read, an
 * acknowledgement is exact, and only a new local deletion materializes a legacy Hitomi row's
 * canonical alias alongside its raw key. Cancellation of a live local row removes both aliases so
 * no stale alias can tombstone something that was re-added.
 */
class SyncHitomiTombstoneQueueTest {

    private val delegated = HitomiIdentity.SOURCE_IDS.first()
    private val canonical123 = "https://hitomi.la/galleries/123.html"
    private val canonical456 = "https://hitomi.la/galleries/456.html"
    private val legacyManga123 = "${HitomiIdentity.OLD_SOURCE_ID}|/doujinshi/slug-123.html"
    private val legacyManga456 = "${HitomiIdentity.OLD_SOURCE_ID}|/manga/legacy-456.html"
    private val canonicalManga123 = "$delegated|$canonical123"
    private val legacyChapter = "$legacyManga123\u001f/m/ch1"
    private val canonicalChapter = "$canonicalManga123\u001f/m/ch1"
    private val nonHitomiChapter = "1|/m\u001f/m/ch1"

    private fun syncPreferences(
        chapterKeys: Set<String> = emptySet(),
        mangaKeys: Set<String> = emptySet(),
    ) = SyncPreferences(
        InMemoryPreferenceStore(
            sequenceOf(
                InMemoryPreference("sync_service", 1, 0),
                InMemoryPreference("__APP_STATE_sync_server_supports_v2", true, false),
                InMemoryPreference("__APP_STATE_sync_v2_probed_host", "https://sync.tachiyomi.org", ""),
                InMemoryPreference("sync_library_entries", true, true),
                InMemoryPreference("__APP_STATE_sync_pending_deleted_chapter_keys", chapterKeys, emptySet<String>()),
                InMemoryPreference("__APP_STATE_sync_pending_deleted_manga_keys", mangaKeys, emptySet<String>()),
            ),
        ),
    )

    @Test
    fun `reading the chapter queue does not normalize or rewrite stored keys`() {
        val timedLegacy = "@1700000000|$legacyChapter"
        val prefs = syncPreferences(chapterKeys = setOf(legacyChapter, timedLegacy, "garbage"))
        val stored = prefs.pendingDeletedChapterKeys.get()

        assertEquals(setOf(legacyChapter, "garbage"), prefs.pendingDeletedChapters())
        assertEquals(
            setOf(
                PendingChapterDeletion(legacyChapter, null),
                PendingChapterDeletion(legacyChapter, 1_700_000_000),
            ),
            prefs.pendingChapterDeletions().toSet(),
        )
        // Reading must leave the stored queue byte for byte as it was, legacy forms included.
        assertEquals(stored, prefs.pendingDeletedChapterKeys.get())
    }

    @Test
    fun `a canonical chapter acknowledgement does not remove a raw legacy entry`() {
        val prefs = syncPreferences(chapterKeys = setOf(legacyChapter, nonHitomiChapter))

        prefs.forgetDeletedChapters(listOf(canonicalChapter))
        assertEquals(setOf(legacyChapter, nonHitomiChapter), prefs.pendingDeletedChapterKeys.get())

        // Only the exact raw key removes it.
        prefs.forgetDeletedChapters(listOf(legacyChapter))
        assertEquals(setOf(nonHitomiChapter), prefs.pendingDeletedChapterKeys.get())
    }

    @Test
    fun `remembering a legacy chapter deletion queues both raw and canonical aliases with the same time`() {
        val prefs = syncPreferences()

        prefs.rememberDeletedChapters(listOf(PendingChapterDeletion(legacyChapter, 500)))

        assertEquals(
            setOf("@500|$legacyChapter", "@500|$canonicalChapter"),
            prefs.pendingDeletedChapterKeys.get(),
        )
        assertEquals(
            setOf(
                PendingChapterDeletion(legacyChapter, 500),
                PendingChapterDeletion(canonicalChapter, 500),
            ),
            prefs.pendingChapterDeletions().toSet(),
        )
    }

    @Test
    fun `remembering a canonical chapter row queues only its own key`() {
        val prefs = syncPreferences()

        prefs.rememberDeletedChapters(listOf(PendingChapterDeletion(canonicalChapter, 500)))

        assertEquals(setOf("@500|$canonicalChapter"), prefs.pendingDeletedChapterKeys.get())
    }

    @Test
    fun `the untimed chapter entry point still expands a legacy deletion alias`() {
        val prefs = syncPreferences()

        prefs.rememberDeletedChapters(listOf(legacyChapter))

        assertEquals(setOf(legacyChapter, canonicalChapter), prefs.pendingDeletedChapterKeys.get())
    }

    @Test
    fun `cancelling a re-added chapter removes both raw and canonical pending aliases`() {
        val prefs = syncPreferences()
        prefs.rememberDeletedChapters(listOf(PendingChapterDeletion(legacyChapter, 500)))

        prefs.cancelDeletedChapters(listOf(legacyChapter))

        assertTrue(prefs.pendingDeletedChapterKeys.get().isEmpty())
    }

    @Test
    fun `cancelling a chapter by its canonical key also removes the legacy alias`() {
        val prefs = syncPreferences()
        prefs.rememberDeletedChapters(listOf(PendingChapterDeletion(legacyChapter, 500)))

        prefs.cancelDeletedChapters(listOf(canonicalChapter))

        assertTrue(prefs.pendingDeletedChapterKeys.get().isEmpty())
    }

    @Test
    fun `reading the manga queue does not normalize or rewrite stored keys`() {
        val timedRaw = "@1700000000|$legacyManga123"
        val prefs = syncPreferences(mangaKeys = setOf(timedRaw, legacyManga456, "garbage"))
        val stored = prefs.pendingDeletedMangaKeys.get()

        assertEquals(
            setOf(
                PendingMangaDeletion(legacyManga123, 1_700_000_000),
                PendingMangaDeletion(legacyManga456, null),
            ),
            prefs.pendingMangaDeletions().toSet(),
        )
        assertEquals(stored, prefs.pendingDeletedMangaKeys.get())
    }

    @Test
    fun `manga acknowledgements are exact and leave canonical or legacy aliases alone`() {
        val timedRaw = "@1700000000|$legacyManga123"
        val prefs = syncPreferences(mangaKeys = setOf(timedRaw, legacyManga456))

        // A canonical key that was never queued acknowledges nothing.
        prefs.forgetDeletedManga(listOf(canonicalManga123))
        assertEquals(setOf(timedRaw, legacyManga456), prefs.pendingDeletedMangaKeys.get())

        // The exact raw key removes only its own entry.
        prefs.forgetDeletedManga(listOf(legacyManga123))
        assertEquals(setOf(legacyManga456), prefs.pendingDeletedMangaKeys.get())
    }

    @Test
    fun `remembering a legacy hitomi manga deletion queues both keys with the same time`() {
        val prefs = syncPreferences()

        prefs.rememberDeletedManga(listOf(PendingMangaDeletion(legacyManga123, 500)))

        assertEquals(
            setOf("@500|$legacyManga123", "@500|$canonicalManga123"),
            prefs.pendingDeletedMangaKeys.get(),
        )
        assertEquals(
            setOf(
                PendingMangaDeletion(legacyManga123, 500),
                PendingMangaDeletion(canonicalManga123, 500),
            ),
            prefs.pendingMangaDeletions().toSet(),
        )
    }

    @Test
    fun `a canonical hitomi manga deletion queues only the canonical key`() {
        val prefs = syncPreferences()

        prefs.rememberDeletedManga(listOf(PendingMangaDeletion(canonicalManga123, 500)))

        assertEquals(setOf("@500|$canonicalManga123"), prefs.pendingDeletedMangaKeys.get())
    }

    @Test
    fun `cancelling a re-added legacy manga removes both raw and canonical aliases`() {
        val prefs = syncPreferences()
        prefs.rememberDeletedManga(listOf(PendingMangaDeletion(legacyManga123, 500)))

        prefs.cancelDeletedManga(listOf(legacyManga123))

        assertTrue(prefs.pendingDeletedMangaKeys.get().isEmpty())
    }

    @Test
    fun `cancelling a manga by its canonical key also removes the legacy alias`() {
        val prefs = syncPreferences()
        prefs.rememberDeletedManga(listOf(PendingMangaDeletion(legacyManga123, 500)))

        prefs.cancelDeletedManga(listOf(canonicalManga123))

        assertTrue(prefs.pendingDeletedMangaKeys.get().isEmpty())
    }

    @Test
    fun `live manga rows cancel their raw and canonical queued tombstones and keep deleted ones`() {
        val liveRawTombstone = "@500|1|/live"
        val liveCanonicalTombstone = "@500|$delegated|$canonical456"
        val deletedTombstone = "@500|2|/deleted"
        val prefs = syncPreferences(
            mangaKeys = setOf(
                "@500|$legacyManga123",
                "@500|$canonicalManga123",
                liveRawTombstone,
                liveCanonicalTombstone,
                deletedTombstone,
                "garbage",
            ),
        )
        val liveManga = listOf(
            Manga.create().copy(source = HitomiIdentity.OLD_SOURCE_ID, url = "/doujinshi/slug-123.html"),
            Manga.create().copy(source = 1L, url = "/live"),
            Manga.create().copy(source = delegated, url = canonical456),
        )
        val liveKeys = liveMangaTombstoneKeys(liveManga)
        assertEquals(
            setOf(legacyManga123, "1|/live", "$delegated|$canonical456"),
            liveKeys.toSet(),
        )

        prefs.cancelDeletedManga(liveKeys)

        // Both Hitomi alias forms and the live non-Hitomi row are cancelled; deleted rows stay.
        assertEquals(setOf(deletedTombstone, "garbage"), prefs.pendingDeletedMangaKeys.get())
    }

    @Test
    fun `an untimed legacy entry stays readable as untimed`() {
        val prefs = syncPreferences(
            chapterKeys = setOf(legacyChapter),
            mangaKeys = setOf(legacyManga456),
        )

        assertEquals(
            listOf(PendingChapterDeletion(legacyChapter, null)),
            prefs.pendingChapterDeletions(),
        )
        assertEquals(
            listOf(PendingMangaDeletion(legacyManga456, null)),
            prefs.pendingMangaDeletions(),
        )
        assertNull(parsePendingMangaDeletion(canonical456))
    }
}
