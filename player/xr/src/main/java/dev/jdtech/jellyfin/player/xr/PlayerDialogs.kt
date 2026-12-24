package dev.jdtech.jellyfin.player.xr
import dev.jdtech.jellyfin.player.core.ProjectionModeDetector

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.painterResource
import androidx.media3.common.Tracks
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.media3.common.C
import androidx.media3.common.Player
import dev.jdtech.jellyfin.core.R as CoreR
import dev.jdtech.jellyfin.models.SpatialFinMediaStream
import dev.jdtech.jellyfin.player.core.domain.models.PlayerChapter
import dev.jdtech.jellyfin.player.core.splitav.SplitAvTheaterBridge
import dev.jdtech.jellyfin.player.core.splitav.TheaterClientEvent
import dev.jdtech.jellyfin.player.core.splitav.TheaterSessionSnapshot
import dev.jdtech.jellyfin.player.local.domain.getTrackNames
import dev.jdtech.jellyfin.player.local.domain.serverSideAudioTracks
import dev.jdtech.jellyfin.player.local.R as LocalR
import dev.jdtech.jellyfin.settings.presentation.enums.QualityOption

/**
 * Modal dialog content Composables for chapters, track selection, speed and
 * quality. Extracted from SpatialPlayerScreen.kt — each is pure presentation
 * that takes state in and emits callbacks out.
 */

@Composable
internal fun ChaptersDialogContent(
    chapters: List<PlayerChapter>,
    currentPosition: Long,
    onPreviousChapter: () -> Unit,
    onNextChapter: () -> Unit,
    onSelectChapter: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val currentChapterIndex = chapters.indexOfLast { it.startPosition <= currentPosition }.coerceAtLeast(0)

    Surface(
        modifier = Modifier.width(760.dp).heightIn(max = 880.dp),
        shape = RoundedCornerShape(36.dp),
        color = Color(0xFF101114),
        tonalElevation = 12.dp,
    ) {
        Column(
            modifier = Modifier.padding(28.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Text("Chapters", style = MaterialTheme.typography.displaySmall, color = Color.White)
            if (chapters.isEmpty()) {
                Text(
                    "No chapter markers for this item.",
                    style = MaterialTheme.typography.titleLarge,
                    color = Color.White.copy(alpha = 0.75f),
                )
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = onPreviousChapter, modifier = Modifier.height(64.dp)) {
                        Text("Previous Chapter", style = MaterialTheme.typography.titleMedium)
                    }
                    Button(onClick = onNextChapter, modifier = Modifier.height(64.dp)) {
                        Text("Next Chapter", style = MaterialTheme.typography.titleMedium)
                    }
                }
                Column(
                    modifier = Modifier.heightIn(max = 560.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    chapters.forEachIndexed { index, chapter ->
                        Surface(
                            onClick = { onSelectChapter(index) },
                            shape = RoundedCornerShape(24.dp),
                            color =
                                if (index == currentChapterIndex) {
                                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                                } else {
                                    Color.White.copy(alpha = 0.06f)
                                },
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 18.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        chapter.name ?: "Chapter ${index + 1}",
                                        style = MaterialTheme.typography.titleLarge,
                                        color = Color.White,
                                    )
                                    Text(
                                        formatTime(chapter.startPosition),
                                        style = MaterialTheme.typography.titleMedium,
                                        color = Color.White.copy(alpha = 0.7f),
                                    )
                                }
                                if (index == currentChapterIndex) {
                                    Text(
                                        "Current",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = Color(0xFF4FC3F7),
                                    )
                                }
                            }
                        }
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(onClick = onDismiss) { Text("Close") }
            }
        }
    }
}

