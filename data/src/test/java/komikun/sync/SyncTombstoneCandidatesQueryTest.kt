package komikun.sync

import app.cash.sqldelight.async.coroutines.await
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import komikun.hitomi.HitomiIdentity
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.data.chapter.ChapterRepositoryImpl
import tachiyomi.data.sync.SyncRepositoryImpl
import tachiyomi.domain.chapter.model.Chapter
import kotlin.time.Instant

class SyncTombstoneCandidatesQueryTest {

    private val delegated = HitomiIdentity.SOURCE_IDS.first()
    private val canonical = "https://hitomi.la/galleries/123.html"
    private val legacy = "/doujinshi/slug-123.html"

    @Test
    fun `manga candidate lookup returns only rows matching the normalized pending identity`() = runBlocking {
        val driver = newDriver()
        try {
            val database = DatabaseBindings.providesDatabase(driver)
            driver.insertManga(1L, delegated, canonical, lastModifiedAt = 800L)
            driver.insertManga(2L, HitomiIdentity.OLD_SOURCE_ID, legacy, lastModifiedAt = 700L)
            driver.insertManga(3L, delegated, "https://hitomi.la/galleries/999.html", lastModifiedAt = 900L)
            driver.insertManga(4L, 42L, "/x", lastModifiedAt = 600L)
            val repository = SyncRepositoryImpl(database)

            val candidates = repository.getMangaTombstoneCandidates(
                listOf(TombstoneIdentity(HitomiIdentity.OLD_SOURCE_ID, legacy)),
            )

            // Both the canonical row and the legacy alias share the pending gallery identity; the
            // unrelated gallery and non-Hitomi row are never returned.
            assertEquals(setOf(1L, 2L), candidates.map { it.id }.toSet())
            assertEquals(800L, candidates.single { it.id == 1L }.lastModifiedAt)
            assertEquals(700L, candidates.single { it.id == 2L }.lastModifiedAt)
            assertEquals(
                setOf(delegated to canonical),
                candidates.map { HitomiIdentity.normalizeIdentity(it.sourceId, it.url) }.toSet(),
            )

            val nonHitomi = repository.getMangaTombstoneCandidates(listOf(TombstoneIdentity(42L, "/x")))
            assertEquals(listOf(4L), nonHitomi.map { it.id })

            assertTrue(repository.getMangaTombstoneCandidates(emptyList()).isEmpty())
            assertTrue(
                repository.getMangaTombstoneCandidates(listOf(TombstoneIdentity(42L, "/missing"))).isEmpty(),
            )
        } finally {
            driver.close()
        }
    }

    @Test
    fun `chapter candidate lookup is bounded to candidate manga ids and pending urls`() = runBlocking {
        val driver = newDriver()
        try {
            val database = DatabaseBindings.providesDatabase(driver)
            driver.insertManga(1L, delegated, canonical, lastModifiedAt = 800L)
            driver.insertManga(2L, delegated, "https://hitomi.la/galleries/999.html", lastModifiedAt = 900L)
            val chapterRepository = ChapterRepositoryImpl(database)
            chapterRepository.addAll(
                listOf(
                    chapter(1L, "/c1", 555L),
                    chapter(1L, "/c2", 556L),
                    chapter(2L, "/c1", 777L),
                ),
            )

            val candidates = chapterRepository.getChapterTombstoneCandidates(
                mangaIds = listOf(1L),
                chapterUrls = listOf("/c1", "/c2", "/c3"),
            )

            // Only manga 1's rows whose URL is one of the pending chapter URLs are selected.
            assertEquals(setOf(1L to "/c1", 1L to "/c2"), candidates.map { it.mangaId to it.url }.toSet())
            assertEquals(555L, candidates.single { it.url == "/c1" }.lastModifiedAt)

            val narrowed = chapterRepository.getChapterTombstoneCandidates(
                mangaIds = listOf(1L),
                chapterUrls = listOf("/c1"),
            )
            assertEquals(listOf(1L to "/c1"), narrowed.map { it.mangaId to it.url })

            assertTrue(chapterRepository.getChapterTombstoneCandidates(emptyList(), listOf("/c1")).isEmpty())
            assertTrue(chapterRepository.getChapterTombstoneCandidates(listOf(1L), emptyList()).isEmpty())
        } finally {
            driver.close()
        }
    }

    private fun chapter(mangaId: Long, url: String, lastModifiedAt: Long) = Chapter.create().copy(
        mangaId = mangaId,
        url = url,
        name = url,
        dateFetch = Instant.fromEpochMilliseconds(1_000),
        lastModifiedAt = lastModifiedAt,
    )

    private suspend fun newDriver(): SqlDriver =
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { Database.Schema.create(it).await() }

    private suspend fun SqlDriver.insertManga(
        id: Long,
        sourceId: Long,
        url: String,
        lastModifiedAt: Long,
    ) {
        execute(
            null,
            """
            INSERT INTO manga(
                id, source_id, remote_url, remote_title, remote_status, remote_update_strategy,
                remote_memo, user_notes, user_reader_flags, user_chapter_flags,
                state_chapter_fetch_interval, state_initialized, remote_cover,
                state_cover_last_modified, last_modified_at, version, is_syncing,
                user_favorite_at, favorite_modified_at, remote_alt_titles, remote_external_links,
                remote_extra_info, remote_trackers, remote_stats) VALUES (
                $id, $sourceId, '$url', 'Title', 0, 0,
                '{}', '', 0, 0,
                0, 1, NULL,
                123, $lastModifiedAt, 1, 0,
                1000, 500, '[]', '[]', '[]', '{}', '{}')
            """.trimIndent(),
            0,
        ).await()
    }
}
