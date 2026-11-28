package dev.jdtech.jellyfin.player.xr

import androidx.media3.common.C
import androidx.media3.common.Player
import dev.jdtech.jellyfin.models.SpatialFinItem
import dev.jdtech.jellyfin.models.SpatialFinMediaStream
import dev.jdtech.jellyfin.player.core.splitav.TheaterSessionSnapshot
import dev.jdtech.jellyfin.player.local.presentation.PlayerViewModel
import dev.jdtech.jellyfin.player.session.voice.PlayerStateSnapshot
import dev.jdtech.jellyfin.player.session.voice.TheaterRoomChoice
import dev.jdtech.jellyfin.player.session.voice.VoiceScreenContext
import dev.jdtech.jellyfin.player.xr.voice.RecommendationContext
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList

/**
 * Builds the [PlayerStateSnapshot] the voice / chat pipeline feeds into parsing and
 * model prompts. The builder consolidates what used to be two near-duplicate inline
 * instantiations (one in `SpatialPlayerScreen.currentRecommendationSnapshot`, one
 * in `startVoiceCapture`) — they drifted on `audioTrackNames`, `subtitleTrackNames`,
 * and `chapterNames`, which this helper now always populates.
 */
internal fun buildPlayerStateSnapshot(
    player: Player,
    uiState: PlayerViewModel.UiState,
    controlsVisible: Boolean,
    voiceSearchOpen: Boolean,
    voiceSearchQuery: String,
    voiceSearchResults: List<SpatialFinItem>,
    recommendationContext: RecommendationContext?,
    passthroughEnabled: Boolean,
    mediaStreams: List<SpatialFinMediaStream> = emptyList(),
    theaterSnapshot: TheaterSessionSnapshot? = null,
): PlayerStateSnapshot =
    PlayerStateSnapshot(
        screenContext = VoiceScreenContext.PLAYER,
        isPlaying = player.isPlaying,
        positionSeconds = player.currentPosition / 1_000L,
        durationSeconds = player.duration.coerceAtLeast(0L) / 1_000L,
        controlsVisible = controlsVisible,
        currentItemTitle = uiState.currentItemTitle,
        currentOverview = uiState.currentOverview,
        currentSeriesName = uiState.currentSeriesName,
        currentSeasonNumber = uiState.currentSeasonNumber,
        currentEpisodeNumber = uiState.currentEpisodeNumber,
        currentSegmentType = uiState.currentSegment?.type?.toString(),
        currentChapterName = currentChapterName(uiState, player.currentPosition),
        nextEpisodeTitle = uiState.nextEpisode?.name,
        currentGenres = uiState.currentGenres.toImmutableList(),
        currentRatings = uiState.currentRatings.map { "${it.type.label}: ${it.value}" }.toImmutableList(),
        castNames = uiState.currentPeople
            .filter { it.type.equals("Actor", ignoreCase = true) }
            .map { it.name }
            .toImmutableList(),
        directors = uiState.currentPeople
            .filter { it.type.equals("Director", ignoreCase = true) }
            .map { it.name }
            .toImmutableList(),
        writers = uiState.currentPeople
            .filter { it.type.equals("Writer", ignoreCase = true) }
            .map { it.name }
            .toImmutableList(),
        castWithCharacters = uiState.currentPeople
            .filter { it.type.equals("Actor", ignoreCase = true) && it.role.isNotBlank() }
            .map { it.name to it.role }
            .toImmutableList(),
        productionYear = uiState.currentProductionYear,
        officialRating = uiState.currentOfficialRating,
        audioTrackNames = trackNames(player, C.TRACK_TYPE_AUDIO, mediaStreams).toImmutableList(),
        subtitleTrackNames = trackNames(player, C.TRACK_TYPE_TEXT, mediaStreams).toImmutableList(),
        chapterNames = uiState.currentChapters.mapNotNull { it.name }.toImmutableList(),
        currentAudioTrack = selectedTrackName(player, C.TRACK_TYPE_AUDIO, mediaStreams),
        currentSubtitleTrack = selectedTrackName(player, C.TRACK_TYPE_TEXT, mediaStreams),
        currentAudioLanguageCode = selectedTrackLanguage(player, C.TRACK_TYPE_AUDIO, mediaStreams),
        currentSubtitleLanguageCode = selectedTrackLanguage(player, C.TRACK_TYPE_TEXT, mediaStreams),
        inVoiceSearch = voiceSearchOpen,
        voiceSearchQuery = voiceSearchQuery.ifBlank { null },
        voiceSearchResultsCount = voiceSearchResults.size,
        lastRecommendationQuery = recommendationContext?.query,
        lastRecommendationCount = recommendationContext?.items?.size ?: 0,
        lastRecommendationTitles = recommendationContext?.items?.take(6)?.map { it.name }?.toImmutableList() ?: persistentListOf(),
        passthroughEnabled = passthroughEnabled,
        theaterAudioActive = theaterSnapshot?.active == true,
        theaterRoomName = theaterSnapshot?.let { snap ->
            snap.availableRooms.firstOrNull { it.isCurrent }?.roomName
                ?: snap.roomGeometry?.roomName
                ?: snap.serverName
        },
        theaterAvailableRooms = theaterSnapshot?.availableRooms
            ?.map { TheaterRoomChoice(receiverId = it.receiverId, roomName = it.roomName) }
            ?.toImmutableList()
            ?: persistentListOf(),
        theaterEqBypass = theaterSnapshot?.eqBypass == true,
        theaterUpmixMode = theaterSnapshot?.upmixMode ?: "native",
    )
