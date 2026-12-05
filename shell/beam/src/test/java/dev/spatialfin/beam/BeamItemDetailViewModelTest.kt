package dev.spatialfin.beam

import dev.jdtech.jellyfin.core.presentation.dummy.dummyEpisode
import dev.jdtech.jellyfin.core.presentation.dummy.dummySeason
import dev.jdtech.jellyfin.repository.JellyfinRealtimeEvent
import dev.jdtech.jellyfin.repository.JellyfinRepository
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.jellyfin.sdk.model.api.ItemFields
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BeamItemDetailViewModelTest {
    private val testDispatcher = StandardTestDispatcher()
    private val repository = mockk<JellyfinRepository>(relaxed = true)
    private val appPreferences = mockk<AppPreferences>(relaxed = true)
    private val realtimeEvents = MutableSharedFlow<JellyfinRealtimeEvent>(extraBufferCapacity = 4)

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        every { repository.observeRealtimeEvents() } returns realtimeEvents
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `realtime UserDataChanged refreshes watched state in episode season strip`() = runTest(testDispatcher) {
        val showId = UUID.randomUUID()
        val season = dummySeason.copy(id = UUID.randomUUID(), seriesId = showId, indexNumber = 1)
        val ep1 = dummyEpisode.copy(id = UUID.randomUUID(), seriesId = showId, seasonId = season.id, indexNumber = 1, played = false)
        val ep2 = dummyEpisode.copy(id = UUID.randomUUID(), seriesId = showId, seasonId = season.id, indexNumber = 2, played = false)
        val ep1Watched = ep1.copy(played = true)

        coEvery { repository.getItem(ep2.id) } returns ep2
        coEvery { repository.getSeasons(showId, false) } returns listOf(season)
        coEvery {
            repository.getEpisodes(showId, season.id, listOf(ItemFields.OVERVIEW), null, 200, false)
        } returnsMany listOf(listOf(ep1, ep2), listOf(ep1Watched, ep2))

        val viewModel = BeamItemDetailViewModel(repository, appPreferences)
        viewModel.load(ep2.id)
        advanceUntilIdle()

        assertFalse(viewModel.state.value.seriesBrowser.activeEpisodes.first { it.id == ep1.id }.played)

        realtimeEvents.emit(JellyfinRealtimeEvent.UserDataChanged(UUID.randomUUID(), setOf(ep1.id)))
        advanceTimeBy(350)
        advanceUntilIdle()

        assertTrue(viewModel.state.value.seriesBrowser.activeEpisodes.first { it.id == ep1.id }.played)
        assertFalse(viewModel.state.value.isLoading)
    }
}
