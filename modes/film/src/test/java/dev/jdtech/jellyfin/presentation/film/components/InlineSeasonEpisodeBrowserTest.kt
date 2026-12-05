package dev.jdtech.jellyfin.presentation.film.components

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import dev.jdtech.jellyfin.core.presentation.dummy.dummyEpisode
import dev.jdtech.jellyfin.core.presentation.dummy.dummySeason
import dev.jdtech.jellyfin.film.domain.SeriesBrowserState
import dev.spatialfin.presentation.theme.SpatialFinTheme
import java.util.UUID
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class InlineSeasonEpisodeBrowserTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun `watched episodes render a Watched pill while unwatched episodes do not`() {
        val seriesId = UUID.randomUUID()
        val season = dummySeason.copy(id = UUID.randomUUID(), seriesId = seriesId, indexNumber = 1, name = "Season 1")
        val watchedSibling = dummyEpisode.copy(
            id = UUID.randomUUID(),
            seriesId = seriesId,
            seasonId = season.id,
            indexNumber = 1,
            name = "Pilot",
            played = true,
        )
        val currentUnwatched = dummyEpisode.copy(
            id = UUID.randomUUID(),
            seriesId = seriesId,
            seasonId = season.id,
            indexNumber = 2,
            name = "Second Chapter",
            played = false,
        )

        val browserState = SeriesBrowserState(
            seriesId = seriesId,
            seasons = persistentListOf(season),
            selectedSeasonId = season.id,
            episodesBySeason = persistentMapOf(season.id to persistentListOf(watchedSibling, currentUnwatched)),
        )

        compose.setContent {
            SpatialFinTheme {
                InlineSeasonEpisodeBrowser(
                    state = browserState,
                    onSelectSeason = {},
                    onEpisodeClick = {},
                    onRetry = {},
                    highlightedEpisodeId = currentUnwatched.id,
                )
            }
        }

        compose.onNodeWithText("E1 · Pilot").assertIsDisplayed()
        compose.onNodeWithText("E2 · Second Chapter").assertIsDisplayed()
        compose.onAllNodesWithText("Watched").assertCountEquals(1)
        compose.onNodeWithText("Watched").assertIsDisplayed()
        compose.onNodeWithText("Now viewing").assertIsDisplayed()
    }

    @Test
    fun `highlighted episode that is already watched shows both Now viewing and Watched`() {
        val seriesId = UUID.randomUUID()
        val season = dummySeason.copy(id = UUID.randomUUID(), seriesId = seriesId, indexNumber = 1, name = "Season 1")
        val currentWatched = dummyEpisode.copy(
            id = UUID.randomUUID(),
            seriesId = seriesId,
            seasonId = season.id,
            indexNumber = 1,
            name = "Rewatch Episode",
            played = true,
        )
        val unwatchedNext = dummyEpisode.copy(
            id = UUID.randomUUID(),
            seriesId = seriesId,
            seasonId = season.id,
            indexNumber = 2,
            name = "Next Episode",
            played = false,
        )

        val browserState = SeriesBrowserState(
            seriesId = seriesId,
            seasons = persistentListOf(season),
            selectedSeasonId = season.id,
            episodesBySeason = persistentMapOf(season.id to persistentListOf(currentWatched, unwatchedNext)),
        )

        compose.setContent {
            SpatialFinTheme {
                InlineSeasonEpisodeBrowser(
                    state = browserState,
                    onSelectSeason = {},
                    onEpisodeClick = {},
                    onRetry = {},
                    highlightedEpisodeId = currentWatched.id,
                )
            }
        }

        compose.onNodeWithText("Now viewing").assertIsDisplayed()
        compose.onAllNodesWithText("Watched").assertCountEquals(1)
        compose.onNodeWithText("Watched").assertIsDisplayed()
    }
}
