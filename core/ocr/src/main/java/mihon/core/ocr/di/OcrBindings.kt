// SPDX-License-Identifier: GPL-3.0-or-later
package mihon.core.ocr.di

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.BindingContainer
import dev.zacsweers.metro.Provides
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.network.NetworkHelper
import komikun.network.KunRouteTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.Json
import mihon.core.metro.AppCoroutineScope
import mihon.core.ocr.OcrEngine
import mihon.core.ocr.OcrPreferences
import mihon.core.ocr.cache.OcrCacheManager
import mihon.core.ocr.cache.OcrJob
import mihon.core.ocr.cache.OcrManager
import mihon.core.ocr.cache.OcrStore
import mihon.core.ocr.merge.OcrLineMerger
import mihon.core.ocr.merge.OwOCRMerger
import mihon.core.ocr.paddle.ModelDownloader
import mihon.core.ocr.paddle.PaddleOcrEngine
import tachiyomi.core.common.preference.DictionaryOcrPreferences
import tachiyomi.core.common.preference.PreferenceStore

/**
 * Metro bindings for :core:ocr (contract §3.6).
 *
 * Created empty by W1 and registered in `AppGraph.bindingContainers`; W3 fills it with the OCR
 * services. The concrete services are plain classes wired here (rather than `@Inject` constructors)
 * so the module keeps a single, reviewable list of what it contributes — mirroring
 * `DictionaryBindings`. Interface seams ([OcrEngine], [OcrLineMerger]) are bound to their Paddle /
 * OwOCR implementations.
 */
@BindingContainer
object OcrBindings {

    @Provides
    @SingleIn(AppScope::class)
    fun providesOcrEngine(context: Context, preferences: OcrPreferences): OcrEngine =
        PaddleOcrEngine(context, preferences)

    @Provides
    @SingleIn(AppScope::class)
    fun providesOcrLineMerger(): OcrLineMerger = OwOCRMerger()

    @Provides
    @SingleIn(AppScope::class)
    fun providesOcrPreferences(preferenceStore: PreferenceStore): OcrPreferences = OcrPreferences(preferenceStore)

    @Provides
    @SingleIn(AppScope::class)
    fun providesOcrCacheManager(context: Context, json: Json): OcrCacheManager = OcrCacheManager(context, json)

    @Provides
    @SingleIn(AppScope::class)
    fun providesOcrStore(context: Context, json: Json): OcrStore = OcrStore(context, json)

    @Provides
    @SingleIn(AppScope::class)
    fun providesOcrManager(
        engine: OcrEngine,
        merger: OcrLineMerger,
        cacheManager: OcrCacheManager,
        store: OcrStore,
        preferences: OcrPreferences,
        // KUN -->
        dictionaryOcr: DictionaryOcrPreferences,
        // KUN <--
        @AppCoroutineScope scope: CoroutineScope,
    ): OcrManager = OcrManager(
        engine = engine,
        merger = merger,
        cacheManager = cacheManager,
        store = store,
        preferences = preferences,
        // KUN -->
        dictionaryOcr = dictionaryOcr,
        // KUN <--
        scope = scope,
    )

    @Provides
    @SingleIn(AppScope::class)
    fun providesModelDownloader(
        context: Context,
        networkHelper: NetworkHelper,
        json: Json,
        preferences: OcrPreferences,
        // KUN -->
        dictionaryOcr: DictionaryOcrPreferences,
        // KUN <--
    ): ModelDownloader = ModelDownloader(
        context = context,
        // KUN -->
        // OCR model downloads follow the OCR_MODELS VPN target route (default direct; generation-aware).
        clientProvider = { networkHelper.targetClient(KunRouteTarget.OCR_MODELS) },
        // KUN <--
        json = json,
        preferences = preferences,
        // KUN -->
        dictionaryOcr = dictionaryOcr,
        // KUN <--
    )

    @Provides
    @SingleIn(AppScope::class)
    fun providesOcrJob(
        manager: OcrManager,
        @AppCoroutineScope scope: CoroutineScope,
    ): OcrJob = OcrJob(manager, scope)
}
