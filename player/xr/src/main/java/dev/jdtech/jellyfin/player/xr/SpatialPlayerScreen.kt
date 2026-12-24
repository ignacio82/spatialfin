package dev.jdtech.jellyfin.player.xr
import dev.jdtech.jellyfin.player.core.ProjectionModeDetector
import dev.jdtech.jellyfin.player.core.splitav.SplitAvTheaterBridge
import dev.jdtech.jellyfin.player.core.splitav.TheaterClientEvent
import dev.jdtech.jellyfin.player.core.subtitles.LibassRenderer
import dev.jdtech.jellyfin.player.core.transcode.OnDeviceTranscodeState

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import android.util.TypedValue
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import com.skydoves.compose.stability.runtime.TraceRecomposition
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import androidx.xr.compose.spatial.Orbiter
import androidx.xr.compose.spatial.OrbiterPosition
import androidx.xr.compose.unit.DpVolumeOffset
import androidx.xr.compose.spatial.OrbiterDefaults
import androidx.xr.compose.spatial.SpatialDialog
import androidx.xr.compose.spatial.Subspace
import androidx.xr.compose.subspace.layout.resizable
import androidx.xr.compose.subspace.SpatialPanel
import androidx.xr.compose.subspace.SpatialGltfModel
import androidx.xr.compose.subspace.SpatialGltfModelSource
import androidx.xr.compose.subspace.draw.scale
import androidx.xr.compose.subspace.rememberSpatialGltfModelState
import androidx.xr.compose.subspace.layout.SubspaceModifier
import androidx.xr.compose.subspace.layout.height
import androidx.xr.compose.subspace.layout.offset
import androidx.xr.compose.subspace.layout.rotate
import androidx.xr.compose.subspace.layout.width
import androidx.xr.runtime.HandTrackingMode
import androidx.xr.runtime.Session
import androidx.xr.runtime.math.FloatSize2d
import androidx.xr.runtime.math.FloatSize3d
import androidx.xr.runtime.math.Pose
import androidx.xr.runtime.math.Quaternion
import androidx.xr.runtime.math.Vector3
import androidx.xr.scenecore.SpatialCapability
import androidx.xr.scenecore.SpatialEnvironment
import androidx.xr.scenecore.SurfaceEntity
import androidx.xr.scenecore.Entity
import androidx.xr.scenecore.Space
import androidx.xr.compose.subspace.SceneCoreEntity
import androidx.xr.compose.subspace.ExperimentalSpatialGltfModelApi
import androidx.xr.scenecore.scene
import androidx.core.content.ContextCompat
import dev.jdtech.jellyfin.player.local.domain.getTrackNames
import dev.jdtech.jellyfin.player.local.presentation.PlayerEvents
import dev.jdtech.jellyfin.player.local.presentation.PlayerViewModel
import dev.jdtech.jellyfin.player.session.voice.ActivePlayerSessionHolder
import dev.jdtech.jellyfin.player.session.voice.PlayerSessionController
import dev.jdtech.jellyfin.player.session.voice.PlayerStateSnapshot
import dev.jdtech.jellyfin.player.xr.voice.AssistantPreferences
import dev.jdtech.jellyfin.player.xr.voice.RecommendationContext
import dev.jdtech.jellyfin.player.xr.voice.CharacterScanOverlay
import dev.jdtech.jellyfin.player.xr.voice.SecondaryHandPinchDetector
import dev.jdtech.jellyfin.player.xr.voice.VoiceControlOverlay
import dev.jdtech.jellyfin.settings.domain.llm.LlmDownloadManager
import dev.jdtech.jellyfin.player.xr.voice.SmartChatEngine
import dagger.hilt.InstallIn
import dagger.hilt.EntryPoint
import dagger.hilt.components.SingletonComponent
import dev.jdtech.jellyfin.player.xr.voice.SpatialCommandCoordinator
import dev.jdtech.jellyfin.player.xr.voice.VoiceState
import dev.jdtech.jellyfin.models.SpatialFinEpisode
import dev.jdtech.jellyfin.models.SpatialFinItem
import dev.jdtech.jellyfin.models.SpatialFinMovie
import dev.jdtech.jellyfin.models.SpatialFinSeason
import dev.jdtech.jellyfin.models.SpatialFinShow
import dev.jdtech.jellyfin.settings.voice.VoiceTelemetryEntry
import dev.jdtech.jellyfin.settings.voice.VoiceTelemetryStore
import java.nio.file.Paths
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import coil3.compose.AsyncImage
import dev.jdtech.jellyfin.player.core.domain.models.PlayerItem
import dev.jdtech.jellyfin.player.core.domain.models.PlayerChapter
import dev.jdtech.jellyfin.player.core.domain.models.PlayerPerson
import dev.jdtech.jellyfin.player.session.voice.XrPlayerAction
import dev.jdtech.jellyfin.player.xr.mcp.EntityInfo
import dev.jdtech.jellyfin.player.xr.mcp.McpBridge
import dev.jdtech.jellyfin.player.xr.mcp.PlaybackState
import dev.jdtech.jellyfin.player.xr.mcp.SceneState

import dev.jdtech.jellyfin.core.R as CoreR
import dev.jdtech.jellyfin.player.local.R as LocalR

// ── Next-episode panel threshold ───────────────────────────────────────────────────
private const val NEXT_EPISODE_THRESHOLD_MS = 30 * 1_000L  // show in last 30 seconds (or during outro)
private const val PAUSED_MASCOT_DELAY_MS = 1_000L
private const val HAND_TRACKING_PERMISSION = "android.permission.HAND_TRACKING"

@EntryPoint
@InstallIn(SingletonComponent::class)
interface LlmEntryPoint {
    fun downloadManager(): LlmDownloadManager
    fun modelManager(): dev.jdtech.jellyfin.core.llm.LlmModelManager
}
// VIDEO_DEPTH_METERS, UI_DEPTH_METERS, DEFAULT_VIDEO_PANEL_SCALE → see PlayerGeometry.kt
// MIN/MAX_RESTORABLE_VIDEO_* and XR_PLAYER_POSE_VERSION_VIDEO_CENTER → see PlayerPoseStorage.kt
private const val DEFAULT_VIDEO_WIDTH_METERS = 8.0f
private const val DEFAULT_VIDEO_HEIGHT_METERS = 4.5f
private const val VIDEO_MOVE_AFFORDANCE_MARGIN_METERS = 0.40f
private const val VIDEO_MOVE_AFFORDANCE_DEPTH_METERS = 0.01f
private const val XR_VIDEO_FIRST_FRAME_TIMEOUT_MS = 3_000L

private val PausedMascotPose =
    Pose(
        Vector3(-2.15f, -0.98f, 0.95f),
        Quaternion(0f, 0.9914f, 0f, 0.1305f),
    )

private fun videoMoveAffordanceBounds(
    videoWidth: Float,
    videoHeight: Float,
    curveRadiusMeters: Float = 0f,
): FloatSize3d {
    val sagitta = if (curveRadiusMeters > 0.1f && videoWidth > 0.1f) {
        val halfAngle = (videoWidth / (2f * curveRadiusMeters)).coerceIn(0f, (Math.PI * 0.49).toFloat())
        curveRadiusMeters * (1f - kotlin.math.cos(halfAngle))
    } else {
        0f
    }
    return FloatSize3d(
        width = (videoWidth + VIDEO_MOVE_AFFORDANCE_MARGIN_METERS * 2f).coerceAtLeast(1f),
        height = (videoHeight + VIDEO_MOVE_AFFORDANCE_MARGIN_METERS * 2f).coerceAtLeast(1f),
        depth = (sagitta + VIDEO_MOVE_AFFORDANCE_DEPTH_METERS).coerceAtLeast(VIDEO_MOVE_AFFORDANCE_DEPTH_METERS),
    )
}

private fun Cue.debugSummary(): String {
    val preview = text?.toString()?.replace('\n', ' ')?.replace('\r', ' ')?.take(60) ?: "<bitmap>"
    return "text=\"$preview\" line=$line lineType=$lineType lineAnchor=$lineAnchor position=$position positionAnchor=$positionAnchor size=$size textSize=$textSize verticalType=$verticalType"
}

private fun playerStateName(state: Int): String =
    when (state) {
        Player.STATE_IDLE -> "IDLE"
        Player.STATE_BUFFERING -> "BUFFERING"
        Player.STATE_READY -> "READY"
        Player.STATE_ENDED -> "ENDED"
        else -> state.toString()
    }

private fun Tracks.videoGroupCount(): Int =
    groups.count { group -> group.type == C.TRACK_TYPE_VIDEO }

private fun Tracks.hasVideoTrack(): Boolean = videoGroupCount() > 0

/**
 * SpatialPlayerScreen — cinematic immersive XR playback experience.
 *
 * Architecture:
 *  - SurfaceEntity (SceneCore): high-fidelity video surface with the native move affordance
 *  - Entity (SceneCore): logical overlay root mirrored from the translating video surface
 *  - Subtitle SpatialPanel: perspective-scaled, follows video pose via state
 *  - Control SpatialPanel: floats below the video with:
 *      • Orbiter (End): secondary controls (audio / subtitle / speed)
 *      • Orbiter (Bottom): reveal button when controls are hidden
 *      • SpatialDialog: track & speed selection (pushes panel back 125dp for depth)
 *  - Skip SpatialPanel: contextual, right of controls
 */
