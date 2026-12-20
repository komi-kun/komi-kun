package komikun.hitomi

import app.cash.sqldelight.async.coroutines.await
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.data.manga.MangaRepositoryImpl
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga

/**
 * Browse pages insert every new listing entry and subscribe a membership lookup per card. With a
 * large Hitomi library both paths must read bounded rows through the exact unique index and the
 * partial legacy-alias index, never a whole-source `SELECT *` scan.
 */
class HitomiBrowseQueryPerformanceTest {

    private val allSource = HitomiIdentity.SOURCE_IDS.first()
    private val enSource = HitomiIdentity.SOURCE_IDS[1]
    private val jvSource = HitomiIdentity.SOURCE_IDS[3]

    @Test
    fun `batched network page insert reads bounded rows and preserves hitomi alias promotion`() = runBlocking {
        val delegate = newDriver()
        try {
            val driver = RecordingSqlDriver(delegate)
            val database = DatabaseBindings.providesDatabase(driver)
            val repository = MangaRepositoryImpl(database)
            driver.seedCanonicalHitomiRows(1_200)
            driver.insertMangaRow(
                id = 5_000,
                sourceId = HitomiIdentity.OLD_SOURCE_ID,
                url = "/doujinshi/legacy-batch-20001.html",
                favoriteAt = 1_000,
                favoriteModifiedAt = 1_500,
                notes = "my notes",
            )
            driver.insertMangaRow(
                id = 5_001,
                sourceId = jvSource,
                url = "/imageset/legacy-jv-20002.html",
                favoriteAt = 1_000,
                favoriteModifiedAt = 1_500,
                notes = "jv notes",
            )
            driver.insertMangaRow(
                id = 5_002,
                sourceId = jvSource,
                url = "/doujinshi/legacy-jv-20003.html",
                favoriteAt = 1_000,
                favoriteModifiedAt = 1_500,
                notes = "jv notes",
            )

            val page = listOf(
                networkManga(HitomiIdentity.OLD_SOURCE_ID, "/manga/listing-20001.html"),
                networkManga(allSource, canonical(20002)),
                networkManga(jvSource, "/imageset/listing-20003.html"),
                networkManga(enSource, canonical(20004)),
                networkManga(HitomiIdentity.OLD_SOURCE_ID, canonical(20005)),
            )

            driver.queries.clear()
            val inserted = repository.insertNetworkManga(page, updateInfo = true)
            val selects = driver.selectQueries()

            inserted.size shouldBe 5
            // Pre-delegation legacy row promoted in place through the first delegated source.
            inserted[0].id shouldBe 5_000L
            inserted[0].source shouldBe allSource
            inserted[0].url shouldBe canonical(20001)
            inserted[0].favorite shouldBe true
            inserted[0].notes shouldBe "my notes"
            // The first delegated source must not promote another language's legacy row.
            assertNotEquals(5_001L, inserted[1].id)
            inserted[1].source shouldBe allSource
            inserted[1].url shouldBe canonical(20002)
            inserted[1].favorite shouldBe false
            driver.mangaRow(5_001).run {
                sourceId shouldBe jvSource
                url shouldBe "/imageset/legacy-jv-20002.html"
                favorite shouldBe true
            }
            // The language source promotes its own legacy row in place.
            inserted[2].id shouldBe 5_002L
            inserted[2].source shouldBe jvSource
            inserted[2].url shouldBe canonical(20003)
            inserted[2].favorite shouldBe true
            inserted[3].source shouldBe enSource
            inserted[3].url shouldBe canonical(20004)
            inserted[4].source shouldBe allSource
            inserted[4].url shouldBe canonical(20005)
            driver.scalarLong(
                "SELECT count(*) FROM manga WHERE source_id = $allSource AND remote_url = '${canonical(20001)}'",
            ) shouldBe 1L
            driver.scalarLong(
                "SELECT count(*) FROM manga WHERE source_id = $jvSource AND remote_url = '${canonical(20002)}'",
            ) shouldBe 0L
            driver.scalarLong("SELECT count(*) FROM manga") shouldBe 1_206L

            // One bounded exact-existence query per distinct page source (3), one legacy query, and
            // one indexed result read per inserted/updated entry (5).
            assertEquals(9, selects.size, "selects: ${selects.map { it.sql }}")
            assertEquals(
                3,
                selects.count {
                    it.sql.startsWith("SELECT remote_url FROM manga") && it.sql.contains("remote_url IN")
                },
                "exact existence must be batched per source",
            )
            val legacyQuery = selects.single { it.sql.contains("remote_url NOT GLOB") }
            assertEquals(5, selects.size - 3 - 1)
            assertTrue(
                selects.sumOf { it.rowsRead } <= 10,
                "expected bounded rows, read ${selects.map { it.sql to it.rowsRead }}",
            )
            assertTrue(
                selects.all { it.touchesRemoteUrl() },
                "unbounded source scan: ${selects.map { it.sql }}",
            )
            assertTrue(legacyQuery.sql.contains("source_id IN"))
            assertTrue(!legacyQuery.sql.contains("LIKE"))
        } finally {
            delegate.close()
        }
    }

