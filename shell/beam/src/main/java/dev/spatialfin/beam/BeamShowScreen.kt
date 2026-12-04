package dev.spatialfin.beam

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.jdtech.jellyfin.core.R as CoreR
import dev.jdtech.jellyfin.film.domain.detailHeroMetadata
import dev.jdtech.jellyfin.models.isDownloaded
import dev.jdtech.jellyfin.player.beam.BeamPlayerActivity
import dev.jdtech.jellyfin.player.beam.LocalBeamWidth
import dev.jdtech.jellyfin.player.beam.isCompact
import dev.jdtech.jellyfin.player.beam.isExpanded
import dev.jdtech.jellyfin.presentation.film.components.ActorsRow
import dev.jdtech.jellyfin.presentation.film.components.EditExternalIdsDialog
import dev.jdtech.jellyfin.presentation.film.components.InlineSeasonEpisodeBrowser
import dev.jdtech.jellyfin.presentation.utils.LocalOfflineMode
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jellyfin.sdk.model.api.PersonKind

private enum class BeamPendingBulkKind {
    ALL_SHOW,
    ACTIVE_SEASON_ALL,
    ACTIVE_SEASON_UNWATCHED,
}

@Composable
fun BeamShowScreen(
    contentPadding: PaddingValues,
    showId: UUID,
    initialSeasonId: UUID? = null,
    onBack: () -> Unit,
    onOpenSeason: (UUID) -> Unit,
    onOpenItem: (UUID) -> Unit,
    onOpenPerson: (UUID) -> Unit,
    onOpenShow: (UUID) -> Unit,
    viewModel: BeamShowViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val fcastSession = dev.spatialfin.fcast.session.LocalFCastSession.current
    val scope = rememberCoroutineScope()
    val width = LocalBeamWidth.current
    val bodyHorizontalPadding =
        when {
            width.isExpanded -> 0.dp
            width.isCompact -> 16.dp
            else -> 28.dp
        }
    var pendingBulkDownload by rememberSaveable(showId) { mutableStateOf<BeamPendingBulkKind?>(null) }
    var showOverflow by rememberSaveable(showId) { mutableStateOf(false) }
    var showEditExternalIds by rememberSaveable(showId) { mutableStateOf(false) }

    LaunchedEffect(showId, initialSeasonId) {
        viewModel.load(showId, initialSeasonId = initialSeasonId)
    }

    LaunchedEffect(state.bulkDownload.result) {
        val result = state.bulkDownload.result ?: return@LaunchedEffect
        result.storageShortfallBytes?.let { shortfall ->
            val mb = shortfall / (1024 * 1024)
            Toast.makeText(context, "Low storage: need ~${mb}MB more space", Toast.LENGTH_LONG).show()
        }
        val msg = buildString {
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
        if (msg.isNotBlank()) Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
        viewModel.clearBulkDownloadResult()
    }

    val currentShow = state.show?.takeIf { it.id == showId }

    when {
        state.isLoading || (currentShow == null && state.error == null) ->
            BeamScaffoldBody(contentPadding = contentPadding) {
                item { LoadingCard("Loading series...") }
            }
        state.error != null ->
            BeamScaffoldBody(contentPadding = contentPadding) {
                item {
                    ErrorCard(
                        title = "Couldn't load this series",
                        body = state.error?.localizedMessage ?: "Unknown error",
                        onRetry = { viewModel.load(showId, initialSeasonId = initialSeasonId) },
                    )
                }
            }
        currentShow == null ->
            BeamScaffoldBody(contentPadding = contentPadding) {
                item { BeamEmptyCard("This series is no longer available.") }
            }
        else -> {
            val show = currentShow
            val supportingLine =
                show.originalTitle?.takeIf { !it.isNullOrBlank() && it != show.name }
                    ?: show.genres.take(3).takeIf { it.isNotEmpty() }?.joinToString(" • ")
            BeamTwoPaneDetailLayout(
                contentPadding = contentPadding,
                scrollResetKey = showId,
                heroPane = {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        BeamDetailHeroCard(
                            item = show,
                            eyebrow = "Series",
                            supportingLine = supportingLine,
                            hero = show.detailHeroMetadata(),
                            onBack = onBack,
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                state.nextUp?.let { nextEpisode ->
                                    FilledIconButton(
                                        onClick = { launchServerItem(context, fcastSession, scope, nextEpisode) },
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.PlayArrow,
                                            contentDescription =
                                                if (nextEpisode.playbackPositionTicks > 0L) "Resume Episode"
                                                else "Play Next",
                                        )
                                    }
                                }
                                FilledTonalIconButton(onClick = { viewModel.toggleFavorite() }) {
                                    Icon(
                                        imageVector =
                                            if (show.favorite) Icons.Rounded.Favorite
                                            else Icons.Rounded.FavoriteBorder,
                                        contentDescription =
                                            if (show.favorite) "Favorited" else "Favorite",
                                    )
                                }
                                FilledTonalIconButton(onClick = { viewModel.togglePlayed() }) {
                                    Icon(
                                        imageVector =
                                            if (show.played) Icons.Rounded.CheckCircle
                                            else Icons.Rounded.Check,
                                        contentDescription =
                                            if (show.played) "Watched" else "Mark watched",
                                    )
                                }
                                BeamOverflowMenu(
                                    expanded = showOverflow,
                                    onExpandedChange = { showOverflow = it },
                                    extraItems = {
                                        state.nextUp?.let { nextEpisode ->
                                            DropdownMenuItem(
                                                text = { Text("SyncPlay") },
                                                onClick = {
                                                    showOverflow = false
                                                    BeamPlayerActivity
                                                        .createIntentForSpatialItem(
                                                            context = context,
                                                            item = nextEpisode,
                                                            openSyncPlayDialogOnStart = true,
                                                        )
                                                        ?.let(context::startActivity)
                                                },
                                            )
                                        }
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    if (state.bulkDownload.isQueuing) "Queuing…"
                                                    else "Download Show"
                                                )
                                            },
                                            onClick = {
                                                showOverflow = false
                                                pendingBulkDownload = BeamPendingBulkKind.ALL_SHOW
                                            },
                                        )
                                        DropdownMenuItem(
                                            text = { Text("Edit external IDs") },
                                            onClick = {
                                                showOverflow = false
                                                showEditExternalIds = true
                                            },
                                        )
                                    },
                                )
                            }
                        }
                        if (width.isExpanded && show.overview.isNotBlank()) {
                            Text(
                                text = show.overview,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 8.dp),
                            )
                        }
                    }
                },
                bodyContent = {
                    if (!width.isExpanded && show.overview.isNotBlank()) {
                        item(key = "show-overview") {
                            Text(
                                text = show.overview,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = bodyHorizontalPadding),
                            )
                        }
                    }
                    item(key = "inline-season-browser") {
                        InlineSeasonEpisodeBrowser(
                            state = state.seriesBrowser,
                            onSelectSeason = { seasonId -> viewModel.selectSeason(seasonId) },
                            onEpisodeClick = { episode -> onOpenItem(episode.id) },
                            onRetry = { viewModel.retryActiveSeason() },
                            contentPadding = PaddingValues(horizontal = bodyHorizontalPadding),
                            highlightedEpisodeId = state.nextUp?.id,
                            showSeasonActions = true,
                            isOffline = LocalOfflineMode.current,
                            isQueuingBulkDownload = state.bulkDownload.isQueuing,
                            onDownloadSeason = { unwatchedOnly ->
                                pendingBulkDownload =
                                    if (unwatchedOnly) BeamPendingBulkKind.ACTIVE_SEASON_UNWATCHED
                                    else BeamPendingBulkKind.ACTIVE_SEASON_ALL
                            },
                            onMarkSeasonWatched = { viewModel.markActiveSeasonWatched() },
                            showMultiSelectAction = false,
                        )
                    }
                    val showActors = show.people.filter { person -> person.type == PersonKind.ACTOR }
                    if (showActors.isNotEmpty()) {
                        item {
                            ActorsRow(
                                actors = showActors,
                                onActorClick = onOpenPerson,
                                contentPadding = PaddingValues(horizontal = bodyHorizontalPadding),
                            )
                        }
                    }
                    if (state.related.similar.isNotEmpty()) {
                        item {
                            Text(
                                stringResource(CoreR.string.more_like_this),
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = bodyHorizontalPadding),
                            )
                        }
                        item {
                            BeamPosterCarousel(
                                items = state.related.similar,
                                contentPadding = PaddingValues(horizontal = bodyHorizontalPadding, vertical = 4.dp),
                                onItemClick = { similar ->
                                    openServerItem(
                                        context,
                                        similar,
                                        { _, _, _ -> },
                                        onOpenShow,
                                        onOpenSeason,
                                        onOpenItem,
                                    )
                                },
                            )
                        }
                    }
                },
            )
        }
    }

    pendingBulkDownload?.let { kind ->
        val (title, description, confirmLabel) =
            when (kind) {
                BeamPendingBulkKind.ALL_SHOW ->
                    Triple(
                        "Download Show",
                        "All episodes across ${state.seasons.size} season(s) will be queued for download.",
                        "Download All",
                    )
                BeamPendingBulkKind.ACTIVE_SEASON_ALL -> {
                    val count = state.seriesBrowser.activeEpisodes.count { !it.isDownloaded() }
                    Triple(
                        "Download Season",
                        "$count episode(s) in this season will be queued for download.",
                        "Download Season",
                    )
                }
                BeamPendingBulkKind.ACTIVE_SEASON_UNWATCHED -> {
                    val count = state.seriesBrowser.activeEpisodes.count { !it.isDownloaded() && !it.played }
                    Triple(
                        "Download Unwatched",
                        "$count unwatched episode(s) in this season will be queued for download.",
                        "Download Unwatched",
                    )
                }
            }
        BeamBulkDownloadDialog(
            title = title,
            description = description,
            confirmLabel = confirmLabel,
            onConfirm = { settings ->
                when (kind) {
                    BeamPendingBulkKind.ALL_SHOW -> viewModel.downloadShow(showId, settings)
                    BeamPendingBulkKind.ACTIVE_SEASON_ALL ->
                        viewModel.downloadActiveSeason(unwatchedOnly = false, settings = settings)
                    BeamPendingBulkKind.ACTIVE_SEASON_UNWATCHED ->
                        viewModel.downloadActiveSeason(unwatchedOnly = true, settings = settings)
                }
                pendingBulkDownload = null
            },
            onDismiss = { pendingBulkDownload = null },
        )
    }
    if (showEditExternalIds) {
        state.show?.let { show ->
            val editScope = rememberCoroutineScope()
            EditExternalIdsDialog(
                itemId = show.id,
                initialTitle = show.name,
                initialYear = show.productionYear,
                onDismiss = { showEditExternalIds = false },
                onSaved = {
                    editScope.launch {
                        delay(5_000)
                        viewModel.load(showId, initialSeasonId = state.seriesBrowser.selectedSeasonId)
                    }
                },
            )
        }
    }
}

@Composable
fun BeamSeasonRedirectScreen(
    contentPadding: PaddingValues,
    seasonId: UUID,
    onResolvedShow: (showId: UUID, initialSeasonId: UUID) -> Unit,
    onBack: () -> Unit,
    viewModel: BeamSeasonViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    LaunchedEffect(seasonId) {
        viewModel.resolveShowId(seasonId)
    }

    LaunchedEffect(seasonId, state.resolvedShowId) {
        val showId = state.resolvedShowId ?: return@LaunchedEffect
        onResolvedShow(showId, seasonId)
    }

    when {
        state.isLoading || state.resolvedShowId != null ->
            BeamScaffoldBody(contentPadding = contentPadding) {
                item { LoadingCard("Opening season...") }
            }
        else ->
            BeamScaffoldBody(contentPadding = contentPadding) {
                item {
                    ErrorCard(
                        title = "Couldn't open this season",
                        body = state.error?.localizedMessage ?: "Unknown error",
                        onRetry = onBack,
                    )
                }
            }
    }
}
