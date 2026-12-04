package dev.jdtech.jellyfin.presentation.film.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.jdtech.jellyfin.film.presentation.home.HomeAction
import dev.jdtech.jellyfin.models.HomeSection
import dev.jdtech.jellyfin.models.LocalVideoItem
import dev.jdtech.jellyfin.models.NetworkVideoItem
import dev.jdtech.jellyfin.models.SpatialFinAudioBook
import dev.jdtech.jellyfin.models.SpatialFinAudioTrack
import dev.jdtech.jellyfin.models.SpatialFinBoxSet
import dev.jdtech.jellyfin.models.SpatialFinCollection
import dev.jdtech.jellyfin.models.SpatialFinEpisode
import dev.jdtech.jellyfin.models.SpatialFinItem
import dev.jdtech.jellyfin.models.SpatialFinMovie
import dev.jdtech.jellyfin.models.SpatialFinMusicAlbum
import dev.jdtech.jellyfin.models.SpatialFinMusicArtist
import dev.jdtech.jellyfin.models.SpatialFinPlaylist
import dev.jdtech.jellyfin.models.SpatialFinShow
import dev.jdtech.jellyfin.presentation.components.HomeRowArrangeSlot
import dev.jdtech.jellyfin.presentation.components.HomeRowArrangeState
import dev.jdtech.jellyfin.presentation.components.homeRowArrangeHandle
import dev.jdtech.jellyfin.settings.domain.HomeRowIds
import dev.spatialfin.presentation.theme.spacings

internal fun resolveSectionDirection(section: HomeSection): Direction {
    val rowId = section.rowId
    return when {
        rowId == HomeRowIds.UP_NEXT -> Direction.HORIZONTAL
        rowId != null && rowId.startsWith(HomeRowIds.MUSIC_ASSISTANT_PREFIX) -> Direction.SQUARE
        rowId != null && rowId.startsWith(HomeRowIds.NETWORK_SHARE_PREFIX) -> Direction.HORIZONTAL
        rowId != null && rowId.startsWith(HomeRowIds.PLUGIN_PREFIX) -> Direction.HORIZONTAL
        rowId == HomeRowIds.offline("movies") || rowId == HomeRowIds.offline("shows") ->
            Direction.VERTICAL
        else -> resolveItemsDirection(section.items)
    }
}

private fun resolveItemsDirection(items: List<SpatialFinItem>): Direction {
    val first = items.firstOrNull() ?: return Direction.HORIZONTAL
    return when (first) {
        is SpatialFinEpisode,
        is NetworkVideoItem,
        is LocalVideoItem -> Direction.HORIZONTAL
        is SpatialFinAudioTrack,
        is SpatialFinMusicAlbum,
        is SpatialFinMusicArtist,
        is SpatialFinPlaylist,
        is SpatialFinAudioBook -> Direction.SQUARE
        is SpatialFinMovie,
        is SpatialFinShow,
        is SpatialFinBoxSet,
        is SpatialFinCollection -> Direction.VERTICAL
        else -> Direction.HORIZONTAL
    }
}

@Composable
fun HomeSection(
    section: HomeSection,
    displayRatings: Boolean = true,
    itemsPadding: PaddingValues,
    onAction: (HomeAction) -> Unit,
    modifier: Modifier = Modifier,
    direction: Direction = resolveSectionDirection(section),
    onSeeAll: (() -> Unit)? = null,
    onItemLongClick: ((SpatialFinItem) -> Unit)? = null,
    arrangeState: HomeRowArrangeState? = null,
) {
    val sectionItems = section.items
    Column(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 42.dp).padding(itemsPadding),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Shelf title — design's accent tick + title + muted count.
            Row(
                modifier =
                    Modifier.weight(1f, fill = false)
                        .clip(RoundedCornerShape(8.dp))
                        .homeRowArrangeHandle(enabled = arrangeState != null) {
                            arrangeState?.onStartArranging?.invoke()
                        },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Box(
                    modifier =
                        Modifier.width(3.dp)
                            .height(16.dp)
                            .clip(RoundedCornerShape(99.dp))
                            .background(MaterialTheme.colorScheme.primary),
                )
                Text(
                    text = section.name.asString(),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = sectionItems.size.toString(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                )
            }
            if (arrangeState?.isArranging == true) {
                HomeRowArrangeSlot(arrangeState)
            } else if (onSeeAll != null) {
                TextButton(onClick = onSeeAll) {
                    Text("See All")
                }
            }
        }
        Spacer(modifier = Modifier.height(MaterialTheme.spacings.extraSmall))
        LazyRow(
            contentPadding = itemsPadding,
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacings.default),
        ) {
            items(sectionItems, key = { it.id }) { item ->
                ItemCard(
                    item = item,
                    direction = direction,
                    displayRatings = displayRatings,
                    onClick = { onAction(HomeAction.OnItemClick(item)) },
                    onLongClick = onItemLongClick,
                )
            }
        }
    }
}