    @Test
    fun `membership and exact lookups read bounded rows across canonical and legacy hitomi rows`() = runBlocking {
        val delegate = newDriver()
        try {
            val driver = RecordingSqlDriver(delegate)
            val database = DatabaseBindings.providesDatabase(driver)
            val repository = MangaRepositoryImpl(database)
            val getManga = GetManga(repository)
            driver.seedCanonicalHitomiRows(1_200)
            driver.insertMangaRow(6_000, enSource, canonical(30001))
            driver.insertMangaRow(6_001, enSource, canonical(30002))
            driver.insertMangaRow(
                id = 6_002,
                sourceId = enSource,
                url = canonical(30003),
                favoriteAt = 1_000,
                favoriteModifiedAt = 1_500,
            )
            driver.insertMangaRow(
                id = 5_000,
                sourceId = jvSource,
                url = "/imageset/legacy-browse-30001.html",
                favoriteAt = 1_000,
                favoriteModifiedAt = 1_500,
            )
            driver.insertMangaRow(
                id = 5_001,
                sourceId = enSource,
                url = "/doujinshi/legacy-browse-30002.html",
                favoriteAt = 1_000,
                favoriteModifiedAt = 1_500,
            )
            driver.insertMangaRow(7_000, OTHER_SOURCE_ID, "/other/exact-30001")

            // Family membership: indexed exact shadow + partial-index legacy favorite.
            driver.queries.clear()
            val membership = repository.getMembershipMangaByUrlAndSourceIds(
                canonical(30001),
                HitomiIdentity.SOURCE_IDS,
                preferredSourceId = enSource,
            )
            membership?.id shouldBe 5_000L
            membership?.source shouldBe jvSource
            membership?.favorite shouldBe true
            driver.assertBoundedQueries(expectedSelects = 2, maxRows = 3) { selects ->
                assertTrue(selects.any { it.sql.contains("remote_url = ?") && it.sql.contains("source_id IN") })
                assertTrue(selects.any { it.sql.contains("remote_url NOT GLOB") && it.sql.contains("lower(remote_url) LIKE") })
            }

            // Reactive membership path combines the same two bounded queries.
            driver.queries.clear()
            repository.getMembershipMangaByUrlAndSourceIdsAsFlow(
                canonical(30001),
                HitomiIdentity.SOURCE_IDS,
                preferredSourceId = enSource,
            ).first()?.id shouldBe 5_000L
            driver.assertBoundedQueries(expectedSelects = 2, maxRows = 3) { selects ->
                assertTrue(selects.all { it.touchesRemoteUrl() })
            }

            // Hide-in-library's per-card awaitForMembership and subscribeForMembership are bounded.
            driver.queries.clear()
            getManga.awaitForMembership(canonical(30001), enSource)?.id shouldBe 5_000L
            driver.assertBoundedQueries(expectedSelects = 2, maxRows = 3)
            driver.queries.clear()
            getManga.subscribeForMembership(canonical(30001), enSource).first()?.id shouldBe 5_000L
            driver.assertBoundedQueries(expectedSelects = 2, maxRows = 3)

            // Exact lookup: legacy favorite beats an exact canonical nonfavorite, still bounded.
            driver.queries.clear()
            val exactLegacy = repository.getMangaByUrlAndSourceId(canonical(30002), enSource)
            exactLegacy?.id shouldBe 5_001L
            exactLegacy?.favorite shouldBe true
            driver.assertBoundedQueries(expectedSelects = 2, maxRows = 3) { selects ->
                assertTrue(selects.any { it.sql.contains("remote_url = ?") })
                assertTrue(selects.any { it.sql.contains("remote_url NOT GLOB") })
            }

            // Exact flow mirrors suspend with the same bounded combined queries.
            driver.queries.clear()
            repository.getMangaByUrlAndSourceIdAsFlow(canonical(30002), enSource).first()?.id shouldBe 5_001L
            driver.assertBoundedQueries(expectedSelects = 2, maxRows = 3)

            // An exact favorite returns from the unique index alone in the suspend path.
            driver.queries.clear()
            val exactFavorite = repository.getMangaByUrlAndSourceId(canonical(30003), enSource)
            exactFavorite?.id shouldBe 6_002L
            exactFavorite?.favorite shouldBe true
            driver.assertBoundedQueries(expectedSelects = 1, maxRows = 2)

            // Non-Hitomi membership and exact lookups stay a single exact query.
            driver.queries.clear()
            repository.getMembershipMangaByUrlAndSourceIds(
                "/other/exact-30001",
                listOf(OTHER_SOURCE_ID),
                preferredSourceId = OTHER_SOURCE_ID,
            )?.id shouldBe 7_000L
            driver.assertBoundedQueries(expectedSelects = 1, maxRows = 2) { selects ->
                assertTrue(selects.single().sql.contains("remote_url = ?"))
            }
            driver.queries.clear()
            repository.getMangaByUrlAndSourceId("/other/exact-30001", OTHER_SOURCE_ID)?.id shouldBe 7_000L
            driver.assertBoundedQueries(expectedSelects = 1, maxRows = 2)
        } finally {
            delegate.close()
        }
    }

