package dev.jdtech.jellyfin.player.tv

import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.jdtech.jellyfin.core.util.rememberQrBitmap
import dev.jdtech.jellyfin.models.SyncPlayGroup
import dev.jdtech.jellyfin.player.local.presentation.PlayerViewModel
import dev.spatialfin.localsync.protocol.LocalSyncFormFactor
import dev.spatialfin.localsync.service.LocalSyncSessionManager
import dev.spatialfin.localsync.service.LocalSyncUiState
import dev.spatialfin.localsync.service.WatchTogetherHostEngine
import dev.spatialfin.localsync.service.WatchTogetherHostOptions
import dev.spatialfin.localsync.service.WatchTogetherHostPlan
import dev.spatialfin.localsync.service.WatchTogetherPreferredMode
import dev.spatialfin.localsync.service.WatchTogetherRoutingPolicy
import dev.spatialfin.localsync.service.WatchTogetherVideoOption
import dev.spatialfin.localsync.transport.DiscoveredLocalSyncHost
import java.util.UUID
import kotlinx.coroutines.launch

/**
 * D-pad navigable, protocol-free Watch Together dialog for Android TV (`TvPlayerActivity`).
 *
 * Automatically chooses Local Watch Together (Same Wi-Fi) for downloaded/local/USB items or
 * Jellyfin SyncPlay for remote server streams, and merges nearby Hosts + active server rooms into
 * one unified Join list without requiring PIN entry or protocol tabs.
 */
