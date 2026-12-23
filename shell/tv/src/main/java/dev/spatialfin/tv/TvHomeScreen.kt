package dev.spatialfin.tv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ManageSearch
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Button
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.OutlinedButton
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import dev.jdtech.jellyfin.film.presentation.home.HomeState
import dev.jdtech.jellyfin.film.presentation.home.rowId
import dev.jdtech.jellyfin.models.CollectionType
import dev.jdtech.jellyfin.models.SpatialFinCollection
import dev.jdtech.jellyfin.models.SpatialFinEpisode
import dev.jdtech.jellyfin.models.SpatialFinItem
import dev.jdtech.jellyfin.models.SpatialFinMovie
import dev.jdtech.jellyfin.models.SpatialFinShow
import dev.jdtech.jellyfin.plugins.contract.UniversalSpatialFinItem
import dev.jdtech.jellyfin.presentation.components.HiddenHomeRowsCard
import dev.jdtech.jellyfin.presentation.components.HomeRowArrangeSlot
import dev.jdtech.jellyfin.presentation.components.HomeRowArrangeState
import dev.jdtech.jellyfin.presentation.film.components.HomeSkeleton
import dev.jdtech.jellyfin.presentation.film.components.ImageSlotSize
import dev.jdtech.jellyfin.presentation.film.components.MediaLogoOrTitle
import dev.jdtech.jellyfin.presentation.film.components.rememberSizedImageRequest
import dev.jdtech.jellyfin.utils.getShowDateString
import dev.jdtech.jellyfin.session.SessionMode
import dev.jdtech.jellyfin.settings.domain.HomeRowIds
import dev.jdtech.jellyfin.settings.domain.HomeRowLayout
import dev.jdtech.jellyfin.settings.domain.restorableHiddenRows
import dev.jdtech.jellyfin.viewmodels.MainState

