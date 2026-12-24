package dev.spatialfin.beam

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.ClosedCaption
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import dev.jdtech.jellyfin.core.R as CoreR
import dev.jdtech.jellyfin.core.presentation.components.FloatingProgressBar
import dev.jdtech.jellyfin.film.domain.DetailHeroMetadata
import dev.jdtech.jellyfin.film.domain.HeroFactKind
import dev.jdtech.jellyfin.models.CollectionType
import dev.jdtech.jellyfin.models.SpatialFinCollection
import dev.jdtech.jellyfin.models.SpatialFinEpisode
import dev.jdtech.jellyfin.models.SpatialFinItem
import dev.jdtech.jellyfin.models.SpatialFinItemPerson
import dev.jdtech.jellyfin.models.SpatialFinSeason
import dev.jdtech.jellyfin.models.isDownloaded
import dev.jdtech.jellyfin.player.beam.BeamWidth
import dev.jdtech.jellyfin.player.beam.LocalBeamWidth
import dev.jdtech.jellyfin.player.beam.isCompact
import dev.jdtech.jellyfin.player.beam.isExpanded
import dev.jdtech.jellyfin.presentation.components.HomeRowArrangeControls
import dev.jdtech.jellyfin.presentation.components.homeRowArrangeHandle
import dev.jdtech.jellyfin.presentation.film.components.ImageSlotSize
import dev.jdtech.jellyfin.presentation.film.components.MediaLogoOrTitle
import dev.jdtech.jellyfin.presentation.film.components.rememberSizedImageRequest
import java.util.UUID

internal enum class BeamCardShape {
    PORTRAIT,
    LANDSCAPE,
    SQUARE,
}

internal fun beamPrimaryArtwork(item: SpatialFinItem): android.net.Uri? =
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

internal fun beamBackdropArtwork(item: SpatialFinItem): android.net.Uri? =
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

internal fun beamSeasonLabel(season: SpatialFinSeason): String =
    if (season.indexNumber > 0) {
        "Season ${season.indexNumber}"
    } else {
        season.name.ifBlank { "Season" }
    }

/**
 * One arrangeable home row: a stable [id] for the saved layout, the title the
 * user long-presses, its optional trailing action, and the row body itself.
 */
internal data class BeamHomeRow(
    val id: String,
    val title: String,
    val actionLabel: String? = null,
    val onAction: (() -> Unit)? = null,
    val content: @Composable () -> Unit,
)

@Composable
internal fun BeamLibraryChipRow(
    libraries: List<SpatialFinCollection>,
    onOpenLibrary: (UUID, String, CollectionType) -> Unit,
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
) {
    LazyRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = contentPadding,
    ) {
        items(libraries, key = { it.id }) { library ->
            Card(
                onClick = { onOpenLibrary(library.id, library.name, library.type) },
                shape = RoundedCornerShape(14.dp),
                colors =
                    CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    ),
            ) {
                Text(
                    text = library.name,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                )
            }
        }
    }
}

@Composable
internal fun BeamHomeSectionHeader(
    title: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    arranging: Boolean = false,
    canMoveUp: Boolean = false,
    canMoveDown: Boolean = false,
    onStartArranging: (() -> Unit)? = null,
    onMoveUp: () -> Unit = {},
    onMoveDown: () -> Unit = {},
    onHide: () -> Unit = {},
    onDoneArranging: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth().padding(top = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier =
                Modifier.weight(1f, fill = false)
                    .clip(RoundedCornerShape(8.dp))
                    .homeRowArrangeHandle(enabled = onStartArranging != null) {
                        onStartArranging?.invoke()
                    }
                    .padding(vertical = 4.dp, horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier =
                    Modifier.width(4.dp)
                        .height(20.dp)
                        .background(
                            color = MaterialTheme.colorScheme.primary,
                            shape = RoundedCornerShape(2.dp),
                        )
            )
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (arranging) {
            HomeRowArrangeControls(
                canMoveUp = canMoveUp,
                canMoveDown = canMoveDown,
                isHidden = false,
                onMoveUp = onMoveUp,
                onMoveDown = onMoveDown,
                onToggleVisibility = onHide,
                onDone = onDoneArranging,
            )
        } else if (actionLabel != null && onAction != null) {
            TextButton(onClick = onAction) {
                Text(actionLabel)
            }
        }
    }
}

