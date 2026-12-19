package komikun.hitomi

import eu.kanade.domain.sync.SyncPreferences
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupHistory
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaRestorer
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.backup.model.RestoredManga
import tachiyomi.domain.backup.repository.RestoreRepository
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.manga.interactor.FetchInterval
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.source.service.SourceManager

class HitomiMangaRestorerCoalescingTest {

    @Test
    fun `manga restorer coalesces duplicate hitomi entries before forwarding`() = runTest {
        val delegated = HitomiIdentity.SOURCE_IDS.first()
        val canonical = "https://hitomi.la/galleries/123.html"
        val legacy = "/doujinshi/slug-123.html"
        val restoreRepository = mockk<RestoreRepository>(relaxed = true)
        val getCategories = mockk<GetCategories>()
        coEvery { getCategories.await() } returns emptyList()
        val fetchInterval = mockk<FetchInterval>(relaxed = true)
        val sourceManager = mockk<SourceManager>()
        coEvery { sourceManager.getOrStub(any()) } returns StubSource(1L, "en", "Source")
        val restorer = MangaRestorer(
            restoreRepository = restoreRepository,
            getCategories = getCategories,
            fetchInterval = fetchInterval,
            sourceManager = sourceManager,
            syncPreferences = SyncPreferences(InMemoryPreferenceStore()),
        )
        restorer.isSync = true

        val entriesSlot = slot<List<RestoredManga>>()
        coEvery {
            restoreRepository.restoreManga(
                capture(entriesSlot),
                isSync = true,
                restoreCategories = true,
                update = any(),
            )
        } returns Unit

        val complete = BackupManga(
            source = delegated,
            url = canonical,
            title = "Complete",
            favorite = true,
            favoriteModifiedAt = 200,
            dateAdded = 500,
            version = 5,
            lastModifiedAt = 100,
            chapters = listOf(
                BackupChapter(
                    url = "/c1",
                    name = "/c1",
                    read = true,
                    bookmark = true,
                    lastPageRead = 10,
                    version = 3,
                    lastModifiedAt = 30,
                ),
            ),
            history = listOf(BackupHistory(url = "/c1", lastRead = 1_000, readDuration = 60)),
        )
        val staleEmpty = BackupManga(
            source = HitomiIdentity.OLD_SOURCE_ID,
            url = legacy,
            title = "Stale",
            favorite = false,
            favoriteModifiedAt = 50,
            dateAdded = 0,
            version = 2,
            lastModifiedAt = 20,
            chapters = emptyList(),
            history = emptyList(),
        )

        restorer.restore(
            backupMangas = listOf(complete, staleEmpty),
            backupCategories = emptyList(),
        )

        val restored = entriesSlot.captured
        assertEquals(1, restored.size)
        val entry = restored.single()
        assertEquals(delegated, entry.manga.source)
        assertEquals(canonical, entry.manga.url)
        assertTrue(entry.manga.favorite)
        assertEquals(listOf("/c1"), entry.chapters.map { it.url })
        assertTrue(entry.chapters.single().read)
        assertTrue(entry.chapters.single().bookmark)
        assertEquals(10, entry.chapters.single().lastPageRead)
        assertEquals(1_000L, entry.history.single().readAt?.toEpochMilliseconds())
        assertEquals(60L, entry.history.single().readDuration)
    }

