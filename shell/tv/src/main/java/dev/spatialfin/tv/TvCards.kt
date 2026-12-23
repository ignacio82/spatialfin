package dev.spatialfin.tv

import android.net.Uri
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import dev.jdtech.jellyfin.core.R as CoreR
import dev.jdtech.jellyfin.core.presentation.components.FloatingProgressBar
import dev.jdtech.jellyfin.models.CollectionType
import dev.jdtech.jellyfin.models.SpatialFinChapter
import dev.jdtech.jellyfin.models.SpatialFinCollection
import dev.jdtech.jellyfin.models.SpatialFinEpisode
import dev.jdtech.jellyfin.models.SpatialFinItem
import dev.jdtech.jellyfin.models.SpatialFinMovie
import dev.jdtech.jellyfin.models.SpatialFinPhoto
import dev.jdtech.jellyfin.models.SpatialFinSeason
import dev.jdtech.jellyfin.models.SpatialFinShow
import dev.jdtech.jellyfin.plugins.contract.UniversalSpatialFinItem
import dev.jdtech.jellyfin.presentation.film.components.ImageSlotSize
import dev.jdtech.jellyfin.presentation.film.components.rememberSizedImageRequest

internal enum class TvCardShape {
    PORTRAIT,
    LANDSCAPE,
    SQUARE,
}

internal fun tvPrimaryArtworkUri(item: SpatialFinItem): Uri? =
    when (item) {
        is SpatialFinEpisode ->
            item.images.showPrimary
                ?: item.images.primary
                ?: item.images.showBackdrop
                ?: item.images.backdrop
        else ->
            item.images.primary
                ?: item.images.showPrimary
                ?: item.images.backdrop
                ?: item.images.showBackdrop
    }

internal fun tvBackdropArtworkUri(item: SpatialFinItem): Uri? =
    when (item) {
        is SpatialFinEpisode ->
            item.images.primary
                ?: item.images.showBackdrop
                ?: item.images.backdrop
                ?: item.images.showPrimary
        else ->
            item.images.backdrop
                ?: item.images.showBackdrop
                ?: item.images.primary
                ?: item.images.showPrimary
    }

internal fun tvPrimaryArtwork(item: SpatialFinItem): Any? = tvPrimaryArtworkUri(item)

internal fun tvBackdropArtwork(item: SpatialFinItem): Any? = tvBackdropArtworkUri(item)

internal fun tvLibraryArtworkUri(library: SpatialFinCollection): Uri? =
    library.images.backdrop ?: library.images.primary

internal fun tvLibraryTypeLabel(type: CollectionType): String =
    when (type) {
        CollectionType.Movies -> "Movies"
        CollectionType.TvShows -> "TV shows"
        CollectionType.BoxSets -> "Collections"
        CollectionType.HomeVideos -> "Home videos & photos"
        CollectionType.MusicVideos -> "Music videos"
        CollectionType.Trailers -> "Trailers"
        CollectionType.Photos -> "Photos"
        CollectionType.Music -> "Music"
        CollectionType.Playlists -> "Playlists"
        CollectionType.Books -> "Books"
        CollectionType.LiveTv -> "Live TV"
        CollectionType.Mixed,
        CollectionType.Folders,
        CollectionType.Unknown -> "Library"
    }

internal fun buildPlaybackFraction(item: SpatialFinItem): Float? {
    val runtime = item.runtimeTicks
    val position = item.playbackPositionTicks
    return if (runtime > 0 && position > 0) (position.toFloat() / runtime).coerceIn(0f, 1f) else null
}

internal fun tvItemLabel(item: SpatialFinItem): String =
    when (item) {
        is SpatialFinMovie -> "Movie"
        is SpatialFinEpisode -> "Episode"
        is SpatialFinSeason -> "Season"
        is SpatialFinShow -> "Series"
        is SpatialFinCollection -> "Library"
        is SpatialFinPhoto -> "Photo"
        is UniversalSpatialFinItem ->
            item.universalMediaItem.author?.takeIf { it.isNotBlank() } ?: ""
        else -> ""
    }

internal fun tvRuntimeLabel(ticks: Long): String? =
    ticks.takeIf { it > 0 }?.div(600_000_000L)?.takeIf { it > 0 }?.let { "$it min" }

