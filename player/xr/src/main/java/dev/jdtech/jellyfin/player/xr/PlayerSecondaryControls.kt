package dev.jdtech.jellyfin.player.xr

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.jdtech.jellyfin.core.R as CoreR
import dev.jdtech.jellyfin.player.local.presentation.PlayerViewModel
import dev.jdtech.jellyfin.player.xr.voice.VoiceState
import java.util.UUID

/**
 * Floating glass control clusters that orbit the cinema screen, plus the
 * SyncPlay group-management dialog.
 *
 * The player chrome follows the XR design system's "one job per orbiter"
 * model so nothing covers the picture and the user's mental map is stable:
 *   • [StageControlsOrbiter] (top)   — the screen itself: size, passthrough, lock.
 *   • [TrackOptionsOrbiter]  (left)  — what you hear/read: subtitles, audio, quality, speed.
 *   • [SessionOrbiter]       (right) — where it plays / who with: cast, SyncPlay, cast & crew, voice.
 * Transport + scrubber live in the bottom glass panel ([ControlPanelUI]).
 *
 * All are pure presentation with callbacks — the parent screen owns state.
 */

internal val OrbiterAccent = Color(0xFF4FC3F7)
private val OrbiterGlass = Color.Black.copy(alpha = 0.9f)

/** A 100×100 dp glass-orbiter icon button matching the player control sizing. */
@Composable
private fun OrbiterIconButton(
    iconRes: Int,
    contentDescription: String,
    onClick: () -> Unit,
    tint: Color = Color.White,
    enabled: Boolean = true,
) {
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(100.dp)) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = contentDescription,
            tint = if (enabled) tint else tint.copy(alpha = 0.4f),
            modifier = Modifier.size(64.dp),
        )
    }
}

/**
 * Top orbiter — controls for the cinema screen itself. Kept distinct from the
 * playback transport so "screen controls up top, playback controls down below".
 * The lock button is always present (even while locked) so the screen can be
 * unlocked again; size/passthrough collapse away while locked.
 */
@Composable
internal fun StageControlsOrbiter(
    isLocked: Boolean,
    sizeLabel: String,
    smallerEnabled: Boolean,
    biggerEnabled: Boolean,
    onSmaller: () -> Unit,
    onResetSize: () -> Unit,
    onBigger: () -> Unit,
    onRecenter: (() -> Unit)? = null,
    passthroughEnabled: Boolean = false,
    passthroughOpacity: Float = if (passthroughEnabled) 1f else 0f,
    onPassthroughToggle: (() -> Unit)? = null,
    curvedScreenEnabled: Boolean = false,
    curvePreset: XrScreenCurvePreset = if (curvedScreenEnabled) XrScreenCurvePreset.CINEMA else XrScreenCurvePreset.FLAT,
    onCurvedScreenToggle: (() -> Unit)? = null,
    onLockToggle: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(40.dp),
        color = OrbiterGlass,
        tonalElevation = 4.dp,
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!isLocked) {
                OrbiterIconButton(
                    iconRes = CoreR.drawable.ic_minus_fat,
                    contentDescription = "Smaller screen",
                    enabled = smallerEnabled,
                    onClick = onSmaller,
                )
                TextButton(
                    onClick = onResetSize,
                    modifier = Modifier.heightIn(min = 100.dp).widthIn(min = 140.dp),
                ) {
                    Text(
                        text = sizeLabel,
                        style = MaterialTheme.typography.headlineMedium,
                        color = Color.White,
                    )
                }
                OrbiterIconButton(
                    iconRes = CoreR.drawable.ic_plus,
                    contentDescription = "Bigger screen",
                    enabled = biggerEnabled,
                    onClick = onBigger,
                )
                if (onRecenter != null) {
                    OrbiterIconButton(
                        iconRes = CoreR.drawable.ic_rotate_ccw,
                        contentDescription = "Recenter screen",
                        onClick = onRecenter,
                    )
                }
                if (onCurvedScreenToggle != null) {
                    val isCurved = curvedScreenEnabled && curvePreset != XrScreenCurvePreset.FLAT
                    if (isCurved) {
                        TextButton(
                            onClick = onCurvedScreenToggle,
                            modifier = Modifier.heightIn(min = 100.dp),
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    painter = painterResource(CoreR.drawable.ic_curved_screen),
                                    contentDescription = curvePreset.title,
                                    tint = OrbiterAccent,
                                    modifier = Modifier.size(56.dp),
                                )
                                Text(
                                    text = curvePreset.shortLabel,
                                    style = MaterialTheme.typography.headlineSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = OrbiterAccent,
                                )
                            }
                        }
                    } else {
                        OrbiterIconButton(
                            iconRes = CoreR.drawable.ic_curved_screen,
                            contentDescription = "Flat screen (tap to cycle curvature)",
                            tint = Color.White,
                            onClick = onCurvedScreenToggle,
                        )
                    }
                }
                if (onPassthroughToggle != null) {
                    val activePassthrough = passthroughEnabled || passthroughOpacity > 0.01f
                    OrbiterIconButton(
                        iconRes = if (activePassthrough) CoreR.drawable.ic_eye else CoreR.drawable.ic_eye_off,
                        contentDescription = if (activePassthrough) {
                            "Passthrough ${XrPassthroughController.formatShortBadge(passthroughOpacity)}"
                        } else {
                            "Theater (passthrough off)"
                        },
                        tint = if (activePassthrough) Color.White else OrbiterAccent,
                        onClick = onPassthroughToggle,
                    )
                }
            }
            if (onLockToggle != null) {
                OrbiterIconButton(
                    iconRes = if (isLocked) CoreR.drawable.ic_lock else CoreR.drawable.ic_unlock,
                    contentDescription = if (isLocked) "Unlock controls and screen" else "Lock controls and screen",
                    tint = if (isLocked) Color.Red else Color.White,
                    onClick = onLockToggle,
                )
            }
        }
    }
}