@Composable
internal fun TrackSelectionDialogContent(
    title: String,
    player: Player,
    trackType: @C.TrackType Int,
    onTrackSelected: (Int) -> Unit,
    onDismiss: () -> Unit,
    onSearchSubtitles: (() -> Unit)? = null,
    visualSubtitlesEnabled: Boolean = true,
    /** Extra out-of-band tracks displayed after the Media3 tracks (e.g. streaming ASS). */
    extraTrackNames: List<String> = emptyList(),
    /** Index within [extraTrackNames] of the currently-active extra track, or -1 if none. */
    extraSelectedIndex: Int = -1,
    /** Invoked when the user picks one of [extraTrackNames]. */
    onExtraTrackSelected: (Int) -> Unit = {},
    mediaStreams: List<SpatialFinMediaStream> = emptyList(),
    /** Audio stream Jellyfin says it is delivering, for the server-side list. */
    activeAudioStreamIndex: Int? = null,
    /** Re-requests the item from the server with a different `AudioStreamIndex`. */
    onAudioStreamSelected: ((Int) -> Unit)? = null,
    /** When true (e.g. Split A/V video master with disabled local audio), list all Jellyfin audio tracks. */
    forceServerSideAudio: Boolean = false,
    /** Shown only for flat/curved stereo 3D video (`currentStereoMode != "mono" && !immersiveProjection`). */
    showStereoDepthControl: Boolean = false,
    stereoDepthStep: Int = StereoSubtitleDepthPolicy.DEFAULT_STEP,
    onStereoDepthStepChange: ((Int) -> Unit)? = null,
    /** Shown only for 180°/360° immersive VR video. */
    showVrSubtitleControls: Boolean = false,
    vrFollowMode: VrSubtitleFollowMode = VrSubtitleFollowMode.FOLLOW_VIEW,
    onVrFollowModeChange: ((VrSubtitleFollowMode) -> Unit)? = null,
    onVrRecenterSubtitles: (() -> Unit)? = null,
) {
    var trackGroups by remember(player, trackType) {
        mutableStateOf(player.currentTracks.groups.filter { it.type == trackType && (trackType == C.TRACK_TYPE_TEXT || it.isSupported) })
    }
    DisposableEffect(player, trackType) {
        val listener = object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) {
                trackGroups = tracks.groups.filter { it.type == trackType && (trackType == C.TRACK_TYPE_TEXT || it.isSupported) }
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }
    // While the server transcodes it delivers one audio track out of many, so
    // the player's track selector has nothing to switch between and the choice
    // must be sent back to Jellyfin instead. See serverSideAudioTracks.
    val serverAudioTracks = remember(trackGroups, mediaStreams, activeAudioStreamIndex, trackType, forceServerSideAudio) {
        if (trackType != C.TRACK_TYPE_AUDIO || onAudioStreamSelected == null) {
            emptyList()
        } else {
            serverSideAudioTracks(
                audioTrackGroups = trackGroups,
                mediaStreams = mediaStreams,
                activeStreamIndex = activeAudioStreamIndex,
                forceServerSide = forceServerSideAudio,
            )
        }
    }
    val trackNames = trackGroups.getTrackNames(mediaStreams)
    val mediaSelectedIndex = if (trackType == C.TRACK_TYPE_TEXT && !visualSubtitlesEnabled) {
        -1
    } else {
        trackGroups.indexOfFirst { it.isSelected }
    }
    // Only one selection across both lists is active at a time. If an extra track is
    // selected, suppress Media3's own highlight so the radio buttons are mutually exclusive.
    val effectiveMediaSelected = if (extraSelectedIndex >= 0) -1 else mediaSelectedIndex
    val noneSelected = effectiveMediaSelected == -1 && extraSelectedIndex == -1
    val rowIcon = if (trackType == C.TRACK_TYPE_TEXT) CoreR.drawable.ic_closed_caption else CoreR.drawable.ic_speaker
    val sheetSubtitle = if (trackType == C.TRACK_TYPE_TEXT) "Subtitle track" else "Audio track"

    XrGlassSheet(
        title = title,
        subtitle = sheetSubtitle,
        onDismiss = onDismiss,
        width = 600.dp,
    ) {
        Spacer(Modifier.height(8.dp))
        Column(
            modifier = Modifier
                .height(400.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            if (serverAudioTracks.isNotEmpty()) {
                serverAudioTracks.forEach { track ->
                    XrOptionRow(
                        title = track.label,
                        icon = rowIcon,
                        selected = track.isSelected,
                        onClick = { onAudioStreamSelected?.invoke(track.streamIndex); onDismiss() },
                    )
                }
            } else {
                // "None" is meaningless for audio — there is always a track playing,
                // and disabling audio outright is not something this sheet offers.
                if (trackType == C.TRACK_TYPE_TEXT) {
                    XrOptionRow(
                        title = stringResource(LocalR.string.none),
                        icon = rowIcon,
                        selected = noneSelected,
                        onClick = { onTrackSelected(-1); onDismiss() },
                    )
                }
                trackNames.forEachIndexed { index, name ->
                    XrOptionRow(
                        title = name,
                        icon = rowIcon,
                        selected = index == effectiveMediaSelected,
                        onClick = { onTrackSelected(index); onDismiss() },
                    )
                }
            }
            extraTrackNames.forEachIndexed { index, name ->
                XrOptionRow(
                    title = name,
                    icon = rowIcon,
                    selected = index == extraSelectedIndex,
                    onClick = { onExtraTrackSelected(index); onDismiss() },
                )
            }
            if (trackType == C.TRACK_TYPE_TEXT && showStereoDepthControl && onStereoDepthStepChange != null) {
                Spacer(Modifier.height(16.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "3D Subtitle Depth",
                            style = MaterialTheme.typography.titleMedium,
                            color = Color.White,
                        )
                        Text(
                            text = "${StereoSubtitleDepthPolicy.stepLabel(stereoDepthStep)} ($stereoDepthStep/${StereoSubtitleDepthPolicy.MAX_STEP})",
                            style = MaterialTheme.typography.labelLarge,
                            color = Color(0xFF4FC3F7),
                        )
                    }
                    @OptIn(ExperimentalMaterial3Api::class)
                    run {
                        val maxStepF = StereoSubtitleDepthPolicy.MAX_STEP.toFloat()
                        val normalizedStep = (stereoDepthStep / maxStepF).coerceIn(0f, 1f)
                        val depthSliderState = rememberSliderState(
                            value = normalizedStep,
                            steps = StereoSubtitleDepthPolicy.MAX_STEP - StereoSubtitleDepthPolicy.MIN_STEP - 1,
                        )
                        if (!depthSliderState.isDragging) {
                            depthSliderState.value = normalizedStep
                        }
                        Slider(
                            state = depthSliderState,
                            onValueChange = { raw ->
                                depthSliderState.value = raw
                                val step = kotlin.math.round(raw * maxStepF).toInt()
                                    .coerceIn(StereoSubtitleDepthPolicy.MIN_STEP, StereoSubtitleDepthPolicy.MAX_STEP)
                                if (step != stereoDepthStep) onStereoDepthStepChange(step)
                            },
                        )
                    }
                }
            }
            if (trackType == C.TRACK_TYPE_TEXT && showVrSubtitleControls) {
                Spacer(Modifier.height(16.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "VR Subtitle Placement",
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        val isFollow = vrFollowMode == VrSubtitleFollowMode.FOLLOW_VIEW
                        if (isFollow) {
                            Button(
                                onClick = { onVrFollowModeChange?.invoke(VrSubtitleFollowMode.FOLLOW_VIEW) },
                                modifier = Modifier.weight(1f),
                            ) { Text("Follow View") }
                            OutlinedButton(
                                onClick = { onVrFollowModeChange?.invoke(VrSubtitleFollowMode.FIXED_FORWARD) },
                                modifier = Modifier.weight(1f),
                            ) { Text("Fixed Forward") }
                        } else {
                            OutlinedButton(
                                onClick = { onVrFollowModeChange?.invoke(VrSubtitleFollowMode.FOLLOW_VIEW) },
                                modifier = Modifier.weight(1f),
                            ) { Text("Follow View") }
                            Button(
                                onClick = { onVrFollowModeChange?.invoke(VrSubtitleFollowMode.FIXED_FORWARD) },
                                modifier = Modifier.weight(1f),
                            ) { Text("Fixed Forward") }
                        }
                    }
                    if (onVrRecenterSubtitles != null) {
                        OutlinedButton(
                            onClick = onVrRecenterSubtitles,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Recenter Subtitles")
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        if (trackType == C.TRACK_TYPE_TEXT && onSearchSubtitles != null) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
                TextButton(onClick = {
                    onDismiss()
                    onSearchSubtitles()
                }) {
                    Text("SEARCH SUBTITLES", style = MaterialTheme.typography.labelLarge, color = Color(0xFF4FC3F7))
                }
            }
        }
    }
}

@Composable
internal fun SpeedDialogContent(
    currentSpeed: Float,
    onSpeedSelected: (Float) -> Unit,
    onDismiss: () -> Unit,
) {
    val speeds = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
    XrGlassSheet(
        title = stringResource(LocalR.string.select_playback_speed),
        subtitle = "Playback speed",
        onDismiss = onDismiss,
        width = 440.dp,
    ) {
        Spacer(Modifier.height(8.dp))
        Column {
            speeds.forEach { speed ->
                XrOptionRow(
                    title = if (speed == 1f) "Normal (1x)" else "${speed}x",
                    icon = CoreR.drawable.ic_gauge,
                    selected = currentSpeed == speed,
                    onClick = { onSpeedSelected(speed); onDismiss() },
                )
            }
        }
    }
}

@Composable
internal fun ProjectionDialogContent(
    currentProjection: String,
    onProjectionSelected: (String) -> Unit,
    onRecenter: () -> Unit,
    onDismiss: () -> Unit,
    wallPinned: Boolean = false,
    wallPinStatus: String? = null,
    onToggleWallPin: () -> Unit = {},
    curvedScreenEnabled: Boolean = false,
    onToggleCurvedScreen: () -> Unit = {},
    currentCurvePreset: XrScreenCurvePreset = if (curvedScreenEnabled) XrScreenCurvePreset.CINEMA else XrScreenCurvePreset.FLAT,
    onSelectCurvePreset: ((XrScreenCurvePreset) -> Unit)? = null,
    matteCropMode: XrMatteCropMode = XrMatteCropMode.AUTO,
    detectedMatteCrop: NormalizedCropRect = NormalizedCropRect.NONE,
    isScanningMatteCrop: Boolean = false,
    rawDisplayAspectRatio: Float = 16f / 9f,
    isDrmProtected: Boolean = false,
    onSelectMatteCropMode: ((XrMatteCropMode) -> Unit)? = null,
) {
    XrGlassSheet(
        title = "Projection",
        subtitle = "Immersive 180° / 360° video & screen geometry",
        onDismiss = onDismiss,
        width = 500.dp,
    ) {
        Spacer(Modifier.height(8.dp))
        Column(
            modifier = Modifier
                .heightIn(max = 460.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            XrOptionRow(
                title = XrScreenCurvePreset.FLAT.title,
                subtitle = XrScreenCurvePreset.FLAT.subtitle,
                icon = CoreR.drawable.ic_curved_screen,
                selected = currentProjection == ProjectionModeDetector.PROJECTION_FLAT &&
                    (currentCurvePreset == XrScreenCurvePreset.FLAT || wallPinned),
                onClick = {
                    onProjectionSelected(ProjectionModeDetector.PROJECTION_FLAT)
                    if (onSelectCurvePreset != null) {
                        onSelectCurvePreset(XrScreenCurvePreset.FLAT)
                    } else if (curvedScreenEnabled) {
                        onToggleCurvedScreen()
                    }
                    onDismiss()
                },
            )
            if (!isImmersiveProjection(currentProjection)) {
                listOf(
                    XrScreenCurvePreset.SUBTLE,
                    XrScreenCurvePreset.CINEMA,
                    XrScreenCurvePreset.DEEP,
                ).forEach { preset ->
                    XrOptionRow(
                        title = preset.title,
                        subtitle = if (wallPinned) {
                            "Unavailable while pinned to a wall"
                        } else {
                            preset.subtitle
                        },
                        icon = CoreR.drawable.ic_curved_screen,
                        selected = !wallPinned &&
                            currentProjection == ProjectionModeDetector.PROJECTION_FLAT &&
                            currentCurvePreset == preset,
                        onClick = {
                            if (!wallPinned) {
                                onProjectionSelected(ProjectionModeDetector.PROJECTION_FLAT)
                                if (onSelectCurvePreset != null) {
                                    onSelectCurvePreset(preset)
                                } else if (!curvedScreenEnabled) {
                                    onToggleCurvedScreen()
                                }
                                onDismiss()
                            }
                        },
                    )
                }
            }
            XrOptionRow(
                title = "180° · VR180",
                subtitle = "Front hemisphere",
                icon = CoreR.drawable.ic_globe,
                selected = currentProjection == ProjectionModeDetector.PROJECTION_180,
                onClick = {
                    onProjectionSelected(ProjectionModeDetector.PROJECTION_180)
                    onDismiss()
                },
            )
            XrOptionRow(
                title = "360° · VR360",
                subtitle = "Full sphere",
                icon = CoreR.drawable.ic_globe,
                selected = currentProjection == ProjectionModeDetector.PROJECTION_360,
                onClick = {
                    onProjectionSelected(ProjectionModeDetector.PROJECTION_360)
                    onDismiss()
                },
            )
            if (isImmersiveProjection(currentProjection)) {
                XrOptionRow(
                    title = "Recenter view",
                    subtitle = "Re-anchor the sphere to your head",
                    icon = CoreR.drawable.ic_rotate_ccw,
                    onClick = {
                        onRecenter()
                        onDismiss()
                    },
                )
            } else {
                // Flat panel only: world-lock the screen onto a real wall. The wall's
                // orientation is inherited automatically, so a side wall faces into the room.
                XrOptionRow(
                    title = if (wallPinned) "Unpin from wall" else "Pin to wall",
                    subtitle = wallPinStatus
                        ?: if (wallPinned) "Anchored to a real wall" else "Anchor the screen to a wall",
                    icon = CoreR.drawable.ic_curved_screen,
                    selected = wallPinned,
                    // Stay open so the search/anchor status stays visible.
                    onClick = { onToggleWallPin() },
                )
                if (onSelectMatteCropMode != null) {
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = "BLACK-BAR REMOVAL",
                        style = MaterialTheme.typography.labelLarge,
                        color = Color(0xFF4FC3F7),
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                    Text(
                        text = "Trims baked-in letterbox & pillarbox bars without zooming or changing aspect ratio.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White.copy(alpha = 0.7f),
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                    )
                    val autoSubtitle = when {
                        isDrmProtected -> "Unavailable on DRM streams — pick a manual preset below"
                        isScanningMatteCrop -> "Scanning video for baked-in black bars…"
                        detectedMatteCrop.isActive -> {
                            val activeRatio = detectedMatteCrop.effectiveAspectRatio(rawDisplayAspectRatio)
                            "Active · trimmed to ${formatAspectRatioLabel(activeRatio)}"
                        }
                        else -> "No baked-in black bars detected"
                    }
                    XrMatteCropMode.entries.forEach { mode ->
                        val rowSubtitle = if (mode == XrMatteCropMode.AUTO) autoSubtitle else mode.subtitle
                        XrOptionRow(
                            title = mode.title,
                            subtitle = rowSubtitle,
                            icon = CoreR.drawable.ic_projection_screen,
                            selected = matteCropMode == mode,
                            onClick = {
                                onSelectMatteCropMode(mode)
                                onDismiss()
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun QualityDialogContent(
    currentMaxBitrate: Long,
    transcodeReason: String? = null,
    onQualitySelected: (Long) -> Unit,
    onDismiss: () -> Unit,
    statsForNerdsEnabled: Boolean = false,
    onToggleStatsForNerds: (() -> Unit)? = null,
) {
    val currentOption = QualityOption.fromBps(currentMaxBitrate)
    XrGlassSheet(
        title = "Quality",
        subtitle = "Streaming resolution & bitrate",
        onDismiss = onDismiss,
        width = 480.dp,
    ) {
        Spacer(Modifier.height(8.dp))
        if (transcodeReason != null) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            ) {
                Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        painter = painterResource(CoreR.drawable.ic_info),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = transcodeReason,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White.copy(alpha = 0.9f),
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
        }
        Column(
            modifier = Modifier
                .heightIn(max = 440.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            QualityOption.entries.forEach { option ->
                XrOptionRow(
                    title = stringResource(option.labelRes),
                    icon = CoreR.drawable.ic_gauge,
                    selected = currentOption == option,
                    onClick = { onQualitySelected(option.bps); onDismiss() },
                )
            }
            if (onToggleStatsForNerds != null) {
                XrOptionRow(
                    title = "Stats for Nerds",
                    subtitle = if (statsForNerdsEnabled) {
                        "Hide real-time playback diagnostics HUD"
                    } else {
                        "Show codec, HDR, frame-drop, and A/V sync HUD"
                    },
                    icon = CoreR.drawable.ic_info,
                    selected = statsForNerdsEnabled,
                    onClick = {
                        onToggleStatsForNerds()
                        onDismiss()
                    },
                )
            }
        }
    }
}

@Composable
fun SyncOffsetDialogContent(
    subtitleOffsetMs: Long,
    onAdjustSubtitleOffsetMs: (Long) -> Unit,
    onResetSubtitleOffset: () -> Unit,
    audioOffsetMs: Long,
    onAdjustAudioOffsetMs: (Long) -> Unit,
    onResetAudioOffset: () -> Unit,
    isPositiveAudioDelayBypassedByPassthrough: Boolean = false,
    showPassthroughControls: Boolean = false,
    passthroughOpacity: Float = 0f,
    onPassthroughOpacityChange: (Float) -> Unit = {},
    theaterSnapshot: TheaterSessionSnapshot? = null,
    onEmitTheaterEvent: (TheaterClientEvent) -> Unit = { SplitAvTheaterBridge.emitClientEvent(it) },
    onTriggerAutoSync: (() -> Unit)? = null,
    autoSyncDisabledReason: String? = null,
    onDismiss: () -> Unit,
) {
    val theaterActive = theaterSnapshot?.active == true
    val subtitleHeader = if (theaterActive) {
        "Theater Audio room sync & subtitles"
    } else {
        "Session-ephemeral timing offsets"
    }
    XrGlassSheet(
        title = "A/V & Subtitle Sync",
        subtitle = subtitleHeader,
        onDismiss = onDismiss,
        width = 560.dp,
        responsive = true,
    ) {
        Spacer(Modifier.height(8.dp))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 520.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Subtitle Offset",
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White,
                    )
                    Text(
                        text = formatSignedMs(subtitleOffsetMs),
                        style = MaterialTheme.typography.titleMedium,
                        color = Color(0xFF4FC3F7),
                    )
                }
                Text(
                    text = "Positive values delay subtitles; negative values show them earlier.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = 0.7f),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = { onAdjustSubtitleOffsetMs(-500L) },
                        modifier = Modifier.weight(1f),
                    ) { Text("-500ms") }
                    OutlinedButton(
                        onClick = { onAdjustSubtitleOffsetMs(-100L) },
                        modifier = Modifier.weight(1f),
                    ) { Text("-100ms") }
                    Button(
                        onClick = onResetSubtitleOffset,
                        modifier = Modifier.weight(1f),
                    ) { Text("0ms") }
                    OutlinedButton(
                        onClick = { onAdjustSubtitleOffsetMs(100L) },
                        modifier = Modifier.weight(1f),
                    ) { Text("+100ms") }
                    OutlinedButton(
                        onClick = { onAdjustSubtitleOffsetMs(500L) },
                        modifier = Modifier.weight(1f),
                    ) { Text("+500ms") }
                }
            }

            if (theaterActive && theaterSnapshot != null) {
                val telemetry = theaterSnapshot.telemetry
                val serverDelayUs = (telemetry.effectiveHwDelayUs ?: 0L).coerceIn(0L, 500_000L)
                var localDelayUs by remember(theaterSnapshot.sessionId, serverDelayUs) {
                    mutableStateOf(serverDelayUs)
                }
                val roomName = theaterSnapshot.serverName?.takeIf { it.isNotBlank() } ?: "Room"
                val formatLabel = formatTheaterModeAndCodec(
                    rendererMode = telemetry.rendererMode,
                    bitstreamCodec = telemetry.bitstreamCodec,
                    codecActive = telemetry.codecActive,
                )
                val provenanceLabel = formatDelayProvenanceLabel(telemetry.hwDelaySource)

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Theater Audio Sync",
                            style = MaterialTheme.typography.titleMedium,
                            color = Color.White,
                        )
                        Text(
                            text = "${localDelayUs / 1_000L} ms ($provenanceLabel)",
                            style = MaterialTheme.typography.titleMedium,
                            color = Color(0xFF4FC3F7),
                        )
                    }
                    Text(
                        text = "$formatLabel · Audio earlier increases delay compensation; Audio later decreases it.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White.copy(alpha = 0.7f),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = {
                                val next = (localDelayUs - 100_000L).coerceIn(0L, 500_000L)
                                localDelayUs = next
                                onEmitTheaterEvent(TheaterClientEvent.AdjustTheaterSyncDelay(next, persist = false))
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("-100ms") }
                        OutlinedButton(
                            onClick = {
                                val next = (localDelayUs - 25_000L).coerceIn(0L, 500_000L)
                                localDelayUs = next
                                onEmitTheaterEvent(TheaterClientEvent.AdjustTheaterSyncDelay(next, persist = false))
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("-25ms") }
                        OutlinedButton(
                            onClick = {
                                val next = (localDelayUs + 25_000L).coerceIn(0L, 500_000L)
                                localDelayUs = next
                                onEmitTheaterEvent(TheaterClientEvent.AdjustTheaterSyncDelay(next, persist = false))
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("+25ms") }
                        OutlinedButton(
                            onClick = {
                                val next = (localDelayUs + 100_000L).coerceIn(0L, 500_000L)
                                localDelayUs = next
                                onEmitTheaterEvent(TheaterClientEvent.AdjustTheaterSyncDelay(next, persist = false))
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("+100ms") }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = {
                                onEmitTheaterEvent(
                                    TheaterClientEvent.AdjustTheaterSyncDelay(
                                        delayUs = localDelayUs,
                                        persist = true,
                                        source = "manual",
                                    ),
                                )
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Save for $roomName", maxLines = 1)
                        }
                        OutlinedButton(
                            onClick = {
                                onEmitTheaterEvent(TheaterClientEvent.ResetTheaterSyncDelays(key = null))
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Reset Learned", maxLines = 1)
                        }
                    }

                    if (onTriggerAutoSync != null || autoSyncDisabledReason != null) {
                        val canAutoSync = onTriggerAutoSync != null && autoSyncDisabledReason == null
                        Button(
                            onClick = {
                                onDismiss()
                                onTriggerAutoSync?.invoke()
                            },
                            enabled = canAutoSync,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Auto-Sync Audio")
                        }
                        if (autoSyncDisabledReason != null) {
                            Text(
                                text = autoSyncDisabledReason,
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFFFFB74D),
                            )
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val displayOffsetMs = theaterSnapshot.clientDisplayOffsetMs.coerceIn(-300, 300)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Device Display Offset",
                            style = MaterialTheme.typography.titleMedium,
                            color = Color.White,
                        )
                        Text(
                            text = formatSignedMs(displayOffsetMs.toLong()),
                            style = MaterialTheme.typography.titleMedium,
                            color = Color(0xFF4FC3F7),
                        )
                    }
                    Text(
                        text = "Compensates for this screen's video delay without modifying room speaker delays.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White.copy(alpha = 0.7f),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = {
                                onEmitTheaterEvent(
                                    TheaterClientEvent.SetClientDisplayOffset((displayOffsetMs - 50).coerceIn(-300, 300)),
                                )
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("-50ms") }
                        OutlinedButton(
                            onClick = {
                                onEmitTheaterEvent(
                                    TheaterClientEvent.SetClientDisplayOffset((displayOffsetMs - 10).coerceIn(-300, 300)),
                                )
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("-10ms") }
                        Button(
                            onClick = {
                                onEmitTheaterEvent(TheaterClientEvent.SetClientDisplayOffset(0))
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("0ms") }
                        OutlinedButton(
                            onClick = {
                                onEmitTheaterEvent(
                                    TheaterClientEvent.SetClientDisplayOffset((displayOffsetMs + 10).coerceIn(-300, 300)),
                                )
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("+10ms") }
                        OutlinedButton(
                            onClick = {
                                onEmitTheaterEvent(
                                    TheaterClientEvent.SetClientDisplayOffset((displayOffsetMs + 50).coerceIn(-300, 300)),
                                )
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("+50ms") }
                    }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Audio Delay",
                            style = MaterialTheme.typography.titleMedium,
                            color = Color.White,
                        )
                        Text(
                            text = formatSignedMs(audioOffsetMs),
                            style = MaterialTheme.typography.titleMedium,
                            color = Color(0xFF4FC3F7),
                        )
                    }
                    Text(
                        text = "Negative values advance audio (for Bluetooth / AVR lag); positive values delay PCM audio.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White.copy(alpha = 0.7f),
                    )
                    if (isPositiveAudioDelayBypassedByPassthrough) {
                        Text(
                            text = "Positive audio delay requires decoded PCM audio (inactive during HDMI bitstream passthrough).",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFFFFB74D),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = { onAdjustAudioOffsetMs(-250L) },
                            modifier = Modifier.weight(1f),
                        ) { Text("-250ms") }
                        OutlinedButton(
                            onClick = { onAdjustAudioOffsetMs(-50L) },
                            modifier = Modifier.weight(1f),
                        ) { Text("-50ms") }
                        Button(
                            onClick = onResetAudioOffset,
                            modifier = Modifier.weight(1f),
                        ) { Text("0ms") }
                        OutlinedButton(
                            onClick = { onAdjustAudioOffsetMs(50L) },
                            modifier = Modifier.weight(1f),
                        ) { Text("+50ms") }
                        OutlinedButton(
                            onClick = { onAdjustAudioOffsetMs(250L) },
                            modifier = Modifier.weight(1f),
                        ) { Text("+250ms") }
                    }
                }
            }

            if (showPassthroughControls) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "XR Passthrough Dimming",
                            style = MaterialTheme.typography.titleMedium,
                            color = Color.White,
                        )
                        Text(
                            text = XrPassthroughController.formatPercentLabel(passthroughOpacity),
                            style = MaterialTheme.typography.titleMedium,
                            color = Color(0xFF4FC3F7),
                        )
                    }
                    @OptIn(ExperimentalMaterial3Api::class)
                    run {
                        val clampedOpacity = XrPassthroughController.clampOpacity(passthroughOpacity)
                        val opacitySliderState = rememberSliderState(value = clampedOpacity)
                        if (!opacitySliderState.isDragging) opacitySliderState.value = clampedOpacity
                        Slider(
                            state = opacitySliderState,
                            onValueChange = {
                                val clamped = XrPassthroughController.clampOpacity(it)
                                opacitySliderState.value = clamped
                                onPassthroughOpacityChange(clamped)
                            },
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        XrPassthroughController.POPOVER_PRESETS.forEach { preset ->
                            OutlinedButton(
                                onClick = { onPassthroughOpacityChange(preset) },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("${(preset * 100).toInt()}%")
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

internal fun formatTheaterModeAndCodec(
    rendererMode: String?,
    bitstreamCodec: String?,
    codecActive: String?,
): String {
    val isBitstream = rendererMode == "hdmi_bitstream"
    val rawCodec = (bitstreamCodec ?: codecActive).orEmpty().lowercase()
    val prettyCodec = when {
        rawCodec.contains("truehd") -> "TrueHD"
        rawCodec.contains("eac3") || rawCodec.contains("e-ac-3") -> "Dolby Digital+"
        rawCodec.contains("ac3") -> "Dolby Digital"
        rawCodec.contains("dts") -> "DTS"
        rawCodec.isNotBlank() -> rawCodec.uppercase()
        else -> ""
    }
    return if (isBitstream) {
        if (prettyCodec.isNotBlank()) "$prettyCodec Bitstream" else "HDMI Bitstream"
    } else {
        if (prettyCodec.isNotBlank()) "LPCM ($prettyCodec)" else "LPCM"
    }
}

internal fun formatDelayProvenanceLabel(source: String?): String =
    when (source?.lowercase()) {
        "auto_sync" -> "Auto-Sync"
        "manual" -> "Manual"
        "chirp" -> "Chirp"
        "learned" -> "Learned"
        else -> "Default"
    }
