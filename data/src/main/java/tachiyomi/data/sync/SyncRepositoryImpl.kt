package tachiyomi.data.sync

import app.cash.sqldelight.async.coroutines.awaitAsList
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import komikun.hitomi.HitomiIdentity
import komikun.hitomi.HitomiUrl
import komikun.sync.LiveMangaTombstoneRow
import komikun.sync.TombstoneIdentity
import tachiyomi.data.Database
import tachiyomi.data.manga.MangaMapper
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.sync.repository.SyncRepository

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class SyncRepositoryImpl(
    private val database: Database,
) : SyncRepository {

    override suspend fun resetSyncing() {
        database.transaction {
            database.mangaQueries.resetIsSyncing()
            database.chapterQueries.resetIsSyncing()
            database.categoryQueries.resetIsSyncing()
            database.source_categoryQueries.resetIsSyncing()
        }
    }

    override suspend fun getMangasToSync(removedSince: Long): List<Manga> {
        return database.mangaQueries
            .getMangasToSync(removedSince, MangaMapper::mapManga)
            .awaitAsList()
    }

    override suspend fun getAllManga(): List<Manga> {
        return database.mangaQueries
            .getAllManga(MangaMapper::mapManga)
            .awaitAsList()
    }

    override suspend fun getMangasModifiedSince(since: Long): List<Manga> {
        return database.mangaQueries
            .getMangasModifiedSince(since, MangaMapper::mapManga)
            .awaitAsList()
    }

    // KUN -->
    override suspend fun markForForcePush(version: Long, lastModifiedAt: Long, bumpCategories: Boolean) {
        database.transaction {
            database.mangaQueries.forcePushVersions(version, lastModifiedAt)
            database.chapterQueries.forcePushVersions(version, lastModifiedAt)
            if (bumpCategories) {
                database.categoryQueries.forcePushVersions(version, lastModifiedAt)
            }
        }
    }
    // KUN <--

    // KUN -->
    override suspend fun deleteManga(mangaId: Long) {
        database.mangaQueries.deleteById(mangaId)
    }

    override suspend fun getMangaTombstoneCandidates(
        identities: Collection<TombstoneIdentity>,
    ): List<LiveMangaTombstoneRow> {
        if (identities.isEmpty()) return emptyList()
        val normalized = identities.mapTo(HashSet()) {
            HitomiIdentity.normalizeIdentity(it.sourceId, it.url)
        }
        val exactSources = LinkedHashSet<Long>()
        val exactUrls = LinkedHashSet<String>()
        val hitomiSources = LinkedHashSet<Long>()
        val galleryIds = LinkedHashSet<String>()
        fun addExact(sourceId: Long, url: String) {
            exactSources += sourceId
            exactUrls += url
        }
        identities.forEach { addExact(it.sourceId, it.url) }
        normalized.forEach { (sourceId, url) ->
            addExact(sourceId, url)
            if (HitomiIdentity.isHitomiSourceId(sourceId)) {
                val aliases = if (sourceId == HitomiIdentity.SOURCE_IDS.first()) {
                    listOf(sourceId, HitomiIdentity.OLD_SOURCE_ID)
                } else {
                    listOf(sourceId)
                }
                aliases.forEach { alias ->
                    addExact(alias, url)
                    hitomiSources += alias
                }
                HitomiUrl.hlIdFromUrl(url)?.let { galleryIds += it }
            }
        }

        val rows = LinkedHashMap<Long, LiveMangaTombstoneRow>()
        suspend fun collect(projected: List<LiveMangaTombstoneRow>) {
            projected.forEach { row ->
                // Verify the exact normalized identity in Kotlin: cross-product source/url chunks
                // and broad gallery LIKE patterns can include a target-source row with another
                // target's url, and only a real identity match may cancel a tombstone.
                if (HitomiIdentity.normalizeIdentity(row.sourceId, row.url) in normalized) {
                    rows.putIfAbsent(row.id, row)
                }
            }
        }

        val sourceList = exactSources.toList()
        val urlList = exactUrls.toList()
        for (sourceChunk in sourceList.chunked(MAX_TOMBSTONE_BOUND_IDS)) {
            for (urlChunk in urlList.chunked(MAX_TOMBSTONE_BOUND_IDS)) {
                collect(
                    database.mangaQueries.getMangaTombstoneCandidatesBySourceAndUrl(
                        sourceIds = sourceChunk,
                        urls = urlChunk,
                        mapper = { id, sourceId, remoteUrl, lastModifiedAt ->
                            LiveMangaTombstoneRow(id, sourceId, remoteUrl, lastModifiedAt)
                        },
                    ).awaitAsList(),
                )
            }
        }
        val hitomiSourceList = hitomiSources.toList()
        for (galleryId in galleryIds) {
            for (sourceChunk in hitomiSourceList.chunked(MAX_TOMBSTONE_BOUND_IDS)) {
                collect(
                    database.mangaQueries.getMangaTombstoneGalleryCandidates(
                        sourceIds = sourceChunk,
                        slashPattern = "%/$galleryId.html%",
                        dashPattern = "%-$galleryId.html%",
                        slashBarePattern = "%/$galleryId%",
                        dashBarePattern = "%-$galleryId%",
                        mapper = { id, sourceId, remoteUrl, lastModifiedAt ->
                            LiveMangaTombstoneRow(id, sourceId, remoteUrl, lastModifiedAt)
                        },
                    ).awaitAsList(),
                )
            }
        }
        return rows.values.toList()
    }
    // KUN <--

    private companion object {
        /** Bind ids per statement: SQLite allows 999 variables before Android 11. */
        const val MAX_TOMBSTONE_BOUND_IDS = 400
    }
}
