package dev.jdtech.jellyfin.presentation.film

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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.PreviewScreenSizes
import androidx.compose.ui.unit.dp
import androidx.core.graphics.toColorInt
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.jdtech.jellyfin.player.core.ProjectionModeDetector
import dev.jdtech.jellyfin.player.core.StereoModeDetector
import dev.jdtech.jellyfin.presentation.player.PlayRequest
import dev.jdtech.jellyfin.core.R as CoreR
import dev.jdtech.jellyfin.core.presentation.downloader.DownloaderAction
import dev.jdtech.jellyfin.core.presentation.downloader.DownloaderEvent
import dev.jdtech.jellyfin.core.presentation.downloader.DownloaderState
import dev.jdtech.jellyfin.core.presentation.downloader.DownloaderViewModel
import dev.jdtech.jellyfin.core.presentation.dummy.dummyEpisode
import dev.jdtech.jellyfin.core.presentation.dummy.dummyVideoMetadata
import dev.jdtech.jellyfin.film.presentation.episode.EpisodeAction
import dev.jdtech.jellyfin.film.presentation.episode.EpisodeState
import dev.jdtech.jellyfin.film.presentation.episode.EpisodeViewModel
import dev.jdtech.jellyfin.presentation.film.components.ActorsRow
import dev.jdtech.jellyfin.presentation.film.components.ExtraInfoText
import dev.jdtech.jellyfin.presentation.film.components.InlineSeasonEpisodeBrowser
import dev.jdtech.jellyfin.presentation.film.components.ItemButtonsBar
import dev.jdtech.jellyfin.presentation.film.components.ItemHeader
import dev.jdtech.jellyfin.presentation.film.components.ItemTopBar
import dev.jdtech.jellyfin.presentation.film.components.OverviewText
import dev.jdtech.jellyfin.presentation.film.components.RatingsRow
import dev.jdtech.jellyfin.film.domain.LanguagePreferences
import dev.jdtech.jellyfin.film.domain.detailHeroMetadata
import dev.jdtech.jellyfin.film.domain.languagePreferences
import dev.jdtech.jellyfin.models.versionChipLabel
import dev.jdtech.jellyfin.presentation.film.components.TrackSelectionChips
import dev.jdtech.jellyfin.presentation.film.components.VideoMetadataBar
import dev.spatialfin.presentation.theme.SpatialFinTheme
import dev.spatialfin.presentation.theme.spacings
import dev.jdtech.jellyfin.presentation.utils.LocalOfflineMode
import dev.jdtech.jellyfin.presentation.utils.rememberSafePadding
import dev.jdtech.jellyfin.utils.ObserveAsEvents
import dev.jdtech.jellyfin.utils.format
import java.util.UUID
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.MediaStreamType