/**
 * Left orbiter — track / playback options. Subtitles, audio, quality, and
 * (when available) speed. Speed is omitted for receivers that can't retime.
 */
@Composable
internal fun TrackOptionsOrbiter(
    onSubtitleClick: () -> Unit,
    onAudioClick: () -> Unit,
    onQualityClick: () -> Unit,
    onSpeedClick: (() -> Unit)? = null,
    onProjectionClick: (() -> Unit)? = null,
    onSyncClick: (() -> Unit)? = null,
    syncActive: Boolean = false,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(40.dp),
        color = OrbiterGlass,
        tonalElevation = 4.dp,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            OrbiterIconButton(CoreR.drawable.ic_closed_caption, "Subtitle track", onSubtitleClick)
            OrbiterIconButton(CoreR.drawable.ic_speaker, "Audio track", onAudioClick)
            OrbiterIconButton(CoreR.drawable.ic_sparkles, "Playback quality", onQualityClick)
            if (onSpeedClick != null) {
                OrbiterIconButton(CoreR.drawable.ic_gauge, "Playback speed", onSpeedClick)
            }
            if (onProjectionClick != null) {
                OrbiterIconButton(CoreR.drawable.ic_projection_screen, "Projection", onProjectionClick)
            }
            if (onSyncClick != null) {
                OrbiterIconButton(
                    iconRes = CoreR.drawable.ic_arrow_down_up,
                    contentDescription = "A/V & subtitle sync",
                    tint = if (syncActive) OrbiterAccent else Color.White,
                    onClick = onSyncClick,
                )
            }
        }
    }
}

/**
 * Right orbiter — session / sharing. Cast (+ split audio), SyncPlay, cast &
 * crew, voice assistant. Active states tint cyan; voice tracks its own state.
 */