@Composable
fun TvWatchTogetherDialog(
    sessionManager: LocalSyncSessionManager,
    jellyfinSyncPlayState: PlayerViewModel.SyncPlayUiState,
    canHostCurrentItem: Boolean,
    currentMediaUriString: String? = null,
    isCurrentItemJellyfin: Boolean = false,
    canUseServerSyncPlay: Boolean = true,
    autoStartOnOpen: Boolean = false,
    preferredMode: WatchTogetherPreferredMode = WatchTogetherPreferredMode.AUTO,
    statsForNerdsEnabled: Boolean,
    onToggleStatsForNerds: () -> Unit,
    onStartLanHost: () -> Unit,
    onRefreshJellyfinGroups: () -> Unit,
    onCreateJellyfinGroup: () -> Unit,
    onJoinJellyfinGroup: (UUID) -> Unit,
    onLeaveJellyfinGroup: () -> Unit,
    onDismiss: () -> Unit,
) {
    val uiState by sessionManager.uiState.collectAsStateWithLifecycle()
    val discoveredHosts by sessionManager.discoveredHosts.collectAsStateWithLifecycle()
    var busyMessage by remember { mutableStateOf<String?>(null) }
    var autoStartTriggered by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val initialFocus = remember { FocusRequester() }

    val isActiveAny = uiState.active || jellyfinSyncPlayState.activeGroup != null
    val hasLan = remember(uiState.active, currentMediaUriString) { sessionManager.hasPhysicalLanIpv4() }
    val hostOptions = remember(currentMediaUriString, isCurrentItemJellyfin, canUseServerSyncPlay, hasLan) {
        WatchTogetherRoutingPolicy.evaluateHostOptions(
            mediaUriString = currentMediaUriString,
            isJellyfinItem = isCurrentItemJellyfin,
            isServerOnline = canUseServerSyncPlay,
            hasLanIpv4 = hasLan,
            supportsHotspot = false,
        )
    }

    val startHostEngine: (WatchTogetherHostEngine) -> Unit = { engine ->
        when (engine) {
            WatchTogetherHostEngine.LOCAL_LAN,
            WatchTogetherHostEngine.LOCAL_HOTSPOT -> onStartLanHost()
            WatchTogetherHostEngine.JELLYFIN_SYNCPLAY -> onCreateJellyfinGroup()
        }
    }

    LaunchedEffect(isActiveAny, canUseServerSyncPlay) {
        if (!isActiveAny) {
            sessionManager.startLanDiscovery()
            if (canUseServerSyncPlay) onRefreshJellyfinGroups()
        } else {
            sessionManager.stopLanDiscovery()
        }
    }
    DisposableEffect(Unit) {
        onDispose { sessionManager.stopLanDiscovery() }
    }
    LaunchedEffect(Unit) {
        runCatching { initialFocus.requestFocus() }
    }
    LaunchedEffect(autoStartOnOpen, preferredMode, canHostCurrentItem, currentMediaUriString, isActiveAny) {
        if (autoStartOnOpen && !autoStartTriggered && canHostCurrentItem && !isActiveAny && !currentMediaUriString.isNullOrBlank()) {
            val engine = WatchTogetherRoutingPolicy.resolveAutoStartEngine(hostOptions, preferredMode)
            autoStartTriggered = true
            if (engine != null) {
                startHostEngine(engine)
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .widthIn(min = 520.dp, max = 680.dp)
                .heightIn(max = 580.dp),
            shape = RoundedCornerShape(24.dp),
            color = Color(0xFF141923),
            tonalElevation = 8.dp,
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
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
                        fontWeight = FontWeight.Bold,
                    )
                    TvDialogActionButton(
                        label = if (statsForNerdsEnabled) "Stats: On" else "Stats",
                        onClick = onToggleStatsForNerds,
                    )
                }

                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    val activeJellyfinGroup = jellyfinSyncPlayState.activeGroup
                    if (activeJellyfinGroup != null && !uiState.active) {
                        val group = activeJellyfinGroup
                        Text(
                            text = "Watch Party live · ${group.name} (${group.participants.size} watching)",
                            color = Color(0xFF4FC3F7),
                            fontWeight = FontWeight.SemiBold,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            TvDialogActionButton(
                                label = "Leave Watch Party",
                                onClick = {
                                    onLeaveJellyfinGroup()
                                    onDismiss()
                                },
                                primary = true,
                                modifier = Modifier.focusRequester(initialFocus),
                            )
                            TvDialogActionButton("Refresh", onRefreshJellyfinGroups)
                        }
                    } else {
                        TvUnifiedWatchTogetherBody(
                            uiState = uiState,
                            discoveredHosts = discoveredHosts,
                            jellyfinGroups = if (canUseServerSyncPlay) jellyfinSyncPlayState.availableGroups else emptyList(),
                            jellyfinLoading = jellyfinSyncPlayState.isLoading,
                            canHostCurrentItem = canHostCurrentItem,
                            hostOptions = hostOptions,
                            busyMessage = busyMessage,
                            initialFocus = initialFocus,
                            onStartHostFromDevice = onStartLanHost,
                            onStartJellyfinSyncPlay = onCreateJellyfinGroup,
                            onJoinLanHost = { ip, port ->
                                busyMessage = "Requesting to join $ip:$port…"
                                scope.launch {
                                    sessionManager.joinViaLanCommitReveal(
                                        hostIp = ip,
                                        httpPort = port,
                                        formFactor = LocalSyncFormFactor.TV,
                                    )
                                    busyMessage = null
                                }
                            },
                            onJoinJellyfinGroup = { groupId ->
                                onJoinJellyfinGroup(groupId)
                                onDismiss()
                            },
                            onRefreshParties = if (canUseServerSyncPlay) onRefreshJellyfinGroups else null,
                            onApprovePeer = { sessionManager.approvePendingPeer(it) },
                            onRejectPeer = { sessionManager.rejectPendingPeer(it) },
                            onRotateQr = { sessionManager.rotateHostQrSecret() },
                            onKeepWaiting = { sessionManager.keepWaiting() },
                            onContinueSolo = { sessionManager.continueSolo() },
                            onAdjustBtNudge = { delta -> sessionManager.setBtNudgeMs(uiState.btNudgeMs + delta) },
                            onResetBtNudge = { sessionManager.setBtNudgeMs(0L) },
                            onLeaveOrStop = {
                                sessionManager.stopSession(null)
                                onDismiss()
                            },
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TvDialogActionButton(label = "Close", onClick = onDismiss)
                }
            }
        }
    }
}

