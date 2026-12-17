// SPDX-License-Identifier: Apache-2.0
// KUN -->
package komikun.entryfixes

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.fail
import java.io.File

/**
 * Static wiring guards for the duplicate/migrate dialogs: dismiss/stop-running before navigation
 * and the shared target-safe duplicate removal in every host.
 */
class DuplicateDialogWiringTest {

    private fun app(path: String): String = File("src/main/java/$path").readText()

    @Test
    fun `migrate show-manga clears the dialog before navigating`() {
        val source = app("mihon/feature/migration/dialog/MigrateMangaDialog.kt")
        val show = source.indexOf("MR.strings.action_show_manga")
        check(show >= 0) { "missing show-manga button" }
        val prefix = source.substring(maxOf(0, show - 400), show)
        val dismiss = prefix.indexOf("onDismissRequest()")
        val navigate = prefix.indexOf("onClickTitle()")
        (dismiss >= 0) shouldBe true
        (navigate >= 0) shouldBe true
        (dismiss < navigate) shouldBe true
    }

    @Test
    fun `duplicate dialog clears before navigating and guards target removal`() {
        val source = app("eu/kanade/presentation/manga/DuplicateMangaDialog.kt")

        source shouldContainSource """onClick\s*=\s*\{\s*onDismissRequest\(\)\s*onMigrate\(\)\s*\}"""
        source shouldContainSource
            """onClick\s*=\s*\{\s*menuExpanded\s*=\s*false\s*onDismissRequest\(\)\s*onOpenManga\(\)\s*\}"""
        source shouldContainSource """MR\.strings\.action_show_manga"""
        source shouldContainSource """MR\.strings\.remove_from_library"""
        source shouldContainSource """onRemoveFromLibrary\(\)"""
        source shouldContainSource
            """if\s*\(it\.manga\.id\s*!=\s*targetManga\.id\)\s*\{\s*onRemoveFromLibrary\(it\.manga\)\s*\}"""
    }

    @Test
    fun `every duplicate dialog call site passes dismiss and removal while bulk stops running`() {
        val callSites = listOf(
            "eu/kanade/tachiyomi/ui/browse/source/browse/BrowseSourceScreen.kt" to 1,
            "exh/md/follows/MangaDexFollowsScreen.kt" to 1,
            "eu/kanade/tachiyomi/ui/history/HistoryTab.kt" to 1,
            "eu/kanade/tachiyomi/ui/manga/MangaScreen.kt" to 1,
            "eu/kanade/presentation/browse/components/BulkFavoriteDialogs.kt" to 2,
        )

        callSites.forEach { (path, count) ->
            val blocks = callBlocks(app(path), "DuplicateMangaDialog")
            if (blocks.size != count) fail("$path: expected $count DuplicateMangaDialog call(s), got ${blocks.size}")
            blocks.forEach { block ->
                block shouldContainSource """onDismissRequest\s*="""
                block shouldContainSource """onRemoveFromLibrary\s*="""
                if (path.endsWith("BulkFavoriteDialogs.kt")) {
                    block shouldContainSource
                        """onOpenManga\s*=\s*\{\s*stopRunning\(\)\s*onDismiss\(\)\s*navigator\?\.push\("""
                } else {
                    block shouldContainSource
                        """onOpenManga\s*=\s*\{\s*onDismissRequest\(\)\s*navigator\.push\("""
                }
            }
        }
    }

