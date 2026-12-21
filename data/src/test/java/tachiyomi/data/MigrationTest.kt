package tachiyomi.data

import app.cash.sqldelight.async.coroutines.await
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import exh.metadata.metadata.base.RaisedTag
import exh.metadata.metadata.base.RaisedTitle
import exh.metadata.metadata.syMetadata
import exh.metadata.metadata.syMetadataTagsTitles
import io.kotest.matchers.shouldBe
import komikun.download.PendingDownloadDeletion
import komikun.download.PendingDownloadDeletionRepositoryImpl
import komikun.hitomi.HitomiIdentity
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import tachiyomi.data.manga.MangaMapper
import tachiyomi.data.manga.MangaRepositoryImpl
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlin.time.Instant

/**
 * Guards the destructive schema rework: the migration from the pre-rework schema (version 49, snapshot
 * in `src/main/sqldelight/49.db`) must keep SyncYomi's version/is_syncing/last_modified_at columns and
 * triggers, keep Komikku's extra tables, and carry representative rows across.
 *
 * The seed deliberately contains the shapes that used to break the duplicate-manga merge: a removed
 * member that owns a chapter with history, a `merged` row that references the removed member, and
 * members of the same group sharing a category with different timestamps.
 */
class MigrationTest {

    @Test
    fun `migration from version 49 preserves SyncYomi columns, triggers and rows`() {
        runBlocking {
            val dbFile = Files.createTempFile("komikku-migration-test", ".db")
            Files.copy(Path.of("src/main/sqldelight/49.db"), dbFile, REPLACE_EXISTING)
            val driver = JdbcSqliteDriver("jdbc:sqlite:$dbFile")
            try {
                populateOldSchema(driver)

                Database.Schema.migrate(driver, 49L, Database.Schema.version).await()

                // SyncYomi columns survive on the renamed tables
                driver.columnCount("manga", "version") shouldBe 1
                driver.columnCount("manga", "is_syncing") shouldBe 1
                driver.columnCount("manga", "last_modified_at") shouldBe 1
                driver.columnCount("chapter", "version") shouldBe 1
                driver.columnCount("chapter", "is_syncing") shouldBe 1
                driver.columnCount("chapter", "last_modified_at") shouldBe 1
                driver.columnCount("category", "version") shouldBe 1
                driver.columnCount("category", "is_syncing") shouldBe 1
                driver.columnCount("category", "last_modified_at") shouldBe 1
                driver.columnCount("manga_category", "last_modified_at") shouldBe 1

                // SyncYomi triggers survive
                driver.triggerExists("update_last_modified_at_mangas") shouldBe true
                driver.triggerExists("update_manga_version") shouldBe true
                val versionTrigger = driver.scalarString(
                    "SELECT sql FROM sqlite_master WHERE type = 'trigger' AND name = 'update_manga_version'",
                )
                versionTrigger?.contains("remote_cover") shouldBe false
                versionTrigger?.contains("new.is_syncing = 0") shouldBe true
                driver.triggerExists("update_last_modified_at_chapters") shouldBe true
                driver.triggerExists("update_chapter_and_manga_version") shouldBe true
                driver.triggerExists("update_category_version") shouldBe true
                driver.triggerExists("insert_category_uid") shouldBe true

                // Komikku/SY extra tables survive
                // KUN -->
                // `merged` was split into `merge` + `merged_entry` by 61.sqm.
                driver.tableExists("merged") shouldBe false
                driver.tableExists("merge") shouldBe true
                driver.tableExists("merged_entry") shouldBe true
                // KUN <--
                // KUN -->
                // 71.sqm folds SY metadata into `manga.remote_memo` and drops these tables.
                driver.tableExists("search_metadata") shouldBe false
                driver.tableExists("search_tags") shouldBe false
                driver.tableExists("search_titles") shouldBe false
                // KUN <--
                driver.tableExists("libraryUpdateError") shouldBe true
                driver.tableExists("saved_search") shouldBe true
                driver.tableExists("feed_saved_search") shouldBe true

                // The merge scratch tables are TEMP and never leak into the persisted schema
                driver.tableExists("duplicate_mangas") shouldBe false
                driver.tableExists("duplicate_chapters") shouldBe false
                driver.tableExists("duplicate_tracks") shouldBe false

                // The rebuilt views survive
                driver.viewExists("historyView") shouldBe true
                driver.viewExists("libraryView") shouldBe true
                driver.viewExists("updatesView") shouldBe true
                driver.viewExists("libraryUpdateErrorView") shouldBe true

                // The user's edited details live on the manga row (SY 992d7972f7)
                driver.columnCount("manga", "user_title") shouldBe 1
                driver.columnCount("manga", "user_author") shouldBe 1
                driver.columnCount("manga", "user_artist") shouldBe 1
                driver.columnCount("manga", "user_thumbnail_url") shouldBe 1
                driver.columnCount("manga", "user_description") shouldBe 1
                driver.columnCount("manga", "user_genre") shouldBe 1
                driver.columnCount("manga", "user_status") shouldBe 1

                // The explicitly-columned views were recreated with the new columns
                driver.columnCount("updatesView", "userTitle") shouldBe 1
                driver.columnCount("updatesView", "userThumbnailUrl") shouldBe 1
                driver.columnCount("historyView", "userTitle") shouldBe 1
                driver.columnCount("historyView", "userThumbnailUrl") shouldBe 1
                driver.columnCount("libraryView", "user_title") shouldBe 1

                // Manga rows survive (the triplicate group merged into the favorite entry, Manga B kept)
                driver.scalarLong("SELECT count(*) FROM manga") shouldBe 2
                driver.scalarLong("SELECT user_favorite_at FROM manga WHERE id = 1") shouldBe 1000
                driver.scalarLong("SELECT version FROM manga WHERE id = 1") shouldBe 3
                driver.scalarLong("SELECT last_modified_at FROM manga WHERE id = 1") shouldBe 700
                driver.scalarLong("SELECT count(*) FROM manga WHERE id = 2") shouldBe 1

                // The removed members' chapters were re-pointed onto the survivor before the copy
                driver.scalarLong("SELECT count(*) FROM chapter") shouldBe 3
                driver.scalarLong("SELECT count(*) FROM chapter WHERE manga_id != 1") shouldBe 0
                driver.scalarLong("SELECT version FROM chapter WHERE id = 1") shouldBe 2

                // History follows its chapter, so the removed members' history survives too
                driver.scalarLong("SELECT count(*) FROM history") shouldBe 3
                driver.scalarLong("SELECT count(*) FROM history WHERE manga_id != 1") shouldBe 0
                driver.scalarLong("SELECT read_at FROM history WHERE id = 1") shouldBe 111
                driver.scalarLong("SELECT read_duration FROM history WHERE id = 1") shouldBe 222
                driver.scalarLong("SELECT read_at FROM history WHERE id = 2") shouldBe 333
                // KUN -->
                // The history tombstone queue is a table of its own (65.sqm): an existing reset row
                // is not queued for one, so "clear database" still drops it. The queue columns on
                // `history` stay behind, unwritten, because two views block the rebuild that would
                // drop them.
                driver.columnCount("history", "pending_deletion") shouldBe 1
                driver.scalarLong("SELECT count(*) FROM history WHERE pending_deletion = 1") shouldBe 0
                driver.scalarLong("SELECT count(*) FROM pending_history_deletion") shouldBe 0
                // KUN <--

                // Track, category and extras carry over
                driver.scalarLong("SELECT count(*) FROM manga_track") shouldBe 1
                driver.scalarLong("SELECT tracker_id FROM manga_track WHERE id = 1") shouldBe 2
                driver.scalarLong("SELECT count(*) FROM category") shouldBe 2
                driver.scalarLong("SELECT last_modified_at FROM category WHERE id = 1") shouldBe 1234

                // Members sharing a category collapse into one row; the newest timestamp wins
                driver.scalarLong("SELECT count(*) FROM manga_category") shouldBe 1
                driver.scalarLong("SELECT manga_id FROM manga_category") shouldBe 1
                driver.scalarLong("SELECT category_id FROM manga_category") shouldBe 1
                driver.scalarLong("SELECT last_modified_at FROM manga_category") shouldBe 999

                // The entry that referenced a removed member follows it onto the survivor
                // KUN -->
                // The split keeps one `merge` row per merge and one `merged_entry` row per child.
                driver.scalarLong("SELECT count(*) FROM merge") shouldBe 2
                driver.scalarLong("SELECT count(*) FROM merged_entry") shouldBe 2
                driver.scalarLong("SELECT manga_id FROM merged_entry WHERE _id = 1") shouldBe 1
                driver.scalarLong("SELECT merge_id FROM merged_entry WHERE _id = 1") shouldBe 2
                driver.scalarLong("SELECT manga_id FROM merged_entry WHERE _id = 2") shouldBe 2
                driver.scalarLong("SELECT merge_id FROM merged_entry WHERE _id = 2") shouldBe 1
                // No `manga_source = 6969` self-reference in this seed, so there is no sort mode and
                // no info entry to carry over.
                driver.scalarLong("SELECT chapter_sort_mode FROM merge WHERE manga_id = 2") shouldBe 0
                driver.scalarLong("SELECT count(*) FROM merge WHERE info_manga_id IS NOT NULL") shouldBe 0
                // KUN <--

                // KUN -->
                // The unique-keyed extras collapse onto the surviving entry before the re-point, then
                // 71.sqm folds them into that entry's memo as `tachiyomi.sy.metadata`.
                // The best-ranked member that had a row (manga 3) is the one that survives.
                driver.scalarString(
                    "SELECT json_extract(remote_memo, '$.\"tachiyomi.sy.metadata\".uploader') FROM manga WHERE id = 1",
                ) shouldBe "up3"
                driver.scalarString(
                    "SELECT json_extract(remote_memo, '$.\"tachiyomi.sy.metadata\".gId') FROM manga WHERE id = 1",
                ) shouldBe "idx3"
                driver.scalarLong(
                    "SELECT json_extract(remote_memo, '$.\"tachiyomi.sy.metadata\".version') FROM manga WHERE id = 1",
                ) shouldBe 1
                driver.scalarLong(
                    "SELECT json_array_length(remote_memo, '$.\"tachiyomi.sy.metadata\".tags') FROM manga WHERE id = 1",
                ) shouldBe 1
                driver.scalarString(
                    "SELECT json_extract(remote_memo, '$.\"tachiyomi.sy.metadata\".tags[0].name') FROM manga WHERE id = 1",
                ) shouldBe "tag"
                driver.scalarLong(
                    "SELECT json_array_length(remote_memo, '$.\"tachiyomi.sy.metadata\".titles') FROM manga WHERE id = 1",
                ) shouldBe 1
                driver.scalarString(
                    "SELECT json_extract(remote_memo, '$.\"tachiyomi.sy.metadata\".titles[0].title') FROM manga WHERE id = 1",
                ) shouldBe "Alt"
                // KUN <--
                driver.scalarLong("SELECT count(*) FROM libraryUpdateError") shouldBe 1
                driver.scalarLong("SELECT manga_id FROM libraryUpdateError") shouldBe 1

                // The non-unique extras are re-pointed rather than duplicated
                driver.scalarLong("SELECT count(*) FROM excluded_scanlator") shouldBe 1
                driver.scalarLong("SELECT manga_id FROM excluded_scanlator") shouldBe 1
                driver.scalarLong("SELECT count(*) FROM source") shouldBe 1

                // Nothing points at a row that the merge removed
                driver.foreignKeyViolations() shouldBe 0
                driver.scalarLong(
                    "SELECT count(*) FROM libraryUpdateError WHERE manga_id NOT IN (SELECT id FROM manga)",
                ) shouldBe 0

                // The recreated SyncYomi trigger still stamps last_modified_at on update
                driver.execute(null, "UPDATE manga SET remote_description = 'changed' WHERE id = 1", 0).await()
                ((driver.scalarLong("SELECT last_modified_at FROM manga WHERE id = 1") ?: 0) > 0) shouldBe true
                (driver.scalarLong("SELECT version FROM manga WHERE id = 1") ?: 0) shouldBe 4

                // A raw cover-only change must NOT bump version: routine CDN URL churn would
                // otherwise inflate versions and overwrite genuine edits on other devices.
                val coverLastModifiedBefore =
                    driver.scalarLong("SELECT state_cover_last_modified FROM manga WHERE id = 1")
                driver.execute(null, "UPDATE manga SET remote_cover = 'https://new-cover' WHERE id = 1", 0).await()
                (driver.scalarLong("SELECT version FROM manga WHERE id = 1") ?: 0) shouldBe 4
                driver.scalarLong("SELECT state_cover_last_modified FROM manga WHERE id = 1") shouldBe
                    coverLastModifiedBefore

                // The stale-cover recovery path bumps version explicitly exactly once, so the new
                // URL still wins version-based reconciliation, while the local Coil timestamp
                // stays untouched.
                val currentCover = driver.scalarString("SELECT remote_cover FROM manga WHERE id = 1")!!
                MangaRepositoryImpl(DatabaseBindings.providesDatabase(driver))
                    .updateCover(1, currentCover, "https://recovered-cover") shouldBe true
                (driver.scalarLong("SELECT version FROM manga WHERE id = 1") ?: 0) shouldBe 5
                driver.scalarString("SELECT remote_cover FROM manga WHERE id = 1") shouldBe
                    "https://recovered-cover"
                driver.scalarLong("SELECT state_cover_last_modified FROM manga WHERE id = 1") shouldBe
                    coverLastModifiedBefore

                // An unrelated update keeps the version unchanged.
                driver.execute(null, "UPDATE manga SET remote_title = 'renamed' WHERE id = 1", 0).await()
                (driver.scalarLong("SELECT version FROM manga WHERE id = 1") ?: 0) shouldBe 5

                // The upgraded rows can hold the user's edited details, and the recreated views
                // expose them next to the source values.
                driver.execute(null, "UPDATE manga SET user_title = 'Edited' WHERE id = 1", 0).await()
                driver.scalarString("SELECT user_title FROM manga WHERE id = 1") shouldBe "Edited"
                driver.scalarString("SELECT remote_title FROM manga WHERE id = 1") shouldBe "renamed"
                driver.scalarString("SELECT userTitle FROM historyView WHERE mangaId = 1 LIMIT 1") shouldBe
                    "Edited"
                // A custom-info edit is not a whole-row edit: the version must not move.
                (driver.scalarLong("SELECT version FROM manga WHERE id = 1") ?: 0) shouldBe 5
            } finally {
                driver.close()
            }
        }
    }