@Composable
internal fun BeamLandscapeCarousel(
    items: List<SpatialFinItem>,
    onItemClick: (SpatialFinItem) -> Unit,
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
) {
    LazyRow(
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        contentPadding = contentPadding,
    ) {
        items(items, key = { it.id }) { item ->
            BeamLandscapeCard(
                item = item,
                onClick = { onItemClick(item) },
            )
        }
    }
}

@Composable
internal fun BeamLandscapeCard(
    item: SpatialFinItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isCompact = LocalBeamWidth.current.isCompact
    val cardWidth = if (isCompact) 248.dp else 288.dp
    val imageUri = beamBackdropArtwork(item)
    val imageRequest =
        rememberSizedImageRequest(
            uri = imageUri,
            slot = ImageSlotSize.CARD_LANDSCAPE,
            isTv = false,
            isXr = false,
        )
    val progress = remember(item) { buildPlaybackFraction(item) }
    val remainingLabel =
        remember(item.playbackPositionTicks, item.runtimeTicks) {
            formatBeamRemainingTime(item.playbackPositionTicks, item.runtimeTicks)
        }
    val episodeBadge =
        remember(item) {
            if (item is SpatialFinEpisode && item.playbackPositionTicks <= 0L) {
                "S${item.parentIndexNumber}E${item.indexNumber}"
            } else {
                null
            }
        }

    Card(
        onClick = onClick,
        modifier = modifier.width(cardWidth),
        shape = RoundedCornerShape(16.dp),
        colors =
            CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            ),
        elevation =
            CardDefaults.cardElevation(
                defaultElevation = 2.dp,
                hoveredElevation = 8.dp,
                focusedElevation = 8.dp,
                pressedElevation = 4.dp,
            ),
    ) {
        Column {
            Box(modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
                if (imageRequest != null) {
                    AsyncImage(
                        model = imageRequest,
                        contentDescription = item.name,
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
                            text = item.name.take(1).uppercase(),
                            style = MaterialTheme.typography.headlineMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
                if (progress != null || episodeBadge != null) {
                    Box(
                        modifier =
                            Modifier.fillMaxWidth()
                                .height(56.dp)
                                .align(Alignment.BottomCenter)
                                .background(
                                    Brush.verticalGradient(
                                        colors = listOf(Color.Transparent, Color(0xCC060A10)),
                                    )
                                ),
                    )
                }
                if (progress != null) {
                    Column(
                        modifier =
                            Modifier.fillMaxWidth()
                                .align(Alignment.BottomStart)
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        remainingLabel?.let { label ->
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelSmall,
                                color = Color.White,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        FloatingProgressBar(
                            progress = progress,
                            modifier = Modifier.fillMaxWidth(),
                            progressColor = MaterialTheme.colorScheme.primary,
                        )
                    }
                } else if (episodeBadge != null) {
                    Surface(
                        modifier = Modifier.align(Alignment.BottomStart).padding(10.dp),
                        shape = RoundedCornerShape(6.dp),
                        color = Color(0xCC0A0F18),
                    ) {
                        Text(
                            text = episodeBadge,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                val primaryLabel =
                    if (item is SpatialFinEpisode && item.seriesName.isNotBlank()) {
                        item.seriesName
                    } else {
                        item.name
                    }
                val secondaryLabel =
                    remember(item) {
                        if (item is SpatialFinEpisode) {
                            "S${item.parentIndexNumber}E${item.indexNumber} · ${item.name}"
                        } else {
                            buildServerItemSubtitle(item).ifBlank { " " }
                        }
                    }
                Text(
                    text = primaryLabel,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = secondaryLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private fun formatBeamRemainingTime(positionTicks: Long, runtimeTicks: Long): String? {
    if (positionTicks <= 0L || runtimeTicks <= 0L || positionTicks >= runtimeTicks) return null
    val remainingMinutes = ((runtimeTicks - positionTicks) / 600_000_000L).coerceAtLeast(1L)
    val hours = remainingMinutes / 60L
    val mins = remainingMinutes % 60L
    return if (hours > 0L) "${hours}h ${mins}m left" else "${mins}m left"
}

@Composable
internal fun BeamPosterCarousel(
    items: List<SpatialFinItem>,
    onItemClick: (SpatialFinItem) -> Unit,
    showProgress: Boolean = false,
    shape: BeamCardShape = BeamCardShape.PORTRAIT,
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
) {
    if (shape == BeamCardShape.LANDSCAPE) {
        BeamLandscapeCarousel(
            items = items,
            onItemClick = onItemClick,
            contentPadding = contentPadding,
        )
        return
    }
    LazyRow(
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        contentPadding = contentPadding,
    ) {
        items(items, key = { it.id }) { item ->
            BeamPosterCard(
                item = item,
                onClick = { onItemClick(item) },
                showProgress = showProgress,
                shape = shape,
            )
        }
    }
}

@Composable
internal fun BeamPosterCard(
    item: SpatialFinItem,
    onClick: () -> Unit,
    showProgress: Boolean = false,
    shape: BeamCardShape = BeamCardShape.PORTRAIT,
    modifier: Modifier = Modifier,
) {
    val isSquare = shape == BeamCardShape.SQUARE
    val isLandscape = shape == BeamCardShape.LANDSCAPE
    val imageUri = if (isLandscape) beamBackdropArtwork(item) else beamPrimaryArtwork(item)
    val slot =
        when (shape) {
            BeamCardShape.SQUARE -> ImageSlotSize.CARD_SQUARE
            BeamCardShape.LANDSCAPE -> ImageSlotSize.CARD_LANDSCAPE
            BeamCardShape.PORTRAIT -> ImageSlotSize.CARD_PORTRAIT
        }
    val imageRequest =
        rememberSizedImageRequest(
            uri = imageUri,
            slot = slot,
            isTv = false,
            isXr = false,
        )
    val defaultWidth =
        when {
            isLandscape -> 240.dp
            isSquare -> 144.dp
            showProgress -> 150.dp
            else -> 132.dp
        }
    val aspect =
        when (shape) {
            BeamCardShape.SQUARE -> 1f
            BeamCardShape.LANDSCAPE -> 16f / 9f
            BeamCardShape.PORTRAIT -> 2f / 3f
        }

    Card(
        onClick = onClick,
        modifier = modifier.then(if (modifier == Modifier) Modifier.width(defaultWidth) else Modifier),
        shape = RoundedCornerShape(16.dp),
        colors =
            CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            ),
        elevation =
            CardDefaults.cardElevation(
                defaultElevation = 2.dp,
                hoveredElevation = 8.dp,
                focusedElevation = 8.dp,
                pressedElevation = 4.dp,
            ),
    ) {
        Column {
            Box(modifier = Modifier.fillMaxWidth().aspectRatio(aspect)) {
                if (imageRequest != null) {
                    AsyncImage(
                        model = imageRequest,
                        contentDescription = item.name,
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
                            text = item.name.take(1).uppercase(),
                            style = MaterialTheme.typography.headlineMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
                if (showProgress) {
                    buildPlaybackFraction(item)?.let { progress ->
                        FloatingProgressBar(
                            progress = progress,
                            modifier =
                                Modifier.fillMaxWidth()
                                    .padding(horizontal = 8.dp, vertical = 6.dp)
                                    .align(Alignment.BottomCenter),
                            progressColor = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = item.name,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    minLines = 2,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val subtitle = remember(item) { buildServerItemSubtitle(item).ifBlank { " " } }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
internal fun BeamHomeEdgeToEdgeHero(
    item: SpatialFinItem,
    serverName: String,
    userName: String?,
    onOpenServer: () -> Unit,
    onOpenUser: () -> Unit,
    actions: @Composable RowScope.() -> Unit,
) {
    val isCompact = LocalBeamWidth.current.isCompact
    val heroHeight = if (isCompact) 400.dp else 440.dp
    val backdropRequest =
        rememberSizedImageRequest(
            uri = beamBackdropArtwork(item),
            slot = ImageSlotSize.HERO_BACKDROP,
            isTv = false,
            isXr = false,
        )
    val logoUri =
        if (item is SpatialFinEpisode) item.images.showLogo ?: item.images.logo
        else item.images.logo ?: item.images.showLogo

    Box(modifier = Modifier.fillMaxWidth().height(heroHeight)) {
        AsyncImage(
            model = backdropRequest,
            contentDescription = item.name,
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Crop,
        )
        Box(
            modifier =
                Modifier.fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0.0f to Color(0x8006090E),
                            0.35f to Color(0x2206090E),
                            0.72f to Color(0xCC0A0D12),
                            1.0f to Color(0xFF0A0D12),
                        )
                    )
        )
        // Top-right Home overlay: Cast + Server + User avatar, placed right-aligned so it
        // clears the top-center BeamVoiceFeedbackOverlay pill.
        BeamHomeTopRightOverlay(
            serverName = serverName,
            userName = userName,
            onOpenServer = onOpenServer,
            onOpenUser = onOpenUser,
            modifier =
                Modifier.align(Alignment.TopEnd)
                    .windowInsetsPadding(
                        WindowInsets.statusBars
                            .union(WindowInsets.displayCutout)
                            .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
                    )
                    .padding(top = 10.dp, end = 14.dp),
        )
        Column(
            modifier =
                Modifier.align(Alignment.BottomStart)
                    .padding(horizontal = 20.dp, vertical = 18.dp)
                    .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            MediaLogoOrTitle(
                logoUri = logoUri,
                title = item.name,
                maxHeight = 68.dp,
                maxWidth = 300.dp,
                textStyle =
                    MaterialTheme.typography.headlineLarge.copy(
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                    ),
                isTv = false,
                isXr = false,
            )
            val heroSubtitle = remember(item) { buildServerItemSubtitle(item) }
            if (heroSubtitle.isNotBlank()) {
                Text(
                    text = heroSubtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White.copy(alpha = 0.78f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                actions()
            }
        }
    }
}

@Composable
internal fun BeamHomeTopRightOverlay(
    serverName: String,
    userName: String?,
    onOpenServer: () -> Unit,
    onOpenUser: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val fcastSession = dev.spatialfin.fcast.session.LocalFCastSession.current
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (fcastSession != null) {
            val pickedTarget by fcastSession.pickedTarget.collectAsStateWithLifecycle()
            Surface(
                onClick = { fcastSession.showPicker() },
                shape = CircleShape,
                color =
                    if (pickedTarget != null) {
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.92f)
                    } else {
                        Color(0x990D121B)
                    },
            ) {
                Box(modifier = Modifier.size(38.dp), contentAlignment = Alignment.Center) {
                    Icon(
                        painter = painterResource(CoreR.drawable.ic_cast),
                        contentDescription = "Cast",
                        tint =
                            if (pickedTarget != null) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                Color.White
                            },
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
        Surface(
            onClick = onOpenServer,
            shape = CircleShape,
            color = Color(0x990D121B),
        ) {
            Box(modifier = Modifier.size(38.dp), contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Rounded.Storage,
                    contentDescription = serverName,
                    tint = Color.White,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        Surface(
            onClick = onOpenUser,
            shape = CircleShape,
            color = Color(0x990D121B),
        ) {
            Box(modifier = Modifier.size(38.dp), contentAlignment = Alignment.Center) {
                if (!userName.isNullOrBlank()) {
                    Text(
                        text = userName.take(1).uppercase(),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                    )
                } else {
                    Icon(
                        imageVector = Icons.Rounded.Person,
                        contentDescription = "Switch user",
                        tint = Color.White,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}

@Composable
internal fun BeamTwoPaneDetailLayout(
    contentPadding: PaddingValues,
    scrollResetKey: Any? = null,
    heroPane: @Composable () -> Unit,
    bodyContent: LazyListScope.() -> Unit,
) {
    val width = LocalBeamWidth.current
    val listState = rememberLazyListState()
    LaunchedEffect(scrollResetKey) {
        if (scrollResetKey != null) {
            listState.scrollToItem(0)
        }
    }
    if (width.isExpanded) {
        Row(
            modifier =
                Modifier.fillMaxSize()
                    .windowInsetsPadding(
                        WindowInsets.statusBars
                            .union(WindowInsets.displayCutout)
                            .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
                    )
                    .padding(start = 24.dp, end = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            Column(
                modifier =
                    Modifier.width(360.dp)
                        .fillMaxHeight()
                        .verticalScroll(rememberScrollState())
                        .padding(
                            top = 12.dp,
                            bottom = contentPadding.calculateBottomPadding() + 24.dp,
                        ),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                heroPane()
            }
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxHeight(),
                contentPadding =
                    PaddingValues(
                        top = 12.dp,
                        bottom = contentPadding.calculateBottomPadding() + 24.dp,
                    ),
                verticalArrangement = Arrangement.spacedBy(18.dp),
                content = bodyContent,
            )
        }
    } else {
        val horizontalPadding = if (width.isCompact) 16.dp else 28.dp
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding =
                PaddingValues(
                    top = 0.dp,
                    bottom = contentPadding.calculateBottomPadding() + 28.dp,
                ),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            item(key = "hero") {
                heroPane()
            }
            bodyContent()
        }
    }
}

@Composable
internal fun BeamDetailHeroCard(
    item: SpatialFinItem,
    eyebrow: String,
    supportingLine: String?,
    hero: DetailHeroMetadata,
    onBack: (() -> Unit)? = null,
    onAudioChipClick: (() -> Unit)? = null,
    onSubtitleChipClick: (() -> Unit)? = null,
    stacked: Boolean = LocalBeamWidth.current != BeamWidth.Medium,
    actions: @Composable ColumnScope.() -> Unit,
) {
    val backdropUri = beamBackdropArtwork(item)
    val backdropRequest =
        rememberSizedImageRequest(
            uri = backdropUri,
            slot = ImageSlotSize.HERO_BACKDROP,
            isTv = false,
            isXr = false,
        )
    val isExpanded = LocalBeamWidth.current.isExpanded
    Box(
        modifier =
            Modifier.fillMaxWidth()
                .then(if (isExpanded) Modifier.clip(RoundedCornerShape(20.dp)) else Modifier),
    ) {
        AsyncImage(
            model = backdropRequest,
            contentDescription = null,
            modifier = Modifier.matchParentSize(),
            contentScale = ContentScale.Crop,
        )
        Box(
            modifier =
                Modifier.matchParentSize()
                    .background(
                        Brush.verticalGradient(
                            colors =
                                listOf(
                                    Color(0x99080B10),
                                    Color(0xD90A0D12),
                                    Color(0xFF0A0D12),
                                ),
                        )
                    )
        )

        val info: @Composable ColumnScope.() -> Unit = {
            BeamBadge(text = eyebrow)
            val logoUri =
                if (item is SpatialFinEpisode) item.images.showLogo ?: item.images.logo
                else item.images.logo ?: item.images.showLogo
            MediaLogoOrTitle(
                logoUri = logoUri,
                title = item.name,
                maxHeight = if (stacked) 72.dp else 88.dp,
                maxWidth = 340.dp,
                textStyle =
                    (if (stacked) MaterialTheme.typography.headlineSmall
                        else MaterialTheme.typography.headlineLarge)
                        .copy(fontWeight = FontWeight.Bold, color = Color.White),
                isTv = false,
                isXr = false,
            )
            supportingLine?.takeIf { it.isNotBlank() }?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.titleMedium,
                    color = Color(0xFFE6EBF2),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (hero.facts.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    hero.facts.forEach { fact ->
                        BeamDetailPill(text = fact.label, icon = beamHeroFactIcon(fact.kind))
                    }
                }
            }
            if (hero.genres.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    hero.genres.forEach { genre -> BeamDetailPill(text = genre) }
                }
            }
            if (hero.video != null || hero.audio != null || hero.subtitle != null) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    hero.video?.let { label ->
                        BeamDetailPill(
                            text = label,
                            icon = Icons.Rounded.Movie,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                    hero.audio?.let { label ->
                        BeamDetailPill(
                            text = label,
                            icon = Icons.AutoMirrored.Rounded.VolumeUp,
                            tint = MaterialTheme.colorScheme.primary,
                            onClick = onAudioChipClick,
                        )
                    }
                    hero.subtitle?.let { label ->
                        BeamDetailPill(
                            text = label,
                            icon = Icons.Rounded.ClosedCaption,
                            tint = MaterialTheme.colorScheme.primary,
                            onClick = onSubtitleChipClick,
                        )
                    }
                }
            }
            actions()
        }

        val statusTopModifier =
            if (isExpanded) {
                Modifier
            } else {
                Modifier.windowInsetsPadding(
                    WindowInsets.statusBars
                        .union(WindowInsets.displayCutout)
                        .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
                )
            }

        if (stacked) {
            Column(
                modifier =
                    Modifier.fillMaxWidth()
                        .then(statusTopModifier)
                        .padding(horizontal = 18.dp)
                        .padding(top = 56.dp, bottom = 18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                BeamPosterArtwork(
                    item = item,
                    modifier = Modifier.width(150.dp).aspectRatio(0.67f),
                )
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    info()
                }
            }
        } else {
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .then(statusTopModifier)
                        .padding(horizontal = 26.dp)
                        .padding(top = 56.dp, bottom = 26.dp),
                horizontalArrangement = Arrangement.spacedBy(22.dp),
                verticalAlignment = Alignment.Top,
            ) {
                BeamPosterArtwork(
                    item = item,
                    modifier = Modifier.width(180.dp).aspectRatio(0.67f),
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    info()
                }
            }
        }

        if (onBack != null) {
            IconButton(
                onClick = onBack,
                modifier =
                    Modifier.then(statusTopModifier)
                        .padding(12.dp)
                        .align(Alignment.TopStart),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "Back",
                    tint = Color.White,
                )
            }
        }
    }
}

internal fun beamHeroFactIcon(kind: HeroFactKind): ImageVector? =
    when (kind) {
        HeroFactKind.CERTIFICATION -> null
        HeroFactKind.YEAR -> Icons.Rounded.CalendarMonth
        HeroFactKind.RUNTIME -> Icons.Rounded.Schedule
        HeroFactKind.RATING -> Icons.Rounded.Star
        HeroFactKind.EPISODE -> null
        HeroFactKind.UNPLAYED -> Icons.Rounded.Visibility
    }

@Composable
internal fun BeamCastAndCrew(
    actors: List<SpatialFinItemPerson>,
    onOpenPerson: (UUID) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        BeamDetailSectionLabel(stringResource(CoreR.string.cast_amp_crew))
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            items(actors, key = { "${it.id}_${it.role}_${it.type}" }) { person ->
                Column(
                    modifier = Modifier.width(72.dp).clickable { onOpenPerson(person.id) },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val colors = listOf(Color(0xFF3C4758), Color(0xFF543F5E), Color(0xFF1F4876))
                    val color = colors[Math.floorMod(person.name.hashCode(), colors.size)]
                    if (person.image.uri != null) {
                        AsyncImage(
                            model =
                                rememberSizedImageRequest(
                                    uri = person.image.uri,
                                    slot = ImageSlotSize.CARD_SQUARE,
                                    isTv = false,
                                    isXr = false,
                                ),
                            contentDescription = person.name,
                            modifier = Modifier.size(56.dp).clip(CircleShape).background(color),
                            contentScale = ContentScale.Crop,
                        )
                    } else {
                        Box(
                            modifier = Modifier.size(56.dp).clip(CircleShape).background(color),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = person.name.take(1).uppercase(),
                                color = Color.White,
                                fontWeight = FontWeight.SemiBold,
                                style = MaterialTheme.typography.titleMedium,
                            )
                        }
                    }
                    Text(
                        text = person.name,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
internal fun BeamDetailPill(
    text: String,
    icon: ImageVector? = null,
    tint: Color = Color.White,
    onClick: (() -> Unit)? = null,
) {
    Surface(
        onClick = onClick ?: {},
        enabled = onClick != null,
        shape = RoundedCornerShape(999.dp),
        color = Color.Black.copy(alpha = 0.25f),
        border = if (onClick != null) BorderStroke(1.dp, tint.copy(alpha = 0.35f)) else null,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp),
                    tint = tint,
                )
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (onClick != null) FontWeight.SemiBold else FontWeight.Normal,
                color = if (icon != null) tint else Color.White,
            )
        }
    }
}

@Composable
internal fun BeamSeasonStrip(
    seasons: List<SpatialFinSeason>,
    onOpenSeason: (UUID) -> Unit,
) {
    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        items(seasons, key = { it.id }) { season ->
            BeamSeasonCard(
                season = season,
                onClick = { onOpenSeason(season.id) },
            )
        }
    }
}

@Composable
internal fun BeamSeasonCard(
    season: SpatialFinSeason,
    onClick: () -> Unit,
) {
    Card(
        onClick = onClick,
        modifier = Modifier.width(220.dp),
        shape = RoundedCornerShape(18.dp),
        colors =
            CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.6f)
            ),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BeamPosterArtwork(
                item = season,
                modifier = Modifier.width(58.dp).aspectRatio(0.67f),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = beamSeasonLabel(season),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    minLines = 2,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text =
                        season.unplayedItemCount
                            ?.takeIf { it > 0 }
                            ?.let { "$it unwatched" }
                            ?: season.seriesName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    minLines = 2,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
internal fun BeamMediaFeatureCard(
    item: SpatialFinItem,
    onClick: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit,
) {
    val subtitle = remember(item) { buildServerItemSubtitle(item) }
    val badge = remember(item) { buildPrimaryBadge(item) }
    Card(
        modifier =
            Modifier.fillMaxWidth().let {
                if (onClick != null) it.clickable(onClick = onClick) else it
            },
        shape = RoundedCornerShape(20.dp),
        colors =
            CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.5f),
            ),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            BeamPosterArtwork(
                item = item,
                modifier = Modifier.width(80.dp).aspectRatio(0.67f),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    BeamBadge(text = badge)
                    if (item.isDownloaded()) {
                        BeamBadge(text = "Downloaded")
                    }
                }
                Text(
                    text = item.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle.isNotBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                item.overview.takeIf { it.isNotBlank() }?.let { overview ->
                    Text(
                        text = overview,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                buildPlaybackFraction(item)?.let { progress ->
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier.fillMaxWidth(0.5f).height(3.dp),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant,
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    content = actions,
                )
            }
        }
    }
}

@Composable
internal fun BeamPosterArtwork(
    item: SpatialFinItem,
    modifier: Modifier,
) {
    val imageRequest =
        rememberSizedImageRequest(
            uri = beamPrimaryArtwork(item),
            slot = ImageSlotSize.CARD_PORTRAIT,
            isTv = false,
            isXr = false,
        )
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        if (imageRequest != null) {
            AsyncImage(
                model = imageRequest,
                contentDescription = item.name,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        } else {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = item.name.take(1).uppercase(),
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}

@Composable
internal fun BeamBadge(text: String) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.primaryContainer,
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
internal fun BeamPrimaryActionButton(
    label: String,
    onClick: () -> Unit,
) {
    Button(onClick = onClick) {
        Text(label, maxLines = 1, softWrap = false)
    }
}

@Composable
internal fun BeamSecondaryActionButton(
    label: String,
    onClick: () -> Unit,
) {
    OutlinedButton(onClick = onClick) {
        Text(label, maxLines = 1, softWrap = false)
    }
}
