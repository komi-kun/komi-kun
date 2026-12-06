package eu.kanade.domain.chapter.interactor

import dev.zacsweers.metro.Inject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import tachiyomi.domain.chapter.repository.ChapterRepository

@Inject
class GetAvailableScanlators(
    private val repository: ChapterRepository,
) {

    suspend fun await(mangaId: Long): Set<String> {
        return repository.getScanlatorsByMangaId(mangaId).toSet()
    }

    fun subscribe(mangaId: Long): Flow<Set<String>> {
        return repository.getScanlatorsByMangaIdAsFlow(mangaId)
            .map { it.toSet() }
    }

    // SY -->
    suspend fun awaitMerge(mangaId: Long): Set<String> {
        return repository.getScanlatorsByMergeId(mangaId)
            .cleanupAvailableScanlators()
    }

    fun subscribeMerge(mangaId: Long): Flow<Set<String>> {
        return repository.getScanlatorsByMergeIdAsFlow(mangaId)
            .map { it.cleanupAvailableScanlators() }
    }
    // SY <--
}