    /**
     * The pre-split `merged` table was keyed on `_id` alone, so one child could be listed twice under
     * the same merge entry. The split's `merged_entry` has `UNIQUE(merge_id, manga_id)`, which turned
     * such a pair into an aborted upgrade (SY 9955747216).
     */
    @Test
    fun `migration from version 49 keeps one merged_entry per merge and manga pair`() {
        runBlocking {
            val dbFile = Files.createTempFile("komikku-migration-merged-entry-test", ".db")
            Files.copy(Path.of("src/main/sqldelight/49.db"), dbFile, REPLACE_EXISTING)
            val driver = JdbcSqliteDriver("jdbc:sqlite:$dbFile")
            try {
                populateOldSchema(driver)
                // A merge parent and its child, neither a duplicate of anything in the seed, so the
                // group merge cannot collapse the pair on its own.
                driver.execute(
                    null,
                    "INSERT INTO mangas(_id,source,url,title,status,favorite,initialized,viewer,chapter_flags,cover_last_modified,date_added) " +
                        "VALUES (50,6969,'https://merge50','Merge 50',0,1,1,0,0,0,1100)," +
                        "(51,100,'https://child51','Child 51',0,1,1,0,0,0,1101)",
                    0,
                ).await()
                // The same pair twice, with different entry settings: `_id` 10 is the older row.
                driver.execute(
                    null,
                    "INSERT INTO merged(_id,info_manga,get_chapter_updates,chapter_sort_mode,chapter_priority,download_chapters,merge_id,merge_url,manga_id,manga_url,manga_source) " +
                        "VALUES (10,0,1,0,5,0,50,'https://merge50',51,'https://child51',100)," +
                        "(11,0,0,0,9,1,50,'https://merge50',51,'https://child51',100)",
                    0,
                ).await()

                Database.Schema.migrate(driver, 49L, Database.Schema.version).await()

                // The upgrade completes and keeps exactly one row for the duplicated pair
                driver.scalarLong("SELECT count(*) FROM merged_entry WHERE merge_id = 50 AND manga_id = 51") shouldBe 1
                // ... the one from the lowest `_id`, carrying that row's own entry settings (the new
                // table allocates fresh ids, so `_id` itself cannot be checked here)
                driver.scalarLong("SELECT chapter_priority FROM merged_entry WHERE merge_id = 50 AND manga_id = 51") shouldBe 5
                driver.scalarLong("SELECT download_chapters FROM merged_entry WHERE merge_id = 50 AND manga_id = 51") shouldBe 0
                // The merge row itself is still built from the pair's merge id
                driver.scalarLong("SELECT count(*) FROM merge WHERE manga_id = 50") shouldBe 1
                driver.foreignKeyViolations() shouldBe 0
            } finally {
                driver.close()
            }
        }
    }

    // KUN -->
    /**
     * Migration from version 49 for a pre-split merge.
     *
     * The `merged` self-reference (`manga_source = 6969`) carried the merge-level chapter-sort mode
     * and the info flag; `61.sqm` moves both to the `merge` row and must not keep the self-reference
     * as a child entry — the new `merged_entry` has no such row on a live database either, and the
     * restore path refuses to create one.
     */
    @Test
    fun `migration from version 49 carries the self-reference settings to the merge row`() {
        runBlocking {
            val dbFile = Files.createTempFile("komikku-migration-merge-settings-test", ".db")
            Files.copy(Path.of("src/main/sqldelight/49.db"), dbFile, REPLACE_EXISTING)
            val driver = JdbcSqliteDriver("jdbc:sqlite:$dbFile")
            try {
                populateOldSchema(driver)
                // A merge parent with two children and the legacy self-reference row.
                driver.execute(
                    null,
                    "INSERT INTO mangas(_id,source,url,title,status,favorite,initialized,viewer,chapter_flags,cover_last_modified,date_added) " +
                        "VALUES (60,6969,'https://merge60','Merge 60',0,1,1,0,0,0,1200)," +
                        "(61,100,'https://child61','Child 61',0,1,1,0,0,0,1201)," +
                        "(62,100,'https://child62','Child 62',0,1,1,0,0,0,1202)",
                    0,
                ).await()
                driver.execute(
                    null,
                    "INSERT INTO merged(_id,info_manga,get_chapter_updates,chapter_sort_mode,chapter_priority,download_chapters,merge_id,merge_url,manga_id,manga_url,manga_source) " +
                        // The self-reference: the only row that carries the sort mode.
                        "VALUES (20,0,0,2,0,0,60,'https://merge60',60,'https://merge60',6969)," +
                        // The info entry is a child row, flagged here.
                        "(21,1,1,0,1,0,60,'https://merge60',61,'https://child61',100)," +
                        "(22,0,1,0,2,0,60,'https://merge60',62,'https://child62',100)",
                    0,
                ).await()

                Database.Schema.migrate(driver, 49L, Database.Schema.version).await()

                // The merge-level settings moved off the self-reference onto the merge row.
                driver.scalarLong("SELECT chapter_sort_mode FROM merge WHERE manga_id = 60") shouldBe 2
                driver.scalarLong("SELECT info_manga_id FROM merge WHERE manga_id = 60") shouldBe 61
                // Both children survive as entries...
                driver.scalarLong("SELECT count(*) FROM merged_entry WHERE merge_id = 60") shouldBe 2
                driver.scalarLong(
                    "SELECT count(*) FROM merged_entry WHERE merge_id = 60 AND manga_id IN (61, 62)",
                ) shouldBe 2
                // ...and the self-reference is not one of them: no merge lists itself.
                driver.scalarLong("SELECT count(*) FROM merged_entry WHERE merge_id = 60 AND manga_id = 60") shouldBe 0
                driver.scalarLong("SELECT count(*) FROM merged_entry WHERE merge_id = manga_id") shouldBe 0
                driver.foreignKeyViolations() shouldBe 0
            } finally {
                driver.close()
            }
        }
    }

