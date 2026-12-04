package dev.jdtech.jellyfin.presentation.film

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.xr.compose.spatial.SpatialDialog
import dev.jdtech.jellyfin.film.presentation.show.ShowAction
import dev.jdtech.jellyfin.film.presentation.show.ShowState
import dev.jdtech.jellyfin.film.presentation.show.ShowViewModel
import dev.jdtech.jellyfin.models.BulkDownloadSettings
import dev.jdtech.jellyfin.models.DownloadMode
import dev.jdtech.jellyfin.models.DownloadRequest
import dev.jdtech.jellyfin.models.SpatialFinItem
import dev.jdtech.jellyfin.models.SpatialFinShow
import dev.jdtech.jellyfin.models.SpatialFinSource
import dev.jdtech.jellyfin.models.SpatialFinSourceType
import dev.jdtech.jellyfin.presentation.film.components.ActorsRow
import dev.jdtech.jellyfin.presentation.film.components.DetailMetadataRow
import dev.jdtech.jellyfin.presentation.film.components.Direction
import dev.jdtech.jellyfin.presentation.film.components.DownloadBackgroundConsentDialog
import dev.jdtech.jellyfin.presentation.film.components.DownloadOptionsDialog
import dev.jdtech.jellyfin.presentation.film.components.InfoText
import dev.jdtech.jellyfin.presentation.film.components.InlineSeasonEpisodeBrowser
import dev.jdtech.jellyfin.presentation.film.components.ItemButtonsBar
import dev.jdtech.jellyfin.presentation.film.components.ItemHeader
import dev.jdtech.jellyfin.presentation.film.components.ItemPoster
import dev.jdtech.jellyfin.presentation.film.components.ItemTopBar
import dev.jdtech.jellyfin.presentation.film.components.OverviewText
import dev.jdtech.jellyfin.presentation.film.components.RatingsRow
import dev.jdtech.jellyfin.presentation.film.components.SimilarItemsRow
import dev.jdtech.jellyfin.presentation.player.PlayRequest
import dev.jdtech.jellyfin.presentation.utils.rememberSafePadding
import dev.jdtech.jellyfin.utils.getShowDateString
import dev.spatialfin.presentation.theme.spacings
import java.util.UUID
import org.jellyfin.sdk.model.api.BaseItemKind

private enum class PendingBulkDownloadKind {
    ACTIVE_SEASON_ALL,
    ACTIVE_SEASON_UNWATCHED,
    SELECTED_EPISODES,
}

@Composable
fun ShowScreen(
    showId: UUID,
    initialSeasonId: UUID? = null,
    navigateBack: () -> Unit,
    navigateHome: () -> Unit,
    navigateToItem: (item: SpatialFinItem) -> Unit,
    navigateToPerson: (personId: UUID) -> Unit,
    onPlay: (PlayRequest) -> Unit,
    viewModel: ShowViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current

    val state by viewModel.state.collectAsStateWithLifecycle()

    LaunchedEffect(showId, initialSeasonId) {
        viewModel.loadShow(showId = showId, initialSeasonId = initialSeasonId)
    }

    LaunchedEffect(state.bulkDownload.result) {
        val result = state.bulkDownload.result ?: return@LaunchedEffect
        val message = buildString {
            if (result.queued > 0) append("${result.queued} episodes queued")
            if (result.skipped > 0) {
                if (isNotEmpty()) append(", ")
                append("${result.skipped} already downloaded")
            }
            if (result.failed > 0) {
                if (isNotEmpty()) append(", ")
                append("${result.failed} failed")
            }
        }
        if (message.isNotBlank()) {
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }
        viewModel.onAction(ShowAction.ClearBulkDownloadResult)
    }

    ShowScreenLayout(
        state = state,
        onAction = { action ->
            when (action) {
                is ShowAction.Play -> {
                    onPlay(
                        PlayRequest.LibraryItem(
                            itemId = showId,
                            itemKind = BaseItemKind.SERIES.serialName,
                            immersive = !action.multitask,
                        )
                    )
                }
                is ShowAction.PlayTrailer -> {
                    try {
                        uriHandler.openUri(action.trailer)
                    } catch (e: IllegalArgumentException) {
                        Toast.makeText(context, e.localizedMessage, Toast.LENGTH_SHORT).show()
                    }
                }
                is ShowAction.OnBackClick -> navigateBack()
                is ShowAction.OnHomeClick -> navigateHome()
                is ShowAction.NavigateToItem -> navigateToItem(action.item)
                is ShowAction.NavigateToEpisode -> {
                    state.seriesBrowser.activeEpisodes
                        .firstOrNull { it.id == action.episodeId }
                        ?.let(navigateToItem)
                }
                is ShowAction.NavigateToPerson -> navigateToPerson(action.personId)
                else -> Unit
            }
            viewModel.onAction(action)
        },
    )
}

