// SPDX-License-Identifier: Apache-2.0
package komikun.entryfixes

import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.domain.track.interactor.AddTracks
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.ui.browse.BulkFavoriteViewModel
import eu.kanade.tachiyomi.ui.browse.BulkFavoriteViewModel.Dialog
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import mihon.domain.source.interactor.UpdateMangaFromRemote
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.interactor.SetMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.chapter.interactor.SetMangaDefaultChapterFlags
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetDuplicateLibraryManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaWithChapterCount
import tachiyomi.domain.source.service.SourceManager

class BulkFavoriteDuplicateRemovalTest {

    private val source = mockk<Source>(relaxed = true)
    private val sourceManager = mockk<SourceManager>(relaxed = true)
    private val libraryPreferences = mockk<LibraryPreferences>(relaxed = true)
    private val duplicateLookup = mockk<GetDuplicateLibraryManga>(relaxed = true)
    private val getCategories = mockk<GetCategories>(relaxed = true)
    private val setMangaCategories = mockk<SetMangaCategories>(relaxed = true)
    private val updateManga = mockk<UpdateManga>(relaxed = true)
    private val coverCache = mockk<CoverCache>(relaxed = true)
    private val setMangaDefaultChapterFlags = mockk<SetMangaDefaultChapterFlags>(relaxed = true)
    private val addTracks = mockk<AddTracks>(relaxed = true)
    private val updateMangaFromRemote = mockk<UpdateMangaFromRemote>(relaxed = true)

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        coEvery { updateManga.awaitUpdateFavorite(any(), false) } returns true
        every { getCategories.subscribe() } returns flowOf(emptyList<Category>())
        coEvery { getCategories.await(any()) } returns emptyList()
        every { libraryPreferences.defaultCategory.get() } returns 0
        coEvery { sourceManager.getOrStub(any()) } returns source
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel() = BulkFavoriteViewModel(
        sourceManager = sourceManager,
        libraryPreferences = libraryPreferences,
        getDuplicateLibraryManga = duplicateLookup,
        getCategories = getCategories,
        setMangaCategories = setMangaCategories,
        updateManga = updateManga,
        coverCache = coverCache,
        setMangaDefaultChapterFlags = setMangaDefaultChapterFlags,
        addTracks = addTracks,
        updateMangaFromRemote = updateMangaFromRemote,
    )

    @Test
    fun `single duplicate removal unfavorites only the candidate and filters it from the dialog`() = runTest {
        val viewModel = viewModel()
        val target = manga(1L)
        val candidateA = manga(2L)
        val candidateB = manga(3L)
        viewModel.setDialog(Dialog.AddDuplicateManga(target, listOf(duplicate(candidateA), duplicate(candidateB))))

        viewModel.removeDuplicateFromLibrary(candidateA)

        val dialog = viewModel.state.value.dialog as Dialog.AddDuplicateManga
        dialog.duplicates.map { it.manga.id } shouldBe listOf(candidateB.id)
        coVerify(exactly = 1) { updateManga.awaitUpdateFavorite(candidateA.id, false) }
        coVerify(exactly = 0) { updateManga.awaitUpdateFavorite(target.id, false) }
        coVerify(exactly = 0) { updateManga.awaitUpdateFavorite(candidateB.id, false) }
    }

    @Test
    fun `removing the target is a no-op`() = runTest {
        val viewModel = viewModel()
        val target = manga(1L)
        val candidate = manga(2L)
        viewModel.setDialog(Dialog.AddDuplicateManga(target, listOf(duplicate(candidate))))

        viewModel.removeDuplicateFromLibrary(target)

        val dialog = viewModel.state.value.dialog as Dialog.AddDuplicateManga
        dialog.duplicates.map { it.manga.id } shouldBe listOf(candidate.id)
        coVerify(exactly = 0) { updateManga.awaitUpdateFavorite(any(), false) }
    }

    @Test
    fun `removing the last single duplicate dismisses the dialog`() = runTest {
        val viewModel = viewModel()
        val target = manga(1L)
        val candidate = manga(2L)
        viewModel.setDialog(Dialog.AddDuplicateManga(target, listOf(duplicate(candidate))))

        viewModel.removeDuplicateFromLibrary(candidate)

        viewModel.state.value.dialog shouldBe null
        coVerify(exactly = 1) { updateManga.awaitUpdateFavorite(candidate.id, false) }
    }