    /**
     * `read_at = 0` was written by the restore path after `53.sqm` had already run, so only a later
     * migration can reach those rows: it starts from version 62 so the seed rows (already nulled by
     * `53.sqm`) prove nothing here.
     */
    @Test
    fun `migration from version 62 nulls zero read dates and keeps the rest of the row`() {
        runBlocking {
            val dbFile = Files.createTempFile("komikku-migration-history-read-at-test", ".db")
            Files.copy(Path.of("src/main/sqldelight/49.db"), dbFile, REPLACE_EXISTING)
            val driver = JdbcSqliteDriver("jdbc:sqlite:$dbFile")
            try {
                populateOldSchema(driver)
                Database.Schema.migrate(driver, 49L, 62L).await()

                // Rows as they existed at version 62: the zero and the negative are what the migration
                // is for, the positive and the NULL are what it must leave alone.
                driver.execute(
                    null,
                    "INSERT INTO chapter(id,manga_id,remote_url,remote_name,remote_chapter_number,remote_order,remote_memo,user_read,user_bookmark,user_last_page_read,state_date_fetch) " +
                        "VALUES (100,1,'https://c100','Ch 100',100.0,100,'{}',1,0,0,100),(101,1,'https://c101','Ch 101',101.0,101,'{}',1,0,0,101)," +
                        "(102,1,'https://c102','Ch 102',102.0,102,'{}',1,0,0,102),(103,1,'https://c103','Ch 103',103.0,103,'{}',1,0,0,103)",
                    0,
                ).await()
                driver.execute(
                    null,
                    "INSERT INTO history(id,manga_id,chapter_id,read_at,read_duration) " +
                        "VALUES (100,1,100,0,111),(101,1,101,1700000000,222),(102,1,102,NULL,333),(103,1,103,-5,444)",
                    0,
                ).await()

                Database.Schema.migrate(driver, 62L, Database.Schema.version).await()

                // The zero and the negative epoch become the "removed or never read" marker...
                driver.scalarLong("SELECT count(*) FROM history WHERE id = 100 AND read_at IS NULL") shouldBe 1
                driver.scalarLong("SELECT count(*) FROM history WHERE id = 103 AND read_at IS NULL") shouldBe 1
                driver.scalarLong("SELECT count(*) FROM history WHERE read_at <= 0") shouldBe 0
                // ... while the row's own read duration survives.
                driver.scalarLong("SELECT read_duration FROM history WHERE id = 100") shouldBe 111
                driver.scalarLong("SELECT read_duration FROM history WHERE id = 103") shouldBe 444
                // A real date and an existing NULL are untouched, and nothing is deleted.
                driver.scalarLong("SELECT read_at FROM history WHERE id = 101") shouldBe 1700000000
                driver.scalarLong("SELECT read_duration FROM history WHERE id = 101") shouldBe 222
                driver.scalarLong("SELECT count(*) FROM history WHERE id = 102 AND read_at IS NULL") shouldBe 1
                driver.scalarLong("SELECT read_duration FROM history WHERE id = 102") shouldBe 333
                driver.scalarLong("SELECT count(*) FROM history") shouldBe 7
            } finally {
                driver.close()
            }
        }
    }

    /**
     * `67.sqm` normalises `chapter.remote_scanlator` to the empty string: the scanlator filter that
     * ships with it compares the column with `=`, so a NULL would never match the "no scanlator"
     * entries the old `IS NULL` path found. A real scanlator must survive untouched.
     */
    @Test
    fun `migration from version 66 replaces a null or blank remote scanlator with the empty string`() {
        runBlocking {
            val dbFile = Files.createTempFile("komikku-migration-scanlator-test", ".db")
            Files.copy(Path.of("src/main/sqldelight/49.db"), dbFile, REPLACE_EXISTING)
            val driver = JdbcSqliteDriver("jdbc:sqlite:$dbFile")
            try {
                populateOldSchema(driver)
                Database.Schema.migrate(driver, 49L, 66L).await()

                // Rows as they existed at version 66, before `67.sqm` ran (a `.sqm` numbered N upgrades
                // version N to N+1, so the file applies once the migration passes 67): the NULL and the
                // blank one are what it is for, the named scanlator is what it must leave alone.
                driver.execute(
                    null,
                    "INSERT INTO chapter(id,manga_id,remote_url,remote_name,remote_scanlator,remote_chapter_number,remote_order,remote_memo,user_read,user_bookmark,user_last_page_read,state_date_fetch) " +
                        "VALUES (300,1,'https://c300','Ch 300',NULL,300.0,300,'{}',0,0,0,300)," +
                        "(301,1,'https://c301','Ch 301','  ',301.0,301,'{}',0,0,0,301)," +
                        "(302,1,'https://c302','Ch 302','Grp',302.0,302,'{}',0,0,0,302)",
                    0,
                ).await()

                // 68 is the first version whose migration applies `67.sqm`; stopping at 68 leaves the
                // later migrations out of this test.
                Database.Schema.migrate(driver, 66L, 68L).await()

                driver.scalarString("SELECT remote_scanlator FROM chapter WHERE id = 300") shouldBe ""
                driver.scalarString("SELECT remote_scanlator FROM chapter WHERE id = 301") shouldBe ""
                // a named scanlator is not a "no scanlator" row
                driver.scalarString("SELECT remote_scanlator FROM chapter WHERE id = 302") shouldBe "Grp"
                driver.scalarLong("SELECT count(*) FROM chapter WHERE remote_scanlator IS NULL") shouldBe 0
                // KUN -->
                // The normalisation must not stamp last_modified_at through the chapter update
                // trigger: that would mark every scanlator-less chapter dirty and make the next
                // sync delta re-upload the whole set. `67.sqm` drops and recreates the trigger
                // around the UPDATE for exactly this reason.
                driver.scalarLong("SELECT last_modified_at FROM chapter WHERE id = 300") shouldBe 0
                driver.scalarLong("SELECT last_modified_at FROM chapter WHERE id = 301") shouldBe 0
                // KUN <--
            } finally {
                driver.close()
            }
        }
    }

    /**
     * `69.sqm` collapses the saved searches that shared `(source, name)` before that pair became the
     * identity, keeping the oldest. `feed_saved_search` references `saved_search` with
     * ON DELETE CASCADE, so dropping the duplicates without moving the feeds first would silently
     * delete them and leave the app with fewer feeds than before the upgrade.
     */
    @Test
    fun `migration from version 68 keeps one saved search per source and name and repoints its feeds`() {
        runBlocking {
            val dbFile = Files.createTempFile("komikku-migration-saved-search-test", ".db")
            Files.copy(Path.of("src/main/sqldelight/49.db"), dbFile, REPLACE_EXISTING)
            val driver = JdbcSqliteDriver("jdbc:sqlite:$dbFile")
            try {
                populateOldSchema(driver)
                Database.Schema.migrate(driver, 49L, 68L).await()

                // The seed's saved search 1 and its feed 1 predate the rule; 6 and 7 are a duplicate
                // pair, and feed 2 points at the newer one that must not survive.
                driver.execute(
                    null,
                    "INSERT INTO saved_search(_id,source,name,query,filters_json) " +
                        "VALUES (6,100,'dup','older',NULL),(7,100,'dup','newer',NULL)",
                    0,
                ).await()
                driver.execute(
                    null,
                    "INSERT INTO feed_saved_search(_id,source,saved_search,global,feed_order) VALUES (2,100,7,0,2)",
                    0,
                ).await()

                Database.Schema.migrate(driver, 68L, Database.Schema.version).await()

                // one row survives, the oldest of the pair, and the unique index now enforces it
                driver.scalarLong("SELECT count(*) FROM saved_search WHERE source = 100 AND name = 'dup'") shouldBe 1
                driver.scalarLong("SELECT _id FROM saved_search WHERE name = 'dup'") shouldBe 6
                driver.columnCount("saved_search", "search_order") shouldBe 1
                // feed 2 was moved to the survivor, and no feed was cascaded away with the duplicate
                driver.scalarLong("SELECT saved_search FROM feed_saved_search WHERE _id = 2") shouldBe 6
                driver.scalarLong("SELECT count(*) FROM feed_saved_search") shouldBe 2
                // the feed that referenced the keeper is untouched
                driver.scalarLong("SELECT saved_search FROM feed_saved_search WHERE _id = 1") shouldBe 1
            } finally {
                driver.close()
            }
        }
    }

    /** A queued row must not lose its only time reference on upgrade, and no other row is queued. */
    @Test
    fun `migration from version 65 carries a queued row into the queue table`() {
        runBlocking {
            val dbFile = Files.createTempFile("komikku-migration-history-queue-test", ".db")
            Files.copy(Path.of("src/main/sqldelight/49.db"), dbFile, REPLACE_EXISTING)
            val driver = JdbcSqliteDriver("jdbc:sqlite:$dbFile")
            try {
                populateOldSchema(driver)
                // version 65 is the build whose queue is still the row's two columns
                Database.Schema.migrate(driver, 49L, 65L).await()

                // fresh chapter ids: the fixture's own history rows already use 1..3
                driver.execute(
                    null,
                    "INSERT INTO chapter(id,manga_id,remote_url,remote_name,remote_chapter_number,remote_order,remote_memo,user_read,user_bookmark,user_last_page_read,state_date_fetch) " +
                        "VALUES (200,1,'https://c200','Ch 200',200.0,200,'{}',1,0,0,200)," +
                        "(201,1,'https://c201','Ch 201',201.0,201,'{}',1,0,0,201)",
                    0,
                ).await()
                driver.execute(
                    null,
                    "INSERT INTO history(id,manga_id,chapter_id,read_at,read_duration,pending_deletion,removed_at_ms) " +
                        "VALUES (200,1,200,NULL,111,1,1700000000000),(201,1,201,1700000000,222,0,0)",
                    0,
                ).await()

                Database.Schema.migrate(driver, 65L, Database.Schema.version).await()

                // the flagged row becomes the queue entry the urls of its chapter and manga make, and
                // catches a backfill that stamped "now" instead of carrying the recorded time
                driver.scalarLong("SELECT count(*) FROM pending_history_deletion") shouldBe 1L
                driver.scalarLong("SELECT source_id FROM pending_history_deletion") shouldBe 100L
                driver.scalarString("SELECT manga_url FROM pending_history_deletion") shouldBe "https://a"
                driver.scalarString("SELECT chapter_url FROM pending_history_deletion") shouldBe "https://c200"
                driver.scalarLong("SELECT removed_at_ms FROM pending_history_deletion") shouldBe 1_700_000_000_000L
                // a row that was never queued stays unqueued, and the rows themselves are untouched
                driver.scalarLong("SELECT count(*) FROM history") shouldBe 5L
                driver.scalarLong("SELECT read_at FROM history WHERE id = 201") shouldBe 1_700_000_000L
            } finally {
                driver.close()
            }
        }
    }

