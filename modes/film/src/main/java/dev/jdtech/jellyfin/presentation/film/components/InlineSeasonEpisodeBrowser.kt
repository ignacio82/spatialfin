package dev.jdtech.jellyfin.presentation.film.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.jdtech.jellyfin.core.R as CoreR
import dev.jdtech.jellyfin.core.presentation.components.FloatingProgressBar
import dev.jdtech.jellyfin.film.domain.SeriesBrowserState
import dev.jdtech.jellyfin.film.domain.initialScrollIndexFor
import dev.jdtech.jellyfin.models.SpatialFinEpisode
import dev.jdtech.jellyfin.models.isDownloaded
import dev.jdtech.jellyfin.models.isDownloading
import dev.jdtech.jellyfin.presentation.utils.LocalOfflineMode
import dev.spatialfin.presentation.theme.spacings
import java.util.UUID

/**
 * Shared Material 3 inline season-tab + 16:9 episode strip browser used identically by XR
 * (`ShowScreen`, `EpisodeScreen`) and Beam (`BeamShowScreen`, `BeamItemDetailScreen`).
 */
@Composable
fun InlineSeasonEpisodeBrowser(
    state: SeriesBrowserState,
    onSelectSeason: (UUID) -> Unit,
    onEpisodeClick: (SpatialFinEpisode) -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    highlightedEpisodeId: UUID? = null,
    showSeasonActions: Boolean = false,
    isOffline: Boolean = false,
    isQueuingBulkDownload: Boolean = false,
    onDownloadSeason: ((unwatchedOnly: Boolean) -> Unit)? = null,
    onMarkSeasonWatched: (() -> Unit)? = null,
    showMultiSelectAction: Boolean = false,
    selectionMode: Boolean = false,
    selectedEpisodeIds: Set<UUID> = emptySet(),
    onToggleSelectionMode: ((Boolean) -> Unit)? = null,
    onToggleEpisodeSelection: ((UUID) -> Unit)? = null,
    onDownloadSelected: (() -> Unit)? = null,
) {
    if (
        !state.isLoadingSeasons &&
            state.seasons.isEmpty() &&
            state.activeEpisodes.isEmpty() &&
            state.episodesError == null
    ) {
        return
    }

    val activeEpisodes = state.activeEpisodes
    val downloadableCount = remember(activeEpisodes) { activeEpisodes.count { !it.isDownloaded() } }
    val unwatchedDownloadableCount =
        remember(activeEpisodes) { activeEpisodes.count { !it.isDownloaded() && !it.played } }
    val selectedDownloadableCount =
        remember(activeEpisodes, selectedEpisodeIds) {
            activeEpisodes.count { it.id in selectedEpisodeIds && !it.isDownloaded() }
        }
    var overflowExpanded by remember { mutableStateOf(false) }

    val listState = rememberLazyListState()
    var lastScrolledSeasonId by remember { mutableStateOf<UUID?>(null) }

    // Scroll to the highlighted episode when first loading a season containing it,
    // and reset scroll to index 0 whenever the user switches to a different season tab.
    LaunchedEffect(state.selectedSeasonId, activeEpisodes, highlightedEpisodeId) {
        val seasonId = state.selectedSeasonId ?: return@LaunchedEffect
        if (lastScrolledSeasonId != seasonId) {
            if (activeEpisodes.isNotEmpty()) {
                val targetIndex =
                    if (highlightedEpisodeId != null && activeEpisodes.any { it.id == highlightedEpisodeId }) {
                        activeEpisodes.initialScrollIndexFor(highlightedEpisodeId)
                    } else {
                        0
                    }
                listState.scrollToItem(targetIndex)
                lastScrolledSeasonId = seasonId
            } else {
                listState.scrollToItem(0)
            }
        }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        // Section header + optional season actions menu (shown on Show, hidden on Episode).
        Row(
            modifier = Modifier.fillMaxWidth().padding(contentPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            DetailSectionHeader(
                title =
                    state.selectedSeason?.name?.takeIf { it.isNotBlank() }
                        ?: stringResource(CoreR.string.episodes_label),
                modifier = Modifier.weight(1f),
            )

            val hasSeasonMenuActions =
                showSeasonActions &&
                    !selectionMode &&
                    !isOffline &&
                    (
                        (downloadableCount > 0 && onDownloadSeason != null) ||
                            onMarkSeasonWatched != null ||
                            (showMultiSelectAction && downloadableCount > 0 && onToggleSelectionMode != null)
                    )

            if (hasSeasonMenuActions) {
                Box {
                    IconButton(onClick = { overflowExpanded = true }) {
                        Icon(
                            imageVector = Icons.Rounded.MoreVert,
                            contentDescription = "Season actions",
                        )
                    }
                    DropdownMenu(
                        expanded = overflowExpanded,
                        onDismissRequest = { overflowExpanded = false },
                    ) {
                        if (downloadableCount > 0 && onDownloadSeason != null) {
                            DropdownMenuItem(
                                text = { Text("Download season ($downloadableCount)") },
                                onClick = {
                                    overflowExpanded = false
                                    onDownloadSeason(false)
                                },
                            )
                        }
                        if (unwatchedDownloadableCount > 0 && onDownloadSeason != null) {
                            DropdownMenuItem(
                                text = { Text("Download unwatched ($unwatchedDownloadableCount)") },
                                onClick = {
                                    overflowExpanded = false
                                    onDownloadSeason(true)
                                },
                            )
                        }
                        if (onMarkSeasonWatched != null) {
                            DropdownMenuItem(
                                text = { Text("Mark season watched") },
                                onClick = {
                                    overflowExpanded = false
                                    onMarkSeasonWatched()
                                },
                            )
                        }
                        if (showMultiSelectAction && downloadableCount > 0 && onToggleSelectionMode != null) {
                            DropdownMenuItem(
                                text = { Text("Select episodes") },
                                onClick = {
                                    overflowExpanded = false
                                    onToggleSelectionMode(true)
                                },
                            )
                        }
                    }
                }
            }
        }

        // Inline selection action bar (XR multi-select mode).
        if (selectionMode && showMultiSelectAction) {
            Spacer(Modifier.height(MaterialTheme.spacings.small))
            Surface(
                modifier = Modifier.fillMaxWidth().padding(contentPadding),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "$selectedDownloadableCount selected",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { onToggleSelectionMode?.invoke(false) }) {
                        Icon(Icons.Rounded.Close, contentDescription = null)
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(CoreR.string.cancel))
                    }
                    Button(
                        onClick = { onDownloadSelected?.invoke() },
                        enabled = selectedDownloadableCount > 0 && !isQueuingBulkDownload,
                    ) {
                        Icon(Icons.Rounded.Download, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text(
                            if (isQueuingBulkDownload) {
                                "Queuing…"
                            } else {
                                "Download selected ($selectedDownloadableCount)"
                            }
                        )
                    }
                }
            }
        }

        // Season pill tabs (hidden for single-season series).
        if (state.seasons.size > 1) {
            Spacer(Modifier.height(MaterialTheme.spacings.small))
            LazyRow(
                contentPadding = contentPadding,
                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacings.small),
            ) {
                items(items = state.seasons, key = { it.id }) { season ->
                    val label =
                        season.name.takeIf { it.isNotBlank() }
                            ?: if (season.indexNumber == 0) {
                                "Specials"
                            } else {
                                stringResource(CoreR.string.season_number, season.indexNumber)
                            }
                    FilterChip(
                        selected = season.id == state.selectedSeasonId,
                        onClick = { onSelectSeason(season.id) },
                        label = {
                            Text(
                                text = label,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                    )
                }
            }
        }

        Spacer(Modifier.height(MaterialTheme.spacings.small))

        // Episode strip: loading skeletons, explicit error + Retry, or 16:9 episode cards.
        when {
            state.isLoadingSeasons || (state.isLoadingEpisodes && activeEpisodes.isEmpty()) -> {
                LazyRow(
                    contentPadding = contentPadding,
                    horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacings.medium),
                ) {
                    items(count = 4, key = { "ep_skeleton_$it" }) {
                        EpisodeStripSkeletonCard()
                    }
                }
            }
            state.episodesError != null && activeEpisodes.isEmpty() -> {
                Surface(
                    modifier = Modifier.fillMaxWidth().padding(contentPadding),
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Couldn't load episodes",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = state.episodesError,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        OutlinedButton(onClick = onRetry) {
                            Text(stringResource(CoreR.string.retry))
                        }
                    }
                }
            }
            activeEpisodes.isEmpty() -> {
                Text(
                    text = "No episodes available for this season.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(contentPadding),
                )
            }
            else -> {
                LazyRow(
                    state = listState,
                    contentPadding = contentPadding,
                    horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacings.medium),
                ) {
                    items(items = activeEpisodes, key = { it.id }) { episode ->
                        val isHighlighted = episode.id == highlightedEpisodeId
                        val isDownloaded = episode.isDownloaded()
                        val isSelected = episode.id in selectedEpisodeIds
                        InlineEpisodeCard(
                            episode = episode,
                            isHighlighted = isHighlighted,
                            selectionMode = selectionMode,
                            isSelected = isSelected,
                            onClick = {
                                if (selectionMode) {
                                    if (!isDownloaded) {
                                        onToggleEpisodeSelection?.invoke(episode.id)
                                    }
                                } else {
                                    onEpisodeClick(episode)
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

val WATCHED_EPISODE_ACCENT_COLOR = Color(0xFF6EE4C5)

@Composable
fun WatchedEpisodePill(modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(99.dp),
        color = Color(0xDF101620),
        contentColor = Color.White,
        border = BorderStroke(1.dp, WATCHED_EPISODE_ACCENT_COLOR.copy(alpha = 0.5f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.CheckCircle,
                contentDescription = null,
                tint = WATCHED_EPISODE_ACCENT_COLOR,
                modifier = Modifier.size(13.dp),
            )
            Text(
                text = stringResource(CoreR.string.watched),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun InlineEpisodeCard(
    episode: SpatialFinEpisode,
    isHighlighted: Boolean,
    selectionMode: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit,
) {
    val shape = MaterialTheme.shapes.small
    val isDownloaded = episode.isDownloaded()
    val isPlayed = episode.played
    val borderColor =
        when {
            selectionMode && isSelected -> MaterialTheme.colorScheme.primary
            !selectionMode && isHighlighted -> MaterialTheme.colorScheme.primary
            else -> null
        }

    Column(
        modifier =
            Modifier.width(280.dp)
                .clip(shape)
                .clickable(
                    enabled = if (selectionMode) !isDownloaded else !isHighlighted,
                    onClick = onClick,
                ),
    ) {
        Box(
            modifier =
                Modifier.clip(shape)
                    .then(
                        if (borderColor != null) Modifier.border(2.dp, borderColor, shape)
                        else Modifier
                    ),
        ) {
            ItemPoster(item = episode, direction = Direction.HORIZONTAL)
            if (isPlayed) {
                Box(
                    modifier =
                        Modifier.matchParentSize()
                            .background(Color.Black.copy(alpha = 0.36f)),
                )
                if (episode.playbackPositionTicks == 0L) {
                    FloatingProgressBar(
                        progress = 1f,
                        modifier =
                            Modifier.align(Alignment.BottomCenter)
                                .padding(horizontal = 8.dp, vertical = 6.dp)
                                .fillMaxWidth(),
                        trackColor = Color.Transparent,
                        progressColor = WATCHED_EPISODE_ACCENT_COLOR.copy(alpha = 0.9f),
                    )
                }
            }
            Row(
                modifier = Modifier.align(Alignment.TopEnd).padding(MaterialTheme.spacings.small),
                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacings.small),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                when {
                    isDownloaded -> DownloadedBadge()
                    episode.isDownloading() -> DownloadingBadge()
                }
                if (isPlayed) WatchedEpisodePill()
            }
            if (selectionMode && !isDownloaded) {
                Surface(
                    modifier = Modifier.align(Alignment.TopStart).padding(6.dp),
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                ) {
                    Checkbox(
                        checked = isSelected,
                        onCheckedChange = null,
                    )
                }
            } else if (isHighlighted && !selectionMode) {
                Surface(
                    modifier = Modifier.align(Alignment.TopStart).padding(MaterialTheme.spacings.small),
                    shape = RoundedCornerShape(99.dp),
                    color = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(13.dp),
                        )
                        Text(
                            text = stringResource(CoreR.string.now_viewing),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(MaterialTheme.spacings.extraSmall))
        val dimWatchedText = isPlayed && !isHighlighted
        Text(
            text = "E${episode.indexNumber} · ${episode.name}",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color =
                if (dimWatchedText) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
                else MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        val minutes = (episode.runtimeTicks / 600_000_000L).toInt()
        val subtitle =
            buildList {
                add("S${episode.parentIndexNumber}E${episode.indexNumber}")
                if (minutes > 0) add("${minutes}m")
            }.joinToString(" · ")
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color =
                if (dimWatchedText) MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
                else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
        if (episode.overview.isNotBlank()) {
            Text(
                text = episode.overview,
                style = MaterialTheme.typography.bodySmall,
                color =
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(
                        alpha = if (dimWatchedText) 0.62f else 0.85f,
                    ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun EpisodeStripSkeletonCard() {
    val shape = MaterialTheme.shapes.small
    Column(modifier = Modifier.width(280.dp)) {
        Box(
            modifier =
                Modifier.fillMaxWidth()
                    .aspectRatio(1.77f)
                    .clip(shape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
        )
        Spacer(Modifier.height(8.dp))
        Box(
            modifier =
                Modifier.fillMaxWidth(0.75f)
                    .height(14.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
        )
        Spacer(Modifier.height(6.dp))
        Box(
            modifier =
                Modifier.fillMaxWidth(0.45f)
                    .height(12.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainer),
        )
    }
}
