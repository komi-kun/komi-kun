// SPDX-License-Identifier: Apache-2.0
// KUN -->
// **Source-settings title-filter wiring guards — mostly source-level, not behavioural tests.**
//
// The reactive title-filter flows are exercised behaviourally in `domain`
// (`TitleFilterPreferencesTest`); what no JVM test here can prove is that the Compose screens and
// Android navigation still wire the per-source title-filter section, the removed standalone
// overrides screen, and the source-settings entry points; the source guards pin those call sites
// instead, and the route defaults are constructed directly below.
// KUN <--
package komikun.titlefilter

import io.kotest.matchers.shouldBe
import mihon.core.navigation.SourcePreferencesRoute
import mihon.core.navigation.TitleFilterPatternsRoute
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.fail
import java.io.File

class SourcePreferencesTitleFilterWiringTest {

    private fun app(path: String): String = File("src/main/java/$path").readText()

    private fun resource(path: String): String = File("../i18n-kun/src/commonMain/moko-resources/$path").readText()

    @Test
    fun `title filter routes keep their source id defaults`() {
        TitleFilterPatternsRoute().sourceId shouldBe null
        TitleFilterPatternsRoute(sourceId = 42L).sourceId shouldBe 42L
        SourcePreferencesRoute(7L).sourceId shouldBe 7L
    }

    @Test
    fun `source preferences screen embeds the title filter section and eh shortcut`() {
        val screen = app("eu/kanade/tachiyomi/ui/browse/extension/details/SourcePreferencesScreen.kt")

        screen shouldContainSource """appGraph\.titleFilterPreferences"""
        screen shouldContainSource """import\s+exh\.source\.eHentaiSourceIds"""
        screen shouldContainSource """import\s+eu\.kanade\.presentation\.more\.settings\.screen\.SettingsEhScreen"""
        screen shouldContainSource """import\s+komikun\.titlefilter\.ui\.TitleFilterSourceSection"""
        screen shouldContainSource """import\s+mihon\.core\.navigation\.TitleFilterPatternsRoute"""

        val screenBody = blockAfter(screen, "fun SourcePreferencesScreen(")
        val ehBlock = blockAfter(screenBody, "if (sourceId in eHentaiSourceIds)")
        ehBlock shouldContainSource """SYMR\.strings\.pref_category_eh"""
        ehBlock shouldContainSource """navigator\.push\(SettingsEhScreen\)"""
        screenBody shouldContainSource
            """TitleFilterSourceSection\(\s*sourceId\s*=\s*sourceId,\s*preferences\s*=\s*preferences,\s*onOpenPatterns\s*=\s*\{\s*navigator\.push\(TitleFilterPatternsRoute\(sourceId\s*=\s*sourceId\)\)\s*\},?\s*\)"""
        screenBody shouldContainSource """TitleFilterPatternsRoute\(sourceId\s*=\s*sourceId\)"""
        (screenBody.indexOf("items(items)") in 0 until screenBody.indexOf("TitleFilterSourceSection(")) shouldBe true
    }

    @Test
    fun `title filter source section is reactive and renders all source rows`() {
        val section = app("komikun/titlefilter/ui/TitleFilterSourceSection.kt")

        section shouldContainSource
            """fun\s+TitleFilterSourceSection\(\s*sourceId\s*:\s*Long,\s*preferences\s*:\s*TitleFilterPreferences,\s*onOpenPatterns\s*:\s*\(\)\s*->\s*Unit"""
        section shouldContainSource
            """preferences\.sourceOverrideEnabledChanges\(sourceId\)[\s\S]*?\.collectAsState\(initial\s*=\s*preferences\.isSourceOverrideEnabled\(sourceId\)\)"""
        section shouldContainSource
            """preferences\.sourceConfigChanges\(sourceId\)[\s\S]*?\.collectAsState\(initial\s*=\s*preferences\.sourceConfig\(sourceId\)\)"""
        section shouldNotContainSource """mutableStateOf"""
        section shouldContainSource """preferences\.setSourceOverrideEnabled\(sourceId,\s*newValue\)"""
        section shouldContainSource
            """preferences\.setSourceConfig\(\s*sourceId,\s*config\.copy\(stripLeadingBrackets\s*=\s*newValue\),?\s*\)"""
        section shouldContainSource
            """preferences\.setSourceConfig\(\s*sourceId,\s*config\.copy\(stripTrailingBrackets\s*=\s*newValue\),?\s*\)"""
        section shouldContainSource """KUNMR\.strings\.pref_title_filter_title"""
        section shouldContainSource """KUNMR\.strings\.title_filter_source_override_enabled"""
        section shouldContainSource """KUNMR\.strings\.pref_title_filter_strip_leading_brackets"""
        section shouldContainSource """KUNMR\.strings\.pref_title_filter_strip_trailing_brackets"""
        section shouldContainSource """KUNMR\.strings\.title_filter_source_patterns"""
        section shouldContainSource """KUNMR\.strings\.title_filter_source_patterns_summary"""
        section shouldContainSource """onPreferenceClick\s*=\s*onOpenPatterns"""
        section shouldContainSource """KUNMR\.strings\.title_filter_source_using_global"""
    }

