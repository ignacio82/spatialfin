package dev.spatialfin.beam

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.jdtech.jellyfin.film.presentation.home.HomeAction
import dev.jdtech.jellyfin.film.presentation.home.HomeViewModel
import dev.jdtech.jellyfin.film.presentation.home.rowId
import dev.jdtech.jellyfin.models.CollectionType
import dev.jdtech.jellyfin.models.NetworkVideoItem
import dev.jdtech.jellyfin.models.SpatialFinEpisode
import dev.jdtech.jellyfin.models.SpatialFinItem
import dev.jdtech.jellyfin.player.beam.BeamPlayerActivity
import dev.jdtech.jellyfin.player.beam.LocalBeamWidth
import dev.jdtech.jellyfin.player.beam.isCompact
import dev.jdtech.jellyfin.plugins.contract.UniversalSpatialFinItem
import dev.jdtech.jellyfin.presentation.components.HiddenHomeRowsCard
import dev.jdtech.jellyfin.presentation.film.components.HomeSkeleton
import dev.jdtech.jellyfin.settings.domain.HomeRowIds
import dev.jdtech.jellyfin.settings.domain.restorableHiddenRows
import dev.spatialfin.unified.audio.JellyfinAudioDetailType
import dev.spatialfin.unified.audio.LocalAudioPlaybackDispatcher
import java.util.UUID