    private suspend fun newDriver(): SqlDriver =
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { Database.Schema.create(it).await() }

    private fun networkManga(sourceId: Long, url: String): Manga = Manga.create().copy(
        source = sourceId,
        url = url,
        favorite = false,
        initialized = true,
        ogTitle = "Fresh",
    )

    private fun canonical(id: Long): String = "https://hitomi.la/galleries/$id.html"

    private suspend fun SqlDriver.seedCanonicalHitomiRows(count: Int) {
        execute(null, "BEGIN TRANSACTION", 0).await()
        try {
            repeat(count) { index ->
                insertMangaRow(
                    id = index + 1L,
                    sourceId = HitomiIdentity.SOURCE_IDS[index % HitomiIdentity.SOURCE_IDS.size],
                    url = canonical(10_000L + index),
                )
            }
        } finally {
            execute(null, "COMMIT", 0).await()
        }
    }

    private suspend fun SqlDriver.insertMangaRow(
        id: Long,
        sourceId: Long,
        url: String,
        favoriteAt: Long? = null,
        favoriteModifiedAt: Long? = null,
        notes: String = "",
    ) {
        execute(
            null,
            """
            INSERT INTO manga(
                id, source_id, remote_url, remote_title, remote_status, remote_update_strategy,
                remote_memo, remote_alt_titles, remote_external_links, remote_extra_info,
                remote_trackers, remote_stats, user_favorite_at, user_notes, user_reader_flags,
                user_chapter_flags, state_chapter_fetch_interval, state_initialized,
                favorite_modified_at
            ) VALUES (
                $id, $sourceId, '${url.replace("'", "''")}', 'Title', 0, 0,
                CAST('{}' AS BLOB), '[]', '[]', '[]', '{}', '{}', ${favoriteAt ?: "NULL"},
                '${notes.replace("'", "''")}', 0, 0, 0, 1, ${favoriteModifiedAt ?: "NULL"}
            )
            """.trimIndent(),
            0,
        ).await()
    }

