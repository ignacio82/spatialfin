package dev.jdtech.jellyfin.film.domain

import dev.jdtech.jellyfin.core.presentation.dummy.dummyEpisode
import dev.jdtech.jellyfin.core.presentation.dummy.dummySeason
import dev.jdtech.jellyfin.repository.JellyfinRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.model.api.ItemFields
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SeriesSeasonBrowserTest {
    private val repository = mockk<JellyfinRepository>(relaxed = true)

    private fun season(seriesId: UUID, index: Int, name: String = "Season $index") =
        dummySeason.copy(id = UUID.randomUUID(), seriesId = seriesId, indexNumber = index, name = name)

    private fun episode(seriesId: UUID, seasonId: UUID, index: Int) =
        dummyEpisode.copy(
            id = UUID.randomUUID(),
            seriesId = seriesId,
            seasonId = seasonId,
            indexNumber = index,
            name = "Episode $index",
        )

    @Test
    fun `sortedForInlineTabs puts numbered ascending then negative then Specials last`() {
        val showId = UUID.randomUUID()
        val specials = season(showId, 0, "Specials")
        val s2 = season(showId, 2, "Season 2")
        val s1 = season(showId, 1, "Season 1")
        val unnumbered = season(showId, -1, "Extras")

        val sorted = listOf(specials, s2, unnumbered, s1).sortedForInlineTabs()
        assertEquals(listOf(s1.id, s2.id, unnumbered.id, specials.id), sorted.map { it.id })
    }

    @Test
    fun `initial season prefers preferredSeasonId then fallbackNextUpSeasonId then first non-specials`() = runTest {
        val showId = UUID.randomUUID()
        val specials = season(showId, 0, "Specials")
        val s1 = season(showId, 1)
        val s2 = season(showId, 2)
        val s1Ep = episode(showId, s1.id, 1)
        val s2Ep = episode(showId, s2.id, 1)

        coEvery { repository.getSeasons(showId, false) } returns listOf(specials, s2, s1)
        coEvery {
            repository.getEpisodes(showId, s1.id, listOf(ItemFields.OVERVIEW), null, 200, false)
        } returns listOf(s1Ep)
        coEvery {
            repository.getEpisodes(showId, s2.id, listOf(ItemFields.OVERVIEW), null, 200, false)
        } returns listOf(s2Ep)

        val browser = SeriesSeasonBrowser(repository, this)
        browser.loadSeries(showId, preferredSeasonId = null, fallbackNextUpSeasonId = s2.id)
        advanceUntilIdle()

        assertEquals(s2.id, browser.state.value.selectedSeasonId)
        assertEquals(listOf(s2Ep), browser.state.value.activeEpisodes)

        // Switching to S1 fetches once; switching back to S2 is a cache hit with zero extra fetches.
        browser.selectSeason(s1.id)
        advanceUntilIdle()
        assertEquals(listOf(s1Ep), browser.state.value.activeEpisodes)

        browser.selectSeason(s2.id)
        advanceUntilIdle()
        assertEquals(listOf(s2Ep), browser.state.value.activeEpisodes)
        coVerify(exactly = 1) {
            repository.getEpisodes(showId, s2.id, listOf(ItemFields.OVERVIEW), null, 200, false)
        }
    }

    @Test
    fun `rapid season switch ignores stale out-of-order response`() = runTest {
        val showId = UUID.randomUUID()
        val s1 = season(showId, 1)
        val s2 = season(showId, 2)
        val s1Deferred = CompletableDeferred<List<dev.jdtech.jellyfin.models.SpatialFinEpisode>>()
        val s2Ep = episode(showId, s2.id, 1)

        coEvery { repository.getSeasons(showId, false) } returns listOf(s1, s2)
        coEvery {
            repository.getEpisodes(showId, s1.id, listOf(ItemFields.OVERVIEW), null, 200, false)
        } coAnswers { s1Deferred.await() }
        coEvery {
            repository.getEpisodes(showId, s2.id, listOf(ItemFields.OVERVIEW), null, 200, false)
        } returns listOf(s2Ep)

        val browser = SeriesSeasonBrowser(repository, this)
        browser.loadSeries(showId)
        testScheduler.runCurrent()

        browser.selectSeason(s2.id)
        advanceUntilIdle()

        s1Deferred.complete(listOf(episode(showId, s1.id, 1)))
        advanceUntilIdle()

        assertEquals(s2.id, browser.state.value.selectedSeasonId)
        assertEquals(listOf(s2Ep), browser.state.value.activeEpisodes)
    }

    @Test
    fun `network failure exposes episodesError and retryActiveSeason recovers`() = runTest {
        val showId = UUID.randomUUID()
        val s1 = season(showId, 1)
        val s1Ep = episode(showId, s1.id, 1)

        coEvery { repository.getSeasons(showId, false) } returns listOf(s1)
        coEvery {
            repository.getEpisodes(showId, s1.id, listOf(ItemFields.OVERVIEW), null, 200, false)
        } throws IOException("Server unreachable")
        coEvery {
            repository.getEpisodes(showId, s1.id, null, null, null, true)
        } returns emptyList()

        val browser = SeriesSeasonBrowser(repository, this)
        browser.loadSeries(showId)
        advanceUntilIdle()

        assertNotNull(browser.state.value.episodesError)
        assertFalse(browser.state.value.isLoadingEpisodes)

        coEvery {
            repository.getEpisodes(showId, s1.id, listOf(ItemFields.OVERVIEW), null, 200, false)
        } returns listOf(s1Ep)

        browser.retryActiveSeason()
        advanceUntilIdle()

        assertNull(browser.state.value.episodesError)
        assertEquals(listOf(s1Ep), browser.state.value.activeEpisodes)
    }
}