/**
 * D-pad navigable pre-playback **Watch Together** hub reusable from `:shell:tv`
 * (Home, Offline, and Unconfigured SourcePicker screens).
 */
@Composable
fun TvWatchTogetherHubDialog(
    sessionManager: LocalSyncSessionManager,
    videoOptions: List<WatchTogetherVideoOption> = emptyList(),
    videoOptionsLoading: Boolean = false,
    canUseServerSyncPlay: Boolean = false,
    jellyfinGroups: List<SyncPlayGroup> = emptyList(),
    jellyfinGroupsLoading: Boolean = false,
    onRefreshParties: (() -> Unit)? = null,
    onStartPartyForVideo: ((WatchTogetherVideoOption, WatchTogetherPreferredMode) -> Unit)? = null,
    onJoinJellyfinGroup: ((UUID) -> Unit)? = null,
    onJoinedGuest: () -> Unit,
    onDismiss: () -> Unit,
) {
    val uiState by sessionManager.uiState.collectAsStateWithLifecycle()
    val discoveredHosts by sessionManager.discoveredHosts.collectAsStateWithLifecycle()
    var showVideoPicker by remember { mutableStateOf(false) }
    var selectedStartMode by remember(canUseServerSyncPlay) {
        mutableStateOf(WatchTogetherPreferredMode.HOST_DEVICE)
    }
    var busyMessage by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val initialFocus = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        sessionManager.startLanDiscovery()
        onRefreshParties?.invoke()
        runCatching { initialFocus.requestFocus() }
    }
    DisposableEffect(Unit) {
        onDispose { sessionManager.stopLanDiscovery() }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .widthIn(min = 520.dp, max = 680.dp)
                .heightIn(max = 560.dp),
            shape = RoundedCornerShape(24.dp),
            color = Color(0xFF141923),
            tonalElevation = 8.dp,
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (showVideoPicker) "Start a Watch Party" else "Watch Together",
                        style = MaterialTheme.typography.headlineSmall,
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                    )
                    if (showVideoPicker) {
                        TvDialogActionButton("Back", onClick = { showVideoPicker = false })
                    } else if (onRefreshParties != null) {
                        TvDialogActionButton("Refresh", onClick = onRefreshParties)
                    }
                }
                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (showVideoPicker) {
                        val deviceVideos = remember(videoOptions) { videoOptions.filter { it.isOfflineReady } }
                        val serverVideos = remember(videoOptions) { videoOptions.filter { it.jellyfinItemId != null } }
                        val displayedVideos = if (selectedStartMode == WatchTogetherPreferredMode.JELLYFIN_SYNCPLAY) {
                            serverVideos
                        } else {
                            deviceVideos
                        }
                        Text("Choose how you want to host:", color = Color.White, fontWeight = FontWeight.SemiBold)
                        TvSelectablePartyRow(
                            title = "From This Device",
                            subtitle = "Stream a downloaded or local video directly from this TV (no server needed).",
                            actionLabel = if (selectedStartMode == WatchTogetherPreferredMode.HOST_DEVICE) "Selected" else "Select",
                            onClick = { selectedStartMode = WatchTogetherPreferredMode.HOST_DEVICE },
                        )
                        if (canUseServerSyncPlay) {
                            TvSelectablePartyRow(
                                title = "Jellyfin SyncPlay",
                                subtitle = "Everyone streams from your Jellyfin server in sync.",
                                actionLabel = if (selectedStartMode == WatchTogetherPreferredMode.JELLYFIN_SYNCPLAY) "Selected" else "Select",
                                onClick = { selectedStartMode = WatchTogetherPreferredMode.JELLYFIN_SYNCPLAY },
                            )
                        } else {
                            Text(
                                "Jellyfin SyncPlay: connect to your Jellyfin server to watch from the server in sync.",
                                color = Color.White.copy(alpha = 0.5f),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        if (videoOptionsLoading) {
                            Text("Loading videos…", color = Color.White.copy(alpha = 0.72f))
                        } else if (displayedVideos.isEmpty()) {
                            Text(
                                if (selectedStartMode == WatchTogetherPreferredMode.HOST_DEVICE) {
                                    "No downloaded or local videos found on this TV. Select Jellyfin SyncPlay above or open any video."
                                } else {
                                    "No recent Jellyfin videos listed yet. Open any movie or show and select Watch Together."
                                },
                                color = Color.White.copy(alpha = 0.72f),
                            )
                        } else {
                            displayedVideos.forEach { option ->
                                TvSelectablePartyRow(
                                    title = option.title,
                                    subtitle = option.subtitle ?: option.badge,
                                    actionLabel = if (selectedStartMode == WatchTogetherPreferredMode.JELLYFIN_SYNCPLAY) "SyncPlay" else option.badge,
                                    onClick = {
                                        onDismiss()
                                        onStartPartyForVideo?.invoke(option, selectedStartMode)
                                    },
                                )
                            }
                        }
                    } else {
                        if (onStartPartyForVideo != null) {
                            TvDialogActionButton(
                                label = "Start a Watch Party",
                                onClick = { showVideoPicker = true },
                                primary = true,
                                modifier = Modifier.focusRequester(initialFocus),
                            )
                        }
                        TvUnifiedWatchTogetherBody(
                            uiState = uiState,
                            discoveredHosts = discoveredHosts,
                            jellyfinGroups = jellyfinGroups,
                            jellyfinLoading = jellyfinGroupsLoading,
                            canHostCurrentItem = false,
                            hostOptions = null,
                            busyMessage = busyMessage,
                            initialFocus = if (onStartPartyForVideo == null) initialFocus else null,
                            onStartHostFromDevice = {},
                            onStartJellyfinSyncPlay = {},
                            onJoinLanHost = { ip, port ->
                                busyMessage = "Waiting for Host approval ($ip:$port)…"
                                scope.launch {
                                    val res = sessionManager.joinViaLanCommitReveal(
                                        hostIp = ip,
                                        httpPort = port,
                                        formFactor = LocalSyncFormFactor.TV,
                                    )
                                    busyMessage = null
                                    if (res.isSuccess) {
                                        onJoinedGuest()
                                        onDismiss()
                                    }
                                }
                            },
                            onJoinJellyfinGroup = onJoinJellyfinGroup?.let { handler ->
                                { groupId: UUID ->
                                    onDismiss()
                                    handler(groupId)
                                }
                            },
                            onRefreshParties = null,
                            onApprovePeer = {},
                            onRejectPeer = {},
                            onRotateQr = {},
                            onKeepWaiting = {},
                            onContinueSolo = {},
                            onAdjustBtNudge = {},
                            onResetBtNudge = {},
                            onLeaveOrStop = {
                                sessionManager.stopSession(null)
                                onDismiss()
                            },
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TvDialogActionButton(
                        label = "Close",
                        onClick = onDismiss,
                    )
                }
            }
        }
    }
}