    private suspend fun SqlDriver.mangaRow(id: Long): MangaRow = executeQuery(
        null,
        "SELECT source_id, remote_url, user_favorite_at FROM manga WHERE id = $id",
        { cursor ->
            cursor.next()
            QueryResult.Value(
                MangaRow(
                    sourceId = cursor.getLong(0)!!,
                    url = cursor.getString(1)!!,
                    favorite = cursor.getLong(2) != null,
                ),
            )
        },
        0,
    ).value

    private fun SqlDriver.scalarLong(sql: String): Long? = executeQuery(
        null,
        sql,
        { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getLong(0) else null) },
        0,
    ).value

    private fun RecordingSqlDriver.assertBoundedQueries(
        expectedSelects: Int,
        maxRows: Int,
        extra: (List<RecordedQuery>) -> Unit = {},
    ) {
        val selects = selectQueries()
        assertEquals(expectedSelects, selects.size, "queries: ${selects.map { it.sql }}")
        assertEquals(0, selects.count { it.isFullSourceScan() }, "unbounded source scans: ${selects.map { it.sql }}")
        assertTrue(
            selects.all { it.touchesRemoteUrl() },
            "every query must filter remote_url: ${selects.map { it.sql }}",
        )
        val rows = selects.sumOf { it.rowsRead }
        assertTrue(rows <= maxRows, "read $rows rows (max $maxRows): ${selects.map { it.sql to it.rowsRead }}")
        extra(selects)
    }

    private data class MangaRow(
        val sourceId: Long,
        val url: String,
        val favorite: Boolean,
    )

    private class RecordingSqlDriver(private val delegate: SqlDriver) : SqlDriver by delegate {
        val queries = mutableListOf<RecordedQuery>()

        fun selectQueries(): List<RecordedQuery> =
            queries.filter { it.sql.trimStart().startsWith("SELECT", ignoreCase = true) }

        override fun <R> executeQuery(
            identifier: Int?,
            sql: String,
            mapper: (SqlCursor) -> QueryResult<R>,
            parameters: Int,
            binders: (SqlPreparedStatement.() -> Unit)?,
        ): QueryResult<R> {
            val record = RecordedQuery(sql, parameters)
            queries += record
            return delegate.executeQuery(
                identifier,
                sql,
                { cursor -> mapper(CountingCursor(cursor, record)) },
                parameters,
                binders,
            )
        }

        override fun execute(
            identifier: Int?,
            sql: String,
            parameters: Int,
            binders: (SqlPreparedStatement.() -> Unit)?,
        ): QueryResult<Long> {
            val record = RecordedQuery(sql, parameters)
            queries += record
            return delegate.execute(identifier, sql, parameters, binders)
        }
    }

    private class RecordedQuery(val sql: String, val parameterCount: Int) {
        var rowsRead: Int = 0

        fun whereClause(): String = sql.substringAfter("WHERE", "")

        fun touchesRemoteUrl(): Boolean = whereClause().contains("remote_url")

        fun isFullSourceScan(): Boolean {
            val where = whereClause()
            return !where.contains("remote_url") && where.contains("source_id")
        }
    }

    private class CountingCursor(
        private val delegate: SqlCursor,
        private val record: RecordedQuery,
    ) : SqlCursor by delegate {
        override fun next(): QueryResult<Boolean> {
            val result = delegate.next()
            if (result.value) record.rowsRead++
            return result
        }
    }

    private companion object {
        const val OTHER_SOURCE_ID = 100L
    }
}