@Composable
internal fun SessionOrbiter(
    onCastClick: () -> Unit,
    castActive: Boolean,
    onSyncPlayClick: () -> Unit,
    syncPlayActive: Boolean,
    onCastCrewClick: () -> Unit,
    onVoiceClick: () -> Unit,
    voiceControlEnabled: Boolean,
    voiceAvailable: Boolean,
    voiceState: VoiceState,
    showSyncPlayButton: Boolean = true,
    showCastCrewButton: Boolean = true,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(40.dp),
        color = OrbiterGlass,
        tonalElevation = 4.dp,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            OrbiterIconButton(
                iconRes = CoreR.drawable.ic_cast,
                contentDescription = "Cast & audio output",
                tint = if (castActive) OrbiterAccent else Color.White,
                onClick = onCastClick,
            )
            if (showSyncPlayButton) {
                OrbiterIconButton(
                    iconRes = CoreR.drawable.ic_watch_together,
                    contentDescription = "Watch Together",
                    tint = if (syncPlayActive) OrbiterAccent else Color.White,
                    onClick = onSyncPlayClick,
                )
            }
            if (showCastCrewButton) {
                OrbiterIconButton(CoreR.drawable.ic_user, "Cast & crew", onCastCrewClick)
            }
            if (voiceControlEnabled) {
                OrbiterIconButton(
                    iconRes = CoreR.drawable.ic_microphone,
                    contentDescription = "Voice command",
                    tint = if (!voiceAvailable) {
                        Color.White.copy(alpha = 0.45f)
                    } else {
                        when (voiceState) {
                            VoiceState.LISTENING -> OrbiterAccent
                            VoiceState.PROCESSING -> Color(0xFFFFA726)
                            VoiceState.ERROR -> Color(0xFFEF5350)
                            VoiceState.IDLE -> Color.White
                        }
                    },
                    onClick = onVoiceClick,
                )
            }
        }
    }
}

