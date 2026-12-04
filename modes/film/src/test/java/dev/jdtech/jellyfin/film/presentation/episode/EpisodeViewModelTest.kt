package dev.jdtech.jellyfin.film.presentation.episode

import dev.jdtech.jellyfin.core.presentation.dummy.dummyEpisode
import dev.jdtech.jellyfin.core.presentation.dummy.dummySeason
import dev.jdtech.jellyfin.film.domain.VideoMetadataParser
import dev.jdtech.jellyfin.repository.JellyfinRepository
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.settings.domain.models.Preference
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
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EpisodeViewModelTest {
    private val testDispatcher = StandardTestDispatcher()
    private val repository = mockk<JellyfinRepository>(relaxed = true)
    private val appPreferences = mockk<AppPreferences>(relaxed = true)
    private val metadataParser = mockk<VideoMetadataParser>(relaxed = true)

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        every { repository.observeRealtimeEvents() } returns emptyFlow()
        every { appPreferences.displayExtraInfo } returns Preference("pref_display_extra_info", false)
        every { appPreferences.displayRatings } returns Preference("pref_display_ratings", true)
        every { appPreferences.getValue(any<Preference<Boolean>>()) } returns true
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `in-place sibling episode swap reuses cached seasons and resets selectedSourceIndex`() = runTest(testDispatcher) {
        val showId = UUID.randomUUID()
        val s1 = dummySeason.copy(id = UUID.randomUUID(), seriesId = showId, indexNumber = 1)
        val ep1 = dummyEpisode.copy(id = UUID.randomUUID(), seriesId = showId, seasonId = s1.id, indexNumber = 1)
        val ep2 = dummyEpisode.copy(id = UUID.randomUUID(), seriesId = showId, seasonId = s1.id, indexNumber = 2)

        coEvery { repository.getEpisode(ep1.id) } returns ep1
        coEvery { repository.getEpisode(ep2.id) } returns ep2
        coEvery { repository.getSeasons(showId, false) } returns listOf(s1)
        coEvery {
            repository.getEpisodes(showId, s1.id, listOf(ItemFields.OVERVIEW), null, 200, false)
        } returns listOf(ep1, ep2)

        val viewModel = EpisodeViewModel(repository, appPreferences, metadataParser)
        viewModel.loadEpisode(ep1.id)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(ep1.id, viewModel.state.value.episode?.id)
        assertEquals(listOf(ep1, ep2), viewModel.state.value.seriesBrowser.activeEpisodes)

        // Swapping to sibling ep2 within the same series must NOT refetch seasons or S1 episodes.
        viewModel.loadEpisode(ep2.id)
        assertEquals(0, viewModel.state.value.selectedSourceIndex)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(ep2.id, viewModel.state.value.episode?.id)
        coVerify(exactly = 1) { repository.getSeasons(showId, false) }
        coVerify(exactly = 1) {
            repository.getEpisodes(showId, s1.id, listOf(ItemFields.OVERVIEW), null, 200, false)
        }
    }
}