internal data class TvHomeRow(
    val id: String,
    val content: @Composable (HomeRowArrangeState) -> Unit,
)

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun TvHomeScreen(
    homeState: HomeState,
    state: MainState,
    offlineBrowseEntered: Boolean,
    onOpenLibrary: (SpatialFinCollection) -> Unit,
    onOpenItem: (SpatialFinItem) -> Unit,
    onPlayItem: (SpatialFinItem) -> Unit,
    onOpenPluginBrowse: (String, String?) -> Unit,
    onOpenSetUpFromDevice: () -> Unit,
    onConnectToServer: () -> Unit,
    onAddNetworkShare: () -> Unit,
    onSignInClick: () -> Unit,
    onOpenSearch: () -> Unit,
    onRefresh: () -> Unit,
    onOpenNetworkShare: (String) -> Unit = {},
    rowLayout: HomeRowLayout = HomeRowLayout(),
    onMoveRow: (rowId: String, currentOrder: List<String>, up: Boolean) -> Unit = { _, _, _ -> },
    onSetRowVisible: (rowId: String, visible: Boolean) -> Unit = { _, _ -> },
    arrangingRowId: String? = null,
    onArrangingRowIdChange: ((String?) -> Unit)? = null,
    initialFocusRequester: FocusRequester? = null,
) {
    var localArrangingRowId by rememberSaveable { mutableStateOf<String?>(null) }
    val activeArrangingRowId =
        if (onArrangingRowIdChange != null) arrangingRowId else localArrangingRowId
    val setArrangingRowId: (String?) -> Unit =
        onArrangingRowIdChange ?: { localArrangingRowId = it }

    val suggestions = homeState.suggestionsSection?.items.orEmpty()
    val upNext = homeState.upNextSection?.homeSection?.items.orEmpty()
    val featuredItems = suggestions.take(5).ifEmpty { upNext.take(5) }
    val featuredEyebrow = if (suggestions.isNotEmpty()) "Featured" else "Up Next"
    val status = homeState.tvStatusModel()

    if (onArrangingRowIdChange == null) {
        BackHandler(enabled = activeArrangingRowId != null) { setArrangingRowId(null) }
    }

    val context = LocalContext.current
    val naturalRows =
        buildList {
            homeState.upNextSection?.let { section ->
                add(
                    TvHomeRow(HomeRowIds.UP_NEXT) { arrangeState ->
                        TvContentShelf(
                            title = section.homeSection.name.asString(),
                            items = section.homeSection.items,
                            showProgress = true,
                            cardShape = TvCardShape.LANDSCAPE,
                            onOpenItem = onOpenItem,
                            arrangeState = arrangeState,
                        )
                    }
                )
            }
            homeState.views.forEach { homeView ->
                val view = homeView.view
                if (view.items.isNotEmpty()) {
                    val title =
                        "Recently added ${view.name.lowercase()}".replaceFirstChar { it.uppercase() }
                    val shape =
                        when (view.type) {
                            CollectionType.Music,
                            CollectionType.Books,
                            CollectionType.Playlists -> TvCardShape.SQUARE
                            CollectionType.HomeVideos,
                            CollectionType.MusicVideos -> TvCardShape.LANDSCAPE
                            else -> TvCardShape.PORTRAIT
                        }
                    add(
                        TvHomeRow(HomeRowIds.latest(view.id)) { arrangeState ->
                            TvContentShelf(
                                title = title,
                                items = view.items,
                                onOpenItem = onOpenItem,
                                cardShape = shape,
                                arrangeState = arrangeState,
                            )
                        }
                    )
                }
            }
            homeState.musicAssistantSections.forEach { section ->
                if (section.homeSection.items.isEmpty()) return@forEach
                add(
                    TvHomeRow(section.rowId) { arrangeState ->
                        TvContentShelf(
                            title = section.homeSection.name.asString(),
                            items = section.homeSection.items,
                            onOpenItem = onOpenItem,
                            cardShape = TvCardShape.SQUARE,
                            arrangeState = arrangeState,
                        )
                    }
                )
            }
            homeState.offlineLibrarySections.forEach { section ->
                val shape =
                    if (
                        section.rowId == HomeRowIds.offline("movies") ||
                            section.rowId == HomeRowIds.offline("shows")
                    ) {
                        TvCardShape.PORTRAIT
                    } else {
                        TvCardShape.LANDSCAPE
                    }
                add(
                    TvHomeRow(section.rowId) { arrangeState ->
                        TvContentShelf(
                            title = section.homeSection.name.asString(),
                            items = section.homeSection.items,
                            showProgress = true,
                            cardShape = shape,
                            onOpenItem = onOpenItem,
                            arrangeState = arrangeState,
                        )
                    }
                )
            }
            homeState.universalPluginSections.forEach { section ->
                val firstItem = section.homeSection.items.firstOrNull() as? UniversalSpatialFinItem
                val pluginId = firstItem?.universalMediaItem?.pluginId
                val pluginRowId = firstItem?.universalMediaItem?.homeRowId
                add(
                    TvHomeRow(section.rowId) { arrangeState ->
                        TvContentShelf(
                            title = section.homeSection.name.asString(),
                            items = section.homeSection.items,
                            showProgress = false,
                            cardShape = TvCardShape.LANDSCAPE,
                            onOpenItem = onOpenItem,
                            actionLabel = if (pluginId != null) "See all" else null,
                            onAction =
                                if (pluginId != null) {
                                    { onOpenPluginBrowse(pluginId, pluginRowId) }
                                } else {
                                    null
                                },
                            arrangeState = arrangeState,
                        )
                    }
                )
            }
            homeState.networkShareSections.forEach { section ->
                add(
                    TvHomeRow(section.rowId) { arrangeState ->
                        TvContentShelf(
                            title = section.homeSection.name.asString(),
                            items = section.homeSection.items,
                            showProgress = false,
                            cardShape = TvCardShape.LANDSCAPE,
                            onOpenItem = onOpenItem,
                            actionLabel = "See all",
                            onAction = { onOpenNetworkShare(section.shareId) },
                            arrangeState = arrangeState,
                        )
                    }
                )
            }
            if (homeState.libraries.isNotEmpty()) {
                add(
                    TvHomeRow(HomeRowIds.LIBRARIES) { arrangeState ->
                        TvLibraryShelf(
                            "Library Hub",
                            homeState.libraries,
                            onOpenLibrary,
                            arrangeState = arrangeState,
                        )
                    }
                )
            }
        }
    val orderedRows = rowLayout.arrange(naturalRows) { it.id }
    val hiddenRows =
        remember(rowLayout, homeState.libraries, homeState.networkShareSections, context) {
            val customTitles = buildMap {
                homeState.libraries.forEach { put(HomeRowIds.latest(it.id), it.name) }
                homeState.networkShareSections.forEach {
                    put(it.rowId, it.homeSection.name.asString(context.resources))
                }
            }
            rowLayout.restorableHiddenRows(customTitles)
        }

    LazyColumn(
        modifier = Modifier.fillMaxSize().background(TV_CANVAS_DARK),
        verticalArrangement = Arrangement.spacedBy(20.dp),
        contentPadding = PaddingValues(top = 0.dp, bottom = 48.dp),
    ) {
        if (featuredItems.isNotEmpty()) {
            item(key = "tv_home_hero") {
                TvHomeHero(
                    items = featuredItems,
                    eyebrow = featuredEyebrow,
                    onPlayItem = onPlayItem,
                    onDetails = onOpenItem,
                    primaryButtonFocusRequester = initialFocusRequester,
                )
            }
        }
        status?.let { model ->
            item(key = "tv_status") {
                Box(modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
                    TvHomeStatusCard(model = model, onReconnect = onRefresh)
                }
            }
        }
        if (homeState.isLoading && orderedRows.isEmpty()) {
            item(key = "home_skeleton") {
                HomeSkeleton(
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 20.dp),
                    firstRowCardWidth = 300.dp,
                    firstRowCardAspect = 16f / 9f,
                    cardWidth = 158.dp,
                    cardAspect = 2f / 3f,
                    cardShape = RoundedCornerShape(TV_RADIUS_CARD),
                    cardSpacing = 16.dp,
                    showHero = featuredItems.isEmpty(),
                )
            }
        } else if (homeState.error != null) {
            item {
                TvPlaceholderScreen(
                    "Home unavailable",
                    homeState.error?.message ?: "Failed to load TV home content.",
                )
            }
            item {
                Row(
                    modifier = Modifier.padding(horizontal = 24.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    if (state.sessionMode == SessionMode.SERVER_AUTHENTICATED) {
                        TvActionTile(
                            "Search library",
                            "Jump straight into direct Jellyfin search from the TV.",
                            Icons.AutoMirrored.Rounded.ManageSearch,
                            Modifier.weight(1f),
                            onOpenSearch,
                        )
                    }
                    TvActionTile(
                        "Device setup",
                        "Set up this TV from your phone or computer.",
                        Icons.Rounded.Link,
                        Modifier.weight(1f),
                        onOpenSetUpFromDevice,
                    )
                    TvActionTile(
                        "Refresh home",
                        "Retry loading home content for this TV.",
                        Icons.Rounded.Home,
                        Modifier.weight(1f),
                        onRefresh,
                    )
                }
            }
        } else {
            if (state.sessionMode == SessionMode.SERVER_NEEDS_AUTH && offlineBrowseEntered) {
                item(key = "tv_offline_signin_banner") {
                    Row(
                        modifier =
                            Modifier.fillMaxWidth()
                                .padding(horizontal = 24.dp, vertical = 12.dp)
                                .background(Color.White.copy(alpha = 0.06f), RoundedCornerShape(20.dp))
                                .padding(20.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                "Browsing local & network media",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                "Sign in to your Jellyfin server to stream your library.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Button(onClick = onSignInClick) { Text("Sign in") }
                    }
                }
            }
            if (
                state.sessionMode == SessionMode.STANDALONE_SOURCES &&
                    orderedRows.isEmpty() &&
                    !homeState.isLoading
            ) {
                item(key = "tv_standalone_empty") {
                    Column(
                        modifier =
                            Modifier.fillMaxWidth()
                                .padding(horizontal = 24.dp, vertical = 20.dp)
                                .background(Color.White.copy(alpha = 0.06f), RoundedCornerShape(24.dp))
                                .padding(28.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Text(
                            "Ready for your media",
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            "Connect a Jellyfin server, add an SMB/NFS network share, or set up from another device.",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Button(onClick = onConnectToServer) { Text("Connect to Jellyfin server") }
                            OutlinedButton(onClick = onAddNetworkShare) { Text("Add network share") }
                            OutlinedButton(onClick = onOpenSetUpFromDevice) {
                                Text("Set up with Companion app")
                            }
                        }
                    }
                }
            }
            itemsIndexed(orderedRows, key = { _, row -> row.id }) { index, row ->
                row.content(
                    HomeRowArrangeState(
                        isArranging = activeArrangingRowId == row.id,
                        canMoveUp = index > 0,
                        canMoveDown = index < orderedRows.lastIndex,
                        onStartArranging = { setArrangingRowId(row.id) },
                        onMoveUp = { onMoveRow(row.id, orderedRows.map { it.id }, true) },
                        onMoveDown = { onMoveRow(row.id, orderedRows.map { it.id }, false) },
                        onHide = { onSetRowVisible(row.id, false) },
                        onDone = { setArrangingRowId(null) },
                    )
                )
            }
            if (
                !homeState.isLoading &&
                    (activeArrangingRowId != null || orderedRows.isEmpty()) &&
                    hiddenRows.isNotEmpty()
            ) {
                item(key = "hidden_home_rows") {
                    Box(modifier = Modifier.padding(horizontal = 24.dp)) {
                        HiddenHomeRowsCard(
                            rows = hiddenRows,
                            onShow = { rowId -> onSetRowVisible(rowId, true) },
                            onDone = { setArrangingRowId(null) },
                        )
                    }
                }
            }
        }
    }
}

/**
 * Single-canvas edge-to-edge TV home hero: renders one `960x540` backdrop with directional
 * gradient scrim into [TV_CANVAS_DARK] (zero blur, zero automatic timers, zero per-slide
 * detail ViewModel fetches).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TvHomeHero(
    items: List<SpatialFinItem>,
    eyebrow: String,
    onPlayItem: (SpatialFinItem) -> Unit,
    onDetails: (SpatialFinItem) -> Unit,
    primaryButtonFocusRequester: FocusRequester? = null,
) {
    if (items.isEmpty()) return
    var selectedIndex by rememberSaveable { mutableIntStateOf(0) }
    val safeIndex = selectedIndex.coerceIn(0, items.lastIndex)
    val item = items[safeIndex]
    val fallbackFocus = remember { FocusRequester() }
    val effectivePrimaryFocus = primaryButtonFocusRequester ?: fallbackFocus
    var parkedOnce by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        if (!parkedOnce) {
            parkedOnce = true
            requestFocusLogged(effectivePrimaryFocus, "TvHomeHero.primary", "Home")
        }
    }

    val heroHeight = (LocalConfiguration.current.screenHeightDp.dp * 0.50f).coerceIn(280.dp, 420.dp)
    val backdropRequest =
        rememberSizedImageRequest(
            uri = tvBackdropArtworkUri(item),
            slot = ImageSlotSize.HERO_BACKDROP,
            isTv = true,
            isXr = false,
        )
    val logoUri =
        if (item is SpatialFinEpisode) item.images.showLogo ?: item.images.logo
        else item.images.logo ?: item.images.showLogo

    val pills =
        remember(item) {
            buildList {
                when (item) {
                    is SpatialFinMovie -> {
                        item.productionYear?.let { add(it.toString()) }
                        tvRuntimeLabel(item.runtimeTicks)?.let(::add)
                        item.officialRating?.takeIf { it.isNotBlank() }?.let(::add)
                        addAll(item.genres.take(2))
                    }
                    is SpatialFinShow -> {
                        getShowDateString(item).takeIf { it.isNotBlank() }?.let(::add)
                        addAll(item.genres.take(3))
                    }
                    is SpatialFinEpisode -> {
                        add(tvEpisodeLabel(item))
                        tvRuntimeLabel(item.runtimeTicks)?.let(::add)
                        item.premiereDate?.year?.let { add(it.toString()) }
                    }
                    else -> Unit
                }
            }
        }

    val ctaLabel =
        when {
            item.playbackPositionTicks > 0L -> "Resume"
            item is SpatialFinEpisode -> "Play S${item.parentIndexNumber}E${item.indexNumber}"
            else -> "Play"
        }

    Box(modifier = Modifier.fillMaxWidth().height(heroHeight).background(TV_CANVAS_DARK)) {
        AsyncImage(
            model = backdropRequest,
            contentDescription = null,
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Crop,
        )
        // Left-to-right readability scrim
        Box(
            modifier =
                Modifier.fillMaxSize()
                    .background(
                        Brush.horizontalGradient(
                            0.0f to TV_CANVAS_DARK.copy(alpha = 0.96f),
                            0.45f to TV_CANVAS_DARK.copy(alpha = 0.72f),
                            0.80f to TV_CANVAS_DARK.copy(alpha = 0.16f),
                            1.0f to Color.Transparent,
                        )
                    )
        )
        // Bottom edge blend into #06111B canvas
        Box(
            modifier =
                Modifier.fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0.0f to TV_CANVAS_DARK.copy(alpha = 0.25f),
                            0.60f to Color.Transparent,
                            0.90f to TV_CANVAS_DARK.copy(alpha = 0.88f),
                            1.0f to TV_CANVAS_DARK,
                        )
                    )
        )
        Column(
            modifier =
                Modifier.fillMaxWidth(0.58f)
                    .align(Alignment.BottomStart)
                    .padding(start = 28.dp, end = 24.dp, bottom = 28.dp, top = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = eyebrow.uppercase(),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.2.sp,
            )
            MediaLogoOrTitle(
                logoUri = logoUri,
                title = item.name,
                maxHeight = 72.dp,
                maxWidth = 380.dp,
                textStyle =
                    MaterialTheme.typography.headlineMedium.copy(
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                    ),
                isTv = true,
                isXr = false,
            )
            if (pills.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    pills.forEach { TvMetadataPill(it) }
                }
            }
            if (item.overview.isNotBlank()) {
                Text(
                    text = item.overview,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White.copy(alpha = 0.84f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 6.dp),
            ) {
                TvHeroButton(
                    label = ctaLabel,
                    icon = Icons.Rounded.PlayArrow,
                    primary = true,
                    modifier = Modifier.focusRequester(effectivePrimaryFocus),
                    onClick = { onPlayItem(item) },
                )
                TvHeroButton(
                    label = "More info",
                    icon = Icons.Rounded.Info,
                    primary = false,
                    onClick = { onDetails(item) },
                )
            }
        }

        if (items.size > 1) {
            Row(
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 28.dp, bottom = 28.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TvHeroStepButton(
                    icon = Icons.Rounded.ChevronLeft,
                    contentDescription = "Previous featured item",
                    onClick = {
                        selectedIndex = if (safeIndex == 0) items.lastIndex else safeIndex - 1
                    },
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    items.indices.forEach { idx ->
                        val active = idx == safeIndex
                        Box(
                            modifier =
                                Modifier.size(width = if (active) 20.dp else 7.dp, height = 7.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (active) MaterialTheme.colorScheme.primary
                                        else Color.White.copy(alpha = 0.35f)
                                    )
                        )
                    }
                }
                TvHeroStepButton(
                    icon = Icons.Rounded.ChevronRight,
                    contentDescription = "Next featured item",
                    onClick = { selectedIndex = (safeIndex + 1) % items.size },
                )
            }
        }
    }
}

@Composable
private fun TvHeroStepButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = CircleShape
    Box(
        modifier =
            Modifier.size(34.dp)
                .onFocusChanged { focused = it.isFocused }
                .tvFocus(focused, shape)
                .clip(shape)
                .background(
                    if (focused) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.14f)
                )
                .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (focused) MaterialTheme.colorScheme.onPrimary else Color.White,
            modifier = Modifier.size(20.dp),
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TvContentShelf(
    title: String,
    items: List<SpatialFinItem>,
    showProgress: Boolean = false,
    onOpenItem: (SpatialFinItem) -> Unit,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    portrait: Boolean = false,
    cardShape: TvCardShape = if (portrait) TvCardShape.PORTRAIT else TvCardShape.LANDSCAPE,
    arrangeState: HomeRowArrangeState? = null,
) {
    if (items.isEmpty()) return
    val arrangeFocusRequester = remember { FocusRequester() }
    LaunchedEffect(arrangeState?.isArranging) {
        if (arrangeState?.isArranging == true) {
            kotlinx.coroutines.delay(80)
            requestFocusLogged(arrangeFocusRequester, "TvContentShelf.arrange($title)", "Home")
        }
    }
    val cardWidth =
        when (cardShape) {
            TvCardShape.PORTRAIT -> 158.dp
            TvCardShape.SQUARE -> 168.dp
            TvCardShape.LANDSCAPE -> 300.dp
        }
    val itemSpacing =
        when (cardShape) {
            TvCardShape.PORTRAIT,
            TvCardShape.SQUARE -> 18.dp
            TvCardShape.LANDSCAPE -> 16.dp
        }

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(
                modifier =
                    Modifier.width(4.dp)
                        .height(24.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(MaterialTheme.colorScheme.primary),
            )
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            if (arrangeState?.isArranging == true) {
                HomeRowArrangeSlot(arrangeState, initialFocusRequester = arrangeFocusRequester)
            } else if (actionLabel != null && onAction != null) {
                TvHeroButton(
                    label = actionLabel,
                    icon = Icons.Rounded.ChevronRight,
                    primary = false,
                    onClick = onAction,
                )
            }
        }
        LazyRow(
            modifier =
                Modifier.focusRestorer()
                    .graphicsLayer { clip = false }
                    .focusProperties {
                        if (arrangeState?.isArranging == true) {
                            up = arrangeFocusRequester
                        }
                    },
            contentPadding = PaddingValues(start = 24.dp, end = 48.dp, top = 14.dp, bottom = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(itemSpacing),
            state = rememberLazyListState(),
            cacheWindow = rememberTvShelfCacheWindow(),
        ) {
            itemsIndexed(items.take(12), key = { _, it -> it.id }) { _, item ->
                TvMediaCard(
                    item = item,
                    showProgress = showProgress,
                    modifier = Modifier.width(cardWidth),
                    shape = cardShape,
                    onLongClick = arrangeState?.onStartArranging,
                    onClick = { onOpenItem(item) },
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TvLibraryShelf(
    title: String,
    libraries: List<SpatialFinCollection>,
    onOpenLibrary: (SpatialFinCollection) -> Unit,
    arrangeState: HomeRowArrangeState? = null,
) {
    if (libraries.isEmpty()) return
    val arrangeFocusRequester = remember { FocusRequester() }
    LaunchedEffect(arrangeState?.isArranging) {
        if (arrangeState?.isArranging == true) {
            kotlinx.coroutines.delay(80)
            requestFocusLogged(arrangeFocusRequester, "TvLibraryShelf.arrange($title)", "Home")
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            HomeRowArrangeSlot(arrangeState, initialFocusRequester = arrangeFocusRequester)
        }
        LazyRow(
            modifier =
                Modifier.focusRestorer()
                    .graphicsLayer { clip = false }
                    .focusProperties {
                        if (arrangeState?.isArranging == true) {
                            up = arrangeFocusRequester
                        }
                    },
            contentPadding = PaddingValues(start = 24.dp, end = 48.dp, top = 14.dp, bottom = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(18.dp),
            state = rememberLazyListState(),
            cacheWindow = rememberTvShelfCacheWindow(),
        ) {
            itemsIndexed(libraries, key = { _, it -> it.id }) { _, library ->
                TvLibraryCard(
                    library = library,
                    onLongClick = arrangeState?.onStartArranging,
                ) {
                    onOpenLibrary(library)
                }
            }
        }
    }
}