    /**
     * `66.sqm` and `pendingDownloadDeletion.sq` each declare the queue, and only the `.sq` one is
     * exercised by `Schema.create`: a migration that was missing, or that disagreed with the `.sq`
     * file, would leave every upgraded install without the table while every other test still passed.
     * This walks the same snapshot-to-current migration path and then uses the table.
     */
    @Test
    fun `migration from version 49 creates the pending download deletion queue`() {
        runBlocking {
            val dbFile = Files.createTempFile("komikku-migration-download-queue-test", ".db")
            Files.copy(Path.of("src/main/sqldelight/49.db"), dbFile, REPLACE_EXISTING)
            val driver = JdbcSqliteDriver("jdbc:sqlite:$dbFile")
            try {
                Database.Schema.migrate(driver, 49L, Database.Schema.version).await()

                // the columns, in the order the mapper reads and binds them
                driver.columnNames("pending_download_deletion") shouldBe
                    listOf("chapter_id", "manga_id", "first_hidden_at", "chapter_url")

                // the constraints the queue's guarantees rest on, read off the migrated table itself:
                // `chapter_id` must be the primary key (it is what makes the insert OR IGNORE one row
                // per chapter) and no column may be nullable, or a row would round-trip as null
                driver.columnIsPrimaryKey("pending_download_deletion", "chapter_id") shouldBe 1L
                driver.columnIsNotNull("pending_download_deletion", "chapter_id") shouldBe 1L
                driver.columnIsNotNull("pending_download_deletion", "manga_id") shouldBe 1L
                driver.columnIsNotNull("pending_download_deletion", "first_hidden_at") shouldBe 1L
                driver.columnIsNotNull("pending_download_deletion", "chapter_url") shouldBe 1L

                // the indices the per-pass scans use, read off the migrated table: without them every
                // hourly sweep and every stale-row drop reads the whole queue. A name is what proves
                // the index exists at all; `unique = 0` is what keeps `INSERT OR IGNORE`'s duplicate
                // chapter id a no-op instead of an aborted sweep.
                val migratedIndices = driver.indexList("pending_download_deletion")
                migratedIndices shouldBe listOf(
                    "pending_download_deletion_first_hidden_at" to 0L,
                    "pending_download_deletion_manga_id" to 0L,
                )

                // and a fresh install gets the same ones: the indices live in `pendingDownloadDeletion.sq`
                // as well as in `66.sqm`, and only that file is what `Schema.create` runs. A migration
                // that drifted from the `.sq` file would leave upgraded installs (or fresh ones) with a
                // different set, so the two are compared rather than each checked against a literal.
                val freshDriver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
                try {
                    Database.Schema.create(freshDriver).await()
                    freshDriver.indexList("pending_download_deletion") shouldBe migratedIndices
                } finally {
                    freshDriver.close()
                }

                // the queue an upgraded install actually gets: one row in, the same row out, with a
                // millisecond stamp no rounding or seconds/milliseconds slip would survive, and the
                // chapter url that identifies the chapter past a rowid reuse carried intact
                val repository = PendingDownloadDeletionRepositoryImpl(DatabaseBindings.providesDatabase(driver))
                val queued = PendingDownloadDeletion(
                    chapterId = 4242L,
                    mangaId = 77L,
                    firstHiddenAt = Instant.fromEpochMilliseconds(1_700_000_000_123L),
                    chapterUrl = "https://c4242?token=abc",
                )
                repository.insertAll(listOf(queued))

                repository.selectAll() shouldBe listOf(queued)
                repository.selectExpired(Instant.fromEpochMilliseconds(1_700_000_000_123L)) shouldBe listOf(queued)

                // the same chapter id queued twice — a row still hidden on the next pass, or an id
                // SQLite reused for another chapter — stays one row with the first stamp: catches a
                // migrated table without `PRIMARY KEY`, which would queue the id twice and let the
                // later url and stamp override what the sweep compares against
                repository.insertAll(
                    listOf(
                        PendingDownloadDeletion(
                            chapterId = 5555L,
                            mangaId = 77L,
                            firstHiddenAt = Instant.fromEpochMilliseconds(2_000L),
                            chapterUrl = "https://c5555",
                        ),
                        PendingDownloadDeletion(
                            chapterId = 5555L,
                            mangaId = 77L,
                            firstHiddenAt = Instant.fromEpochMilliseconds(9_000L),
                            chapterUrl = "https://reused/5555",
                        ),
                    ),
                )

                val reused = repository.selectAll().filter { it.chapterId == 5555L }
                reused.size shouldBe 1
                reused.single().firstHiddenAt.toEpochMilliseconds() shouldBe 2_000L
                reused.single().chapterUrl shouldBe "https://c5555"
            } finally {
                driver.close()
            }
        }
    }

    /**
     * `71.sqm` (SY's `50.sqm`) folds the three `search_*` tables into `manga.remote_memo` under
     * `tachiyomi.sy.metadata` and drops them. The `CAST(... AS BLOB)` matters: `json_set` returns
     * TEXT, and the `MemoColumnAdapter` only decodes a BLOB, so a missing CAST would leave every
     * migrated row's memo undecodable (the app would see an empty memo after every upgrade). The
     * UPDATE also runs while `update_last_modified_at_mangas` is dropped, so a migrated row is not
     * stamped as a user edit and re-uploaded.
     */
    @Test
    fun `migration to 71 folds search metadata into the memo and drops the search tables`() {
        runBlocking {
            val dbFile = Files.createTempFile("komikku-migration-search-metadata-test", ".db")
            Files.copy(Path.of("src/main/sqldelight/49.db"), dbFile, REPLACE_EXISTING)
            val driver = JdbcSqliteDriver("jdbc:sqlite:$dbFile")
            try {
                // Stop at 71: the search tables still exist, and 71.sqm (71 -> 72) is what folds them.
                Database.Schema.migrate(driver, 49L, 71L).await()
                driver.tableExists("search_metadata") shouldBe true

                driver.execute(
                    null,
                    "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, remote_update_strategy, remote_memo, user_notes, user_reader_flags, user_chapter_flags, state_cover_last_modified, state_chapter_fetch_interval, state_initialized) " +
                        "VALUES (500,100,'https://memo500','Memo 500',0,0,CAST('{}' AS BLOB),'',0,0,0,0,0)," +
                        // A row with no search_metadata: its memo must not be rewritten by the migration.
                        "(501,100,'https://memo501','Memo 501',0,0,CAST('{}' AS BLOB),'',0,0,0,0,0)",
                    0,
                ).await()
                // The `extra` object carries a subclass field that must survive next to the folded keys.
                driver.execute(
                    null,
                    "INSERT INTO search_metadata(manga_id,uploader,extra,indexed_extra,extra_version) " +
                        "VALUES (500,'u500','{\"gToken\":\"tok\"}','idx500',2)",
                    0,
                ).await()
                driver.execute(
                    null,
                    "INSERT INTO search_tags(_id,manga_id,namespace,name,type) " +
                        "VALUES (9001,500,'ns','tag',1),(9002,500,NULL,'tag2',2)",
                    0,
                ).await()
                driver.execute(
                    null,
                    "INSERT INTO search_titles(_id,manga_id,title,type) VALUES (9003,500,'Alt',1)",
                    0,
                ).await()

                Database.Schema.migrate(driver, 71L, Database.Schema.version).await()

                // The three tables are gone after the fold
                driver.tableExists("search_metadata") shouldBe false
                driver.tableExists("search_tags") shouldBe false
                driver.tableExists("search_titles") shouldBe false
                // ... and the trigger the fold temporarily dropped is back (the next user edit must stamp)
                driver.triggerExists("update_last_modified_at_mangas") shouldBe true
                // Existence is not enough: it must be recreated with manga.sq's definition, i.e. the
                // is_syncing guards and last_modified_at as the only watched column, so a migrated
                // row's memo backfill is never a whole-row edit trigger.
                val stampTrigger = driver.scalarString(
                    "SELECT sql FROM sqlite_master WHERE type = 'trigger' AND name = 'update_last_modified_at_mangas'",
                )
                stampTrigger?.contains("old.is_syncing = 0") shouldBe true
                stampTrigger?.contains("new.is_syncing = 0") shouldBe true
                stampTrigger?.contains("new.last_modified_at IS old.last_modified_at") shouldBe true
                stampTrigger?.contains("remote_memo") shouldBe false

                // The folded memo is a BLOB, not the TEXT `json_set` returns: the adapter only decodes
                // bytes, so this is the exact regression the CAST guards.
                driver.scalarString("SELECT typeof(remote_memo) FROM manga WHERE id = 500") shouldBe "blob"
                // The backfill ran with the trigger out of the way, so it did not look like a user edit.
                driver.scalarLong("SELECT last_modified_at FROM manga WHERE id = 500") shouldBe 0

                // The memo decodes through the real adapter + mapper, and carries the folded metadata.
                val memo = DatabaseBindings.providesDatabase(driver)
                    .mangaQueries
                    .getMangaById(500L, MangaMapper::mapManga)
                    .executeAsOne()
                    .memo
                val meta = memo.syMetadata()!!
                // the subclass field from `extra` survives the fold
                meta.json["gToken"]?.jsonPrimitive?.content shouldBe "tok"
                meta.json["uploader"]?.jsonPrimitive?.content shouldBe "u500"
                // gId carries `indexed_extra`, version carries `extra_version`
                meta.json["gId"]?.jsonPrimitive?.content shouldBe "idx500"
                meta.json["version"]?.jsonPrimitive?.int shouldBe 2
                // The folded object and its arrays are real JSON containers, not escaped JSON
                // strings: catches a bare scalar subquery, whose JSON subtype is only an undocumented
                // side effect, so on SQLite >= 3.54 it lands in the memo as a quoted string.
                driver.scalarString(
                    "SELECT json_type(remote_memo, '$.\"tachiyomi.sy.metadata\"') FROM manga WHERE id = 500",
                ) shouldBe "object"
                driver.scalarString(
                    "SELECT json_type(remote_memo, '$.\"tachiyomi.sy.metadata\".tags') FROM manga WHERE id = 500",
                ) shouldBe "array"
                driver.scalarString(
                    "SELECT json_type(remote_memo, '$.\"tachiyomi.sy.metadata\".titles') FROM manga WHERE id = 500",
                ) shouldBe "array"
                val (tags, titles) = memo.syMetadataTagsTitles()
                tags.sortedBy { it.name } shouldBe listOf(
                    RaisedTag(namespace = "ns", name = "tag", type = 1),
                    RaisedTag(namespace = null, name = "tag2", type = 2),
                )
                titles shouldBe listOf(RaisedTitle(title = "Alt", type = 1))

                // A manga with no search_metadata row keeps its `{}` memo, still stored as a BLOB.
                driver.scalarString("SELECT typeof(remote_memo) FROM manga WHERE id = 501") shouldBe "blob"
                val untouched = DatabaseBindings.providesDatabase(driver)
                    .mangaQueries
                    .getMangaById(501L, MangaMapper::mapManga)
                    .executeAsOne()
                    .memo
                untouched.isEmpty() shouldBe true
                untouched.syMetadata() shouldBe null
            } finally {
                driver.close()
            }
        }
    }