@Composable
internal fun SyncPlayDialogContent(
    state: PlayerViewModel.SyncPlayUiState,
    onRefresh: () -> Unit,
    onCreateGroup: () -> Unit,
    onJoinGroup: (UUID) -> Unit,
    onLeaveGroup: () -> Unit,
    onDismiss: () -> Unit,
    canUseServerFeatures: Boolean = true,
    localSyncUiState: dev.spatialfin.localsync.service.LocalSyncUiState = dev.spatialfin.localsync.service.LocalSyncUiState(),
    discoveredLanHosts: List<dev.spatialfin.localsync.transport.DiscoveredLocalSyncHost> = emptyList(),
    canHostLocalSync: Boolean = false,
    currentMediaUriString: String? = null,
    isCurrentItemJellyfin: Boolean = false,
    autoStartOnOpen: Boolean = false,
    preferredMode: dev.spatialfin.localsync.service.WatchTogetherPreferredMode = dev.spatialfin.localsync.service.WatchTogetherPreferredMode.AUTO,
    statsForNerdsEnabled: Boolean = false,
    onToggleStatsForNerds: (() -> Unit)? = null,
    onStartLocalLanHost: (() -> Unit)? = null,
    onJoinLocalLanHost: ((String, Int) -> Unit)? = null,
    onApproveLocalPeer: ((String) -> Unit)? = null,
    onRejectLocalPeer: ((String) -> Unit)? = null,
    onRotateLocalQr: (() -> Unit)? = null,
    onKeepWaitingLocal: (() -> Unit)? = null,
    onContinueSoloLocal: (() -> Unit)? = null,
    onAdjustLocalBtNudge: ((Long) -> Unit)? = null,
    onResetLocalBtNudge: (() -> Unit)? = null,
    onLeaveLocalSync: (() -> Unit)? = null,
) {
    var manualHostText by remember { mutableStateOf("") }
    var shareFeedback by remember { mutableStateOf<String?>(null) }
    var autoStartTriggered by remember { mutableStateOf(false) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val isActiveAny = localSyncUiState.active || state.activeGroup != null
    val hostOptions = remember(currentMediaUriString, isCurrentItemJellyfin, canUseServerFeatures) {
        dev.spatialfin.localsync.service.WatchTogetherRoutingPolicy.evaluateHostOptions(
            mediaUriString = currentMediaUriString,
            isJellyfinItem = isCurrentItemJellyfin,
            isServerOnline = canUseServerFeatures,
            hasLanIpv4 = true,
            supportsHotspot = false,
        )
    }
    val startHostEngine: (dev.spatialfin.localsync.service.WatchTogetherHostEngine) -> Unit = { engine ->
        when (engine) {
            dev.spatialfin.localsync.service.WatchTogetherHostEngine.LOCAL_LAN,
            dev.spatialfin.localsync.service.WatchTogetherHostEngine.LOCAL_HOTSPOT -> onStartLocalLanHost?.invoke()
            dev.spatialfin.localsync.service.WatchTogetherHostEngine.JELLYFIN_SYNCPLAY -> onCreateGroup()
        }
    }

    LaunchedEffect(autoStartOnOpen, preferredMode, canHostLocalSync, currentMediaUriString, isActiveAny) {
        if (autoStartOnOpen && !autoStartTriggered && canHostLocalSync && !isActiveAny && !currentMediaUriString.isNullOrBlank()) {
            val engine = dev.spatialfin.localsync.service.WatchTogetherRoutingPolicy.resolveAutoStartEngine(
                options = hostOptions,
                preferredMode = preferredMode,
            )
            autoStartTriggered = true
            if (engine != null) {
                startHostEngine(engine)
            }
        }
    }

    Surface(
        shape = RoundedCornerShape(32.dp),
        color = Color(0xFF101114),
        tonalElevation = 8.dp,
    ) {
        Column(
            modifier = Modifier.padding(24.dp).width(580.dp).heightIn(max = 760.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Watch Together",
                    style = MaterialTheme.typography.headlineSmall,
                    color = Color.White,
                )
                if (onToggleStatsForNerds != null) {
                    TextButton(onClick = onToggleStatsForNerds) {
                        Text(
                            text = if (statsForNerdsEnabled) "Stats: On" else "Stats",
                            color = if (statsForNerdsEnabled) Color(0xFF4FC3F7) else Color.White.copy(alpha = 0.78f),
                        )
                    }
                }
            }

            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                localSyncUiState.errorMessage?.takeIf { it.isNotBlank() }?.let { err ->
                    Text(err, color = Color(0xFFFFB4AB), style = MaterialTheme.typography.bodyMedium)
                }
                localSyncUiState.pendingGuestSasCode?.let { sas ->
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = Color(0xFF1D2A3F),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text("Confirm this code on the Host device", color = Color.White.copy(alpha = 0.85f))
                            Text(
                                text = if (sas.length == 6) "${sas.substring(0, 3)}-${sas.substring(3)}" else sas,
                                color = Color(0xFF4FC3F7),
                                style = MaterialTheme.typography.headlineMedium,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                }

                if (localSyncUiState.isHost) {
                    val countLabel = if (localSyncUiState.peers.isEmpty()) {
                        "Watch Party live · waiting for partner"
                    } else {
                        "Watch Party live · ${localSyncUiState.peers.size + 1} watching"
                    }
                    Text(
                        text = countLabel + (localSyncUiState.attributionBadge()?.let { " · $it" } ?: ""),
                        color = Color(0xFF4FC3F7),
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (localSyncUiState.showDisconnectGracePrompt) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = { onKeepWaitingLocal?.invoke() }) { Text("Keep waiting") }
                            Button(onClick = { onContinueSoloLocal?.invoke() }) { Text("Continue solo") }
                        }
                    } else if (localSyncUiState.showBarrierTimeoutBanner) {
                        Button(onClick = { onContinueSoloLocal?.invoke() }) { Text("Continue solo") }
                    }
                    localSyncUiState.pendingApprovals.forEach { pending ->
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = Color(0xFF1D2A3F),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    "${pending.deviceName} wants to join — Code: ${pending.sasCode}",
                                    color = Color.White,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Button(onClick = { onApproveLocalPeer?.invoke(pending.pairId) }) { Text("Approve") }
                                    TextButton(onClick = { onRejectLocalPeer?.invoke(pending.pairId) }) { Text("Reject") }
                                }
                            }
                        }
                    }
                    localSyncUiState.qrPayloadText?.let { qrText ->
                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = Color.White.copy(alpha = 0.06f),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(
                                    "Invite people to join",
                                    color = Color.White,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    "Send an invite with Quick Share to a nearby phone, tablet, or headset — or have them pick this headset from Watch Together on the same Wi-Fi.",
                                    color = Color.White.copy(alpha = 0.74f),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                Button(
                                    onClick = {
                                        runCatching {
                                            val shareIntent =
                                                dev.spatialfin.localsync.transport.WatchTogetherInviteShare.createXrQuickShareIntent(
                                                    context = context,
                                                    qrPayloadText = qrText,
                                                    title = localSyncUiState.activeItem?.title,
                                                )
                                            timber.log.Timber.i(
                                                "LocalSyncPlay: launching XR Quick Share (pkg=%s, action=%s)",
                                                shareIntent.`package`,
                                                shareIntent.action,
                                            )
                                            context.startActivity(shareIntent)
                                            shareFeedback = null
                                        }.onFailure { err ->
                                            timber.log.Timber.w(err, "LocalSyncPlay: XR Quick Share launch failed")
                                            shareFeedback = "Unable to open Quick Share: ${err.localizedMessage ?: "error"}"
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text("Share via Quick Share")
                                }
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    TextButton(
                                        onClick = {
                                            val inviteUrl =
                                                dev.spatialfin.localsync.transport.WatchTogetherInviteShare.buildInviteUrl(qrText)
                                            val clipboard =
                                                context.getSystemService(android.content.ClipboardManager::class.java)
                                            clipboard?.setPrimaryClip(
                                                android.content.ClipData.newPlainText("SpatialFin Watch Together", inviteUrl),
                                            )
                                            shareFeedback = "Invite link copied"
                                        },
                                    ) {
                                        Text("Copy Invite Link")
                                    }
                                    if (onRotateLocalQr != null) {
                                        TextButton(
                                            onClick = {
                                                shareFeedback = null
                                                onRotateLocalQr()
                                            },
                                        ) {
                                            Text("New Invite Link")
                                        }
                                    }
                                }
                                shareFeedback?.let { msg ->
                                    Text(
                                        msg,
                                        color = Color(0xFF4FC3F7),
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                                localSyncUiState.hostEndpointIp?.let { ip ->
                                    Text(
                                        "Same Wi-Fi address: $ip:${localSyncUiState.hostHttpPort ?: 0}",
                                        color = Color.White.copy(alpha = 0.68f),
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                        }
                    }
                    Button(onClick = { onLeaveLocalSync?.invoke() }) {
                        Text("End Watch Party")
                    }
                } else if (localSyncUiState.isGuest) {
                    Text(
                        text = "Watching Together" + (localSyncUiState.attributionBadge()?.let { " · $it" } ?: ""),
                        color = Color(0xFF4FC3F7),
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Sync Nudge: ${if (localSyncUiState.btNudgeMs >= 0) "+${localSyncUiState.btNudgeMs}" else "${localSyncUiState.btNudgeMs}"} ms",
                        color = Color.White,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { onAdjustLocalBtNudge?.invoke(-25L) }) { Text("-25 ms") }
                        TextButton(onClick = { onResetLocalBtNudge?.invoke() }) { Text("Reset") }
                        TextButton(onClick = { onAdjustLocalBtNudge?.invoke(25L) }) { Text("+25 ms") }
                    }
                    Button(onClick = { onLeaveLocalSync?.invoke() }) {
                        Text("Leave Watch Party")
                    }
                } else if (state.activeGroup != null) {
                    val group = state.activeGroup!!
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f),
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text("Watch Party live · ${group.name}", color = Color.White, fontWeight = FontWeight.SemiBold)
                            Text(
                                "Watching: ${group.participants.joinToString().ifBlank { "Just you" }}",
                                color = Color.White.copy(alpha = 0.8f),
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Button(onClick = onLeaveGroup) { Text("Leave Watch Party") }
                                TextButton(onClick = onRefresh) { Text("Refresh") }
                            }
                        }
                    }
                } else {
                    if (canHostLocalSync) {
                        Text("Start a Watch Party", color = Color.White, fontWeight = FontWeight.SemiBold)
                        Surface(
                            onClick = { onStartLocalLanHost?.invoke() },
                            enabled = hostOptions.canHostFromDevice && onStartLocalLanHost != null,
                            shape = RoundedCornerShape(16.dp),
                            color = if (hostOptions.canHostFromDevice) Color(0xFF1D2D44) else Color.White.copy(alpha = 0.04f),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(14.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f).padding(end = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        "Host from This Device",
                                        color = if (hostOptions.canHostFromDevice) Color.White else Color.White.copy(alpha = 0.5f),
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        dev.spatialfin.localsync.service.WatchTogetherRoutingPolicy.describeHostDeviceOption(hostOptions.hostDevicePlan),
                                        color = if (hostOptions.canHostFromDevice) Color.White.copy(alpha = 0.76f) else Color.White.copy(alpha = 0.44f),
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                                if (hostOptions.canHostFromDevice) {
                                    Button(onClick = { onStartLocalLanHost?.invoke() }) { Text("Start") }
                                }
                            }
                        }
                        Surface(
                            onClick = onCreateGroup,
                            enabled = hostOptions.canUseJellyfinSyncPlay && !state.isLoading,
                            shape = RoundedCornerShape(16.dp),
                            color = if (hostOptions.canUseJellyfinSyncPlay) Color(0xFF1D2D44) else Color.White.copy(alpha = 0.04f),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(14.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f).padding(end = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        "Jellyfin SyncPlay",
                                        color = if (hostOptions.canUseJellyfinSyncPlay) Color.White else Color.White.copy(alpha = 0.5f),
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        dev.spatialfin.localsync.service.WatchTogetherRoutingPolicy.describeJellyfinSyncPlayOption(hostOptions.jellyfinSyncPlayPlan),
                                        color = if (hostOptions.canUseJellyfinSyncPlay) Color.White.copy(alpha = 0.76f) else Color.White.copy(alpha = 0.44f),
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                                if (hostOptions.canUseJellyfinSyncPlay) {
                                    Button(onClick = onCreateGroup, enabled = !state.isLoading) { Text("Start") }
                                }
                            }
                        }
                    }

                    state.statusMessage?.let { message ->
                        Text(
                            text = message,
                            color = MaterialTheme.colorScheme.secondary,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Join a Watch Party", color = Color.White, fontWeight = FontWeight.SemiBold)
                        if (canUseServerFeatures) {
                            TextButton(onClick = onRefresh, enabled = !state.isLoading) { Text("Refresh") }
                        }
                    }

                    if (state.isLoading) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.Center,
                        ) { CircularProgressIndicator() }
                    }

                    val hasAnyParty = discoveredLanHosts.isNotEmpty() || (canUseServerFeatures && state.availableGroups.isNotEmpty())
                    if (!hasAnyParty && !state.isLoading) {
                        Text(
                            "Looking for nearby or server Watch Parties…",
                            color = Color.White.copy(alpha = 0.7f),
                        )
                    } else {
                        discoveredLanHosts.forEach { host ->
                            Surface(
                                onClick = { onJoinLocalLanHost?.invoke(host.ip, host.httpPort) },
                                shape = RoundedCornerShape(16.dp),
                                color = Color.White.copy(alpha = 0.08f),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column {
                                        Text(host.hostName, color = Color.White, fontWeight = FontWeight.SemiBold)
                                        Text("Nearby · ${host.ip}:${host.httpPort}", color = Color.White.copy(alpha = 0.7f))
                                    }
                                    Text("Join", color = Color(0xFF4FC3F7), fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                        if (canUseServerFeatures) {
                            state.availableGroups.forEach { group ->
                                Surface(
                                    onClick = { onJoinGroup(group.id) },
                                    shape = RoundedCornerShape(16.dp),
                                    color = Color.White.copy(alpha = 0.08f),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column {
                                            Text(group.name, color = Color.White, fontWeight = FontWeight.SemiBold)
                                            Text(
                                                "Server · ${group.participants.size} watching",
                                                color = Color.White.copy(alpha = 0.7f),
                                            )
                                        }
                                        Text("Join", color = Color(0xFF4FC3F7), fontWeight = FontWeight.SemiBold)
                                    }
                                }
                            }
                        }
                    }

                    if (onJoinLocalLanHost != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            androidx.compose.material3.OutlinedTextField(
                                value = manualHostText,
                                onValueChange = { manualHostText = it },
                                label = { Text("Host address (IP:Port)") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            Button(
                                onClick = {
                                    val parts = manualHostText.trim().split(":")
                                    val ip = parts.getOrNull(0).orEmpty().trim()
                                    val port = parts.getOrNull(1)?.toIntOrNull() ?: 0
                                    if (ip.isNotEmpty() && port in 1..65535) {
                                        onJoinLocalLanHost(ip, port)
                                    }
                                },
                            ) {
                                Text("Join")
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
