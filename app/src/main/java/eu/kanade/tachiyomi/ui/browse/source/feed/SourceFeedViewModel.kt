package eu.kanade.tachiyomi.ui.browse.source.feed

import android.app.Application
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.icerock.moko.resources.StringResource
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import eu.kanade.core.preference.asState
import eu.kanade.domain.source.SavedSearchFilters
import eu.kanade.domain.source.interactor.GetExhSavedSearch
import eu.kanade.domain.source.interactor.GetIncognitoState
import eu.kanade.domain.source.interactor.ToggleIncognito
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.presentation.browse.SourceFeedUI
import eu.kanade.presentation.util.formattedMessage
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.getFilterListOrEmpty
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.online.all.MangaDex
import eu.kanade.tachiyomi.ui.browse.feed.MaxFeedItems
import eu.kanade.tachiyomi.util.system.toast
import exh.log.xLogE
import exh.source.EH_PACKAGE
import exh.source.LOCAL_SOURCE_PACKAGE
import exh.source.getMainSource
import exh.source.isEhBasedSource
import exh.util.nullIfBlank
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext
import mihon.core.metro.AppCoroutineScope
import mihon.domain.manga.model.toDomainManga
import tachiyomi.core.common.util.QuerySanitizer.sanitize
import tachiyomi.core.common.util.lang.SubscriberGate
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.launchNonCancellable
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.source.interactor.CountFeedSavedSearchBySourceId
import tachiyomi.domain.source.interactor.DeleteFeedSavedSearchById
import tachiyomi.domain.source.interactor.DeleteSavedSearchById
import tachiyomi.domain.source.interactor.GetFeedSavedSearchBySourceId
import tachiyomi.domain.source.interactor.GetSavedSearchById
import tachiyomi.domain.source.interactor.GetSavedSearchBySourceIdFeed
import tachiyomi.domain.source.interactor.InsertFeedSavedSearch
import tachiyomi.domain.source.interactor.ReorderFeed
import tachiyomi.domain.source.interactor.ReorderSavedSearch
import tachiyomi.domain.source.interactor.UpdateSavedSearch
import tachiyomi.domain.source.interactor.UpsertSavedSearch
import tachiyomi.domain.source.model.EXHSavedSearch
import tachiyomi.domain.source.model.FeedSavedSearch
import tachiyomi.domain.source.model.SavedSearch
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.i18n.kmk.KMR
import tachiyomi.i18n.sy.SYMR
import tachiyomi.source.local.isLocal
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.Executors
import kotlin.time.Duration.Companion.seconds
import tachiyomi.domain.manga.model.Manga as DomainManga

