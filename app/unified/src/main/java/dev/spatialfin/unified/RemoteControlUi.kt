package dev.spatialfin.unified

import android.os.SystemClock
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Audiotrack
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Forward10
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material.icons.rounded.SettingsRemote
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.xr.compose.spatial.SpatialDialog
import coil3.compose.AsyncImage
import dev.jdtech.jellyfin.models.SpatialFinChapter
import dev.jdtech.jellyfin.models.SpatialFinMediaStream
import dev.jdtech.jellyfin.presentation.shell.RemoteControlOverlaySlot
import dev.jdtech.jellyfin.remote.RemoteBannerMode
import dev.jdtech.jellyfin.remote.RemoteControlSessionCoordinator
import dev.jdtech.jellyfin.remote.RemotePlaybackClock
import dev.jdtech.jellyfin.remote.RemotePlaybackClockState
import dev.spatialfin.unified.remote.RemoteArtworkLoader
import java.util.Locale
import kotlinx.coroutines.delay
import org.jellyfin.sdk.model.api.GeneralCommandType
import org.jellyfin.sdk.model.api.MediaStreamType
import org.jellyfin.sdk.model.api.PlaystateCommand
import org.jellyfin.sdk.model.api.SessionInfoDto

@Composable
fun RemoteControlOverlayHost(
    coordinator: RemoteControlSessionCoordinator,
    isTv: Boolean,
    isXrFullSpace: Boolean,
    onCollapseFocusRestore: (() -> Unit)? = null,
    slot: RemoteControlOverlaySlot = RemoteControlOverlaySlot.ALL,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val bannerMode by coordinator.bannerMode.collectAsStateWithLifecycle()
    val activeSession by coordinator.activeRemoteSession.collectAsStateWithLifecycle()
    val availableSessions by coordinator.activeRemoteSessions.collectAsStateWithLifecycle()
    val clockState by coordinator.playbackClockState.collectAsStateWithLifecycle()
    val mediaStreams by coordinator.activeMediaStreams.collectAsStateWithLifecycle()
    val chapters by coordinator.activeChapters.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }

    val renderBannerAndSheet = slot != RemoteControlOverlaySlot.PILL_ONLY
    val renderPill = slot != RemoteControlOverlaySlot.BANNER_AND_SHEET

    // Track whether the banner/pill currently holds focus on TV so focus restores cleanly if the session disappears.
    var overlayHadFocus by remember { mutableStateOf(false) }
    var showBannerSessionPicker by remember { mutableStateOf(false) }

    LaunchedEffect(bannerMode, availableSessions.size) {
        if (bannerMode != RemoteBannerMode.BANNER_OPEN || availableSessions.size <= 1) {
            showBannerSessionPicker = false
        }
    }

    LaunchedEffect(bannerMode) {
        if (isTv && bannerMode == RemoteBannerMode.HIDDEN && overlayHadFocus) {
            overlayHadFocus = false
            onCollapseFocusRestore?.invoke()
        }
    }

    if (renderBannerAndSheet) {
        LaunchedEffect(coordinator, bannerMode) {
            coordinator.commandFeedback.collect { message ->
                if (bannerMode == RemoteBannerMode.SHEET_OPEN) {
                    snackbarHostState.showSnackbar(message)
                } else {
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    when (bannerMode) {
        RemoteBannerMode.HIDDEN -> Unit
        RemoteBannerMode.BANNER_OPEN -> {
            if (!renderBannerAndSheet) return
            val session = activeSession ?: return
            RemoteControlBanner(
                session = session,
                isOtherUser = !coordinator.isOwnUser(session),
                availableSessionCount = availableSessions.size,
                isPaused = clockState?.isPaused ?: (session.playState?.isPaused == true),
                baseUrl = coordinator.baseUrl,
                accessToken = coordinator.accessToken,
                isTv = isTv,
                onFocusChanged = { overlayHadFocus = it },
                onOpenSheet = { coordinator.openSheet(session.id) },
                onOpenSessionPicker = {
                    coordinator.refreshSessions()
                    showBannerSessionPicker = true
                },
                onTogglePlayPause = { session.id?.let { coordinator.togglePlayPause(it) } },
                onCollapse = {
                    coordinator.collapseBanner()
                    if (isTv) onCollapseFocusRestore?.invoke()
                },
                modifier = modifier,
            )
            if (showBannerSessionPicker && availableSessions.size > 1) {
                RemoteSessionPickerDialog(
                    sessions = availableSessions,
                    selectedSessionId = session.id,
                    isOwnUser = { coordinator.isOwnUser(it) },
                    isTv = isTv,
                    isXrFullSpace = isXrFullSpace,
                    onSelectSession = { sessionId ->
                        showBannerSessionPicker = false
                        coordinator.selectRemoteSession(sessionId)
                    },
                    onDismiss = { showBannerSessionPicker = false },
                )
            }
        }
        RemoteBannerMode.COLLAPSED_PILL -> {
            if (!renderPill) return
            RemoteControlCollapsedPill(
                session = activeSession,
                isOtherUser = activeSession?.let { !coordinator.isOwnUser(it) } == true,
                availableCount = availableSessions.size,
                isTv = isTv,
                onFocusChanged = { overlayHadFocus = it },
                onActivate = { coordinator.activateCollapsedPill() },
                modifier = modifier,
            )
        }
        RemoteBannerMode.SHEET_OPEN -> {
            if (!renderBannerAndSheet) return
            val dismissSheet = {
                coordinator.closeSheet()
                if (isTv) onCollapseFocusRestore?.invoke()
            }
            RemoteControlSheet(
                session = activeSession,
                availableSessions = availableSessions,
                isOwnUser = { coordinator.isOwnUser(it) },
                clockState = clockState,
                baseUrl = coordinator.baseUrl,
                accessToken = coordinator.accessToken,
                mediaStreams = mediaStreams,
                chapters = chapters,
                isTv = isTv,
                isXrFullSpace = isXrFullSpace,
                snackbarHostState = snackbarHostState,
                onSelectSession = { coordinator.selectRemoteSession(it) },
                onPlayStateCommand = { cmd ->
                    activeSession?.id?.let { coordinator.sendPlaystateCommand(it, cmd) }
                },
                onGeneralCommand = { cmd, args ->
                    activeSession?.id?.let { coordinator.sendGeneralCommand(it, cmd, args) }
                },
                onSeekTo = { ticks, immediate ->
                    activeSession?.id?.let { coordinator.seekTo(it, ticks, immediate = immediate) }
                },
                onSeekBy = { deltaSec ->
                    activeSession?.id?.let { coordinator.seekBy(it, deltaSec) }
                },
                onSetVolume = { vol, immediate ->
                    activeSession?.id?.let { coordinator.setVolume(it, vol, immediate = immediate) }
                },
                onAdjustVolumeBy = { delta ->
                    activeSession?.id?.let { coordinator.adjustVolumeBy(it, delta) }
                },
                onToggleMute = {
                    activeSession?.id?.let { coordinator.toggleMute(it) }
                },
                onDismiss = dismissSheet,
            )
        }
    }
}

@Composable
fun RemoteControlBanner(
    session: SessionInfoDto,
    isOtherUser: Boolean,
    availableSessionCount: Int,
    isPaused: Boolean,
    baseUrl: String,
    accessToken: String?,
    isTv: Boolean,
    onFocusChanged: (Boolean) -> Unit,
    onOpenSheet: () -> Unit,
    onOpenSessionPicker: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onCollapse: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val nowPlaying = session.nowPlayingItem ?: return
    val imageRequest = remember(context, nowPlaying, baseUrl, accessToken) {
        RemoteArtworkLoader.buildImageRequest(context, nowPlaying, baseUrl, accessToken)
    }

    val subtitle = remember(session, isOtherUser) {
        buildString {
            append("Playing on ${session.remoteDeviceLabel()}")
            if (isOtherUser && !session.userName.isNullOrBlank()) {
                append(" · ${session.userName}")
            }
        }
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .onFocusChanged { onFocusChanged(it.hasFocus) },
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
        tonalElevation = 4.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // Focus Target #1: Artwork + Title + Device Info -> opens expanded remote sheet.
            Row(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .remoteFocusRing(isTv)
                    .clickable(onClick = onOpenSheet)
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center,
                ) {
                    if (imageRequest != null) {
                        AsyncImage(
                            model = imageRequest,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Icon(
                            Icons.Rounded.SettingsRemote,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = nowPlaying.name ?: "Unknown Title",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // Direct device switcher when 2+ remotes are active.
            if (availableSessionCount > 1) {
                Surface(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .remoteFocusRing(isTv, RoundedCornerShape(50))
                        .clickable(onClick = onOpenSessionPicker),
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.primaryContainer,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            Icons.Rounded.SwapHoriz,
                            contentDescription = "Switch remote device ($availableSessionCount active)",
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = "$availableSessionCount",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                }
            }

            // Focus Target #2: Play/Pause.
            IconButton(
                onClick = onTogglePlayPause,
                modifier = Modifier.remoteFocusRing(isTv, RoundedCornerShape(50)),
            ) {
                Icon(
                    if (isPaused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                    contentDescription = if (isPaused) "Play" else "Pause",
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }

            // Focus Target #3: Minimize/Collapse chevron (never ambiguous X).
            IconButton(
                onClick = onCollapse,
                modifier = Modifier.remoteFocusRing(isTv, RoundedCornerShape(50)),
            ) {
                Icon(
                    Icons.Rounded.KeyboardArrowDown,
                    contentDescription = "Minimize remote banner",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
fun RemoteControlCollapsedPill(
    session: SessionInfoDto?,
    isOtherUser: Boolean,
    availableCount: Int,
    isTv: Boolean,
    onFocusChanged: (Boolean) -> Unit,
    onActivate: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val extraCount = if (session != null) (availableCount - 1).coerceAtLeast(0) else 0
    val label = remember(session, isOtherUser, availableCount) {
        if (session == null) {
            if (availableCount == 1) "Remote · 1 device" else "Remote · $availableCount devices"
        } else {
            buildString {
                append("Remote · ${session.remoteDeviceLabel()}")
                if (isOtherUser && !session.userName.isNullOrBlank()) {
                    append(" · ${session.userName}")
                }
            }
        }
    }

    Surface(
        modifier = modifier
            .onFocusChanged { onFocusChanged(it.hasFocus) }
            .clip(RoundedCornerShape(50))
            .remoteFocusRing(isTv, RoundedCornerShape(50))
            .clickable(onClick = onActivate),
        shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)),
        tonalElevation = 4.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                Icons.Rounded.SettingsRemote,
                contentDescription = "Open remote control",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (extraCount > 0) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.primaryContainer,
                ) {
                    Text(
                        text = "+$extraCount",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }
            if (session != null) {
                Icon(
                    Icons.Rounded.KeyboardArrowUp,
                    contentDescription = "Restore remote banner",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
private fun RemoteControlSheet(
    session: SessionInfoDto?,
    availableSessions: List<SessionInfoDto>,
    isOwnUser: (SessionInfoDto) -> Boolean,
    clockState: RemotePlaybackClockState?,
    baseUrl: String,
    accessToken: String?,
    mediaStreams: List<SpatialFinMediaStream>,
    chapters: List<SpatialFinChapter>,
    isTv: Boolean,
    isXrFullSpace: Boolean,
    snackbarHostState: SnackbarHostState,
    onSelectSession: (String) -> Unit,
    onPlayStateCommand: (PlaystateCommand) -> Unit,
    onGeneralCommand: (GeneralCommandType, Map<String, String>?) -> Unit,
    onSeekTo: (Long, Boolean) -> Unit,
    onSeekBy: (Long) -> Unit,
    onSetVolume: (Int, Boolean) -> Unit,
    onAdjustVolumeBy: (Int) -> Unit,
    onToggleMute: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetContent: @Composable (Modifier) -> Unit = { contentModifier ->
        Surface(
            modifier = contentModifier,
            color = MaterialTheme.colorScheme.surface,
            shape = if (isXrFullSpace) RoundedCornerShape(28.dp) else RoundedCornerShape(0.dp),
        ) {
            Scaffold(
                snackbarHost = { SnackbarHost(snackbarHostState) },
                containerColor = MaterialTheme.colorScheme.surface,
                contentWindowInsets = WindowInsets.safeDrawing,
            ) { innerPadding ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                ) {
                    var showHeaderSessionPicker by remember { mutableStateOf(false) }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Remote Control",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (session != null && availableSessions.size > 1) {
                                Surface(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(50))
                                        .remoteFocusRing(isTv, RoundedCornerShape(50))
                                        .clickable { showHeaderSessionPicker = true },
                                    shape = RoundedCornerShape(50),
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Icon(
                                            Icons.Rounded.SwapHoriz,
                                            contentDescription = "Switch device",
                                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Text(
                                            text = "${availableSessions.size} devices",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        )
                                    }
                                }
                            }
                            IconButton(
                                onClick = onDismiss,
                                modifier = Modifier.remoteFocusRing(isTv, RoundedCornerShape(50)),
                            ) {
                                Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = "Close remote")
                            }
                        }
                    }

                    if (showHeaderSessionPicker && session != null && availableSessions.size > 1) {
                        RemoteSessionPickerDialog(
                            sessions = availableSessions,
                            selectedSessionId = session.id,
                            isOwnUser = isOwnUser,
                            isTv = isTv,
                            isXrFullSpace = isXrFullSpace,
                            onSelectSession = { sessionId ->
                                showHeaderSessionPicker = false
                                onSelectSession(sessionId)
                            },
                            onDismiss = { showHeaderSessionPicker = false },
                        )
                    }

                    if (session == null) {
                        UnboundSessionPickerBody(
                            availableSessions = availableSessions,
                            isOwnUser = isOwnUser,
                            isTv = isTv,
                            onSelectSession = onSelectSession,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        RemoteControlView(
                            session = session,
                            availableSessions = availableSessions,
                            isOwnUser = isOwnUser,
                            clockState = clockState,
                            baseUrl = baseUrl,
                            accessToken = accessToken,
                            mediaStreams = mediaStreams,
                            chapters = chapters,
                            isTv = isTv,
                            isXrFullSpace = isXrFullSpace,
                            onSelectSession = onSelectSession,
                            onPlayStateCommand = onPlayStateCommand,
                            onGeneralCommand = onGeneralCommand,
                            onSeekTo = onSeekTo,
                            onSeekBy = onSeekBy,
                            onSetVolume = onSetVolume,
                            onAdjustVolumeBy = onAdjustVolumeBy,
                            onToggleMute = onToggleMute,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }
    }

    if (isXrFullSpace) {
        SpatialDialog(onDismissRequest = onDismiss) {
            sheetContent(Modifier.size(width = 800.dp, height = 824.dp))
        }
    } else {
        Dialog(
            onDismissRequest = onDismiss,
            properties = DialogProperties(
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false,
            ),
        ) {
            sheetContent(Modifier.fillMaxSize())
        }
    }
}

@Composable
private fun UnboundSessionPickerBody(
    availableSessions: List<SessionInfoDto>,
    isOwnUser: (SessionInfoDto) -> Boolean,
    isTv: Boolean,
    onSelectSession: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(horizontal = 24.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "Choose a SpatialFin device to control",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
        )
        GroupedSessionList(
            sessions = availableSessions,
            selectedSessionId = null,
            isOwnUser = isOwnUser,
            isTv = isTv,
            onSelectSession = onSelectSession,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RemoteControlView(
    session: SessionInfoDto,
    availableSessions: List<SessionInfoDto>,
    isOwnUser: (SessionInfoDto) -> Boolean,
    clockState: RemotePlaybackClockState?,
    baseUrl: String,
    accessToken: String?,
    mediaStreams: List<SpatialFinMediaStream>,
    chapters: List<SpatialFinChapter> = emptyList(),
    isTv: Boolean = false,
    isXrFullSpace: Boolean = false,
    onSelectSession: (String) -> Unit,
    onPlayStateCommand: (PlaystateCommand) -> Unit,
    onGeneralCommand: (GeneralCommandType, Map<String, String>?) -> Unit,
    onSeekTo: (Long, Boolean) -> Unit = { _, _ -> },
    onSeekBy: (Long) -> Unit = {},
    onSetVolume: (Int, Boolean) -> Unit = { _, _ -> },
    onAdjustVolumeBy: (Int) -> Unit = {},
    onToggleMute: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val nowPlaying = session.nowPlayingItem
    val playState = session.playState

    if (nowPlaying == null) {
        Box(
            modifier = modifier.fillMaxWidth().padding(16.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                "Nothing is currently playing on ${session.remoteDeviceLabel()}",
                style = MaterialTheme.typography.bodyLarge,
            )
        }
        return
    }

    val playPauseFocusRequester = remember { FocusRequester() }
    LaunchedEffect(isTv, session.id) {
        if (isTv) {
            runCatching { playPauseFocusRequester.requestFocus() }
        }
    }

    val imageRequest = remember(context, nowPlaying, baseUrl, accessToken) {
        RemoteArtworkLoader.buildImageRequest(context, nowPlaying, baseUrl, accessToken)
    }
    var imageFailed by remember(imageRequest) { mutableStateOf(false) }

    val audioStreams = remember(mediaStreams) {
        mediaStreams.filter { it.type == MediaStreamType.AUDIO && it.index != null }
    }
    val subtitleStreams = remember(mediaStreams) {
        mediaStreams.filter { it.type == MediaStreamType.SUBTITLE && it.index != null }
    }
    val currentAudioIndex = playState?.audioStreamIndex
    val currentSubtitleIndex = playState?.subtitleStreamIndex
    val currentAudio = audioStreams.firstOrNull { it.index == currentAudioIndex }
    val currentSubtitle = subtitleStreams.firstOrNull { it.index == currentSubtitleIndex }

    val isPaused = clockState?.isPaused ?: (playState?.isPaused == true)
    val isMuted = clockState?.isMuted ?: (playState?.isMuted == true)
    val initialVolume = clockState?.volumePercent ?: (playState?.volumeLevel ?: 100)
    val durationTicks = clockState?.durationMs?.times(RemotePlaybackClock.TICKS_PER_MILLISECOND)
        ?: (nowPlaying.runTimeTicks?.takeIf { it > 0L } ?: 0L)

    var tickElapsedMs by remember(clockState) { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(clockState, isPaused) {
        while (!isPaused && clockState != null) {
            tickElapsedMs = SystemClock.elapsedRealtime()
            delay(500L)
        }
    }

    val livePositionTicks = remember(clockState, tickElapsedMs, playState?.positionTicks) {
        clockState?.currentPositionMs(tickElapsedMs)?.times(RemotePlaybackClock.TICKS_PER_MILLISECOND)
            ?: (playState?.positionTicks ?: 0L)
    }

    var scrubbingPositionTicks by remember(session.id, nowPlaying.id) { mutableStateOf<Long?>(null) }
    var scrubbingVolumePercent by remember(session.id) { mutableStateOf<Float?>(null) }
    var showChapterDialog by remember { mutableStateOf(false) }
    var showAudioDialog by remember { mutableStateOf(false) }
    var showSubtitleDialog by remember { mutableStateOf(false) }

    val activePositionTicks = scrubbingPositionTicks ?: livePositionTicks
    val activeVolumePercent = scrubbingVolumePercent?.toInt() ?: initialVolume

    val activeChapter = remember(chapters, activePositionTicks) {
        if (chapters.isEmpty()) {
            null
        } else {
            val activeMs = activePositionTicks / RemotePlaybackClock.TICKS_PER_MILLISECOND
            chapters.lastOrNull { it.startPosition <= activeMs } ?: chapters.firstOrNull()
        }
    }

    val isOtherUser = !isOwnUser(session)
    val devicePillText = remember(session, isOtherUser) {
        buildString {
            append("Playing on ${session.remoteDeviceLabel()}")
            if (isOtherUser && !session.userName.isNullOrBlank()) {
                append(" · ${session.userName}")
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        if (imageRequest != null && !imageFailed) {
            AsyncImage(
                model = imageRequest,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .blur(70.dp)
                    .alpha(0.22f),
            )
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            MaterialTheme.colorScheme.surface.copy(alpha = 0.25f),
                            MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                            MaterialTheme.colorScheme.background.copy(alpha = 0.96f),
                        ),
                    ),
                ),
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (availableSessions.size > 1) {
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    items(availableSessions.size, key = { idx -> availableSessions[idx].id ?: "tab_$idx" }) { idx ->
                        val candidate = availableSessions[idx]
                        val selected = candidate.id == session.id
                        val candidateOtherUser = !isOwnUser(candidate)
                        val title = buildString {
                            append(candidate.remoteDeviceLabel())
                            if (candidateOtherUser && !candidate.userName.isNullOrBlank()) {
                                append(" · ${candidate.userName}")
                            }
                        }
                        Surface(
                            modifier = Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .remoteFocusRing(isTv, RoundedCornerShape(14.dp))
                                .clickable {
                                    candidate.id?.let(onSelectSession)
                                },
                            shape = RoundedCornerShape(14.dp),
                            color = if (selected) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.75f)
                            },
                            border = BorderStroke(
                                width = if (selected) 1.5.dp else 1.dp,
                                color = if (selected) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                                },
                            ),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    Icons.Rounded.SettingsRemote,
                                    contentDescription = null,
                                    tint = if (selected) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.size(16.dp),
                                )
                                Column {
                                    Text(
                                        text = title,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                        color = if (selected) {
                                            MaterialTheme.colorScheme.onPrimaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = candidate.nowPlayingItem?.name ?: "Remote playback",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (selected) {
                                            MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (selected) {
                                    Icon(
                                        Icons.Rounded.Check,
                                        contentDescription = "Selected device",
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            } else {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.7f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Rounded.SettingsRemote,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = devicePillText,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // Cover Art Poster Card
            Box(
                modifier = Modifier
                    .size(200.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                if (imageRequest != null && !imageFailed) {
                    AsyncImage(
                        model = imageRequest,
                        contentDescription = "Cover Art",
                        contentScale = ContentScale.Crop,
                        onError = { imageFailed = true },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                if (imageRequest == null || imageFailed) {
                    Icon(
                        Icons.Rounded.SettingsRemote,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(64.dp),
                    )
                }
            }

            // Title and Metadata
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = nowPlaying.name ?: "Unknown Title",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )

                val subtitleText = remember(nowPlaying) {
                    buildList {
                        if (!nowPlaying.seriesName.isNullOrEmpty()) add(nowPlaying.seriesName)
                        val seasonNum = nowPlaying.parentIndexNumber
                        val episodeNum = nowPlaying.indexNumber
                        if (seasonNum != null && episodeNum != null) {
                            add("S${seasonNum}:E${episodeNum}")
                        } else if (!nowPlaying.seasonName.isNullOrEmpty()) {
                            add(nowPlaying.seasonName)
                        }
                    }.joinToString(" · ")
                }

                if (subtitleText.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = subtitleText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Row(
                    modifier = Modifier.padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    nowPlaying.productionYear?.let { year -> BadgeChip(text = year.toString()) }
                    nowPlaying.officialRating?.takeIf { it.isNotBlank() }?.let { BadgeChip(text = it) }
                    currentAudio?.let { audio ->
                        BadgeChip(text = audio.language.takeIf { it.isNotBlank() }?.uppercase() ?: "AUDIO")
                    }
                    currentSubtitle?.let { sub ->
                        BadgeChip(text = sub.language.takeIf { it.isNotBlank() }?.uppercase() ?: "SUB")
                    }
                }
            }

            // Playback Progress Timeline (with D-pad Left/Right ±10s stepping on TV)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp)
                    .remoteFocusRing(isTv, RoundedCornerShape(12.dp))
                    .onPreviewKeyEvent { event ->
                        if (isTv && event.type == KeyEventType.KeyDown && durationTicks > 0L) {
                            when (event.key) {
                                Key.DirectionLeft -> {
                                    onSeekBy(-10)
                                    true
                                }
                                Key.DirectionRight -> {
                                    onSeekBy(10)
                                    true
                                }
                                else -> false
                            }
                        } else {
                            false
                        }
                    }
                    .then(if (isTv) Modifier.focusable() else Modifier),
            ) {
                val maxRange = durationTicks.coerceAtLeast(1L).toFloat()
                val progressFraction =
                    (activePositionTicks.coerceIn(0L, durationTicks.coerceAtLeast(1L)).toFloat() / maxRange)
                        .coerceIn(0f, 1f)
                val seekSliderState = rememberSliderState(value = progressFraction)
                if (!seekSliderState.isDragging) seekSliderState.value = progressFraction

                Slider(
                    state = seekSliderState,
                    onValueChange = { newFraction ->
                        seekSliderState.value = newFraction
                        scrubbingPositionTicks = (newFraction * maxRange).toLong()
                    },
                    onValueChangeFinished = {
                        scrubbingPositionTicks?.let { target ->
                            onSeekTo(target, true)
                        }
                        scrubbingPositionTicks = null
                    },
                    enabled = durationTicks > 0L,
                    colors = SliderDefaults.colors(
                        thumbColor = MaterialTheme.colorScheme.primary,
                        activeTrackColor = MaterialTheme.colorScheme.primary,
                        inactiveTrackColor = MaterialTheme.colorScheme.surfaceVariant,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = formatTicks(activePositionTicks),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (durationTicks > 0L) {
                        val remainingTicks = (durationTicks - activePositionTicks).coerceAtLeast(0L)
                        Text(
                            text = "-${formatTicks(remainingTicks)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        )
                    }
                    Text(
                        text = formatTicks(durationTicks),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Transport Controls (-10s, Prev, Play/Pause, Next, +10s, Stop)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = { onSeekBy(-10) },
                    modifier = Modifier.size(48.dp).remoteFocusRing(isTv, RoundedCornerShape(50)),
                ) {
                    Icon(Icons.Rounded.Replay10, contentDescription = "Rewind 10s")
                }

                IconButton(
                    onClick = { onPlayStateCommand(PlaystateCommand.PREVIOUS_TRACK) },
                    modifier = Modifier.size(48.dp).remoteFocusRing(isTv, RoundedCornerShape(50)),
                ) {
                    Icon(Icons.Rounded.SkipPrevious, contentDescription = "Previous Track")
                }

                FilledIconButton(
                    onClick = { onPlayStateCommand(PlaystateCommand.PLAY_PAUSE) },
                    modifier = Modifier
                        .size(68.dp)
                        .focusRequester(playPauseFocusRequester)
                        .remoteFocusRing(isTv, RoundedCornerShape(50)),
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    ),
                ) {
                    Icon(
                        if (isPaused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                        contentDescription = if (isPaused) "Play" else "Pause",
                        modifier = Modifier.size(36.dp),
                    )
                }

                IconButton(
                    onClick = { onPlayStateCommand(PlaystateCommand.NEXT_TRACK) },
                    modifier = Modifier.size(48.dp).remoteFocusRing(isTv, RoundedCornerShape(50)),
                ) {
                    Icon(Icons.Rounded.SkipNext, contentDescription = "Next Track")
                }

                IconButton(
                    onClick = { onSeekBy(10) },
                    modifier = Modifier.size(48.dp).remoteFocusRing(isTv, RoundedCornerShape(50)),
                ) {
                    Icon(Icons.Rounded.Forward10, contentDescription = "Forward 10s")
                }

                IconButton(
                    onClick = { onPlayStateCommand(PlaystateCommand.STOP) },
                    modifier = Modifier.size(48.dp).remoteFocusRing(isTv, RoundedCornerShape(50)),
                ) {
                    Icon(
                        Icons.Rounded.Stop,
                        contentDescription = "Stop playback",
                        tint = MaterialTheme.colorScheme.error,
                    )
                }
            }

            // Chapters, Audio, and Subtitles Picker Row (Modal dialogs for TV D-pad focus safety)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (chapters.isNotEmpty()) {
                    OutlinedButton(
                        onClick = { showChapterDialog = true },
                        modifier = Modifier
                            .weight(1f)
                            .remoteFocusRing(isTv, RoundedCornerShape(12.dp)),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                    ) {
                        Icon(Icons.Rounded.Bookmark, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = activeChapter?.name ?: "Chapters (${chapters.size})",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }

                OutlinedButton(
                    onClick = { showAudioDialog = true },
                    enabled = audioStreams.isNotEmpty(),
                    modifier = Modifier
                        .weight(1f)
                        .remoteFocusRing(isTv, RoundedCornerShape(12.dp)),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                ) {
                    Icon(Icons.Rounded.Audiotrack, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = currentAudio?.remoteTrackLabel() ?: "Audio",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelMedium,
                    )
                }

                OutlinedButton(
                    onClick = { showSubtitleDialog = true },
                    enabled = subtitleStreams.isNotEmpty(),
                    modifier = Modifier
                        .weight(1f)
                        .remoteFocusRing(isTv, RoundedCornerShape(12.dp)),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                ) {
                    Icon(Icons.Rounded.Subtitles, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = currentSubtitle?.remoteTrackLabel()
                            ?: if (currentSubtitleIndex == null || currentSubtitleIndex < 0) {
                                "Subtitles off"
                            } else {
                                "Subtitles"
                            },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }

            // Volume Control Row (with D-pad Left/Right ±5% stepping on TV)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = onToggleMute,
                    modifier = Modifier.remoteFocusRing(isTv, RoundedCornerShape(50)),
                ) {
                    Icon(
                        if (isMuted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                        contentDescription = if (isMuted) "Unmute" else "Mute",
                        tint = if (isMuted) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                val volumeSliderState = rememberSliderState(
                    value = activeVolumePercent.toFloat(),
                    trackRange = 0f..100f,
                )
                if (!volumeSliderState.isDragging) volumeSliderState.value = activeVolumePercent.toFloat()

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .remoteFocusRing(isTv, RoundedCornerShape(12.dp))
                        .onPreviewKeyEvent { event ->
                            if (isTv && event.type == KeyEventType.KeyDown) {
                                when (event.key) {
                                    Key.DirectionLeft -> {
                                        onAdjustVolumeBy(-5)
                                        true
                                    }
                                    Key.DirectionRight -> {
                                        onAdjustVolumeBy(5)
                                        true
                                    }
                                    else -> false
                                }
                            } else {
                                false
                            }
                        }
                        .then(if (isTv) Modifier.focusable() else Modifier),
                ) {
                    Slider(
                        state = volumeSliderState,
                        onValueChange = {
                            volumeSliderState.value = it
                            scrubbingVolumePercent = it
                        },
                        onValueChangeFinished = {
                            scrubbingVolumePercent?.let { vol -> onSetVolume(vol.toInt(), true) }
                            scrubbingVolumePercent = null
                        },
                        modifier = Modifier.fillMaxWidth(),
                        colors = SliderDefaults.colors(
                            thumbColor = MaterialTheme.colorScheme.onSurface,
                            activeTrackColor = MaterialTheme.colorScheme.onSurface,
                            inactiveTrackColor = MaterialTheme.colorScheme.surfaceVariant,
                        ),
                    )
                }

                Spacer(Modifier.width(8.dp))
                Text(
                    text = "$activeVolumePercent%",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.width(36.dp),
                    textAlign = TextAlign.End,
                )
            }
        }
    }

    if (showChapterDialog && chapters.isNotEmpty()) {
        ChapterSelectionDialog(
            chapters = chapters,
            activeChapter = activeChapter,
            accessToken = accessToken,
            isTv = isTv,
            onSelectChapter = { chapter ->
                showChapterDialog = false
                onSeekTo(chapter.startPosition * RemotePlaybackClock.TICKS_PER_MILLISECOND, true)
            },
            onDismiss = { showChapterDialog = false },
        )
    }

    if (showAudioDialog && audioStreams.isNotEmpty()) {
        RemoteTrackPickerDialog(
            title = "Select Audio Track",
            options = audioStreams.map { stream ->
                RemotePickerOption(
                    id = stream.index ?: -1,
                    label = stream.remoteTrackLabel(),
                    selected = stream.index == currentAudioIndex,
                )
            },
            isTv = isTv,
            onSelect = { index ->
                showAudioDialog = false
                onGeneralCommand(
                    GeneralCommandType.SET_AUDIO_STREAM_INDEX,
                    mapOf("AudioStreamIndex" to index.toString()),
                )
            },
            onDismiss = { showAudioDialog = false },
        )
    }

    if (showSubtitleDialog && subtitleStreams.isNotEmpty()) {
        val options = buildList {
            add(
                RemotePickerOption(
                    id = -1,
                    label = "None",
                    selected = currentSubtitleIndex == null || currentSubtitleIndex < 0,
                ),
            )
            subtitleStreams.forEach { stream ->
                add(
                    RemotePickerOption(
                        id = stream.index ?: -1,
                        label = stream.remoteTrackLabel(),
                        selected = stream.index == currentSubtitleIndex,
                    ),
                )
            }
        }
        RemoteTrackPickerDialog(
            title = "Select Subtitles",
            options = options,
            isTv = isTv,
            onSelect = { index ->
                showSubtitleDialog = false
                onGeneralCommand(
                    GeneralCommandType.SET_SUBTITLE_STREAM_INDEX,
                    mapOf("SubtitleStreamIndex" to index.toString()),
                )
            },
            onDismiss = { showSubtitleDialog = false },
        )
    }
}

private data class RemotePickerOption(
    val id: Int,
    val label: String,
    val selected: Boolean,
)

@Composable
private fun RemoteTrackPickerDialog(
    title: String,
    options: List<RemotePickerOption>,
    isTv: Boolean,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.85f)
                .fillMaxHeight(0.65f),
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
        ) {
            Column(modifier = Modifier.fillMaxSize().padding(20.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.remoteFocusRing(isTv, RoundedCornerShape(50)),
                    ) {
                        Icon(Icons.Rounded.Close, contentDescription = "Close")
                    }
                }
                Spacer(Modifier.height(12.dp))
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(options.size) { idx ->
                        val option = options[idx]
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .remoteFocusRing(isTv, RoundedCornerShape(14.dp))
                                .clickable { onSelect(option.id) },
                            shape = RoundedCornerShape(14.dp),
                            color = if (option.selected) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                            },
                            border = if (option.selected) {
                                BorderStroke(1.dp, MaterialTheme.colorScheme.primary)
                            } else {
                                null
                            },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = option.label,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = if (option.selected) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                                if (option.selected) {
                                    Icon(
                                        Icons.Rounded.Check,
                                        contentDescription = "Selected",
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RemoteSessionPickerDialog(
    sessions: List<SessionInfoDto>,
    selectedSessionId: String?,
    isOwnUser: (SessionInfoDto) -> Boolean,
    isTv: Boolean,
    isXrFullSpace: Boolean = false,
    onSelectSession: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val dialogContent: @Composable (Modifier) -> Unit = { surfaceModifier ->
        Surface(
            modifier = surfaceModifier,
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
        ) {
            Column(modifier = Modifier.fillMaxSize().padding(20.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Select Device (${sessions.size})",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.remoteFocusRing(isTv, RoundedCornerShape(50)),
                    ) {
                        Icon(Icons.Rounded.Close, contentDescription = "Close")
                    }
                }
                Spacer(Modifier.height(12.dp))
                GroupedSessionList(
                    sessions = sessions,
                    selectedSessionId = selectedSessionId,
                    isOwnUser = isOwnUser,
                    isTv = isTv,
                    onSelectSession = onSelectSession,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }

    if (isXrFullSpace) {
        SpatialDialog(onDismissRequest = onDismiss) {
            dialogContent(Modifier.size(width = 520.dp, height = 560.dp))
        }
    } else {
        Dialog(
            onDismissRequest = onDismiss,
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            dialogContent(
                Modifier
                    .fillMaxWidth(0.85f)
                    .fillMaxHeight(0.65f),
            )
        }
    }
}

@Composable
private fun GroupedSessionList(
    sessions: List<SessionInfoDto>,
    selectedSessionId: String?,
    isOwnUser: (SessionInfoDto) -> Boolean,
    isTv: Boolean,
    onSelectSession: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ownSessions = remember(sessions) { sessions.filter { isOwnUser(it) } }
    val otherSessions = remember(sessions) { sessions.filterNot { isOwnUser(it) } }

    LazyColumn(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (ownSessions.isNotEmpty()) {
            item(key = "header_own") {
                Text(
                    text = "Your devices",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 4.dp, bottom = 2.dp),
                )
            }
            items(ownSessions.size, key = { idx -> ownSessions[idx].id ?: "own_$idx" }) { idx ->
                val remote = ownSessions[idx]
                SessionPickerRow(
                    session = remote,
                    isOtherUser = false,
                    isSelected = remote.id == selectedSessionId,
                    isTv = isTv,
                    onClick = { remote.id?.let(onSelectSession) },
                )
            }
        }
        if (otherSessions.isNotEmpty()) {
            item(key = "header_other") {
                Text(
                    text = "Other users",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp, bottom = 2.dp),
                )
            }
            items(otherSessions.size, key = { idx -> otherSessions[idx].id ?: "other_$idx" }) { idx ->
                val remote = otherSessions[idx]
                SessionPickerRow(
                    session = remote,
                    isOtherUser = true,
                    isSelected = remote.id == selectedSessionId,
                    isTv = isTv,
                    onClick = { remote.id?.let(onSelectSession) },
                )
            }
        }
    }
}

@Composable
private fun SessionPickerRow(
    session: SessionInfoDto,
    isOtherUser: Boolean,
    isSelected: Boolean,
    isTv: Boolean,
    onClick: () -> Unit,
) {
    val label = buildString {
        append(session.remoteDeviceLabel())
        if (isOtherUser && !session.userName.isNullOrBlank()) {
            append(" · ${session.userName}")
        }
    }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .remoteFocusRing(isTv, RoundedCornerShape(14.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        color = if (isSelected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
        },
        border = if (isSelected) BorderStroke(1.dp, MaterialTheme.colorScheme.primary) else null,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                Icons.Rounded.SettingsRemote,
                contentDescription = null,
                tint = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.titleSmall,
                    color = if (isSelected) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = session.nowPlayingItem?.name ?: "Remote playback",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (isSelected) {
                Icon(
                    Icons.Rounded.Check,
                    contentDescription = "Selected",
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

@Composable
private fun ChapterSelectionDialog(
    chapters: List<SpatialFinChapter>,
    activeChapter: SpatialFinChapter?,
    accessToken: String?,
    isTv: Boolean,
    onSelectChapter: (SpatialFinChapter) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.9f)
                .fillMaxHeight(0.75f),
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(20.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Select Chapter (${chapters.size})",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.remoteFocusRing(isTv, RoundedCornerShape(50)),
                    ) {
                        Icon(Icons.Rounded.Close, contentDescription = "Close")
                    }
                }

                Spacer(Modifier.height(12.dp))

                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(chapters.size) { index ->
                        val chapter = chapters[index]
                        val isSelected = chapter == activeChapter
                        val chapterRequest = remember(context, chapter.imageUri, accessToken) {
                            chapter.imageUri?.toString()?.takeIf { it.isNotBlank() }?.let { url ->
                                RemoteArtworkLoader.buildHeaderAuthRequest(context, url, accessToken)
                            }
                        }

                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .remoteFocusRing(isTv, RoundedCornerShape(16.dp))
                                .clickable { onSelectChapter(chapter) },
                            shape = RoundedCornerShape(16.dp),
                            color = if (isSelected) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                            },
                            border = if (isSelected) {
                                BorderStroke(1.dp, MaterialTheme.colorScheme.primary)
                            } else {
                                null
                            },
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(64.dp, 40.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(MaterialTheme.colorScheme.surfaceVariant),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (chapterRequest != null) {
                                        AsyncImage(
                                            model = chapterRequest,
                                            contentDescription = null,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier.fillMaxSize(),
                                        )
                                    } else {
                                        Text(
                                            text = "${index + 1}",
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }

                                Spacer(Modifier.width(12.dp))

                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = chapter.name ?: "Chapter ${index + 1}",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                        color = if (isSelected) {
                                            MaterialTheme.colorScheme.onPrimaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = formatTicks(chapter.startPosition * RemotePlaybackClock.TICKS_PER_MILLISECOND),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (isSelected) {
                                            MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
                                }

                                if (isSelected) {
                                    Icon(
                                        Icons.Rounded.Check,
                                        contentDescription = "Active Chapter",
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BadgeChip(text: String) {
    Surface(
        shape = RoundedCornerShape(4.dp),
        color = Color.Transparent,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            fontSize = 10.sp,
        )
    }
}

private fun Modifier.remoteFocusRing(
    enabled: Boolean,
    shape: RoundedCornerShape = RoundedCornerShape(10.dp),
): Modifier = composed {
    if (!enabled) return@composed this
    var focused by remember { mutableStateOf(false) }
    val ringColor = MaterialTheme.colorScheme.primary
    this
        .onFocusChanged { focused = it.isFocused }
        .then(
            if (focused) {
                Modifier.border(2.dp, ringColor, shape)
            } else {
                Modifier
            },
        )
}

private fun SpatialFinMediaStream.remoteTrackLabel(): String =
    listOf(displayTitle, title, language.uppercase(), codec.uppercase())
        .firstOrNull { !it.isNullOrBlank() }
        ?: "Unknown"

private fun SessionInfoDto.remoteDeviceLabel(): String =
    deviceName?.takeIf { it.isNotBlank() }
        ?: client?.takeIf { it.isNotBlank() }
        ?: "SpatialFin"

private fun formatTicks(ticks: Long?): String {
    if (ticks == null || ticks <= 0L) return "00:00"
    val totalSeconds = ticks / 10_000_000L
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}