    @Test
    fun `every migrate dialog call site dismisses or clears before navigating`() {
        val simpleSites = listOf(
            "eu/kanade/tachiyomi/ui/browse/source/browse/BrowseSourceScreen.kt",
            "exh/md/follows/MangaDexFollowsScreen.kt",
            "eu/kanade/tachiyomi/ui/history/HistoryTab.kt",
            "eu/kanade/tachiyomi/ui/manga/MangaScreen.kt",
        )
        simpleSites.forEach { path ->
            val block = callBlocks(app(path), "MigrateMangaDialog").single()
            block shouldContainSource """onDismissRequest\s*="""
            block shouldContainSource """onClickTitle\s*=\s*\{\s*navigator\.push\("""
        }

        val bulk = callBlocks(
            app("eu/kanade/presentation/browse/components/BulkFavoriteDialogs.kt"),
            "MigrateMangaDialog",
        ).single()
        bulk shouldContainSource """onDismissRequest\s*=\s*onDismiss"""
        (bulk.indexOf("onDismiss()") in 0 until bulk.indexOf("addFavorite()")) shouldBe true

        val migrateSearch = callBlocks(
            app("eu/kanade/tachiyomi/ui/browse/migration/search/MigrateSearchScreen.kt"),
            "MigrateMangaDialog",
        ).single()
        migrateSearch shouldContainSource """onDismissRequest\s*=\s*\{\s*viewModel\.clearDialog\(\)\s*\}"""
        val completeStart = migrateSearch.indexOf("onComplete = {")
        (completeStart >= 0) shouldBe true
        val completeBlock = balanced(migrateSearch, migrateSearch.indexOf('{', completeStart))
        completeBlock shouldContainSource """viewModel\.clearDialog\(\)[\s\S]*?navigator\.replace\("""

        val migrateSourceSearch = callBlocks(
            app("eu/kanade/tachiyomi/ui/browse/migration/search/MigrateSourceSearchScreen.kt"),
            "MigrateMangaDialog",
        ).single()
        migrateSourceSearch shouldContainSource """onDismissRequest\s*=\s*onDismissRequest"""
        (migrateSourceSearch.indexOf("onDismissRequest()") in 0 until migrateSourceSearch.indexOf("navigator.popToRoot()")) shouldBe true
    }

    @Test
    fun `duplicate removal view models share the target safe helper and only unfavorite candidates`() {
        listOf(
            "eu/kanade/tachiyomi/ui/browse/source/browse/BrowseSourceViewModel.kt",
            "eu/kanade/tachiyomi/ui/history/HistoryViewModel.kt",
            "eu/kanade/tachiyomi/ui/manga/MangaViewModel.kt",
        ).forEach { path ->
            val body = functionBody(app(path), "fun removeDuplicateFromLibrary(")
            body shouldContainSource """DuplicateEntryFixes\.removeDuplicate\("""
            body shouldContainSource """DuplicateEntryFixes\.withoutDuplicate\("""
            body shouldContainSource """target\s*=\s*(?:dialog|currentDialog)\.manga"""
            body shouldContainSource """updateManga\.awaitUpdateFavorite\(candidate\.id,\s*false\)"""
            body shouldContainSource """candidate\.removeCovers\(coverCache\)"""
            body shouldNotContainSource """deleteChapter|deleteManga|downloadManager|deleteDownload"""
            body shouldNotContainSource """awaitUpdateFavorite\(target\.id,\s*false\)"""
        }
    }

    private fun callBlocks(source: String, callee: String): List<String> {
        val blocks = mutableListOf<String>()
        var searchFrom = 0
        while (true) {
            val marker = source.indexOf("$callee(", searchFrom)
            if (marker < 0) break
            val beforeChar = source.getOrNull(marker - 1)
            val before = source.substring(maxOf(0, marker - 8), marker).trimEnd()
            // Skip a declaration (`fun Callee(`) or a longer identifier ending in the callee name.
            if (before.endsWith("fun") || (beforeChar != null && (beforeChar.isLetterOrDigit() || beforeChar == '_'))) {
                searchFrom = marker + callee.length
                continue
            }
            val open = marker + callee.length
            blocks += balanced(source, open)
            searchFrom = open + 1
        }
        return blocks
    }

    private fun functionBody(source: String, signature: String): String {
        val start = source.indexOf(signature)
        check(start >= 0) { "missing call site: $signature" }
        val open = source.indexOf('{', start)
        check(open > start) { "no block for: $signature" }
        return balanced(source, open)
    }

    private fun balanced(source: String, open: Int): String {
        val openChar = source[open]
        val closeChar = when (openChar) {
            '(' -> ')'
            '{' -> '}'
            else -> error("unexpected opening character: $openChar")
        }
        var depth = 0
        for (i in open until source.length) {
            when (source[i]) {
                openChar -> depth++
                closeChar -> {
                    depth--
                    if (depth == 0) return source.substring(open, i + 1)
                }
            }
        }
        error("unterminated block starting at $open")
    }

    private infix fun String.shouldContainSource(pattern: String) {
        if (!Regex(pattern).containsMatchIn(this)) {
            fail("expected the source to contain /$pattern/")
        }
    }

    private infix fun String.shouldNotContainSource(pattern: String) {
        if (Regex(pattern).containsMatchIn(this)) {
            fail("expected the source not to contain /$pattern/")
        }
    }

    private infix fun Boolean.shouldBe(expected: Boolean) {
        if (this != expected) {
            fail("expected $expected but was $this")
        }
    }
}
// KUN <--
