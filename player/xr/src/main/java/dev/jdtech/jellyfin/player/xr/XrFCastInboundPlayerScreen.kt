package dev.jdtech.jellyfin.player.xr

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.runtime.mutableIntStateOf
import androidx.media3.common.Tracks
import androidx.xr.compose.spatial.Subspace
import androidx.xr.compose.spatial.Orbiter
import androidx.xr.compose.spatial.OrbiterPosition
import androidx.xr.compose.unit.DpVolumeOffset
import androidx.xr.compose.spatial.OrbiterDefaults
import androidx.xr.compose.subspace.SceneCoreEntity
import androidx.xr.compose.subspace.SpatialPanel
import androidx.xr.compose.subspace.layout.SubspaceModifier
import androidx.xr.compose.subspace.layout.height
import androidx.xr.compose.subspace.layout.offset
import androidx.xr.compose.subspace.layout.width
import androidx.xr.compose.subspace.layout.resizable
import androidx.xr.runtime.Session
import androidx.xr.runtime.math.FloatSize2d
import androidx.xr.runtime.math.FloatSize3d
import androidx.xr.runtime.math.Pose
import androidx.xr.runtime.math.Quaternion
import androidx.xr.runtime.math.Vector3
import androidx.xr.scenecore.Entity
import androidx.xr.scenecore.EntityMoveListener
import androidx.xr.scenecore.MovableComponent
import androidx.xr.scenecore.SpatialEnvironment
import androidx.xr.scenecore.SurfaceEntity
import androidx.xr.scenecore.scene
import coil3.compose.AsyncImage
import dev.jdtech.jellyfin.fcast.receiver.ExternalStreamRequest
import dev.jdtech.jellyfin.player.core.subtitles.LibassRenderer
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.player.local.presentation.PlayerViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import timber.log.Timber

// Use the same base dimensions as the native player.
private const val DEFAULT_VIDEO_WIDTH_METERS = 8.0f
private const val DEFAULT_VIDEO_HEIGHT_METERS = 4.5f
private const val VIDEO_MOVE_AFFORDANCE_MARGIN_METERS = 0.40f
private const val VIDEO_MOVE_AFFORDANCE_DEPTH_METERS = 0.01f

private fun inboundVideoMoveAffordanceBounds(videoWidth: Float, videoHeight: Float): FloatSize3d =
    FloatSize3d(
        width = (videoWidth + VIDEO_MOVE_AFFORDANCE_MARGIN_METERS * 2f).coerceAtLeast(1f),
        height = (videoHeight + VIDEO_MOVE_AFFORDANCE_MARGIN_METERS * 2f).coerceAtLeast(1f),
        depth = VIDEO_MOVE_AFFORDANCE_DEPTH_METERS,
    )

/**
 * External-cast theater UI. It intentionally exposes no library, recommendation, SyncPlay,
 * favorites, or progress-writing controls.
 */
