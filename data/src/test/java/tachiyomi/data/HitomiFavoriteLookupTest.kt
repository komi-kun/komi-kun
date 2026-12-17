// KUN -->
package tachiyomi.data

import app.cash.sqldelight.async.coroutines.await
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.kotest.matchers.shouldBe
import komikun.hitomi.HitomiIdentity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import tachiyomi.data.manga.MangaRepositoryImpl
import tachiyomi.domain.manga.model.Manga
import kotlin.time.Instant

/**
 * The delegated Hitomi family shares gallery ids across language sources, so browse/search/feed
 * membership lookups resolve the user's favourite across the whole family, preferring the source
 * that rendered the listing. Only favourites are membership; non-favourites and non-Hitomi sources
 * keep their exact semantics.
 */
class HitomiFavoriteLookupTest {

    private val allSource = HitomiIdentity.SOURCE_IDS.first()
    private val enSource = HitomiIdentity.SOURCE_IDS[1]
    private val idSource = HitomiIdentity.SOURCE_IDS[2]
    private val jvSource = HitomiIdentity.SOURCE_IDS[3]

    @Test
    fun `preferred favorite wins and another language favorite is found`() {
        runBlocking {
            withRepository { repository ->
                val canonicalUrl = "https://hitomi.la/galleries/601.html"
                val en = insertFavorite(repository, enSource, "/doujinshi/en-slug-601.html", title = "EN")
                val jv = insertFavorite(repository, jvSource, "/imageset/jv-slug-601.html", title = "JV")

                en.url shouldBe canonicalUrl
                jv.url shouldBe canonicalUrl
                repository.getFavoriteMangaByUrlAndSourceIds(
                    "/manga/listing-slug-601.html",
                    HitomiIdentity.SOURCE_IDS,
                    preferredSourceId = jvSource,
                )?.id shouldBe jv.id
                repository.getFavoriteMangaByUrlAndSourceIds(
                    canonicalUrl,
                    HitomiIdentity.SOURCE_IDS,
                    preferredSourceId = enSource,
                )?.id shouldBe en.id
                // A preferred source without a row falls back to the lowest id favourite.
                repository.getFavoriteMangaByUrlAndSourceIds(
                    canonicalUrl,
                    HitomiIdentity.SOURCE_IDS,
                    preferredSourceId = idSource,
                )?.id shouldBe en.id
            }
        }
    }

    @Test
    fun `a nonfavorite exact shadow does not hide a foreign hitomi favorite`() {
        runBlocking {
            withRepository { repository ->
                val canonicalUrl = "https://hitomi.la/galleries/602.html"
                val shadow = insertManga(repository, enSource, canonicalUrl, favorite = false, title = "Shadow")
                val favorite = insertFavorite(repository, idSource, "/manga/id-slug-602.html", title = "Favorite")

                (shadow.id != favorite.id) shouldBe true
                repository.getFavoriteMangaByUrlAndSourceIds(
                    canonicalUrl,
                    HitomiIdentity.SOURCE_IDS,
                    preferredSourceId = enSource,
                )?.id shouldBe favorite.id
            }
        }
    }

    @Test
    fun `no favorite returns null and nonfavorites are excluded`() {
        runBlocking {
            withRepository { repository ->
                val canonicalUrl = "https://hitomi.la/galleries/603.html"
                insertManga(repository, enSource, canonicalUrl, favorite = false, title = "Shadow")

                repository.getFavoriteMangaByUrlAndSourceIds(
                    canonicalUrl,
                    HitomiIdentity.SOURCE_IDS,
                    preferredSourceId = enSource,
                ) shouldBe null
                repository.getFavoriteMangaByUrlAndSourceIdsAsFlow(
                    canonicalUrl,
                    HitomiIdentity.SOURCE_IDS,
                    preferredSourceId = enSource,
                ).first() shouldBe null
            }
        }
    }

