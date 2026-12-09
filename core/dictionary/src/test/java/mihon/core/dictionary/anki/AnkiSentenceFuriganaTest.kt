// SPDX-License-Identifier: GPL-3.0-or-later
// KUN -->
// Ported from Chimahon's `AnkiCardCreatorFuriganaTest` (GPL-3.0, upstream `bc7b6ef3a7`) and
// adapted to komi-kun's split: the sentence scanner lives in [AnkiCardCreator] and the segment
// resolution in [AnkiMarkerEngine]. [AnkiDictionaryAccess] is faked because the real one is the
// native hoshidicts session, which no host unit test can open; the resolution logic under test is
// pure Kotlin.
package mihon.core.dictionary.anki

import io.kotest.matchers.shouldBe
import mihon.core.dictionary.model.GlossaryEntry
import mihon.core.dictionary.model.LookupResult
import mihon.core.dictionary.model.TermResult
import org.junit.jupiter.api.Test

class AnkiSentenceFuriganaTest {

    private fun result(
        matched: String,
        expression: String,
        reading: String,
    ): LookupResult = LookupResult(
        matched = matched,
        deinflected = expression,
        process = emptyList(),
        term = TermResult(
            expression = expression,
            reading = reading,
            rules = "",
            score = 0,
            glossaries = emptyList<GlossaryEntry>(),
            frequencies = emptyList(),
            pitches = emptyList(),
        ),
        preprocessorSteps = 0,
    )

    /** Longest-suffix fake of the native session lookup, keyed by the matched prefix. */
    private fun access(entries: List<LookupResult>): AnkiDictionaryAccess = object : AnkiDictionaryAccess {
        override fun lookupSuffix(suffix: String): List<LookupResult> =
            entries.filter { it.matched.isNotEmpty() && suffix.startsWith(it.matched) }

        override fun mediaBytes(dictionary: String, path: String): ByteArray? = null
    }

    /**
     * One group per suffix: a real session returns every dictionary entry for the scanned span, so a
     * case can offer several candidates for the same match.
     */
    private fun accessGroups(vararg groups: List<LookupResult>): AnkiDictionaryAccess = access(groups.flatMap { it })

    @Test
    fun `conjugated verbs attach furigana only to kanji stems and kana words get none`() {
        val sentence = "大量に焚いときました言わない操縦してみたい!"
        val dictionary = access(
            listOf(
                result(matched = "大量", expression = "大量", reading = "たいりょう"),
                result(matched = "焚いときました", expression = "焚く", reading = "たく"),
                result(matched = "言わない", expression = "言う", reading = "いう"),
                result(matched = "操縦", expression = "操縦", reading = "そうじゅう"),
                result(matched = "してみたい", expression = "為る", reading = "する"),
            ),
        )

        AnkiCardCreator.buildSentenceFuriganaPlain(sentence, dictionary) shouldBe
            "大量[たいりょう]に 焚[た]いときました 言[い]わない 操縦[そうじゅう]してみたい!"
        AnkiCardCreator.buildSentenceFuriganaHtml(sentence, dictionary) shouldBe
            "<ruby>大量<rt>たいりょう</rt></ruby>に<ruby>焚<rt>た</rt></ruby>いときました" +
            "<ruby>言<rt>い</rt></ruby>わない<ruby>操縦<rt>そうじゅう</rt></ruby>してみたい!"
    }

    @Test
    fun `compound verbs keep readings on each kanji stem`() {
        val sentence = "思い出さなかったし書き換えた"
        val dictionary = access(
            listOf(
                result(matched = "思い出さなかった", expression = "思い出す", reading = "おもいだす"),
                result(matched = "書き換えた", expression = "書き換える", reading = "かきかえる"),
            ),
        )

        AnkiCardCreator.buildSentenceFuriganaPlain(sentence, dictionary) shouldBe
            "思[おも]い 出[だ]さなかったし 書[か]き 換[か]えた"
        AnkiCardCreator.buildSentenceFuriganaHtml(sentence, dictionary) shouldBe
            "<ruby>思<rt>おも</rt></ruby>い<ruby>出<rt>だ</rt></ruby>さなかったし" +
            "<ruby>書<rt>か</rt></ruby>き<ruby>換<rt>か</rt></ruby>えた"
    }

    @Test
    fun `irregular kuru conjugations use the right stem reading`() {
        val sentence = "来ない来た来ます来る"
        val dictionary = access(
            listOf(
                result(matched = "来ない", expression = "来る", reading = "くる"),
                result(matched = "来た", expression = "来る", reading = "くる"),
                result(matched = "来ます", expression = "来る", reading = "くる"),
                result(matched = "来る", expression = "来る", reading = "くる"),
            ),
        )

        AnkiCardCreator.buildSentenceFuriganaPlain(sentence, dictionary) shouldBe
            "来[こ]ない 来[き]た 来[き]ます 来[く]る"
    }

    @Test
    fun `kyujitai kuru shares the same irregular stem table`() {
        // The Yomitan corpus contains the kyūjitai spelling; before the stem table was keyed on
        // (expression, reading) it fell to the generic alignment and rendered `來[く]た`.
        val sentence = "來た來ない"
        val dictionary = access(
            listOf(
                result(matched = "來た", expression = "來る", reading = "くる"),
                result(matched = "來ない", expression = "來る", reading = "くる"),
            ),
        )

        AnkiMarkerEngine.resolveSentenceFuriganaSegments("來た", "來る", "くる") shouldBe
            listOf("來" to "き", "た" to "")
        AnkiCardCreator.buildSentenceFuriganaPlain(sentence, dictionary) shouldBe "來[き]た 來[こ]ない"
    }

    @Test
    fun `opening punctuation before kanji inserts the Anki ruby separator`() {
        val dictionary = access(listOf(result(matched = "大量", expression = "大量", reading = "たいりょう")))

        AnkiCardCreator.buildSentenceFuriganaPlain("「大量」", dictionary) shouldBe "「 大量[たいりょう]」"
    }

    @Test
    fun `a match that shares nothing with the dictionary expression stays bare text`() {
        AnkiMarkerEngine.resolveSentenceFuriganaSegments(
            matched = "漢字x",
            expression = "別語",
            reading = "べつご",
        ) shouldBe listOf("漢字x" to "")
    }

    @Test
    fun `an unreadable entry listed first loses to the readable entry for the same span`() {
        val dictionary = accessGroups(
            // Two dictionary entries for the same scanned span: the first carries no reading, so it
            // can produce no furigana; the second does.
            listOf(result(matched = "仮名", expression = "仮名", reading = "")),
            listOf(result(matched = "仮名", expression = "仮名", reading = "かな")),
        )

        AnkiCardCreator.buildSentenceFuriganaPlain("仮名", dictionary) shouldBe "仮名[かな]"
    }
}
// KUN <--