    /**
     * A row with malformed or non-object JSON in `remote_memo` or in the legacy `extra` column must
     * not abort the whole upgrade: the bad document degrades to `{}` and the SY metadata is still
     * folded in. `json_valid` / `json_type` guard each document so a malformed value never reaches
     * `json_set` as an argument (which would make it throw and roll the migration back).
     */
    @Test
    fun `migration to 71 degrades malformed extra or memo instead of aborting`() {
        runBlocking {
            val dbFile = Files.createTempFile("komikku-migration-malformed-memo-test", ".db")
            Files.copy(Path.of("src/main/sqldelight/49.db"), dbFile, REPLACE_EXISTING)
            val driver = JdbcSqliteDriver("jdbc:sqlite:$dbFile")
            try {
                Database.Schema.migrate(driver, 49L, 71L).await()

                driver.execute(
                    null,
                    "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, remote_update_strategy, remote_memo, user_notes, user_reader_flags, user_chapter_flags, state_cover_last_modified, state_chapter_fetch_interval, state_initialized) " +
                        // A: malformed memo…
                        "VALUES (600,100,'https://memo600','Memo 600',0,0,CAST('{not json' AS BLOB),'',0,0,0,0,0)," +
                        // B: valid memo, non-object extra
                        "(601,100,'https://memo601','Memo 601',0,0,CAST('{}' AS BLOB),'',0,0,0,0,0)," +
                        // C: valid JSON `null` memo, object extra
                        "(602,100,'https://memo602','Memo 602',0,0,CAST('null' AS BLOB),'',0,0,0,0,0)",
                    0,
                ).await()
                driver.execute(
                    null,
                    "INSERT INTO search_metadata(manga_id,uploader,extra,indexed_extra,extra_version) " +
                        // A: …and malformed extra
                        "VALUES (600,'uA','{not json','idxA',1)," +
                        // B: non-object extra
                        "(601,'uB','[1,2]','idxB',2)," +
                        // C: object extra carrying a subclass field
                        "(602,'uC','{\"gToken\":\"tok\"}','idxC',3)",
                    0,
                ).await()
                driver.execute(
                    null,
                    "INSERT INTO search_tags(_id,manga_id,namespace,name,type) " +
                        "VALUES (6001,600,'ns','tagA',1),(6002,601,'ns','tagB',1),(6003,602,'ns','tagC',1)",
                    0,
                ).await()
                driver.execute(
                    null,
                    "INSERT INTO search_titles(_id,manga_id,title,type) " +
                        "VALUES (6004,600,'AltA',1),(6005,601,'AltB',1),(6006,602,'AltC',1)",
                    0,
                ).await()

                // The migration must complete rather than throw on any of the three bad documents.
                Database.Schema.migrate(driver, 71L, Database.Schema.version).await()

                driver.tableExists("search_metadata") shouldBe false
                driver.tableExists("search_tags") shouldBe false
                driver.tableExists("search_titles") shouldBe false

                // Every memo is still a BLOB object carrying the folded SY metadata.
                listOf(600L, 601L, 602L).forEach { id ->
                    driver.scalarString("SELECT typeof(remote_memo) FROM manga WHERE id = $id") shouldBe "blob"
                    driver.scalarString(
                        "SELECT json_type(remote_memo, '$.\"tachiyomi.sy.metadata\"') FROM manga WHERE id = $id",
                    ) shouldBe "object"
                    driver.scalarLong(
                        "SELECT json_array_length(remote_memo, '$.\"tachiyomi.sy.metadata\".tags') FROM manga WHERE id = $id",
                    ) shouldBe 1
                    driver.scalarLong(
                        "SELECT json_array_length(remote_memo, '$.\"tachiyomi.sy.metadata\".titles') FROM manga WHERE id = $id",
                    ) shouldBe 1
                }
                // A (malformed memo and extra) still carries its uploader and tag.
                driver.scalarString(
                    "SELECT json_extract(remote_memo, '$.\"tachiyomi.sy.metadata\".uploader') FROM manga WHERE id = 600",
                ) shouldBe "uA"
                driver.scalarString(
                    "SELECT json_extract(remote_memo, '$.\"tachiyomi.sy.metadata\".tags[0].name') FROM manga WHERE id = 600",
                ) shouldBe "tagA"
                // B (non-object extra) likewise.
                driver.scalarString(
                    "SELECT json_extract(remote_memo, '$.\"tachiyomi.sy.metadata\".uploader') FROM manga WHERE id = 601",
                ) shouldBe "uB"
                // C keeps its subclass field from the object extra.
                driver.scalarString(
                    "SELECT json_extract(remote_memo, '$.\"tachiyomi.sy.metadata\".gToken') FROM manga WHERE id = 602",
                ) shouldBe "tok"
                // A and B's degraded extra carries no subclass field.
                (
                    driver.scalarString(
                        "SELECT json_extract(remote_memo, '$.\"tachiyomi.sy.metadata\".gToken') FROM manga WHERE id = 600",
                    )
                    ) shouldBe null
                (
                    driver.scalarString(
                        "SELECT json_extract(remote_memo, '$.\"tachiyomi.sy.metadata\".gToken') FROM manga WHERE id = 601",
                    )
                    ) shouldBe null
            } finally {
                driver.close()
            }
        }
    }

    /**
     * A fresh install never runs `71.sqm`, so its schema is whatever the `.sq` files declare. This
     * proves the search tables are truly gone from the declared schema too (not just dropped by the
     * migration), and that a memo written in the folded shape decodes on a clean database.
     */
    @Test
    fun `fresh install has no search tables and a memo with SY metadata decodes`() {
        runBlocking {
            val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
            try {
                Database.Schema.create(driver).await()

                driver.tableExists("search_metadata") shouldBe false
                driver.tableExists("search_tags") shouldBe false
                driver.tableExists("search_titles") shouldBe false

                driver.execute(
                    null,
                    "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, remote_update_strategy, remote_memo, user_notes, user_reader_flags, user_chapter_flags, state_cover_last_modified, state_chapter_fetch_interval, state_initialized, remote_alt_titles, remote_external_links, remote_extra_info, remote_trackers, remote_stats) " +
                        "VALUES (1,100,'https://fresh','Fresh',0,0," +
                        "CAST('{\"tachiyomi.sy.metadata\":{\"uploader\":\"u\",\"tags\":[],\"titles\":[]}}' AS BLOB),'',0,0,0,0,0,'[]','[]','[]','{}','{}')",
                    0,
                ).await()

                val memo = DatabaseBindings.providesDatabase(driver)
                    .mangaQueries
                    .getMangaById(1L, MangaMapper::mapManga)
                    .executeAsOne()
                    .memo
                memo.syMetadata()?.json?.get("uploader")?.jsonPrimitive?.content shouldBe "u"
                memo.syMetadataTagsTitles().first shouldBe emptyList<RaisedTag>()
            } finally {
                driver.close()
            }
        }
    }

