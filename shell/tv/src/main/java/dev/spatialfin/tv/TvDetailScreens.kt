package dev.spatialfin.tv

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ClosedCaption
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import dev.jdtech.jellyfin.film.domain.SeriesBrowserState
import dev.jdtech.jellyfin.film.domain.detailHeroMetadata
import dev.jdtech.jellyfin.film.domain.initialScrollIndexFor
import dev.jdtech.jellyfin.film.domain.languagePreferences
import dev.jdtech.jellyfin.models.MediaStreamLanguage
import dev.jdtech.jellyfin.models.SpatialFinEpisode
import dev.jdtech.jellyfin.models.SpatialFinItem
import dev.jdtech.jellyfin.models.SpatialFinItemPerson
import dev.jdtech.jellyfin.models.SpatialFinMovie
import dev.jdtech.jellyfin.models.SpatialFinSeason
import dev.jdtech.jellyfin.models.SpatialFinShow
import dev.jdtech.jellyfin.player.tv.TvPlayerActivity
import dev.jdtech.jellyfin.presentation.film.components.ImageSlotSize
import dev.jdtech.jellyfin.presentation.film.components.MediaLogoOrTitle
import dev.jdtech.jellyfin.presentation.film.components.RatingsRow
import dev.jdtech.jellyfin.presentation.film.components.rememberSizedImageRequest
import dev.jdtech.jellyfin.utils.getShowDateString
import java.util.Locale
import java.util.UUID
import org.jellyfin.sdk.model.api.MediaStreamType

