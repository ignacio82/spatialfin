package dev.jdtech.jellyfin.film.presentation.home

import dev.jdtech.jellyfin.core.presentation.dummy.dummyEpisode
import dev.jdtech.jellyfin.core.presentation.dummy.dummyMovie
import dev.jdtech.jellyfin.models.CollectionType
import dev.jdtech.jellyfin.models.HomeItem
import dev.jdtech.jellyfin.models.HomeSection
import dev.jdtech.jellyfin.models.UiText
import dev.jdtech.jellyfin.models.View
import dev.jdtech.jellyfin.settings.domain.HomeRowIds
import java.util.UUID
import kotlinx.collections.immutable.persistentListOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpNextMergeTest {

    @Test
    fun `mergeUpNextItems emits resume first and deduplicates by id, in-progress series, and intra-nextUp series`() {
        val showA = UUID.randomUUID()
        val showB = UUID.randomUUID()
        val showC = UUID.randomUUID()

        val resumeMovie = dummyMovie.copy(id = UUID.randomUUID(), name = "Resume Movie")
        val resumeEpA1 = dummyEpisode.copy(id = UUID.randomUUID(), seriesId = showA, indexNumber = 1)
        val duplicateSameId = resumeEpA1.copy()
        val nextUpSameSeriesA2 = dummyEpisode.copy(id = UUID.randomUUID(), seriesId = showA, indexNumber = 2)
        val nextUpB1 = dummyEpisode.copy(id = UUID.randomUUID(), seriesId = showB, indexNumber = 1)
        val nextUpB2DupSeries = dummyEpisode.copy(id = UUID.randomUUID(), seriesId = showB, indexNumber = 2)
        val nextUpC1 = dummyEpisode.copy(id = UUID.randomUUID(), seriesId = showC, indexNumber = 1)

        val merged =
            mergeUpNextItems(
                resumeItems = listOf(resumeMovie, resumeEpA1),
                nextUpEpisodes =
                    listOf(
                        duplicateSameId,
                        nextUpSameSeriesA2,
                        nextUpB1,
                        nextUpB2DupSeries,
                        nextUpC1,
                    ),
            )

        assertEquals(
            listOf(resumeMovie.id, resumeEpA1.id, nextUpB1.id, nextUpC1.id),
            merged.map { it.id },
        )
    }

    @Test
    fun `mergeUpNextItems does not collide zero sentinel seriesIds`() {
        val zero = UUID(0L, 0L)
        val ep1 = dummyEpisode.copy(id = UUID.randomUUID(), seriesId = zero, indexNumber = 1)
        val ep2 = dummyEpisode.copy(id = UUID.randomUUID(), seriesId = zero, indexNumber = 2)

        val merged = mergeUpNextItems(resumeItems = listOf(ep1), nextUpEpisodes = listOf(ep2))
        assertEquals(listOf(ep1.id, ep2.id), merged.map { it.id })
    }

    @Test
    fun `deduplicatedForDisplay deduplicates UpNext to Suggestions to Views to Offline and prunes empty rows`() {
        val sharedMovie = dummyMovie.copy(id = UUID.randomUUID(), name = "Shared Movie")
        val suggestionOnly = dummyMovie.copy(id = UUID.randomUUID(), name = "Suggestion Only")
        val latestOnly = dummyMovie.copy(id = UUID.randomUUID(), name = "Latest Only")

        val state =
            HomeState(
                upNextSection =
                    HomeItem.Section(
                        HomeSection(
                            id = UUID.randomUUID(),
                            name = UiText.DynamicString("Up Next"),
                            items = listOf(sharedMovie),
                            rowId = HomeRowIds.UP_NEXT,
                        )
                    ),
                suggestionsSection =
                    HomeItem.Suggestions(
                        id = UUID.randomUUID(),
                        items = listOf(sharedMovie, suggestionOnly),
                    ),
                views =
                    persistentListOf(
                        HomeItem.ViewItem(
                            View(
                                id = UUID.randomUUID(),
                                name = "Pruned Library",
                                items = listOf(sharedMovie, suggestionOnly),
                                type = CollectionType.Movies,
                            )
                        ),
                        HomeItem.ViewItem(
                            View(
                                id = UUID.randomUUID(),
                                name = "Movies",
                                items = listOf(suggestionOnly, latestOnly),
                                type = CollectionType.Movies,
                            )
                        ),
                    ),
                offlineLibrarySections =
                    persistentListOf(
                        HomeItem.Section(
                            HomeSection(
                                id = UUID.randomUUID(),
                                name = UiText.DynamicString("Offline Movies"),
                                items = listOf(latestOnly),
                                rowId = HomeRowIds.offline("movies"),
                            )
                        )
                    ),
            )

        val dedup = state.deduplicatedForDisplay()

        assertEquals(listOf(sharedMovie.id), dedup.upNextSection?.homeSection?.items?.map { it.id })
        assertEquals(listOf(suggestionOnly.id), dedup.suggestionsSection?.items?.map { it.id })
        assertEquals(1, dedup.views.size)
        assertEquals("Movies", dedup.views.first().view.name)
        assertEquals(listOf(latestOnly.id), dedup.views.first().view.items.map { it.id })
        assertEquals(emptyList<HomeItem.Section>(), dedup.offlineLibrarySections)
    }

    @Test
    fun `deduplicatedForDisplay prunes completely duplicate suggestions section to null`() {
        val movie = dummyMovie.copy(id = UUID.randomUUID())
        val state =
            HomeState(
                upNextSection =
                    HomeItem.Section(
                        HomeSection(
                            id = UUID.randomUUID(),
                            name = UiText.DynamicString("Up Next"),
                            items = listOf(movie),
                            rowId = HomeRowIds.UP_NEXT,
                        )
                    ),
                suggestionsSection = HomeItem.Suggestions(id = UUID.randomUUID(), items = listOf(movie)),
            )

        assertNull(state.deduplicatedForDisplay().suggestionsSection)
    }
}
