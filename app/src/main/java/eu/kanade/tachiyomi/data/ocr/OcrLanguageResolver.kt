// SPDX-License-Identifier: GPL-3.0-or-later
// KUN -->
// The one place a chapter's OCR language is resolved. The OCR cache key does not include language,
// so a component that drifted would read a page back in a different language with nothing to notice.
// KUN <--
package eu.kanade.tachiyomi.data.ocr

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.ui.dictionary.DictionaryPreferences
import mihon.core.ocr.OcrLanguage

/**
 * Resolves a chapter's `OcrLanguage` from its dictionary profile (manga → source → global), falling
 * back to [DEFAULT_LANGUAGE] when the profile names a language the engine does not have.
 */
@Inject
@SingleIn(AppScope::class)
class OcrLanguageResolver(
    private val dictionaryPreferences: DictionaryPreferences,
) {
    fun resolve(mangaId: Long, sourceId: Long): OcrLanguage {
        val profile = dictionaryPreferences.profileResolver.resolve(mangaId = mangaId, sourceId = sourceId)
        return OcrLanguage.entries.firstOrNull { it.bcp47.equals(profile.languageCode, ignoreCase = true) }
            ?: DEFAULT_LANGUAGE
    }

    private companion object {
        private val DEFAULT_LANGUAGE = OcrLanguage.JAPANESE
    }
}