@Composable
internal fun TvItemDetailScreen(
    itemId: UUID?,
    onBack: () -> Unit,
    onOpenItem: (SpatialFinItem) -> Unit,
    onOpenPerson: (UUID) -> Unit,
    onOpenShow: (UUID) -> Unit,
    viewModel: TvItemDetailViewModel = hiltViewModel(),
) {
    if (itemId == null) {
        TvPlaceholderScreen("Item unavailable", "No item selected.")
        return
    }
    var activeItemId by rememberSaveable(itemId) { mutableStateOf(itemId) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val playFocus = remember { FocusRequester() }
    val bodyListState = rememberLazyListState()

    LaunchedEffect(activeItemId) {
        viewModel.load(activeItemId)
        bodyListState.scrollToItem(0)
    }
    LaunchedEffect(state.item?.id) {
        if (state.item?.id == activeItemId) {
            runCatching { playFocus.requestFocus() }
        }
    }

    when {
        state.isLoading && state.item?.id != activeItemId ->
            TvPlaceholderScreen("Loading details", "Fetching item...")
        state.error != null && state.item == null ->
            TvPlaceholderScreen("Couldn't load item", state.error?.localizedMessage ?: "Error")
        state.item == null ->
            TvPlaceholderScreen("Missing item", "Not available.")
        else -> {
            val item = state.item!!
            val onFocusBackground = LocalFocusedBackground.current
            LaunchedEffect(item.id) { onFocusBackground(null) }

            val supportingLine =
                when (item) {
                    is SpatialFinMovie ->
                        item.originalTitle?.takeIf { it.isNotBlank() && it != item.name }
                            ?: item.genres.take(3).joinToString(" • ")
                    is SpatialFinEpisode ->
                        listOfNotNull(item.seriesName, item.seasonName, tvEpisodeLabel(item))
                            .filter { it.isNotBlank() }
                            .joinToString(" • ")
                    is SpatialFinSeason -> item.seriesName
                    else -> item.originalTitle?.takeIf { it.isNotBlank() && it != item.name }
                }
            val metadata = buildList {
                when (val i = item) {
                    is SpatialFinMovie -> {
                        i.productionYear?.let { add(it.toString()) }
                        tvRuntimeLabel(i.runtimeTicks)?.let(::add)
                        i.officialRating?.takeIf { it.isNotBlank() }?.let(::add)
                        addAll(i.genres.take(2))
                    }
                    is SpatialFinEpisode -> {
                        add(tvEpisodeLabel(i))
                        i.premiereDate?.year?.let { add(it.toString()) }
                        tvRuntimeLabel(i.runtimeTicks)?.let(::add)
                    }
                    is SpatialFinSeason -> {
                        add(tvSeasonLabel(i))
                        i.unplayedItemCount?.takeIf { it > 0 }?.let { add("$it unwatched") }
                    }
                    else -> Unit
                }
            }

            val languagePreferences = remember(context) { viewModel.appPreferences.languagePreferences(context) }
            var selectedAudioStreamIndex by remember(item.id) { mutableStateOf<Int?>(null) }
            var selectedSubtitleStreamIndex by remember(item.id) { mutableStateOf<Int?>(null) }
            var subtitlesDisabled by remember(item.id) { mutableStateOf(false) }
            var trackPicker by remember(item.id) { mutableStateOf<String?>(null) }
            val trackHero =
                item.detailHeroMetadata(
                    languagePreferences = languagePreferences,
                    selectedAudioStreamIndex = selectedAudioStreamIndex,
                    selectedSubtitleStreamIndex = selectedSubtitleStreamIndex,
                    subtitlesDisabled = subtitlesDisabled,
                )
            val audioStreams =
                item.sources.firstOrNull()?.mediaStreams.orEmpty().filter { it.type == MediaStreamType.AUDIO }
            val subtitleStreams =
                item.sources.firstOrNull()?.mediaStreams.orEmpty().filter { it.type == MediaStreamType.SUBTITLE }

            when (trackPicker) {
                "audio" ->
                    TvOverflowSheet(
                        title = "Audio track",
                        actions =
                            audioStreams.map { stream ->
                                TvOverflowAction(
                                    id = "audio-${stream.index}",
                                    icon =
                                        if (stream.index == trackHero.audioStreamIndex) Icons.Rounded.CheckCircle
                                        else Icons.Rounded.RadioButtonUnchecked,
                                    label =
                                        stream.displayTitle?.takeIf { it.isNotBlank() }
                                            ?: listOfNotNull(
                                                MediaStreamLanguage.displayCode(stream) ?: "Unknown",
                                                stream.title.takeIf { it.isNotBlank() },
                                            ).joinToString(" - "),
                                    subtitle =
                                        listOfNotNull(
                                            stream.codec.takeIf { it.isNotBlank() }?.uppercase(Locale.US),
                                            stream.channelLayout?.takeIf { it.isNotBlank() },
                                        ).joinToString(" · ").takeIf { it.isNotBlank() },
                                    onClick = {
                                        selectedAudioStreamIndex = stream.index
                                        trackPicker = null
                                    },
                                )
                            },
                        onDismissRequest = { trackPicker = null },
                    )
                "subtitle" ->
                    TvOverflowSheet(
                        title = "Subtitle track",
                        actions =
                            buildList {
                                add(
                                    TvOverflowAction(
                                        id = "subtitle-off",
                                        icon =
                                            if (trackHero.subtitleStreamIndex == null) Icons.Rounded.CheckCircle
                                            else Icons.Rounded.RadioButtonUnchecked,
                                        label = "Off",
                                        onClick = {
                                            selectedSubtitleStreamIndex = null
                                            subtitlesDisabled = true
                                            trackPicker = null
                                        },
                                    )
                                )
                                subtitleStreams.forEach { stream ->
                                    add(
                                        TvOverflowAction(
                                            id = "subtitle-${stream.index}",
                                            icon =
                                                if (stream.index == trackHero.subtitleStreamIndex) Icons.Rounded.CheckCircle
                                                else Icons.Rounded.RadioButtonUnchecked,
                                            label =
                                                stream.displayTitle?.takeIf { it.isNotBlank() }
                                                    ?: listOfNotNull(
                                                        MediaStreamLanguage.displayCode(stream) ?: "Unknown",
                                                        stream.title.takeIf { it.isNotBlank() },
                                                    ).joinToString(" - "),
                                            subtitle = stream.codec.takeIf { it.isNotBlank() }?.uppercase(Locale.US),
                                            onClick = {
                                                selectedSubtitleStreamIndex = stream.index
                                                subtitlesDisabled = false
                                                trackPicker = null
                                            },
                                        )
                                    )
                                }
                            },
                        onDismissRequest = { trackPicker = null },
                    )
            }

            Column(
                modifier = Modifier.fillMaxSize().padding(top = 24.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                TvDetailHeroCard(
                    item = item,
                    eyebrow = tvItemLabel(item),
                    supportingLine = supportingLine,
                    metadata = metadata,
                    overview = item.overview,
                    onBack = onBack,
                    seriesLinkLabel = (item as? SpatialFinEpisode)?.seriesName?.takeIf { it.isNotBlank() },
                    onSeriesLinkClick = (item as? SpatialFinEpisode)?.let { ep -> { onOpenShow(ep.seriesId) } },
                    actions = {
                        val i = item
                        val playSpatialItem = LocalTvPlaySpatialItem.current
                        val openTheaterDialog = LocalTvOpenTheaterDialog.current
                        if (i is SpatialFinMovie || i is SpatialFinEpisode) {
                            val kind = if (i is SpatialFinMovie) "Movie" else "Episode"
                            val trailerUrl = if (i is SpatialFinMovie) i.trailer else null
                            TvHeroButton(
                                label = if (i.playbackPositionTicks > 0L) "Resume" else "Play",
                                icon = Icons.Rounded.PlayArrow,
                                primary = true,
                                modifier = Modifier.focusRequester(playFocus),
                            ) {
                                playSpatialItem(
                                    i,
                                    false,
                                    null,
                                    trackHero.audioStreamIndex,
                                    trackHero.subtitleStreamIndex,
                                    subtitlesDisabled,
                                )
                            }
                            if (i.playbackPositionTicks > 0L) {
                                TvIconHeroButton(Icons.Rounded.Replay, "Restart") {
                                    playSpatialItem(
                                        i,
                                        true,
                                        null,
                                        trackHero.audioStreamIndex,
                                        trackHero.subtitleStreamIndex,
                                        subtitlesDisabled,
                                    )
                                }
                            }
                            if (audioStreams.size > 1) {
                                TvHeroButton(trackHero.audio ?: "Audio", Icons.AutoMirrored.Rounded.VolumeUp, primary = false) {
                                    trackPicker = "audio"
                                }
                            }
                            if (subtitleStreams.isNotEmpty()) {
                                TvHeroButton(trackHero.subtitle ?: "Off", Icons.Rounded.ClosedCaption, primary = false) {
                                    trackPicker = "subtitle"
                                }
                            }
                            TvIconHeroButton(
                                icon = if (item.played) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                                contentDescription = if (item.played) "Watched" else "Mark watched",
                                selected = item.played,
                            ) { viewModel.togglePlayed() }
                            TvIconHeroButton(
                                icon = if (item.favorite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                                contentDescription = if (item.favorite) "Favorited" else "Favorite",
                                selected = item.favorite,
                            ) { viewModel.toggleFavorite() }

                            Box {
                                var menuOpen by remember { mutableStateOf(false) }
                                TvIconHeroButton(Icons.Rounded.MoreVert, "More actions") { menuOpen = true }
                                if (menuOpen) {
                                    val actions = buildList {
                                        add(
                                            TvOverflowAction(
                                                id = "syncplay",
                                                icon = null,
                                                iconContent = {
                                                    Icon(
                                                        painterResource(dev.jdtech.jellyfin.core.R.drawable.ic_tv),
                                                        null,
                                                        Modifier.size(24.dp),
                                                        tint = Color.White,
                                                    )
                                                },
                                                label = "SyncPlay",
                                                subtitle = "Watch together with others",
                                                onClick = {
                                                    menuOpen = false
                                                    TvPlayerActivity.createIntentForSpatialItem(
                                                        context,
                                                        i,
                                                        openSyncPlayDialogOnStart = true,
                                                    )?.let(context::startActivity)
                                                },
                                            )
                                        )
                                        add(
                                            TvOverflowAction(
                                                id = "playback_options",
                                                icon = Icons.Rounded.Refresh,
                                                label = "Playback options",
                                                subtitle = "Auto Quality",
                                                onClick = {
                                                    menuOpen = false
                                                    TvPlayerActivity.createIntentForSpatialItem(
                                                        context,
                                                        i,
                                                        maxBitrate = 0L,
                                                    )?.let(context::startActivity)
                                                },
                                            )
                                        )
                                        if (trailerUrl != null) {
                                            add(
                                                TvOverflowAction(
                                                    id = "trailer",
                                                    icon = Icons.Rounded.Tv,
                                                    label = "Trailer",
                                                    onClick = {
                                                        menuOpen = false
                                                        TvPlayerActivity.createIntent(
                                                            context,
                                                            i.id,
                                                            kind,
                                                            startFromBeginning = true,
                                                            trailer = true,
                                                        ).let(context::startActivity)
                                                    },
                                                )
                                            )
                                        }
                                        if (i is SpatialFinEpisode) {
                                            add(
                                                TvOverflowAction(
                                                    id = "go_to_series",
                                                    icon = Icons.Rounded.Tv,
                                                    label = "Go to series",
                                                    onClick = {
                                                        menuOpen = false
                                                        onOpenShow(i.seriesId)
                                                    },
                                                )
                                            )
                                        }
                                        add(
                                            TvOverflowAction(
                                                id = "cast",
                                                icon = Icons.Rounded.Tv,
                                                label = "Theater Audio & Output",
                                                subtitle = "Pair or switch SpatialFin AVR rooms",
                                                onClick = {
                                                    menuOpen = false
                                                    openTheaterDialog()
                                                },
                                            )
                                        )
                                        add(
                                            TvOverflowAction(
                                                id = "refresh",
                                                icon = Icons.Rounded.Refresh,
                                                label = "Refresh metadata",
                                                onClick = {
                                                    menuOpen = false
                                                    viewModel.refreshMetadata()
                                                },
                                            )
                                        )
                                    }
                                    TvOverflowSheet("More actions", item.name, actions) { menuOpen = false }
                                }
                            }
                        }
                    },
                )

                val playChapterItem = LocalTvPlaySpatialItem.current
                LazyColumn(
                    state = bodyListState,
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(20.dp),
                    contentPadding = PaddingValues(bottom = 48.dp),
                ) {
                    if (state.availableVersions.size > 1) {
                        item {
                            TvVersionRow(state.availableVersions, currentId = item.id, onVersionClick = { onOpenItem(it) })
                        }
                    }
                    if (item.chapters.isNotEmpty()) {
                        item {
                            TvChaptersRow(item.chapters) {
                                playChapterItem(item, false, it.startPosition, null, null, false)
                            }
                        }
                    }
                    if (state.people.isNotEmpty()) {
                        item { TvCastRow(state.people, onOpenPerson) }
                    }
                    if (item is SpatialFinEpisode) {
                        item(key = "inline-season-browser") {
                            TvShowEpisodesSection(
                                browserState = state.seriesBrowser,
                                highlightedEpisodeId = item.id,
                                onSelectSeason = { viewModel.selectSeason(it) },
                                onRetry = { viewModel.retryActiveSeason() },
                                onOpenEpisode = { siblingId -> activeItemId = siblingId },
                            )
                        }
                    }
                    if (state.related.similar.isNotEmpty()) {
                        item(key = "similar") { TvSimilarRow(state.related.similar, onOpenItem) }
                    }
                }
            }
        }
    }
}

@Composable
internal fun TvShowScreen(
    showId: UUID?,
    initialSeasonId: UUID? = null,
    onBack: () -> Unit,
    onOpenEpisode: (UUID) -> Unit,
    onOpenPerson: (UUID) -> Unit,
    onOpenItem: (SpatialFinItem) -> Unit,
    viewModel: TvShowViewModel = hiltViewModel(),
) {
    if (showId == null) {
        TvPlaceholderScreen("Series unavailable", "No series selected.")
        return
    }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val playFocus = remember { FocusRequester() }
    val firstActionFocus = remember { FocusRequester() }

    LaunchedEffect(showId, initialSeasonId) {
        viewModel.load(showId, initialSeasonId = initialSeasonId)
    }
    LaunchedEffect(state.show?.id) {
        if (state.show?.id == showId) {
            runCatching { playFocus.requestFocus() }
                .onFailure { runCatching { firstActionFocus.requestFocus() } }
        }
    }

    when {
        state.isLoading && state.show?.id != showId ->
            TvPlaceholderScreen("Loading series", "Fetching seasons...")
        state.error != null && state.show == null ->
            TvPlaceholderScreen("Error", state.error?.localizedMessage ?: "Unknown")
        state.show == null ->
            TvPlaceholderScreen("Series unavailable", "Not found.")
        else -> {
            val show = state.show!!
            val onFocusBackground = LocalFocusedBackground.current
            LaunchedEffect(show.id) { onFocusBackground(null) }
            val metadata = buildList {
                getShowDateString(show).takeIf { it.isNotBlank() }?.let(::add)
                if (state.seasons.isNotEmpty()) add("${state.seasons.size} seasons")
            }
            Column(
                modifier = Modifier.fillMaxSize().padding(top = 24.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                TvDetailHeroCard(
                    item = show,
                    eyebrow = "Series",
                    supportingLine = show.genres.take(3).joinToString(" • "),
                    metadata = metadata,
                    overview = show.overview,
                    onBack = onBack,
                    actions = {
                        val next = state.nextUp
                        val playNextItem = LocalTvPlaySpatialItem.current
                        if (next != null) {
                            TvHeroButton(
                                label = if (next.playbackPositionTicks > 0L) "Resume ${tvEpisodeLabel(next)}" else "Play ${tvEpisodeLabel(next)}",
                                icon = Icons.Rounded.PlayArrow,
                                primary = true,
                                modifier = Modifier.focusRequester(playFocus),
                            ) {
                                playNextItem(next, false, null, null, null, false)
                            }
                        }
                        TvIconHeroButton(
                            icon = if (show.played) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                            contentDescription = if (show.played) "Watched" else "Mark watched",
                            selected = show.played,
                            modifier = Modifier.focusRequester(firstActionFocus),
                        ) { viewModel.togglePlayed() }
                        TvIconHeroButton(
                            icon = if (show.favorite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                            contentDescription = if (show.favorite) "Favorited" else "Favorite",
                            selected = show.favorite,
                        ) { viewModel.toggleFavorite() }

                        Box {
                            var menuOpen by remember { mutableStateOf(false) }
                            TvIconHeroButton(Icons.Rounded.MoreVert, "More actions") { menuOpen = true }
                            if (menuOpen) {
                                val actions = buildList {
                                    val showTrailer = show.trailer
                                    if (showTrailer != null) {
                                        add(
                                            TvOverflowAction(
                                                id = "trailer",
                                                icon = Icons.Rounded.Tv,
                                                label = "Trailer",
                                                onClick = {
                                                    menuOpen = false
                                                    TvPlayerActivity.createIntent(
                                                        context,
                                                        show.id,
                                                        "Series",
                                                        startFromBeginning = true,
                                                        trailer = true,
                                                    ).let(context::startActivity)
                                                },
                                            )
                                        )
                                    }
                                    if (state.selectedSeasonId != null) {
                                        add(
                                            TvOverflowAction(
                                                id = "mark_season_watched",
                                                icon = Icons.Rounded.CheckCircle,
                                                label = "Mark season watched",
                                                onClick = {
                                                    menuOpen = false
                                                    viewModel.markActiveSeasonWatched()
                                                },
                                            )
                                        )
                                    }
                                    add(
                                        TvOverflowAction(
                                            id = "refresh",
                                            icon = Icons.Rounded.Refresh,
                                            label = "Refresh metadata",
                                            onClick = {
                                                menuOpen = false
                                                viewModel.refreshMetadata()
                                            },
                                        )
                                    )
                                }
                                TvOverflowSheet("More actions", show.name, actions) { menuOpen = false }
                            }
                        }
                    },
                )
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(20.dp),
                    contentPadding = PaddingValues(bottom = 48.dp),
                ) {
                    item(key = "episodes") {
                        TvShowEpisodesSection(
                            browserState = state.seriesBrowser,
                            highlightedEpisodeId = state.nextUp?.id,
                            onSelectSeason = { viewModel.selectSeason(it) },
                            onRetry = { viewModel.retryActiveSeason() },
                            onOpenEpisode = onOpenEpisode,
                        )
                    }
                    if (state.people.isNotEmpty()) {
                        item { TvCastRow(state.people, onOpenPerson) }
                    }
                    if (state.related.similar.isNotEmpty()) {
                        item(key = "similar") { TvSimilarRow(state.related.similar, onOpenItem) }
                    }
                }
            }
        }
    }
}

@Composable
internal fun TvSeasonRedirectScreen(
    seasonId: UUID?,
    onResolvedShow: (showId: UUID, initialSeasonId: UUID) -> Unit,
    onBack: () -> Unit,
    viewModel: TvSeasonViewModel = hiltViewModel(),
) {
    if (seasonId == null) {
        TvPlaceholderScreen("Season unavailable", "No season selected.")
        return
    }
    val state by viewModel.state.collectAsStateWithLifecycle()

    LaunchedEffect(seasonId) { viewModel.resolveShowId(seasonId) }
    LaunchedEffect(seasonId, state.resolvedShowId) {
        val showId = state.resolvedShowId ?: return@LaunchedEffect
        onResolvedShow(showId, seasonId)
    }

    when {
        state.isLoading || state.resolvedShowId != null ->
            TvPlaceholderScreen("Opening season", "Resolving series...")
        else ->
            Column(
                modifier = Modifier.fillMaxSize().padding(32.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                TvPlaceholderScreen(
                    "Couldn't open season",
                    state.error?.localizedMessage ?: "This season is unavailable.",
                )
                TvHeroButton("Back", Icons.AutoMirrored.Rounded.ArrowBack, primary = false, onClick = onBack)
            }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TvDetailHeroCard(
    item: SpatialFinItem,
    eyebrow: String,
    supportingLine: String?,
    metadata: List<String>,
    overview: String,
    onBack: (() -> Unit)? = null,
    seriesLinkLabel: String? = null,
    onSeriesLinkClick: (() -> Unit)? = null,
    actions: @Composable () -> Unit,
) {
    val backdropUri =
        when (item) {
            is SpatialFinEpisode -> item.images.primary ?: item.images.showBackdrop ?: item.images.backdrop
            else -> item.images.backdrop ?: item.images.showBackdrop ?: item.images.primary
        }
    val backdropRequest =
        rememberSizedImageRequest(
            uri = backdropUri,
            slot = ImageSlotSize.HERO_BACKDROP,
            isTv = true,
            isXr = false,
        )
    val posterUri =
        when (item) {
            is SpatialFinEpisode -> item.images.showPrimary ?: item.images.primary
            else -> item.images.primary ?: item.images.showPrimary
        }
    val posterRequest =
        rememberSizedImageRequest(
            uri = posterUri,
            slot = ImageSlotSize.CARD_PORTRAIT,
            isTv = true,
            isXr = false,
        )
    val logoUri =
        when (item) {
            is SpatialFinEpisode -> item.images.showLogo ?: item.images.logo
            else -> item.images.logo ?: item.images.showLogo
        }

    Box(
        modifier =
            Modifier.fillMaxWidth()
                .height(312.dp)
                .clip(RoundedCornerShape(30.dp))
                .background(Color(0xFF0C1016))
    ) {
        AsyncImage(
            model = backdropRequest,
            contentDescription = null,
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Crop,
            alpha = 0.62f,
        )
        Box(
            modifier =
                Modifier.fillMaxSize()
                    .background(
                        Brush.horizontalGradient(
                            colors = listOf(Color(0xF50C1016), Color(0xB80C1016), Color.Transparent),
                            endX = 1400f,
                        )
                    )
        )
        Row(
            modifier =
                Modifier.fillMaxSize()
                    .padding(start = 24.dp, end = 24.dp, top = 24.dp, bottom = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(20.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Box(
                modifier =
                    Modifier.fillMaxHeight()
                        .aspectRatio(2f / 3f)
                        .clip(RoundedCornerShape(20.dp))
                        .background(Color(0xFF0F1720))
            ) {
                AsyncImage(
                    model = posterRequest,
                    contentDescription = item.name,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            }
            Column(
                modifier = Modifier.weight(1f).padding(end = 56.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(text = eyebrow, style = MaterialTheme.typography.labelLarge, color = Color(0xFFD7DEE8))
                    if (seriesLinkLabel != null && onSeriesLinkClick != null) {
                        TvHeroButton(
                            label = seriesLinkLabel,
                            icon = Icons.Rounded.Tv,
                            primary = false,
                            onClick = onSeriesLinkClick,
                        )
                    }
                }
                MediaLogoOrTitle(
                    logoUri = logoUri,
                    title = item.name,
                    maxHeight = 64.dp,
                    maxWidth = 420.dp,
                    textStyle = MaterialTheme.typography.headlineMedium.copy(
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                    ),
                    isTv = true,
                    isXr = false,
                )
                supportingLine?.takeIf { it.isNotBlank() }?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.titleSmall,
                        color = Color(0xFFE6EBF2),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (metadata.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        metadata.forEach { TvMetadataPill(it) }
                    }
                }
                if (item.ratings.isNotEmpty()) RatingsRow(item.ratings)
                Text(
                    text = overview,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color(0xFFD5DCE6),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.weight(1f))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    actions()
                }
            }
        }
        if (onBack != null) {
            Box(modifier = Modifier.align(Alignment.TopEnd).padding(16.dp)) {
                TvIconHeroButton(
                    icon = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "Back",
                    onClick = onBack,
                )
            }
        }
    }
}

@Composable
internal fun TvCastRow(
    actors: List<SpatialFinItemPerson>,
    onActorClick: (UUID) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Cast & Crew", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            items(actors, key = { "${it.id}_${it.role}_${it.type}" }) { person ->
                TvCastCard(person) { onActorClick(person.id) }
            }
        }
    }
}

@Composable
private fun TvCastCard(person: SpatialFinItemPerson, onClick: () -> Unit) {
    var isFocused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(999.dp)
    val avatarRequest =
        rememberSizedImageRequest(
            uri = person.image.uri,
            slot = ImageSlotSize.CARD_SQUARE,
            isTv = true,
            isXr = false,
        )
    Column(
        Modifier.width(140.dp)
            .onFocusChanged { isFocused = it.isFocused }
            .tvFocus(isFocused, shape)
            .clickable(onClick = onClick),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(Modifier.size(140.dp).clip(shape).background(Color(0xFF1A2433))) {
            if (avatarRequest != null) {
                AsyncImage(avatarRequest, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } else {
                Text(
                    person.name.take(1),
                    Modifier.align(Alignment.Center),
                    style = MaterialTheme.typography.headlineMedium,
                    color = Color.White,
                )
            }
        }
        Text(
            person.name,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = Color.White,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TvShowEpisodesSection(
    browserState: SeriesBrowserState,
    highlightedEpisodeId: UUID?,
    onSelectSeason: (UUID) -> Unit,
    onRetry: () -> Unit,
    onOpenEpisode: (UUID) -> Unit,
) {
    val seasons = browserState.seasons
    val episodes = browserState.activeEpisodes
    val loading = browserState.isLoadingSeasons || (browserState.isLoadingEpisodes && episodes.isEmpty())
    val listState = rememberLazyListState()
    var lastScrolledSeasonId by remember { mutableStateOf<UUID?>(null) }

    LaunchedEffect(browserState.selectedSeasonId, episodes, highlightedEpisodeId) {
        val seasonId = browserState.selectedSeasonId ?: return@LaunchedEffect
        if (lastScrolledSeasonId != seasonId) {
            if (episodes.isNotEmpty()) {
                val targetIndex =
                    if (highlightedEpisodeId != null && episodes.any { it.id == highlightedEpisodeId }) {
                        episodes.initialScrollIndexFor(highlightedEpisodeId)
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

    Column(modifier = Modifier.focusGroup(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().focusGroup(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Box(
                modifier =
                    Modifier.width(4.dp)
                        .height(24.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(MaterialTheme.colorScheme.primary),
            )
            Text(
                browserState.selectedSeason?.name?.takeIf { it.isNotBlank() } ?: "Episodes",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
            if (seasons.size > 1) {
                TvSeasonTabs(
                    seasons = seasons,
                    selectedId = browserState.selectedSeasonId,
                    onSelect = onSelectSeason,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        val episodesError = browserState.episodesError
        when {
            loading ->
                Box(
                    modifier = Modifier.fillMaxWidth().height(220.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                }
            episodesError != null && episodes.isEmpty() ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Text(
                        text = episodesError,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TvHeroButton("Retry", Icons.Rounded.Refresh, primary = false, onClick = onRetry)
                }
            episodes.isEmpty() ->
                Text(
                    "No episodes in this season.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            else ->
                LazyRow(
                    modifier = Modifier.focusRestorer(),
                    horizontalArrangement = Arrangement.spacedBy(22.dp),
                    state = listState,
                    cacheWindow = rememberTvShelfCacheWindow(),
                ) {
                    itemsIndexed(episodes, key = { _, e -> e.id }) { _, episode ->
                        val isCurrent = episode.id == highlightedEpisodeId
                        TvEpisodeCard(episode, Modifier.width(330.dp), isCurrent = isCurrent) {
                            if (!isCurrent) onOpenEpisode(episode.id)
                        }
                    }
                }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TvSeasonTabs(
    seasons: List<SpatialFinSeason>,
    selectedId: UUID?,
    onSelect: (UUID) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyRow(
        modifier = modifier.focusRestorer(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = PaddingValues(vertical = 4.dp),
    ) {
        items(seasons, key = { it.id }) { season ->
            val shape = RoundedCornerShape(999.dp)
            val active = season.id == selectedId
            Surface(
                onClick = { onSelect(season.id) },
                modifier = Modifier.height(44.dp),
                shape = ClickableSurfaceDefaults.shape(shape),
                colors =
                    ClickableSurfaceDefaults.colors(
                        containerColor = if (active) MaterialTheme.colorScheme.primary else Color.Transparent,
                        contentColor = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                        focusedContainerColor = MaterialTheme.colorScheme.primary,
                        focusedContentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                scale = ClickableSurfaceDefaults.scale(focusedScale = TV_FOCUS_SCALE),
                border =
                    ClickableSurfaceDefaults.border(
                        border = Border(BorderStroke(1.dp, Color.White.copy(alpha = if (active) 0f else 0.16f)), shape = shape),
                        focusedBorder = Border(BorderStroke(2.dp, Color.White), shape = shape),
                    ),
            ) {
                Box(
                    modifier = Modifier.fillMaxHeight().padding(horizontal = 18.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = tvSeasonLabel(season),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}