@Composable
@com.skydoves.compose.stability.runtime.TraceRecomposition(tag = "beam-home", threshold = 3)
fun BeamHomeScreen(
    contentPadding: PaddingValues,
    onOpenLibrary: (UUID, String, CollectionType) -> Unit,
    onOpenShow: (UUID) -> Unit,
    onOpenSeason: (UUID) -> Unit,
    onOpenItem: (UUID) -> Unit,
    onOpenJellyfinAudioDetail: (UUID, String, JellyfinAudioDetailType) -> Unit,
    onOpenPluginBrowse: (String, String?) -> Unit,
    onOpenNetworkShare: (String) -> Unit = {},
    onOpenMaSearch: () -> Unit = {},
    onOpenMaBrowse: (String, String) -> Unit = { _, _ -> },
    userName: String? = null,
    onOpenServer: () -> Unit = {},
    onOpenUser: () -> Unit = {},
) {
    val viewModel: HomeViewModel = hiltViewModel()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val fcastSession = dev.spatialfin.fcast.session.LocalFCastSession.current
    val maPlayDispatcher = dev.spatialfin.unified.LocalMaPlayDispatcher.current
    val jellyfinAudioDispatcher = LocalAudioPlaybackDispatcher.current
    val scope = rememberCoroutineScope()
    val isCompact = LocalBeamWidth.current.isCompact
    val horizontalInset = if (isCompact) 16.dp else 24.dp
    val rowContentPadding = PaddingValues(horizontal = horizontalInset, vertical = 4.dp)

    LaunchedEffect(Unit) {
        viewModel.loadData()
    }

    val featuredItem =
        state.suggestionsSection?.items?.firstOrNull()
            ?: state.upNextSection?.homeSection?.items?.firstOrNull()

    val rowLayout by viewModel.rowLayout.collectAsStateWithLifecycle()
    var arrangingRowId by rememberSaveable { mutableStateOf<String?>(null) }

    val unlistedLibraries =
        state.libraries.filter { library -> state.views.none { it.view.id == library.id } }

    val openItem: (SpatialFinItem) -> Unit = { item ->
        openServerItem(
            context,
            item,
            onOpenLibrary,
            onOpenShow,
            onOpenSeason,
            onOpenItem,
            maPlayDispatcher,
            audioDispatcher = jellyfinAudioDispatcher,
            onOpenJellyfinAudioDetail = onOpenJellyfinAudioDetail,
        )
    }

    val naturalRows =
        buildList {
            state.upNextSection?.let { section ->
                val items = section.homeSection.items
                if (items.isNotEmpty()) {
                    add(
                        BeamHomeRow(HomeRowIds.UP_NEXT, section.homeSection.name.asString()) {
                            BeamLandscapeCarousel(
                                items = items,
                                onItemClick = openItem,
                                contentPadding = rowContentPadding,
                            )
                        }
                    )
                }
            }
            state.suggestionsSection?.let { suggestions ->
                val items = suggestions.items.filter { it.id != featuredItem?.id }
                if (items.isNotEmpty()) {
                    add(
                        BeamHomeRow(HomeRowIds.SUGGESTIONS, "Suggestions") {
                            BeamPosterCarousel(
                                items = items,
                                onItemClick = openItem,
                                shape = BeamCardShape.PORTRAIT,
                                contentPadding = rowContentPadding,
                            )
                        }
                    )
                }
            }
            if (unlistedLibraries.isNotEmpty()) {
                add(
                    BeamHomeRow(HomeRowIds.LIBRARIES, "Your libraries") {
                        BeamLibraryChipRow(
                            libraries = unlistedLibraries,
                            onOpenLibrary = onOpenLibrary,
                            contentPadding = rowContentPadding,
                        )
                    }
                )
            }
            state.views.forEach { homeView ->
                val viewItems = homeView.view.items
                val cardShape =
                    when (homeView.view.type) {
                        CollectionType.Music,
                        CollectionType.Books,
                        CollectionType.Playlists -> BeamCardShape.SQUARE
                        CollectionType.HomeVideos,
                        CollectionType.MusicVideos -> BeamCardShape.LANDSCAPE
                        else -> BeamCardShape.PORTRAIT
                    }
                add(
                    BeamHomeRow(
                        id = HomeRowIds.latest(homeView.view.id),
                        title = homeView.view.name,
                        actionLabel = "See All",
                        onAction = {
                            onOpenLibrary(homeView.view.id, homeView.view.name, homeView.view.type)
                        },
                    ) {
                        if (viewItems.isNotEmpty()) {
                            BeamPosterCarousel(
                                items = viewItems,
                                onItemClick = openItem,
                                shape = cardShape,
                                contentPadding = rowContentPadding,
                            )
                        }
                    }
                )
            }
            state.universalPluginSections.forEach { section ->
                val firstItem = section.homeSection.items.firstOrNull() as? UniversalSpatialFinItem
                val pluginId = firstItem?.universalMediaItem?.pluginId
                val pluginRowId = firstItem?.universalMediaItem?.homeRowId
                add(
                    BeamHomeRow(
                        id = section.rowId,
                        title =
                            section.homeSection.name.asString() +
                                " (" +
                                section.homeSection.items.size +
                                ")",
                        actionLabel = if (pluginId != null) "See All" else null,
                        onAction =
                            if (pluginId != null) {
                                { onOpenPluginBrowse(pluginId, pluginRowId) }
                            } else {
                                null
                            },
                    ) {
                        BeamLandscapeCarousel(
                            items = section.homeSection.items,
                            onItemClick = { item ->
                                if (item is UniversalSpatialFinItem) {
                                    context.startActivity(
                                        BeamPlayerActivity.createIntentForUniversalMedia(
                                            context,
                                            item.universalMediaItem.pluginId,
                                            item.universalMediaItem.id,
                                            item.universalMediaItem.videoUrl,
                                            item.name,
                                        )
                                    )
                                } else {
                                    openItem(item)
                                }
                            },
                            contentPadding = rowContentPadding,
                        )
                    }
                )
            }
            state.musicAssistantSections.forEach { section ->
                add(
                    BeamHomeRow(
                        id = section.rowId,
                        title = section.homeSection.name.asString(),
                    ) {
                        BeamPosterCarousel(
                            items = section.homeSection.items,
                            shape = BeamCardShape.SQUARE,
                            contentPadding = rowContentPadding,
                            onItemClick = { item ->
                                openServerItem(
                                    context,
                                    item,
                                    onOpenLibrary,
                                    onOpenShow,
                                    onOpenSeason,
                                    onOpenItem,
                                    maPlayDispatcher,
                                    onOpenMaBrowse,
                                    audioDispatcher = jellyfinAudioDispatcher,
                                    onOpenJellyfinAudioDetail = onOpenJellyfinAudioDetail,
                                )
                            },
                        )
                    }
                )
            }
            state.networkShareSections.forEach { section ->
                add(
                    BeamHomeRow(
                        id = section.rowId,
                        title = section.homeSection.name.asString(),
                        actionLabel = "See All",
                        onAction = { onOpenNetworkShare(section.shareId) },
                    ) {
                        BeamLandscapeCarousel(
                            items = section.homeSection.items,
                            contentPadding = rowContentPadding,
                            onItemClick = { item ->
                                (item as? NetworkVideoItem)?.let { video ->
                                    context.startActivity(
                                        BeamPlayerActivity.createIntentForNetworkMedia(
                                            context = context,
                                            networkVideoId = video.networkVideoId,
                                        )
                                    )
                                }
                            },
                        )
                    }
                )
            }
        }

    val orderedRows = rowLayout.arrange(naturalRows) { it.id }
    val hiddenRows =
        remember(rowLayout, state.libraries, state.networkShareSections, context) {
            val customTitles = buildMap {
                state.libraries.forEach { put(HomeRowIds.latest(it.id), it.name) }
                state.networkShareSections.forEach {
                    put(it.rowId, it.homeSection.name.asString(context.resources))
                }
            }
            rowLayout.restorableHiddenRows(customTitles)
        }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding =
            PaddingValues(
                top = 0.dp,
                bottom = contentPadding.calculateBottomPadding() + 24.dp,
            ),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        when {
            state.isLoading && orderedRows.isEmpty() ->
                item {
                    HomeSkeleton(
                        modifier =
                            Modifier.windowInsetsPadding(
                                    WindowInsets.statusBars
                                        .union(WindowInsets.displayCutout)
                                        .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
                                )
                                .padding(horizontal = horizontalInset, vertical = 16.dp),
                        firstRowCardWidth = if (isCompact) 248.dp else 288.dp,
                        firstRowCardAspect = 16f / 9f,
                        cardWidth = 132.dp,
                        cardAspect = 2f / 3f,
                        cardShape = RoundedCornerShape(16.dp),
                        cardSpacing = 14.dp,
                    )
                }
            state.error != null ->
                item {
                    Box(
                        modifier =
                            Modifier.windowInsetsPadding(
                                    WindowInsets.statusBars
                                        .union(WindowInsets.displayCutout)
                                        .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
                                )
                                .padding(horizontal = horizontalInset, vertical = 16.dp),
                    ) {
                        ErrorCard(
                            title = "Couldn't reach your server",
                            body = state.error?.message ?: "Failed to load home content.",
                            onRetry = { viewModel.onAction(HomeAction.OnRetryClick) },
                        )
                    }
                }
            else -> {
                if (featuredItem != null) {
                    item(key = "home_hero") {
                        val playLabel =
                            when {
                                featuredItem.playbackPositionTicks > 0L -> "Resume"
                                featuredItem is SpatialFinEpisode ->
                                    "Play S${featuredItem.parentIndexNumber}E${featuredItem.indexNumber}"
                                else -> "Play"
                            }
                        BeamHomeEdgeToEdgeHero(
                            item = featuredItem,
                            serverName = state.server?.name ?: "Jellyfin",
                            userName = userName,
                            onOpenServer = onOpenServer,
                            onOpenUser = onOpenUser,
                            actions = {
                                BeamPrimaryActionButton(label = playLabel) {
                                    if (
                                        !openNativeAudioItem(
                                            featuredItem,
                                            jellyfinAudioDispatcher,
                                            onOpenJellyfinAudioDetail,
                                        )
                                    ) {
                                        launchServerItem(context, fcastSession, scope, featuredItem)
                                    }
                                }
                                BeamSecondaryActionButton(label = "Details") {
                                    openItem(featuredItem)
                                }
                            },
                        )
                    }
                } else {
                    item(key = "home_top_utilities") {
                        Box(
                            modifier =
                                Modifier.fillMaxWidth()
                                    .windowInsetsPadding(
                                        WindowInsets.statusBars
                                            .union(WindowInsets.displayCutout)
                                            .only(
                                                WindowInsetsSides.Top + WindowInsetsSides.Horizontal
                                            )
                                    )
                                    .padding(horizontal = horizontalInset, vertical = 10.dp),
                        ) {
                            BeamHomeTopRightOverlay(
                                serverName = state.server?.name ?: "Jellyfin",
                                userName = userName,
                                onOpenServer = onOpenServer,
                                onOpenUser = onOpenUser,
                                modifier = Modifier.align(Alignment.CenterEnd),
                            )
                        }
                    }
                }

                orderedRows.forEachIndexed { index, row ->
                    item(key = row.id) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            BeamHomeSectionHeader(
                                title = row.title,
                                actionLabel = row.actionLabel,
                                onAction = row.onAction,
                                arranging = arrangingRowId == row.id,
                                canMoveUp = index > 0,
                                canMoveDown = index < orderedRows.lastIndex,
                                onStartArranging = { arrangingRowId = row.id },
                                onMoveUp = {
                                    viewModel.moveRow(row.id, orderedRows.map { it.id }, up = true)
                                },
                                onMoveDown = {
                                    viewModel.moveRow(row.id, orderedRows.map { it.id }, up = false)
                                },
                                onHide = { viewModel.setRowVisible(row.id, false) },
                                onDoneArranging = { arrangingRowId = null },
                                modifier = Modifier.padding(horizontal = horizontalInset),
                            )
                            row.content()
                        }
                    }
                }

                if (
                    !state.isLoading &&
                        (arrangingRowId != null || orderedRows.isEmpty()) &&
                        hiddenRows.isNotEmpty()
                ) {
                    item(key = "hidden_home_rows") {
                        Box(modifier = Modifier.padding(horizontal = horizontalInset)) {
                            HiddenHomeRowsCard(
                                rows = hiddenRows,
                                onShow = { rowId -> viewModel.setRowVisible(rowId, true) },
                                onDone = { arrangingRowId = null },
                            )
                        }
                    }
                }
            }
        }
    }
}