internal fun tvRemainingLabel(positionTicks: Long, runtimeTicks: Long): String? {
    if (positionTicks <= 0L || runtimeTicks <= 0L || positionTicks >= runtimeTicks) return null
    val mins = ((runtimeTicks - positionTicks) / 600_000_000L).coerceAtLeast(1L)
    val h = mins / 60L
    val m = mins % 60L
    return if (h > 0L) "${h}h ${m}m left" else "${m}m left"
}

internal fun tvSeasonLabel(season: SpatialFinSeason): String =
    if (season.indexNumber > 0) "Season ${season.indexNumber}" else season.name.ifBlank { "Season" }

@Composable
internal fun TvActionTile(
    title: String,
    body: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    var isFocused by remember { mutableStateOf(false) }
    val tileShape = RoundedCornerShape(24.dp)
    Card(
        modifier = modifier.height(152.dp).onFocusChanged { isFocused = it.isFocused },
        onClick = onClick,
        colors =
            CardDefaults.colors(
                containerColor =
                    if (isFocused) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.88f)
                    else Color.White.copy(alpha = 0.05f),
            ),
        shape = CardDefaults.shape(tileShape),
        scale = tvCardScale(),
        border = tvCardBorder(tileShape),
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(20.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Icon(
                icon,
                contentDescription = null,
                tint =
                    if (isFocused) MaterialTheme.colorScheme.onPrimaryContainer
                    else MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(28.dp),
            )
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    body,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
internal fun TvLandscapeCard(
    item: SpatialFinItem,
    modifier: Modifier = Modifier,
    showProgress: Boolean = true,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    var isFocused by remember { mutableStateOf(false) }
    val cardShape = RoundedCornerShape(TV_RADIUS_CARD)
    val imageRequest =
        rememberSizedImageRequest(
            uri = tvBackdropArtworkUri(item),
            slot = ImageSlotSize.CARD_LANDSCAPE,
            isTv = true,
            isXr = false,
        )
    val fraction = remember(item) { if (showProgress) buildPlaybackFraction(item) else null }
    val remaining =
        remember(item.playbackPositionTicks, item.runtimeTicks) {
            tvRemainingLabel(item.playbackPositionTicks, item.runtimeTicks)
        }
    val unstartedEpisodeBadge =
        remember(item) {
            if (item is SpatialFinEpisode && item.playbackPositionTicks <= 0L) {
                "S${item.parentIndexNumber}E${item.indexNumber}"
            } else {
                null
            }
        }

    Card(
        modifier = modifier.onFocusChanged { isFocused = it.isFocused },
        onClick = onClick,
        onLongClick = onLongClick,
        colors = CardDefaults.colors(containerColor = Color(0x77131A24)),
        shape = CardDefaults.shape(cardShape),
        scale = tvCardScale(),
        border = tvCardBorder(cardShape),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Box(modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
                if (imageRequest != null) {
                    AsyncImage(
                        model = imageRequest,
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop,
                    )
                } else {
                    Box(
                        modifier =
                            Modifier.fillMaxSize()
                                .background(MaterialTheme.colorScheme.surfaceVariant),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            item.name.take(1).uppercase(),
                            style = MaterialTheme.typography.headlineMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
                if (item is SpatialFinEpisode) {
                    TvEpisodeStillOverlay(item, isFocused, showInlineDetails = false)
                }
                if (fraction != null) {
                    Column(
                        modifier =
                            Modifier.fillMaxWidth()
                                .align(Alignment.BottomCenter)
                                .background(
                                    Brush.verticalGradient(
                                        listOf(Color.Transparent, Color(0xCC06111B))
                                    )
                                )
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        remaining?.let {
                            Text(
                                text = it,
                                style = MaterialTheme.typography.labelSmall,
                                color = Color.White,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        FloatingProgressBar(
                            progress = fraction,
                            modifier = Modifier.fillMaxWidth(),
                            progressColor = MaterialTheme.colorScheme.primary,
                        )
                    }
                } else if (unstartedEpisodeBadge != null) {
                    Text(
                        text = unstartedEpisodeBadge,
                        modifier =
                            Modifier.align(Alignment.BottomStart)
                                .padding(10.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(Color(0xCC06111B))
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            val titleColor by
                animateColorAsState(
                    if (isFocused) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    androidx.compose.animation.core.tween(120),
                    label = "tvLandscapeTitle",
                )
            val titleText =
                if (item is SpatialFinEpisode && item.seriesName.isNotBlank()) {
                    "${item.seriesName} · ${item.name}"
                } else {
                    item.name
                }
            Text(
                text = titleText,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = titleColor,
                minLines = 2,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun TvMediaCard(
    item: SpatialFinItem,
    showProgress: Boolean = false,
    modifier: Modifier = Modifier,
    portrait: Boolean = false,
    shape: TvCardShape = if (portrait) TvCardShape.PORTRAIT else TvCardShape.LANDSCAPE,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    if (shape == TvCardShape.LANDSCAPE) {
        TvLandscapeCard(
            item = item,
            modifier = modifier,
            showProgress = showProgress,
            onLongClick = onLongClick,
            onClick = onClick,
        )
        return
    }
    var isFocused by remember { mutableStateOf(false) }
    val cardShape = RoundedCornerShape(TV_RADIUS_CARD)
    val aspect = if (shape == TvCardShape.SQUARE) 1f else 2f / 3f
    val slot =
        if (shape == TvCardShape.SQUARE) ImageSlotSize.CARD_SQUARE
        else ImageSlotSize.CARD_PORTRAIT
    val imageRequest =
        rememberSizedImageRequest(
            uri = tvPrimaryArtworkUri(item),
            slot = slot,
            isTv = true,
            isXr = false,
        )

    Card(
        modifier = modifier.onFocusChanged { isFocused = it.isFocused },
        onClick = onClick,
        onLongClick = onLongClick,
        colors = CardDefaults.colors(containerColor = Color(0x77131A24)),
        shape = CardDefaults.shape(cardShape),
        scale = tvCardScale(),
        border = tvCardBorder(cardShape),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Box(modifier = Modifier.fillMaxWidth().aspectRatio(aspect)) {
                if (imageRequest != null) {
                    AsyncImage(
                        model = imageRequest,
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop,
                    )
                } else {
                    Box(
                        modifier =
                            Modifier.fillMaxSize()
                                .background(MaterialTheme.colorScheme.surfaceVariant),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            item.name.take(1).uppercase(),
                            style = MaterialTheme.typography.headlineMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
                if (showProgress) {
                    buildPlaybackFraction(item)?.let { fraction ->
                        FloatingProgressBar(
                            progress = fraction,
                            modifier =
                                Modifier.fillMaxWidth()
                                    .padding(horizontal = 8.dp, vertical = 6.dp)
                                    .align(Alignment.BottomCenter),
                            progressColor = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
            val titleColor by
                animateColorAsState(
                    if (isFocused) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    androidx.compose.animation.core.tween(120),
                    label = "tvCardTitle",
                )
            Text(
                item.name,
                Modifier.padding(8.dp),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = titleColor,
                minLines = 2,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun TvLibraryCard(
    library: SpatialFinCollection,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val cardShape = RoundedCornerShape(TV_RADIUS_CARD)
    val imageRequest =
        rememberSizedImageRequest(
            uri = tvLibraryArtworkUri(library),
            slot = ImageSlotSize.CARD_LANDSCAPE,
            isTv = true,
            isXr = false,
        )
    Card(
        modifier = modifier.width(320.dp).height(188.dp),
        onClick = onClick,
        onLongClick = onLongClick,
        colors = CardDefaults.colors(containerColor = Color(0x77131A24)),
        shape = CardDefaults.shape(cardShape),
        scale = tvCardScale(),
        border = tvCardBorder(cardShape),
    ) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.BottomStart) {
            AsyncImage(
                model = imageRequest,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
                alpha = 0.72f,
            )
            Box(
                modifier =
                    Modifier.fillMaxSize()
                        .background(
                            Brush.verticalGradient(listOf(Color.Transparent, Color(0xDD08121B)))
                        )
            )
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    library.name,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                )
                Text(
                    tvLibraryTypeLabel(library.type),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color(0xFFD8E3EF),
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TvSimilarRow(items: List<SpatialFinItem>, onOpenItem: (SpatialFinItem) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            stringResource(CoreR.string.more_like_this),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
        )
        LazyRow(
            modifier = Modifier.focusRestorer(),
            contentPadding = PaddingValues(vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(18.dp),
            state = rememberLazyListState(),
            cacheWindow = rememberTvShelfCacheWindow(),
        ) {
            items(items, key = { it.id }) { item ->
                TvMediaCard(
                    item = item,
                    modifier = Modifier.width(158.dp),
                    shape = TvCardShape.PORTRAIT,
                ) {
                    onOpenItem(item)
                }
            }
        }
    }
}

@Composable
internal fun TvChaptersRow(
    chapters: List<SpatialFinChapter>,
    onChapterClick: (SpatialFinChapter) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Chapters", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            itemsIndexed(
                chapters,
                key = { index, chapter -> "$index-${chapter.startPosition}" },
            ) { _, chapter ->
                TvChapterCard(chapter) { onChapterClick(chapter) }
            }
        }
    }
}

@Composable
private fun TvChapterCard(chapter: SpatialFinChapter, onClick: () -> Unit) {
    var isFocused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(TV_RADIUS_CARD)
    val imageRequest =
        rememberSizedImageRequest(
            uri = chapter.imageUri,
            slot = ImageSlotSize.CARD_LANDSCAPE,
            isTv = true,
            isXr = false,
        )
    Column(
        Modifier.width(240.dp)
            .onFocusChanged { isFocused = it.isFocused }
            .tvFocus(isFocused, shape)
            .clickable(onClick = onClick),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            Modifier.fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(shape)
                .background(Color(0xFF161D28))
        ) {
            if (imageRequest != null) {
                AsyncImage(
                    model = imageRequest,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            }
            Text(
                tvFormatChapterTime(chapter.startPosition),
                Modifier.align(Alignment.BottomStart)
                    .padding(6.dp)
                    .background(Color.Black.copy(0.5f), RoundedCornerShape(4.dp))
                    .padding(4.dp),
                color = Color.White,
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}

@Composable
internal fun TvEpisodeCard(
    episode: SpatialFinEpisode,
    modifier: Modifier = Modifier,
    isCurrent: Boolean = false,
    onClick: () -> Unit,
) {
    var isFocused by remember { mutableStateOf(false) }
    val cardShape = RoundedCornerShape(TV_RADIUS_CARD)
    val isPlayed = episode.played
    val runtime = tvRuntimeLabel(episode.runtimeTicks)
    val fraction = buildPlaybackFraction(episode)
    val episodeNumber = tvEpisodeLabel(episode)
    val stillRequest =
        rememberSizedImageRequest(
            uri = tvBackdropArtworkUri(episode),
            slot = ImageSlotSize.CARD_LANDSCAPE,
            isTv = true,
            isXr = false,
        )
    Column(modifier) {
        Card(
            onClick = onClick,
            modifier =
                Modifier.fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .onFocusChanged { isFocused = it.isFocused },
            colors = CardDefaults.colors(containerColor = Color(0x77131A24)),
            shape = CardDefaults.shape(cardShape),
            scale = tvCardScale(),
            border = tvCardBorder(cardShape),
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                if (stillRequest != null) {
                    AsyncImage(
                        model = stillRequest,
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop,
                    )
                } else {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceVariant))
                }
                if (isPlayed) {
                    Box(
                        modifier =
                            Modifier.fillMaxSize()
                                .background(Color.Black.copy(alpha = if (isFocused) 0.14f else 0.42f)),
                    )
                }
                TvEpisodeStillOverlay(episode, isFocused, showInlineDetails = false)
                if (isPlayed) {
                    TvEpisodeWatchedCheckBadge(
                        modifier = Modifier.align(Alignment.TopEnd).padding(10.dp),
                    )
                }
                if (fraction != null) {
                    FloatingProgressBar(
                        progress = fraction,
                        modifier =
                            Modifier.fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 10.dp)
                                .align(Alignment.BottomCenter),
                        progressColor = MaterialTheme.colorScheme.primary,
                    )
                } else if (isPlayed) {
                    FloatingProgressBar(
                        progress = 1f,
                        modifier =
                            Modifier.fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 10.dp)
                                .align(Alignment.BottomCenter),
                        trackColor = Color.Transparent,
                        progressColor = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.85f),
                    )
                }
            }
        }
        val dimWatchedText = isPlayed && !isCurrent && !isFocused
        val titleColor by
            animateColorAsState(
                when {
                    isFocused -> MaterialTheme.colorScheme.onSurface
                    dimWatchedText -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
                androidx.compose.animation.core.tween(120),
                label = "tvEpisodeTitle",
            )
        Row(
            modifier = Modifier.padding(top = 10.dp).fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = episode.name.ifBlank { episodeNumber },
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = titleColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (isCurrent) TvNowViewingPill() else TvEpisodeWatchStatusPill(played = isPlayed)
        }
        Row(
            modifier = Modifier.padding(top = 4.dp).fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val metaColor =
                if (dimWatchedText) MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.68f)
                else MaterialTheme.colorScheme.onSurfaceVariant
            Text(
                text = episodeNumber,
                style = MaterialTheme.typography.bodySmall,
                color = metaColor,
                maxLines = 1,
            )
            runtime?.let {
                Text(
                    "•",
                    style = MaterialTheme.typography.bodySmall,
                    color = metaColor.copy(alpha = 0.8f),
                )
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = metaColor,
                )
            }
        }
        if (episode.overview.isNotBlank()) {
            Text(
                text = episode.overview,
                style = MaterialTheme.typography.bodySmall,
                color =
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(
                        alpha = if (dimWatchedText) 0.58f else 0.8f,
                    ),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 3.dp),
            )
        }
    }
}

@Composable
private fun TvEpisodeWatchedCheckBadge(modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(999.dp)
    Box(
        modifier =
            modifier
                .size(28.dp)
                .clip(shape)
                .background(MaterialTheme.colorScheme.tertiary)
                .border(1.5.dp, Color(0xCC06111B), shape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Icons.Rounded.CheckCircle,
            contentDescription = stringResource(CoreR.string.watched),
            tint = MaterialTheme.colorScheme.onTertiary,
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
private fun TvNowViewingPill() {
    Text(
        text = stringResource(CoreR.string.now_viewing),
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onPrimary,
        maxLines = 1,
        modifier =
            Modifier.clip(RoundedCornerShape(999.dp))
                .background(MaterialTheme.colorScheme.primary)
                .padding(horizontal = 8.dp, vertical = 4.dp),
    )
}

@Composable
private fun TvEpisodeWatchStatusPill(played: Boolean, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(999.dp)
    val containerColor =
        if (played) MaterialTheme.colorScheme.tertiaryContainer else Color(0xCC0D1824)
    val contentColor =
        if (played) MaterialTheme.colorScheme.onTertiaryContainer else Color(0xFFD7DEE8)
    val iconTint =
        if (played) MaterialTheme.colorScheme.tertiary else Color(0xFFD7DEE8)
    val borderColor =
        if (played) MaterialTheme.colorScheme.tertiary.copy(alpha = 0.5f)
        else Color.White.copy(alpha = 0.18f)
    Row(
        modifier =
            modifier
                .clip(shape)
                .background(containerColor)
                .border(1.dp, borderColor, shape)
                .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            imageVector =
                if (played) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier.size(13.dp),
        )
        Text(
            text = stringResource(if (played) CoreR.string.watched else CoreR.string.unwatched),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = contentColor,
            maxLines = 1,
        )
    }
}

@Composable
internal fun BoxScope.TvEpisodeStillOverlay(
    episode: SpatialFinEpisode,
    isFocused: Boolean,
    showInlineDetails: Boolean = false,
) {
    val episodeNumber = tvEpisodeLabel(episode)
    Box(
        modifier =
            Modifier.fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        listOf(Color(0x59000000), Color.Transparent, Color(0x8C000000)),
                    )
                )
    )
    if (episode.indexNumber > 0) {
        Text(
            text = "EP ${episode.indexNumber}",
            modifier = Modifier.align(Alignment.TopStart).padding(horizontal = 10.dp, vertical = 8.dp),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = Color.White,
        )
    }
    if (showInlineDetails) {
        Column(
            modifier =
                Modifier.align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            listOf(Color.Transparent, Color(0xE60D1824)),
                        )
                    )
                    .padding(start = 12.dp, end = 12.dp, top = 30.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = episode.name.ifBlank { episodeNumber },
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = episodeNumber,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = Color.White.copy(alpha = 0.82f),
                    maxLines = 1,
                    modifier = Modifier.weight(1f),
                )
                TvEpisodeWatchStatusPill(played = episode.played)
            }
        }
    }
    if (isFocused) {
        Box(
            modifier =
                Modifier.align(Alignment.Center)
                    .size(52.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(Color(0xE00D1824))
                    .border(1.dp, Color.White.copy(alpha = 0.18f), RoundedCornerShape(999.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Rounded.PlayArrow,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(26.dp),
            )
        }
    }
}
