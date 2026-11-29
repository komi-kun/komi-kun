// SPDX-License-Identifier: GPL-3.0-or-later
// KUN -->
// The one place a chapter's OCR language is resolved.
//
// Three components used to carry their own verbatim copy of this (the download-time inline run, the
// queue worker's chapter resolver and the reader's block loader). The OCR cache key does **not**
// include the language, so a copy that drifted would file a page under a key another component reads
// back in a different language — the overlay would then show the wrong language's text, or the
// dictionary lookup would pick the wrong profile, with nothing to notice it.
// KUN <--
package eu.kanade.tachiyomi.data.ocr

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.ui.dictionary.DictionaryPreferences
import mihon.core.ocr.OcrLanguage

/**
 * Resolves the `OcrLanguage` a chapter must be recognised in: the manga's dictionary profile (which
 * falls back to the source's, then to the global one) mapped onto the engine's languages, defaulting
 * to [DEFAULT_LANGUAGE] when the profile names one the engine does not have.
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