    @Test
    fun `manga restorer preserves a winning history tombstone over a stale duplicate live read`() = runTest {
        val delegated = HitomiIdentity.SOURCE_IDS.first()
        val canonical = "https://hitomi.la/galleries/123.html"
        val legacy = "/doujinshi/slug-123.html"
        val restoreRepository = mockk<RestoreRepository>(relaxed = true)
        val getCategories = mockk<GetCategories>()
        coEvery { getCategories.await() } returns emptyList()
        val fetchInterval = mockk<FetchInterval>(relaxed = true)
        val sourceManager = mockk<SourceManager>()
        coEvery { sourceManager.getOrStub(any()) } returns StubSource(1L, "en", "Source")
        val restorer = MangaRestorer(
            restoreRepository = restoreRepository,
            getCategories = getCategories,
            fetchInterval = fetchInterval,
            sourceManager = sourceManager,
            syncPreferences = SyncPreferences(InMemoryPreferenceStore()),
        )
        restorer.isSync = true

        val entriesSlot = slot<List<RestoredManga>>()
        coEvery {
            restoreRepository.restoreManga(
                capture(entriesSlot),
                isSync = true,
                restoreCategories = true,
                update = any(),
            )
        } returns Unit

        val winner = BackupManga(
            source = delegated,
            url = canonical,
            title = "Winner tombstone",
            favorite = true,
            version = 5,
            lastModifiedAt = 100,
            history = listOf(BackupHistory(url = "/h1", lastRead = 0, readDuration = 5)),
        )
        val stale = BackupManga(
            source = HitomiIdentity.OLD_SOURCE_ID,
            url = legacy,
            title = "Stale live",
            favorite = false,
            version = 2,
            lastModifiedAt = 20,
            history = listOf(BackupHistory(url = "/h1", lastRead = 1_000, readDuration = 60)),
        )

        restorer.restore(
            backupMangas = listOf(stale, winner),
            backupCategories = emptyList(),
        )

        val restored = entriesSlot.captured.single()
        assertEquals(delegated, restored.manga.source)
        assertEquals(canonical, restored.manga.url)
        val history = restored.history.single()
        assertEquals("/h1", history.chapterUrl)
        // The winning entry removed this history entry; the stale live read must not resurrect it.
        assertNull(history.readAt)
        assertEquals(5L, history.readDuration)
    }

    @Test
    fun `restore cancels queued raw and canonical Hitomi chapter tombstones for restored chapters`() = runTest {
        val delegated = HitomiIdentity.SOURCE_IDS.first()
        val canonical = "https://hitomi.la/galleries/123.html"
        val legacy = "/doujinshi/slug-123.html"
        val legacyChapter = "${HitomiIdentity.OLD_SOURCE_ID}|$legacy\u001f/ch1"
        val canonicalChapter = "$delegated|$canonical\u001f/ch1"
        val unrelated = "1|/other\u001f/ch1"
        val prefs = SyncPreferences(InMemoryPreferenceStore())
        prefs.pendingDeletedChapterKeys.set(
            setOf("@500|$legacyChapter", "@500|$canonicalChapter", "@500|$unrelated"),
        )
        val restoreRepository = mockk<RestoreRepository>(relaxed = true)
        val getCategories = mockk<GetCategories>()
        coEvery { getCategories.await() } returns emptyList()
        val fetchInterval = mockk<FetchInterval>(relaxed = true)
        val sourceManager = mockk<SourceManager>()
        coEvery { sourceManager.getOrStub(any()) } returns StubSource(1L, "en", "Source")
        val restorer = MangaRestorer(
            restoreRepository = restoreRepository,
            getCategories = getCategories,
            fetchInterval = fetchInterval,
            sourceManager = sourceManager,
            syncPreferences = prefs,
        )
        restorer.isSync = true
        coEvery {
            restoreRepository.restoreManga(
                any(),
                isSync = true,
                restoreCategories = true,
                update = any(),
            )
        } returns Unit

        restorer.restore(
            backupMangas = listOf(
                BackupManga(
                    source = delegated,
                    url = canonical,
                    title = "Restored",
                    chapters = listOf(BackupChapter(url = "/ch1", name = "/ch1")),
                ),
            ),
            backupCategories = emptyList(),
        )

        // Both aliases of the restored chapter's queued tombstone are gone; the unrelated entry stays.
        assertEquals(setOf("@500|$unrelated"), prefs.pendingDeletedChapterKeys.get())
    }
}