    @Test
    fun `multiple favorites order by preferred exact source then lowest id`() {
        runBlocking {
            withRepository { repository ->
                val canonicalUrl = "https://hitomi.la/galleries/604.html"
                val en = insertFavorite(repository, enSource, canonicalUrl, title = "EN")
                val id = insertFavorite(repository, idSource, canonicalUrl, title = "ID")
                val jv = insertFavorite(repository, jvSource, canonicalUrl, title = "JV")

                (en.id < id.id && id.id < jv.id) shouldBe true
                // Preferred exact source wins even when it has the highest id.
                repository.getFavoriteMangaByUrlAndSourceIds(
                    "/doujinshi/listing-604.html",
                    HitomiIdentity.SOURCE_IDS,
                    preferredSourceId = jvSource,
                )?.id shouldBe jv.id
                // With several favorites and no preferred row, the lowest id wins.
                repository.getFavoriteMangaByUrlAndSourceIds(
                    canonicalUrl,
                    HitomiIdentity.SOURCE_IDS,
                    preferredSourceId = allSource,
                )?.id shouldBe en.id
            }
        }
    }

    @Test
    fun `empty source ids guard returns null`() {
        runBlocking {
            withRepository { repository ->
                repository.getFavoriteMangaByUrlAndSourceIds(
                    "https://hitomi.la/galleries/605.html",
                    emptyList(),
                    preferredSourceId = enSource,
                ) shouldBe null
                repository.getFavoriteMangaByUrlAndSourceIdsAsFlow(
                    "https://hitomi.la/galleries/605.html",
                    emptyList(),
                    preferredSourceId = enSource,
                ).first() shouldBe null
            }
        }
    }

    @Test
    fun `non hitomi sources keep exact url semantics`() {
        runBlocking {
            withRepository { repository ->
                val storedUrl = "/doujinshi/slug-606.html"
                val favorite = insertFavorite(repository, OTHER_SOURCE, storedUrl, title = "Other")

                favorite.url shouldBe storedUrl
                repository.getFavoriteMangaByUrlAndSourceIds(
                    storedUrl,
                    listOf(OTHER_SOURCE),
                    preferredSourceId = OTHER_SOURCE,
                )?.id shouldBe favorite.id
                repository.getFavoriteMangaByUrlAndSourceIds(
                    "https://hitomi.la/galleries/606.html",
                    listOf(OTHER_SOURCE),
                    preferredSourceId = OTHER_SOURCE,
                ) shouldBe null
            }
        }
    }

    @Test
    fun `reactive family lookup emits when a favorite is added`() {
        runBlocking {
            withRepository { repository ->
                val listingUrl = "/manga/listing-slug-607.html"
                val canonicalUrl = "https://hitomi.la/galleries/607.html"
                val first = CompletableDeferred<Manga?>()
                val second = CompletableDeferred<Manga?>()
                val job = launch(start = CoroutineStart.UNDISPATCHED) {
                    repository.getFavoriteMangaByUrlAndSourceIdsAsFlow(
                        listingUrl,
                        HitomiIdentity.SOURCE_IDS,
                        preferredSourceId = enSource,
                    ).collect { value ->
                        if (!first.isCompleted) {
                            first.complete(value)
                        } else if (!second.isCompleted) {
                            second.complete(value)
                        }
                    }
                }
                try {
                    first.await() shouldBe null

                    val inserted = insertFavorite(repository, jvSource, canonicalUrl, title = "JV")
                    val emitted = withTimeout(5_000) { second.await() }
                    emitted?.id shouldBe inserted.id
                } finally {
                    job.cancel()
                }
            }
        }
    }

    private suspend fun withRepository(block: suspend (MangaRepositoryImpl) -> Unit) {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            Database.Schema.create(driver).await()
            block(MangaRepositoryImpl(DatabaseBindings.providesDatabase(driver)))
        } finally {
            driver.close()
        }
    }

    private suspend fun insertManga(
        repository: MangaRepositoryImpl,
        sourceId: Long,
        url: String,
        favorite: Boolean,
        title: String,
    ): Manga {
        val manga = Manga.create().copy(
            source = sourceId,
            url = url,
            favorite = favorite,
            dateAdded = if (favorite) Instant.fromEpochMilliseconds(1_000) else null,
            initialized = true,
            ogTitle = title,
        )
        return repository.insertNetworkManga(listOf(manga), updateInfo = true).single()
    }

    private suspend fun insertFavorite(
        repository: MangaRepositoryImpl,
        sourceId: Long,
        url: String,
        title: String,
    ): Manga = insertManga(repository, sourceId, url, favorite = true, title = title)

    private companion object {
        const val OTHER_SOURCE = 100L
    }
}
// KUN <--
