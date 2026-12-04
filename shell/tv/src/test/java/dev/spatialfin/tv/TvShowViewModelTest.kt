package dev.spatialfin.tv

import dev.jdtech.jellyfin.core.presentation.dummy.dummyEpisode
import dev.jdtech.jellyfin.core.presentation.dummy.dummySeason
import dev.jdtech.jellyfin.core.presentation.dummy.dummyShow
import dev.jdtech.jellyfin.repository.JellyfinRepository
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
class TvShowViewModelTest {
    private val testDispatcher = StandardTestDispatcher()
    private val repository = mockk<JellyfinRepository>(relaxed = true)

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `TvShowViewModel selects initialSeasonId and supports markActiveSeasonWatched`() = runTest(testDispatcher) {
        val showId = UUID.randomUUID()
        val s1 = dummySeason.copy(id = UUID.randomUUID(), seriesId = showId, indexNumber = 1)
        val s2 = dummySeason.copy(id = UUID.randomUUID(), seriesId = showId, indexNumber = 2)
        val s2Ep = dummyEpisode.copy(id = UUID.randomUUID(), seriesId = showId, seasonId = s2.id, indexNumber = 1)

        coEvery { repository.getShow(showId) } returns dummyShow.copy(id = showId)
        coEvery { repository.getNextUp(showId) } returns emptyList()
        coEvery { repository.getSeasons(showId, false) } returns listOf(s1, s2)
        coEvery {
            repository.getEpisodes(showId, s2.id, listOf(ItemFields.OVERVIEW), null, 200, false)
        } returns listOf(s2Ep)

        val viewModel = TvShowViewModel(repository)
        viewModel.load(showId, initialSeasonId = s2.id)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(s2.id, viewModel.state.value.selectedSeasonId)
        assertEquals(listOf(s2Ep), viewModel.state.value.episodes)

        viewModel.markActiveSeasonWatched()
        testDispatcher.scheduler.advanceUntilIdle()
        coVerify(exactly = 1) { repository.markAsPlayed(s2.id) }
    }

    @Test
    fun `TvNavEntry stack round-trips and unwinds multi-hop navigation`() {
        var stack: List<TvNavEntry> = listOf(TvNavEntry.Home)
        stack = pushTvEntry(stack, TvNavEntry.Show("show-1", initialSeasonId = "season-2"))
        stack = pushTvEntry(stack, TvNavEntry.Detail("ep-5"))
        stack = pushTvEntry(stack, TvNavEntry.Person("person-9"))

        val restored = decodeTvNavStack(encodeTvNavStack(stack))
        assertEquals(stack, restored)

        stack = popTvEntry(restored)
        assertEquals(TvNavEntry.Detail("ep-5"), stack.last())
        stack = popTvEntry(stack)
        assertEquals(TvNavEntry.Show("show-1", initialSeasonId = "season-2"), stack.last())
    }
}