@Composable
fun EpisodeScreen(
    episodeId: UUID,
    navigateBack: () -> Unit,
    navigateHome: () -> Unit,
    navigateToPerson: (personId: UUID) -> Unit,
    navigateToShow: (showId: UUID) -> Unit,
    onPlay: (PlayRequest) -> Unit,
    viewModel: EpisodeViewModel = hiltViewModel(),
    downloaderViewModel: DownloaderViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val isOfflineMode = LocalOfflineMode.current

    var activeEpisodeId by rememberSaveable(episodeId) { mutableStateOf(episodeId) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val downloaderState by downloaderViewModel.state.collectAsStateWithLifecycle()

    LaunchedEffect(activeEpisodeId) { viewModel.loadEpisode(episodeId = activeEpisodeId) }

    LaunchedEffect(state.episode) {
        state.episode?.let { episode -> downloaderViewModel.update(episode) }
    }

    ObserveAsEvents(downloaderViewModel.events) { event ->
        when (event) {
            is DownloaderEvent.Successful -> {
                viewModel.loadEpisode(episodeId = activeEpisodeId)
            }
            is DownloaderEvent.Deleted -> {
                if (isOfflineMode) {
                    navigateBack()
                } else {
                    viewModel.loadEpisode(episodeId = activeEpisodeId)
                }
            }
        }
    }

    val appPreferences = viewModel.appPreferences
    val initialMaxBitrate = androidx.compose.runtime.remember { appPreferences.getValue(appPreferences.playerMaxBitrate) }
    val languagePreferences = androidx.compose.runtime.remember(context) {
        appPreferences.languagePreferences(context)
    }

    EpisodeScreenLayout(
        activeEpisodeId = activeEpisodeId,
        state = state,
        downloaderState = downloaderState,
        initialMaxBitrate = initialMaxBitrate,
        languagePreferences = languagePreferences,
        onAction = { action ->
            when (action) {
                is EpisodeAction.Play -> {
                    val episode = state.episode
                    val sourceNames = episode?.sources?.flatMap { listOf(it.name, it.path) } ?: emptyList()
                    val sourceVideoCodecs =
                        episode?.sources?.flatMap { source ->
                            source.mediaStreams
                                .filter { it.type == MediaStreamType.VIDEO }
                                .map { it.codec }
                        } ?: emptyList()
                    val stereoMode = if (episode != null) {
                        StereoModeDetector.detect(
                            episode.name,
                            null,
                            sourceNames,
                            sourceVideoCodecs,
                        )
                    } else {
                        StereoModeDetector.StereoMode.MONO
                    }
                    val autoFullSpace = appPreferences.getValue(appPreferences.xrAutoEnterFullSpaceOnPlayback)
                    val useImmersivePlayer = !action.multitask && autoFullSpace
                    val stereoModeStr = when (stereoMode) {
                        StereoModeDetector.StereoMode.SIDE_BY_SIDE -> "sbs"
                        StereoModeDetector.StereoMode.TOP_BOTTOM -> "top_bottom"
                        StereoModeDetector.StereoMode.MULTIVIEW -> "multiview"
                        else -> "mono"
                    }
                    val resolvedStereoMode = action.force3dMode ?: stereoModeStr
                    val projectionStr = if (episode != null) {
                        ProjectionModeDetector.asExtra(
                            ProjectionModeDetector.detect(episode.name, sourceNames),
                        )
                    } else {
                        ProjectionModeDetector.PROJECTION_FLAT
                    }
                    // FCast Split-A/V routing + immersive/multitask intent building now
                    // live in the app's playback launcher (the PlayRequest seam).
                    onPlay(
                        PlayRequest.LibraryItem(
                            itemId = activeEpisodeId,
                            itemKind = BaseItemKind.EPISODE.serialName,
                            item = episode,
                            startFromBeginning = action.startFromBeginning,
                            immersive = useImmersivePlayer,
                            mediaSourceIndex = action.mediaSourceIndex ?: state.selectedSourceIndex,
                            maxBitrate = action.maxBitrate,
                            stereoMode = resolvedStereoMode,
                            projection = projectionStr,
                            resumePositionMs = episode?.let {
                                if (action.startFromBeginning) 0L
                                else it.playbackPositionTicks / 10_000L
                            },
                            audioStreamIndex = action.audioStreamIndex,
                            subtitleStreamIndex = action.subtitleStreamIndex,
                            subtitlesDisabled = action.subtitlesDisabled,
                        )
                    )
                }
                is EpisodeAction.OnBackClick -> navigateBack()
                is EpisodeAction.OnHomeClick -> navigateHome()
                is EpisodeAction.NavigateToPerson -> navigateToPerson(action.personId)
                is EpisodeAction.NavigateToShow -> navigateToShow(action.showId)
                is EpisodeAction.NavigateToEpisode -> {
                    activeEpisodeId = action.episodeId
                }
                else -> Unit
            }
            viewModel.onAction(action)
        },
        onDownloaderAction = { action -> downloaderViewModel.onAction(action) },
        onPlay = onPlay,
    )
}

@Composable
internal fun EpisodeScreenLayout(
    activeEpisodeId: UUID? = null,
    state: EpisodeState,
    downloaderState: DownloaderState,
    initialMaxBitrate: Long,
    languagePreferences: LanguagePreferences = LanguagePreferences(),
    onAction: (EpisodeAction) -> Unit,
    onDownloaderAction: (DownloaderAction) -> Unit,
    onPlay: (PlayRequest) -> Unit,
) {
    val safePadding = rememberSafePadding()
    val context = androidx.compose.ui.platform.LocalContext.current

    val paddingStart = safePadding.start + MaterialTheme.spacings.default
    val paddingEnd = safePadding.end + MaterialTheme.spacings.default
    val paddingBottom = safePadding.bottom + MaterialTheme.spacings.default

    val scrollState = rememberScrollState()
    val resolvedEpisodeKey = activeEpisodeId ?: state.episode?.id

    LaunchedEffect(resolvedEpisodeKey) {
        if (resolvedEpisodeKey != null) {
            scrollState.scrollTo(0)
        }
    }

    // Pre-playback track picks — see TrackSelectionChips. Resolved through
    // detailHeroMetadata so the chips and the Play intent cannot disagree.
    var selectedAudioStreamIndex by rememberSaveable(resolvedEpisodeKey, state.selectedSourceIndex) { mutableStateOf<Int?>(null) }
    var selectedSubtitleStreamIndex by rememberSaveable(resolvedEpisodeKey, state.selectedSourceIndex) { mutableStateOf<Int?>(null) }
    var subtitlesDisabled by rememberSaveable(resolvedEpisodeKey, state.selectedSourceIndex) { mutableStateOf(false) }
    val trackHero = state.episode?.detailHeroMetadata(
        languagePreferences = languagePreferences,
        selectedAudioStreamIndex = selectedAudioStreamIndex,
        selectedSubtitleStreamIndex = selectedSubtitleStreamIndex,
        subtitlesDisabled = subtitlesDisabled,
        selectedSourceIndex = state.selectedSourceIndex,
    )

    Box(modifier = Modifier.fillMaxSize()) {
        state.episode?.let { episode ->
            Column(modifier = Modifier.fillMaxWidth().verticalScroll(scrollState)) {
                ItemHeader(
                    item = episode,
                    scrollState = scrollState,
                    showLogo = true,
                    content = {
                        Column(
                            modifier =
                                Modifier.align(Alignment.BottomStart)
                                    .padding(start = paddingStart, end = paddingEnd)
                        ) {
                            val seasonName =
                                episode.seasonName
                                    ?: run {
                                        stringResource(
                                            CoreR.string.season_number,
                                            episode.parentIndexNumber,
                                        )
                                    }
                            Text(
                                text =
                                    "$seasonName - " +
                                        stringResource(
                                            id = CoreR.string.episode_number,
                                            episode.indexNumber,
                                        ),
                                maxLines = 1,
                                style = MaterialTheme.typography.titleLarge,
                            )
                            Text(
                                text = episode.name,
                                overflow = TextOverflow.Ellipsis,
                                maxLines = 3,
                                style = MaterialTheme.typography.displaySmall,
                            )
                            if (state.displayRatings && episode.ratings.isNotEmpty()) {
                                Spacer(Modifier.height(MaterialTheme.spacings.small))
                                RatingsRow(ratings = episode.ratings)
                            }
                        }
                    },
                )
                Column(modifier = Modifier.padding(start = paddingStart, end = paddingEnd)) {
                    Spacer(Modifier.height(MaterialTheme.spacings.small))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacings.small),
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        episode.premiereDate?.let { premiereDate ->
                            Text(
                                text = premiereDate.format(),
                                style = MaterialTheme.typography.titleMedium,
                            )
                        }
                        Text(
                            text =
                                stringResource(
                                    CoreR.string.runtime_minutes,
                                    episode.runtimeTicks.div(600000000),
                                ),
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                    Spacer(Modifier.height(MaterialTheme.spacings.small))
                    if (episode.sources.size > 1) {
                        Text(
                            text = "Version",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Spacer(Modifier.height(MaterialTheme.spacings.extraSmall))
                        LazyRow(
                            horizontalArrangement =
                                Arrangement.spacedBy(MaterialTheme.spacings.small),
                        ) {
                            // A download keeps its remote source ID. Use positional keys,
                            // matching selectedSourceIndex, so both copies can be displayed.
                            itemsIndexed(episode.sources) { index, source ->
                                FilterChip(
                                    selected = index == state.selectedSourceIndex,
                                    onClick = {
                                        if (index != state.selectedSourceIndex) {
                                            onAction(EpisodeAction.SelectSource(index))
                                        }
                                    },
                                    label = { Text(source.versionChipLabel(index)) },
                                )
                            }
                        }
                        Spacer(Modifier.height(MaterialTheme.spacings.small))
                    }
                    trackHero?.let { hero ->
                        TrackSelectionChips(
                            item = episode,
                            hero = hero,
                            selectedSourceIndex = state.selectedSourceIndex,
                            onAudioStreamSelected = { selectedAudioStreamIndex = it },
                            onSubtitleStreamSelected = { streamIndex, disabled ->
                                selectedSubtitleStreamIndex = streamIndex
                                subtitlesDisabled = disabled
                            },
                        )
                        Spacer(Modifier.height(MaterialTheme.spacings.small))
                    }
                    state.videoMetadata?.let { videoMetadata ->
                        VideoMetadataBar(videoMetadata)
                        Spacer(Modifier.height(MaterialTheme.spacings.small))
                    }
                    ItemButtonsBar(
                        item = episode,
                        downloaderState = downloaderState,
                        initialMaxBitrate = initialMaxBitrate,
                        onSyncPlayClick = {
                            val sourceNames = episode.sources.flatMap { listOf(it.name, it.path) }
                            val sourceVideoCodecs =
                                episode.sources.flatMap { source ->
                                    source.mediaStreams
                                        .filter { it.type == MediaStreamType.VIDEO }
                                        .map { it.codec }
                                }
                            val stereoMode =
                                StereoModeDetector.detect(
                                    episode.name,
                                    null,
                                    sourceNames,
                                    sourceVideoCodecs,
                                )
                            onPlay(
                                PlayRequest.LibraryItem(
                                    itemId = episode.id,
                                    itemKind = BaseItemKind.EPISODE.serialName,
                                    startFromBeginning = false,
                                    immersive = true,
                                    mediaSourceIndex = state.selectedSourceIndex,
                                    stereoMode =
                                        when (stereoMode) {
                                            StereoModeDetector.StereoMode.SIDE_BY_SIDE -> "sbs"
                                            StereoModeDetector.StereoMode.TOP_BOTTOM -> "top_bottom"
                                            StereoModeDetector.StereoMode.MULTIVIEW -> "multiview"
                                            else -> "mono"
                                        },
                                    projection = ProjectionModeDetector.asExtra(
                                        ProjectionModeDetector.detect(episode.name, sourceNames),
                                    ),
                                    openSyncPlayDialogOnStart = true,
                                    allowFcastRouting = false,
                                )
                            )
                        },
                        onPlayClick = { startFromBeginning, mediaSourceIndex, maxBitrate, multitask ->
                            onAction(
                                EpisodeAction.Play(
                                    startFromBeginning = startFromBeginning,
                                    mediaSourceIndex = mediaSourceIndex ?: state.selectedSourceIndex,
                                    maxBitrate = maxBitrate,
                                    multitask = multitask,
                                    audioStreamIndex = trackHero?.audioStreamIndex,
                                    subtitleStreamIndex = trackHero?.subtitleStreamIndex,
                                    subtitlesDisabled = subtitlesDisabled,
                                )
                            )
                        },
                        onMarkAsPlayedClick = {
                            when (episode.played) {
                                true -> onAction(EpisodeAction.UnmarkAsPlayed)
                                false -> onAction(EpisodeAction.MarkAsPlayed)
                            }
                        },
                        onMarkAsFavoriteClick = {
                            when (episode.favorite) {
                                true -> onAction(EpisodeAction.UnmarkAsFavorite)
                                false -> onAction(EpisodeAction.MarkAsFavorite)
                            }
                        },
                        onTrailerClick = {},
                        onDownloadClick = { request ->
                            onDownloaderAction(DownloaderAction.Download(episode, request))
                        },
                        onDownloadCancelClick = {
                            onDownloaderAction(DownloaderAction.CancelDownload(episode))
                        },
                        onDownloadDeleteClick = {
                            onDownloaderAction(DownloaderAction.DeleteDownload(episode))
                        },
                        onMetadataSaved = { onAction(EpisodeAction.ReloadAfterMetadataEdit) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(MaterialTheme.spacings.small))
                    if (state.displayExtraInfo && state.videoMetadata != null) {
                        ExtraInfoText(videoMetadata = state.videoMetadata)
                        Spacer(Modifier.height(MaterialTheme.spacings.medium))
                    }
                    OverviewText(text = episode.overview)
                    Spacer(Modifier.height(MaterialTheme.spacings.medium))
                }
                if (state.actors.isNotEmpty()) {
                    ActorsRow(
                        actors = state.actors,
                        onActorClick = { personId ->
                            onAction(EpisodeAction.NavigateToPerson(personId))
                        },
                        contentPadding = PaddingValues(start = paddingStart, end = paddingEnd),
                    )
                    Spacer(Modifier.height(MaterialTheme.spacings.medium))
                }
                InlineSeasonEpisodeBrowser(
                    state = state.seriesBrowser,
                    onSelectSeason = { seasonId -> onAction(EpisodeAction.SelectSeason(seasonId)) },
                    onEpisodeClick = { sibling ->
                        onAction(EpisodeAction.NavigateToEpisode(sibling.id))
                    },
                    onRetry = { onAction(EpisodeAction.RetrySeasonEpisodes) },
                    contentPadding = PaddingValues(start = paddingStart, end = paddingEnd),
                    highlightedEpisodeId = episode.id,
                    showSeasonActions = false,
                )
                Spacer(Modifier.height(paddingBottom))
            }
        } ?: run { CircularProgressIndicator(modifier = Modifier.align(Alignment.Center)) }

        ItemTopBar(
            hasBackButton = true,
            hasHomeButton = true,
            onBackClick = { onAction(EpisodeAction.OnBackClick) },
            onHomeClick = { onAction(EpisodeAction.OnHomeClick) },
        ) {
            Spacer(modifier = Modifier.width(4.dp))
            state.episode?.let { episode ->
                Button(
                    onClick = { onAction(EpisodeAction.NavigateToShow(episode.seriesId)) },
                    modifier = Modifier.alpha(0.7f),
                    colors =
                        ButtonDefaults.buttonColors(
                            containerColor = Color.Black,
                            contentColor = Color.White,
                        ),
                ) {
                    Text(
                        text = episode.seriesName.ifBlank { stringResource(CoreR.string.seasons) },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@PreviewScreenSizes
@Composable
private fun EpisodeScreenLayoutPreview() {
    SpatialFinTheme {
        EpisodeScreenLayout(
            state = EpisodeState(episode = dummyEpisode, videoMetadata = dummyVideoMetadata),
            downloaderState = DownloaderState(),
            initialMaxBitrate = 0L,
            onAction = {},
            onDownloaderAction = {},
            onPlay = {},
        )
    }
}
