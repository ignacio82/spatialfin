package dev.spatialfin.beam

import dev.jdtech.jellyfin.core.presentation.dummy.dummyEpisode
import dev.jdtech.jellyfin.core.presentation.dummy.dummySeason
import dev.jdtech.jellyfin.core.presentation.dummy.dummyShow
import dev.jdtech.jellyfin.models.BulkDownloadSettings
import dev.jdtech.jellyfin.models.DownloadMode
import dev.jdtech.jellyfin.repository.JellyfinRepository
import dev.jdtech.jellyfin.utils.BulkDownloadResult
import dev.jdtech.jellyfin.utils.Downloader
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.jellyfin.sdk.model.api.ItemFields
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BeamShowViewModelTest {
    private val testDispatcher = StandardTestDispatcher()
    private val repository = mockk<JellyfinRepository>(relaxed = true)
    private val downloader = mockk<Downloader>(relaxed = true)

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `load uses single getDownloadedEpisodes and supports active season download and watched`() = runTest(testDispatcher) {
        val showId = UUID.randomUUID()
        val s1 = dummySeason.copy(id = UUID.randomUUID(), seriesId = showId, indexNumber = 1)
        val ep1 = dummyEpisode.copy(id = UUID.randomUUID(), seriesId = showId, seasonId = s1.id, indexNumber = 1, played = false)
        val ep2 = dummyEpisode.copy(id = UUID.randomUUID(), seriesId = showId, seasonId = s1.id, indexNumber = 2, played = true)

        coEvery { repository.getShow(showId) } returns dummyShow.copy(id = showId)
        coEvery { repository.getDownloadedEpisodes(showId) } returns emptyList()
        coEvery { repository.getNextUp(showId) } returns listOf(ep1)
        coEvery { repository.getSeasons(showId, false) } returns listOf(s1)
        coEvery {
            repository.getEpisodes(showId, s1.id, listOf(ItemFields.OVERVIEW), null, 200, false)
        } returns listOf(ep1, ep2)
        coEvery { downloader.downloadItems(any(), any()) } returns BulkDownloadResult(1, 0, 0)

        val viewModel = BeamShowViewModel(repository, downloader)
        viewModel.load(showId)
        testDispatcher.scheduler.advanceUntilIdle()

        coVerify(exactly = 1) { repository.getDownloadedEpisodes(showId) }
        assertEquals(listOf(ep1, ep2), viewModel.state.value.seriesBrowser.activeEpisodes)

        val settings = BulkDownloadSettings(mode = DownloadMode.ORIGINAL)
        viewModel.downloadActiveSeason(unwatchedOnly = true, settings = settings)
        testDispatcher.scheduler.advanceUntilIdle()
        coVerify(exactly = 1) { downloader.downloadItems(listOf(ep1), settings) }

        viewModel.markActiveSeasonWatched()
        testDispatcher.scheduler.advanceUntilIdle()
        coVerify(exactly = 1) { repository.markAsPlayed(s1.id) }
    }
}