    // KUN -->
    /**
     * `72.sqm` (Mihon's tachiyomix 1.7 source API migration) rewrites the legacy Komikku/SY rows:
     * comma-separated genres become JSON arrays, source languages map to their BCP-47 stand-ins,
     * the single scanlator becomes a JSON list, and numeric chapter numbers become the source-style
     * text (`10.1`, `3`, `-2`, unknown NULL). It must also carry the fork's SY columns across the
     * table rebuild and leave the views usable.
     */
    @Test
    fun `migration from version 71 converts tachiyomix 1_7 rows and keeps fork columns`() {
        runBlocking {
            val dbFile = Files.createTempFile("komikku-migration-tachiyomix-72-test", ".db")
            Files.copy(Path.of("src/main/sqldelight/49.db"), dbFile, REPLACE_EXISTING)
            val driver = JdbcSqliteDriver("jdbc:sqlite:$dbFile")
            try {
                populateOldSchema(driver)
                // Stop at 71 (before 72.sqm runs): the pre-migration columns are still here.
                Database.Schema.migrate(driver, 49L, 71L).await()

                // Explicit pre-72 rows: the seed's genre is JSON-shaped and cannot stand in for the
                // fork's comma-separated adapter format.
                driver.execute(
                    null,
                    "INSERT INTO source(id, name, language) " +
                        "VALUES (101, 'All', 'all'), (102, 'Other', 'other'), (103, 'Upper', 'EN')",
                    0,
                ).await()
                driver.execute(
                    null,
                    "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_genre, remote_status, " +
                        "remote_update_strategy, remote_memo, user_favorite_at, user_notes, user_reader_flags, " +
                        "user_chapter_flags, state_chapter_fetch_interval, state_initialized, last_modified_at, " +
                        "version, is_syncing, favorite_modified_at, user_title, user_genre, user_status) VALUES " +
                        "(700, 100, 'https://tachi700', 'Tachi 700', 'Action, Comedy', 0, 0, CAST('{}' AS BLOB), " +
                        "1500000000000, '', 0, 0, 0, 1, 1700000000, 7, 0, 1600000000, 'Edited', 'Drama, Romance', 7), " +
                        "(701, 101, 'https://tachi701', 'Tachi 701', NULL, 0, 0, CAST('{}' AS BLOB), " +
                        "1500000000001, '', 0, 0, 0, 1, 0, 0, 0, NULL, NULL, NULL, NULL), " +
                        "(702, 102, 'https://tachi702', 'Tachi 702', NULL, 0, 0, CAST('{}' AS BLOB), " +
                        "NULL, '', 0, 0, 0, 1, 0, 0, 0, NULL, NULL, NULL, NULL), " +
                        "(703, 103, 'https://tachi703', 'Tachi 703', NULL, 0, 0, CAST('{}' AS BLOB), " +
                        "NULL, '', 0, 0, 0, 1, 0, 0, 0, NULL, NULL, NULL, NULL)",
                    0,
                ).await()
                driver.execute(
                    null,
                    "INSERT INTO chapter(id, manga_id, remote_url, remote_name, remote_scanlator, " +
                        "remote_chapter_number, remote_date_upload, remote_order, remote_memo, user_read, " +
                        "user_bookmark, user_last_page_read, state_date_fetch, last_modified_at, version, is_syncing) VALUES " +
                        "(7001, 700, 'https://c7001', 'Ch 1', 'Group', 10.1, 1400000000000, 1, CAST('{}' AS BLOB), 0, 0, 0, 1600000000000, 1700000001, 3, 1), " +
                        "(7002, 700, 'https://c7002', 'Ch 2', NULL, 3.0, 1400000000000, 2, CAST('{}' AS BLOB), 0, 0, 0, 1600000000000, 1700000002, 4, 0), " +
                        "(7003, 700, 'https://c7003', 'Ch 3', '', -1.0, 1400000000000, 3, CAST('{}' AS BLOB), 0, 0, 0, 1600000000000, 1700000003, 5, 0), " +
                        "(7004, 700, 'https://c7004', 'Ch 4', '  ', -2.0, 1400000000000, 4, CAST('{}' AS BLOB), 0, 0, 0, 1600000000000, 1700000004, 6, 0), " +
                        "(7005, 701, 'https://c7005', 'Ch 5', 'Group', 10.1, 1400000000000, 5, CAST('{}' AS BLOB), 0, 0, 0, 1600000000000, 1700000005, 7, 0)",
                    0,
                ).await()

                Database.Schema.migrate(driver, 71L, Database.Schema.version).await()

                // Genres become JSON arrays, including the user's edited genre.
                driver.scalarString("SELECT remote_genre FROM manga WHERE id = 700") shouldBe """["Action","Comedy"]"""
                driver.scalarString("SELECT user_genre FROM manga WHERE id = 700") shouldBe """["Drama","Romance"]"""
                driver.scalarLong("SELECT json_array_length(remote_genre) FROM manga WHERE id = 700") shouldBe 2
                driver.scalarLong("SELECT count(*) FROM manga WHERE id = 701 AND remote_genre IS NULL") shouldBe 1

                // Source languages map to the app's BCP-47 stand-ins and are lowercased on the manga.
                driver.scalarString("SELECT language FROM source WHERE id = 100") shouldBe "en"
                driver.scalarString("SELECT language FROM source WHERE id = 101") shouldBe "mul"
                driver.scalarString("SELECT language FROM source WHERE id = 102") shouldBe "und"
                driver.scalarString("SELECT language FROM source WHERE id = 103") shouldBe "en"
                driver.scalarString("SELECT remote_language FROM manga WHERE id = 700") shouldBe "en"
                driver.scalarString("SELECT remote_language FROM manga WHERE id = 701") shouldBe "mul"
                driver.scalarString("SELECT remote_language FROM manga WHERE id = 702") shouldBe "und"
                driver.scalarString("SELECT remote_language FROM manga WHERE id = 703") shouldBe "en"

                // The single scanlator becomes a JSON list; NULL and blank become the empty list.
                driver.scalarString("SELECT remote_scanlators FROM chapter WHERE id = 7001") shouldBe """["Group"]"""
                driver.scalarString("SELECT remote_scanlators FROM chapter WHERE id = 7002") shouldBe "[]"
                driver.scalarString("SELECT remote_scanlators FROM chapter WHERE id = 7003") shouldBe "[]"
                driver.scalarString("SELECT remote_scanlators FROM chapter WHERE id = 7004") shouldBe "[]"

                // Numeric chapter numbers are written as a source would: decimals keep their value,
                // whole numbers drop `.0`, unknown becomes NULL and -2 is preserved on purpose.
                driver.scalarString("SELECT remote_number FROM chapter WHERE id = 7001") shouldBe "10.1"
                driver.scalarString("SELECT remote_number FROM chapter WHERE id = 7002") shouldBe "3"
                driver.scalarLong("SELECT count(*) FROM chapter WHERE id = 7003 AND remote_number IS NULL") shouldBe 1
                driver.scalarString("SELECT remote_number FROM chapter WHERE id = 7004") shouldBe "-2"

                // New columns get their defaults, and chapters inherit their manga's language.
                driver.scalarLong("SELECT remote_content_access FROM chapter WHERE id = 7001") shouldBe 0
                driver.scalarString("SELECT remote_stats FROM chapter WHERE id = 7001") shouldBe "{}"
                driver.scalarLong("SELECT remote_has_music FROM chapter WHERE id = 7001") shouldBe 0
                driver.scalarString("SELECT remote_language FROM chapter WHERE id = 7001") shouldBe "en"
                driver.scalarString("SELECT remote_language FROM chapter WHERE id = 7005") shouldBe "mul"

                // Fork (SY) columns survive the table rebuilds untouched.
                driver.scalarLong("SELECT last_modified_at FROM manga WHERE id = 700") shouldBe 1700000000
                driver.scalarLong("SELECT version FROM manga WHERE id = 700") shouldBe 7
                driver.scalarLong("SELECT is_syncing FROM manga WHERE id = 700") shouldBe 0
                driver.scalarLong("SELECT favorite_modified_at FROM manga WHERE id = 700") shouldBe 1600000000
                driver.scalarString("SELECT user_title FROM manga WHERE id = 700") shouldBe "Edited"
                driver.scalarLong("SELECT user_status FROM manga WHERE id = 700") shouldBe 7
                driver.scalarLong("SELECT last_modified_at FROM chapter WHERE id = 7001") shouldBe 1700000001
                driver.scalarLong("SELECT version FROM chapter WHERE id = 7001") shouldBe 3
                driver.scalarLong("SELECT is_syncing FROM chapter WHERE id = 7001") shouldBe 1

                // The recreated views still read the migrated data.
                driver.scalarLong("SELECT count(*) FROM libraryView WHERE id = 700") shouldBe 1
                driver.scalarLong("SELECT totalCount FROM libraryView WHERE id = 700") shouldBe 4
                driver.scalarLong("SELECT count(*) FROM updatesView WHERE mangaId = 700") shouldBe 4
                driver.foreignKeyViolations() shouldBe 0
            } finally {
                driver.close()
            }
        }
    }
    // KUN <--

    // KUN -->
    /**
     * Ported SY commits 23cdd4381d and 17fc66c7b8 live in 73.sqm and 74.sqm (renumbered because the
     * fork's 54.sqm is unrelated). Upgrading past them must add the merge column and the chapter
     * indexes without depending on a rebuild.
     */
    @Test
    fun `migrations 73 and 74 add the merge column and chapter indexes`() {
        runBlocking {
            val dbFile = Files.createTempFile("komikku-migration-indexes-test", ".db")
            Files.copy(Path.of("src/main/sqldelight/49.db"), dbFile, REPLACE_EXISTING)
            val driver = JdbcSqliteDriver("jdbc:sqlite:$dbFile")
            try {
                Database.Schema.migrate(driver, 49L, 73L).await()
                driver.columnCount("merge", "copy_read_state") shouldBe 0
                ("merged_entry_manga_id_index" in driver.indexList("merged_entry").map { it.first }) shouldBe false
                ("chapter_remote_url_index" in driver.indexList("chapter").map { it.first }) shouldBe false
                ("chapter_manga_id_last_modified_at_index" in driver.indexList("chapter").map { it.first }) shouldBe false

                Database.Schema.migrate(driver, 73L, Database.Schema.version).await()

                driver.columnCount("merge", "copy_read_state") shouldBe 1
                ("merged_entry_manga_id_index" in driver.indexList("merged_entry").map { it.first }) shouldBe true
                ("chapter_remote_url_index" in driver.indexList("chapter").map { it.first }) shouldBe true
                ("chapter_manga_id_last_modified_at_index" in driver.indexList("chapter").map { it.first }) shouldBe true

                // The index names alone would pass if an index pointed at the wrong columns; check
                // their actual column order and compare them with a freshly created schema.
                val expectedColumns = mapOf(
                    "merged_entry_manga_id_index" to listOf("manga_id"),
                    "chapter_remote_url_index" to listOf("remote_url"),
                    "chapter_manga_id_last_modified_at_index" to listOf("manga_id", "last_modified_at"),
                )
                expectedColumns.forEach { (index, columns) ->
                    driver.indexColumns(index) shouldBe columns
                    driver.indexSql(index) shouldBe "CREATE INDEX $index ON " +
                        if (index == "merged_entry_manga_id_index") {
                            "merged_entry(manga_id)"
                        } else if (index == "chapter_remote_url_index") {
                            "chapter(remote_url)"
                        } else {
                            "chapter(manga_id, last_modified_at)"
                        }
                }

                val fresh = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
                try {
                    Database.Schema.create(fresh).await()
                    expectedColumns.keys.forEach { index ->
                        driver.indexColumns(index) shouldBe fresh.indexColumns(index)
                        driver.indexSql(index) shouldBe fresh.indexSql(index)
                    }
                } finally {
                    fresh.close()
                }
            } finally {
                driver.close()
            }
        }
    }
    // KUN <--

    // KUN -->
    /**
     * `76.sqm` adds the partial index for legacy Hitomi aliases. It must exist after upgrading and
     * match the fresh schema, and the legacy query's source predicate must make SQLite select it.
     */
    @Test
    fun `migrations 76 adds the hitomi legacy partial index and legacy queries use it`() {
        runBlocking {
            val dbFile = Files.createTempFile("komikku-migration-hitomi-index-test", ".db")
            Files.copy(Path.of("src/main/sqldelight/49.db"), dbFile, REPLACE_EXISTING)
            val driver = JdbcSqliteDriver("jdbc:sqlite:$dbFile")
            try {
                Database.Schema.migrate(driver, 49L, 76L).await()
                ("manga_hitomi_legacy_index" in driver.indexList("manga").map { it.first }) shouldBe false

                Database.Schema.migrate(driver, 76L, Database.Schema.version).await()

                ("manga_hitomi_legacy_index" in driver.indexList("manga").map { it.first }) shouldBe true
                driver.indexColumns("manga_hitomi_legacy_index") shouldBe listOf("source_id", "remote_url")
                val migratedSql = driver.indexSql("manga_hitomi_legacy_index")
                migratedSql?.contains("WHERE source_id IN") shouldBe true
                migratedSql?.contains("remote_url NOT GLOB 'https://hitomi.la/galleries/[0-9]*.html'") shouldBe true
                migratedSql?.contains("remote_url GLOB 'https://hitomi.la/galleries/*[^0-9]*.html'") shouldBe true

                val fresh = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
                try {
                    Database.Schema.create(fresh).await()
                    fresh.indexColumns("manga_hitomi_legacy_index") shouldBe
                        driver.indexColumns("manga_hitomi_legacy_index")
                    fresh.indexSql("manga_hitomi_legacy_index") shouldBe migratedSql
                    fresh.indexSql("manga_hitomi_legacy_index")?.contains("WHERE source_id IN") shouldBe true
                } finally {
                    fresh.close()
                }

                // Execute the real repository lookup against the migrated schema and run EXPLAIN
                // on the actual generated statements (with bind placeholders), rather than
                // hand-building a query that can drift from manga.sq.
                val generatedSql = mutableListOf<String>()
                val recorder = object : SqlDriver by driver {
                    override fun <R> executeQuery(
                        identifier: Int?,
                        sql: String,
                        mapper: (SqlCursor) -> QueryResult<R>,
                        parameters: Int,
                        binders: (SqlPreparedStatement.() -> Unit)?,
                    ): QueryResult<R> {
                        if (sql.trimStart().startsWith("SELECT", ignoreCase = true)) generatedSql += sql
                        return driver.executeQuery(identifier, sql, mapper, parameters, binders)
                    }
                }
                MangaRepositoryImpl(DatabaseBindings.providesDatabase(recorder)).getMangaByUrlAndSourceId(
                    "https://hitomi.la/galleries/999.html",
                    HitomiIdentity.SOURCE_IDS.first(),
                )
                generatedSql.size shouldBe 2
                val exactSql = generatedSql.single { it.contains("remote_url = ?") }
                val legacySql = generatedSql.single { it.contains("remote_url NOT GLOB") }
                val exactPlan = driver.queryPlan(exactSql.replace("?", "NULL"))
                exactPlan.any { it.contains("sqlite_autoindex_manga_1") } shouldBe true
                exactPlan.none { it.contains("SCAN manga") } shouldBe true
                val legacyPlan = driver.queryPlan(legacySql.replace("?", "NULL"))
                legacyPlan.any { it.contains("manga_hitomi_legacy_index") } shouldBe true
                legacyPlan.none { it.contains("SCAN manga") } shouldBe true
            } finally {
                driver.close()
            }
        }
    }
    // KUN <--