// SceneCore SurfaceEntity.create / MediaBlendingMode / Entity.isDisposed are LIBRARY_GROUP-annotated in alpha XR SDK.
@android.annotation.SuppressLint("RestrictedApi")
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
@TraceRecomposition(tag = "xr-player", threshold = 3)
fun SpatialPlayerScreen(
    viewModel: PlayerViewModel,
    session: Session,
    initialStereoMode: String,
    initialProjection: String = ProjectionModeDetector.PROJECTION_FLAT,
    itemId: UUID?,
    localMediaId: Long?,
    networkVideoId: String? = null,
    universalPluginId: String? = null,
    universalItemId: String? = null,
    universalVideoUrl: String? = null,
    universalTitle: String? = null,
    universalPlaybackSessionId: String? = null,
    universalIsDrmProtected: Boolean = false,
    universalIsAudioOnly: Boolean = false,
    mediaUri: Uri? = null,
    mediaTitle: String? = null,
    itemKind: String,
    startFromBeginning: Boolean,
    mediaSourceIndex: Int? = null,
    maxBitrate: Long? = null,
    audioStreamIndex: Int? = null,
    subtitleStreamIndex: Int? = null,
    subtitlesDisabled: Boolean = false,
    openSyncPlayDialogOnStart: Boolean = false,
    preferredWatchTogetherMode: dev.spatialfin.localsync.service.WatchTogetherPreferredMode = dev.spatialfin.localsync.service.WatchTogetherPreferredMode.AUTO,
    libassRenderer: LibassRenderer?,
    blackBarDataSourceFactory: androidx.media3.datasource.DataSource.Factory? = null,
    onSearchQuery: suspend (String) -> List<SpatialFinItem>,
    onLaunchSearchResult: (SpatialFinItem) -> Unit,
    telemetryStore: VoiceTelemetryStore,
    fcastController: dev.jdtech.jellyfin.fcast.sender.FCastCastingController,
    onBackClick: () -> Unit,
    /**
     * True when this Activity was launched as the video master of a split-A/V session. The
     * voice-ducking effect must respect mute in that mode — see [PlayerVoiceCoordinator].
     */
    splitAvVideoRole: Boolean = false,
    splitAvHoldAtStart: Boolean = false,
    /**
     * Fold split-A/V audio back to this headset. Must reach the main-process
     * [SplitAvController] (via the IPC bridge) — the `:xrplayer`-local FCast controller has
     * no session, so calling it here is a no-op. Default no-op for non-split callers.
     */
    onEndSplitAvFromMaster: () -> Unit = {},
    spatialAudioController: XrSpatialAudioController? = null,
    ephemeralDekReady: Boolean = true,
    isAuthenticated: Boolean = true,
    isLocalSyncGuest: Boolean = false,
    joinSyncPlayGroupId: UUID? = null,
    localSyncBridge: dev.spatialfin.localsync.ipc.LocalSyncBridgeIpcClient? = null,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val activity = context as? Activity
    val coroutineScope = rememberCoroutineScope()
    val uiState by viewModel.uiState.collectAsState()
    val forceClosed by viewModel.forceClosed.collectAsState()
    val transcodeState by viewModel.onDeviceTranscodeState.collectAsState()
    val syncPlayState by viewModel.syncPlayState.collectAsState()
    val localSyncUiState = localSyncBridge?.uiState?.collectAsState()?.value
        ?: dev.spatialfin.localsync.service.LocalSyncUiState()
    val localSyncLanHosts = localSyncBridge?.discoveredHosts?.collectAsState()?.value ?: emptyList()
    val theaterSnapshot by dev.jdtech.jellyfin.player.core.splitav.SplitAvTheaterBridge.snapshot.collectAsState()
    val player by viewModel.playerFlow.collectAsState()

    val theaterToast = theaterSnapshot?.lastToast
    LaunchedEffect(theaterToast) {
        if (!theaterToast.isNullOrBlank()) {
            android.widget.Toast.makeText(context, theaterToast, android.widget.Toast.LENGTH_LONG).show()
        }
    }
    val canUseServerFeatures = isAuthenticated && !viewModel.isOfflineLocalPlayback
    fun resolveCastableStreamUrl(): String? {
        if (!canUseServerFeatures) return null
        if (universalIsDrmProtected || uiState.isUniversalDrmProtected) return null
        val url = player.currentMediaItem?.localConfiguration?.uri?.toString() ?: return null
        return runCatching {
            dev.jdtech.jellyfin.network.SafeUrlPolicy.validateInitialUrl(
                rawUrl = url,
                policy = dev.jdtech.jellyfin.network.UrlTargetPolicy.PUBLIC_OR_LAN,
            )
            url
        }.getOrNull()
    }
    val savedPlayerPose = remember(viewModel) { loadSavedPlayerRootPose(viewModel) }
    val savedPlayerScale = remember(viewModel) { loadSavedPlayerRootScale(viewModel) }
    val savedPlayerDepth = remember(viewModel) { loadSavedPlayerRootDepth(viewModel) }

    val videoRootEntity = remember { mutableStateOf<Entity?>(null) }
    val uiRootEntity = remember { mutableStateOf<Entity?>(null) }
    val subtitleRootEntity = remember { mutableStateOf<Entity?>(null) }
    val videoEntity = remember { mutableStateOf<SurfaceEntity?>(null) }
    var pausedMascotAvailable by remember { mutableStateOf(false) }
    val movableComponent = remember { mutableStateOf<androidx.xr.scenecore.MovableComponent?>(null) }
    val lastReportedMovePose = remember { mutableStateOf<Pose?>(null) }
    val lastAnchorHeadPos = remember { mutableStateOf<Vector3?>(null) }
    var preMoveSnapshotPose by remember { mutableStateOf<Pose?>(null) }
    var preMoveSnapshotHeadPos by remember { mutableStateOf<Vector3?>(null) }
    var videoDepth by remember(savedPlayerPose, savedPlayerDepth) {
        mutableFloatStateOf(savedPlayerDepth)
    }
    var videoPanelScale by remember(savedPlayerScale) { mutableFloatStateOf(savedPlayerScale) }
    var lastPointerPosition by remember { mutableStateOf<androidx.compose.ui.geometry.Offset?>(null) }
    var moveInProgress by remember { mutableStateOf(false) }

    // --- Wall anchoring (pin the flat panel to a real wall) ---
    val wallAnchorSpace = remember { mutableStateOf<androidx.xr.scenecore.AnchorSpace?>(null) }
    // wallPinRequested is the user's intent for THIS session; wallPinActive is the
    // achieved state once an anchor is found and the panel is reparented onto it.
    // Deliberately starts false every launch (never auto-engages a saved pin): a stale
    // pin re-attaching on startup could strand the controls out of reach. The user
    // re-taps "Pin to wall" per session; the persisted anchor UUID still lets that
    // re-pin reuse the same wall quickly.
    var wallPinRequested by remember { mutableStateOf(false) }
    var wallPinActive by remember { mutableStateOf(false) }
    var wallPinStatus by remember { mutableStateOf<String?>(null) }
    var wallAutoRestoreAttempted by remember(session) { mutableStateOf(false) }
    val theaterAnchorSpace = remember { mutableStateOf<androidx.xr.scenecore.AnchorSpace?>(null) }
    var theaterAnchorRestoreAttempted by remember(session) { mutableStateOf(false) }
    var theaterOpticalState by remember(session) {
        mutableStateOf(XrLcrScreenLockPolicy.OpticalAnchorState.IDLE)
    }
    var hasSceneUnderstandingPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, WallAnchor.SCENE_UNDERSTANDING_PERMISSION) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

    val xrSubtitleSize = viewModel.appPreferences.getValue(viewModel.appPreferences.xrSubtitleSize).toFloat()
    val libassUsagePref = viewModel.appPreferences.getValue(viewModel.appPreferences.libassSubtitleUsage)
    val voiceControlEnabled = viewModel.appPreferences.getValue(viewModel.appPreferences.voiceControlEnabled)
    val voiceGestureEnabled = viewModel.appPreferences.getValue(viewModel.appPreferences.voiceGestureEnabled)
    val voiceGestureActive = voiceControlEnabled && voiceGestureEnabled
    val assistantVerbosity = viewModel.appPreferences.getValue(viewModel.appPreferences.voiceAssistantVerbosity)
    val assistantSpoilerPolicy = viewModel.appPreferences.getValue(viewModel.appPreferences.voiceAssistantSpoilerPolicy)
    val assistantSpokenReplies = viewModel.appPreferences.getValue(viewModel.appPreferences.voiceAssistantSpokenReplies)
    val assistantVoiceName = viewModel.appPreferences.getValue(viewModel.appPreferences.voiceAssistantVoice)
    val voiceServices = rememberPlayerVoiceServices(viewModel)
    val voiceService = voiceServices.voiceService
    val geminiNanoService = voiceServices.geminiNanoService
    val geminiCloudService = voiceServices.geminiCloudService
    val llmEntryPoint = voiceServices.llmEntryPoint
    val downloadManager = voiceServices.downloadManager
    val tts = voiceServices.tts
    val isTtsSpeaking by tts.isSpeaking.collectAsState()
    val subtitleContext = rememberPlayerSubtitleContext(viewModel)

    val voiceState by voiceService.state.collectAsState()
    val partialTranscript by voiceService.partialTranscript.collectAsState()
    val voiceMicLevel by voiceService.micLevel.collectAsState()
    val followUpListenWindowMs = 12_000L
    val followUpAutoStartDelayMs = 200L
    val voice = rememberPlayerVoiceCoordinator(
        player = player,
        voiceService = voiceService,
        tts = tts,
        followUpListenWindowMs = followUpListenWindowMs,
        splitAvVideoRole = splitAvVideoRole,
    )
    var exitRequested by remember { mutableStateOf(false) }
    val voiceGestureHand =
        viewModel.appPreferences.getValue(viewModel.appPreferences.voiceGestureHand) ?: "left"

    LaunchedEffect(Unit) {
        Timber.i("VOICE: deferring XR voice startup work until explicit activation")
        // Warm-up: if the model file is already on disk and Gemma is enabled, begin
        // engine initialization now in the background so the first interaction is instant
        // instead of waiting 30–120 s after the user first presses the mic button.
        if (viewModel.appPreferences.getValue(viewModel.appPreferences.voiceAssistantGemmaEnabled)) {
            llmEntryPoint.modelManager().ensureInitialized()
        }
    }

    fun requireCommandCoordinator(): SpatialCommandCoordinator =
        voiceServices.requireCommandCoordinator()

    fun requireChatEngine(): SmartChatEngine = voiceServices.requireChatEngine()
    var hasAudioPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var hasHandTrackingPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, HAND_TRACKING_PERMISSION) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

    DisposableEffect(Unit) {
        onDispose {
            dev.jdtech.jellyfin.core.util.XrPlayerSessionClient.setPermissionPromptPending(false)
        }
    }

    val autoSyncAudioManager = remember(context) {
        context.getSystemService(android.media.AudioManager::class.java)
    }
    val liveAutoSyncController = remember(autoSyncAudioManager, tts) {
        dev.jdtech.jellyfin.player.core.splitav.LiveAutoSyncController(
            audioManager = autoSyncAudioManager,
            suspendVoiceCapture = {
                dev.jdtech.jellyfin.core.audio.VoiceCaptureSuspensionRegistry.acquire("theater_auto_sync")
            },
            onStopTts = { tts.stop() },
        )
    }
    var pendingAutoSyncAfterPermission by remember { mutableStateOf(false) }
    var showAutoSyncRationale by remember { mutableStateOf(false) }

    val audioPermissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            dev.jdtech.jellyfin.core.util.XrPlayerSessionClient.setPermissionPromptPending(false)
            hasAudioPermission = granted
            if (granted && pendingAutoSyncAfterPermission) {
                pendingAutoSyncAfterPermission = false
                coroutineScope.launch {
                    liveAutoSyncController.runAutoSync(SplitAvTheaterBridge.snapshot.value)
                }
            } else {
                pendingAutoSyncAfterPermission = false
                if (!granted) {
                    voice.shouldStartVoiceCapture = false
                    voice.voiceFeedback = "Microphone permission required"
                    voiceService.resetState()
                }
            }
        }
    val handTrackingPermissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            dev.jdtech.jellyfin.core.util.XrPlayerSessionClient.setPermissionPromptPending(false)
            hasHandTrackingPermission = granted
            if (!granted) {
                voice.voiceGestureArmingProgress = 0f
                voice.voiceGestureHint = null
            }
        }
    val sceneUnderstandingPermissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            dev.jdtech.jellyfin.core.util.XrPlayerSessionClient.setPermissionPromptPending(false)
            hasSceneUnderstandingPermission = granted
            if (!granted) {
                wallPinRequested = false
                wallPinStatus = "Wall access denied"
                viewModel.appPreferences.setValue(viewModel.appPreferences.xrPlayerWallPinned, false)
            }
        }
    
    // --- Libass state ---
    val density = androidx.compose.ui.platform.LocalDensity.current
    // Build caption style from user preferences so the selected colours / background
    // are honoured instead of the system default (which renders a black background box).
    val subtitleTextColor = viewModel.appPreferences.getValue(viewModel.appPreferences.subtitleTextColor)
    val subtitleBackgroundColor = viewModel.appPreferences.getValue(viewModel.appPreferences.subtitleBackgroundColor)
    val captionStyle = CaptionStyleCompat(
        subtitleTextColor,
        subtitleBackgroundColor,
        android.graphics.Color.TRANSPARENT, // no window background
        CaptionStyleCompat.EDGE_TYPE_NONE,
        android.graphics.Color.WHITE,       // edge colour (unused with EDGE_TYPE_NONE)
        null,                               // typeface — use system default
    )

    // --- Spatial Audio capability (reactive) ---
    var spatialAudioAvailable by remember {
        mutableStateOf(session.scene.spatialCapabilities.contains(SpatialCapability.SPATIAL_AUDIO))
    }
    DisposableEffect(session) {
        val listener = java.util.function.Consumer<Set<SpatialCapability>> { caps ->
            spatialAudioAvailable = caps.contains(SpatialCapability.SPATIAL_AUDIO)
            Timber.d("XR_AUDIO: spatial audio available=$spatialAudioAvailable")
        }
        session.scene.addSpatialCapabilitiesChangedListener(listener)
        onDispose { session.scene.removeSpatialCapabilitiesChangedListener(listener) }
    }

    // --- Player state ---
    val subtitleOffsetMs by viewModel.subtitleOffsetMs.collectAsState()
    val audioOffsetMs by viewModel.audioOffsetMs.collectAsState()
    var currentPosition by remember { mutableLongStateOf(0L) }
    var duration by remember { mutableLongStateOf(0L) }
    var isPlaying by remember { mutableStateOf(false) }
    var playbackState by remember { mutableIntStateOf(Player.STATE_IDLE) }
    var savedPassthroughOpacity by remember {
        mutableFloatStateOf(
            XrPassthroughController.clampOpacity(
                viewModel.appPreferences.getValue(viewModel.appPreferences.xrPlayerPassthroughOpacity)
            )
        )
    }
    var passthroughOverrideOpacity by remember { mutableStateOf<Float?>(null) }
    var screenCurvePreset by remember {
        mutableStateOf(XrScreenCurvePreset.fromPreferences(viewModel.appPreferences))
    }
    val curvedScreenEnabled = screenCurvePreset != XrScreenCurvePreset.FLAT
    var statsForNerdsEnabled by remember { mutableStateOf(false) }
    var currentStereoMode by remember { mutableStateOf(initialStereoMode) }
    // Spatial projection axis (flat / 180° hemisphere / 360° sphere), orthogonal
    // to the stereo axis above. `projectionManuallySet` locks out the runtime
    // container-metadata auto-detect once the user picks from the player menu.
    var currentProjection by remember { mutableStateOf(initialProjection) }
    var projectionManuallySet by remember { mutableStateOf(false) }
    val immersiveProjection = isImmersiveProjection(currentProjection)
    val lcrScreenLockActive = XrLcrScreenLockPolicy.isLcrScreenLockActive(
        theaterSnapshot = theaterSnapshot,
        immersiveProjection = immersiveProjection,
    )
    val effectiveCurvePreset = XrLcrScreenLockPolicy.effectiveCurvePreset(
        requested = screenCurvePreset,
        wallPinActive = wallPinActive,
        lcrScreenLockActive = lcrScreenLockActive,
    )
    val effectiveCurvedScreenEnabled = effectiveCurvePreset != XrScreenCurvePreset.FLAT
    var reportedVideoSize by remember { mutableStateOf(player.videoSize) }
    var hasVideoTrack by remember { mutableStateOf(player.currentTracks.hasVideoTrack()) }
    var activeVideoColorInfo by remember {
        mutableStateOf(XrSurfaceColorMetadata.extractActiveVideoColorInfo(player.currentTracks))
    }
    var firstVideoFrameRendered by remember { mutableStateOf(false) }
    var activeMediaUri by remember { mutableStateOf(player.currentMediaItem?.localConfiguration?.uri) }
    var activeMediaId by remember { mutableStateOf(player.currentMediaItem?.mediaId) }
    var videoSurfaceBound by remember { mutableStateOf(false) }
    var videoWidth by remember { mutableFloatStateOf(DEFAULT_VIDEO_WIDTH_METERS) }
    var videoHeight by remember { mutableFloatStateOf(DEFAULT_VIDEO_HEIGHT_METERS) }

    // --- Matte black-bar removal (trims baked-in letterbox/pillarbox bars without zooming) ---
    var autoCropBlackBarsPref by remember {
        mutableStateOf(viewModel.appPreferences.getValue(viewModel.appPreferences.xrPlayerAutoCropBlackBars))
    }
    var matteCropMode by remember {
        mutableStateOf(if (autoCropBlackBarsPref) XrMatteCropMode.AUTO else XrMatteCropMode.OFF)
    }
    var detectedMatteCrop by remember { mutableStateOf(NormalizedCropRect.NONE) }
    var isScanningMatteCrop by remember { mutableStateOf(false) }
    var customMeshCropRejected by remember { mutableStateOf(false) }
    var activeSubtitleCrop by remember { mutableStateOf(NormalizedCropRect.NONE) }
    val activeMatteMediaKey = remember(
        uiState.currentItemId,
        activeMediaId,
        activeMediaUri,
    ) {
        "${uiState.currentItemId.orEmpty()}|${activeMediaId.orEmpty()}|${activeMediaUri?.toString().orEmpty()}"
    }
    LaunchedEffect(activeMatteMediaKey) {
        // Reset per-item manual preset overrides when switching titles/episodes while honoring
        // the persisted Auto vs Off global preference.
        matteCropMode = if (autoCropBlackBarsPref) XrMatteCropMode.AUTO else XrMatteCropMode.OFF
        detectedMatteCrop = NormalizedCropRect.NONE
        isScanningMatteCrop = false
    }
    fun selectMatteCropMode(mode: XrMatteCropMode) {
        matteCropMode = mode
        when (mode) {
            XrMatteCropMode.AUTO -> {
                autoCropBlackBarsPref = true
                viewModel.appPreferences.setValue(viewModel.appPreferences.xrPlayerAutoCropBlackBars, true)
            }
            XrMatteCropMode.OFF -> {
                autoCropBlackBarsPref = false
                viewModel.appPreferences.setValue(viewModel.appPreferences.xrPlayerAutoCropBlackBars, false)
            }
            else -> Unit // Manual aspect presets remain per-item so the next video isn't mis-cropped.
        }
    }
    val activeRawDisplayAspectRatio = remember(reportedVideoSize, currentStereoMode) {
        computeDisplayAspectRatio(
            videoWidthPx = reportedVideoSize.width,
            videoHeightPx = reportedVideoSize.height,
            pixelWidthHeightRatio = reportedVideoSize.pixelWidthHeightRatio,
            stereoMode = currentStereoMode,
        )
    }
    val effectiveMatteCrop = remember(
        immersiveProjection,
        customMeshCropRejected,
        matteCropMode,
        activeRawDisplayAspectRatio,
        detectedMatteCrop,
    ) {
        if (immersiveProjection || customMeshCropRejected) {
            NormalizedCropRect.NONE
        } else {
            matteCropMode.resolveCrop(
                rawDisplayAspectRatio = activeRawDisplayAspectRatio,
                detectedCrop = detectedMatteCrop,
            )
        }
    }
    val currentTrickplayCount = uiState.currentTrickplay?.images?.size ?: 0
    val isCurrentMediaDrm = universalIsDrmProtected || uiState.isUniversalDrmProtected
    LaunchedEffect(
        activeMatteMediaKey,
        firstVideoFrameRendered,
        immersiveProjection,
        isCurrentMediaDrm,
        matteCropMode,
        currentStereoMode,
        currentTrickplayCount,
    ) {
        if (
            !firstVideoFrameRendered ||
            immersiveProjection ||
            isCurrentMediaDrm ||
            matteCropMode != XrMatteCropMode.AUTO ||
            detectedMatteCrop.isActive
        ) {
            isScanningMatteCrop = false
            return@LaunchedEffect
        }
        val activeUri = activeMediaUri ?: player.currentMediaItem?.localConfiguration?.uri
        val trickplayImages = uiState.currentTrickplay?.images.orEmpty()
        if (activeUri == null && trickplayImages.size < XrBlackBarDetector.MIN_VALID_FRAMES) {
            isScanningMatteCrop = false
            return@LaunchedEffect
        }
        isScanningMatteCrop = true
        try {
            val detected = XrBlackBarDetector.detectForMedia(
                context = context,
                mediaUri = activeUri,
                durationMs = player.duration.coerceAtLeast(0L),
                stereoMode = currentStereoMode,
                isDrmProtected = isCurrentMediaDrm,
                dataSourceFactory = blackBarDataSourceFactory,
                trickplayImages = trickplayImages,
            )
            detectedMatteCrop = detected
        } finally {
            isScanningMatteCrop = false
        }
    }

    val subtitleSurfaceController = remember { XrSubtitleSurfaceController() }
    val useSurfaceBackend = !XrSubtitleDebugOverrides.forceSpatialPanelFallback &&
        !subtitleSurfaceController.fallbackActive &&
        subtitleSurfaceController.activeSurface != null
    val isSubtitleCurved = effectiveCurvedScreenEnabled &&
        !(wallPinActive && !lcrScreenLockActive) &&
        !immersiveProjection &&
        effectiveCurvePreset.radiusMeters > 0f

    val libass = rememberLibassRenderer(
        player = player,
        currentStereoMode = currentStereoMode,
        libassUsagePref = libassUsagePref,
        libassRenderer = libassRenderer,
        subtitleOffsetMs = subtitleOffsetMs,
        visualSubtitlesEnabled = uiState.visualSubtitlesEnabled,
        surfaceOutputActive = useSurfaceBackend,
        reportToMcp = true,
        onCueRecorded = subtitleContext::recordCueLine,
    )

    fun updatePassthroughOpacity(newOpacity: Float) {
        val clamped = XrPassthroughController.clampOpacity(newOpacity)
        savedPassthroughOpacity = clamped
        passthroughOverrideOpacity = clamped
        viewModel.appPreferences.setValue(viewModel.appPreferences.xrPlayerPassthroughOpacity, clamped)
    }

    fun updateScreenCurvePreset(preset: XrScreenCurvePreset) {
        screenCurvePreset = preset
        val enabled = preset != XrScreenCurvePreset.FLAT
        viewModel.appPreferences.setValue(viewModel.appPreferences.xrPlayerScreenCurvePreset, preset.key)
        viewModel.appPreferences.setValue(viewModel.appPreferences.xrPlayerCurvedScreen, enabled)
    }

    fun updateCurvedScreen(enabled: Boolean) {
        val targetPreset = if (enabled) {
            if (screenCurvePreset != XrScreenCurvePreset.FLAT) screenCurvePreset else XrScreenCurvePreset.CINEMA
        } else {
            XrScreenCurvePreset.FLAT
        }
        updateScreenCurvePreset(targetPreset)
    }

    // Immersive 180/360 fills the field of view, so passthrough is always blacked
    // out (the sphere/hemisphere is the environment). Flat/curved panels use the
    // manual opacity override, or 100% when paused and savedPassthroughOpacity when playing.
    // Suppress the 100% passthrough reset during bounded Theater Audio recovery so the room
    // stays dark while video pauses waiting for the AVR to reconnect.
    val isTheaterRecovering =
        theaterSnapshot?.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.RECOVERING
    val isTheaterRecoveryPrompt =
        theaterSnapshot?.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.RECOVERY_PROMPT
    val effectivePassthroughOpacity = if (immersiveProjection) {
        0.0f
    } else {
        passthroughOverrideOpacity ?: if (!isPlaying && !isTheaterRecovering) 1.0f else savedPassthroughOpacity
    }
    val passthroughEnabled = XrPassthroughController.isPassthroughActive(effectivePassthroughOpacity)

    val pinchDetector = remember(session, activity, voiceGestureHand, voiceGestureActive) {
        if (!voiceGestureActive) {
            null
        } else {
            activity?.let {
                SecondaryHandPinchDetector(
                    session = session,
                    activity = it,
                    preferredHand = voiceGestureHand,
                    shouldDetectActivation = {
                        voiceControlEnabled &&
                            voiceGestureEnabled &&
                            hasHandTrackingPermission &&
                            hasAudioPermission &&
                            voiceService.isAvailable() &&
                            !voice.isVoiceTurnBusy(voiceState, isTtsSpeaking)
                    },
                    shouldDetectInterrupt = {
                        voiceControlEnabled &&
                            voiceGestureEnabled &&
                            hasHandTrackingPermission &&
                            voice.isVoiceTurnBusy(voiceState, isTtsSpeaking)
                    },
                )
            }
        }
    }

    // --- MCP Bridge integration ---
    var showPausedMascot by remember { mutableStateOf(false) }
    val isActuallyPaused = playbackState == Player.STATE_READY && !isPlaying
    val pausedMascotVisible = pausedMascotAvailable && isActuallyPaused && showPausedMascot
    // --- Controls UI state ---
    var controlsVisible by remember { mutableStateOf(true) }
    var isLocked by remember { mutableStateOf(false) }
    var controlsInputActive by remember { mutableStateOf(false) }
    var orbiterInputActive by remember { mutableStateOf(false) }
    var hideTimestamp by remember { mutableLongStateOf(System.currentTimeMillis()) }

    // --- Next episode panel state ---
    var nextEpisodePanelDismissed by remember { mutableStateOf(false) }
    // Reset dismissal whenever the playing item changes (user started a new episode).
    // Keyed on item id, not title — back-to-back episodes can share a title
    // ("Pilot", "Part 1") and the panel must still re-arm.
    LaunchedEffect(uiState.currentItemId ?: uiState.currentItemTitle) {
        nextEpisodePanelDismissed = false
    }
    val isInOutro = uiState.currentSegment?.type == dev.jdtech.jellyfin.models.SpatialFinSegmentType.OUTRO
    val remainingMs = (duration - currentPosition).coerceAtLeast(0L)
    // Show the panel during the last NEXT_EPISODE_THRESHOLD_MS of an episode (or during outro credits)
    // when a next episode exists — but not for movies, very short content, or when controls are locked.
    val showNextEpisodePanel = !nextEpisodePanelDismissed &&
        !isLocked &&
        uiState.nextEpisode != null &&
        duration > NEXT_EPISODE_THRESHOLD_MS * 2 &&
        ((isInOutro && remainingMs <= 60_000L) || remainingMs in 0L..NEXT_EPISODE_THRESHOLD_MS)

    LaunchedEffect(controlsVisible, hideTimestamp, isPlaying) {
        if (controlsVisible && isPlaying) {
            val wait = (hideTimestamp + 5000L) - System.currentTimeMillis()
            if (wait > 0) delay(wait)
            controlsVisible = false
        }
    }

    // --- Dialog state (lifted here so SpatialDialog lives inside the control SpatialPanel) ---
    var activeDialog by remember { mutableStateOf<String?>(null) }
    var voiceSearchQuery by remember { mutableStateOf("") }
    var voiceSearchResults by remember { mutableStateOf<List<SpatialFinItem>>(emptyList()) }
    var voiceSearchLoading by remember { mutableStateOf(false) }
    var voiceSearchError by remember { mutableStateOf<String?>(null) }
    val voiceSearchOpen = activeDialog == "voice_search"
    val latestSyncPlayGroups = androidx.compose.runtime.rememberUpdatedState(syncPlayState.availableGroups)

    fun resetAutoHide() {
        hideTimestamp = System.currentTimeMillis()
    }

    fun revealControls(reason: String) {
        if (!controlsVisible) {
            Timber.d("XrPlayer controls revealed reason=%s", reason)
        }
        controlsVisible = true
        resetAutoHide()
    }

    fun requestExit(reason: String) {
        if (exitRequested) {
            Timber.d("XrPlayer exit already requested reason=%s", reason)
            return
        }
        exitRequested = true
        Timber.i(
            "XrPlayer exit requested reason=%s mediaId=%s posMs=%d state=%d useLibass=%b",
            reason,
            player.currentMediaItem?.mediaId,
            player.currentPosition,
            player.playbackState,
            libass.useLibass,
        )
        viewModel.capturePlaybackSnapshot()
        libass.reset()
        Timber.tag("SplitAvPauseTrace").w("pause source=requestExit")
        runCatching { player.pause() }
        // Let the activity finish drive the single XR surface teardown path. Clearing the
        // video surface here races with SurfaceEntity disposal on some devices.
        coroutineScope.launch {
            delay(150L)
            onBackClick()
        }
    }

    BackHandler(enabled = true) {
        requestExit("system-back")
    }

    DisposableEffect(context) {
        McpBridge.register(context)
        McpBridge.onActionTriggered = { action ->
            coroutineScope.launch {
                when (action) {
                    "play" -> player.play()
                    "pause" -> { Timber.tag("SplitAvPauseTrace").w("pause source=mcp"); player.pause() }
                    "skip_forward" -> player.seekForward()
                    "skip_backward" -> player.seekBack()
                    "next_episode" -> viewModel.skipToNextItem()
                    "toggle_controls" -> controlsVisible = !controlsVisible
                    "toggle_passthrough" -> updatePassthroughOpacity(
                        XrPassthroughController.nextSteppedPreset(effectivePassthroughOpacity),
                    )
                }
            }
        }
        onDispose {
            McpBridge.onActionTriggered = null
            McpBridge.unregister(context)
        }
    }

    LaunchedEffect(uiState.currentItemTitle, currentPosition, duration, isPlaying, playbackState, videoWidth, videoHeight) {
        McpBridge.updatePlayback(
            PlaybackState(
                title = uiState.currentItemTitle,
                positionMs = currentPosition,
                durationMs = duration,
                isPlaying = isPlaying,
                playbackState = playbackState,
                videoWidth = videoWidth.toInt(),
                videoHeight = videoHeight.toInt(),
            ),
        )
    }

    LaunchedEffect(openSyncPlayDialogOnStart, canUseServerFeatures) {
        if (openSyncPlayDialogOnStart) {
            activeDialog = "syncplay"
            if (canUseServerFeatures) {
                viewModel.refreshSyncPlayGroups()
            }
            localSyncBridge?.dispatchUiAction(
                dev.spatialfin.localsync.service.LocalSyncUiAction.StartLanDiscovery,
            )
        }
    }

    fun openVoiceSearch(
        query: String,
        results: List<SpatialFinItem> = emptyList(),
        error: String? = null,
        loading: Boolean = false,
    ) {
        voiceSearchQuery = query
        voiceSearchLoading = loading
        voiceSearchError = error
        voiceSearchResults = results
        activeDialog = "voice_search"
    }

    fun updateVoiceSearchItem(updatedItem: SpatialFinItem) {
        voiceSearchResults =
            voiceSearchResults.map { item ->
                if (item.id == updatedItem.id) updatedItem else item
            }
    }

    fun currentRecommendationSnapshot(): PlayerStateSnapshot =
        buildPlayerStateSnapshot(
            player = player,
            uiState = uiState,
            controlsVisible = controlsVisible,
            voiceSearchOpen = voiceSearchOpen,
            voiceSearchQuery = voiceSearchQuery,
            voiceSearchResults = voiceSearchResults,
            recommendationContext = voice.recommendationContext,
            passthroughEnabled = passthroughEnabled,
            mediaStreams = uiState.currentMediaStreams,
            theaterSnapshot = SplitAvTheaterBridge.snapshot.value,
        )

    // Re-anchor the immersive 180/360 surface onto the viewer's current head
    // position with horizontal yaw-only orientation and aligned overlays.
    fun recenterImmersiveSurface() {
        if (!immersiveProjection) return
        val headPose = computeHeadCenteredPose(session)
        val (spherePose, overlayPose) = computeImmersiveViewerPoses(headPose, UI_DEPTH_METERS)
        lastAnchorHeadPos.value = headPose?.translation ?: Vector3.Zero
        VideoStageRig.applyImmersivePoses(
            videoEntity = videoEntity.value,
            videoRoot = videoRootEntity.value,
            subtitleController = subtitleSurfaceController,
            spherePose = spherePose,
            overlayPose = overlayPose,
        )
        runCatching {
            uiRootEntity.value?.let { root ->
                root.setPose(overlayPose)
                root.setScale(videoPanelScale)
            }
            if (!useSurfaceBackend) {
                subtitleRootEntity.value?.let { root ->
                    root.setPose(overlayPose)
                    root.setScale(1.0f)
                }
            }
        }
        lastReportedMovePose.value = spherePose
        libass.bumpOverlayAttachment()
    }

    fun recenterScreenToViewer(
        manualPitch: Boolean,
        resetScaleAndDepth: Boolean = false,
        overrideHeadPose: Pose? = null,
    ) {
        if (immersiveProjection) {
            recenterImmersiveSurface()
            return
        }
        if (
            XrLcrScreenLockPolicy.shouldUnpersistStandaloneWallAnchorOnRecenter(
                manualPitch = manualPitch,
                wallPinActive = wallPinActive,
                wallPinRequested = wallPinRequested,
                theaterSnapshot = theaterSnapshot,
            )
        ) {
            wallPinRequested = false
            wallPinStatus = null
            WallAnchor.unpersist(
                session,
                viewModel.appPreferences.getValue(viewModel.appPreferences.xrPlayerWallAnchorUuid),
            )
            viewModel.appPreferences.setValue(viewModel.appPreferences.xrPlayerWallAnchorUuid, "")
            viewModel.appPreferences.setValue(viewModel.appPreferences.xrPlayerWallPinned, false)
        }
        val targetDepth = if (resetScaleAndDepth) VIDEO_DEPTH_METERS else videoDepth
        val targetScale = if (resetScaleAndDepth) DEFAULT_VIDEO_PANEL_SCALE else videoPanelScale
        if (resetScaleAndDepth) {
            videoDepth = targetDepth
            videoPanelScale = targetScale
        }
        val headPose = overrideHeadPose ?: computeHeadCenteredPose(session)
        val headPos = headPose?.translation
        lastAnchorHeadPos.value = headPos ?: Vector3.Zero
        val targetPose = computeViewerCenteredPanelPose(headPose, targetDepth, manualPitch)
        val projectedOverlayPose = projectOverlayPoseTowardViewer(targetPose, headPos, UI_DEPTH_METERS)
        lastReportedMovePose.value = targetPose
        VideoStageRig.applyPoseAndScale(
            videoEntity = videoEntity.value,
            videoRoot = videoRootEntity.value,
            subtitleController = subtitleSurfaceController,
            videoPose = targetPose,
            videoScale = targetScale,
            isCurved = isSubtitleCurved,
        )
        runCatching {
            uiRootEntity.value?.let { root ->
                root.setPose(projectedOverlayPose)
                root.setScale(targetScale)
            }
        }
        if (!useSurfaceBackend) {
            runCatching {
                subtitleRootEntity.value?.let { root ->
                    root.setPose(projectedOverlayPose)
                    root.setScale(targetScale)
                }
            }
        }
        savePlayerRootPose(viewModel, targetPose)
        if (resetScaleAndDepth) {
            savePlayerRootScale(viewModel, targetScale)
            savePlayerRootDepth(viewModel, targetDepth)
        }
        libass.bumpOverlayAttachment()
    }

    // FCast casting controller — process-singleton so an active cast keeps streaming across
    // screen / Activity boundaries. We never call shutdown() here; that's process-scope only.
    val fcastCastingController = fcastController
    val fcastCastingState by fcastCastingController.status.collectAsState()

    val sessionController =
        remember(player, viewModel, activity) {
            PlayerSessionController(
                viewModel = viewModel,
                player = player,
                onControlsVisibilityChange = { controlsVisible = it },
                onNavigateBack = { requestExit("voice-go-back") },
                onShowVoiceSearch = ::openVoiceSearch,
                onShowSyncPlayDialog = {
                    activeDialog = "syncplay"
                    viewModel.refreshSyncPlayGroups()
                },
                onGoHome = {
                    val launchIntent =
                        Intent().setClassName(context, "dev.spatialfin.unified.UnifiedMainActivity")
                            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    runCatching {
                        context.startActivity(launchIntent)
                        activity?.finish()
                        true
                    }.getOrElse { false }
                },
                onCloseApp = { activity?.finishAffinity() },
                onLaunchSearchResult = {
                    onLaunchSearchResult(it)
                    activeDialog = null
                },
                onSearchQuery = onSearchQuery,
                getAvailableSyncPlayGroups = { latestSyncPlayGroups.value },
                setPassthroughEnabled = { enabled ->
                    updatePassthroughOpacity(if (enabled) 1.0f else 0.0f)
                },
                getPassthroughEnabled = { passthroughEnabled },
                setPassthroughOpacity = { opacity -> updatePassthroughOpacity(opacity) },
                getPassthroughOpacity = { effectivePassthroughOpacity },
                setCurvedScreenEnabled = { enabled -> updateCurvedScreen(enabled) },
                getCurvedScreenEnabled = { curvedScreenEnabled },
                setScreenCurvePreset = { presetKey ->
                    updateScreenCurvePreset(XrScreenCurvePreset.fromKey(presetKey))
                },
                getScreenCurvePreset = { screenCurvePreset.key },
                setStatsForNerdsEnabled = { enabled -> statsForNerdsEnabled = enabled },
                getStatsForNerdsEnabled = { statsForNerdsEnabled },
                onAdjustScale = { delta, reset ->
                    val updatedScale =
                        when {
                            reset -> DEFAULT_VIDEO_PANEL_SCALE
                            delta != null -> (videoPanelScale + delta).coerceIn(0.2f, 5.0f)
                            else -> videoPanelScale
                        }
                    videoPanelScale = updatedScale
                    savePlayerRootScale(viewModel, updatedScale)
                    VideoStageRig.applyScaleOnly(
                        videoEntity = videoEntity.value,
                        videoRoot = videoRootEntity.value,
                        subtitleController = subtitleSurfaceController,
                        videoScale = updatedScale,
                    )
                },
                onAdjustDistance = { delta, reset ->
                    val updatedDepth = if (reset) {
                        VIDEO_DEPTH_METERS
                    } else if (delta != null) {
                        (videoDepth + delta).coerceIn(2.0f, 15.0f)
                    } else {
                        videoDepth
                    }
                    videoDepth = updatedDepth
                    savePlayerRootDepth(viewModel, updatedDepth)
                },
                onResetScreenPlacement = { recenterScreenToViewer(manualPitch = true) },
                onCastToFCastReceiver = onCastToFCastReceiver@{ action ->
                    val url = resolveCastableStreamUrl()
                        ?: return@onCastToFCastReceiver "This item cannot be cast to another device"
                    val cfg = player.currentMediaItem?.localConfiguration
                    val container = cfg?.mimeType
                        ?: dev.jdtech.jellyfin.fcast.sender.PlayMessageBuilder.guessContainer(url)
                        ?: "video/mp4"
                    val play = dev.jdtech.jellyfin.fcast.sender.PlayMessageBuilder.build(
                        url = url,
                        container = container,
                        positionSeconds = (player.currentPosition.coerceAtLeast(0L)) / 1000.0,
                        title = uiState.currentItemTitle,
                    )
                    val host = action.host
                    val port = action.port
                    val receiver = if (host != null && port != null) {
                        dev.jdtech.jellyfin.fcast.sender.FCastReceiver(
                            host = host,
                            port = port,
                            name = action.name ?: host,
                        )
                    } else {
                        activeDialog = "fcast"
                        return@onCastToFCastReceiver "Open the cast picker to choose a receiver"
                    }
                    runCatching {
                        player.pause()
                        fcastCastingController.startCast(receiver, play)
                    }.fold(
                        onSuccess = { "Casting to ${receiver.name}" },
                        onFailure = { "Cast failed: ${it.message ?: "unknown error"}" },
                    )
                },
                onStopFCastCasting = {
                    runCatching { fcastCastingController.stopCast() }
                        .fold(
                            onSuccess = { "Casting stopped" },
                            onFailure = { "Stop failed: ${it.message ?: "unknown error"}" },
                        )
                },
                onTheaterAudioAction = { action ->
                    val snap = SplitAvTheaterBridge.snapshot.value
                    if (snap?.active != true) {
                        "Theater audio is not active"
                    } else {
                        when (action) {
                            is XrPlayerAction.SwitchTheaterRoom -> {
                                val target = snap.availableRooms.firstOrNull { it.receiverId == action.receiverId }
                                if (target?.isCurrent == true) {
                                    "Already playing in ${action.roomName}"
                                } else {
                                    SplitAvTheaterBridge.emitClientEvent(
                                        TheaterClientEvent.SwitchRoom(action.receiverId),
                                    )
                                    "Switching audio to ${action.roomName}"
                                }
                            }
                            is XrPlayerAction.ReturnToHeadsetAudio -> {
                                onEndSplitAvFromMaster()
                                "Returning to headset audio"
                            }
                            is XrPlayerAction.AdjustTheaterVolume -> {
                                val volumeControl = snap.telemetry.volumeControl
                                val pct = action.percentage
                                val delta = action.delta
                                val mutedArg = action.muted
                                when {
                                    volumeControl == "hardware_fixed" -> {
                                        "Volume is controlled by your soundbar remote"
                                    }
                                    volumeControl == "cec" -> when {
                                        pct != null -> "Use volume up or volume down in HDMI-CEC mode"
                                        delta != null && delta > 0f -> {
                                            SplitAvTheaterBridge.emitClientEvent(
                                                TheaterClientEvent.CecVolumeStep("volume_up"),
                                            )
                                            "Soundbar volume up"
                                        }
                                        delta != null && delta < 0f -> {
                                            SplitAvTheaterBridge.emitClientEvent(
                                                TheaterClientEvent.CecVolumeStep("volume_down"),
                                            )
                                            "Soundbar volume down"
                                        }
                                        mutedArg != null -> {
                                            SplitAvTheaterBridge.emitClientEvent(
                                                TheaterClientEvent.CecVolumeStep("mute_toggle"),
                                            )
                                            "Soundbar mute toggled"
                                        }
                                        else -> "Theater volume unchanged"
                                    }
                                    else -> {
                                        val ceiling = snap.maxSafeVolume.coerceIn(0.1, 1.0)
                                        when {
                                            pct != null -> {
                                                val nextVol = pct.toDouble().coerceIn(0.0, ceiling)
                                                SplitAvTheaterBridge.emitClientEvent(
                                                    TheaterClientEvent.SetVolume(volume = nextVol, muted = false),
                                                )
                                                "Theater volume ${(nextVol * 100.0).toInt()}%"
                                            }
                                            delta != null -> {
                                                val nextVol = (snap.masterVolume + delta.toDouble())
                                                    .coerceIn(0.0, ceiling)
                                                SplitAvTheaterBridge.emitClientEvent(
                                                    TheaterClientEvent.SetVolume(volume = nextVol, muted = false),
                                                )
                                                "Theater volume ${(nextVol * 100.0).toInt()}%"
                                            }
                                            mutedArg != null -> {
                                                SplitAvTheaterBridge.emitClientEvent(
                                                    TheaterClientEvent.SetVolume(
                                                        volume = snap.masterVolume.coerceIn(0.0, ceiling),
                                                        muted = mutedArg,
                                                    ),
                                                )
                                                if (mutedArg) "Theater audio muted" else "Theater audio unmuted"
                                            }
                                            else -> "Theater volume unchanged"
                                        }
                                    }
                                }
                            }
                            is XrPlayerAction.SetTheaterEqBypass -> {
                                val nextBypass = action.enabled ?: !snap.eqBypass
                                SplitAvTheaterBridge.emitClientEvent(
                                    TheaterClientEvent.SetEqBypass(nextBypass),
                                )
                                if (nextBypass) "EQ bypass enabled" else "EQ bypass disabled"
                            }
                            is XrPlayerAction.SetTheaterUpmixMode -> {
                                SplitAvTheaterBridge.emitClientEvent(
                                    TheaterClientEvent.SetUpmixMode(action.mode),
                                )
                                val label = when (action.mode) {
                                    "all_channel_stereo" -> "All-Channel Stereo"
                                    "dts_height_upmix" -> "DTS Height Upmix"
                                    "neural_height" -> "Neural Height"
                                    else -> "Native"
                                }
                                "Upmix set to $label"
                            }
                            else -> null
                        }
                    }
                },
            )
        }

    DisposableEffect(sessionController) {
        val activeSession = ActivePlayerSessionHolder.ActiveSession(
            controller = sessionController,
            snapshotProvider = { currentRecommendationSnapshot() },
            chaptersProvider = {
                viewModel.uiState.value.currentChapters.mapIndexed { index, chapter ->
                    (chapter.name ?: "Chapter ${index + 1}") to chapter.startPosition
                }
            },
            volumeProvider = { player.volume },
            speedProvider = { player.playbackParameters.speed },
            streamUrlProvider = { player.currentMediaItem?.localConfiguration?.uri?.toString() },
            currentItemIdProvider = { viewModel.uiState.value.currentItemId },
            // Resume position comes from Jellyfin's own playback state, which is what
            // "Continue Watching" means; startPositionMs is advisory only.
            onPlayMediaItem = { itemId, _, _ ->
                if (!canUseServerFeatures) {
                    "Server library unavailable in offline mode"
                } else {
                    runCatching {
                        val item = viewModel.repository.getItem(java.util.UUID.fromString(itemId))
                            ?: return@runCatching "Item not found"
                        onLaunchSearchResult(item)
                        "Playing ${item.name}"
                    }.getOrElse { "Could not start that item" }
                }
            },
            onVoiceCommand = { transcript ->
                runCatching {
                    val parsed = requireCommandCoordinator()
                        .parse(transcript, currentRecommendationSnapshot())
                    dispatchVoiceParseResult(sessionController, parsed)
                }.getOrElse { "Sorry, I couldn't process that." }
            },
        )
        ActivePlayerSessionHolder.bind(activeSession)
        onDispose {
            ActivePlayerSessionHolder.unbind(activeSession)
        }
    }

    fun speakAssistantReply(text: String, languageHint: String?, queueMode: Int = android.speech.tts.TextToSpeech.QUEUE_FLUSH) {
        voice.speakAssistantReply(
            text = text,
            languageHint = languageHint,
            spokenRepliesEnabled = assistantSpokenReplies,
            assistantVoiceName = assistantVoiceName,
            player = player,
            tts = voiceServices.tts,
            queueMode = queueMode,
        )
    }

    fun requestVoiceAssetsWarmup() {
        if (!viewModel.appPreferences.isMainProcess) return
        if (voice.voiceAssetsRequested) return
        voice.voiceAssetsRequested = true
        if (viewModel.appPreferences.getValue(viewModel.appPreferences.voiceAssistantGemmaEnabled)) {
            coroutineScope.launch {
                Timber.i("VOICE: requesting XR voice assets on demand")
                downloadManager.downloadModel()
            }
        }
    }

    fun requestVoiceCommand(source: String = "manual") {
        if (source != "manual" && voice.isVoiceTurnBusy(voiceState, isTtsSpeaking)) {
            Timber.i(
                "VOICE: player request ignored source=%s state=%s speaking=%b pendingSpeech=%b startedSpeech=%b jobActive=%b",
                source,
                voiceState,
                isTtsSpeaking,
                voice.assistantSpeechPendingStart,
                voice.assistantSpeechStarted,
                voice.activeVoiceJob?.isActive == true,
            )
            return
        }
        // Cancel any in-flight inference from the previous voice command before starting a new one.
        voice.activeVoiceJob?.cancel()
        voice.activeVoiceJob = null
        if (voiceState == VoiceState.LISTENING || voiceState == VoiceState.PROCESSING) {
            Timber.i("VOICE: player request ignored source=%s state=%s", source, voiceState)
            return
        }
        if (isTtsSpeaking) {
            tts.stop()
            voice.cancelPendingSpeech()
        }
        if (!voiceControlEnabled) {
            voice.voiceFeedback = "Voice control disabled"
            return
        }
        requestVoiceAssetsWarmup()
        if (!voiceService.isAvailable()) {
            voice.voiceFeedback = "On-device speech unavailable"
            return
        }
        if (!hasAudioPermission) {
            voice.shouldStartVoiceCapture = true
            dev.jdtech.jellyfin.core.util.XrPlayerSessionClient.setPermissionPromptPending(true)
            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        voice.shouldStartVoiceCapture = false
        Timber.i(
            "VOICE: player request starting source=%s followUpPending=%b followUpDeadlineMs=%d",
            source,
            voice.followUpPending,
            voice.followUpDeadlineMs,
        )
        voice.clearFollowUp()
        voice.voiceFeedback = null
        revealControls("voice-command")
        startVoiceCapture(
            voiceService = voiceService,
            commandCoordinatorProvider = ::requireCommandCoordinator,
            chatEngineProvider = ::requireChatEngine,
            recentSubtitles = subtitleContext.assistantLines,
            player = player,
            viewModel = viewModel,
            uiState = uiState,
            snapshot = buildPlayerStateSnapshot(
                player = player,
                uiState = uiState,
                controlsVisible = controlsVisible,
                voiceSearchOpen = voiceSearchOpen,
                voiceSearchQuery = voiceSearchQuery,
                voiceSearchResults = voiceSearchResults,
                recommendationContext = voice.recommendationContext,
                passthroughEnabled = passthroughEnabled,
                mediaStreams = uiState.currentMediaStreams,
                theaterSnapshot = SplitAvTheaterBridge.snapshot.value,
            ),
            controller = sessionController,
            telemetryStore = telemetryStore,
            onSearchQuery = onSearchQuery,
            assistantPreferences = AssistantPreferences(
                verbosity = assistantVerbosity,
                spoilerPolicy = assistantSpoilerPolicy,
                spokenRepliesEnabled = assistantSpokenReplies,
            ),
            responseLanguageHint =
                selectedTrackLanguage(player, C.TRACK_TYPE_TEXT, uiState.currentMediaStreams)
                    ?: selectedTrackLanguage(player, C.TRACK_TYPE_AUDIO, uiState.currentMediaStreams)
                    ?: selectedTrackName(player, C.TRACK_TYPE_TEXT, uiState.currentMediaStreams)
                    ?: selectedTrackName(player, C.TRACK_TYPE_AUDIO, uiState.currentMediaStreams),
            conversationHistory = voice.conversationHistory,
            onConversationTurn = { q, a ->
                voice.conversationHistory.add(q to a)
                if (voice.conversationHistory.size > 6) voice.conversationHistory.removeAt(0)
            },
            recommendationContext = voice.recommendationContext,
            onRecommendationContextUpdated = { voice.recommendationContext = it },
            onScheduleFollowUp = {
                voice.armFollowUpWindow("chat-reply", followUpListenWindowMs)
            },
            onGetSuggestions = {
                if (canUseServerFeatures) viewModel.repository.getSuggestions() else emptyList()
            },
            onResult = { voice.voiceFeedback = it },
            onSpokenReply = { text, lang, queueMode -> speakAssistantReply(text, lang, queueMode) },
            onCharacterScanActiveChanged = { voice.characterScanActive = it },
            onCastCardMatched = { matchedPeople ->
                voice.activeCastCard = CastCardUiModel(
                    matchedPeople = matchedPeople,
                    selectedPersonIndex = 0,
                    isLoadingRelated = true,
                )
            },
            subtitleCacheFallback = subtitleContext.cacheFallback,
            scope = coroutineScope,
            lastPointerPosition = lastPointerPosition,
            onJobStarted = { voice.activeVoiceJob = it },
            )
            }

    fun interruptVoiceCommand(reason: String) {
        voice.interruptVoiceCommand(
            reason = reason,
            voiceState = voiceState,
            isTtsSpeaking = isTtsSpeaking,
            tts = tts,
            voiceService = voiceService,
            followUpListenWindowMs = followUpListenWindowMs,
            scope = coroutineScope,
            followUpAutoStartDelayMs = followUpAutoStartDelayMs,
            onResumeFollowUp = { requestVoiceCommand("follow-up-interrupt") },
        )
    }

    // Reset conversation history when the playing item changes. Key on item id
    // (with title fallback) — two adjacent episodes can share a title and the
    // assistant must drop stale context when the actual item flips.
    LaunchedEffect(uiState.currentItemId ?: uiState.currentItemTitle) {
        voice.conversationHistory.clear()
        voice.recommendationContext = null
        voice.activeCastCard = null
    }

    LaunchedEffect(voice.activeCastCard?.matchedPeople, voice.activeCastCard?.selectedPersonIndex, canUseServerFeatures) {
        val card = voice.activeCastCard ?: return@LaunchedEffect
        val selectedPerson = card.selectedPerson ?: return@LaunchedEffect
        val personUuid = selectedPerson.id?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        if (!canUseServerFeatures || personUuid == null) {
            if (card.isLoadingRelated) {
                voice.activeCastCard = card.copy(relatedItems = emptyList(), isLoadingRelated = false)
            }
            return@LaunchedEffect
        }
        val related = runCatching {
            viewModel.repository.getPersonItems(
                personIds = listOf(personUuid),
                includeTypes = listOf(
                    org.jellyfin.sdk.model.api.BaseItemKind.MOVIE,
                    org.jellyfin.sdk.model.api.BaseItemKind.SERIES,
                ),
                recursive = true,
            )
        }.getOrDefault(emptyList())
            .filter { it.id.toString() != uiState.currentItemId }
            .take(6)

        val currentCard = voice.activeCastCard
        if (currentCard != null && currentCard.selectedPerson?.id == selectedPerson.id) {
            voice.activeCastCard = currentCard.copy(
                relatedItems = related,
                isLoadingRelated = false,
            )
        }
    }

    LaunchedEffect(isActuallyPaused, isTheaterRecovering) {
        if (isActuallyPaused && !isTheaterRecovering) {
            revealControls("playback-paused")
            showPausedMascot = false
            delay(PAUSED_MASCOT_DELAY_MS)
            showPausedMascot = true
            Timber.i("Paused mascot requested after pause delay")
        } else {
            showPausedMascot = false
            if (!isActuallyPaused) {
                Timber.d("Paused mascot hidden because playback resumed")
            }
        }
    }

    // Immersive environment: blackout during playback unless passthrough is active.
    LaunchedEffect(effectivePassthroughOpacity, passthroughEnabled) {
        val environment = session.scene.spatialEnvironment
        try {
            environment.preferredSpatialEnvironment =
                if (passthroughEnabled) null
                else SpatialEnvironment.SpatialEnvironmentPreference(imageBasedLightingAsset = null, geometry = null)
        } catch (_: Exception) {}
        XrPassthroughController.applyOpacity(session, effectivePassthroughOpacity)
    }

    LaunchedEffect(hasAudioPermission, voice.shouldStartVoiceCapture) {
        if (hasAudioPermission && voice.shouldStartVoiceCapture) {
            voice.shouldStartVoiceCapture = false
            requestVoiceCommand()
        }
    }

    LaunchedEffect(voiceGestureActive, hasHandTrackingPermission) {
        if (voiceGestureActive && !hasHandTrackingPermission) {
            dev.jdtech.jellyfin.core.util.XrPlayerSessionClient.setPermissionPromptPending(true)
            handTrackingPermissionLauncher.launch(HAND_TRACKING_PERMISSION)
        }
    }

    LaunchedEffect(session) {
        ensureHeadTrackingConfigured(session)
    }

    LaunchedEffect(session, hasHandTrackingPermission, voiceGestureActive) {
        if (!voiceGestureActive || !hasHandTrackingPermission) return@LaunchedEffect
        runCatching {
            session.configure(
                androidx.xr.runtime.Config.Builder(session.config)
                    .setHandTracking(HandTrackingMode.BOTH)
                    .setDeviceTracking(androidx.xr.runtime.DeviceTrackingMode.SPATIAL)
                    .build(),
            )
        }.onFailure { Timber.w(it, "VOICE: Player hand tracking not available") }
    }

    LaunchedEffect(pinchDetector, hasHandTrackingPermission, voiceGestureActive) {
        val detector = pinchDetector ?: return@LaunchedEffect
        if (!voiceGestureActive || !hasHandTrackingPermission) return@LaunchedEffect
        detector.gestureStates.collect { event ->
            when (event) {
                is SecondaryHandPinchDetector.GestureState.Arming -> {
                    voice.voiceGestureArmingProgress = event.progress
                    voice.voiceGestureHint = event.hint
                }
                is SecondaryHandPinchDetector.GestureState.Started -> {
                    voice.voiceGestureArmingProgress = 1f
                    voice.voiceGestureHint = null
                    when (event.gestureType) {
                        SecondaryHandPinchDetector.GestureType.ACTIVATE ->
                            requestVoiceCommand("gesture-activate")
                        SecondaryHandPinchDetector.GestureType.INTERRUPT ->
                            interruptVoiceCommand("fist-gesture")
                    }
                }
                is SecondaryHandPinchDetector.GestureState.Ended -> {
                    voice.voiceGestureArmingProgress = 0f
                    if (voiceState != VoiceState.LISTENING) {
                        voice.voiceGestureHint = null
                    }
                }
                SecondaryHandPinchDetector.GestureState.Idle -> {
                    voice.voiceGestureArmingProgress = 0f
                    if (voiceState != VoiceState.LISTENING) {
                        voice.voiceGestureHint = null
                    }
                }
            }
        }
    }

    LaunchedEffect(
        voice.followUpPending,
        voice.followUpDeadlineMs,
        isTtsSpeaking,
        voice.assistantSpeechPendingStart,
        voice.assistantSpeechStarted,
        voiceState,
        voice.activeVoiceJob,
    ) {
        if (
            !voice.followUpPending ||
            voice.followUpDeadlineMs == 0L ||
            isTtsSpeaking ||
            voice.assistantSpeechPendingStart ||
            voice.assistantSpeechStarted ||
            voiceState != VoiceState.IDLE ||
            voice.activeVoiceJob?.isActive == true
        ) {
            return@LaunchedEffect
        }
        val remaining = voice.followUpDeadlineMs - System.currentTimeMillis()
        if (remaining <= 0L) {
            voice.clearFollowUp()
            return@LaunchedEffect
        }
        delay(followUpAutoStartDelayMs)
        if (
            voice.followUpPending &&
            voice.followUpDeadlineMs > 0L &&
            !isTtsSpeaking &&
            !voice.assistantSpeechPendingStart &&
            !voice.assistantSpeechStarted &&
            voiceState == VoiceState.IDLE &&
            voice.activeVoiceJob?.isActive != true
        ) {
            Timber.i("VOICE: player auto-starting follow-up listening remainingMs=%d", voice.followUpDeadlineMs - System.currentTimeMillis())
            requestVoiceCommand("follow-up-auto")
        }
    }


    // Navigate back when playback ends or session is forcefully closed
    LaunchedEffect(forceClosed) {
        if (forceClosed) {
            runCatching { fcastCastingController.stopCast() }
            libass.reset()
            onBackClick()
        }
    }
    LaunchedEffect(Unit) {
        viewModel.eventsChannelFlow.collect { event ->
            when (event) {
                is PlayerEvents.NavigateBack -> requestExit("playback-ended")
                is PlayerEvents.ForceClose -> {
                    runCatching { fcastCastingController.stopCast() }
                    libass.reset()
                    onBackClick()
                }
                is PlayerEvents.IsPlayingChanged -> Unit
                is PlayerEvents.RelaunchUniversalForDrmChange -> {
                    val prepared = event.prepared
                    val relaunchIntent = XrPlayerActivity.createIntentForUniversalMedia(
                        context = context,
                        pluginId = prepared.pluginId,
                        itemId = prepared.playbackSessionId,
                        videoUrl = prepared.videoUrl,
                        title = prepared.title,
                        stereoMode = prepared.stereoMode,
                        projection = prepared.projection,
                        playbackSessionId = prepared.playbackSessionId,
                        isDrmProtected = prepared.isDrmProtected,
                        isAudioOnly = prepared.isAudioOnly,
                    )
                    dev.jdtech.jellyfin.core.util.XrPlayerSessionClient.notifyPendingLaunch(relaunchIntent)
                    context.startActivity(relaunchIntent)
                    libass.reset()
                    onBackClick()
                }
                is PlayerEvents.UniversalInteractionRequired -> {
                    libass.reset()
                    onBackClick()
                }
            }
        }
    }

    // Event-driven playback state. The previous implementation polled every 500 ms
    // regardless of whether anything changed; here isPlaying / playbackState /
    // duration / segment-on-seek are all driven by Player.Listener events, and the
    // only cadence-based work left is the position tick which pauses when not playing.
    DisposableEffect(player) {
        // Seed from the current player state so late-bound composition sees
        // accurate values before the first event arrives.
        currentPosition = player.currentPosition
        duration = player.duration.coerceAtLeast(0L)
        isPlaying = player.isPlaying
        playbackState = player.playbackState
        reportedVideoSize = player.videoSize
        activeMediaUri = player.currentMediaItem?.localConfiguration?.uri
        activeMediaId = player.currentMediaItem?.mediaId
        hasVideoTrack = player.currentTracks.hasVideoTrack()
        activeVideoColorInfo = XrSurfaceColorMetadata.extractActiveVideoColorInfo(player.currentTracks)
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlayingNow: Boolean) {
                isPlaying = isPlayingNow
            }
            override fun onPlaybackStateChanged(state: Int) {
                playbackState = state
                duration = player.duration.coerceAtLeast(0L)
            }
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                firstVideoFrameRendered = false
                reportedVideoSize = player.videoSize
                activeMediaUri = mediaItem?.localConfiguration?.uri
                activeMediaId = mediaItem?.mediaId
                hasVideoTrack = player.currentTracks.hasVideoTrack()
                activeVideoColorInfo = XrSurfaceColorMetadata.extractActiveVideoColorInfo(player.currentTracks)
                Timber.i(
                    "XR_VIDEO: media item transition reason=%d mediaId=%s stereo=%s hasVideoTrack=%b",
                    reason,
                    mediaItem?.mediaId,
                    currentStereoMode,
                    hasVideoTrack,
                )
            }
            override fun onTracksChanged(tracks: Tracks) {
                hasVideoTrack = tracks.hasVideoTrack()
                activeVideoColorInfo = XrSurfaceColorMetadata.extractActiveVideoColorInfo(tracks)
                // Authoritative projection tier: if the container's decoded video
                // Format carries spherical metadata, it overrides the filename
                // guess — unless the user has manually pinned the projection.
                if (!projectionManuallySet) {
                    val videoFormat = tracks.groups
                        .firstOrNull { it.type == C.TRACK_TYPE_VIDEO && it.length > 0 }
                        ?.getTrackFormat(0)
                    val detected = videoFormat?.let { projectionFromFormat(it) }
                    if (detected != null && detected != currentProjection) {
                        Timber.i(
                            "XR_VIDEO: container projection metadata detected=%s (was %s)",
                            detected,
                            currentProjection,
                        )
                        currentProjection = detected
                    }
                }
                Timber.i(
                    "XR_VIDEO: tracks changed videoGroups=%d hasVideoTrack=%b stereo=%s projection=%s playbackState=%s",
                    tracks.videoGroupCount(),
                    hasVideoTrack,
                    currentStereoMode,
                    currentProjection,
                    playerStateName(player.playbackState),
                )
            }
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                reportedVideoSize = videoSize
                Timber.i(
                    "XR_VIDEO: video size changed %dx%d pixelRatio=%.3f stereo=%s surfaceBound=%b entityPresent=%b",
                    videoSize.width,
                    videoSize.height,
                    videoSize.pixelWidthHeightRatio,
                    currentStereoMode,
                    videoSurfaceBound,
                    videoEntity.value != null,
                )
            }
            override fun onRenderedFirstFrame() {
                if (!firstVideoFrameRendered) {
                    activeMediaUri = player.currentMediaItem?.localConfiguration?.uri
                    activeMediaId = player.currentMediaItem?.mediaId
                    firstVideoFrameRendered = true
                    val videoSize = reportedVideoSize
                    Timber.i(
                        "XR_VIDEO: first rendered frame posMs=%d videoSize=%dx%d stereo=%s surfaceBound=%b entityPresent=%b",
                        player.currentPosition,
                        videoSize.width,
                        videoSize.height,
                        currentStereoMode,
                        videoSurfaceBound,
                        videoEntity.value != null,
                    )
                }
            }
            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                currentPosition = player.currentPosition
                viewModel.updateCurrentSegment()
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }

    // Position tick only while playing — stops waking up when paused or buffering.
    LaunchedEffect(player, isPlaying) {
        if (!isPlaying) return@LaunchedEffect
        while (true) {
            currentPosition = player.currentPosition
            viewModel.updateCurrentSegment()
            delay(500)
        }
    }

    LaunchedEffect(
        player,
        isPlaying,
        playbackState,
        hasVideoTrack,
        firstVideoFrameRendered,
        videoSurfaceBound,
        videoEntity.value,
        reportedVideoSize,
        currentStereoMode,
    ) {
        if (
            !isPlaying ||
            playbackState != Player.STATE_READY ||
            !hasVideoTrack ||
            firstVideoFrameRendered
        ) {
            return@LaunchedEffect
        }
        delay(XR_VIDEO_FIRST_FRAME_TIMEOUT_MS)
        if (
            player.isPlaying &&
            player.playbackState == Player.STATE_READY &&
            hasVideoTrack &&
            !firstVideoFrameRendered
        ) {
            val videoSize = reportedVideoSize
            val entity = videoEntity.value
            Timber.w(
                "XR_VIDEO: playback is audible/ready without first rendered frame timeoutMs=%d stereo=%s videoSize=%dx%d playbackState=%s surfaceBound=%b entityPresent=%b entityDisposed=%b surfaceValid=%b posMs=%d durationMs=%d videoGroups=%d",
                XR_VIDEO_FIRST_FRAME_TIMEOUT_MS,
                currentStereoMode,
                videoSize.width,
                videoSize.height,
                playerStateName(player.playbackState),
                videoSurfaceBound,
                entity != null,
                entity?.isDisposed == true,
                runCatching { entity?.getSurface()?.isValid == true }.getOrDefault(false),
                player.currentPosition,
                player.duration,
                player.currentTracks.videoGroupCount(),
            )
        }
    }

    // --- SceneCore video entity ---
    // Update root poses when depth changes.
    // This allows the + and - buttons to dynamically adjust the spatial layout.
    LaunchedEffect(
        videoDepth,
        videoPanelScale,
        videoRootEntity.value,
        uiRootEntity.value,
        subtitleRootEntity.value,
        moveInProgress,
        wallPinActive,
    ) {
        if (moveInProgress) return@LaunchedEffect
        // Immersive 180/360 is head-centred with a fixed forward overlay — the
        // flat depth/scale projection math doesn't apply.
        if (immersiveProjection) return@LaunchedEffect
        // Wall-pinned: the panel pose is owned by the wall AnchorSpace, not the
        // origin-relative depth projection. Leave it alone.
        if (wallPinActive) return@LaunchedEffect
        val videoRoot = videoRootEntity.value ?: return@LaunchedEffect
        val uiRoot = uiRootEntity.value ?: return@LaunchedEffect
        val subtitleRoot = subtitleRootEntity.value ?: return@LaunchedEffect

        val headPos = computeHeadCenteredPose(session)?.translation ?: lastAnchorHeadPos.value ?: Vector3.Zero
        lastAnchorHeadPos.value = headPos
        val currentVideoPose = lastReportedMovePose.value ?: safeGetEntityPose(videoRoot) ?: savedPlayerPose
        val relX = currentVideoPose.translation.x - headPos.x
        val relY = currentVideoPose.translation.y - headPos.y
        val relZ = currentVideoPose.translation.z - headPos.z
        val length = kotlin.math.sqrt(relX * relX + relY * relY + relZ * relZ)
        val viewDirection = if (length > 1e-3f) {
            Vector3(relX / length, relY / length, relZ / length)
        } else {
            Vector3(0f, 0f, -1f)
        }
        val newPos = Vector3(
            headPos.x + viewDirection.x * videoDepth,
            headPos.y + viewDirection.y * videoDepth,
            headPos.z + viewDirection.z * videoDepth,
        )
        val newVideoPose = Pose(
            newPos,
            viewerFacingRotation(newPos, headPos, allowPitch = true),
        )
        val newUiPose = projectOverlayPoseTowardViewer(newVideoPose, headPos, UI_DEPTH_METERS)

        VideoStageRig.applyPoseAndScale(
            videoEntity = videoEntity.value,
            videoRoot = videoRoot,
            subtitleController = subtitleSurfaceController,
            videoPose = newVideoPose,
            videoScale = videoPanelScale,
            isCurved = isSubtitleCurved,
        )
        uiRoot.setPose(newUiPose)
        uiRoot.setScale(videoPanelScale)
        if (!useSurfaceBackend) {
            subtitleRoot.setPose(newUiPose)
            subtitleRoot.setScale(videoPanelScale)
        }
        lastReportedMovePose.value = newVideoPose

        // Persist the new base position.
        savePlayerRootPose(viewModel, newVideoPose)
    }

    SpatialPlayerRecoveryEffect(
        session = session,
        lifecycleOwner = lifecycleOwner,
        enabled = !XrLcrScreenLockPolicy.shouldSuppressRecoveryEffect(wallPinActive, lcrScreenLockActive) &&
            videoRootEntity.value != null &&
            uiRootEntity.value != null &&
            subtitleRootEntity.value != null,
        moveInProgress = moveInProgress,
        onCancelMove = {
            val rollbackPose = preMoveSnapshotPose ?: savedPlayerPose
            val rollbackHeadPos = preMoveSnapshotHeadPos ?: lastAnchorHeadPos.value
            lastAnchorHeadPos.value = rollbackHeadPos
            VideoStageRig.applyPoseAndScale(
                videoEntity = videoEntity.value,
                videoRoot = videoRootEntity.value,
                subtitleController = subtitleSurfaceController,
                videoPose = rollbackPose,
                videoScale = videoPanelScale,
                isCurved = isSubtitleCurved,
            )
            runCatching {
                val uiRoot = uiRootEntity.value
                val subRoot = subtitleRootEntity.value
                if (uiRoot != null && subRoot != null) {
                    syncViewerProjectedOverlayRoots(
                        rollbackPose,
                        videoPanelScale,
                        rollbackHeadPos,
                        uiRoot,
                        subRoot,
                        UI_DEPTH_METERS,
                    )
                }
            }
            lastReportedMovePose.value = rollbackPose
            preMoveSnapshotPose = null
            preMoveSnapshotHeadPos = null
            moveInProgress = false
        },
        onStabilizationTick = { headPose ->
            if (immersiveProjection) {
                recenterImmersiveSurface()
            } else {
                val currentPose =
                    lastReportedMovePose.value ?: videoRootEntity.value?.let(::safeGetEntityPose)
                if (currentPose == null || isPanelOutsideComfortableFov(headPose, currentPose)) {
                    recenterScreenToViewer(
                        manualPitch = false,
                        resetScaleAndDepth = false,
                        overrideHeadPose = headPose,
                    )
                }
            }
        },
    )

    DisposableEffect(session) {
        val savedPose = savedPlayerPose
        val initialHeadPose = computeHeadCenteredPose(session)
        lastAnchorHeadPos.value = initialHeadPose?.translation
        // Immersive 180/360 centres the surface on the viewer and positions the
        // controls/subtitle panels at a fixed, reachable distance along the viewer's
        // horizontal yaw. Flat keeps the saved cinema pose unless it is outside the
        // viewer's comfortable field of view.
        val (videoCreatePose, overlayCreatePose) = if (immersiveProjection) {
            computeImmersiveViewerPoses(initialHeadPose, UI_DEPTH_METERS)
        } else {
            val flatPose = if (initialHeadPose != null && isPanelOutsideComfortableFov(initialHeadPose, savedPose)) {
                computeViewerCenteredPanelPose(initialHeadPose, videoDepth, manualPitch = false)
            } else {
                savedPose
            }
            flatPose to projectOverlayPoseTowardViewer(flatPose, initialHeadPose?.translation, UI_DEPTH_METERS)
        }
        val initialQuad = FloatSize2d(DEFAULT_VIDEO_WIDTH_METERS, DEFAULT_VIDEO_HEIGHT_METERS)
        val initialShape = if (universalIsDrmProtected) {
            SurfaceEntity.Shape.Quad(initialQuad)
        } else {
            runCatching {
                mapProjectionShape(
                    projection = currentProjection,
                    radiusMeters = VR_SPHERE_RADIUS_METERS,
                    quad = initialQuad,
                    curvedScreenEnabled = effectiveCurvedScreenEnabled,
                    wallPinActive = wallPinActive && !lcrScreenLockActive,
                    curveRadiusMeters = effectiveCurvePreset.radiusMeters,
                )
            }.getOrElse { SurfaceEntity.Shape.Quad(initialQuad) }
        }
        val surfaceProtection = if (universalIsDrmProtected) {
            SurfaceEntity.SurfaceProtection.PROTECTED
        } else {
            SurfaceEntity.SurfaceProtection.NONE
        }
        try {
            val activitySpace = session.scene.activitySpace
            val videoRoot = Entity.create(session, "PlayerVideoRoot", videoCreatePose, activitySpace)
            val uiRoot = Entity.create(session, "PlayerUiRoot", overlayCreatePose, activitySpace)
            val subtitleRoot = Entity.create(session, "PlayerSubtitleRoot", overlayCreatePose, activitySpace)
            if (!immersiveProjection) {
                videoRoot.setScale(videoPanelScale)
                uiRoot.setScale(videoPanelScale)
                subtitleRoot.setScale(videoPanelScale)
            }

            val sceneStereoMode = mapStereoMode(currentStereoMode) ?: SurfaceEntity.StereoMode.MONO
            Timber.i(
                "XR_VIDEO: creating SurfaceEntity stereo=%s requestedMode=%s shape=%.3fm x %.3fm rootPose=(%.3f, %.3f, %.3f)",
                sceneStereoMode,
                currentStereoMode,
                DEFAULT_VIDEO_WIDTH_METERS,
                DEFAULT_VIDEO_HEIGHT_METERS,
                videoCreatePose.translation.x,
                videoCreatePose.translation.y,
                videoCreatePose.translation.z,
            )
            val surfaceEntity = runCatching {
                SurfaceEntity.create(
                    session,
                    videoCreatePose,
                    initialShape,
                    sceneStereoMode,
                    SurfaceEntity.MediaBlendingMode.OPAQUE,
                    SurfaceEntity.SuperSampling.PENTAGON,
                    surfaceProtection,
                    activitySpace,
                )
            }.getOrElse {
                SurfaceEntity.create(
                    session,
                    videoCreatePose,
                    SurfaceEntity.Shape.Quad(initialQuad),
                    sceneStereoMode,
                    SurfaceEntity.MediaBlendingMode.OPAQUE,
                    SurfaceEntity.SuperSampling.PENTAGON,
                    surfaceProtection,
                    activitySpace,
                )
            }.apply {
                if (!immersiveProjection) setScale(videoPanelScale)
                // Soften the VR180 hemisphere seam so it blends into the blackout
                // environment. A full 360° sphere has no visible edge, so leave it.
                if (currentProjection == ProjectionModeDetector.PROJECTION_180) {
                    runCatching {
                        edgeFeatheringParams =
                            SurfaceEntity.EdgeFeatheringParams.RectangleFeather(0.1f, 0.1f)
                    }
                }
            }
            Timber.i(
                "XR_VIDEO: SurfaceEntity.create succeeded stereo=%s surfaceValid=%b entityDisposed=%b directPose=(%.3f, %.3f, %.3f)",
                surfaceEntity.stereoMode,
                runCatching { surfaceEntity.getSurface().isValid }.getOrDefault(false),
                surfaceEntity.isDisposed,
                videoCreatePose.translation.x,
                videoCreatePose.translation.y,
                videoCreatePose.translation.z,
            )
            lastReportedMovePose.value = videoCreatePose

            // Bind the native move affordance to the visible SurfaceEntity so its system glow
            // follows the video frame, while the surface remains a direct activitySpace child.
            // createCustomMovable gives us full control over the entity pose during a grab.
            // createSystemMovable snaps the entity to the user's hand position (arm's reach
            // ~2m) even when the video is 6m away, causing the jarring "jump to nose" bug.
            // With a custom movable we preserve depth and orient the panel toward the viewer.
            var grabDepth = videoDepth // depth locked at the moment the user starts a grab
            val movable = androidx.xr.scenecore.MovableComponent.createCustomMovable(
                session,
                false, // Never let a move gesture change apparent size.
                ContextCompat.getMainExecutor(context),
                object : androidx.xr.scenecore.EntityMoveListener {
                    override fun onMoveStart(
                        entity: androidx.xr.scenecore.Entity,
                        initialInputRay: androidx.xr.runtime.math.Ray,
                        initialPose: androidx.xr.runtime.math.Pose,
                        initialScale: Float,
                        initialParent: androidx.xr.scenecore.Entity,
                    ) {
                        preMoveSnapshotPose = lastReportedMovePose.value ?: safeGetEntityPose(videoRoot) ?: savedPose
                        preMoveSnapshotHeadPos = lastAnchorHeadPos.value
                        val headPos = computeHeadCenteredPose(session)?.translation ?: lastAnchorHeadPos.value
                        lastAnchorHeadPos.value = headPos
                        grabDepth = extractVideoDepth(initialPose, videoDepth, headPos)
                        val startPose = Pose(
                            initialPose.translation,
                            viewerFacingRotation(initialPose.translation, headPos ?: Vector3.Zero, allowPitch = true),
                        )
                        VideoStageRig.applyPoseAndScale(
                            videoEntity = entity,
                            videoRoot = videoRoot,
                            subtitleController = subtitleSurfaceController,
                            videoPose = startPose,
                            videoScale = videoPanelScale,
                            isCurved = isSubtitleCurved,
                        )
                        androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot {
                            lastReportedMovePose.value = startPose
                            // Do not update videoDepth yet to avoid triggering LaunchedEffect fights
                            moveInProgress = true
                        }
                        if (!controlsVisible && !isActuallyPaused) {
                            revealControls("video-move-start")
                        }
                        syncViewerProjectedOverlayRoots(
                            startPose,
                            videoPanelScale,
                            headPos,
                            uiRoot,
                            subtitleRoot,
                            UI_DEPTH_METERS,
                        )
                        val t = startPose.translation
                        Timber.i(
                            "subtitle: move start targetIsVideoSurface=%b targetClass=%s grabDepth=%.3f actualPos=(%.3f, %.3f, %.3f)",
                            entity == surfaceEntity,
                            entity.javaClass.simpleName,
                            grabDepth,
                            t.x, t.y, t.z
                        )
                    }

                    override fun onMoveUpdate(
                        entity: androidx.xr.scenecore.Entity,
                        currentInputRay: androidx.xr.runtime.math.Ray,
                        currentPose: androidx.xr.runtime.math.Pose,
                        currentScale: Float,
                    ) {
                        if (!moveInProgress) return
                        val headPos = computeHeadCenteredPose(session)?.translation ?: lastAnchorHeadPos.value
                        lastAnchorHeadPos.value = headPos
                        val depthPreservedPose = computeDragPose(
                            rayOrigin = currentInputRay.origin,
                            rayDirection = currentInputRay.direction,
                            headPos = headPos,
                            grabDepthMeters = grabDepth,
                        )
                        VideoStageRig.applyPoseAndScale(
                            videoEntity = entity,
                            videoRoot = videoRoot,
                            subtitleController = subtitleSurfaceController,
                            videoPose = depthPreservedPose,
                            videoScale = videoPanelScale,
                            isCurved = isSubtitleCurved,
                        )
                        androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot {
                            lastReportedMovePose.value = depthPreservedPose
                        }
                        syncViewerProjectedOverlayRoots(
                            depthPreservedPose,
                            videoPanelScale,
                            headPos,
                            uiRoot,
                            subtitleRoot,
                            UI_DEPTH_METERS,
                        )
                        if (System.currentTimeMillis() % 1000 < 50) { // Throttle logs to ~1fps
                            val t = depthPreservedPose.translation
                            Timber.d(
                                "subtitle: move update grabDepth=%.3f actualPos=(%.3f, %.3f, %.3f)",
                                grabDepth,
                                t.x, t.y, t.z
                            )
                        }
                    }

                    override fun onMoveEnd(
                        entity: androidx.xr.scenecore.Entity,
                        finalInputRay: androidx.xr.runtime.math.Ray,
                        finalPose: androidx.xr.runtime.math.Pose,
                        finalScale: Float,
                        updatedParent: androidx.xr.scenecore.Entity?,
                    ) {
                        if (!moveInProgress) {
                            preMoveSnapshotPose = null
                            preMoveSnapshotHeadPos = null
                            return
                        }
                        val headPos = computeHeadCenteredPose(session)?.translation ?: lastAnchorHeadPos.value
                        lastAnchorHeadPos.value = headPos
                        val finalTranslation = (lastReportedMovePose.value ?: finalPose).translation
                        val endPose = Pose(
                            finalTranslation,
                            viewerFacingRotation(finalTranslation, headPos ?: Vector3.Zero, allowPitch = true),
                        )
                        val effectiveDepth = extractVideoDepth(endPose, videoDepth, headPos)
                        VideoStageRig.applyPoseAndScale(
                            videoEntity = entity,
                            videoRoot = videoRoot,
                            subtitleController = subtitleSurfaceController,
                            videoPose = endPose,
                            videoScale = videoPanelScale,
                            isCurved = isSubtitleCurved,
                        )
                        androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot {
                            lastReportedMovePose.value = endPose
                            videoDepth = effectiveDepth
                            moveInProgress = false
                        }
                        preMoveSnapshotPose = null
                        preMoveSnapshotHeadPos = null
                        savePlayerRootDepth(viewModel, effectiveDepth)
                        syncViewerProjectedOverlayRoots(
                            endPose,
                            videoPanelScale,
                            headPos,
                            uiRoot,
                            subtitleRoot,
                            UI_DEPTH_METERS,
                        )
                        libass.bumpOverlayAttachment()
                        savePlayerRootPose(viewModel, endPose)
                        val t = endPose.translation
                        Timber.i(
                            "subtitle: move end effectiveDepth=%.3f actualPos=(%.3f, %.3f, %.3f)",
                            effectiveDepth,
                            t.x, t.y, t.z
                        )
                    }
                },
            )
            // Grab/move only makes sense for a flat panel — you can't drag a sphere
            // you're standing inside, and ResizableComponent isn't supported on the
            // hemisphere/sphere shapes. Immersive modes re-anchor via the Recenter
            // action instead, so we skip attaching the movable entirely.
            if (!immersiveProjection) {
                surfaceEntity.addComponent(movable)
                movable.size = videoMoveAffordanceBounds(
                    DEFAULT_VIDEO_WIDTH_METERS,
                    DEFAULT_VIDEO_HEIGHT_METERS,
                    effectiveCurvePreset.radiusMeters,
                )

                // SceneCore can briefly re-home a movable entity until the first interaction.
                // Re-apply the intended launch layout after the movable component attaches so the
                // screen starts in the cinema baseline instead of snapping there on first tap.
                VideoStageRig.applyPoseAndScale(
                    videoEntity = surfaceEntity,
                    videoRoot = videoRoot,
                    subtitleController = subtitleSurfaceController,
                    videoPose = videoCreatePose,
                    videoScale = videoPanelScale,
                    isCurved = isSubtitleCurved,
                )
                syncViewerProjectedOverlayRoots(
                    videoCreatePose,
                    videoPanelScale,
                    lastAnchorHeadPos.value,
                    uiRoot,
                    subtitleRoot,
                    UI_DEPTH_METERS,
                )
                lastReportedMovePose.value = videoCreatePose
            } else {
                // Immersive: lock the surface centred on the head and the overlays
                // a fixed distance straight ahead.
                VideoStageRig.applyImmersivePoses(
                    videoEntity = surfaceEntity,
                    videoRoot = videoRoot,
                    subtitleController = subtitleSurfaceController,
                    spherePose = videoCreatePose,
                    overlayPose = overlayCreatePose,
                )
                runCatching {
                    uiRoot.setPose(overlayCreatePose)
                    subtitleRoot.setPose(overlayCreatePose)
                }
                lastReportedMovePose.value = videoCreatePose
            }

            videoRootEntity.value = videoRoot
            uiRootEntity.value = uiRoot
            subtitleRootEntity.value = subtitleRoot
            videoEntity.value = surfaceEntity
            movableComponent.value = if (immersiveProjection) null else movable

        } catch (e: Exception) {
            Timber.e(e, "XR_VIDEO: failed to create SurfaceEntity path")
        }

        onDispose {
            Timber.i(
                "XR_VIDEO: disposing spatial player surface surfaceBound=%b firstFrame=%b entityPresent=%b playbackState=%s",
                videoSurfaceBound,
                firstVideoFrameRendered,
                videoEntity.value != null,
                playerStateName(player.playbackState),
            )
            if (!immersiveProjection && !wallPinActive && !lcrScreenLockActive) {
                videoRootEntity.value?.let { root ->
                    val finalPose = lastReportedMovePose.value ?: safeGetEntityPose(root)
                    finalPose?.let { savePlayerRootPose(viewModel, it) }
                }
            }
            savePlayerRootScale(viewModel, videoPanelScale)
            // Release voice/AI services so their background work (OkHttp dispatcher,
            // LiteRT/AICore handles, coroutine scopes) doesn't leak past the screen.
            voiceServices.destroy()
            dev.jdtech.jellyfin.player.core.video.SurfaceFrameRateController.clearFrameRate(
                runCatching { videoEntity.value?.getSurface() }.getOrNull(),
                (context as? Activity)?.window,
            )
            runCatching { player.clearVideoSurface() }
                .onSuccess {
                    videoSurfaceBound = false
                    Timber.i("XR_VIDEO: ExoPlayer video surface cleared")
                }
                .onFailure { Timber.w(it, "XR_VIDEO: failed to clear ExoPlayer video surface") }
            runCatching { videoEntity.value?.parent = null }
                .onSuccess { Timber.i("XR_VIDEO: SurfaceEntity detached") }
                .onFailure { Timber.w(it, "XR_VIDEO: failed to detach SurfaceEntity") }
            videoEntity.value = null
            runCatching { videoRootEntity.value?.parent = null }
            videoRootEntity.value = null
            runCatching { uiRootEntity.value?.parent = null }
            uiRootEntity.value = null
            runCatching { subtitleRootEntity.value?.parent = null }
            subtitleRootEntity.value = null
            runCatching { wallAnchorSpace.value?.parent = null }
            wallAnchorSpace.value = null
            runCatching { theaterAnchorSpace.value?.parent = null }
            theaterAnchorSpace.value = null
            movableComponent.value = null
            try { session.scene.spatialEnvironment.preferredSpatialEnvironment = null } catch (_: Exception) {}
            Timber.i("XR_VIDEO: spatial player surface disposal complete")
        }
    }

    LaunchedEffect(session, videoRootEntity.value) {
        if (videoRootEntity.value == null) return@LaunchedEffect
        pausedMascotAvailable =
            session.scene.spatialCapabilities.contains(SpatialCapability.SPATIAL_3D_CONTENT)
        if (!pausedMascotAvailable) {
            Timber.i("Skipping paused mascot: SPATIAL_3D_CONTENT not available")
        }
    }

    LaunchedEffect(videoRootEntity.value, uiRootEntity.value, subtitleRootEntity.value, videoEntity.value, pausedMascotAvailable, pausedMascotVisible) {
        while (true) {
            val entities = mutableListOf<EntityInfo>()
            videoRootEntity.value?.let { e ->
                val p = safeGetEntityPose(e)
                entities.add(EntityInfo("VideoRoot", e.javaClass.simpleName, p?.translation?.x ?: 0f, p?.translation?.y ?: 0f, p?.translation?.z ?: 0f, 1f, true))
            }
            uiRootEntity.value?.let { e ->
                val p = safeGetEntityPose(e)
                entities.add(EntityInfo("UiRoot", e.javaClass.simpleName, p?.translation?.x ?: 0f, p?.translation?.y ?: 0f, p?.translation?.z ?: 0f, 1f, true))
            }
            subtitleRootEntity.value?.let { e ->
                val p = safeGetEntityPose(e)
                entities.add(EntityInfo("SubtitleRoot", e.javaClass.simpleName, p?.translation?.x ?: 0f, p?.translation?.y ?: 0f, p?.translation?.z ?: 0f, 1f, true))
            }
            videoEntity.value?.let { e ->
                val p = safeGetEntityPose(e)
                entities.add(EntityInfo("VideoSurface", e.javaClass.simpleName, p?.translation?.x ?: 0f, p?.translation?.y ?: 0f, p?.translation?.z ?: 0f, 1f, true))
            }
            subtitleSurfaceController.entity?.let { e ->
                val p = safeGetEntityPose(e)
                entities.add(EntityInfo("SubtitleSurface", e.javaClass.simpleName, p?.translation?.x ?: 0f, p?.translation?.y ?: 0f, p?.translation?.z ?: 0f, 1f, useSurfaceBackend))
            }
            if (pausedMascotAvailable) {
                val p = PausedMascotPose.translation
                entities.add(EntityInfo("Mascot", "SpatialGltfModel", p.x, p.y, p.z, 1.35f, pausedMascotVisible))
            }
            McpBridge.updateScene(SceneState(entities))
            delay(1000L)
        }
    }

    LaunchedEffect(videoRootEntity.value, uiRootEntity.value, subtitleRootEntity.value, videoPanelScale) {
        val videoRoot = videoRootEntity.value ?: return@LaunchedEffect
        val uiRoot = uiRootEntity.value ?: return@LaunchedEffect
        val subtitleRoot = subtitleRootEntity.value ?: return@LaunchedEffect
        while (true) {
            // While pinned, LCR-anchored, immersive, or actively dragging, skip mirroring so we
            // never fight AnchorSpace or MovableComponent's live pose updates.
            if (
                wallPinActive ||
                (lcrScreenLockActive && theaterAnchorSpace.value != null) ||
                immersiveProjection ||
                moveInProgress
            ) {
                delay(200L)
                continue
            }
            val poseToMirror = lastReportedMovePose.value ?: safeGetEntityPose(videoRoot)
            poseToMirror?.let { pose ->
                VideoStageRig.applyPoseAndScale(
                    videoEntity = videoEntity.value,
                    videoRoot = null,
                    subtitleController = subtitleSurfaceController,
                    videoPose = pose,
                    videoScale = videoPanelScale,
                    isCurved = isSubtitleCurved,
                )
                if (useSurfaceBackend) {
                    val projectedPose = projectOverlayPoseTowardViewer(pose, lastAnchorHeadPos.value, UI_DEPTH_METERS)
                    runCatching {
                        uiRoot.setScale(videoPanelScale)
                        uiRoot.setPose(projectedPose)
                    }
                } else {
                    syncViewerProjectedOverlayRoots(
                        pose,
                        videoPanelScale,
                        lastAnchorHeadPos.value,
                        uiRoot,
                        subtitleRoot,
                        UI_DEPTH_METERS,
                    )
                }
            }
            delay(100L)
        }
    }

    LaunchedEffect(videoRootEntity.value) {
        val root = videoRootEntity.value ?: return@LaunchedEffect
        // Debounce writes to the last-known-still pose: poll fast so we catch when
        // the user lets go, but only commit after the pose stops changing for a
        // short window. Writing on every tick raced MovableComponent's final pose
        // with a stale sample and could overwrite the resting position.
        var lastSampledPose: Pose? = null
        var lastSavedPose: Pose? = null
        var lastSavedScale: Float = Float.NaN
        var stillSinceMs: Long = 0L
        val stillDebounceMs = 300L
        while (true) {
            // Don't persist the wall-local or immersive sphere pose over the saved free-move cinema pose.
            if (wallPinActive || immersiveProjection) { delay(250L); continue }
            val poseToSave = lastReportedMovePose.value ?: safeGetEntityPose(root)
            if (poseToSave != null) {
                lastReportedMovePose.value = poseToSave
                if (!posesApproximatelyEqual(poseToSave, lastSampledPose)) {
                    lastSampledPose = poseToSave
                    stillSinceMs = System.currentTimeMillis()
                } else if (
                    !posesApproximatelyEqual(poseToSave, lastSavedPose) &&
                    System.currentTimeMillis() - stillSinceMs >= stillDebounceMs
                ) {
                    savePlayerRootPose(viewModel, poseToSave)
                    lastSavedPose = poseToSave
                }
            }
            if (kotlin.math.abs(videoPanelScale - lastSavedScale) > 1e-4f) {
                savePlayerRootScale(viewModel, videoPanelScale)
                lastSavedScale = videoPanelScale
            }
            delay(100L)
        }
    }

    val playerMediaKey = when {
        isLocalSyncGuest -> "localsync:guest"
        joinSyncPlayGroupId != null -> "syncplay:join:$joinSyncPlayGroupId"
        mediaUri != null -> "uri:$mediaUri:start=$startFromBeginning"
        localMediaId != null -> "local:$localMediaId:start=$startFromBeginning"
        networkVideoId != null -> "network:$networkVideoId:start=$startFromBeginning"
        itemId != null ->
            "jellyfin:$itemId:kind=$itemKind:start=$startFromBeginning:source=${mediaSourceIndex ?: -1}" +
                ":bitrate=${maxBitrate ?: 0L}:audio=${audioStreamIndex ?: -1}" +
                ":sub=${subtitleStreamIndex ?: -1}:subOff=$subtitlesDisabled"
        universalVideoUrl != null && universalItemId != null && universalPluginId != null ->
            "universal:$universalPluginId:$universalItemId:$universalVideoUrl"
        else -> null
    }
    var initializedPlayerMediaKey by remember(player) { mutableStateOf<String?>(null) }
    var boundSurfaceRef by remember(player) { mutableStateOf<android.view.Surface?>(null) }
    LaunchedEffect(ephemeralDekReady, player) {
        if (!ephemeralDekReady && player.mediaItemCount == 0) {
            initializedPlayerMediaKey = null
        }
    }
    LaunchedEffect(player, videoEntity.value, playerMediaKey, ephemeralDekReady) {
        if (!ephemeralDekReady) return@LaunchedEffect
        val entity = videoEntity.value ?: run {
            videoSurfaceBound = false
            boundSurfaceRef = null
            return@LaunchedEffect
        }
        val surface = entity.getSurface()
        if (boundSurfaceRef !== surface || !videoSurfaceBound) {
            Timber.i(
                "XR_VIDEO: binding ExoPlayer video surface surfaceValid=%b stereo=%s playerState=%s videoSize=%dx%d",
                surface.isValid,
                currentStereoMode,
                playerStateName(player.playbackState),
                reportedVideoSize.width,
                reportedVideoSize.height,
            )
            player.setVideoSurface(surface)
            boundSurfaceRef = surface
            videoSurfaceBound = true
            Timber.i("XR_VIDEO: setVideoSurface complete")
        }
        if (playerMediaKey == null) {
            Timber.w("XR_VIDEO: no media id available after SurfaceEntity creation")
            return@LaunchedEffect
        }
        if (initializedPlayerMediaKey != playerMediaKey) {
            firstVideoFrameRendered = false
            Timber.i("XR_VIDEO: initializing player media key=%s", playerMediaKey)
            when {
                isLocalSyncGuest -> {
                    Timber.i("XR_VIDEO: Local Watch Together Guest active; awaiting Host LOAD_ITEM")
                }
                joinSyncPlayGroupId != null -> {
                    Timber.i("XR_VIDEO: joining Jellyfin SyncPlay group %s directly", joinSyncPlayGroupId)
                    viewModel.joinSyncPlayGroupDirect(joinSyncPlayGroupId)
                }
                mediaUri != null -> {
                    viewModel.initializeUriPlayer(
                        uri = mediaUri,
                        title = mediaTitle,
                        startFromBeginning = startFromBeginning,
                    )
                }
                localMediaId != null -> {
                    viewModel.initializeLocalPlayer(
                        localMediaId = localMediaId,
                        startFromBeginning = startFromBeginning,
                    )
                }
                networkVideoId != null -> {
                    viewModel.initializeNetworkPlayer(
                        networkVideoId = networkVideoId,
                        startFromBeginning = startFromBeginning,
                    )
                }
                itemId != null -> {
                    viewModel.initializePlayer(
                        itemId = itemId,
                        itemKind = itemKind,
                        startFromBeginning = startFromBeginning,
                        mediaSourceIndex = mediaSourceIndex,
                        maxBitrate = maxBitrate,
                        autoPlay = !splitAvHoldAtStart,
                        audioStreamIndex = audioStreamIndex,
                        subtitleStreamIndex = subtitleStreamIndex,
                        subtitlesDisabled = subtitlesDisabled,
                    )
                }
                universalVideoUrl != null && universalItemId != null && universalPluginId != null -> {
                    viewModel.initializePlayerForUniversal(
                        pluginId = universalPluginId,
                        itemId = universalItemId,
                        videoUrl = universalVideoUrl,
                        title = universalTitle ?: "External Video",
                        playbackSessionId = universalPlaybackSessionId,
                        activeLibass = libassRenderer != null,
                    )
                }
            }
            initializedPlayerMediaKey = playerMediaKey
        }
    }
    // Update SurfaceEntity shape when video dimensions, stereo mode, projection,
    // curved-screen toggle, or wall-pin state changes. All are consolidated here
    // to avoid races between separate effects.
    LaunchedEffect(
        reportedVideoSize,
        currentStereoMode,
        currentProjection,
        effectiveCurvePreset,
        effectiveMatteCrop,
        wallPinActive,
        lcrScreenLockActive,
        videoEntity.value,
    ) {
        val entityForProjection = videoEntity.value
        // Immersive 180/360 — apply the sphere/hemisphere shape (and the live
        // stereo layout) head-centred; skip all the flat quad aspect-ratio math.
        if (immersiveProjection) {
            if (entityForProjection != null) {
                // If the surface was created flat (e.g. container metadata upgraded
                // it to spherical at onTracksChanged), detach the now-meaningless
                // move affordance so it doesn't linger on the sphere.
                movableComponent.value?.let { mc ->
                    runCatching { entityForProjection.removeComponent(mc) }
                    movableComponent.value = null
                }
                val headPose = computeHeadCenteredPose(session)
                    ?: lastReportedMovePose.value
                    ?: Pose(Vector3(0f, 0f, 0f), Quaternion.Identity)
                val (spherePose, overlayPose) = computeImmersiveViewerPoses(headPose, UI_DEPTH_METERS)
                runCatching {
                    entityForProjection.shape = mapProjectionShape(
                        currentProjection,
                        VR_SPHERE_RADIUS_METERS,
                        FloatSize2d(DEFAULT_VIDEO_WIDTH_METERS, DEFAULT_VIDEO_HEIGHT_METERS),
                    )
                    entityForProjection.stereoMode =
                        mapStereoMode(currentStereoMode) ?: SurfaceEntity.StereoMode.MONO
                    VideoStageRig.applyImmersivePoses(
                        videoEntity = entityForProjection,
                        videoRoot = videoRootEntity.value,
                        subtitleController = subtitleSurfaceController,
                        spherePose = spherePose,
                        overlayPose = overlayPose,
                    )
                    uiRootEntity.value?.let {
                        it.setScale(1.0f)
                        it.setPose(overlayPose)
                    }
                    if (!useSurfaceBackend) {
                        subtitleRootEntity.value?.let {
                            it.setScale(1.0f)
                            it.setPose(overlayPose)
                        }
                    }
                    entityForProjection.edgeFeatheringParams =
                        if (currentProjection == ProjectionModeDetector.PROJECTION_180) {
                            SurfaceEntity.EdgeFeatheringParams.RectangleFeather(0.1f, 0.1f)
                        } else {
                            SurfaceEntity.EdgeFeatheringParams.NoFeathering()
                        }
                }
                lastReportedMovePose.value = spherePose
            }
            return@LaunchedEffect
        }
        // 1. Recalculate SAR/PAR-, stereo-, and matte-crop-aware video dimensions.
        val videoSize = reportedVideoSize
        val displayAspectRatio = computeDisplayAspectRatio(
            videoWidthPx = videoSize.width,
            videoHeightPx = videoSize.height,
            pixelWidthHeightRatio = videoSize.pixelWidthHeightRatio,
            stereoMode = currentStereoMode,
        )
        val uncroppedQuad = computeVideoWorldSize(
            displayAspectRatio = displayAspectRatio,
            baseWidthMeters = DEFAULT_VIDEO_WIDTH_METERS,
        )
        val worldQuad = computeCroppedVideoWorldSize(
            rawDisplayAspectRatio = displayAspectRatio,
            crop = effectiveMatteCrop,
            baseWidthMeters = DEFAULT_VIDEO_WIDTH_METERS,
        )
        val sceneStereoMode = mapStereoMode(currentStereoMode) ?: SurfaceEntity.StereoMode.MONO

        // 2. Apply the correct shape and pose to the entity.
        val entity = videoEntity.value
        if (entity == null) {
            videoWidth = worldQuad.width
            videoHeight = worldQuad.height
            activeSubtitleCrop = effectiveMatteCrop
            return@LaunchedEffect
        }
        // Flat or curved cinema panel with entity-level stereo mode and optional UV matte crop.
        val applyResult = applySurfaceShapeWithFallback(
            entity = entity,
            projection = currentProjection,
            radiusMeters = VR_SPHERE_RADIUS_METERS,
            quad = worldQuad,
            curvedScreenEnabled = effectiveCurvedScreenEnabled,
            wallPinActive = wallPinActive && !lcrScreenLockActive,
            curveRadiusMeters = effectiveCurvePreset.radiusMeters,
            uvCrop = effectiveMatteCrop,
            fallbackQuad = uncroppedQuad,
        )
        val appliedCrop = if (applyResult == ShapeApplyResult.DEGRADED_TO_FLAT && effectiveMatteCrop.isActive) {
            // Runtime rejected CustomMesh — keep uncropped dimensions so full UVs are never squished.
            customMeshCropRejected = true
            NormalizedCropRect.NONE
        } else {
            effectiveMatteCrop
        }
        val finalQuad = if (appliedCrop.isActive) worldQuad else uncroppedQuad
        videoWidth = finalQuad.width
        videoHeight = finalQuad.height
        activeSubtitleCrop = appliedCrop
        Timber.i(
            "XR_VIDEO: video geometry source=%dx%d par=%.3f ratio=%.4f crop=(%.3f,%.3f,%.3f,%.3f) requestedStereo=%s sceneStereo=%s world=%.3fm x %.3fm result=%s",
            videoSize.width,
            videoSize.height,
            videoSize.pixelWidthHeightRatio,
            displayAspectRatio,
            appliedCrop.left,
            appliedCrop.top,
            appliedCrop.right,
            appliedCrop.bottom,
            currentStereoMode,
            sceneStereoMode,
            videoWidth,
            videoHeight,
            applyResult,
        )
        entity.stereoMode = sceneStereoMode
        if (!wallPinActive && !(lcrScreenLockActive && theaterAnchorSpace.value != null)) {
            VideoStageRig.applyPoseAndScale(
                videoEntity = entity,
                videoRoot = null,
                subtitleController = subtitleSurfaceController,
                videoPose = lastReportedMovePose.value ?: savedPlayerPose,
                videoScale = videoPanelScale,
                isCurved = isSubtitleCurved,
            )
        }
        movableComponent.value?.size = videoMoveAffordanceBounds(
            videoWidth,
            videoHeight,
            effectiveCurvePreset.radiusMeters,
        )
    }

    LaunchedEffect(controlsVisible, isActuallyPaused) {
        if (!controlsVisible && !isActuallyPaused) {
            controlsInputActive = false
            orbiterInputActive = false
        }
    }

    LaunchedEffect(
        videoEntity.value,
        movableComponent.value,
        isLocked,
        controlsInputActive,
        orbiterInputActive,
        moveInProgress,
        wallPinActive,
        lcrScreenLockActive,
        theaterAnchorSpace.value,
        videoWidth,
        videoHeight,
        effectiveCurvePreset,
    ) {
        val videoSurface = videoEntity.value ?: return@LaunchedEffect
        val movable = movableComponent.value ?: return@LaunchedEffect
        val hasMovable =
            runCatching {
                videoSurface
                    .getComponentsOfType(androidx.xr.scenecore.MovableComponent::class.java)
                    .any { it === movable }
            }.getOrElse {
                Timber.d(it, "Unable to inspect XR screen movable component state")
                false
            }
        // Keep the video surface freely grab-and-movable whether playing, paused, or with controls
        // visible — only suspend MovableComponent while the pointer is actively interacting with
        // the control panel or orbiters (or when locked / wall-pinned / LCR-anchored).
        val allowMovement = shouldAllowXrScreenMovement(
            isLocked = isLocked,
            controlsInputActive = controlsInputActive,
            orbiterInputActive = orbiterInputActive,
            moveInProgress = moveInProgress,
            wallPinActive = wallPinActive,
            lcrAnchorLocked = lcrScreenLockActive && theaterAnchorSpace.value != null,
        )

        runCatching {
            if (!allowMovement && hasMovable) {
                videoSurface.removeComponent(movable)
                if (moveInProgress) {
                    val rollbackPose = preMoveSnapshotPose ?: savedPlayerPose
                    val rollbackHeadPos = preMoveSnapshotHeadPos ?: lastAnchorHeadPos.value
                    lastAnchorHeadPos.value = rollbackHeadPos
                    VideoStageRig.applyPoseAndScale(
                        videoEntity = videoSurface,
                        videoRoot = videoRootEntity.value,
                        subtitleController = subtitleSurfaceController,
                        videoPose = rollbackPose,
                        videoScale = videoPanelScale,
                        isCurved = isSubtitleCurved,
                    )
                    uiRootEntity.value?.let { uiRoot ->
                        subtitleRootEntity.value?.let { subRoot ->
                            syncViewerProjectedOverlayRoots(
                                rollbackPose,
                                videoPanelScale,
                                rollbackHeadPos,
                                uiRoot,
                                subRoot,
                                UI_DEPTH_METERS,
                            )
                        }
                    }
                    lastReportedMovePose.value = rollbackPose
                    preMoveSnapshotPose = null
                    preMoveSnapshotHeadPos = null
                }
                moveInProgress = false
                Timber.i("XR screen movement suspended during control input")
            } else if (allowMovement && !hasMovable) {
                videoSurface.addComponent(movable)
                movable.size = videoMoveAffordanceBounds(
                    videoWidth,
                    videoHeight,
                    effectiveCurvePreset.radiusMeters,
                )
                Timber.i("XR screen movement enabled")
            }
        }.onFailure {
            Timber.w(it, "Unable to update XR screen movement lock state")
        }
    }

    // Pin-to-wall driver: world-locks the flat panel onto a real wall via an ARCore
    // AnchorSpace, or tears the pin down. Flat projection only (immersive surfaces are
    // head-centred). Reparenting the surface/overlay roots under the wall anchor makes
    // them coplanar with the wall and inherit its orientation, so a side wall ends up
    // facing perpendicular into the room with no manual rotation. The conflicting
    // depth-projection / move / save effects above are gated on wallPinActive.
    LaunchedEffect(
        wallPinRequested,
        session,
        videoEntity.value,
        immersiveProjection,
        hasSceneUnderstandingPermission,
        theaterSnapshot?.active,
        theaterSnapshot?.lcrScreenLockEnabled,
    ) {
        val surface = videoEntity.value
        val videoRoot = videoRootEntity.value
        val uiRoot = uiRootEntity.value
        val subtitleRoot = subtitleRootEntity.value

        if (XrLcrScreenLockPolicy.shouldSuppressStandaloneWallAnchor(theaterSnapshot)) {
            if (wallPinActive || wallAnchorSpace.value != null) {
                val activitySpace = session.scene.activitySpace
                VideoStageRig.applyParentAndPose(
                    videoEntity = surface,
                    videoRoot = videoRoot,
                    subtitleController = subtitleSurfaceController,
                    parent = activitySpace,
                )
                runCatching { subtitleRoot?.parent = activitySpace }
                runCatching { wallAnchorSpace.value?.parent = null }
                wallAnchorSpace.value = null
                wallPinActive = false
            }
            return@LaunchedEffect
        }

        // Move ONLY the video surface + subtitles onto the wall. The controls overlay
        // (uiRoot) is deliberately LEFT where it is (head-relative, in front of the
        // viewer) so the player chrome — including the unpin/back affordances — always
        // stays reachable even if the wall is off to the side. Orientation is computed
        // to face the viewer and stay upright; the anchor is used only for position, so
        // its arbitrary/tilted frame can't roll or skew the picture.
        fun reparentToWall(anchor: androidx.xr.scenecore.AnchorSpace) {
            val scale = WallAnchor.panelScale(DEFAULT_VIDEO_WIDTH_METERS)
            val anchorWorld = runCatching {
                anchor.getPose(androidx.xr.scenecore.Space.ACTIVITY)
            }.getOrNull()
            val anchorPos = anchorWorld?.translation ?: Vector3(0f, 0f, -VIDEO_DEPTH_METERS)
            val headPos = computeHeadCenteredPose(session)?.translation
            val forward = WallAnchor.facingTowardViewer(anchorPos, headPos)
            val rot = WallAnchor.lookRotation(forward)
            val panelPos = Vector3(
                anchorPos.x + forward.x * WallAnchor.PANEL_STANDOFF_METERS,
                anchorPos.y,
                anchorPos.z + forward.z * WallAnchor.PANEL_STANDOFF_METERS,
            )
            val subtitlePos = Vector3(
                anchorPos.x + forward.x * WallAnchor.OVERLAY_FORWARD_METERS,
                anchorPos.y,
                anchorPos.z + forward.z * WallAnchor.OVERLAY_FORWARD_METERS,
            )
            val panelPose = Pose(panelPos, rot)
            val subtitlePose = Pose(subtitlePos, rot)
            VideoStageRig.applyParentAndPose(
                videoEntity = surface,
                videoRoot = videoRoot,
                subtitleController = subtitleSurfaceController,
                parent = anchor,
                videoPose = panelPose,
                videoScale = scale,
                isCurved = false,
                space = Space.ACTIVITY,
            )
            runCatching {
                subtitleRoot?.apply {
                    parent = anchor
                    setPose(subtitlePose, androidx.xr.scenecore.Space.ACTIVITY)
                    setScale(scale)
                }
            }.onFailure { Timber.w(it, "WALL_ANCHOR: reparent onto wall failed") }
            libass.bumpOverlayAttachment()
        }

        fun detachFromWall() {
            val activitySpace = session.scene.activitySpace
            VideoStageRig.applyParentAndPose(
                videoEntity = surface,
                videoRoot = videoRoot,
                subtitleController = subtitleSurfaceController,
                parent = activitySpace,
            )
            runCatching {
                subtitleRoot?.parent = activitySpace
            }.onFailure { Timber.w(it, "WALL_ANCHOR: detach from wall failed") }
            runCatching { wallAnchorSpace.value?.parent = null }
            wallAnchorSpace.value = null
            runCatching { theaterAnchorSpace.value?.parent = null }
            theaterAnchorSpace.value = null
            wallPinActive = false
            // Hand the panel back to the free-move cinema layout. The movement-gate
            // effect re-attaches the MovableComponent now that wallPinActive is false.
            recenterScreenToViewer(manualPitch = false, resetScaleAndDepth = false)
            libass.bumpOverlayAttachment()
        }

        // Cold-start persisted wall auto-restore (runs at most once per session before
        // any manual pin request, without prompting for permissions).
        if (!wallPinRequested && !wallAutoRestoreAttempted && !immersiveProjection && hasSceneUnderstandingPermission && surface != null) {
            wallAutoRestoreAttempted = true
            val savedPinned = viewModel.appPreferences.getValue(viewModel.appPreferences.xrPlayerWallPinned)
            val savedUuid = viewModel.appPreferences.getValue(viewModel.appPreferences.xrPlayerWallAnchorUuid)
            if (savedPinned && savedUuid.isNotBlank() && WallAnchor.enableSceneUnderstanding(session)) {
                val restored = WallAnchor.loadAndAwaitPersisted(
                    session = session,
                    uuid = savedUuid,
                    timeoutMs = WallAnchor.AUTO_RESTORE_WAIT_MS,
                )
                if (restored != null) {
                    val anchorPose = runCatching {
                        restored.getPose(androidx.xr.scenecore.Space.ACTIVITY)
                    }.getOrNull()
                    val headPose = computeHeadCenteredPose(session)
                    if (WallAnchor.shouldAutoRestorePersistedAnchor(headPose, anchorPose)) {
                        WallAnchor.logAnchorPose(restored)
                        movableComponent.value?.let { mc -> runCatching { surface.removeComponent(mc) } }
                        wallAnchorSpace.value = restored
                        reparentToWall(restored)
                        wallPinActive = true
                        wallPinRequested = true
                        wallPinStatus = "Pinned to wall"
                        Timber.i("WALL_ANCHOR: auto-restored uuid=%s", savedUuid)
                        return@LaunchedEffect
                    } else {
                        Timber.i("WALL_ANCHOR: skipped auto-restore outside FOV uuid=%s", savedUuid)
                        runCatching { restored.parent = null }
                    }
                }
            }
        }

        // Not pinned / not eligible → ensure any prior pin is undone.
        if (!wallPinRequested || immersiveProjection || surface == null) {
            if (wallPinActive || wallAnchorSpace.value != null) detachFromWall()
            return@LaunchedEffect
        }
        if (wallPinActive) return@LaunchedEffect

        if (!hasSceneUnderstandingPermission) {
            wallPinStatus = "Requesting wall access…"
            dev.jdtech.jellyfin.core.util.XrPlayerSessionClient.setPermissionPromptPending(true)
            sceneUnderstandingPermissionLauncher.launch(WallAnchor.SCENE_UNDERSTANDING_PERMISSION)
            return@LaunchedEffect
        }

        wallPinStatus = "Look at the wall…"
        if (!WallAnchor.enableSceneUnderstanding(session)) {
            wallPinStatus = "Wall tracking unavailable"
            wallPinRequested = false
            return@LaunchedEffect
        }

        // Pick the wall the user is actually facing (not whatever the runtime returns).
        val anchor = WallAnchor.findWallInFront(session, WallAnchor.ANCHOR_WAIT_MS)
        if (anchor == null) {
            wallPinStatus = "No wall in front — face a wall and retry"
            wallPinRequested = false
            return@LaunchedEffect
        }
        wallAnchorSpace.value = anchor

        when (WallAnchor.awaitAnchored(anchor, 5_000L)) {
            androidx.xr.scenecore.AnchorSpace.State.ANCHORED -> {
                WallAnchor.logAnchorPose(anchor)
                // Detach the move affordance so a grab can't fight the wall pose.
                movableComponent.value?.let { mc -> runCatching { surface.removeComponent(mc) } }
                reparentToWall(anchor)
                wallPinActive = true
                wallPinStatus = "Pinned to wall"
                WallAnchor.persist(anchor)?.let { persistedUuid ->
                    viewModel.appPreferences.setValue(
                        viewModel.appPreferences.xrPlayerWallAnchorUuid,
                        persistedUuid,
                    )
                    viewModel.appPreferences.setValue(
                        viewModel.appPreferences.xrPlayerWallPinned,
                        true,
                    )
                    Timber.i("WALL_ANCHOR: persisted uuid=%s", persistedUuid)
                }
            }
            else -> {
                wallPinStatus = "Couldn't lock the wall — try again"
                wallPinRequested = false
                runCatching { anchor.parent = null }
                wallAnchorSpace.value = null
            }
        }
    }

    // Theater Audio LCR Screen Lock driver:
    // Spawns flat cinema geometry at frame 0 from gravity + lcr_screen_plane, then runs a
    // one-shot <= 2_500 ms startup optical restore against the room's persisted ARCore anchor
    // (never mutating pref_xr_player_wall_anchor_uuid or calling WallAnchor.unpersist()).
    LaunchedEffect(
        session,
        videoEntity.value,
        lcrScreenLockActive,
        theaterSnapshot?.anchorUuid,
        hasSceneUnderstandingPermission,
    ) {
        val surface = videoEntity.value ?: return@LaunchedEffect
        val videoRoot = videoRootEntity.value
        val subtitleRoot = subtitleRootEntity.value

        if (!lcrScreenLockActive) {
            val wasLocked = theaterAnchorSpace.value != null ||
                theaterOpticalState != XrLcrScreenLockPolicy.OpticalAnchorState.IDLE
            if (theaterAnchorSpace.value != null) {
                val activitySpace = session.scene.activitySpace
                VideoStageRig.applyParentAndPose(
                    videoEntity = surface,
                    videoRoot = videoRoot,
                    subtitleController = subtitleSurfaceController,
                    parent = activitySpace,
                )
                runCatching { subtitleRoot?.parent = activitySpace }
                runCatching { theaterAnchorSpace.value?.parent = null }
                theaterAnchorSpace.value = null
            }
            theaterOpticalState = XrLcrScreenLockPolicy.OpticalAnchorState.IDLE
            if (wasLocked) {
                val restoredScale = loadSavedPlayerRootScale(viewModel)
                val restoredDepth = loadSavedPlayerRootDepth(viewModel)
                videoPanelScale = restoredScale
                videoDepth = restoredDepth
                recenterScreenToViewer(manualPitch = true, resetScaleAndDepth = false)
            }
            return@LaunchedEffect
        }

        val layout = XrLcrScreenLockPolicy.resolveFrame0ScreenLayout(
            plane = theaterSnapshot?.roomGeometry?.lcrScreenPlane,
            baseWidthMeters = DEFAULT_VIDEO_WIDTH_METERS,
        )

        // Frame-0 gravity flat spawn (always immediate so 0 lux dark rooms show video immediately).
        if (theaterOpticalState == XrLcrScreenLockPolicy.OpticalAnchorState.IDLE) {
            val headPose = computeHeadCenteredPose(session)
            val frame0Pose = XrLcrScreenLockPolicy.computeCenterSnapPose(headPose, layout)
            videoDepth = layout.depthMeters
            videoPanelScale = layout.scale
            lastReportedMovePose.value = frame0Pose
            VideoStageRig.applyPoseAndScale(
                videoEntity = surface,
                videoRoot = videoRoot,
                subtitleController = subtitleSurfaceController,
                videoPose = frame0Pose,
                videoScale = layout.scale,
                isCurved = isSubtitleCurved,
            )
        }

        if (theaterAnchorRestoreAttempted) return@LaunchedEffect
        theaterAnchorRestoreAttempted = true
        theaterOpticalState = XrLcrScreenLockPolicy.OpticalAnchorState.RESTORING

        val savedAnchorUuid = theaterSnapshot?.anchorUuid
        val restored = if (
            !savedAnchorUuid.isNullOrBlank() &&
            hasSceneUnderstandingPermission &&
            WallAnchor.enableSceneUnderstanding(session)
        ) {
            WallAnchor.loadAndAwaitPersisted(
                session = session,
                uuid = savedAnchorUuid,
                timeoutMs = XrLcrScreenLockPolicy.THEATER_OPTICAL_RESTORE_TIMEOUT_MS,
            )
        } else {
            null
        }

        if (restored != null) {
            val anchorPose = runCatching { restored.getPose(androidx.xr.scenecore.Space.ACTIVITY) }.getOrNull()
            if (anchorPose != null) {
                val headPos = computeHeadCenteredPose(session)?.translation
                val panelPose = XrLcrScreenLockPolicy.computeAnchorRelativeScreenPose(
                    anchorActivityPose = anchorPose,
                    anchorToMlpTransform = theaterSnapshot?.anchorToMlpTransform,
                    plane = theaterSnapshot?.roomGeometry?.lcrScreenPlane,
                    fallbackHeadPos = headPos,
                )
                movableComponent.value?.let { mc -> runCatching { surface.removeComponent(mc) } }
                theaterAnchorSpace.value = restored
                videoPanelScale = layout.scale
                lastReportedMovePose.value = panelPose
                VideoStageRig.applyParentAndPose(
                    videoEntity = surface,
                    videoRoot = videoRoot,
                    subtitleController = subtitleSurfaceController,
                    parent = restored,
                    videoPose = panelPose,
                    videoScale = layout.scale,
                    isCurved = isSubtitleCurved,
                    space = Space.ACTIVITY,
                )
                runCatching {
                    subtitleRoot?.apply {
                        parent = restored
                        setPose(
                            projectOverlayPoseTowardViewer(panelPose, headPos, UI_DEPTH_METERS),
                            androidx.xr.scenecore.Space.ACTIVITY,
                        )
                        setScale(layout.scale)
                    }
                }.onFailure { Timber.w(it, "THEATER_LCR: failed to attach screen to room anchor") }
                theaterOpticalState = XrLcrScreenLockPolicy.OpticalAnchorState.ANCHORED
                libass.bumpOverlayAttachment()
                Timber.i("THEATER_LCR: restored single room anchor uuid=%s", savedAnchorUuid)
                return@LaunchedEffect
            }
            runCatching { restored.parent = null }
        }

        // 0 lux / optical restore timeout -> non-blocking dark-room fallback banner.
        theaterOpticalState = XrLcrScreenLockPolicy.OpticalAnchorState.DARK_ROOM_FALLBACK
        Timber.i("THEATER_LCR: optical anchor unavailable within 2500ms — surfacing dark-room Center Snap banner")
    }

    LaunchedEffect(
        session,
        videoEntity.value,
        uiRootEntity.value,
        immersiveProjection,
        splitAvVideoRole,
        spatialAudioAvailable,
        wallPinActive,
    ) {
        spatialAudioController?.updateTarget(
            session = session,
            targetEntity = videoEntity.value,
            horizonEntity = uiRootEntity.value,
            immersiveProjection = immersiveProjection,
            splitAvMuted = splitAvVideoRole,
            spatialAudioCapable = spatialAudioAvailable,
        )
    }

    LaunchedEffect(videoEntity.value, activeVideoColorInfo) {
        XrSurfaceColorMetadata.applyToSurfaceEntity(videoEntity.value, activeVideoColorInfo)
    }

    // Frame rate matching: apply content frame rate to the video surface and UI compositing layer.
    val currentFrameRate by viewModel.currentFrameRate.collectAsState()
    LaunchedEffect(currentFrameRate, videoEntity.value) {
        val surface = runCatching { videoEntity.value?.getSurface() }.getOrNull()
        dev.jdtech.jellyfin.player.core.video.SurfaceFrameRateController.applyFrameRate(
            surface = surface,
            window = (context as? Activity)?.window,
            frameRate = currentFrameRate,
            allowNonSeamlessSwitch = true,
        )
    }

    // --- Layout calculations ---
    val uiScaleFactor = UI_DEPTH_METERS / videoDepth
    val subtitleScaleFactor = UI_DEPTH_METERS / videoDepth
    val scaledVideoWidthDp = videoWidth * subtitleScaleFactor * 1000f
    val scaledVideoHeightDp = videoHeight * subtitleScaleFactor * 1000f
    val subtitlePanelWidthDp = scaledVideoWidthDp
    val subtitlePanelHeightDp = scaledVideoHeightDp
    val finalSubtitleSize = xrSubtitleSize * (subtitlePanelHeightDp / 600f).coerceAtLeast(1f)
    val controlsReferenceHeightDp = videoHeight * uiScaleFactor * 1000f
    // Controls sit further below the video surface to prevent overlap.
    // Reduced offset from 1100f to 800f to bring them slightly higher/closer to video bottom.
    val controlsPanelY = -(controlsReferenceHeightDp / 2f + 800f)

    val subtitlePanelZDp = 0f
    // XR guide recommended spawn depth: 1.75 m (-1750 dp) from user.
    // We are bringing it closer to 1.75 m (sweet spot).
    val uiAnchorZDp = 0f

    val virtualPixelsPerMeter = remember(session) {
        runCatching { session.scene.virtualPixelDensity.pixelsPerMeter }.getOrDefault(0f)
    }
    val fallbackSubtitleMetrics = remember(
        videoWidth,
        videoHeight,
        videoPanelScale,
        videoDepth,
        virtualPixelsPerMeter,
        density.density,
        immersiveProjection,
    ) {
        computeFallbackPanelMetrics(
            videoWidthMeters = videoWidth,
            videoHeightMeters = videoHeight,
            videoScale = videoPanelScale,
            videoDepthMeters = videoDepth,
            uiDepthMeters = UI_DEPTH_METERS,
            pixelsPerMeter = virtualPixelsPerMeter,
            density = density.density,
            immersiveProjection = immersiveProjection,
        )
    }

    var stereoSubtitleDepthStep by remember { mutableIntStateOf(StereoSubtitleDepthPolicy.DEFAULT_STEP) }
    var stereoDepthPreviewToken by remember { mutableIntStateOf(0) }
    var vrSubtitleFollowMode by remember { mutableStateOf(VrSubtitleFollowMode.FOLLOW_VIEW) }
    var vrSubtitleRecenterToken by remember { mutableIntStateOf(0) }
    val showStereoSubtitleDepth = currentStereoMode != "mono" && !immersiveProjection
    val activeStereoDepthPlacement = remember(
        showStereoSubtitleDepth,
        stereoSubtitleDepthStep,
        videoDepth,
        videoPanelScale,
        videoWidth,
        effectiveCurvedScreenEnabled,
        wallPinActive,
        lcrScreenLockActive,
        effectiveCurvePreset,
    ) {
        if (!showStereoSubtitleDepth) {
            null
        } else {
            val isCurved = effectiveCurvedScreenEnabled && !(wallPinActive && !lcrScreenLockActive)
            StereoSubtitleDepthPolicy.computePlacement(
                step = stereoSubtitleDepthStep,
                videoDepthMeters = videoDepth,
                videoScale = if (wallPinActive && !lcrScreenLockActive) {
                    WallAnchor.panelScale(DEFAULT_VIDEO_WIDTH_METERS)
                } else {
                    videoPanelScale
                },
                videoWidthMeters = videoWidth,
                isCurved = isCurved,
                curveRadiusMeters = effectiveCurvePreset.radiusMeters,
            )
        }
    }

    XrSubtitleSurfaceHostEffects(
        session = session,
        controller = subtitleSurfaceController,
        libassRenderer = libassRenderer,
        libass = libass,
        videoSize = reportedVideoSize,
        currentStereoMode = currentStereoMode,
        videoWidth = videoWidth,
        videoHeight = videoHeight,
        videoPoseProvider = {
            lastReportedMovePose.value
                ?: videoEntity.value?.let(::safeGetEntityPose)
                ?: savedPlayerPose
        },
        videoScaleProvider = {
            if (wallPinActive && !lcrScreenLockActive) {
                WallAnchor.panelScale(DEFAULT_VIDEO_WIDTH_METERS)
            } else {
                videoPanelScale
            }
        },
        activeParentProvider = {
            when {
                lcrScreenLockActive && theaterAnchorSpace.value != null -> theaterAnchorSpace.value
                wallPinActive && wallAnchorSpace.value != null -> wallAnchorSpace.value
                else -> runCatching { session.scene.activitySpace }.getOrNull()
            }
        },
        immersiveOverlayPoseProvider = {
            val headPose = computeHeadCenteredPose(session)
            computeImmersiveViewerPoses(headPose, UI_DEPTH_METERS).second
        },
        curvedScreenEnabled = effectiveCurvedScreenEnabled,
        wallPinActive = wallPinActive && !lcrScreenLockActive,
        curveRadiusMeters = effectiveCurvePreset.radiusMeters,
        immersiveProjection = immersiveProjection,
        visualSubtitlesEnabled = uiState.visualSubtitlesEnabled,
        xrSubtitleSize = xrSubtitleSize.toInt(),
        captionStyle = captionStyle,
        crop = activeSubtitleCrop,
        stereoDepthPlacement = activeStereoDepthPlacement,
        previewCueRequestToken = stereoDepthPreviewToken,
        isVr180 = currentProjection == ProjectionModeDetector.PROJECTION_180,
        vrFollowMode = vrSubtitleFollowMode,
        vrRecenterToken = vrSubtitleRecenterToken,
    )

    // Controls at same depth as UI anchor.
    val controlsZDp = 0f

    // Emergency fallback SpatialPanel root is enabled ONLY when !useSurfaceBackend and there is
    // active subtitle content so it never intercepts raycasts during primary SurfaceEntity mode.
    val hasSubtitleContent = uiState.visualSubtitlesEnabled && libass.hasSubtitleContent
    LaunchedEffect(hasSubtitleContent, useSurfaceBackend, subtitleRootEntity.value) {
        subtitleRootEntity.value?.setEnabled(hasSubtitleContent && !useSurfaceBackend)
    }

    Subspace {
        if (pausedMascotVisible) {
            @OptIn(ExperimentalSpatialGltfModelApi::class)
            val mascotState = rememberSpatialGltfModelState(
                source = SpatialGltfModelSource.fromPath(Paths.get("models", "spatialfin.glb")),
            )
            @OptIn(ExperimentalSpatialGltfModelApi::class)
            SpatialGltfModel(
                state = mascotState,
                modifier = SubspaceModifier
                    .offset(
                        x = (PausedMascotPose.translation.x * 1000f).dp,
                        y = (PausedMascotPose.translation.y * 1000f).dp,
                        z = (PausedMascotPose.translation.z * 1000f).dp,
                    )
                    .rotate(PausedMascotPose.rotation)
                    .scale(1.35f),
            )
        }

        val subtitleRoot = subtitleRootEntity.value
        if (subtitleRoot != null && !useSurfaceBackend) {
            SceneCoreEntity(factory = { subtitleRoot }, modifier = SubspaceModifier) {
                XrSubtitleFallbackPanel(
                    metrics = fallbackSubtitleMetrics,
                    libass = libass,
                    xrSubtitleSize = xrSubtitleSize.toInt(),
                    captionStyle = captionStyle,
                )
            }
        }

        val videoRoot = videoRootEntity.value
        if (videoRoot != null) {
            SceneCoreEntity(factory = { videoRoot }, modifier = SubspaceModifier) {
                // ── Voice & Gesture Interaction ──
                // Anchored to the Video root so it stays visible and centered even if panels are hidden.
                VoiceControlOverlay(
                    state = voiceState,
                    partialTranscript = partialTranscript,
                    feedbackText = if (voice.characterScanActive) null else voice.voiceFeedback,
                    gestureArmingProgress = voice.voiceGestureArmingProgress,
                    gestureHint = voice.voiceGestureHint,
                    micLevel = voiceMicLevel,
                )
                CharacterScanOverlay(visible = voice.characterScanActive)
            }
        }

        val uiRoot = uiRootEntity.value
        if (uiRoot != null) {
            SceneCoreEntity(factory = { uiRoot }, modifier = SubspaceModifier) {
                // ── Pause Overlays (logo top-left, wall-clock top-right) ─────────────────────
                // Show / movie logo + wall-clock tuck into the corners of the video while paused.
                // Matches the Jellyfin Android TV top-panel affordance — a visual breadcrumb of
                // what's playing plus a quick glanceable clock + ETA when the viewer steps away.
                //
                // The `scaledVideoWidthDp` / `scaledVideoHeightDp` values are computed in the
                // uiRoot's *unscaled* dp space. The video surface is scaled visually by
                // `videoPanelScale` via `videoRoot.setScale`, but the Subspace layout does not
                // apply the parent entity's scale to child SpatialPanels — their dp offsets and
                // sizes remain in unscaled units. To have our overlay panels line up with the
                // video's real visual bounds, we pre-multiply by `videoPanelScale` here.
                val visualVideoWidthDp = scaledVideoWidthDp * videoPanelScale
                val visualVideoHeightDp = scaledVideoHeightDp * videoPanelScale
                val cornerInsetDp = 12f

                val logoUri = uiState.currentItemLogoUri
                if (logoUri != null) {
                    val logoPanelWidthDp = (visualVideoWidthDp * 0.26f).coerceAtLeast(240f)
                    val logoPanelHeightDp = (visualVideoHeightDp * 0.12f).coerceAtLeast(120f)
                    val logoPanelXDp = -(visualVideoWidthDp / 2f - logoPanelWidthDp / 2f - cornerInsetDp)
                    val logoPanelYDp = visualVideoHeightDp / 2f - logoPanelHeightDp / 2f - cornerInsetDp
                    SpatialPanel(
                        modifier = SubspaceModifier
                            .width(logoPanelWidthDp.dp)
                            .height(logoPanelHeightDp.dp)
                            .offset(x = logoPanelXDp.dp, y = logoPanelYDp.dp, z = 80.dp),
                    ) {
                        AnimatedVisibility(
                            visible = isActuallyPaused,
                            enter = fadeIn(),
                            exit = fadeOut(),
                        ) {
                            AsyncImage(
                                model = logoUri,
                                contentDescription = uiState.currentItemTitle,
                                contentScale = ContentScale.Fit,
                                alignment = Alignment.TopStart,
                                modifier = Modifier.fillMaxSize().padding(12.dp),
                            )
                        }
                    }
                }

                val clockPanelWidthDp = (visualVideoWidthDp * 0.20f).coerceAtLeast(320f)
                val clockPanelHeightDp = (visualVideoHeightDp * 0.10f).coerceAtLeast(140f)
                val clockPanelXDp = visualVideoWidthDp / 2f - clockPanelWidthDp / 2f - cornerInsetDp
                val clockPanelYDp = visualVideoHeightDp / 2f - clockPanelHeightDp / 2f - cornerInsetDp
                SpatialPanel(
                    modifier = SubspaceModifier
                        .width(clockPanelWidthDp.dp)
                        .height(clockPanelHeightDp.dp)
                        .offset(x = clockPanelXDp.dp, y = clockPanelYDp.dp, z = 80.dp),
                ) {
                    AnimatedVisibility(
                        visible = isActuallyPaused,
                        enter = fadeIn(),
                        exit = fadeOut(),
                    ) {
                        Box(
                            modifier = Modifier.fillMaxSize().padding(12.dp),
                            contentAlignment = Alignment.TopEnd,
                        ) {
                            dev.jdtech.jellyfin.core.presentation.components.PauseClockContent(
                                visible = isActuallyPaused,
                                positionMs = currentPosition,
                                durationMs = duration,
                                clockFontSize = 64.sp,
                                etaFontSize = 36.sp,
                                statusBadge = localSyncUiState.attributionBadge(),
                            )
                        }
                    }
                }

                val statsSnapshot = rememberPlaybackStatsSnapshot(
                    enabled = statsForNerdsEnabled,
                    player = player,
                    viewModel = viewModel,
                    audioModeSummaryOverride = if (spatialAudioAvailable) {
                        "XR 3D Spatial Audio (Point Source)"
                    } else if (splitAvVideoRole) {
                        "Split-A/V Companion Receiver"
                    } else {
                        null
                    },
                    subtitleEngineSummaryOverride = when {
                        !uiState.visualSubtitlesEnabled -> "Off"
                        libass.useLibass -> libassRenderer?.runtimeSummary(
                            sinkLabel = if (useSurfaceBackend) "XR Surface 60fps" else "XR Fallback 60fps",
                        ) ?: "libass JNI (60fps)"
                        else -> "Media3 Cue Overlay"
                    },
                )
                if (statsSnapshot != null) {
                    val statsPanelWidthDp = 460f
                    val statsPanelHeightDp = 340f
                    val statsPanelXDp = -(visualVideoWidthDp / 2f - statsPanelWidthDp / 2f - cornerInsetDp)
                    val statsPanelYDp = visualVideoHeightDp / 2f - statsPanelHeightDp / 2f - cornerInsetDp
                    SpatialPanel(
                        modifier = SubspaceModifier
                            .width(statsPanelWidthDp.dp)
                            .height(statsPanelHeightDp.dp)
                            .offset(x = statsPanelXDp.dp, y = statsPanelYDp.dp, z = 90.dp),
                    ) {
                        PlaybackStatsOverlay(
                            snapshot = statsSnapshot,
                            onClose = { statsForNerdsEnabled = false },
                        )
                    }
                }

                // Non-blocking 2-button dark-room Center Snap banner when 0 lux optical anchor
                // restore times out during Theater Audio LCR Screen Lock.
                if (XrLcrScreenLockPolicy.resolveDarkRoomBannerVisible(lcrScreenLockActive, theaterOpticalState)) {
                    val bannerYDp = visualVideoHeightDp / 2f - 110f
                    SpatialPanel(
                        modifier = SubspaceModifier
                            .width(920.dp)
                            .height(140.dp)
                            .offset(x = 0.dp, y = bannerYDp.dp, z = 110.dp),
                    ) {
                        androidx.compose.material3.Surface(
                            shape = RoundedCornerShape(28.dp),
                            color = Color(0xE6101622),
                            border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF4FC3F7).copy(alpha = 0.5f)),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(horizontal = 24.dp, vertical = 16.dp),
                                horizontalArrangement = Arrangement.spacedBy(16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "Dark room — align screen with Center (FC)",
                                    style = MaterialTheme.typography.headlineSmall,
                                    color = Color.White,
                                    modifier = Modifier.weight(1f),
                                )
                                androidx.compose.material3.OutlinedButton(
                                    onClick = {
                                        dev.jdtech.jellyfin.player.core.splitav.SplitAvTheaterBridge.emitClientEvent(
                                            dev.jdtech.jellyfin.player.core.splitav.TheaterClientEvent.CenterSnap(
                                                durationMs = 200,
                                                gainDbfs = -18.0,
                                            ),
                                        )
                                    },
                                ) {
                                    Text(
                                        text = "Play Center Chime",
                                        style = MaterialTheme.typography.titleLarge,
                                        color = Color(0xFF4FC3F7),
                                    )
                                }
                                androidx.compose.material3.Button(
                                    onClick = {
                                        val layout = XrLcrScreenLockPolicy.resolveFrame0ScreenLayout(
                                            plane = theaterSnapshot?.roomGeometry?.lcrScreenPlane,
                                            baseWidthMeters = DEFAULT_VIDEO_WIDTH_METERS,
                                        )
                                        val headPose = computeHeadCenteredPose(session)
                                        val snapPose = XrLcrScreenLockPolicy.computeCenterSnapPose(headPose, layout)
                                        val overlayPose = projectOverlayPoseTowardViewer(
                                            snapPose,
                                            headPose?.translation,
                                            UI_DEPTH_METERS,
                                        )
                                        videoDepth = layout.depthMeters
                                        videoPanelScale = layout.scale
                                        lastReportedMovePose.value = snapPose
                                        VideoStageRig.applyPoseAndScale(
                                            videoEntity = videoEntity.value,
                                            videoRoot = videoRootEntity.value,
                                            subtitleController = subtitleSurfaceController,
                                            videoPose = snapPose,
                                            videoScale = layout.scale,
                                            isCurved = isSubtitleCurved,
                                        )
                                        runCatching {
                                            uiRootEntity.value?.apply {
                                                setPose(overlayPose)
                                                setScale(layout.scale)
                                            }
                                            if (!useSurfaceBackend) {
                                                subtitleRootEntity.value?.apply {
                                                    setPose(overlayPose)
                                                    setScale(layout.scale)
                                                }
                                            }
                                        }
                                        theaterOpticalState = XrLcrScreenLockPolicy.OpticalAnchorState.ANCHORED
                                        libass.bumpOverlayAttachment()
                                    },
                                ) {
                                    Text(
                                        text = "Lock Here",
                                        style = MaterialTheme.typography.titleLarge,
                                    )
                                }
                            }
                        }
                    }
                }

                // XR hit testing against a fully transparent hidden panel is unreliable on
                // device. Keep a small dedicated reveal target near the bottom of the video
                // so controls can always be brought back after auto-hide.

                // ── Control Panel ────────────────────────────────────────────────────────────
                // Floats below the video. Secondary controls are in an Orbiter on the right
                // so the main panel stays uncluttered (cinema principle: screen first, UI second).
                SpatialPanel(
                    modifier = SubspaceModifier
                        .width(1800.dp)
                        .height(800.dp)
                        .offset(x = 0.dp, y = controlsPanelY.dp, z = controlsZDp.dp)
                        .resizable(),
                ) {
                    if (controlsVisible || isActuallyPaused) {
                        // Pointing at an orbiter keeps the chrome from auto-hiding AND suspends
                        // video-surface MovableComponent so orbiter presses never grab the screen.
                        val keepControlsAlive = Modifier.pointerInput(Unit) {
                            awaitPointerEventScope {
                                try {
                                    while (true) {
                                        val ev = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                                        when (ev.type) {
                                            PointerEventType.Enter,
                                            PointerEventType.Move,
                                            PointerEventType.Press,
                                            -> {
                                                orbiterInputActive = true
                                                resetAutoHide()
                                            }
                                            PointerEventType.Exit,
                                            PointerEventType.Release,
                                            -> {
                                                orbiterInputActive = false
                                            }
                                            else -> Unit
                                        }
                                    }
                                } finally {
                                    orbiterInputActive = false
                                }
                            }
                        }
                        // ── Stage orbiter (top) — controls for the cinema screen itself.
                        // Size −/reset/+, passthrough (theater) toggle, and lock. The lock
                        // stays reachable even while locked; the rest collapse away.
                        Orbiter(
                            position = OrbiterPosition.TopCenter(
                                offset = DpVolumeOffset(y = 40.dp, z = OrbiterDefaults.Elevation),
                            ),
                        ) {
                            StageControlsOrbiter(
                                isLocked = isLocked,
                                sizeLabel = "${Math.round(videoPanelScale / DEFAULT_VIDEO_PANEL_SCALE * 100f)}%",
                                smallerEnabled = videoPanelScale > 0.75f + 1e-3f,
                                biggerEnabled = videoPanelScale < 2.5f - 1e-3f,
                                passthroughEnabled = passthroughEnabled,
                                onSmaller = {
                                    videoPanelScale = (videoPanelScale - 0.08f).coerceAtLeast(0.75f)
                                    savePlayerRootScale(viewModel, videoPanelScale)
                                    resetAutoHide()
                                },
                                onResetSize = {
                                    recenterScreenToViewer(manualPitch = true, resetScaleAndDepth = true)
                                    resetAutoHide()
                                },
                                onBigger = {
                                    videoPanelScale = (videoPanelScale + 0.08f).coerceAtMost(2.5f)
                                    savePlayerRootScale(viewModel, videoPanelScale)
                                    resetAutoHide()
                                },
                                onRecenter = {
                                    recenterScreenToViewer(manualPitch = true, resetScaleAndDepth = false)
                                    resetAutoHide()
                                },
                                onPassthroughToggle = {
                                    updatePassthroughOpacity(
                                        XrPassthroughController.nextSteppedPreset(effectivePassthroughOpacity),
                                    )
                                    resetAutoHide()
                                },
                                onLockToggle = { isLocked = !isLocked; resetAutoHide() },
                                modifier = keepControlsAlive,
                                passthroughOpacity = effectivePassthroughOpacity,
                                curvedScreenEnabled = effectiveCurvedScreenEnabled,
                                curvePreset = effectiveCurvePreset,
                                onCurvedScreenToggle = if (!immersiveProjection && (!wallPinActive || lcrScreenLockActive)) {
                                    {
                                        updateScreenCurvePreset(screenCurvePreset.nextSteppedPreset())
                                        resetAutoHide()
                                    }
                                } else {
                                    null
                                },
                            )
                        }
                        if (!isLocked) {
                            // ── Track-options orbiter (left) — subtitles / audio / quality / speed.
                            Orbiter(
                                position = OrbiterPosition.CenterStart(
                                    offset = DpVolumeOffset(x = 40.dp, z = OrbiterDefaults.Elevation),
                                ),
                            ) {
                                TrackOptionsOrbiter(
                                    onSubtitleClick = { activeDialog = "subtitle"; resetAutoHide() },
                                    onAudioClick = { activeDialog = "audio"; resetAutoHide() },
                                    onQualityClick = { activeDialog = "quality"; resetAutoHide() },
                                    onSpeedClick = { activeDialog = "speed"; resetAutoHide() },
                                    onProjectionClick = { activeDialog = "projection"; resetAutoHide() },
                                    onSyncClick = { activeDialog = "sync"; resetAutoHide() },
                                    syncActive = subtitleOffsetMs != 0L || audioOffsetMs != 0L,
                                    modifier = keepControlsAlive,
                                )
                            }
                            // ── Session orbiter (right) — cast / SyncPlay / cast & crew / voice.
                            Orbiter(
                                position = OrbiterPosition.CenterEnd(
                                    offset = DpVolumeOffset(x = 40.dp, z = OrbiterDefaults.Elevation),
                                ),
                            ) {
                                SessionOrbiter(
                                    onCastClick = { activeDialog = "fcast"; resetAutoHide() },
                                    castActive = fcastCastingState ==
                                        dev.jdtech.jellyfin.fcast.sender.FCastCastingController.Status.Casting,
                                    onSyncPlayClick = {
                                        activeDialog = "syncplay"
                                        if (canUseServerFeatures) {
                                            viewModel.refreshSyncPlayGroups()
                                        }
                                        localSyncBridge?.dispatchUiAction(
                                            dev.spatialfin.localsync.service.LocalSyncUiAction.StartLanDiscovery,
                                        )
                                        resetAutoHide()
                                    },
                                    syncPlayActive = syncPlayState.activeGroup != null || localSyncUiState.active,
                                    onCastCrewClick = { activeDialog = "cast_crew"; resetAutoHide() },
                                    onVoiceClick = {
                                        requestVoiceCommand()
                                        resetAutoHide()
                                    },
                                    voiceControlEnabled = voiceControlEnabled,
                                    voiceAvailable = voiceService.isAvailable(),
                                    voiceState = voiceState,
                                    showSyncPlayButton = !splitAvVideoRole,
                                    modifier = keepControlsAlive,
                                )
                            }
                        }
                    }

                    val triggerXrAutoSync: () -> Unit = {
                        val snap = theaterSnapshot
                        val eligibility = liveAutoSyncController.checkEligibility(snap)
                        if (!eligibility.canRun) {
                            SplitAvTheaterBridge.emitClientEvent(
                                TheaterClientEvent.AutoSyncStatusUpdate(
                                    dev.jdtech.jellyfin.player.core.splitav.TheaterAutoSyncStatus(
                                        state = dev.jdtech.jellyfin.player.core.splitav.TheaterAutoSyncState.FAILED,
                                        message = eligibility.userMessage ?: "Auto-Sync unavailable",
                                        canUndo = false,
                                    ),
                                ),
                            )
                        } else if (hasAudioPermission) {
                            coroutineScope.launch { liveAutoSyncController.runAutoSync(snap) }
                        } else {
                            showAutoSyncRationale = true
                        }
                    }

                    Box(modifier = Modifier.fillMaxSize()) {
                        val isAutoSyncOverlayVisible = theaterSnapshot?.autoSync?.state != null &&
                            theaterSnapshot?.autoSync?.state != dev.jdtech.jellyfin.player.core.splitav.TheaterAutoSyncState.IDLE
                        val showControlPanel = controlsVisible || isActuallyPaused || isTheaterRecovering || isTheaterRecoveryPrompt || isAutoSyncOverlayVisible
                        AnimatedVisibility(
                            visible = showControlPanel,
                            enter = fadeIn(),
                            exit = fadeOut(),
                        ) {
                            ControlPanelUI(
                                player = player,
                                uiState = uiState,
                                isPlaying = isPlaying,
                                currentPosition = currentPosition,
                                duration = duration,
                                isLocked = isLocked,
                                spatialAudioAvailable = spatialAudioAvailable,
                                onControlInputActiveChange = { controlsInputActive = it },
                                onChaptersClick = {
                                    activeDialog = "chapters"
                                    resetAutoHide()
                                },
                                onBackClick = { requestExit("controls-back") },
                                resetAutoHide = { resetAutoHide() },
                                theaterSnapshot = theaterSnapshot,
                                onFoldBackToLocal = if (splitAvVideoRole) onEndSplitAvFromMaster else null,
                                onTriggerAutoSync = triggerXrAutoSync,
                                onTogglePlayPause = if (localSyncUiState.active) {
                                    {
                                        if (isPlaying) {
                                            viewModel.localSyncCoordinator?.onUserPause()
                                        } else {
                                            viewModel.localSyncCoordinator?.onUserPlay()
                                        }
                                    }
                                } else {
                                    null
                                },
                                onSeekBack = if (localSyncUiState.active) {
                                    {
                                        val backInc = viewModel.appPreferences.getValue(viewModel.appPreferences.playerSeekBackInc)
                                        viewModel.localSyncCoordinator?.onUserSeek((player.currentPosition - backInc).coerceAtLeast(0L))
                                    }
                                } else {
                                    null
                                },
                                onSeekForward = if (localSyncUiState.active) {
                                    {
                                        val fwdInc = viewModel.appPreferences.getValue(viewModel.appPreferences.playerSeekForwardInc)
                                        val maxDur = duration.takeIf { it > 0L } ?: Long.MAX_VALUE
                                        viewModel.localSyncCoordinator?.onUserSeek((player.currentPosition + fwdInc).coerceAtMost(maxDur))
                                    }
                                } else {
                                    null
                                },
                                onSeekTo = if (localSyncUiState.active) {
                                    { targetMs -> viewModel.localSyncCoordinator?.onUserSeek(targetMs) }
                                } else {
                                    null
                                },
                            )
                        }

                        if (!showControlPanel) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .clip(RoundedCornerShape(48.dp))
                                    .background(Color.Transparent)
                                    .pointerInput(Unit) {
                                        awaitPointerEventScope {
                                            while (true) {
                                                val event = awaitPointerEvent()
                                                if (event.type == PointerEventType.Enter ||
                                                    event.type == PointerEventType.Move) {
                                                    revealControls("hidden-panel-hover")
                                                }
                                            }
                                        }
                                    }
                                    .clickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = null,
                                        onClick = {
                                            revealControls("hidden-panel-click")
                                        },
                                    ),
                            )
                        }
                    }

                    if (activeDialog == "audio") {
                        SpatialDialog(onDismissRequest = { activeDialog = null }) {
                            TrackSelectionDialogContent(
                                title = stringResource(LocalR.string.select_audio_track),
                                player = player,
                                trackType = C.TRACK_TYPE_AUDIO,
                                onTrackSelected = { index -> viewModel.switchToTrack(C.TRACK_TYPE_AUDIO, index) },
                                onDismiss = { activeDialog = null },
                                mediaStreams = uiState.currentMediaStreams,
                                activeAudioStreamIndex = uiState.currentAudioStreamIndex,
                                onAudioStreamSelected = { streamIndex ->
                                    viewModel.changeAudioStream(streamIndex)
                                },
                                forceServerSideAudio = splitAvVideoRole,
                            )
                        }
                    }
                    if (activeDialog == "subtitle") {
                        SpatialDialog(onDismissRequest = { activeDialog = null }) {
                            TrackSelectionDialogContent(
                                title = stringResource(LocalR.string.select_subtitle_track),
                                player = player,
                                trackType = C.TRACK_TYPE_TEXT,
                                onTrackSelected = { index -> viewModel.switchToTrack(C.TRACK_TYPE_TEXT, index) },
                                onDismiss = { activeDialog = null },
                                onSearchSubtitles = if (canUseServerFeatures) {
                                    { activeDialog = "search_subtitles" }
                                } else {
                                    null
                                },
                                visualSubtitlesEnabled = uiState.visualSubtitlesEnabled,
                                mediaStreams = uiState.currentMediaStreams,
                                showStereoDepthControl = showStereoSubtitleDepth,
                                stereoDepthStep = stereoSubtitleDepthStep,
                                onStereoDepthStepChange = { newStep ->
                                    stereoSubtitleDepthStep = newStep
                                    stereoDepthPreviewToken++
                                },
                                showVrSubtitleControls = immersiveProjection,
                                vrFollowMode = vrSubtitleFollowMode,
                                onVrFollowModeChange = { vrSubtitleFollowMode = it },
                                onVrRecenterSubtitles = { vrSubtitleRecenterToken++ },
                            )
                        }
                    }
                    if (activeDialog == "search_subtitles" && canUseServerFeatures) {
                        SpatialDialog(onDismissRequest = {
                            activeDialog = null
                            viewModel.clearSubtitleSearchState()
                        }) {
                            SubtitleSearchDialogContent(
                                viewModel = viewModel,
                                onDismiss = {
                                    activeDialog = null
                                    viewModel.clearSubtitleSearchState()
                                },
                            )
                        }
                    }
                    if (activeDialog == "speed") {
                        SpatialDialog(onDismissRequest = { activeDialog = null }) {
                            SpeedDialogContent(
                                currentSpeed = viewModel.playbackSpeed,
                                onSpeedSelected = { speed -> viewModel.selectSpeed(speed) },
                                onDismiss = { activeDialog = null },
                            )
                        }
                    }
                    if (activeDialog == "projection") {
                        SpatialDialog(onDismissRequest = { activeDialog = null }) {
                            ProjectionDialogContent(
                                currentProjection = currentProjection,
                                onProjectionSelected = { projection ->
                                    projectionManuallySet = true
                                    currentProjection = projection
                                    resetAutoHide()
                                },
                                onRecenter = {
                                    recenterImmersiveSurface()
                                    resetAutoHide()
                                },
                                onDismiss = { activeDialog = null },
                                wallPinned = wallPinActive,
                                wallPinStatus = wallPinStatus,
                                onToggleWallPin = {
                                    val newRequested = !wallPinRequested
                                    wallPinRequested = newRequested
                                    if (!newRequested) {
                                        // Clear the persisted anchor on an explicit unpin.
                                        WallAnchor.unpersist(
                                            session,
                                            viewModel.appPreferences.getValue(viewModel.appPreferences.xrPlayerWallAnchorUuid),
                                        )
                                        viewModel.appPreferences.setValue(viewModel.appPreferences.xrPlayerWallAnchorUuid, "")
                                        wallPinStatus = null
                                    }
                                    viewModel.appPreferences.setValue(viewModel.appPreferences.xrPlayerWallPinned, newRequested)
                                    resetAutoHide()
                                },
                                curvedScreenEnabled = curvedScreenEnabled,
                                onToggleCurvedScreen = {
                                    updateCurvedScreen(!curvedScreenEnabled)
                                    resetAutoHide()
                                },
                                currentCurvePreset = screenCurvePreset,
                                onSelectCurvePreset = { preset ->
                                    updateScreenCurvePreset(preset)
                                    resetAutoHide()
                                },
                                matteCropMode = matteCropMode,
                                detectedMatteCrop = detectedMatteCrop,
                                isScanningMatteCrop = isScanningMatteCrop,
                                rawDisplayAspectRatio = activeRawDisplayAspectRatio,
                                isDrmProtected = isCurrentMediaDrm,
                                onSelectMatteCropMode = { mode ->
                                    selectMatteCropMode(mode)
                                    resetAutoHide()
                                },
                            )
                        }
                    }
                    if (activeDialog == "sync") {
                        val xrAutoSyncEligibility = liveAutoSyncController.checkEligibility(theaterSnapshot)
                        SpatialDialog(onDismissRequest = { activeDialog = null }) {
                            SyncOffsetDialogContent(
                                subtitleOffsetMs = subtitleOffsetMs,
                                audioOffsetMs = audioOffsetMs,
                                onAdjustSubtitleOffsetMs = { delta ->
                                    viewModel.adjustSubtitleOffsetMs(delta)
                                    resetAutoHide()
                                },
                                onResetSubtitleOffset = {
                                    viewModel.setSubtitleOffsetMs(0L)
                                    resetAutoHide()
                                },
                                onAdjustAudioOffsetMs = { delta ->
                                    viewModel.adjustAudioOffsetMs(delta)
                                    resetAutoHide()
                                },
                                onResetAudioOffset = {
                                    viewModel.setAudioOffsetMs(0L)
                                    resetAutoHide()
                                },
                                theaterSnapshot = theaterSnapshot,
                                onTriggerAutoSync = if (theaterSnapshot?.active == true) triggerXrAutoSync else null,
                                autoSyncDisabledReason = if (theaterSnapshot?.active == true && !xrAutoSyncEligibility.canRun) {
                                    xrAutoSyncEligibility.userMessage
                                } else {
                                    null
                                },
                                onDismiss = { activeDialog = null },
                                showPassthroughControls = !immersiveProjection,
                                passthroughOpacity = effectivePassthroughOpacity,
                                onPassthroughOpacityChange = { opacity ->
                                    updatePassthroughOpacity(opacity)
                                    resetAutoHide()
                                },
                            )
                        }
                    }
                    if (showAutoSyncRationale) {
                        SpatialDialog(onDismissRequest = { showAutoSyncRationale = false }) {
                            Surface(
                                shape = RoundedCornerShape(28.dp),
                                color = Color(0xFF14161B),
                                modifier = Modifier.width(520.dp),
                            ) {
                                Column(
                                    modifier = Modifier.padding(28.dp),
                                    verticalArrangement = Arrangement.spacedBy(16.dp),
                                ) {
                                    Text(
                                        text = "Microphone Access for Auto-Sync",
                                        style = MaterialTheme.typography.headlineSmall,
                                        color = Color.White,
                                    )
                                    Text(
                                        text = "Auto-Sync listens for 4.5 seconds to measure room speaker timing. Microphone audio stays in memory on this headset and is never saved or sent over the network.",
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = Color.White.copy(alpha = 0.85f),
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.End,
                                    ) {
                                        TextButton(onClick = { showAutoSyncRationale = false }) {
                                            Text("Cancel")
                                        }
                                        Spacer(Modifier.width(12.dp))
                                        Button(
                                            onClick = {
                                                showAutoSyncRationale = false
                                                pendingAutoSyncAfterPermission = true
                                                dev.jdtech.jellyfin.core.util.XrPlayerSessionClient.setPermissionPromptPending(true)
                                                audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                            },
                                        ) {
                                            Text("Continue")
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (activeDialog == "chapters") {
                        SpatialDialog(onDismissRequest = { activeDialog = null }) {
                            ChaptersDialogContent(
                                chapters = uiState.currentChapters,
                                currentPosition = currentPosition,
                                onPreviousChapter = {
                                    viewModel.seekToPreviousChapter()
                                    resetAutoHide()
                                },
                                onNextChapter = {
                                    viewModel.seekToNextChapter()
                                    resetAutoHide()
                                },
                                onSelectChapter = { index ->
                                    viewModel.seekToChapterIndex(index)
                                    resetAutoHide()
                                    activeDialog = null
                                },
                                onDismiss = { activeDialog = null },
                            )
                        }
                    }
                    if (activeDialog == "quality") {
                        SpatialDialog(onDismissRequest = { activeDialog = null }) {
                            QualityDialogContent(
                                currentMaxBitrate = viewModel.xrProcessPreferenceBridge.getPlayerMaxBitrate()
                                    ?: viewModel.appPreferences.getValue(viewModel.appPreferences.playerMaxBitrate),
                                transcodeReason = uiState.currentTranscodeReason,
                                onQualitySelected = { bitrate ->
                                    if (itemId != null) {
                                        viewModel.changeQuality(itemId, itemKind, bitrate)
                                    }
                                },
                                onDismiss = { activeDialog = null },
                                statsForNerdsEnabled = statsForNerdsEnabled,
                                onToggleStatsForNerds = {
                                    statsForNerdsEnabled = !statsForNerdsEnabled
                                    resetAutoHide()
                                },
                            )
                        }
                    }
                    if (activeDialog == "cast_crew") {
                        SpatialDialog(onDismissRequest = { activeDialog = null }) {
                            CastCrewDialogContent(
                                title = uiState.currentItemTitle,
                                overview = uiState.currentOverview,
                                people = uiState.currentPeople,
                                onDismiss = { activeDialog = null },
                            )
                        }
                    }
                    if (activeDialog == "fcast") {
                        SpatialDialog(onDismissRequest = { activeDialog = null }) {
                            Surface(
                                modifier = Modifier.widthIn(max = 960.dp),
                                shape = RoundedCornerShape(32.dp),
                            ) {
                                androidx.compose.foundation.layout.Column {
                                    if (splitAvVideoRole) {
                                        // Sender-side fold: ask the receiver to stop and let
                                        // the cascade in SplitAvController.endByReceiver
                                        // unmute the master so audio comes back to the XR.
                                        androidx.compose.material3.Button(
                                            onClick = {
                                                // Route through the IPC bridge to the
                                                // main-process SplitAvController; the
                                                // :xrplayer-local FCast controller has no
                                                // session so stopCast() here did nothing.
                                                onEndSplitAvFromMaster()
                                                activeDialog = null
                                            },
                                            modifier = androidx.compose.ui.Modifier
                                                .fillMaxWidth()
                                                .padding(
                                                    start = 40.dp,
                                                    end = 40.dp,
                                                    top = 40.dp,
                                                ),
                                        ) {
                                            androidx.compose.material3.Text(
                                                text = "Stop split-A/V — play audio on this headset",
                                            )
                                        }
                                    }
                                dev.jdtech.jellyfin.fcast.ui.FCastReceiverPickerSheet(
                                    onReceiverPicked = { receiver ->
                                        val url = resolveCastableStreamUrl()
                                        if (url == null) {
                                            activeDialog = null
                                            return@FCastReceiverPickerSheet
                                        }
                                        val cfg = player.currentMediaItem?.localConfiguration
                                        val container =
                                            cfg?.mimeType
                                                ?: dev.jdtech.jellyfin.fcast.sender.PlayMessageBuilder.guessContainer(url)
                                                ?: "video/mp4"
                                        val play =
                                            dev.jdtech.jellyfin.fcast.sender.PlayMessageBuilder.build(
                                                url = url,
                                                container = container,
                                                positionSeconds = (player.currentPosition.coerceAtLeast(0L)) / 1000.0,
                                                title = uiState.currentItemTitle,
                                            )
                                        coroutineScope.launch {
                                            runCatching {
                                                // Pause-on-cast: hand off to the receiver and stop
                                                // burning the local decoder. Matches Google Cast UX.
                                                player.pause()
                                                fcastCastingController.startCast(receiver, play)
                                            }
                                        }
                                        activeDialog = null
                                    },
                                    onDismiss = { activeDialog = null },
                                )
                                }
                            }
                        }
                    }
                    if (activeDialog == "syncplay") {
                        SpatialDialog(
                            onDismissRequest = {
                                localSyncBridge?.dispatchUiAction(
                                    dev.spatialfin.localsync.service.LocalSyncUiAction.StopLanDiscovery,
                                )
                                activeDialog = null
                            },
                        ) {
                            val currentItemForHost by viewModel.currentPlayerItemFlow.collectAsState()
                            val resolvedMediaUri = viewModel.currentMediaUri?.toString()
                                ?: currentItemForHost?.mediaSourceUri
                            SyncPlayDialogContent(
                                state = syncPlayState,
                                onRefresh = { viewModel.refreshSyncPlayGroups() },
                                onCreateGroup = { viewModel.createSyncPlayGroup() },
                                onJoinGroup = { viewModel.joinSyncPlayGroup(it) },
                                onLeaveGroup = { viewModel.leaveSyncPlayGroup() },
                                onDismiss = {
                                    localSyncBridge?.dispatchUiAction(
                                        dev.spatialfin.localsync.service.LocalSyncUiAction.StopLanDiscovery,
                                    )
                                    activeDialog = null
                                },
                                canUseServerFeatures = canUseServerFeatures,
                                localSyncUiState = localSyncUiState,
                                discoveredLanHosts = localSyncLanHosts,
                                canHostLocalSync = !isLocalSyncGuest && currentItemForHost != null,
                                currentMediaUriString = resolvedMediaUri,
                                isCurrentItemJellyfin = currentItemForHost?.contentSource == dev.jdtech.jellyfin.player.core.domain.models.PlayerContentSource.JELLYFIN,
                                autoStartOnOpen = openSyncPlayDialogOnStart,
                                preferredMode = preferredWatchTogetherMode,
                                statsForNerdsEnabled = statsForNerdsEnabled,
                                onToggleStatsForNerds = { statsForNerdsEnabled = !statsForNerdsEnabled },
                                onStartLocalLanHost = {
                                    val item = viewModel.currentPlayerItemFlow.value ?: return@SyncPlayDialogContent
                                    val uriStr = viewModel.currentMediaUri?.toString() ?: item.mediaSourceUri
                                    if (uriStr.isBlank()) return@SyncPlayDialogContent
                                    val ext = uriStr.substringBefore('?').substringAfterLast('.', "mkv").lowercase()
                                    val mime = item.mimeType ?: "video/x-matroska"
                                    localSyncBridge?.dispatchUiAction(
                                        dev.spatialfin.localsync.service.LocalSyncUiAction.StartHost(
                                            underlay = dev.spatialfin.localsync.protocol.LocalSyncUnderlay.LAN,
                                            mediaUriString = uriStr,
                                            title = item.name,
                                            durationMs = player.duration.takeIf { it > 0L } ?: item.runtimeMs,
                                            mimeType = mime,
                                            fileExtension = ext,
                                            encryptedAtRest = uriStr.contains(".enc", ignoreCase = true),
                                            startPositionMs = player.currentPosition.coerceAtLeast(0L),
                                            formFactor = dev.spatialfin.localsync.protocol.LocalSyncFormFactor.XR,
                                        ),
                                    )
                                },
                                onJoinLocalLanHost = { ip, port ->
                                    localSyncBridge?.dispatchUiAction(
                                        dev.spatialfin.localsync.service.LocalSyncUiAction.JoinLanHost(
                                            hostIp = ip,
                                            httpPort = port,
                                            formFactor = dev.spatialfin.localsync.protocol.LocalSyncFormFactor.XR,
                                        ),
                                    )
                                },
                                onApproveLocalPeer = { pairId ->
                                    localSyncBridge?.dispatchUiAction(
                                        dev.spatialfin.localsync.service.LocalSyncUiAction.ApprovePeer(pairId),
                                    )
                                },
                                onRejectLocalPeer = { pairId ->
                                    localSyncBridge?.dispatchUiAction(
                                        dev.spatialfin.localsync.service.LocalSyncUiAction.RejectPeer(pairId),
                                    )
                                },
                                onRotateLocalQr = {
                                    localSyncBridge?.dispatchUiAction(
                                        dev.spatialfin.localsync.service.LocalSyncUiAction.RotateQr,
                                    )
                                },
                                onKeepWaitingLocal = {
                                    localSyncBridge?.dispatchUiAction(
                                        dev.spatialfin.localsync.service.LocalSyncUiAction.KeepWaiting,
                                    )
                                },
                                onContinueSoloLocal = {
                                    localSyncBridge?.dispatchUiAction(
                                        dev.spatialfin.localsync.service.LocalSyncUiAction.ContinueSolo,
                                    )
                                },
                                onAdjustLocalBtNudge = { delta ->
                                    localSyncBridge?.dispatchUiAction(
                                        dev.spatialfin.localsync.service.LocalSyncUiAction.SetBtNudge(
                                            localSyncUiState.btNudgeMs + delta,
                                        ),
                                    )
                                },
                                onResetLocalBtNudge = {
                                    localSyncBridge?.dispatchUiAction(
                                        dev.spatialfin.localsync.service.LocalSyncUiAction.SetBtNudge(0L),
                                    )
                                },
                                onLeaveLocalSync = {
                                    localSyncBridge?.dispatchUiAction(
                                        dev.spatialfin.localsync.service.LocalSyncUiAction.Leave,
                                    )
                                    activeDialog = null
                                },
                            )
                        }
                    }
                    if (activeDialog == "voice_search") {
                        SpatialDialog(onDismissRequest = { activeDialog = null }) {
                            VoiceSearchDialogContent(
                                query = voiceSearchQuery,
                                loading = voiceSearchLoading,
                                error = voiceSearchError,
                                results = voiceSearchResults,
                                currentItemTitle = uiState.currentItemTitle,
                                onWatchTrailer = { item ->
                                    itemTrailerUrl(item)?.let { trailerUrl ->
                                        val safeTrailer = runCatching {
                                            dev.jdtech.jellyfin.network.SafeUrlPolicy.validateInitialUrl(
                                                rawUrl = trailerUrl,
                                                policy = dev.jdtech.jellyfin.network.UrlTargetPolicy.PUBLIC_OR_LAN,
                                            ).toString()
                                        }.getOrNull()
                                        if (safeTrailer == null) {
                                            voice.voiceFeedback = "Blocked unsafe trailer URL for ${item.name}"
                                        } else {
                                            runCatching {
                                                context.startActivity(
                                                    Intent(Intent.ACTION_VIEW, Uri.parse(safeTrailer)).apply {
                                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                    },
                                                )
                                            }.onSuccess {
                                                voice.voiceFeedback = "Opening trailer for ${item.name}"
                                            }.onFailure {
                                                voice.voiceFeedback = "Couldn't open trailer for ${item.name}"
                                            }
                                        }
                                    } ?: run {
                                        voice.voiceFeedback = "No trailer found for ${item.name}"
                                    }
                                },
                                onMoreLikeThis = { item ->
                                    if (!canUseServerFeatures) {
                                        voice.voiceFeedback = "Recommendations unavailable in offline mode"
                                    } else coroutineScope.launch {
                                        voiceSearchLoading = true
                                        voiceSearchError = null
                                        voiceSearchQuery = "More like ${item.name}"
                                        val chatEngine = requireChatEngine()
                                        val response =
                                            chatEngine.query(
                                                question = "more like this",
                                                playerState = currentRecommendationSnapshot(),
                                                storySoFarContext = uiState.storySoFarContext,
                                                recentSubtitleLines = subtitleContext.assistantLines,
                                                currentPositionMs = player.currentPosition,
                                                assistantPreferences =
                                                    AssistantPreferences(
                                                        verbosity = assistantVerbosity,
                                                        spoilerPolicy = assistantSpoilerPolicy,
                                                        spokenRepliesEnabled = assistantSpokenReplies,
                                                    ),
                                                onSearchQuery = onSearchQuery,
                                                conversationHistory = voice.conversationHistory,
                                                onGetSuggestions = {
                                                    if (canUseServerFeatures) viewModel.repository.getSuggestions() else emptyList()
                                                },
                                                recommendationContext = RecommendationContext(item.name, listOf(item)),
                                                subtitleCacheFallback = subtitleContext.cacheFallback,
                                            )
                                        voiceSearchLoading = false
                                        response.recommendedItems
                                            .takeIf { it.isNotEmpty() }
                                            ?.let {
                                                voice.recommendationContext = RecommendationContext(item.name, it)
                                                voiceSearchResults = it
                                            }
                                            ?: run {
                                                voiceSearchError = "No similar titles found"
                                            }
                                        voice.voiceFeedback = response.text
                                    }
                                },
                                onToggleFavorite = { item ->
                                    if (!canUseServerFeatures) {
                                        voice.voiceFeedback = "Favorites unavailable in offline mode"
                                    } else coroutineScope.launch {
                                        runCatching {
                                            if (item.favorite) {
                                                viewModel.repository.unmarkAsFavorite(item.id)
                                            } else {
                                                viewModel.repository.markAsFavorite(item.id)
                                            }
                                        }.onSuccess {
                                            val updated = item.withFavorite(!item.favorite)
                                            updateVoiceSearchItem(updated)
                                            voice.recommendationContext =
                                                voice.recommendationContext?.let { context ->
                                                    if (context.items.any { it.id == updated.id }) {
                                                        context.copy(
                                                            items = context.items.map { existing ->
                                                                if (existing.id == updated.id) updated else existing
                                                            },
                                                        )
                                                    } else {
                                                        context
                                                    }
                                                }
                                            voice.voiceFeedback =
                                                if (updated.favorite) {
                                                    "Saved ${updated.name}"
                                                } else {
                                                    "Removed ${updated.name} from favorites"
                                                }
                                        }.onFailure {
                                            voice.voiceFeedback = "Couldn't update favorite for ${item.name}"
                                        }
                                    }
                                },
                                onPlayResult = {
                                    sessionController.clearPendingSelection()
                                    onLaunchSearchResult(it)
                                    activeDialog = null
                                },
                                onDismiss = { activeDialog = null },
                            )
                        }
                    }

                    // Playback failure surface (e.g. an 8K stream a 4K decoder
                    // can't handle): without it the cinema panel would stay black
                    // with no explanation. Dismissing exits the player.
                    uiState.playbackError?.let { error ->
                        SpatialDialog(
                            onDismissRequest = {
                                viewModel.dismissPlaybackError()
                                requestExit("playback-error")
                            },
                        ) {
                            Column(
                                modifier = Modifier.padding(32.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(
                                    text = stringResource(LocalR.string.player_error_title),
                                    style = MaterialTheme.typography.headlineSmall,
                                )
                                Spacer(Modifier.height(12.dp))
                                Text(
                                    text = error.message,
                                    style = MaterialTheme.typography.bodyLarge,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                )
                                Spacer(Modifier.height(24.dp))
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    if (error.canTranscodeOffline) {
                                        Button(
                                            onClick = {
                                                viewModel.transcodeCurrentItemForOffline()
                                            },
                                        ) {
                                            Text("Transcode for Offline")
                                        }
                                    }
                                    Button(
                                        onClick = {
                                            viewModel.dismissPlaybackError()
                                            requestExit("playback-error")
                                        },
                                    ) {
                                        Text(stringResource(CoreR.string.close))
                                    }
                                }
                            }
                        }
                    }

                    (transcodeState as? OnDeviceTranscodeState.InProgress)?.let { inProgress ->
                        SpatialDialog(
                            onDismissRequest = { viewModel.cancelOnDeviceTranscode() },
                        ) {
                            Column(
                                modifier = Modifier.padding(32.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(
                                    text = "Transcoding for Offline Playback",
                                    style = MaterialTheme.typography.headlineSmall,
                                )
                                Spacer(Modifier.height(12.dp))
                                Text(
                                    text = inProgress.title.orEmpty(),
                                    style = MaterialTheme.typography.bodyLarge,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                )
                                Spacer(Modifier.height(16.dp))
                                LinearProgressIndicator(
                                    progress = { inProgress.progressPercent / 100f },
                                    modifier = Modifier.fillMaxWidth().height(8.dp),
                                )
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = "${inProgress.progressPercent}%",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(Modifier.height(24.dp))
                                Button(
                                    onClick = { viewModel.cancelOnDeviceTranscode() },
                                ) {
                                    Text(stringResource(CoreR.string.cancel))
                                }
                            }
                        }
                    }
                }

                if (!voiceSearchOpen) {
                    uiState.currentSegment?.let { segment ->
                        SpatialPanel(
                            modifier = SubspaceModifier
                                .width(480.dp)
                                .height(160.dp)
                                .offset(x = 1150.dp, y = controlsPanelY.dp, z = controlsZDp.dp),
                        ) {
                            Surface(
                                onClick = { viewModel.skipSegment(segment); resetAutoHide() },
                                shape = RoundedCornerShape(32.dp),
                                color = MaterialTheme.colorScheme.primaryContainer,
                                tonalElevation = 8.dp,
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(24.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.Center,
                                ) {
                                    Icon(
                                        painter = painterResource(CoreR.drawable.ic_skip_forward),
                                        contentDescription = null,
                                        modifier = Modifier.size(64.dp),
                                    )
                                    Spacer(Modifier.width(20.dp))
                                    Text(
                                        text = stringResource(uiState.currentSkipButtonStringRes),
                                        style = MaterialTheme.typography.headlineMedium,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                            }
                        }
                    }
                }

                if (!voiceSearchOpen && showNextEpisodePanel) {
                    SpatialPanel(
                        modifier = SubspaceModifier
                            .width(900.dp)
                            .height(560.dp)
                            .offset(x = (-1350).dp, y = controlsPanelY.dp, z = controlsZDp.dp),
                    ) {
                        NextEpisodePanelContent(
                            nextEpisode = uiState.nextEpisode!!,
                            onPlayNext = {
                                viewModel.skipToNextItem()
                                nextEpisodePanelDismissed = true
                            },
                            onDismiss = { nextEpisodePanelDismissed = true },
                        )
                    }
                }

                val castCardModel = voice.activeCastCard
                if (!voiceSearchOpen && castCardModel != null) {
                    SpatialPanel(
                        modifier = SubspaceModifier
                            .width(560.dp)
                            .height(480.dp)
                            .offset(x = 1220.dp, y = (controlsPanelY + 380f).dp, z = controlsZDp.dp),
                    ) {
                        SpatialCastCardOverlay(
                            model = castCardModel,
                            onSelectPersonIndex = { idx ->
                                voice.activeCastCard = castCardModel.copy(
                                    selectedPersonIndex = idx,
                                    isLoadingRelated = true,
                                )
                            },
                            onPlayItem = { item ->
                                voice.activeCastCard = null
                                if (canUseServerFeatures) {
                                    onLaunchSearchResult(item)
                                }
                            },
                            onDismiss = { voice.activeCastCard = null },
                        )
                    }
                }
            }
        }
    }
}

// StageControlsOrbiter / TrackOptionsOrbiter / SessionOrbiter / SyncPlayDialogContent → PlayerSecondaryControls.kt

// startVoiceCapture / dispatchVoiceParseResult / shouldSpeakVoiceFeedback → PlayerVoiceCapture.kt

// currentChapterName, trackNames, selectedTrackName, selectedTrackLanguage,
//   groupIsSelected → PlayerTrackUtils.kt

// VoiceSearchDialogContent → PlayerSearchDialogs.kt

// searchResultTypeLabel / SearchResultPoster / itemPosterUri / itemTrailerUrl / withFavorite / canPlayFromVoiceSearch → PlayerSearchViews.kt

// ControlPanelUI → PlayerControlPanel.kt

// ChaptersDialogContent / TrackSelectionDialogContent / SpeedDialogContent / QualityDialogContent → PlayerDialogs.kt

// PersonPhoto / SectionHeader / CrewRow / ActorCard / CastCrewDialogContent → PlayerCastViews.kt

// NextEpisodePanelContent → PlayerNextEpisodePanel.kt

// ProgressSection → PlayerProgressSection.kt

// ── Helpers ───────────────────────────────────────────────────────────────────────

// mapStereoMode, formatTime → PlayerTrackUtils.kt
// extractVideoDepth, viewerFacingRotation, computeViewerCenteredPanelPose,
//   computeImmersiveViewerPoses, computeDragPose, projectOverlayPoseTowardViewer,
//   syncViewerProjectedOverlayRoots, isPanelOutsideComfortableFov,
//   SpatialPlayerRecoveryEffect, safeGetEntityPose → PlayerGeometry.kt
// loadSavedPlayerRootPose, loadSavedPlayerRootScale, savePlayerRootPose,
//   savePlayerRootScale, isRestorableVideoPose, posesApproximatelyEqual → PlayerPoseStorage.kt
