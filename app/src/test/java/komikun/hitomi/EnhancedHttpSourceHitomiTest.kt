// SPDX-License-Identifier: Apache-2.0
package komikun.hitomi

import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.online.HttpSource
import exh.pref.DelegateSourcePreferences
import exh.source.EnhancedHttpSource
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar

private typealias PushRelated = suspend (relatedManga: Pair<String, List<SManga>>, completed: Boolean) -> Unit

/**
 * The delegate seam has to keep the Hitomi extension's accepted gallery-url form on the way in and
 * the canonical gallery url on the way out, whether `EnhancedHttpSource` is talking to the Hitomi
 * wrapper (delegate on) or straight to the raw extension (delegate off). Chapter/page/image urls
 * must pass through untouched.
 */
class EnhancedHttpSourceHitomiTest {

    private val hitomiId = HitomiIdentity.SOURCE_IDS.first()
    private var previousInjekt: InjektScope? = null

    @AfterEach
    fun tearDown() {
        previousInjekt?.let { Injekt = it }
        previousInjekt = null
    }

    private fun installDelegatePreference(enabled: Boolean): DelegateSourcePreferences {
        previousInjekt = Injekt
        val preferences = DelegateSourcePreferences(InMemoryPreferenceStore()).apply {
            delegateSources.set(enabled)
        }
        Injekt = InjektScope(DefaultRegistrar()).apply { addSingleton(preferences) }
        return preferences
    }

    private fun manga(url: String, title: String = "Gallery") = SManga.create().apply {
        this.url = url
        this.title = title
    }

    private fun fakeHitomiSource(
        id: Long = hitomiId,
        block: HttpSource.() -> Unit = {},
    ): HttpSource = mockk<HttpSource>(relaxed = true).also { source ->
        every { source.id } returns id
        source.block()
    }

    @Test
    fun `delegate off canonicalises listing pages from the raw extension`(): Unit = runBlocking {
        installDelegatePreference(enabled = false)
        val original = fakeHitomiSource {
            coEvery { getPopularManga(1) } returns MangasPage(
                listOf(manga("/doujinshi/slug-123.html"), manga("/cosplay/slug-456.html")),
                hasNextPage = true,
            )
            coEvery { getSearchManga(1, "q", any()) } returns MangasPage(
                listOf(manga("https://www.hitomi.la/imageset/slug-789.html?x=1#f")),
                hasNextPage = false,
            )
            coEvery { getLatestUpdates(1) } returns MangasPage(
                listOf(manga("/reader/321.html")),
                hasNextPage = false,
            )
        }
        val enhanced = EnhancedHttpSource(original, fakeHitomiSource())

        enhanced.getPopularManga(1).mangas.map { it.url } shouldBe listOf(
            "https://hitomi.la/galleries/123.html",
            "https://hitomi.la/galleries/456.html",
        )
        enhanced.getSearchManga(1, "q", FilterList()).mangas.single().url shouldBe
            "https://hitomi.la/galleries/789.html"
        enhanced.getLatestUpdates(1).mangas.single().url shouldBe
            "https://hitomi.la/galleries/321.html"
    }