@Composable
private fun ShowScreenLayout(state: ShowState, onAction: (ShowAction) -> Unit) {
    val safePadding = rememberSafePadding()

    val paddingStart = safePadding.start + MaterialTheme.spacings.default
    val paddingEnd = safePadding.end + MaterialTheme.spacings.default
    val paddingBottom = safePadding.bottom + MaterialTheme.spacings.default

    val scrollState = rememberScrollState()
    var pendingBulkDownload by remember { mutableStateOf<PendingBulkDownloadKind?>(null) }

    Box(modifier = Modifier.fillMaxSize()) {
        state.show?.let { show ->
            Column(modifier = Modifier.fillMaxWidth().verticalScroll(scrollState)) {
                ItemHeader(
                    item = show,
                    scrollState = scrollState,
                    showLogo = true,
                    content = {
                        Row(
                            modifier =
                                Modifier.align(Alignment.BottomStart)
                                    .padding(start = paddingStart, end = paddingEnd),
                            verticalAlignment = Alignment.Bottom,
                            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacings.medium),
                        ) {
                            ItemPoster(
                                item = show,
                                direction = Direction.VERTICAL,
                                modifier = Modifier.width(144.dp).clip(MaterialTheme.shapes.medium),
                            )
                            Column(
                                modifier = Modifier.weight(1f).padding(bottom = MaterialTheme.spacings.extraSmall),
                                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacings.small),
                            ) {
                                show.originalTitle?.let { originalTitle ->
                                    if (originalTitle != show.name) {
                                        Text(
                                            text = originalTitle,
                                            overflow = TextOverflow.Ellipsis,
                                            maxLines = 1,
                                            style = MaterialTheme.typography.titleMedium,
                                            color = Color.White.copy(alpha = 0.86f),
                                        )
                                    }
                                }
                                DetailMetadataRow(items = buildShowHeroMetadata(show, state.seasons))
                                if (state.displayRatings && show.ratings.isNotEmpty()) {
                                    RatingsRow(ratings = show.ratings)
                                }
                                show.overview.takeIf { it.isNotBlank() }?.let { overview ->
                                    Text(
                                        text = overview,
                                        overflow = TextOverflow.Ellipsis,
                                        maxLines = 3,
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = Color.White.copy(alpha = 0.9f),
                                    )
                                }
                            }
                        }
                    },
                )
                Column(modifier = Modifier.padding(start = paddingStart, end = paddingEnd)) {
                    Spacer(Modifier.height(MaterialTheme.spacings.small))
                    ItemButtonsBar(
                        item = show,
                        onPlayClick = { startFromBeginning, _, _, multitask ->
                            onAction(ShowAction.Play(startFromBeginning = startFromBeginning, multitask = multitask))
                        },
                        onSyncPlayClick = null,
                        onMarkAsPlayedClick = {
                            when (show.played) {
                                true -> onAction(ShowAction.UnmarkAsPlayed)
                                false -> onAction(ShowAction.MarkAsPlayed)
                            }
                        },
                        onMarkAsFavoriteClick = {
                            when (show.favorite) {
                                true -> onAction(ShowAction.UnmarkAsFavorite)
                                false -> onAction(ShowAction.MarkAsFavorite)
                            }
                        },
                        onTrailerClick = { uri -> onAction(ShowAction.PlayTrailer(uri)) },
                        onDownloadClick = {},
                        onDownloadCancelClick = {},
                        onDownloadDeleteClick = {},
                        onMetadataSaved = { onAction(ShowAction.ReloadAfterMetadataEdit) },
                        modifier = Modifier.fillMaxWidth(),
                        canPlay = state.seasons.isNotEmpty() || state.downloadedEpisodes.isNotEmpty(),
                    )
                    Spacer(Modifier.height(MaterialTheme.spacings.medium))
                }

                InlineSeasonEpisodeBrowser(
                    state = state.seriesBrowser,
                    onSelectSeason = { seasonId -> onAction(ShowAction.SelectSeason(seasonId)) },
                    onEpisodeClick = { episode -> onAction(ShowAction.NavigateToItem(episode)) },
                    onRetry = { onAction(ShowAction.RetrySeasonEpisodes) },
                    contentPadding = PaddingValues(start = paddingStart, end = paddingEnd),
                    highlightedEpisodeId = state.nextUp?.id,
                    showSeasonActions = true,
                    isOffline = dev.jdtech.jellyfin.presentation.utils.LocalOfflineMode.current,
                    isQueuingBulkDownload = state.bulkDownload.isQueuing,
                    onDownloadSeason = { unwatchedOnly ->
                        pendingBulkDownload =
                            if (unwatchedOnly) {
                                PendingBulkDownloadKind.ACTIVE_SEASON_UNWATCHED
                            } else {
                                PendingBulkDownloadKind.ACTIVE_SEASON_ALL
                            }
                    },
                    onMarkSeasonWatched = { onAction(ShowAction.MarkActiveSeasonWatched) },
                    showMultiSelectAction = true,
                    selectionMode = state.selectionMode,
                    selectedEpisodeIds = state.selectedEpisodeIds,
                    onToggleSelectionMode = { enabled ->
                        onAction(ShowAction.ToggleSelectionMode(enabled))
                    },
                    onToggleEpisodeSelection = { episodeId ->
                        onAction(ShowAction.ToggleEpisodeSelection(episodeId))
                    },
                    onDownloadSelected = {
                        pendingBulkDownload = PendingBulkDownloadKind.SELECTED_EPISODES
                    },
                )
                Spacer(Modifier.height(MaterialTheme.spacings.medium))

                Column(modifier = Modifier.padding(start = paddingStart, end = paddingEnd)) {
                    OverviewText(text = show.overview, maxCollapsedLines = 3)
                    Spacer(Modifier.height(MaterialTheme.spacings.medium))
                    InfoText(
                        genres = show.genres,
                        director = state.director,
                        writers = state.writers,
                    )
                    Spacer(Modifier.height(MaterialTheme.spacings.medium))
                }

                if (state.actors.isNotEmpty()) {
                    ActorsRow(
                        actors = state.actors,
                        onActorClick = { personId ->
                            onAction(ShowAction.NavigateToPerson(personId))
                        },
                        contentPadding = PaddingValues(start = paddingStart, end = paddingEnd),
                    )
                }
                if (state.related.similar.isNotEmpty()) {
                    if (state.actors.isNotEmpty()) Spacer(Modifier.height(MaterialTheme.spacings.medium))
                    SimilarItemsRow(
                        items = state.related.similar,
                        onItemClick = { item -> onAction(ShowAction.NavigateToItem(item)) },
                        contentPadding = PaddingValues(start = paddingStart, end = paddingEnd),
                        displayRatings = state.displayRatings,
                    )
                }
                Spacer(Modifier.height(paddingBottom))
            }
        } ?: run { CircularProgressIndicator(modifier = Modifier.align(Alignment.Center)) }

        ItemTopBar(
            hasBackButton = true,
            hasHomeButton = true,
            onBackClick = { onAction(ShowAction.OnBackClick) },
            onHomeClick = { onAction(ShowAction.OnHomeClick) },
        )
    }

    pendingBulkDownload?.let { kind ->
        val templateSources =
            remember(state.seriesBrowser.activeEpisodes) {
                state.seriesBrowser.activeEpisodes
                    .firstOrNull { it.sources.isNotEmpty() }
                    ?.sources
                    ?.take(1)
                    ?: listOf(
                        SpatialFinSource(
                            id = "season-bulk-default",
                            name = "Season episodes",
                            type = SpatialFinSourceType.REMOTE,
                            path = "",
                            size = 0L,
                            mediaStreams = emptyList(),
                        )
                    )
            }
        SpatialDialog(onDismissRequest = { pendingBulkDownload = null }) {
            DownloadOptionsDialog(
                sources = templateSources,
                initialRequest =
                    DownloadRequest(
                        sourceId = templateSources.first().id,
                        mode = DownloadMode.ORIGINAL,
                    ),
                onConfirm = { request ->
                    val settings =
                        BulkDownloadSettings(
                            mode = request.mode,
                            videoBitrate =
                                if (request.mode == DownloadMode.TRANSCODED) request.videoBitrate
                                else null,
                        )
                    when (kind) {
                        PendingBulkDownloadKind.ACTIVE_SEASON_ALL ->
                            onAction(ShowAction.DownloadActiveSeason(unwatchedOnly = false, settings = settings))
                        PendingBulkDownloadKind.ACTIVE_SEASON_UNWATCHED ->
                            onAction(ShowAction.DownloadActiveSeason(unwatchedOnly = true, settings = settings))
                        PendingBulkDownloadKind.SELECTED_EPISODES ->
                            onAction(ShowAction.DownloadSelectedEpisodes(settings = settings))
                    }
                    pendingBulkDownload = null
                },
                onDismiss = { pendingBulkDownload = null },
            )
        }
    }

    DownloadBackgroundConsentDialog(
        show = state.bulkDownload.isQueuing || state.bulkDownload.result != null,
        onDismiss = {},
    )
}

private fun buildShowHeroMetadata(
    show: SpatialFinShow,
    seasons: List<dev.jdtech.jellyfin.models.SpatialFinSeason>,
): List<String> =
    buildList {
        getShowDateString(show).takeIf { it.isNotBlank() }?.let(::add)
        if (show.runtimeTicks > 0L) {
            add("${show.runtimeTicks.div(600000000)} min")
        }
        if (seasons.isNotEmpty()) {
            add("${seasons.size} seasons")
        }
        show.officialRating?.takeIf { it.isNotBlank() }?.let(::add)
        show.unplayedItemCount?.takeIf { it > 0 }?.let { add("$it unwatched") }
    }
