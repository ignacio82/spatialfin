package dev.jdtech.jellyfin.film.presentation.show

import dev.jdtech.jellyfin.core.presentation.dummy.dummyEpisode
import dev.jdtech.jellyfin.core.presentation.dummy.dummySeason
import dev.jdtech.jellyfin.core.presentation.dummy.dummyShow
import dev.jdtech.jellyfin.models.BulkDownloadSettings
import dev.jdtech.jellyfin.models.DownloadMode
import dev.jdtech.jellyfin.repository.JellyfinRepository
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.settings.domain.models.Preference
import dev.jdtech.jellyfin.utils.BulkDownloadResult
import dev.jdtech.jellyfin.utils.Downloader
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.jellyfin.sdk.model.api.ItemFields
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ShowViewModelTest {
    private val testDispatcher = StandardTestDispatcher()
    private val repository = mockk<JellyfinRepository>(relaxed = true)
    private val appPreferences = mockk<AppPreferences>(relaxed = true)
    private val downloader = mockk<Downloader>(relaxed = true)

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        every { repository.observeRealtimeEvents() } returns emptyFlow()
        every { appPreferences.displayRatings } returns Preference("pref_display_ratings", true)
        every { appPreferences.getValue(any<Preference<Boolean>>()) } returns true
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `loadShow uses single getDownloadedEpisodes query and clears selection on season switch`() = runTest(testDispatcher) {
        val showId = UUID.randomUUID()
        val s1 = dummySeason.copy(id = UUID.randomUUID(), seriesId = showId, indexNumber = 1)
        val s2 = dummySeason.copy(id = UUID.randomUUID(), seriesId = showId, indexNumber = 2)
        val ep1 = dummyEpisode.copy(id = UUID.randomUUID(), seriesId = showId, seasonId = s1.id, indexNumber = 1, played = false)
        val ep2 = dummyEpisode.copy(id = UUID.randomUUID(), seriesId = showId, seasonId = s1.id, indexNumber = 2, played = true)

        coEvery { repository.getShow(showId) } returns dummyShow.copy(id = showId)
        coEvery { repository.getDownloadedEpisodes(showId) } returns emptyList()
        coEvery { repository.getNextUp(showId) } returns listOf(ep1)
        coEvery { repository.getSeasons(showId, false) } returns listOf(s1, s2)
        coEvery {
            repository.getEpisodes(showId, s1.id, listOf(ItemFields.OVERVIEW), null, 200, false)
        } returns listOf(ep1, ep2)
        coEvery {
            repository.getEpisodes(showId, s2.id, listOf(ItemFields.OVERVIEW), null, 200, false)
        } returns emptyList()

        val viewModel = ShowViewModel(repository, appPreferences, downloader)
        viewModel.loadShow(showId)
        testDispatcher.scheduler.advanceUntilIdle()

        coVerify(exactly = 1) { repository.getDownloadedEpisodes(showId) }
        assertEquals(s1.id, viewModel.state.value.seriesBrowser.selectedSeasonId)

        viewModel.onAction(ShowAction.ToggleSelectionMode(true))
        viewModel.onAction(ShowAction.ToggleEpisodeSelection(ep1.id))
        assertTrue(viewModel.state.value.selectionMode)
        assertEquals(setOf(ep1.id), viewModel.state.value.selectedEpisodeIds)

        viewModel.onAction(ShowAction.SelectSeason(s2.id))
        testDispatcher.scheduler.advanceUntilIdle()

        assertFalse(viewModel.state.value.selectionMode)
        assertTrue(viewModel.state.value.selectedEpisodeIds.isEmpty())
    }

    @Test
    fun `DownloadActiveSeason unwatchedOnly filters out played episodes`() = runTest(testDispatcher) {
        val showId = UUID.randomUUID()
        val s1 = dummySeason.copy(id = UUID.randomUUID(), seriesId = showId, indexNumber = 1)
        val unwatched = dummyEpisode.copy(id = UUID.randomUUID(), seriesId = showId, seasonId = s1.id, indexNumber = 1, played = false)
        val played = dummyEpisode.copy(id = UUID.randomUUID(), seriesId = showId, seasonId = s1.id, indexNumber = 2, played = true)
        val customSettings = BulkDownloadSettings(mode = DownloadMode.ORIGINAL)

        coEvery { repository.getShow(showId) } returns dummyShow.copy(id = showId)
        coEvery { repository.getDownloadedEpisodes(showId) } returns emptyList()
        coEvery { repository.getNextUp(showId) } returns listOf(unwatched)
        coEvery { repository.getSeasons(showId, false) } returns listOf(s1)
        coEvery {
            repository.getEpisodes(showId, s1.id, listOf(ItemFields.OVERVIEW), null, 200, false)
        } returns listOf(unwatched, played)
        coEvery { downloader.downloadItems(any(), any()) } returns BulkDownloadResult(1, 0, 0)

        val viewModel = ShowViewModel(repository, appPreferences, downloader)
        viewModel.loadShow(showId)
        testDispatcher.scheduler.advanceUntilIdle()

        viewModel.onAction(ShowAction.DownloadActiveSeason(unwatchedOnly = true, settings = customSettings))
        testDispatcher.scheduler.advanceUntilIdle()

        coVerify(exactly = 1) { downloader.downloadItems(listOf(unwatched), customSettings) }
    }
}
