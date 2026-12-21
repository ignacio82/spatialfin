package dev.jdtech.jellyfin.player.xr

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import dev.jdtech.jellyfin.core.R as CoreR
import dev.jdtech.jellyfin.player.core.splitav.SplitAvTheaterBridge
import dev.jdtech.jellyfin.player.core.splitav.TheaterClientEvent
import dev.jdtech.jellyfin.player.core.splitav.TheaterHudHelpers
import dev.jdtech.jellyfin.player.core.splitav.TheaterSessionSnapshot
import dev.jdtech.jellyfin.player.local.presentation.PlayerViewModel

/**
 * Bottom playback cluster — the glass scrubber-and-transport panel that floats
 * below the cinema screen. Screen controls (size / passthrough / lock) live in
 * [StageControlsOrbiter] (top), track options in [TrackOptionsOrbiter] (left),
 * and cast / SyncPlay / voice in [SessionOrbiter] (right), so this surface
 * stays focused on title + seek + play/pause (cinema principle: screen first).
 *
 * Extracted from SpatialPlayerScreen.kt.
 */
@Composable
internal fun ControlPanelUI(
    player: Player,
    uiState: PlayerViewModel.UiState,
    isPlaying: Boolean,
    currentPosition: Long,
    duration: Long,
    isLocked: Boolean,
    spatialAudioAvailable: Boolean,
    onControlInputActiveChange: (Boolean) -> Unit,
    onChaptersClick: () -> Unit,
    onBackClick: () -> Unit,
    resetAutoHide: () -> Unit,
    showChaptersButton: Boolean = true,
    theaterSnapshot: TheaterSessionSnapshot? = null,
    onFoldBackToLocal: (() -> Unit)? = null,
    onTriggerAutoSync: (() -> Unit)? = null,
    onTogglePlayPause: (() -> Unit)? = null,
    onSeekBack: (() -> Unit)? = null,
    onSeekForward: (() -> Unit)? = null,
    onSeekTo: ((Long) -> Unit)? = null,
) {
    Surface(
        shape = RoundedCornerShape(48.dp),
        color = Color.Black.copy(alpha = 0.9f),
        tonalElevation = 4.dp,
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(onControlInputActiveChange) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    onControlInputActiveChange(true)
                    try {
                        waitForUpOrCancellation(pass = PointerEventPass.Initial)
                    } finally {
                        onControlInputActiveChange(false)
                    }
                }
            },
    ) {
        Column(modifier = Modifier.padding(60.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                IconButton(onClick = onBackClick, modifier = Modifier.size(100.dp)) {
                    Icon(
                        painter = painterResource(CoreR.drawable.ic_arrow_left),
                        contentDescription = "Back",
                        tint = Color.White,
                        modifier = Modifier.size(64.dp),
                    )
                }
                Spacer(Modifier.width(32.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = uiState.currentItemTitle,
                        style = MaterialTheme.typography.displayMedium,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = when {
                            isLocked -> "Controls & Screen Locked"
                            spatialAudioAvailable -> "Spatial Playback \u2022 Spatial Audio"
                            else -> "Spatial Playback"
                        },
                        style = MaterialTheme.typography.headlineMedium,
                        color = if (spatialAudioAvailable && !isLocked)
                            Color(0xFF4FC3F7).copy(alpha = 0.8f)
                        else
                            Color.White.copy(alpha = 0.6f),
                    )
                    uiState.currentPlaybackInfoLabel?.let { label ->
                        Spacer(Modifier.height(8.dp))
                        dev.jdtech.jellyfin.core.presentation.components.MetadataPill {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.bodyMedium,
                                color = Color.White.copy(alpha = 0.9f),
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            val isRecoveryUi = theaterSnapshot != null && (
                theaterSnapshot.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.RECOVERING ||
                theaterSnapshot.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.RECOVERY_PROMPT
            )
            if (isRecoveryUi && theaterSnapshot != null) {
                val roomName = theaterSnapshot.availableRooms.firstOrNull { it.isCurrent }?.roomName
                    ?: theaterSnapshot.serverName?.takeIf { it.isNotBlank() }
                    ?: "Theater"
                val message = theaterSnapshot.banner?.message?.takeIf { it.isNotBlank() }
                    ?: TheaterHudHelpers.formatFaultMessage(
                        stage = theaterSnapshot.telemetry.lastFaultStage,
                        code = theaterSnapshot.telemetry.lastFaultCode,
                        roomName = roomName,
                        deviceLabel = "Headset",
                    )
                val isRecoveringPhase =
                    theaterSnapshot.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.RECOVERING
                val remaining = theaterSnapshot.recoveryRemainingSeconds
                Spacer(Modifier.height(16.dp))
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = if (isRecoveringPhase) Color(0xE61E293B) else Color(0xE67F1D1D),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (isRecoveringPhase && remaining != null) {
                                "$message (${remaining}s)"
                            } else {
                                message
                            },
                            style = MaterialTheme.typography.headlineSmall,
                            color = Color.White,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (theaterSnapshot.canRetryRoom || isRecoveringPhase) {
                            TextButton(
                                onClick = {
                                    SplitAvTheaterBridge.emitClientEvent(TheaterClientEvent.ReconnectRequested)
                                    resetAutoHide()
                                },
                            ) {
                                Text(
                                    text = TheaterHudHelpers.retryButtonLabel(theaterSnapshot.phase, roomName),
                                    style = MaterialTheme.typography.headlineSmall,
                                    color = Color(0xFF4FC3F7),
                                )
                            }
                        }
                        TextButton(
                            onClick = {
                                SplitAvTheaterBridge.emitClientEvent(TheaterClientEvent.FoldBackRequested)
                                resetAutoHide()
                            },
                        ) {
                            Text(
                                text = TheaterHudHelpers.switchToLocalAudioLabel("Headset"),
                                style = MaterialTheme.typography.headlineSmall,
                                color = Color(0xFF81C784),
                            )
                        }
                    }
                }
            }

            val autoSyncStatus = theaterSnapshot?.autoSync
            if (!isRecoveryUi && autoSyncStatus != null &&
                autoSyncStatus.state != dev.jdtech.jellyfin.player.core.splitav.TheaterAutoSyncState.IDLE
            ) {
                val pillBg = when (autoSyncStatus.state) {
                    dev.jdtech.jellyfin.player.core.splitav.TheaterAutoSyncState.SUCCEEDED -> Color(0xE6143D2B)
                    dev.jdtech.jellyfin.player.core.splitav.TheaterAutoSyncState.FAILED -> Color(0xE67F1D1D)
                    else -> Color(0xE61E293B)
                }
                Spacer(Modifier.height(14.dp))
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = pillBg,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = autoSyncStatus.message ?: "Auto-Sync",
                            style = MaterialTheme.typography.headlineSmall,
                            color = Color.White,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (autoSyncStatus.canUndo) {
                            TextButton(
                                onClick = {
                                    SplitAvTheaterBridge.emitClientEvent(TheaterClientEvent.UndoAutoSyncRequested)
                                    resetAutoHide()
                                },
                            ) {
                                Text(
                                    text = "Undo",
                                    style = MaterialTheme.typography.headlineSmall,
                                    color = Color(0xFF4FC3F7),
                                )
                            }
                        }
                    }
                }
            }

            if (theaterSnapshot != null && !isRecoveryUi && (theaterSnapshot.active || theaterSnapshot.availableRooms.isNotEmpty()) && !isLocked) {
                var roomPickerExpanded by remember { mutableStateOf(false) }
                Spacer(Modifier.height(16.dp))
                val activeRoomName = if (theaterSnapshot.active) {
                    theaterSnapshot.availableRooms.firstOrNull { it.isCurrent }?.roomName
                        ?: theaterSnapshot.serverName?.takeIf { it.isNotBlank() }
                        ?: "Theater"
                } else {
                    "This Device"
                }
                val atmosBadge = if (theaterSnapshot.active) {
                    TheaterHudHelpers.formatAtmosBadge(theaterSnapshot.telemetry)
                } else {
                    null
                }
                val decodeLabel = theaterSnapshot.telemetry.activeDecodeChain
                    ?: theaterSnapshot.serverName
                    ?: "Theater Audio"
                val nextUpmix = TheaterHudHelpers.nextUpmixMode(theaterSnapshot.upmixMode)
                val upmixLabel = TheaterHudHelpers.upmixModeLabel(theaterSnapshot.upmixMode)
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = Color.White.copy(alpha = 0.08f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(18.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (theaterSnapshot.availableRooms.isNotEmpty()) {
                                Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = if (roomPickerExpanded || theaterSnapshot.active) {
                                        Color(0xFF4FC3F7).copy(alpha = 0.2f)
                                    } else {
                                        Color.White.copy(alpha = 0.12f)
                                    },
                                ) {
                                    TextButton(
                                        onClick = {
                                            roomPickerExpanded = !roomPickerExpanded
                                            resetAutoHide()
                                        },
                                    ) {
                                        Text(
                                            text = "Room: $activeRoomName \u25BE",
                                            style = MaterialTheme.typography.headlineSmall,
                                            color = if (theaterSnapshot.active) Color(0xFF4FC3F7) else Color.White,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                    }
                                }
                            }
                            if (theaterSnapshot.active) {
                                if (atmosBadge != null) {
                                    val isFallback = theaterSnapshot.telemetry.fallbackActive
                                    Surface(
                                        shape = RoundedCornerShape(14.dp),
                                        color = if (isFallback) {
                                            Color(0xFFFFB74D).copy(alpha = 0.22f)
                                        } else {
                                            Color(0xFF4FC3F7).copy(alpha = 0.22f)
                                        },
                                    ) {
                                        Text(
                                            text = atmosBadge,
                                            style = MaterialTheme.typography.titleLarge,
                                            color = if (isFallback) Color(0xFFFFB74D) else Color(0xFF4FC3F7),
                                            fontWeight = FontWeight.SemiBold,
                                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                                        )
                                    }
                                } else {
                                    Text(
                                        text = decodeLabel,
                                        style = MaterialTheme.typography.headlineSmall,
                                        color = Color(0xFF4FC3F7),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                TextButton(
                                    onClick = {
                                        SplitAvTheaterBridge.emitClientEvent(
                                            TheaterClientEvent.SetEqBypass(!theaterSnapshot.eqBypass),
                                        )
                                        resetAutoHide()
                                    },
                                ) {
                                    Text(
                                        text = if (theaterSnapshot.eqBypass) "EQ: Bypass" else "EQ: On",
                                        style = MaterialTheme.typography.headlineSmall,
                                        color = if (theaterSnapshot.eqBypass) Color(0xFFFFB74D) else Color.White,
                                    )
                                }
                                TextButton(
                                    onClick = {
                                        SplitAvTheaterBridge.emitClientEvent(
                                            TheaterClientEvent.SetUpmixMode(nextUpmix),
                                        )
                                        resetAutoHide()
                                    },
                                ) {
                                    Text(
                                        text = upmixLabel,
                                        style = MaterialTheme.typography.headlineSmall,
                                        color = Color.White,
                                    )
                                }
                                if (theaterSnapshot.liveAutoSyncSupported && onTriggerAutoSync != null) {
                                    val syncBusy = theaterSnapshot.autoSync.state.isInProgress
                                    TextButton(
                                        enabled = !syncBusy,
                                        onClick = {
                                            onTriggerAutoSync()
                                            resetAutoHide()
                                        },
                                    ) {
                                        Text(
                                            text = if (syncBusy) "Syncing…" else "Auto-Sync",
                                            style = MaterialTheme.typography.headlineSmall,
                                            color = if (syncBusy) Color.White.copy(alpha = 0.5f) else Color(0xFF4FC3F7),
                                        )
                                    }
                                }
                                when (theaterSnapshot.telemetry.volumeControl) {
                                    "hardware_fixed" -> {
                                        Surface(
                                            color = Color.White.copy(alpha = 0.08f),
                                            shape = RoundedCornerShape(10.dp),
                                        ) {
                                            Text(
                                                text = TheaterHudHelpers.formatVolumeControlLabel(
                                                    volumeControl = theaterSnapshot.telemetry.volumeControl,
                                                    masterVolume = theaterSnapshot.masterVolume,
                                                    muted = theaterSnapshot.muted,
                                                ),
                                                style = MaterialTheme.typography.headlineSmall,
                                                color = Color.White.copy(alpha = 0.85f),
                                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                            )
                                        }
                                    }
                                    "cec" -> {
                                        Text(
                                            text = "HDMI-CEC Volume",
                                            style = MaterialTheme.typography.headlineSmall,
                                            color = Color.White.copy(alpha = 0.8f),
                                        )
                                        TextButton(
                                            onClick = {
                                                SplitAvTheaterBridge.emitClientEvent(
                                                    TheaterClientEvent.CecVolumeStep("volume_down"),
                                                )
                                                resetAutoHide()
                                            },
                                        ) {
                                            Text("Vol \u2212", style = MaterialTheme.typography.headlineSmall, color = Color.White)
                                        }
                                        TextButton(
                                            onClick = {
                                                SplitAvTheaterBridge.emitClientEvent(
                                                    TheaterClientEvent.CecVolumeStep("volume_up"),
                                                )
                                                resetAutoHide()
                                            },
                                        ) {
                                            Text("Vol +", style = MaterialTheme.typography.headlineSmall, color = Color.White)
                                        }
                                        TextButton(
                                            onClick = {
                                                SplitAvTheaterBridge.emitClientEvent(
                                                    TheaterClientEvent.CecVolumeStep("mute_toggle"),
                                                )
                                                resetAutoHide()
                                            },
                                        ) {
                                            Text("Mute", style = MaterialTheme.typography.headlineSmall, color = Color.White)
                                        }
                                    }
                                    else -> {
                                        TextButton(
                                            onClick = {
                                                SplitAvTheaterBridge.emitClientEvent(
                                                    TheaterClientEvent.SetMuted(!theaterSnapshot.muted),
                                                )
                                                resetAutoHide()
                                            },
                                        ) {
                                            Text(
                                                text = TheaterHudHelpers.formatVolumeControlLabel(
                                                    volumeControl = theaterSnapshot.telemetry.volumeControl,
                                                    masterVolume = theaterSnapshot.masterVolume,
                                                    muted = theaterSnapshot.muted,
                                                ),
                                                style = MaterialTheme.typography.headlineSmall,
                                                color = Color.White,
                                            )
                                        }
                                    }
                                }
                                if (XrLcrScreenLockPolicy.hasLcrStage(theaterSnapshot.roomGeometry)) {
                                    TextButton(
                                        onClick = {
                                            SplitAvTheaterBridge.emitClientEvent(
                                                TheaterClientEvent.SetLcrScreenLockPref(!theaterSnapshot.lcrScreenLockEnabled),
                                            )
                                            resetAutoHide()
                                        },
                                    ) {
                                        Text(
                                            text = if (theaterSnapshot.lcrScreenLockEnabled) {
                                                "Screen Locked to Room LCR"
                                            } else {
                                                "Free Screen Placement"
                                            },
                                            style = MaterialTheme.typography.headlineSmall,
                                            color = if (theaterSnapshot.lcrScreenLockEnabled) {
                                                Color(0xFF4FC3F7)
                                            } else {
                                                Color(0xFFFFE082)
                                            },
                                        )
                                    }
                                }
                                if (onFoldBackToLocal != null) {
                                    TextButton(
                                        onClick = {
                                            onFoldBackToLocal()
                                            resetAutoHide()
                                        },
                                    ) {
                                        Text(
                                            text = "Headset Audio",
                                            style = MaterialTheme.typography.headlineSmall,
                                            color = Color(0xFF81C784),
                                        )
                                    }
                                }
                            } else if (
                                theaterSnapshot.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.FOLDED_BACK_LOCAL &&
                                theaterSnapshot.canRetryRoom
                            ) {
                                val retryRoom = theaterSnapshot.availableRooms.firstOrNull { it.isCurrent }?.roomName
                                    ?: theaterSnapshot.serverName
                                    ?: "Room"
                                TextButton(
                                    onClick = {
                                        SplitAvTheaterBridge.emitClientEvent(TheaterClientEvent.ReconnectRequested)
                                        resetAutoHide()
                                    },
                                ) {
                                    Text(
                                        text = TheaterHudHelpers.retryButtonLabel(theaterSnapshot.phase, retryRoom),
                                        style = MaterialTheme.typography.headlineSmall,
                                        color = Color(0xFF4FC3F7),
                                    )
                                }
                            }
                        }

                        if (roomPickerExpanded && theaterSnapshot.availableRooms.isNotEmpty()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                theaterSnapshot.availableRooms.forEach { room ->
                                    val label = buildString {
                                        append(room.roomName)
                                        if (room.layout.isNotBlank()) {
                                            append(" (")
                                            append(room.layout)
                                            append(")")
                                        }
                                    }
                                    Surface(
                                        shape = RoundedCornerShape(14.dp),
                                        color = if (room.isCurrent) {
                                            Color(0xFF4FC3F7).copy(alpha = 0.28f)
                                        } else {
                                            Color.White.copy(alpha = 0.10f)
                                        },
                                    ) {
                                        TextButton(
                                            onClick = {
                                                roomPickerExpanded = false
                                                SplitAvTheaterBridge.emitClientEvent(
                                                    TheaterClientEvent.SwitchRoom(room.receiverId),
                                                )
                                                resetAutoHide()
                                            },
                                        ) {
                                            Text(
                                                text = if (room.isCurrent) "\u2713 $label" else label,
                                                style = MaterialTheme.typography.titleLarge,
                                                color = if (room.isCurrent) Color(0xFF4FC3F7) else Color.White,
                                            )
                                        }
                                    }
                                }
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = if (!theaterSnapshot.active) {
                                        Color(0xFF81C784).copy(alpha = 0.28f)
                                    } else {
                                        Color.White.copy(alpha = 0.10f)
                                    },
                                ) {
                                    TextButton(
                                        onClick = {
                                            roomPickerExpanded = false
                                            SplitAvTheaterBridge.emitClientEvent(
                                                TheaterClientEvent.SwitchRoom(TheaterClientEvent.LOCAL_AUDIO_RECEIVER_ID),
                                            )
                                            resetAutoHide()
                                        },
                                    ) {
                                        Text(
                                            text = if (!theaterSnapshot.active) "\u2713 This Device" else "This Device",
                                            style = MaterialTheme.typography.titleLarge,
                                            color = Color(0xFF81C784),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.weight(1f))

            ProgressSection(
                uiState = uiState,
                player = player,
                currentPosition = currentPosition,
                duration = duration,
                resetAutoHide = resetAutoHide,
                isLocked = isLocked,
                onSeekTo = onSeekTo,
            )

            Spacer(Modifier.height(48.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!isLocked) {
                    IconButton(
                        onClick = {
                            if (onSeekBack != null) onSeekBack() else player.seekBack()
                            resetAutoHide()
                        },
                        modifier = Modifier.size(140.dp),
                    ) {
                        Icon(
                            painterResource(CoreR.drawable.ic_rewind),
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(80.dp),
                        )
                    }
                    Spacer(Modifier.width(64.dp))
                }

                FilledIconButton(
                    onClick = {
                        if (theaterSnapshot?.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.RECOVERING) {
                            resetAutoHide()
                            return@FilledIconButton
                        }
                        if (onTogglePlayPause != null) {
                            onTogglePlayPause()
                        } else if (isPlaying) {
                            timber.log.Timber.tag("SplitAvPauseTrace").w("pause source=PlayerControlPanel button")
                            player.pause()
                        } else {
                            if (player.playbackState == androidx.media3.common.Player.STATE_IDLE &&
                                player.mediaItemCount > 0
                            ) {
                                player.prepare()
                            }
                            player.play()
                        }
                        resetAutoHide()
                    },
                    modifier = Modifier.size(160.dp),
                ) {
                    Icon(
                        painter = painterResource(
                            if (isPlaying) CoreR.drawable.ic_pause else CoreR.drawable.ic_play,
                        ),
                        contentDescription = null,
                        modifier = Modifier.size(96.dp),
                    )
                }

                if (!isLocked) {
                    Spacer(Modifier.width(64.dp))
                    if (showChaptersButton) {
                        TextButton(
                            onClick = { onChaptersClick() },
                            modifier = Modifier.height(112.dp),
                        ) {
                            Text(
                                "Chapters",
                                style = MaterialTheme.typography.displaySmall,
                                color = Color.White,
                            )
                        }
                        Spacer(Modifier.width(32.dp))
                    }
                    IconButton(
                        onClick = {
                            if (onSeekForward != null) onSeekForward() else player.seekForward()
                            resetAutoHide()
                        },
                        modifier = Modifier.size(140.dp),
                    ) {
                        Icon(
                            painterResource(CoreR.drawable.ic_fast_forward),
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(80.dp),
                        )
                    }
                }
            }
        }
    }
}