/** Backwards-compatible wrapper delegating to [TvWatchTogetherHubDialog]. */
@Composable
fun TvJoinWatchTogetherDialog(
    sessionManager: LocalSyncSessionManager,
    onJoinedGuest: () -> Unit,
    onDismiss: () -> Unit,
) {
    TvWatchTogetherHubDialog(
        sessionManager = sessionManager,
        onJoinedGuest = onJoinedGuest,
        onDismiss = onDismiss,
    )
}

@Composable
private fun TvUnifiedWatchTogetherBody(
    uiState: LocalSyncUiState,
    discoveredHosts: List<DiscoveredLocalSyncHost>,
    jellyfinGroups: List<SyncPlayGroup>,
    jellyfinLoading: Boolean,
    canHostCurrentItem: Boolean,
    hostOptions: WatchTogetherHostOptions?,
    busyMessage: String?,
    initialFocus: FocusRequester?,
    onStartHostFromDevice: () -> Unit,
    onStartJellyfinSyncPlay: () -> Unit,
    onJoinLanHost: (String, Int) -> Unit,
    onJoinJellyfinGroup: ((UUID) -> Unit)?,
    onRefreshParties: (() -> Unit)?,
    onApprovePeer: (String) -> Unit,
    onRejectPeer: (String) -> Unit,
    onRotateQr: () -> Unit,
    onKeepWaiting: () -> Unit,
    onContinueSolo: () -> Unit,
    onAdjustBtNudge: (Long) -> Unit,
    onResetBtNudge: () -> Unit,
    onLeaveOrStop: () -> Unit,
) {
    uiState.errorMessage?.takeIf { it.isNotBlank() }?.let { err ->
        Text(err, color = Color(0xFFFFB4AB), style = MaterialTheme.typography.bodyMedium)
    }
    busyMessage?.let { msg ->
        Text(msg, color = Color(0xFF4FC3F7), style = MaterialTheme.typography.bodyMedium)
    }
    uiState.pendingGuestSasCode?.let { sas ->
        Surface(
            color = Color(0xFF1D2A3F),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("Confirm this code on the Host", color = Color.White.copy(alpha = 0.85f))
                Text(
                    text = if (sas.length == 6) "${sas.substring(0, 3)}-${sas.substring(3)}" else sas,
                    color = Color(0xFF4FC3F7),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 30.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }

    if (uiState.isHost) {
        val countLabel = if (uiState.peers.isEmpty()) {
            "Watch Party live · waiting for partner"
        } else {
            "Watch Party live · ${uiState.peers.size + 1} watching"
        }
        Text(
            text = countLabel + (uiState.attributionBadge()?.let { " · $it" } ?: ""),
            color = Color(0xFF4FC3F7),
            fontWeight = FontWeight.SemiBold,
        )
        if (uiState.showDisconnectGracePrompt) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TvDialogActionButton("Keep waiting", onKeepWaiting)
                TvDialogActionButton("Continue solo", onContinueSolo, primary = true)
            }
        } else if (uiState.showBarrierTimeoutBanner) {
            TvDialogActionButton("Continue solo", onContinueSolo, primary = true)
        }
        uiState.pendingApprovals.forEach { pending ->
            Surface(
                color = Color(0xFF1D2A3F),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "${pending.deviceName} wants to join — Code: ${pending.sasCode}",
                        color = Color.White,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TvDialogActionButton("Approve", { onApprovePeer(pending.pairId) }, primary = true)
                        TvDialogActionButton("Reject", { onRejectPeer(pending.pairId) })
                    }
                }
            }
        }
        uiState.qrPayloadText?.let { qrText ->
            val qrBitmap = rememberQrBitmap(
                content = qrText,
                size = 640,
                backgroundColor = 0xFFF0F0F0.toInt(),
                margin = 4,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (qrBitmap != null) {
                    Image(
                        bitmap = qrBitmap,
                        contentDescription = "Watch Together Host QR",
                        filterQuality = androidx.compose.ui.graphics.FilterQuality.None,
                        modifier = Modifier.size(180.dp),
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Scan from a phone or pick this TV from Watch Together", color = Color.White.copy(alpha = 0.82f))
                    uiState.hostEndpointIp?.let { ip ->
                        Text(
                            "$ip:${uiState.hostHttpPort ?: 0}",
                            color = Color.White.copy(alpha = 0.72f),
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                    TvDialogActionButton("New QR Code", onRotateQr)
                }
            }
        }
        TvDialogActionButton("End Watch Party", onLeaveOrStop, primary = true)
        return
    }

    if (uiState.isGuest) {
        Text(
            text = "Watching Together" + (uiState.attributionBadge()?.let { " · $it" } ?: ""),
            color = Color(0xFF4FC3F7),
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = "Sync Nudge: ${if (uiState.btNudgeMs >= 0) "+${uiState.btNudgeMs}" else "${uiState.btNudgeMs}"} ms",
            color = Color.White,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TvDialogActionButton("-25 ms", { onAdjustBtNudge(-25L) })
            TvDialogActionButton("Reset", onResetBtNudge)
            TvDialogActionButton("+25 ms", { onAdjustBtNudge(25L) })
        }
        TvDialogActionButton("Leave Watch Party", onLeaveOrStop, primary = true)
        return
    }

    if (canHostCurrentItem && hostOptions != null) {
        Text("Start a Watch Party", color = Color.White, fontWeight = FontWeight.SemiBold)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TvDialogActionButton(
                label = "Host from This Device",
                onClick = onStartHostFromDevice,
                primary = hostOptions.canHostFromDevice,
                enabled = hostOptions.canHostFromDevice,
                modifier = if (initialFocus != null) Modifier.focusRequester(initialFocus) else Modifier,
            )
            TvDialogActionButton(
                label = "Jellyfin SyncPlay",
                onClick = onStartJellyfinSyncPlay,
                primary = !hostOptions.canHostFromDevice && hostOptions.canUseJellyfinSyncPlay,
                enabled = hostOptions.canUseJellyfinSyncPlay,
            )
            if (onRefreshParties != null) {
                TvDialogActionButton("Refresh", onRefreshParties)
            }
        }
        Text(
            text = "From this device: ${WatchTogetherRoutingPolicy.describeHostDeviceOption(hostOptions.hostDevicePlan)}",
            color = Color.White.copy(alpha = 0.72f),
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            text = "Jellyfin SyncPlay: ${WatchTogetherRoutingPolicy.describeJellyfinSyncPlayOption(hostOptions.jellyfinSyncPlayPlan)}",
            color = Color.White.copy(alpha = 0.72f),
            style = MaterialTheme.typography.bodySmall,
        )
    }

    Text("Join a Watch Party", color = Color.White, fontWeight = FontWeight.SemiBold)
    val hasAnyParty = discoveredHosts.isNotEmpty() || (jellyfinGroups.isNotEmpty() && onJoinJellyfinGroup != null)
    if (!hasAnyParty) {
        Text(
            text = if (jellyfinLoading) {
                "Looking for active Watch Parties…"
            } else {
                "Looking for nearby or server Watch Parties… (Select one to join)"
            },
            color = Color.White.copy(alpha = 0.72f),
            style = MaterialTheme.typography.bodyMedium,
        )
    } else {
        discoveredHosts.forEach { host ->
            TvSelectablePartyRow(
                title = host.hostName,
                subtitle = "Nearby · ${host.ip}:${host.httpPort}",
                actionLabel = "Join",
                onClick = { onJoinLanHost(host.ip, host.httpPort) },
            )
        }
        if (onJoinJellyfinGroup != null) {
            jellyfinGroups.forEach { group ->
                TvSelectablePartyRow(
                    title = group.name,
                    subtitle = "Server · ${group.participants.size} watching",
                    actionLabel = "Join",
                    onClick = { onJoinJellyfinGroup(group.id) },
                )
            }
        }
    }
}

@Composable
private fun TvSelectablePartyRow(
    title: String,
    subtitle: String,
    actionLabel: String,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    Surface(
        onClick = onClick,
        interactionSource = interactionSource,
        shape = RoundedCornerShape(14.dp),
        color = if (isFocused) Color(0xFF28374E) else Color(0xFF1C2331),
        modifier = Modifier
            .fillMaxWidth()
            .border(
                width = if (isFocused) 2.dp else 1.dp,
                color = if (isFocused) Color(0xFF4FC3F7) else Color.White.copy(alpha = 0.12f),
                shape = RoundedCornerShape(14.dp),
            ),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                Text(title, color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(subtitle, color = Color.White.copy(alpha = 0.7f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(actionLabel, color = Color(0xFF4FC3F7), fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun TvDialogActionButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    enabled: Boolean = true,
) {
    if (primary) {
        Button(
            onClick = onClick,
            enabled = enabled,
            modifier = modifier,
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1976D2)),
        ) {
            Text(label, color = Color.White)
        }
    } else {
        OutlinedButton(onClick = onClick, enabled = enabled, modifier = modifier) {
            Text(label, color = Color.White)
        }
    }
}