@AssistedInject
class SourceFeedViewModel(
    @Assisted val sourceId: Long,
    uiPreferences: UiPreferences,
    private val sourceManager: SourceManager,
    private val getManga: GetManga,
    private val networkToLocalManga: NetworkToLocalManga,
    getFeedSavedSearchBySourceId: GetFeedSavedSearchBySourceId,
    private val getSavedSearchBySourceIdFeed: GetSavedSearchBySourceIdFeed,
    private val countFeedSavedSearchBySourceId: CountFeedSavedSearchBySourceId,
    private val insertFeedSavedSearch: InsertFeedSavedSearch,
    private val deleteFeedSavedSearchById: DeleteFeedSavedSearchById,
    private val getSavedSearchById: GetSavedSearchById,
    private val updateSavedSearch: UpdateSavedSearch,
    private val upsertSavedSearch: UpsertSavedSearch,
    private val deleteSavedSearchById: DeleteSavedSearchById,
    private val getExhSavedSearch: GetExhSavedSearch,
    private val reorderSavedSearch: ReorderSavedSearch,
    // KMK -->
    private val reorderFeed: ReorderFeed,
    getIncognitoState: GetIncognitoState,
    private val toggleIncognito: ToggleIncognito,
    private val extensionManager: ExtensionManager,
    sourcePreferences: SourcePreferences,
    // KMK <--
) : ViewModel() {

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(sourceId: Long): SourceFeedViewModel
    }

    // SY -->
    // The `state` → `mutableState` split that runs through this file (including inside the KMK
    // blocks below) is part of this port; the KMK code only had its identifier renamed.
    private val subscriberGate = SubscriberGate()

    private val mutableState = MutableStateFlow<SourceFeedState>(SourceFeedState())

    // Keeps the source feed while it's hidden, but holds back database updates until it's shown again
    val state: StateFlow<SourceFeedState> = mutableState
        .stateIn(viewModelScope + subscriberGate, subscriberGate.whileSubscribed(5.seconds), SourceFeedState())

    private val source: Source? get() = mutableState.value.source
    // SY <--

    // KMK -->
    // Komikku's MangaDex, which the follows need, not the extension's own source kept when building it failed
    val sourceIsMangaDex get() = source?.getMainSource<MangaDex>() != null
    // KMK <--

    // KUN -->
    private val coroutineDispatcher = Dispatchers.IO.limitedParallelism(5)
    // KUN <--

    val startExpanded by uiPreferences.expandFilters.asState(viewModelScope)

    // KMK -->
    var incognitoMode = mutableStateOf(false)
    // KMK <--

    init {
        viewModelScope.launchIO {
            val source = sourceManager.getOrStub(sourceId)
            mutableState.update { it.copy(source = source) }

            setFilters(/* KMK --> */ source.getFilterListOrEmpty() /* KMK <-- */)

            // KMK -->
            reloadSavedSearches()

            getFeedSavedSearchBySourceId.subscribe(source.id)
                .onEach {
                    val items = getSourcesToGetFeed(it)
                    mutableState.update { state ->
                        state.copy(
                            items = items,
                        )
                    }
                    getFeed(items)
                }
                .launchIn(viewModelScope + subscriberGate)
            // KMK <--
        }

        // KMK -->
        getIncognitoState.subscribe(sourceId)
            .onEach {
                if (!it) sourcePreferences.lastUsedSource.set(sourceId)
                incognitoMode.value = it
            }
            .launchIn(viewModelScope)
        // KMK <--
    }

    // KMK-->
    fun toggleIncognitoMode() {
        viewModelScope.launchIO {
            val packageName = when {
                source is StubSource -> null
                source?.isLocal() == true -> LOCAL_SOURCE_PACKAGE
                source?.isEhBasedSource() == true -> EH_PACKAGE
                else -> extensionManager.getExtensionPackage(sourceId)
            }
            packageName?.let {
                toggleIncognito.await(it, !incognitoMode.value)
            }
        }
    }

    fun resetFilters() {
        setFilters(source?.getFilterListOrEmpty() ?: FilterList())
        reloadSavedSearches()
    }
    // KMK <--

    fun setFilters(filters: FilterList) {
        mutableState.update { it.copy(filters = filters) }
    }

    private suspend fun hasTooManyFeeds(): Boolean {
        val source = source ?: return false
        return countFeedSavedSearchBySourceId.await(source.id) > MaxFeedItems
    }

    fun createFeed(savedSearchId: Long) {
        viewModelScope.launchNonCancellable {
            val source = source ?: return@launchNonCancellable
            insertFeedSavedSearch.await(
                FeedSavedSearch(
                    id = -1,
                    source = source.id,
                    savedSearch = savedSearchId,
                    global = false,
                    feedOrder = 0,
                ),
            )
        }
    }

    fun deleteFeed(feed: FeedSavedSearch) {
        viewModelScope.launchNonCancellable {
            deleteFeedSavedSearchById.await(feed.id)
        }
    }

    // KMK -->
    fun changeOrder(feed: FeedSavedSearch, newIndex: Int) {
        viewModelScope.launch {
            reorderFeed.changeOrder(feed, newIndex, false)
        }
    }
    // KMK <--

    private suspend fun getSourcesToGetFeed(feedSavedSearch: List<FeedSavedSearch>): List<SourceFeedUI> {
        val source = source ?: return emptyList()
        val savedSearches = getSavedSearchBySourceIdFeed.await(source.id)
            .associateBy { it.id }

        return (
            listOfNotNull(
                if (source.supportsLatest) {
                    SourceFeedUI.Latest(null)
                } else {
                    null
                },
                SourceFeedUI.Browse(null),
            ) + feedSavedSearch
                .map { SourceFeedUI.SourceSavedSearch(it, savedSearches[it.savedSearch]!!, null) }
            )
            .toList()
    }

    // KMK -->
    private val hideInLibraryFeedItems = sourcePreferences.hideInLibraryFeedItems.get()
    // KMK <--

    /**
     * Initiates get manga per feed.
     */
    private fun getFeed(feedSavedSearch: List<SourceFeedUI>) {
        viewModelScope.launch {
            val source = source ?: return@launch
            feedSavedSearch.map { sourceFeed ->
                async {
                    val page = try {
                        withContext(coroutineDispatcher) {
                            when (sourceFeed) {
                                is SourceFeedUI.Browse -> source.getPopularManga(1)
                                is SourceFeedUI.Latest -> source.getLatestUpdates(1)
                                is SourceFeedUI.SourceSavedSearch -> source.getSearchManga(
                                    page = 1,
                                    query = sourceFeed.savedSearch.query?.sanitize().orEmpty(),
                                    filters = SavedSearchFilters.deserialize(sourceFeed.savedSearch) { source.getFilterList() }
                                        ?: FilterList(),
                                )
                            }
                        }.mangas
                        // KMK -->
                        // Throwable, not Exception: an Error from an extension (TODO(), a class missing from the app)
                        // would crash the app. The feed only shows empty, so log the Error's stack trace.
                    } catch (e: Throwable) {
                        if (e is Error) {
                            this@SourceFeedViewModel.xLogE(
                                "Feed failed in ${source.name} (${source.lang}, ${source.id})",
                                e,
                            )
                        }
                        // KMK <--
                        emptyList()
                    }

                    val titles = withIOContext {
                        val localMangas = page.map { it.toDomainManga(source.id) }
                            .distinctBy { it.url }
                            .let { networkToLocalManga(it) }
                        // KMK -->
                        // KUN -->
                        // Resolve membership before filtering so a Hitomi favourite filed under
                        // another language source is hidden too.
                        if (!hideInLibraryFeedItems) {
                            localMangas
                        } else {
                            val shown = mutableListOf<DomainManga>()
                            for (manga in localMangas) {
                                val resolved = getManga.awaitForMembership(manga.url, manga.source) ?: manga
                                if (!resolved.favorite) shown += manga
                            }
                            shown
                        }
                        // KUN <--
                        // KMK <--
                    }

                    mutableState.update { state ->
                        state.copy(
                            items = state.items.map { item ->
                                if (item.id == sourceFeed.id) sourceFeed.withResults(titles) else item
                            }.toList(),
                        )
                    }
                }
            }.awaitAll()
        }
    }

    // KUN -->
    /**
     * Membership stream used by [getManga]: a Hitomi-family source resolves across the family, and
     * a missing row falls back to the current listing row instead of retaining a stale one.
     */
    internal fun membershipFlow(initialManga: DomainManga): Flow<DomainManga> =
        getManga.subscribeForMembership(initialManga.url, initialManga.source)
            .map { it ?: initialManga }

    @Composable
    fun getManga(initialManga: DomainManga): State<DomainManga> {
        return produceState(initialValue = initialManga) {
            membershipFlow(initialManga).collectLatest { value = it }
        }
    }
    // KUN <--
    // KMK -->
    private fun reloadSavedSearches() {
        viewModelScope.launchIO {
            val searches = loadSearches()
            mutableState.update { it.copy(savedSearches = searches) }
        }
    }
    // KMK <--

    private suspend fun loadSearches(): List<EXHSavedSearch> {
        val source = source ?: return emptyList()
        return getExhSavedSearch.await(source.id, /* KMK --> */ source::getFilterListOrEmpty /* KMK <-- */)
            .toList()
    }

    fun onFilter(onBrowseClick: (query: String?, filters: String?) -> Unit) {
        viewModelScope.launchIO {
            val source = source ?: return@launchIO
            val allDefault = mutableState.value.filters == /* KMK --> */ source.getFilterListOrEmpty() /* KMK <-- */
            dismissDialog()
            if (allDefault) {
                onBrowseClick(
                    mutableState.value.searchQuery?.nullIfBlank(),
                    null,
                )
            } else {
                onBrowseClick(
                    mutableState.value.searchQuery?.nullIfBlank(),
                    SavedSearchFilters.serialize(mutableState.value.filters),
                )
            }
        }
    }

    /** Open a saved search */
    fun onSavedSearch(
        // KMK -->
        loadedSearch: EXHSavedSearch,
        // KMK <--
        onBrowseClick: (query: String?, searchId: Long) -> Unit,
        onToast: (StringResource) -> Unit,
    ) {
        viewModelScope.launchIO {
            // KMK -->
            // KUN -->
            val source = source ?: return@launchIO
            // KUN <--
            val search = getExhSavedSearch.awaitOne(loadedSearch.id, source::getFilterListOrEmpty) ?: loadedSearch
            // KMK <--

            if (search.filterList == null && mutableState.value.filters.isNotEmpty()) {
                withUIContext {
                    onToast(SYMR.strings.save_search_invalid)
                }
                return@launchIO
            }

            val allDefault = search.filterList != null &&
                search.filterList == /* KMK --> */ source.getFilterListOrEmpty() /* KMK <-- */
            dismissDialog()

            if (!allDefault) {
                onBrowseClick(
                    mutableState.value.searchQuery?.nullIfBlank(),
                    search.id,
                )
            }
        }
    }

    fun onSavedSearchAddToFeed(
        search: EXHSavedSearch,
        onToast: (StringResource) -> Unit,
    ) {
        viewModelScope.launchIO {
            if (hasTooManyFeeds()) {
                withUIContext {
                    onToast(KMR.strings.too_many_in_feed)
                }
                return@launchIO
            }
            openAddFeed(search.id, search.name)
        }
    }

    fun onSavedSearchRename(search: EXHSavedSearch) {
        mutableState.update { it.copy(dialog = Dialog.RenameSavedSearch(search.id, search.name)) }
    }

    fun onSavedSearchUpdate(search: EXHSavedSearch) {
        mutableState.update { it.copy(dialog = Dialog.UpdateSavedSearch(search.name)) }
    }

    fun updateSearch(name: String, onToast: (StringResource) -> Unit) {
        viewModelScope.launch {
            val query = mutableState.value.searchQuery?.takeIf { it.isNotBlank() }?.trim()
            val filterList = mutableState.value.filters
            val filtersJson = try {
                SavedSearchFilters.serialize(filterList)
            } catch (_: Exception) {
                withContext(Dispatchers.Main) {
                    onToast(SYMR.strings.save_search_invalid)
                }
                return@launch
            }
            upsertSavedSearch.await(
                source = sourceId,
                name = name,
                query = query,
                filtersJson = filtersJson,
            )
        }
    }

    fun onSavedSearchDelete(search: EXHSavedSearch) {
        mutableState.update { it.copy(dialog = Dialog.DeleteSavedSearch(search.id, search.name)) }
    }

    fun renameSearch(id: Long, name: String, onToast: (StringResource) -> Unit) {
        viewModelScope.launch {
            val search = getSavedSearchById.awaitOrNull(id) ?: return@launch
            try {
                updateSavedSearch.await(id, name, search.query, search.filtersJson)
            } catch (_: Exception) {
                withContext(Dispatchers.Main) {
                    onToast(SYMR.strings.save_search_invalid_name)
                }
            }
        }
    }

    fun deleteSearch(savedSearchId: Long) {
        viewModelScope.launch {
            deleteSavedSearchById.await(savedSearchId)
        }
    }

    fun onSavedSearchReorder(orderedIds: List<Long>) {
        viewModelScope.launch {
            reorderSavedSearch.changeOrder(sourceId, orderedIds)
            mutableState.update { state ->
                val byId = state.savedSearches.associateBy { it.id }
                state.copy(savedSearches = orderedIds.mapNotNull { byId[it] })
            }
        }
    }

    fun onMangaDexRandom(onRandomFound: (String) -> Unit) {
        viewModelScope.launchIO {
            val source = source ?: return@launchIO
            // KMK -->
            // Nothing caught a failure here (offline, an error from MangaDex, an Error from the extension), which
            // crashed the app
            val random = try {
                source.getMainSource<MangaDex>()?.fetchRandomMangaUrl()
            } catch (e: Throwable) {
                // Rethrows only this coroutine's own cancellation: a CancellationException from the extension (its
                // own timeout) is a failure like any other
                ensureActive()
                this@SourceFeedViewModel.xLogE("Failed to get a random title from ${source.name}", e)
                val context = Injekt.get<Application>()
                withUIContext { context.toast(with(context) { e.formattedMessage }) }
                null
            } ?: return@launchIO
            // KMK <--
            onRandomFound(random)
        }
    }

    fun search(query: String?) {
        mutableState.update { it.copy(searchQuery = query) }
    }

    fun openFilterSheet() {
        mutableState.update { it.copy(dialog = Dialog.Filter) }
    }

    fun openDeleteFeed(feed: FeedSavedSearch) {
        mutableState.update { it.copy(dialog = Dialog.DeleteFeed(feed)) }
    }

    // KMK -->
    fun openActionsDialog(
        feed: SourceFeedUI.SourceSavedSearch,
    ) {
        viewModelScope.launchIO {
            mutableState.update { state ->
                state.copy(
                    dialog = Dialog.FeedActions(
                        feedItem = feed,
                    ),
                )
            }
        }
    }

    fun showDialog(dialog: Dialog) {
        if (!mutableState.value.isLoading) {
            mutableState.update {
                it.copy(dialog = dialog)
            }
        }
    }
    // KMK <--

    private fun openAddFeed(feedId: Long, name: String) {
        mutableState.update { it.copy(dialog = Dialog.AddFeed(feedId, name)) }
    }

    fun dismissDialog() {
        mutableState.update { it.copy(dialog = null) }
    }

    sealed class Dialog {
        data object Filter : Dialog()
        data class DeleteFeed(val feed: FeedSavedSearch) : Dialog()
        data class AddFeed(val feedId: Long, val name: String) : Dialog()
        // KMK -->
        data class FeedActions(
            val feedItem: SourceFeedUI.SourceSavedSearch,
        ) : Dialog()
        // KMK <--
        data class RenameSavedSearch(val id: Long, val name: String) : Dialog()
        data class UpdateSavedSearch(val name: String) : Dialog()
        data class DeleteSavedSearch(val id: Long, val name: String) : Dialog()
    }

    // KUN -->
    // No onCleared() needed: Dispatchers.IO.limitedParallelism requires no explicit shutdown.
    // KUN <--
}

@Immutable
data class SourceFeedState(
    val searchQuery: String? = null,
    val source: Source? = null,
    val items: List<SourceFeedUI> = listOf(),
    val filters: FilterList = FilterList(),
    val savedSearches: List<EXHSavedSearch> = listOf(),
    val dialog: SourceFeedViewModel.Dialog? = null,
) {
    val isLoading
        get() = items.isEmpty()
}