    // KUN -->
    /**
     * `77.sqm` recreates the four views with the excluded-scanlator fast path (and drops the dead
     * `maxReadAt` columns from `historyView`) and adds the performance indexes. The migrated schema
     * must match a fresh one, preserve rows and serve the new views.
     */
    @Test
    fun `migration 77 recreates the performance views and indexes matching fresh schema`() {
        runBlocking {
            val dbFile = Files.createTempFile("komikku-migration-perf-views-test", ".db")
            Files.copy(Path.of("src/main/sqldelight/49.db"), dbFile, REPLACE_EXISTING)
            val driver = JdbcSqliteDriver("jdbc:sqlite:$dbFile")
            try {
                // Stop at the pre-77 schema: 76.sqm has run, 77.sqm has not.
                Database.Schema.migrate(driver, 49L, 77L).await()
                driver.viewExists("nonLibraryView") shouldBe false
                driver.columnCount("historyView", "maxReadAt") shouldBe 1
                ("manga_source_id_id_index" in driver.indexList("manga").map { it.first }) shouldBe false

                driver.execute(
                    null,
                    "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, remote_update_strategy, " +
                        "remote_memo, remote_alt_titles, remote_external_links, remote_extra_info, remote_trackers, " +
                        "remote_stats, user_favorite_at, user_notes, user_reader_flags, user_chapter_flags, " +
                        "state_chapter_fetch_interval, state_initialized, last_modified_at, version, is_syncing, " +
                        "favorite_modified_at) VALUES " +
                        "(300, 1, '/m/300', 'Fav', 0, 0, '{}', '[]', '[]', '[]', '{}', '{}', 1000, '', 0, 0, 0, 1, 10, 1, 0, 500), " +
                        "(301, 2, '/m/301', 'NonFav', 0, 0, '{}', '[]', '[]', '[]', '{}', '{}', NULL, '', 0, 0, 0, 1, 10, 1, 0, NULL)",
                    0,
                ).await()
                driver.execute(
                    null,
                    "INSERT INTO chapter(id, manga_id, remote_url, remote_name, remote_scanlators, remote_number, " +
                        "remote_order, remote_memo, remote_content_access, remote_stats, remote_has_music, user_read, " +
                        "user_bookmark, user_last_page_read, state_date_fetch, remote_date_upload, last_modified_at, " +
                        "version, is_syncing) VALUES " +
                        "(3001, 300, '/c/3001', 'Excluded', '[\"Bad\"]', '1', 1, '{}', 0, '{}', 0, 1, 0, 0, 2000, 2000, 10, 1, 0), " +
                        "(3002, 300, '/c/3002', 'Included', '[\"Good\"]', '2', 2, '{}', 0, '{}', 0, 1, 0, 0, 2000, 2000, 10, 1, 0), " +
                        "(3011, 301, '/c/3011', 'NonFavCh', '[\"Good\"]', '1', 1, '{}', 0, '{}', 0, 1, 0, 0, 2000, 2000, 10, 1, 0)",
                    0,
                ).await()
                driver.execute(null, "INSERT INTO excluded_scanlator(manga_id, scanlator) VALUES (300, 'Bad')", 0).await()
                driver.execute(
                    null,
                    "INSERT INTO history(id, manga_id, chapter_id, read_at, read_duration) VALUES " +
                        "(3001, 300, 3001, 6000, 60), (3002, 300, 3002, 5000, 60)",
                    0,
                ).await()

                Database.Schema.migrate(driver, 77L, Database.Schema.version).await()
                Database.Schema.version shouldBe 78L

                driver.viewExists("libraryView") shouldBe true
                driver.viewExists("nonLibraryView") shouldBe true
                driver.viewExists("historyView") shouldBe true
                driver.viewExists("updatesView") shouldBe true
                driver.columnCount("historyView", "maxReadAt") shouldBe 0
                driver.columnCount("historyView", "maxReadAtChapterId") shouldBe 0

                // Rows survive and the new views serve them (3001 is excluded from the counts and
                // from the per-manga lastRead).
                driver.scalarLong("SELECT count(*) FROM manga") shouldBe 2
                driver.scalarLong("SELECT count(*) FROM chapter") shouldBe 3
                driver.scalarLong("SELECT count(*) FROM history") shouldBe 2
                driver.scalarLong("SELECT totalCount FROM libraryView WHERE id = 300") shouldBe 1
                driver.scalarLong("SELECT readCount FROM libraryView WHERE id = 300") shouldBe 1
                driver.scalarLong("SELECT lastRead FROM libraryView WHERE id = 300") shouldBe 5000
                driver.scalarLong("SELECT totalCount FROM nonLibraryView WHERE id = 301") shouldBe 1
                driver.scalarLong("SELECT readCount FROM nonLibraryView WHERE id = 301") shouldBe 1
                driver.scalarLong("SELECT count(*) FROM updatesView WHERE mangaId = 300") shouldBe 2
                driver.scalarString("SELECT excludedScanlator FROM updatesView WHERE chapterId = 3001") shouldBe "Bad"
                driver.scalarString("SELECT excludedScanlator FROM updatesView WHERE chapterId = 3002") shouldBe null

                val expectedIndexColumns = mapOf(
                    "chapter_manga_id_stats_index" to listOf("manga_id", "user_read", "user_bookmark", "remote_date_upload", "state_date_fetch"),
                    "chapter_manga_id_state_date_fetch_index" to listOf("manga_id", "state_date_fetch"),
                    "chapter_manga_id_remote_url_last_modified_at_index" to listOf("manga_id", "remote_url", "last_modified_at"),
                    "history_manga_id_read_at_id_index" to listOf("manga_id", "read_at", "id"),
                    "pending_history_deletion_chapter_url_index" to listOf("chapter_url", "source_id", "manga_url"),
                    "manga_source_id_id_index" to listOf("source_id", "id"),
                )
                val indexOwners = mapOf(
                    "chapter_manga_id_stats_index" to "chapter",
                    "chapter_manga_id_state_date_fetch_index" to "chapter",
                    "chapter_manga_id_remote_url_last_modified_at_index" to "chapter",
                    "history_manga_id_read_at_id_index" to "history",
                    "pending_history_deletion_chapter_url_index" to "pending_history_deletion",
                    "manga_source_id_id_index" to "manga",
                )
                val names = listOf("libraryView", "nonLibraryView", "historyView", "updatesView")
                fun normalize(sql: String?): String = Regex("\\s+").replace(sql.orEmpty().trim().trimEnd(';'), " ")

                val fresh = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
                try {
                    Database.Schema.create(fresh).await()
                    indexOwners.forEach { (index, table) ->
                        (index in driver.indexList(table).map { it.first }) shouldBe true
                        driver.indexColumns(index) shouldBe expectedIndexColumns.getValue(index)
                        driver.indexSql(index) shouldBe fresh.indexSql(index)
                    }
                    names.forEach { view ->
                        val migratedSql = driver.scalarString(
                            "SELECT sql FROM sqlite_master WHERE type = 'view' AND name = '$view'",
                        )
                        val freshSql = fresh.scalarString(
                            "SELECT sql FROM sqlite_master WHERE type = 'view' AND name = '$view'",
                        )
                        normalize(migratedSql) shouldBe normalize(freshSql)
                        driver.columnNames(view) shouldBe fresh.columnNames(view)
                    }
                    // The non-library twin has the same column names and order as the library view.
                    driver.columnNames("nonLibraryView") shouldBe driver.columnNames("libraryView")
                } finally {
                    fresh.close()
                }
                driver.foreignKeyViolations() shouldBe 0
            } finally {
                driver.close()
            }
        }
    }
    // KUN <--

    // KUN -->
    /**
     * `76.sqm` must tolerate a pre-existing index: a retried/partial attempt (or a database that
     * already got the index some other way) would otherwise abort the upgrade with "index already
     * exists". The migration only adds `IF NOT EXISTS`, so the index definition and query plan stay
     * identical to the fresh schema.
     */
    @Test
    fun `migration 76 tolerates a pre-existing hitomi legacy index`() {
        runBlocking {
            val dbFile = Files.createTempFile("komikku-migration-hitomi-index-existing-test", ".db")
            Files.copy(Path.of("src/main/sqldelight/49.db"), dbFile, REPLACE_EXISTING)
            val driver = JdbcSqliteDriver("jdbc:sqlite:$dbFile")
            try {
                Database.Schema.migrate(driver, 49L, 75L).await()
                ("manga_hitomi_legacy_index" in driver.indexList("manga").map { it.first }) shouldBe false
                // The exact index 76.sqm would create, already present before the version bump.
                driver.execute(
                    null,
                    """
                    CREATE INDEX manga_hitomi_legacy_index ON manga(source_id, remote_url)
                    WHERE source_id IN (
                        690123758188633713, 8758194323514078879, 1151065481637272954, 6508906416202704914,
                        6511868096744396893, 4174246577531268343, 6252839110189358321, 846229581721942637,
                        3527959698638681794, 3137387913459348191, 4675241818028365305, 2806629479137588090,
                        2485667029890093714, 6889006204051558344, 1934919967422980093, 5925216506653833737,
                        721961972020678864, 5342308195627947507, 3818599797217502124, 5379755699214980223,
                        3909280091773603050, 4074034220834832549, 6776904750010591906, 9053782715781498920,
                        1859528116737393976, 7152495211541141858,
                        6910
                    )
                    AND (
                        remote_url NOT GLOB 'https://hitomi.la/galleries/[0-9]*.html'
                        OR remote_url GLOB 'https://hitomi.la/galleries/*[^0-9]*.html'
                    )
                    """.trimIndent(),
                    0,
                ).await()

                // The generated guard runs `76.sqm` when `oldVersion <= 76 && newVersion > 76`;
                // migrating 75 -> 76 never executes it. Move off 76 so the real generated
                // migration runs against the already-present index and prove IF NOT EXISTS makes
                // it a tolerated no-op (without it SQLite throws "index already exists" here).
                Database.Schema.migrate(driver, 76L, Database.Schema.version).await()
                // A retried/duplicate application of the same migration must stay a no-op too.
                Database.Schema.migrate(driver, 76L, Database.Schema.version).await()

                val indexes = driver.indexList("manga").map { it.first }
                ("manga_hitomi_legacy_index" in indexes) shouldBe true
                indexes.count { it == "manga_hitomi_legacy_index" } shouldBe 1
                driver.indexColumns("manga_hitomi_legacy_index") shouldBe listOf("source_id", "remote_url")
                val migratedSql = driver.indexSql("manga_hitomi_legacy_index")
                migratedSql?.contains("WHERE source_id IN") shouldBe true

                val fresh = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
                try {
                    Database.Schema.create(fresh).await()
                    fresh.indexColumns("manga_hitomi_legacy_index") shouldBe
                        driver.indexColumns("manga_hitomi_legacy_index")
                    fresh.indexSql("manga_hitomi_legacy_index") shouldBe migratedSql
                } finally {
                    fresh.close()
                }
            } finally {
                driver.close()
            }
        }
    }
    // KUN <--