    @Test
    fun `bulk duplicate removal keeps the dialog while candidates remain`() = runTest {
        val viewModel = viewModel()
        val target = manga(1L)
        val candidateA = manga(2L)
        val candidateB = manga(3L)
        viewModel.setDialog(
            Dialog.BulkAllowDuplicate(
                manga = target,
                duplicates = listOf(duplicate(candidateA), duplicate(candidateB)),
                currentIdx = 0,
            ),
        )

        viewModel.removeDuplicateFromLibrary(candidateA)

        val dialog = viewModel.state.value.dialog as Dialog.BulkAllowDuplicate
        dialog.duplicates.map { it.manga.id } shouldBe listOf(candidateB.id)
        coVerify(exactly = 1) { updateManga.awaitUpdateFavorite(candidateA.id, false) }
        coVerify(exactly = 0) { updateManga.awaitUpdateFavorite(target.id, false) }
    }

    @Test
    fun `removing the target from a bulk duplicate dialog is a no-op`() = runTest {
        val viewModel = viewModel()
        val target = manga(1L)
        val candidate = manga(2L)
        viewModel.setDialog(
            Dialog.BulkAllowDuplicate(
                manga = target,
                duplicates = listOf(duplicate(candidate)),
                currentIdx = 0,
            ),
        )

        viewModel.removeDuplicateFromLibrary(target)

        val dialog = viewModel.state.value.dialog as Dialog.BulkAllowDuplicate
        dialog.duplicates.map { it.manga.id } shouldBe listOf(candidate.id)
        coVerify(exactly = 0) { updateManga.awaitUpdateFavorite(any(), false) }
    }

    @Test
    fun `removing the last bulk duplicate for the only selection entry adds the target`() = runTest {
        val viewModel = viewModel()
        val target = manga(1L).copy(favorite = false)
        val candidate = manga(3L)
        viewModel.toggleSelection(target, toSelectedState = true)
        viewModel.setDialog(
            Dialog.BulkAllowDuplicate(
                manga = target,
                duplicates = listOf(duplicate(candidate)),
                currentIdx = 0,
            ),
        )

        viewModel.removeDuplicateFromLibrary(candidate)

        viewModel.state.value.dialog shouldBe null
        coVerify(exactly = 1) { updateManga.awaitUpdateFavorite(candidate.id, false) }
        coVerify(exactly = 0) { updateManga.awaitUpdateFavorite(target.id, false) }
        coVerify(exactly = 0) { duplicateLookup.invoke(target) }
        coVerify(timeout = 5_000) { updateManga.awaitUpdateFavorite(target.id, true) }
    }

    @Test
    fun `removing the last bulk duplicate continues scanning after the current selection entry`() = runTest {
        val viewModel = viewModel()
        val target = manga(1L)
        val other = manga(2L)
        val candidate = manga(3L)
        val otherDuplicate = manga(4L)
        viewModel.toggleSelection(target, toSelectedState = true)
        viewModel.toggleSelection(other, toSelectedState = true)
        viewModel.setDialog(
            Dialog.BulkAllowDuplicate(
                manga = target,
                duplicates = listOf(duplicate(candidate)),
                currentIdx = 0,
            ),
        )
        coEvery { duplicateLookup.invoke(other) } returns listOf(duplicate(otherDuplicate))

        viewModel.removeDuplicateFromLibrary(candidate)

        val dialog = viewModel.state.value.dialog as Dialog.BulkAllowDuplicate
        dialog.manga.id shouldBe other.id
        dialog.currentIdx shouldBe 1
        dialog.duplicates.map { it.manga.id } shouldBe listOf(otherDuplicate.id)
        coVerify(exactly = 0) { duplicateLookup.invoke(target) }
        coVerify(exactly = 1) { duplicateLookup.invoke(other) }
    }

    private fun manga(id: Long) = Manga.create().copy(
        id = id,
        source = 1L,
        url = "/manga/$id",
        ogTitle = "Manga $id",
        favorite = true,
    )

    private fun duplicate(manga: Manga) = MangaWithChapterCount(manga = manga, chapterCount = 1L)
}