    @Test
    fun `standalone source overrides screen and route are removed`() {
        val routes = app("mihon/core/navigation/KunRoutes.kt")
        routes shouldNotContainSource """TitleFilterSourceOverridesRoute"""
        routes shouldContainSource
            """data class TitleFilterPatternsRoute\(val sourceId\s*:\s*Long\?\s*=\s*null\)\s*:\s*NavKey"""

        val graph = app("mihon/core/navigation/AppNavGraph.kt")
        graph shouldNotContainSource """TitleFilterSourceOverrides"""
        graph shouldContainSource
            """entry<TitleFilterPatternsRoute>\s*\{\s*route\s*->\s*TitleFilterPatternsScreen\(sourceId\s*=\s*route\.sourceId\)\s*\}"""

        File("src/main/java/komikun/titlefilter/ui/TitleFilterSourceOverridesScreen.kt").exists() shouldBe false
    }

    @Test
    fun `browse settings keeps global title filter and drops standalone overrides shortcut`() {
        val settings = app("eu/kanade/presentation/more/settings/screen/SettingsBrowseScreen.kt")

        settings shouldNotContainSource """TitleFilterSourceOverridesRoute"""
        settings shouldNotContainSource """pref_title_filter_source_overrides"""
        settings shouldContainSource """titleFilterPreferences\.globalConfigChanges\(\)"""
        settings shouldContainSource """TitleFilterPatternsRoute\(sourceId\s*=\s*null\)"""
        settings shouldContainSource """KUNMR\.strings\.pref_title_filter_title"""
        settings shouldContainSource """KUNMR\.strings\.pref_title_filter_patterns"""
    }

    @Test
    fun `i18n locales drop standalone overrides strings and keep title filter strings`() {
        val removedKeys = listOf(
            "pref_title_filter_source_overrides",
            "pref_title_filter_source_overrides_summary",
            "title_filter_source_overrides_title",
            "title_filter_source_overrides_search",
            "title_filter_source_overrides_empty",
        )
        val retainedKeys = listOf(
            "pref_title_filter_title",
            "pref_title_filter_strip_leading_brackets",
            "pref_title_filter_strip_trailing_brackets",
            "pref_title_filter_patterns",
            "title_filter_source_override_enabled",
            "title_filter_source_override_enabled_summary",
            "title_filter_source_using_global",
            "title_filter_source_patterns",
            "title_filter_source_patterns_summary",
        )
        listOf("base", "ja", "zh-rCN", "zh-rTW").forEach { locale ->
            val xml = resource("$locale/strings.xml")
            removedKeys.forEach { key ->
                xml shouldNotContainSource "name\\s*=\\s*\"$key\""
            }
            retainedKeys.forEach { key ->
                xml shouldContainSource "name\\s*=\\s*\"$key\""
            }
        }
    }

