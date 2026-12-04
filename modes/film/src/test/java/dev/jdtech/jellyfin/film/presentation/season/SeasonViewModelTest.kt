package dev.jdtech.jellyfin.film.presentation.season

import dev.jdtech.jellyfin.core.presentation.dummy.dummySeason
import dev.jdtech.jellyfin.repository.JellyfinRepository
import io.mockk.coEvery
import io.mockk.mockk
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SeasonViewModelTest {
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
    fun `resolveShowId resolves owning seriesId for redirect`() = runTest(testDispatcher) {
        val showId = UUID.randomUUID()
        val seasonId = UUID.randomUUID()
        coEvery { repository.getSeason(seasonId) } returns dummySeason.copy(id = seasonId, seriesId = showId)

        val viewModel = SeasonViewModel(repository)
        viewModel.resolveShowId(seasonId)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(showId, viewModel.state.value.resolvedShowId)
        assertFalse(viewModel.state.value.isLoading)
        assertNull(viewModel.state.value.error)
    }

    @Test
    fun `resolveShowId captures error when season cannot be resolved offline`() = runTest(testDispatcher) {
        val seasonId = UUID.randomUUID()
        coEvery { repository.getSeason(seasonId) } throws IOException("Offline")

        val viewModel = SeasonViewModel(repository)
        viewModel.resolveShowId(seasonId)
        testDispatcher.scheduler.advanceUntilIdle()

        assertNull(viewModel.state.value.resolvedShowId)
        assertFalse(viewModel.state.value.isLoading)
        assertNotNull(viewModel.state.value.error)
    }
}
