// KUN -->
package eu.kanade.tachiyomi.data.backup.restore

import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.restore.restorers.answerHasNoCategories
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Only a sync restore of categories that was asked to replace them from an answer naming no category
 * may clear local categories through the restore worker.
 */
class RestoreMangaCategoriesTest {

    @Test
    fun `only a sync restore of categories that was asked to replaces the categories of a manga`() {
        val withCategories = RestoreOptions(categories = true)
        val withoutCategories = RestoreOptions(categories = false)

        assertEquals(true, restoreReplacesMangaCategories(isSync = true, withCategories, requested = true))
        assertEquals(false, restoreReplacesMangaCategories(isSync = true, withCategories, requested = false))
        assertEquals(false, restoreReplacesMangaCategories(isSync = true, withoutCategories, requested = true))
        assertEquals(false, restoreReplacesMangaCategories(isSync = false, withCategories, requested = true))
    }

    @Test
    fun `only an answered manga that lists no category at all is taken to have none`() {
        val none = BackupManga(source = 1, url = "/m")
        val unresolved = BackupManga(source = 1, url = "/m", categories = listOf(9))

        assertEquals(true, answerHasNoCategories(requested = true, none))
        assertEquals(false, answerHasNoCategories(requested = true, unresolved))
        assertEquals(false, answerHasNoCategories(requested = false, none))
    }

    @Test
    fun `the request reaches the restore worker through its input and is off unless given`() {
        val asked = restoreInputData(
            "file:///backup",
            RestoreOptions(),
            sync = true,
            replacesMangaCategories = true,
        )
        val notAsked = restoreInputData(
            "file:///backup",
            RestoreOptions(),
            sync = true,
            replacesMangaCategories = false,
        )

        assertEquals(true, asked.replacesMangaCategories())
        assertEquals(false, notAsked.replacesMangaCategories())
        assertEquals(false, androidx.work.Data.EMPTY.replacesMangaCategories())
    }

    @Test
    fun `a partial saved search order is carried to the restore worker and defaults to complete`() {
        val partial = restoreInputData(
            "file:///backup",
            RestoreOptions(),
            sync = true,
            replacesMangaCategories = false,
            savedSearchOrderComplete = false,
        )
        val complete = restoreInputData(
            "file:///backup",
            RestoreOptions(),
            sync = true,
            replacesMangaCategories = false,
        )

        assertEquals(false, partial.savedSearchOrderComplete())
        assertEquals(true, complete.savedSearchOrderComplete())
        assertEquals(true, androidx.work.Data.EMPTY.savedSearchOrderComplete())
    }
}
// KUN <--