    @Test
    fun `extension details gear opens source preferences for every source`() {
        val details = app("eu/kanade/presentation/browse/ExtensionDetailsScreen.kt")

        details shouldNotContainSource """ConfigurableSource"""
        details shouldNotContainSource """isConfigurableSource"""
        val sourceRow = blockAfter(details, "private fun SourceSwitchPreference(")
        sourceRow shouldContainSource
            """IconButton\(onClick\s*=\s*\{\s*onClickSourcePreferences\(source\.source\.id\)\s*\}\)"""
        sourceRow shouldContainSource """MaterialSymbols\.Rounded\.Settings"""
    }

    @Test
    fun `browse source settings click always opens source preferences`() {
        val screen = app("eu/kanade/tachiyomi/ui/browse/source/browse/BrowseSourceScreen.kt")

        screen shouldNotContainSource """isHentaiEnabled"""
        screen shouldNotContainSource """isConfigurableSource"""
        screen shouldNotContainSource """ConfigurableSource"""
        screen shouldNotContainSource """SettingsEhScreen"""
        screen shouldContainSource
            """onSettingsClick\s*=\s*\{\s*navigator\.push\(SourcePreferencesRoute\(sourceId\)\)\s*\}"""
    }

    @Test
    fun `source feed settings click always opens source preferences`() {
        val screen = app("eu/kanade/tachiyomi/ui/browse/source/feed/SourceFeedScreen.kt")

        screen shouldNotContainSource """isHentaiEnabled"""
        screen shouldNotContainSource """isConfigurableSource"""
        screen shouldNotContainSource """ConfigurableSource"""
        screen shouldNotContainSource """SettingsEhScreen"""
        screen shouldContainSource
            """onSourceSettingClick\s*=\s*\{\s*navigator\.push\(SourcePreferencesRoute\(source\.id\)\)\s*\}"""
    }

    @Test
    fun `manga source settings click always opens source preferences`() {
        val manga = app("eu/kanade/tachiyomi/ui/manga/MangaScreen.kt")

        manga shouldNotContainSource """isHentaiEnabled"""
        manga shouldNotContainSource """isConfigurableSource"""
        manga shouldNotContainSource """ConfigurableSource"""
        manga shouldNotContainSource """SettingsEhScreen"""
        manga shouldNotContainSource """anyIs"""
        manga shouldNotContainSource """isEhBasedSource"""
        manga shouldContainSource
            """onClickSourceSettingsClicked\s*=\s*\{\s*navigator\.push\(SourcePreferencesRoute\(successState\.source\.id\)\)\s*\}"""
    }

    @Test
    fun `sources dialog shows a source settings row outside the extension info gate`() {
        val sources = app("eu/kanade/presentation/browse/SourcesScreen.kt")

        sources shouldContainSource """onClickSourceSettings\s*:\s*\(\(\)\s*->\s*Unit\)\?\s*=\s*null"""
        sources shouldContainSource
            """if\s*\(onClickSourceSettings\s*!=\s*null\)\s*\{\s*Text\(\s*text\s*=\s*stringResource\(MR\.strings\.source_settings\),[\s\S]*?\.clickable\(onClick\s*=\s*onClickSourceSettings\)"""
        val extensionInfoBlock = blockAfter(sources, "if (onClickSettings != null &&")
        extensionInfoBlock shouldContainSource """MR\.strings\.label_extension_info"""
        extensionInfoBlock shouldNotContainSource """source_settings"""
        extensionInfoBlock shouldNotContainSource """onClickSourceSettings"""
    }

    @Test
    fun `sources tab passes a source settings action and closes the dialog`() {
        val sourcesTab = app("eu/kanade/tachiyomi/ui/browse/source/SourcesTab.kt")

        sourcesTab shouldContainSource
            """onClickSourceSettings\s*=\s*\{\s*navigator\.push\(SourcePreferencesRoute\(source\.id\)\)\s*viewModel\.closeDialog\(\)\s*\}"""
        sourcesTab shouldContainSource
            """onClickSettings\s*=\s*\{[\s\S]*?ExtensionDetailsRoute\(source\.installedExtension!!\.pkgName\)"""
    }

    private fun blockAfter(source: String, marker: String): String {
        val start = source.indexOf(marker)
        check(start >= 0) { "missing marker: $marker" }
        val open = source.indexOf('{', start)
        check(open > start) { "no block for: $marker" }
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