    @Test
    fun `delegate off translates gallery inputs and canonicalises details update related and manga url`(): Unit = runBlocking {
        installDelegatePreference(enabled = false)
        var updateInputUrl: String? = null
        var detailsRequestInputUrl: String? = null
        var mangaUrlInputUrl: String? = null
        var relatedInputUrl: String? = null
        var relatedInvoked = false
        val original = fakeHitomiSource {
            coEvery { getMangaUpdate(any(), any(), false, true) } answers {
                val input = firstArg<SManga>()
                updateInputUrl = input.url
                SMangaUpdate(
                    { manga("/doujinshi/slug-123.html", "Details") },
                    { emptyList() },
                    {
                        relatedInvoked = true
                        listOf(manga("/gamecg/related-456.html"))
                    },
                )
            }
            every { mangaDetailsRequest(any()) } answers {
                detailsRequestInputUrl = firstArg<SManga>().url
                Request.Builder().url("https://hitomi.la/manga/gallery-123.html").build()
            }
            every { getMangaUrl(any()) } answers {
                mangaUrlInputUrl = firstArg<SManga>().url
                "https://hitomi.la" + firstArg<SManga>().url
            }
            coEvery { fetchRelatedMangaList(any()) } answers {
                relatedInputUrl = firstArg<SManga>().url
                listOf(manga("/artistcg/related-789.html"))
            }
        }
        val enhanced = EnhancedHttpSource(original, fakeHitomiSource())

        val update = enhanced.getMangaUpdate(
            manga("https://hitomi.la/galleries/123.html"),
            emptyList(),
            fetchDetails = false,
            fetchChapters = true,
        )
        updateInputUrl shouldBe "/manga/gallery-123.html"
        update.manga().url shouldBe "https://hitomi.la/galleries/123.html"
        relatedInvoked shouldBe false
        update.related!!().single().url shouldBe "https://hitomi.la/galleries/456.html"
        relatedInvoked shouldBe true

        enhanced.mangaDetailsRequest(manga("https://hitomi.la/galleries/123.html"))
        detailsRequestInputUrl shouldBe "/manga/gallery-123.html"

        enhanced.getMangaUrl(manga("/doujinshi/slug-123.html")) shouldBe
            "https://hitomi.la/galleries/123.html"
        mangaUrlInputUrl shouldBe "/manga/gallery-123.html"

        enhanced.fetchRelatedMangaList(manga("https://hitomi.la/galleries/123.html"))
            .single().url shouldBe "https://hitomi.la/galleries/789.html"
        relatedInputUrl shouldBe "/manga/gallery-123.html"
    }

    @Test
    fun `delegate on translates and canonicalises through the enhanced source`(): Unit = runBlocking {
        installDelegatePreference(enabled = true)
        var updateInputUrl: String? = null
        var relatedInputUrl: String? = null
        val enhancedSource = fakeHitomiSource {
            coEvery { getPopularManga(1) } returns MangasPage(
                listOf(manga("/doujinshi/slug-123.html")),
                hasNextPage = false,
            )
            coEvery { getMangaUpdate(any(), any(), false, true) } answers {
                val input = firstArg<SManga>()
                updateInputUrl = input.url
                SMangaUpdate(
                    { manga("/manga/slug-123.html", "Details") },
                    { emptyList() },
                    { listOf(manga("/cosplay/related-456.html")) },
                )
            }
            coEvery { fetchRelatedMangaList(any()) } answers {
                relatedInputUrl = firstArg<SManga>().url
                listOf(manga("/imageset/related-789.html"))
            }
        }
        val enhanced = EnhancedHttpSource(fakeHitomiSource(), enhancedSource)

        enhanced.getPopularManga(1).mangas.single().url shouldBe
            "https://hitomi.la/galleries/123.html"

        val update = enhanced.getMangaUpdate(
            manga("https://hitomi.la/galleries/123.html"),
            emptyList(),
            fetchDetails = false,
            fetchChapters = true,
        )
        updateInputUrl shouldBe "/manga/gallery-123.html"
        update.manga().url shouldBe "https://hitomi.la/galleries/123.html"
        update.related!!().single().url shouldBe "https://hitomi.la/galleries/456.html"

        enhanced.fetchRelatedMangaList(manga("https://hitomi.la/galleries/123.html"))
            .single().url shouldBe "https://hitomi.la/galleries/789.html"
        relatedInputUrl shouldBe "/manga/gallery-123.html"
    }