    // KUN -->
    private fun SqlDriver.columnNames(table: String): List<String> = executeQuery(
        null,
        "SELECT name FROM pragma_table_info('$table') ORDER BY cid",
        { cursor ->
            val names = mutableListOf<String>()
            while (cursor.next().value) names += cursor.getString(0)!!
            QueryResult.Value<List<String>>(names.toList())
        },
        0,
    ).value

    /**
     * `(name, "unique")` per explicit index on [table], from `PRAGMA index_list`, ordered by name.
     * An `INTEGER PRIMARY KEY` is a rowid alias, so no implicit index shows up and the list is exactly
     * the indices the schema declares.
     */
    private fun SqlDriver.indexList(table: String): List<Pair<String, Long>> = executeQuery(
        null,
        "SELECT name, \"unique\" FROM pragma_index_list('$table') ORDER BY name",
        { cursor ->
            val indices = mutableListOf<Pair<String, Long>>()
            while (cursor.next().value) indices += cursor.getString(0)!! to cursor.getLong(1)!!
            QueryResult.Value<List<Pair<String, Long>>>(indices.toList())
        },
        0,
    ).value

    private fun SqlDriver.indexColumns(index: String): List<String> = executeQuery(
        null,
        "SELECT name FROM pragma_index_info('$index') ORDER BY seqno",
        { cursor ->
            val columns = mutableListOf<String>()
            while (cursor.next().value) columns += cursor.getString(0)!!
            QueryResult.Value<List<String>>(columns.toList())
        },
        0,
    ).value

    private fun SqlDriver.indexSql(index: String): String? = scalarString(
        "SELECT sql FROM sqlite_master WHERE type = 'index' AND name = '$index'",
    )?.trimEnd(';')

    private fun SqlDriver.queryPlan(sql: String): List<String> = executeQuery(
        null,
        "EXPLAIN QUERY PLAN $sql",
        { cursor ->
            val details = mutableListOf<String>()
            while (cursor.next().value) details += cursor.getString(3)!!
            QueryResult.Value(details.toList())
        },
        0,
    ).value
    // KUN <--

    private fun populateOldSchema(driver: SqlDriver) = runBlocking {
        // The old schema's triggers would otherwise bump version/last_modified_at while seeding
        listOf(
            "update_last_modified_at_mangas", "update_manga_version", "update_last_modified_at_chapters",
            "update_chapter_and_manga_version", "update_category_version", "insert_category_uid",
            "system_category_delete_trigger", "update_last_modified_at_mangas_categories",
            "insert_manga_category_update_version", "delete_manga_category_update_version",
            "update_last_favorited_at_mangas",
        ).forEach { driver.execute(null, "DROP TRIGGER IF EXISTS $it", 0).await() }

        val statements = listOf(
            "INSERT OR REPLACE INTO categories(_id,name,sort,flags,manga_order,hidden,version,uid,last_modified_at,is_syncing) " +
                "VALUES (0,'',-1,0,'',0,0,0,0,0),(1,'Reading',0,0,'',0,5,777,1234,0)",
            // Three entries share (source, url): the favorite one is the keeper, the other two are removed.
            "INSERT INTO mangas(_id,source,url,artist,author,description,genre,title,status,thumbnail_url,favorite,last_update,next_update,initialized,viewer,chapter_flags,cover_last_modified,date_added,update_strategy,calculate_interval,last_modified_at,favorite_modified_at,version,is_syncing,notes,memo) " +
                "VALUES (1,100,'https://a','art','auth','desc','[\"g\"]','Manga A',1,'https://cover',1,10,20,1,0,0,30,1000,1,0,700,500,3,0,'note1','{}')," +
                "(2,100,'https://b',NULL,NULL,NULL,NULL,'Manga B',0,NULL,0,NULL,NULL,0,0,0,0,0,0,0,0,NULL,0,0,'','{}')," +
                "(3,100,'https://a',NULL,NULL,NULL,NULL,'Manga A dup',0,NULL,0,NULL,NULL,0,0,0,0,0,0,0,0,NULL,0,0,'','{}')," +
                "(4,100,'https://a',NULL,NULL,NULL,NULL,'Manga A dup 2',0,NULL,0,NULL,NULL,0,0,0,0,0,0,0,0,NULL,0,0,'','{}')",
            // The removed members own chapters (and history) that have to move onto the keeper.
            "INSERT INTO chapters(_id,manga_id,url,name,scanlator,read,bookmark,last_page_read,chapter_number,source_order,date_fetch,date_upload,last_modified_at,version,is_syncing,memo) " +
                "VALUES (1,1,'https://c1','Ch 1',NULL,1,0,5,1.0,1,100,200,800,2,0,'{}')," +
                "(2,3,'https://c3','Ch 3',NULL,0,0,0,1.0,1,101,201,801,1,0,'{}')," +
                "(3,4,'https://c4','Ch 4',NULL,0,0,0,1.0,1,102,202,802,1,0,'{}')",
            // Every member shares category 1 but with a different last_modified_at.
            "INSERT INTO mangas_categories(_id,manga_id,category_id,last_modified_at) " +
                "VALUES (1,1,1,999),(2,3,1,555),(3,4,1,777)",
            "INSERT INTO manga_sync(_id,manga_id,sync_id,remote_id,library_id,title,last_chapter_read,total_chapters,status,score,remote_url,start_date,finish_date,private) " +
                "VALUES (1,1,2,4242,99,'Tracked',5.0,10,1,8.0,'https://t',1,2,0)",
            "INSERT INTO history(_id,chapter_id,last_read,time_read) VALUES (1,1,111,222),(2,2,333,444),(3,3,555,666)",
            "INSERT INTO excluded_scanlators(manga_id,scanlator) VALUES (1,'excl'),(3,'excl')",
            // The unique-keyed extras only exist on the removed members, so one of them has to survive.
            "INSERT INTO search_metadata(manga_id,uploader,extra,indexed_extra,extra_version) " +
                "VALUES (3,'up3','{}','idx3',1),(4,'up4','{}','idx4',1)",
            "INSERT INTO search_tags(_id,manga_id,namespace,name,type) VALUES (1,3,'ns','tag',1)",
            "INSERT INTO search_titles(_id,manga_id,title,type) VALUES (1,3,'Alt',1)",
            "INSERT INTO libraryUpdateErrorMessage(_id,message) VALUES (1,'err')",
            "INSERT INTO libraryUpdateError(_id,manga_id,message_id,last_update) VALUES (1,3,1,5),(2,4,1,6)",
            // Both a child (manga_id) and a merged entry (merge_id) point at removed members.
            "INSERT INTO merged(_id,info_manga,get_chapter_updates,chapter_sort_mode,chapter_priority,download_chapters,merge_id,merge_url,manga_id,manga_url,manga_source) " +
                "VALUES (1,0,0,0,0,0,2,'https://b',3,'https://a',100)," +
                "(2,0,0,0,0,0,3,'https://a',2,'https://b',100)",
            "INSERT INTO sources(_id,lang,name) VALUES (100,'en','Src')",
            "INSERT INTO saved_search(_id,source,name,query,filters_json) VALUES (1,100,'s','q',NULL)",
            "INSERT INTO feed_saved_search(_id,source,saved_search,global,feed_order) VALUES (1,100,1,0,1)",
        )
        statements.forEach { driver.execute(null, it, 0).await() }
    }

    private fun SqlDriver.scalarLong(sql: String): Long? =
        executeQuery(null, sql, { cursor ->
            QueryResult.Value(if (cursor.next().value) cursor.getLong(0) else null)
        }, 0).value

    private fun SqlDriver.scalarString(sql: String): String? =
        executeQuery(null, sql, { cursor ->
            QueryResult.Value(if (cursor.next().value) cursor.getString(0) else null)
        }, 0).value

    private fun SqlDriver.columnCount(table: String, column: String): Long =
        scalarLong("SELECT count(*) FROM pragma_table_info('$table') WHERE name = '$column'") ?: -1

    // KUN -->
    /** `pragma_table_info.notnull` for one column: 1 when it is declared NOT NULL, 0 when it is not. */
    private fun SqlDriver.columnIsNotNull(table: String, column: String): Long =
        scalarLong("SELECT \"notnull\" FROM pragma_table_info('$table') WHERE name = '$column'") ?: -1

    /** `pragma_table_info.pk`: 0 when the column is not part of the primary key, 1..n for its position. */
    private fun SqlDriver.columnIsPrimaryKey(table: String, column: String): Long =
        scalarLong("SELECT pk FROM pragma_table_info('$table') WHERE name = '$column'") ?: -1
    // KUN <--

    private fun SqlDriver.triggerExists(name: String): Boolean =
        (scalarLong("SELECT count(*) FROM sqlite_master WHERE type = 'trigger' AND name = '$name'") ?: 0) > 0

    private fun SqlDriver.tableExists(name: String): Boolean =
        (scalarLong("SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name = '$name'") ?: 0) > 0

    private fun SqlDriver.viewExists(name: String): Boolean =
        (scalarLong("SELECT count(*) FROM sqlite_master WHERE type = 'view' AND name = '$name'") ?: 0) > 0

    private fun SqlDriver.foreignKeyViolations(): Long =
        executeQuery(null, "PRAGMA foreign_key_check", { cursor ->
            var count = 0L
            while (cursor.next().value) {
                count++
            }
            QueryResult.Value(count)
        }, 0).value
}