// SceneCore SurfaceEntity.create(..., MediaBlendingMode.OPAQUE, ...) is LIBRARY_GROUP-annotated in alpha XR SDK.
@android.annotation.SuppressLint("RestrictedApi")
@OptIn(UnstableApi::class)
@Composable
internal fun XrFCastInboundPlayerScreen(
    session: Session,
    player: ExoPlayer,
    requestState: StateFlow<ExternalStreamRequest?>,
    libassRenderer: LibassRenderer?,
    preferences: AppPreferences,
    onSurfaceAttached: () -> Unit,
    onExit: () -> Unit,
    spatialAudioController: XrSpatialAudioController? = null,
    syncController: dev.jdtech.jellyfin.player.core.sync.AudioSubtitleSyncController? = null,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val request by requestState.collectAsState()
    var videoEntity by remember { mutableStateOf<SurfaceEntity?>(null) }
    val subtitleSurfaceController = remember { XrSubtitleSurfaceController() }
    val useSurfaceBackend = !XrSubtitleDebugOverrides.forceSpatialPanelFallback &&
        !subtitleSurfaceController.fallbackActive &&
        subtitleSurfaceController.activeSurface != null
    val libassUsagePref = remember(preferences) {
        preferences.getValue(preferences.libassSubtitleUsage)
    }
    val xrSubtitleSize = remember(preferences) {
        preferences.getValue(preferences.xrSubtitleSize)
    }
    val captionStyle = remember(preferences) {
        val textColor = preferences.getValue(preferences.subtitleTextColor)
        val bgColor = preferences.getValue(preferences.subtitleBackgroundColor)
        androidx.media3.ui.CaptionStyleCompat(
            textColor,
            bgColor,
            android.graphics.Color.TRANSPARENT,
            androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_OUTLINE,
            android.graphics.Color.BLACK,
            null,
        )
    }
    var activeVideoColorInfo by remember {
        mutableStateOf(XrSurfaceColorMetadata.extractActiveVideoColorInfo(player.currentTracks))
    }
    var savedPassthroughOpacity by remember {
        mutableFloatStateOf(
            XrPassthroughController.clampOpacity(
                preferences.getValue(preferences.xrPlayerPassthroughOpacity),
            ),
        )
    }
    var passthroughOverrideOpacity by remember { mutableStateOf<Float?>(null) }
    val effectivePassthroughOpacity = XrPassthroughController.clampOpacity(
        passthroughOverrideOpacity ?: savedPassthroughOpacity,
    )
    val passthroughEnabled = XrPassthroughController.isPassthroughActive(effectivePassthroughOpacity)
    var curvedScreenEnabled by remember {
        mutableStateOf(preferences.getValue(preferences.xrPlayerCurvedScreen))
    }
    var syncDialogVisible by remember { mutableStateOf(false) }
    val subtitleOffsetMs = if (syncController != null) {
        val state by syncController.subtitleOffsetMs.collectAsState()
        state
    } else {
        0L
    }
    val audioOffsetMs = if (syncController != null) {
        val state by syncController.audioOffsetMs.collectAsState()
        state
    } else {
        0L
    }
    val libass = rememberLibassRenderer(
        player = player,
        currentStereoMode = "mono",
        libassUsagePref = libassUsagePref,
        libassRenderer = libassRenderer,
        subtitleOffsetMs = subtitleOffsetMs,
        visualSubtitlesEnabled = true,
        surfaceOutputActive = useSurfaceBackend,
        reportToMcp = false,
    )
    fun updatePassthroughOpacity(opacity: Float) {
        val clamped = XrPassthroughController.clampOpacity(opacity)
        passthroughOverrideOpacity = clamped
        savedPassthroughOpacity = clamped
        preferences.setValue(preferences.xrPlayerPassthroughOpacity, clamped)
    }
    fun updateCurvedScreen(enabled: Boolean) {
        curvedScreenEnabled = enabled
        preferences.setValue(preferences.xrPlayerCurvedScreen, enabled)
    }
    var spatialAudioAvailable by remember {
        mutableStateOf(
            runCatching {
                session.scene.spatialCapabilities.contains(androidx.xr.scenecore.SpatialCapability.SPATIAL_AUDIO)
            }.getOrDefault(false),
        )
    }
    DisposableEffect(session) {
        val listener = java.util.function.Consumer<Set<androidx.xr.scenecore.SpatialCapability>> { caps ->
            spatialAudioAvailable = caps.contains(androidx.xr.scenecore.SpatialCapability.SPATIAL_AUDIO)
        }
        runCatching { session.scene.addSpatialCapabilitiesChangedListener(listener) }
        onDispose { runCatching { session.scene.removeSpatialCapabilitiesChangedListener(listener) } }
    }
    // Which track type's picker overlay is open (TEXT / AUDIO / VIDEO), or null. Replaces the
    // Media3 TrackSelectionDialogBuilder AlertDialog, which never rendered in the XR spatial
    // scene (so the CC / audio buttons appeared dead).
    var trackPickerType by remember { mutableStateOf<Int?>(null) }
    // Bumped on every onTracksChanged so the open picker recomposes against the live track list.
    var tracksRevision by remember { mutableIntStateOf(0) }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) {
                tracksRevision++
                activeVideoColorInfo = XrSurfaceColorMetadata.extractActiveVideoColorInfo(tracks)
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }
    var uiRoot by remember { mutableStateOf<Entity?>(null) }
    var subtitleRoot by remember { mutableStateOf<Entity?>(null) }
    var movableComponent by remember { mutableStateOf<MovableComponent?>(null) }
    var lastPose by remember { mutableStateOf(centeredInboundPose(preferences)) }
    var videoSize by remember { mutableStateOf(VideoSize.UNKNOWN) }
    // Match native player: use DEFAULT_VIDEO_PANEL_SCALE as baseline, then apply user pref
    var panelScale by remember {
        mutableFloatStateOf(
            preferences.getValue(preferences.xrPlayerPanelScale)
                .takeIf { it in 0.2f..5f }
                ?: DEFAULT_VIDEO_PANEL_SCALE
        )
    }
    var videoDepth by remember { mutableFloatStateOf(extractVideoDepth(lastPose, VIDEO_DEPTH_METERS)) }
    var videoWidth by remember { mutableFloatStateOf(DEFAULT_VIDEO_WIDTH_METERS) }
    var videoHeight by remember { mutableFloatStateOf(DEFAULT_VIDEO_HEIGHT_METERS) }
    val autoCropBlackBarsEnabled = remember(preferences) {
        preferences.getValue(preferences.xrPlayerAutoCropBlackBars)
    }
    var detectedMatteCrop by remember { mutableStateOf(NormalizedCropRect.NONE) }
    var customMeshCropRejected by remember { mutableStateOf(false) }
    var activeSubtitleCrop by remember { mutableStateOf(NormalizedCropRect.NONE) }
    var firstFrameRendered by remember { mutableStateOf(false) }
    var inboundMediaUri by remember { mutableStateOf(player.currentMediaItem?.localConfiguration?.uri) }
    var playing by remember { mutableStateOf(player.isPlaying) }
    var positionMs by remember { mutableLongStateOf(player.currentPosition) }
    var durationMs by remember { mutableLongStateOf(player.duration.coerceAtLeast(0L)) }
    var volume by remember { mutableFloatStateOf(player.volume) }
    var speed by remember { mutableFloatStateOf(player.playbackParameters.speed) }

    var controlsVisible by remember { mutableStateOf(true) }
    var hideTimestamp by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var controlsInputActive by remember { mutableStateOf(false) }
    var moveInProgress by remember { mutableStateOf(false) }
    val lastAnchorHeadPos = remember { mutableStateOf<Vector3?>(null) }
    var preMoveSnapshotPose by remember { mutableStateOf<Pose?>(null) }
    var preMoveSnapshotHeadPos by remember { mutableStateOf<Vector3?>(null) }

    val environment = session.scene.spatialEnvironment

    LaunchedEffect(session) {
        ensureHeadTrackingConfigured(session)
    }

    fun recenterScreenToViewer(
        manualPitch: Boolean,
        resetScaleAndDepth: Boolean = false,
        overrideHeadPose: Pose? = null,
    ) {
        if (resetScaleAndDepth) {
            panelScale = DEFAULT_VIDEO_PANEL_SCALE
            videoDepth = VIDEO_DEPTH_METERS
        }
        val headPose = overrideHeadPose ?: computeHeadCenteredPose(session)
        lastAnchorHeadPos.value = headPose?.translation
        val targetPose = computeViewerCenteredPanelPose(headPose, videoDepth, manualPitch)
        val overlayPose = projectOverlayPoseTowardViewer(targetPose, lastAnchorHeadPos.value, UI_DEPTH_METERS)
        VideoStageRig.applyPoseAndScale(
            videoEntity = videoEntity,
            videoRoot = null,
            subtitleController = subtitleSurfaceController,
            videoPose = targetPose,
            videoScale = panelScale,
            isCurved = curvedScreenEnabled,
        )
        runCatching {
            uiRoot?.let {
                it.setPose(overlayPose)
                it.setScale(panelScale)
            }
            if (!useSurfaceBackend) {
                subtitleRoot?.let {
                    it.setPose(overlayPose)
                    it.setScale(panelScale)
                }
            }
        }
        lastPose = targetPose
        saveInboundPose(preferences, targetPose)
        preferences.setValue(preferences.xrPlayerPanelScale, panelScale)
        preferences.setValue(preferences.xrPlayerPanelDepth, videoDepth)
    }

    LaunchedEffect(playing, effectivePassthroughOpacity, passthroughEnabled) {
        if (!playing || passthroughEnabled) {
            try { environment.preferredSpatialEnvironment = null } catch (_: Exception) {}
            val targetOpacity = if (!playing) {
                effectivePassthroughOpacity.coerceAtLeast(0.35f)
            } else {
                effectivePassthroughOpacity
            }
            XrPassthroughController.applyOpacity(session, targetOpacity)
        } else {
            try {
                environment.preferredSpatialEnvironment =
                    SpatialEnvironment.SpatialEnvironmentPreference(imageBasedLightingAsset = null, geometry = null)
            } catch (_: Exception) {}
            XrPassthroughController.applyOpacity(session, 0f)
        }
    }

    SpatialPlayerRecoveryEffect(
        session = session,
        lifecycleOwner = lifecycleOwner,
        enabled = videoEntity != null && uiRoot != null && subtitleRoot != null,
        moveInProgress = moveInProgress,
        onCancelMove = {
            val rollbackPose = preMoveSnapshotPose ?: lastPose
            val rollbackHeadPos = preMoveSnapshotHeadPos ?: lastAnchorHeadPos.value
            lastAnchorHeadPos.value = rollbackHeadPos
            VideoStageRig.applyPoseAndScale(
                videoEntity = videoEntity,
                videoRoot = null,
                subtitleController = subtitleSurfaceController,
                videoPose = rollbackPose,
                videoScale = panelScale,
                isCurved = curvedScreenEnabled,
            )
            runCatching {
                val controlsRoot = uiRoot
                val subRoot = subtitleRoot
                if (controlsRoot != null && subRoot != null) {
                    syncViewerProjectedOverlayRoots(
                        videoPose = rollbackPose,
                        videoScale = panelScale,
                        headPos = rollbackHeadPos,
                        uiRoot = controlsRoot,
                        subtitleRoot = subRoot,
                        uiDepthMeters = UI_DEPTH_METERS,
                    )
                }
            }
            lastPose = rollbackPose
            preMoveSnapshotPose = null
            preMoveSnapshotHeadPos = null
            moveInProgress = false
        },
        onStabilizationTick = { headPose ->
            if (isPanelOutsideComfortableFov(headPose, lastPose)) {
                recenterScreenToViewer(
                    manualPitch = false,
                    resetScaleAndDepth = false,
                    overrideHeadPose = headPose,
                )
            }
        },
    )

    LaunchedEffect(controlsVisible, hideTimestamp, playing, controlsInputActive) {
        if (controlsVisible && playing && !controlsInputActive) {
            val wait = (hideTimestamp + 5000L) - System.currentTimeMillis()
            if (wait > 0) delay(wait)
            controlsVisible = false
        }
    }

    fun resetAutoHide() {
        hideTimestamp = System.currentTimeMillis()
        controlsVisible = true
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) { playing = isPlaying }
            override fun onPlaybackStateChanged(playbackState: Int) {
                durationMs = player.duration.coerceAtLeast(0L)
            }
            override fun onVideoSizeChanged(size: VideoSize) { videoSize = size }
            override fun onRenderedFirstFrame() {
                inboundMediaUri = player.currentMediaItem?.localConfiguration?.uri
                firstFrameRendered = true
            }
            override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
                firstFrameRendered = false
                inboundMediaUri = mediaItem?.localConfiguration?.uri
                detectedMatteCrop = NormalizedCropRect.NONE
            }
            override fun onVolumeChanged(value: Float) { volume = value }
            override fun onPlaybackParametersChanged(params: androidx.media3.common.PlaybackParameters) {
                speed = params.speed
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }
    LaunchedEffect(player) {
        while (true) {
            positionMs = player.currentPosition
            durationMs = player.duration.coerceAtLeast(0L)
            delay(250L)
        }
    }

    // Create 3 root entities like the native player: video root, UI root, subtitle root.
    // Video lives at VIDEO_DEPTH_METERS, UI and subtitles at UI_DEPTH_METERS (projected).
    DisposableEffect(session) {
        val initialHeadPose = computeHeadCenteredPose(session)
        lastAnchorHeadPos.value = initialHeadPose?.translation
        val pose = if (initialHeadPose != null && isPanelOutsideComfortableFov(initialHeadPose, lastPose)) {
            computeViewerCenteredPanelPose(initialHeadPose, videoDepth, manualPitch = false)
        } else {
            lastPose
        }
        lastPose = pose
        val projectedOverlayPose = projectOverlayPoseTowardViewer(pose, initialHeadPose?.translation, UI_DEPTH_METERS)
        val activitySpace = session.scene.activitySpace

        val controlsRoot = Entity.create(
            session,
            "FCastInboundUiRoot",
            projectedOverlayPose,
            activitySpace,
        ).apply { setScale(panelScale) }

        val subtitleRootEntity = Entity.create(
            session,
            "FCastInboundSubtitleRoot",
            projectedOverlayPose,
            activitySpace,
        ).apply { setScale(panelScale) }

        val desiredShape = mapProjectionShape(
            projection = "flat",
            radiusMeters = 25f,
            quad = FloatSize2d(DEFAULT_VIDEO_WIDTH_METERS, DEFAULT_VIDEO_HEIGHT_METERS),
            curvedScreenEnabled = curvedScreenEnabled,
        )
        val surface = runCatching {
            SurfaceEntity.create(
                session,
                pose,
                desiredShape,
                SurfaceEntity.StereoMode.MONO,
                SurfaceEntity.MediaBlendingMode.OPAQUE,
                SurfaceEntity.SuperSampling.PENTAGON,
                SurfaceEntity.SurfaceProtection.NONE,
                activitySpace,
            )
        }.getOrElse {
            Timber.tag("XrFCastInbound").w(it, "SurfaceEntity.create with desired shape failed; falling back to Quad")
            SurfaceEntity.create(
                session,
                pose,
                SurfaceEntity.Shape.Quad(FloatSize2d(DEFAULT_VIDEO_WIDTH_METERS, DEFAULT_VIDEO_HEIGHT_METERS)),
                SurfaceEntity.StereoMode.MONO,
                SurfaceEntity.MediaBlendingMode.OPAQUE,
                SurfaceEntity.SuperSampling.PENTAGON,
                SurfaceEntity.SurfaceProtection.NONE,
                activitySpace,
            )
        }.apply { setScale(panelScale) }

        // Use createCustomMovable like the native player (NOT createSystemMovable).
        // scaleWithDistance = false — never let a move gesture change apparent size.
        var grabDepth = videoDepth // depth locked at the moment the user starts a grab
        val movable = MovableComponent.createCustomMovable(
            session,
            false, // scaleWithDistance = false, matching native player
            ContextCompat.getMainExecutor(context),
            object : EntityMoveListener {
                override fun onMoveStart(
                    entity: Entity,
                    initialInputRay: androidx.xr.runtime.math.Ray,
                    initialPose: Pose,
                    initialScale: Float,
                    initialParent: Entity,
                ) {
                    preMoveSnapshotPose = lastPose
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
                        videoRoot = null,
                        subtitleController = subtitleSurfaceController,
                        videoPose = startPose,
                        videoScale = panelScale,
                        isCurved = curvedScreenEnabled,
                    )
                    androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot {
                        lastPose = startPose
                        moveInProgress = true
                    }
                    syncViewerProjectedOverlayRoots(
                        videoPose = startPose,
                        videoScale = panelScale,
                        headPos = headPos,
                        uiRoot = controlsRoot,
                        subtitleRoot = subtitleRootEntity,
                        uiDepthMeters = UI_DEPTH_METERS,
                    )
                }

                override fun onMoveUpdate(
                    entity: Entity,
                    currentInputRay: androidx.xr.runtime.math.Ray,
                    currentPose: Pose,
                    currentScale: Float,
                ) {
                    if (!moveInProgress) return
                    val headPos = computeHeadCenteredPose(session)?.translation ?: lastAnchorHeadPos.value
                    lastAnchorHeadPos.value = headPos
                    val updated = computeDragPose(
                        rayOrigin = currentInputRay.origin,
                        rayDirection = currentInputRay.direction,
                        headPos = headPos,
                        grabDepthMeters = grabDepth,
                    )
                    VideoStageRig.applyPoseAndScale(
                        videoEntity = entity,
                        videoRoot = null,
                        subtitleController = subtitleSurfaceController,
                        videoPose = updated,
                        videoScale = panelScale,
                        isCurved = curvedScreenEnabled,
                    )
                    androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot {
                        lastPose = updated
                    }
                    syncViewerProjectedOverlayRoots(
                        videoPose = updated,
                        videoScale = panelScale,
                        headPos = headPos,
                        uiRoot = controlsRoot,
                        subtitleRoot = subtitleRootEntity,
                        uiDepthMeters = UI_DEPTH_METERS,
                    )
                }

                override fun onMoveEnd(
                    entity: Entity,
                    finalInputRay: androidx.xr.runtime.math.Ray,
                    finalPose: Pose,
                    finalScale: Float,
                    updatedParent: Entity?,
                ) {
                    if (!moveInProgress) {
                        preMoveSnapshotPose = null
                        preMoveSnapshotHeadPos = null
                        return
                    }
                    val headPos = computeHeadCenteredPose(session)?.translation ?: lastAnchorHeadPos.value
                    lastAnchorHeadPos.value = headPos
                    val finalTranslation = lastPose.translation
                    val savedPose = Pose(
                        finalTranslation,
                        viewerFacingRotation(finalTranslation, headPos ?: Vector3.Zero, allowPitch = true),
                    )
                    val effectiveDepth = extractVideoDepth(savedPose, videoDepth, headPos)
                    VideoStageRig.applyPoseAndScale(
                        videoEntity = entity,
                        videoRoot = null,
                        subtitleController = subtitleSurfaceController,
                        videoPose = savedPose,
                        videoScale = panelScale,
                        isCurved = curvedScreenEnabled,
                    )
                    androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot {
                        lastPose = savedPose
                        videoDepth = effectiveDepth
                        moveInProgress = false
                    }
                    preMoveSnapshotPose = null
                    preMoveSnapshotHeadPos = null
                    syncViewerProjectedOverlayRoots(
                        videoPose = savedPose,
                        videoScale = panelScale,
                        headPos = headPos,
                        uiRoot = controlsRoot,
                        subtitleRoot = subtitleRootEntity,
                        uiDepthMeters = UI_DEPTH_METERS,
                    )
                    saveInboundPose(preferences, savedPose)
                    preferences.setValue(preferences.xrPlayerPanelDepth, effectiveDepth)
                }
            },
        )
        surface.addComponent(movable)
        // Set movable size to match the native player's affordance bounds
        movable.size = inboundVideoMoveAffordanceBounds(DEFAULT_VIDEO_WIDTH_METERS, DEFAULT_VIDEO_HEIGHT_METERS)
        movableComponent = movable

        surface.setPose(pose)
        controlsRoot.setPose(projectedOverlayPose)
        subtitleRootEntity.setPose(projectedOverlayPose)
        player.setVideoSurface(surface.getSurface())
        uiRoot = controlsRoot
        subtitleRoot = subtitleRootEntity
        videoEntity = surface
        onSurfaceAttached()
        Timber.tag("XrFCastInbound").i("Created direct immersive inbound SurfaceEntity")

        onDispose {
            runCatching { player.clearVideoSurface() }
            runCatching { surface.parent = null }
            runCatching { controlsRoot.parent = null }
            runCatching { subtitleRootEntity.parent = null }
            videoEntity = null
            uiRoot = null
            subtitleRoot = null
            movableComponent = null
            Timber.tag("XrFCastInbound").i("Detached immersive inbound SurfaceEntity")
        }
    }

    LaunchedEffect(inboundMediaUri, firstFrameRendered, autoCropBlackBarsEnabled) {
        val activeUri = inboundMediaUri ?: player.currentMediaItem?.localConfiguration?.uri
        if (!autoCropBlackBarsEnabled || !firstFrameRendered || activeUri == null) {
            if (!autoCropBlackBarsEnabled) detectedMatteCrop = NormalizedCropRect.NONE
            return@LaunchedEffect
        }
        detectedMatteCrop = XrBlackBarDetector.detectForMedia(
            context = context,
            mediaUri = activeUri,
            durationMs = player.duration.coerceAtLeast(0L),
            stereoMode = "mono",
            isDrmProtected = false,
            dataSourceFactory = null,
            trickplayImages = emptyList(),
        )
    }

    // Update video shape on video size, matte crop, or curved toggle change (same PAR-aware logic as native player)
    val effectiveMatteCrop = if (customMeshCropRejected) NormalizedCropRect.NONE else detectedMatteCrop.sanitized()
    LaunchedEffect(videoSize, videoEntity, curvedScreenEnabled, effectiveMatteCrop) {
        val entity = videoEntity ?: return@LaunchedEffect
        val ratio = computeDisplayAspectRatio(
            videoWidthPx = videoSize.width,
            videoHeightPx = videoSize.height,
            pixelWidthHeightRatio = videoSize.pixelWidthHeightRatio,
            stereoMode = "mono",
        )
        val uncroppedQuad = computeVideoWorldSize(ratio, DEFAULT_VIDEO_WIDTH_METERS)
        val quad = computeCroppedVideoWorldSize(ratio, effectiveMatteCrop, DEFAULT_VIDEO_WIDTH_METERS)
        val applyResult = applySurfaceShapeWithFallback(
            entity = entity,
            projection = "flat",
            radiusMeters = 25f,
            quad = quad,
            curvedScreenEnabled = curvedScreenEnabled,
            uvCrop = effectiveMatteCrop,
            fallbackQuad = uncroppedQuad,
        )
        val appliedCrop = if (applyResult == ShapeApplyResult.DEGRADED_TO_FLAT && effectiveMatteCrop.isActive) {
            customMeshCropRejected = true
            NormalizedCropRect.NONE
        } else {
            effectiveMatteCrop
        }
        val finalQuad = if (appliedCrop.isActive) quad else uncroppedQuad
        videoWidth = finalQuad.width
        videoHeight = finalQuad.height
        activeSubtitleCrop = appliedCrop
        movableComponent?.size = inboundVideoMoveAffordanceBounds(videoWidth, videoHeight)
    }

    LaunchedEffect(session, videoEntity, uiRoot, spatialAudioAvailable) {
        spatialAudioController?.updateTarget(
            session = session,
            targetEntity = videoEntity,
            horizonEntity = uiRoot,
            immersiveProjection = false,
            splitAvMuted = false,
            spatialAudioCapable = spatialAudioAvailable,
        )
    }

    LaunchedEffect(videoEntity, activeVideoColorInfo) {
        XrSurfaceColorMetadata.applyToSurfaceEntity(videoEntity, activeVideoColorInfo)
    }

    // Persist panelScale only on change (debounced) and onDispose instead of every 100 ms tick.
    var lastPersistedPanelScale by remember { mutableFloatStateOf(panelScale) }
    LaunchedEffect(panelScale) {
        if (panelScale != lastPersistedPanelScale) {
            delay(250L)
            preferences.setValue(preferences.xrPlayerPanelScale, panelScale)
            lastPersistedPanelScale = panelScale
        }
    }
    DisposableEffect(preferences) {
        onDispose {
            if (panelScale != lastPersistedPanelScale) {
                preferences.setValue(preferences.xrPlayerPanelScale, panelScale)
                lastPersistedPanelScale = panelScale
            }
        }
    }

    // Sync scale across all entities and mirror pose continuously (skipping live drags).
    LaunchedEffect(panelScale, videoEntity, uiRoot, subtitleRoot, curvedScreenEnabled, useSurfaceBackend) {
        val surface = videoEntity ?: return@LaunchedEffect
        val controlsRoot = uiRoot ?: return@LaunchedEffect
        val subtitleRootEntity = subtitleRoot ?: return@LaunchedEffect

        while (true) {
            if (moveInProgress) {
                delay(100L)
                continue
            }
            val poseToMirror = lastPose
            VideoStageRig.applyPoseAndScale(
                videoEntity = surface,
                videoRoot = null,
                subtitleController = subtitleSurfaceController,
                videoPose = poseToMirror,
                videoScale = panelScale,
                isCurved = curvedScreenEnabled,
            )
            if (useSurfaceBackend) {
                val projectedPose = projectOverlayPoseTowardViewer(
                    poseToMirror,
                    lastAnchorHeadPos.value,
                    UI_DEPTH_METERS,
                )
                runCatching {
                    controlsRoot.setScale(panelScale)
                    controlsRoot.setPose(projectedPose)
                }
            } else {
                syncViewerProjectedOverlayRoots(
                    videoPose = poseToMirror,
                    videoScale = panelScale,
                    headPos = lastAnchorHeadPos.value,
                    uiRoot = controlsRoot,
                    subtitleRoot = subtitleRootEntity,
                    uiDepthMeters = UI_DEPTH_METERS,
                )
            }
            delay(100L)
        }
    }

    LaunchedEffect(
        videoEntity,
        movableComponent,
        controlsInputActive,
        moveInProgress,
    ) {
        val videoSurface = videoEntity ?: return@LaunchedEffect
        val movable = movableComponent ?: return@LaunchedEffect
        val hasMovable = runCatching {
            videoSurface.getComponentsOfType(MovableComponent::class.java).any { it === movable }
        }.getOrDefault(false)

        val allowMovement = !controlsInputActive || moveInProgress

        runCatching {
            if (!allowMovement && hasMovable) {
                videoSurface.removeComponent(movable)
                if (moveInProgress) {
                    val rollbackPose = preMoveSnapshotPose ?: lastPose
                    val rollbackHeadPos = preMoveSnapshotHeadPos ?: lastAnchorHeadPos.value
                    lastAnchorHeadPos.value = rollbackHeadPos
                    VideoStageRig.applyPoseAndScale(
                        videoEntity = videoSurface,
                        videoRoot = null,
                        subtitleController = subtitleSurfaceController,
                        videoPose = rollbackPose,
                        videoScale = panelScale,
                        isCurved = curvedScreenEnabled,
                    )
                    uiRoot?.let { controlsRoot ->
                        subtitleRoot?.let { subRoot ->
                            syncViewerProjectedOverlayRoots(
                                videoPose = rollbackPose,
                                videoScale = panelScale,
                                headPos = rollbackHeadPos,
                                uiRoot = controlsRoot,
                                subtitleRoot = subRoot,
                                uiDepthMeters = UI_DEPTH_METERS,
                            )
                        }
                    }
                    lastPose = rollbackPose
                    preMoveSnapshotPose = null
                    preMoveSnapshotHeadPos = null
                }
                moveInProgress = false
                Timber.i("XR FCast inbound screen movement suspended during control input")
            } else if (allowMovement && !hasMovable) {
                videoSurface.addComponent(movable)
                movable.size = inboundVideoMoveAffordanceBounds(videoWidth, videoHeight)
                Timber.i("XR FCast inbound screen movement enabled")
            }
        }.onFailure {
            Timber.w(it, "Unable to update XR FCast inbound screen movement lock state")
        }
    }

    // --- Layout calculations matching native player ---
    val uiScaleFactor = UI_DEPTH_METERS / videoDepth
    val controlsReferenceHeightDp = videoHeight * uiScaleFactor * 1000f
    val controlsPanelY = -(controlsReferenceHeightDp / 2f + 800f)
    val controlsZDp = 0f

    val density = androidx.compose.ui.platform.LocalDensity.current
    val virtualPixelsPerMeter = remember(session) {
        runCatching { session.scene.virtualPixelDensity.pixelsPerMeter }.getOrDefault(0f)
    }
    val fallbackSubtitleMetrics = remember(
        videoWidth,
        videoHeight,
        panelScale,
        videoDepth,
        virtualPixelsPerMeter,
        density.density,
    ) {
        computeFallbackPanelMetrics(
            videoWidthMeters = videoWidth,
            videoHeightMeters = videoHeight,
            videoScale = panelScale,
            videoDepthMeters = videoDepth,
            uiDepthMeters = UI_DEPTH_METERS,
            pixelsPerMeter = virtualPixelsPerMeter,
            density = density.density,
            immersiveProjection = false,
        )
    }

    XrSubtitleSurfaceHostEffects(
        session = session,
        controller = subtitleSurfaceController,
        libassRenderer = libassRenderer,
        libass = libass,
        videoSize = videoSize,
        currentStereoMode = "mono",
        videoWidth = videoWidth,
        videoHeight = videoHeight,
        videoPoseProvider = { lastPose },
        videoScaleProvider = { panelScale },
        activeParentProvider = { runCatching { session.scene.activitySpace }.getOrNull() },
        immersiveOverlayPoseProvider = { null },
        curvedScreenEnabled = curvedScreenEnabled,
        wallPinActive = false,
        curveRadiusMeters = CurvedSurfaceMeshBuilder.DEFAULT_CURVE_RADIUS_METERS,
        immersiveProjection = false,
        visualSubtitlesEnabled = true,
        xrSubtitleSize = xrSubtitleSize,
        captionStyle = captionStyle,
        crop = activeSubtitleCrop,
    )

    LaunchedEffect(libass.hasSubtitleContent, useSurfaceBackend, subtitleRoot) {
        subtitleRoot?.setEnabled(libass.hasSubtitleContent && !useSurfaceBackend)
    }

    MaterialTheme(colorScheme = darkColorScheme()) {
        Subspace {
            // --- Emergency fallback subtitle panel (composed ONLY when !useSurfaceBackend) ---
            val subRoot = subtitleRoot
            if (subRoot != null && !useSurfaceBackend) {
                SceneCoreEntity(factory = { subRoot }, modifier = SubspaceModifier) {
                    XrSubtitleFallbackPanel(
                        metrics = fallbackSubtitleMetrics,
                        libass = libass,
                        xrSubtitleSize = xrSubtitleSize,
                        captionStyle = captionStyle,
                    )
                }
            }

            // --- Controls panel (on its own root, matching native player) ---
            val root = uiRoot
            if (root != null) {
                SceneCoreEntity(factory = { root }, modifier = SubspaceModifier) {
                    // Control Panel — same 1800×800 dp dimensions as native player
                    SpatialPanel(
                        modifier = SubspaceModifier
                            .width(1800.dp)
                            .height(800.dp)
                            .offset(x = 0.dp, y = controlsPanelY.dp, z = controlsZDp.dp)
                            .resizable(),
                    ) {
                        if (controlsVisible || !playing) {
                            // Stage orbiter (top) — screen size for the incoming theater video.
                            Orbiter(
                                position = OrbiterPosition.TopCenter(
                                    offset = DpVolumeOffset(y = 40.dp, z = OrbiterDefaults.Elevation),
                                ),
                            ) {
                                StageControlsOrbiter(
                                    isLocked = false,
                                    sizeLabel = "${Math.round(panelScale / DEFAULT_VIDEO_PANEL_SCALE * 100f)}%",
                                    smallerEnabled = panelScale > 0.2f + 1e-3f,
                                    biggerEnabled = panelScale < 2.5f - 1e-3f,
                                    passthroughEnabled = passthroughEnabled,
                                    onSmaller = { panelScale = (panelScale - 0.08f).coerceAtLeast(0.2f); resetAutoHide() },
                                    onResetSize = {
                                        recenterScreenToViewer(manualPitch = true, resetScaleAndDepth = true)
                                        resetAutoHide()
                                    },
                                    onBigger = { panelScale = (panelScale + 0.08f).coerceAtMost(2.5f); resetAutoHide() },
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
                                    passthroughOpacity = effectivePassthroughOpacity,
                                    curvedScreenEnabled = curvedScreenEnabled,
                                    onCurvedScreenToggle = {
                                        updateCurvedScreen(!curvedScreenEnabled)
                                        resetAutoHide()
                                    },
                                )
                            }
                            // Track-options orbiter (left) — audio / subtitles / quality.
                            Orbiter(
                                position = OrbiterPosition.CenterStart(
                                    offset = DpVolumeOffset(x = 40.dp, z = OrbiterDefaults.Elevation),
                                ),
                            ) {
                                TrackOptionsOrbiter(
                                    onSubtitleClick = { trackPickerType = C.TRACK_TYPE_TEXT },
                                    onAudioClick = { trackPickerType = C.TRACK_TYPE_AUDIO },
                                    onQualityClick = { trackPickerType = C.TRACK_TYPE_VIDEO },
                                    onSyncClick = if (syncController != null) {
                                        {
                                            syncDialogVisible = true
                                            resetAutoHide()
                                        }
                                    } else {
                                        null
                                    },
                                    syncActive = subtitleOffsetMs != 0L || audioOffsetMs != 0L,
                                )
                            }
                        }

                        Box(modifier = Modifier.fillMaxSize()) {
                            AnimatedVisibility(
                                visible = controlsVisible || !playing,
                                enter = fadeIn(),
                                exit = fadeOut(),
                            ) {
                                val mockUiState = PlayerViewModel.UiState(
                                    currentItemTitle = request?.title ?: "Incoming FCast video",
                                    currentSegment = null,
                                    currentSkipButtonStringRes = 0,
                                    currentTrickplay = null,
                                    currentChapters = emptyList(),
                                    currentPeople = emptyList(),
                                    currentOverview = "",
                                    nextEpisode = null,
                                    fileLoaded = true,
                                )
                                ControlPanelUI(
                                    player = player,
                                    uiState = mockUiState,
                                    isPlaying = playing,
                                    currentPosition = positionMs,
                                    duration = durationMs,
                                    isLocked = false,
                                    spatialAudioAvailable = spatialAudioAvailable,
                                    onControlInputActiveChange = { controlsInputActive = it },
                                    onChaptersClick = { },
                                    onBackClick = onExit,
                                    resetAutoHide = { resetAutoHide() },
                                    showChaptersButton = false,
                                )
                            }

                            if (!controlsVisible && playing) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(Color.Transparent)
                                        .pointerInput(Unit) {
                                            awaitPointerEventScope {
                                                while (true) {
                                                    val event = awaitPointerEvent()
                                                    if (event.type == androidx.compose.ui.input.pointer.PointerEventType.Enter ||
                                                        event.type == androidx.compose.ui.input.pointer.PointerEventType.Move) {
                                                        resetAutoHide()
                                                    }
                                                }
                                            }
                                        }
                                )
                            }

                            trackPickerType?.let { type ->
                                InboundTrackPicker(
                                    player = player,
                                    trackType = type,
                                    revision = tracksRevision,
                                    onDismiss = { trackPickerType = null },
                                )
                            }

                            if (syncDialogVisible && syncController != null) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(Color.Black.copy(alpha = 0.55f))
                                        .pointerInput(Unit) { detectTapGestures(onTap = { syncDialogVisible = false }) },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Box(modifier = Modifier.pointerInput(Unit) { detectTapGestures(onTap = {}) }) {
                                        SyncOffsetDialogContent(
                                            subtitleOffsetMs = subtitleOffsetMs,
                                            audioOffsetMs = audioOffsetMs,
                                            onAdjustSubtitleOffsetMs = { delta ->
                                                syncController.adjustSubtitleOffsetMs(delta)
                                                resetAutoHide()
                                            },
                                            onResetSubtitleOffset = {
                                                syncController.setSubtitleOffsetMs(0L)
                                                resetAutoHide()
                                            },
                                            onAdjustAudioOffsetMs = { delta ->
                                                syncController.adjustAudioOffsetMs(delta)
                                                resetAutoHide()
                                            },
                                            onResetAudioOffset = {
                                                syncController.setAudioOffsetMs(0L)
                                                resetAutoHide()
                                            },
                                            onDismiss = { syncDialogVisible = false },
                                            showPassthroughControls = true,
                                            passthroughOpacity = effectivePassthroughOpacity,
                                            onPassthroughOpacityChange = { opacity ->
                                                updatePassthroughOpacity(opacity)
                                                resetAutoHide()
                                            },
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
}

/**
 * Spatial-native track selector for the FCast theater receiver. Replaces the Media3
 * [TrackSelectionDialogBuilder] AlertDialog, which never rendered in the XR scene. Lists the
 * current audio / subtitle / video tracks and applies the pick directly to the player's
 * [androidx.media3.common.TrackSelectionParameters]. Subtitles gain an explicit "Off" row.
 */
@Composable
private fun InboundTrackPicker(
    player: ExoPlayer,
    trackType: Int,
    revision: Int,
    onDismiss: () -> Unit,
) {
    // `revision` is read so the list recomposes when tracks change underneath the open picker.
    @Suppress("UNUSED_EXPRESSION") revision
    val groups = player.currentTracks.groups.filter {
        it.type == trackType && (trackType == C.TRACK_TYPE_TEXT || it.isSupported)
    }
    val title = when (trackType) {
        C.TRACK_TYPE_AUDIO -> "Audio"
        C.TRACK_TYPE_TEXT -> "Subtitles"
        else -> "Quality"
    }
    val anySelected = groups.any { it.isSelected }

    androidx.compose.foundation.layout.Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.55f))
            .pointerInput(Unit) { detectTapGestures(onTap = { onDismiss() }) },
        contentAlignment = androidx.compose.ui.Alignment.Center,
    ) {
        androidx.compose.material3.Surface(
            shape = androidx.compose.foundation.shape.RoundedCornerShape(24.dp),
            color = androidx.compose.material3.MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
            modifier = Modifier
                .fillMaxWidth(0.5f)
                .pointerInput(Unit) { detectTapGestures(onTap = { }) },
        ) {
            androidx.compose.foundation.layout.Column(
                modifier = Modifier.padding(vertical = 16.dp),
            ) {
                androidx.compose.material3.Text(
                    text = title,
                    style = androidx.compose.material3.MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                )
                androidx.compose.foundation.lazy.LazyColumn {
                    if (trackType == C.TRACK_TYPE_TEXT) {
                        item {
                            InboundTrackRow(label = "Off", selected = !anySelected) {
                                player.trackSelectionParameters = player.trackSelectionParameters
                                    .buildUpon()
                                    .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                                    .build()
                                onDismiss()
                            }
                        }
                    }
                    items(groups.size) { i ->
                        val group = groups[i]
                        val format = group.getTrackFormat(0)
                        val label = format.label ?: format.language ?: "Track ${i + 1}"
                        InboundTrackRow(label = label, selected = group.isSelected) {
                            player.trackSelectionParameters = player.trackSelectionParameters
                                .buildUpon()
                                .clearOverridesOfType(trackType)
                                .setOverrideForType(
                                    androidx.media3.common.TrackSelectionOverride(group.mediaTrackGroup, 0),
                                )
                                .setTrackTypeDisabled(trackType, false)
                                .apply { if (trackType == C.TRACK_TYPE_TEXT) setIgnoredTextSelectionFlags(0) }
                                .build()
                            onDismiss()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InboundTrackRow(label: String, selected: Boolean, onClick: () -> Unit) {
    androidx.compose.foundation.layout.Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 14.dp),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
    ) {
        androidx.compose.material3.Text(
            text = label,
            style = androidx.compose.material3.MaterialTheme.typography.bodyLarge,
            color = if (selected) {
                androidx.compose.material3.MaterialTheme.colorScheme.primary
            } else {
                androidx.compose.material3.MaterialTheme.colorScheme.onSurface
            },
            modifier = Modifier.weight(1f),
        )
        if (selected) {
            androidx.compose.material3.Icon(
                imageVector = androidx.compose.material.icons.Icons.Default.Check,
                contentDescription = "Selected",
                tint = androidx.compose.material3.MaterialTheme.colorScheme.primary,
            )
        }
    }
}

private fun centeredInboundPose(preferences: AppPreferences): Pose {
    val version = preferences.getValue(preferences.xrPlayerPanelPoseVersion)
    if (version == XR_PLAYER_POSE_VERSION_VIDEO_CENTER) {
        val px = preferences.getValue(preferences.xrPlayerPanelX)
        val py = preferences.getValue(preferences.xrPlayerPanelY)
        val pz = preferences.getValue(preferences.xrPlayerPanelZ)
        val rx = preferences.getValue(preferences.xrPlayerPanelRotX)
        val ry = preferences.getValue(preferences.xrPlayerPanelRotY)
        val rz = preferences.getValue(preferences.xrPlayerPanelRotZ)
        val rw = preferences.getValue(preferences.xrPlayerPanelRotW)
        
        // Sanity check to avoid restoring corrupted values
        if (!px.isNaN() && !py.isNaN() && !pz.isNaN() && !rx.isNaN() && !ry.isNaN() && !rz.isNaN() && !rw.isNaN()) {
             // Constrain depth like the native player
             val distance = kotlin.math.sqrt(px * px + py * py + pz * pz)
             if (distance in MIN_RESTORABLE_VIDEO_DEPTH_METERS..15.0f) {
                 return Pose(Vector3(px, py, pz), Quaternion(rx, ry, rz, rw))
             }
        }
    }
    
    return Pose(Vector3(0f, 0f, -VIDEO_DEPTH_METERS), Quaternion.Identity).also {
        saveInboundPose(preferences, it)
    }
}

private fun saveInboundPose(preferences: AppPreferences, pose: Pose) {
    val t = pose.translation
    val r = pose.rotation
    preferences.writeXrPlayerPrefsBatch(
        mapOf(
            preferences.xrPlayerPanelX to t.x,
            preferences.xrPlayerPanelY to t.y,
            preferences.xrPlayerPanelZ to t.z,
            preferences.xrPlayerPanelRotX to r.x,
            preferences.xrPlayerPanelRotY to r.y,
            preferences.xrPlayerPanelRotZ to r.z,
            preferences.xrPlayerPanelRotW to r.w,
            preferences.xrPlayerPanelPoseVersion to XR_PLAYER_POSE_VERSION_VIDEO_CENTER,
        ),
    )
}