    @Test
    fun `delegate off canonicalises related push results and translates their input`(): Unit = runBlocking {
        installDelegatePreference(enabled = false)
        var mangaForExtension: String? = null
        var extensionPush: PushRelated? = null
        var searchPush: PushRelated? = null
        var pushed: Pair<String, List<SManga>>? = null
        val original = fakeHitomiSource {
            coEvery { getRelatedMangaListByExtension(any(), any()) } answers {
                mangaForExtension = firstArg<SManga>().url
                extensionPush = secondArg<PushRelated>()
            }
            coEvery { getRelatedMangaListBySearch(any(), any()) } answers {
                searchPush = secondArg<PushRelated>()
            }
        }
        val enhanced = EnhancedHttpSource(original, fakeHitomiSource())

        enhanced.getRelatedMangaListByExtension(
            manga("https://hitomi.la/galleries/123.html"),
        ) { related, _ -> pushed = related }
        mangaForExtension shouldBe "/manga/gallery-123.html"
        extensionPush!!(Pair("keyword", listOf(manga("/cg/related-123.html"))), false)
        pushed!!.first shouldBe "keyword"
        pushed!!.second.single().url shouldBe "https://hitomi.la/galleries/123.html"

        pushed = null
        enhanced.getRelatedMangaListBySearch(
            manga("https://hitomi.la/galleries/123.html"),
        ) { related, _ -> pushed = related }
        searchPush!!(Pair("keyword", listOf(manga("/manga/related-456.html"))), false)
        pushed!!.second.single().url shouldBe "https://hitomi.la/galleries/456.html"
    }

    @Test
    fun `delegate off leaves chapter and page urls untouched`(): Unit = runBlocking {
        installDelegatePreference(enabled = false)
        var chapterUrl: String? = null
        var imageUrl: String? = null
        val original = fakeHitomiSource {
            coEvery { getPageList(any()) } answers {
                chapterUrl = firstArg<SChapter>().url
                listOf(Page("/images/1.jpg", "https://hitomi.la/images/1.jpg"))
            }
            every { getChapterUrl(any()) } answers {
                chapterUrl = firstArg<SChapter>().url
                "https://hitomi.la" + firstArg<SChapter>().url
            }
            coEvery { getImageUrl(any()) } answers {
                imageUrl = firstArg<Page>().url
                "https://hitomi.la/images/1.jpg"
            }
        }
        val enhanced = EnhancedHttpSource(original, fakeHitomiSource())
        val chapter = SChapter.create().apply { url = "/reader/999.html" }
        val page = Page("/images/1.jpg", "https://hitomi.la/images/1.jpg")

        enhanced.getPageList(chapter).single().url shouldBe "/images/1.jpg"
        chapterUrl shouldBe "/reader/999.html"

        enhanced.getChapterUrl(chapter) shouldBe "https://hitomi.la/reader/999.html"
        chapterUrl shouldBe "/reader/999.html"

        enhanced.getImageUrl(page) shouldBe "https://hitomi.la/images/1.jpg"
        imageUrl shouldBe "/images/1.jpg"
    }

    @Test
    fun `non hitomi sources pass through untouched`(): Unit = runBlocking {
        installDelegatePreference(enabled = false)
        var inputUrl: String? = null
        val original = fakeHitomiSource(id = 123L) {
            coEvery { getPopularManga(1) } returns MangasPage(
                listOf(manga("/doujinshi/slug-123.html")),
                hasNextPage = false,
            )
            coEvery { getMangaUpdate(any(), any(), false, false) } answers {
                inputUrl = firstArg<SManga>().url
                SMangaUpdate(firstArg<SManga>(), { emptyList() }, null)
            }
        }
        val enhanced = EnhancedHttpSource(original, fakeHitomiSource(id = 123L))

        enhanced.getPopularManga(1).mangas.single().url shouldBe "/doujinshi/slug-123.html"
        val update = enhanced.getMangaUpdate(
            manga("/doujinshi/slug-123.html"),
            emptyList(),
            fetchDetails = false,
            fetchChapters = false,
        )
        inputUrl shouldBe "/doujinshi/slug-123.html"
        update.manga().url shouldBe "/doujinshi/slug-123.html"
    }
}
