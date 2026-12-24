package dev.jdtech.jellyfin.player.xr

import android.graphics.Color
import android.os.SystemClock
import android.view.Surface
import androidx.annotation.OptIn
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import androidx.xr.compose.subspace.SpatialPanel
import androidx.xr.compose.subspace.SubspaceComposable
import androidx.xr.compose.subspace.layout.SpatialRoundedCornerShape
import androidx.xr.compose.subspace.layout.SubspaceModifier
import androidx.xr.compose.subspace.layout.requiredHeight
import androidx.xr.compose.subspace.layout.requiredWidth
import androidx.xr.runtime.Session
import androidx.xr.runtime.math.FloatSize2d
import androidx.xr.runtime.math.Pose
import androidx.xr.scenecore.Entity
import dev.jdtech.jellyfin.player.core.subtitles.LibassRenderer
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import timber.log.Timber

/**
 * Shared Compose lifecycle & rendering host for the transparent subtitle `SurfaceEntity` pipeline
 * across both `SpatialPlayerScreen` and `XrFCastInboundPlayerScreen`.
 *
 * Responsibilities:
 * 1. Lazily creates [controller]'s transparent `SurfaceEntity` only while a subtitle track is
 *    selected and fallback is inactive (also handling mid-session `180°/360° ↔ Flat` switches).
 * 2. Owns the single [resolveSubtitleBufferSize] resize call for both `libassRenderer` and
 *    `SurfaceEntity.setSurfacePixelDimensions`.
 * 3. Serializes `libass` and `XrSurfaceCueRenderer` writes through one single-writer
 *    [SubtitleSurfacePresenter] with deterministic teardown (`libass detach -> presenter detach ->
 *    controller.release()`).
 */
@OptIn(UnstableApi::class)
@Composable
internal fun XrSubtitleSurfaceHostEffects(
    session: Session,
    controller: XrSubtitleSurfaceController,
    libassRenderer: LibassRenderer?,
    libass: LibassRendererState,
    videoSize: VideoSize,
    currentStereoMode: String,
    videoWidth: Float,
    videoHeight: Float,
    videoPoseProvider: () -> Pose,
    videoScaleProvider: () -> Float,
    activeParentProvider: () -> Entity?,
    immersiveOverlayPoseProvider: () -> Pose?,
    curvedScreenEnabled: Boolean,
    wallPinActive: Boolean,
    curveRadiusMeters: Float,
    immersiveProjection: Boolean,
    visualSubtitlesEnabled: Boolean,
    xrSubtitleSize: Int,
    captionStyle: CaptionStyleCompat,
    crop: NormalizedCropRect = NormalizedCropRect.NONE,
    stereoDepthPlacement: StereoDepthPlacement? = null,
    previewCueRequestToken: Int = 0,
    isVr180: Boolean = false,
    vrFollowMode: VrSubtitleFollowMode = VrSubtitleFollowMode.FOLLOW_VIEW,
    vrRecenterToken: Int = 0,
) {
    val context = LocalContext.current
    val presenter = remember(libassRenderer) {
        SubtitleSurfacePresenter.create(sharedWorkerHandler = libassRenderer?.workerHandler)
    }
    val cueRenderer = remember(context, presenter) {
        XrSurfaceCueRenderer(context = context, presenter = presenter)
    }
    val lazyFollowController = remember { ImmersiveLazyFollowController() }

    DisposableEffect(presenter, cueRenderer, libassRenderer) {
        onDispose {
            libassRenderer?.setSurfaceSink(null)
            cueRenderer.release()
            presenter.release()
        }
    }

    val bufferSize = remember(videoSize, currentStereoMode, immersiveProjection, crop) {
        resolveSubtitleBufferSize(
            videoWidthPx = videoSize.width,
            videoHeightPx = videoSize.height,
            pixelWidthHeightRatio = videoSize.pixelWidthHeightRatio,
            stereoMode = currentStereoMode,
            immersiveProjection = immersiveProjection,
            crop = crop,
        )
    }

    val surfaceBackendRequested = !XrSubtitleDebugOverrides.forceSpatialPanelFallback &&
        !controller.fallbackActive
    val shouldAllocateSubtitleSurface = surfaceBackendRequested && libass.subtitleTrackSelected
    val useSurfaceBackend = surfaceBackendRequested && controller.activeSurface != null

    // Lazy creation & strict teardown order: detach libass -> detach presenter -> release entity.
    DisposableEffect(session, shouldAllocateSubtitleSurface) {
        if (shouldAllocateSubtitleSurface) {
            controller.create(
                session = session,
                initialVideoPose = videoPoseProvider(),
                initialScale = videoScaleProvider(),
                initialQuad = FloatSize2d(videoWidth, videoHeight),
                isCurved = curvedScreenEnabled && !wallPinActive && !immersiveProjection,
                curveRadiusMeters = curveRadiusMeters,
                immersiveProjection = immersiveProjection,
                immersiveOverlayPose = immersiveOverlayPoseProvider(),
                bufferWidth = bufferSize.renderWidth,
                bufferHeight = bufferSize.renderHeight,
                parent = activeParentProvider(),
            )
        }
        onDispose {
            libassRenderer?.setSurfaceSink(null)
            presenter.detachSurface()
            controller.release()
        }
    }

    // Single authoritative subtitle buffer sizing (for both libass and SurfaceEntity).
    LaunchedEffect(bufferSize, libassRenderer, controller.activeSurface) {
        Timber.d(
            "subtitle: bufferSize render=%dx%d storage=%dx%d stereo=%s surfaceActive=%b",
            bufferSize.renderWidth,
            bufferSize.renderHeight,
            bufferSize.storageWidth,
            bufferSize.storageHeight,
            currentStereoMode,
            controller.activeSurface != null,
        )
        libassRenderer?.resize(
            newWidth = bufferSize.renderWidth,
            newHeight = bufferSize.renderHeight,
            storageW = bufferSize.storageWidth,
            storageH = bufferSize.storageHeight,
        )
        controller.updateBufferDimensions(bufferSize.renderWidth, bufferSize.renderHeight)
    }

    // Synchronize subtitle SurfaceEntity shape (flat, concentric curved, or 180°/360° FloatingHud).
    LaunchedEffect(
        videoWidth,
        videoHeight,
        curvedScreenEnabled,
        wallPinActive,
        curveRadiusMeters,
        immersiveProjection,
        controller.activeSurface,
    ) {
        if (controller.activeSurface == null) return@LaunchedEffect
        controller.updateShape(
            quad = FloatSize2d(videoWidth, videoHeight),
            curvedScreenEnabled = curvedScreenEnabled,
            wallPinActive = wallPinActive,
            curveRadiusMeters = curveRadiusMeters,
            immersiveProjection = immersiveProjection,
        )
        if (!immersiveProjection) {
            val isCurved = curvedScreenEnabled && !wallPinActive && curveRadiusMeters > 0f
            controller.syncPose(
                videoPose = videoPoseProvider(),
                videoScale = videoScaleProvider(),
                isCurved = isCurved,
            )
        }
    }

    // Apply session-ephemeral 3D stereo subtitle depth placement whenever it changes.
    LaunchedEffect(
        stereoDepthPlacement,
        immersiveProjection,
        curvedScreenEnabled,
        wallPinActive,
        curveRadiusMeters,
        controller.activeSurface,
    ) {
        val isCurved = curvedScreenEnabled && !wallPinActive && curveRadiusMeters > 0f
        controller.setStereoDepthPlacement(
            placement = if (immersiveProjection) null else stereoDepthPlacement,
            videoPose = videoPoseProvider(),
            videoScale = videoScaleProvider(),
            isCurved = isCurved,
        )
    }

    // 3-second preview cue when adjusting 3D subtitle depth during a silent scene.
    LaunchedEffect(previewCueRequestToken) {
        if (previewCueRequestToken <= 0 || !useSurfaceBackend || controller.activeSurface == null) return@LaunchedEffect
        if (libass.hasSubtitleContent || cueRenderer.hasActiveCues) return@LaunchedEffect
        controller.setEnabled(true)
        cueRenderer.presentSamplePreviewCue(
            text = "Sample 3D subtitle depth",
            bufferWidth = bufferSize.renderWidth,
            bufferHeight = bufferSize.renderHeight,
            xrSubtitleSize = xrSubtitleSize,
            captionStyle = captionStyle,
        )
        delay(3_000L)
        if (!libass.hasSubtitleContent) {
            cueRenderer.clear(force = true)
            controller.setEnabled(visualSubtitlesEnabled)
        }
    }

    // Sole VR180/360 subtitle pose writer: 30 Hz dead-zone lazy-follow controller.
    LaunchedEffect(
        immersiveProjection,
        useSurfaceBackend,
        controller.activeSurface,
        isVr180,
        vrFollowMode,
    ) {
        if (!immersiveProjection || !useSurfaceBackend || controller.activeSurface == null) {
            lazyFollowController.reset()
            return@LaunchedEffect
        }
        while (true) {
            val headPose = computeHeadCenteredPose(session)
            val targetPose = lazyFollowController.update(
                headPose = headPose,
                nowMs = SystemClock.elapsedRealtime(),
                isVr180 = isVr180,
                hasActiveSubtitleContent = libass.hasSubtitleContent || cueRenderer.hasActiveCues,
                mode = vrFollowMode,
            )
            if (targetPose != null) {
                controller.syncImmersiveHudPose(targetPose)
            }
            delay(33L)
        }
    }

    // Explicit manual recenter in VR180/360 mode.
    LaunchedEffect(vrRecenterToken) {
        if (vrRecenterToken <= 0 || !immersiveProjection || !useSurfaceBackend) return@LaunchedEffect
        val targetPose = lazyFollowController.recenterNow(
            headPose = computeHeadCenteredPose(session),
            isVr180 = isVr180,
        )
        if (targetPose != null) {
            controller.syncImmersiveHudPose(targetPose)
        }
    }

    // Keep presenter attached to the latest active Surface.
    val activeSurface: Surface? = controller.activeSurface
    LaunchedEffect(activeSurface, useSurfaceBackend) {
        if (!useSurfaceBackend || activeSurface == null) {
            libassRenderer?.setSurfaceSink(null)
            presenter.detachSurface()
            return@LaunchedEffect
        }
        presenter.attachSurface(activeSurface) { error ->
            controller.markFallback("Surface draw failed: ${error.message}")
        }
    }

    // Coordinated single-effect handoff between libass and Media3 XrSurfaceCueRenderer.
    LaunchedEffect(
        useSurfaceBackend,
        activeSurface,
        libass.useLibass,
        visualSubtitlesEnabled,
        libassRenderer,
    ) {
        if (!useSurfaceBackend || activeSurface == null) {
            libassRenderer?.setSurfaceSink(null)
            return@LaunchedEffect
        }
        if (libass.useLibass && visualSubtitlesEnabled) {
            cueRenderer.clear(force = false)
            libassRenderer?.setSurfaceSink(presenter)
        } else {
            libassRenderer?.setSurfaceSink(null)
            if (!visualSubtitlesEnabled) {
                cueRenderer.clear(force = true)
            }
        }
        controller.setEnabled(visualSubtitlesEnabled)
    }

    // Render Media3 cues into the single-writer presenter whenever !useLibass.
    LaunchedEffect(
        useSurfaceBackend,
        activeSurface,
        libass.useLibass,
        libass.currentCues,
        bufferSize,
        xrSubtitleSize,
        captionStyle,
        visualSubtitlesEnabled,
    ) {
        if (!useSurfaceBackend || activeSurface == null || libass.useLibass) return@LaunchedEffect
        cueRenderer.renderCues(
            cues = libass.currentCues,
            bufferWidth = bufferSize.renderWidth,
            bufferHeight = bufferSize.renderHeight,
            xrSubtitleSize = xrSubtitleSize,
            captionStyle = captionStyle,
            visualSubtitlesEnabled = visualSubtitlesEnabled,
        )
    }
}

/**
 * Emergency fallback `SpatialPanel` subtitle renderer, composed ONLY when `!useSurfaceBackend`.
 * Uses `requiredWidth`/`requiredHeight` (bypassing `Subspace`'s `1.73 m × 1.61 m` clamp),
 * `virtualPixelDensity`-derived dp metrics, `0.dp` rounded corners, and Compose `Canvas` scaling
 * with `FilterQuality.High` (no `key(frameVersion)` Compose teardown).
 */
@OptIn(UnstableApi::class)
@Composable
@SubspaceComposable
internal fun XrSubtitleFallbackPanel(
    metrics: FallbackSubtitlePanelMetrics,
    libass: LibassRendererState,
    xrSubtitleSize: Int,
    captionStyle: CaptionStyleCompat,
) {
    val panelModifier = SubspaceModifier
        .requiredWidth(metrics.widthDp.dp)
        .requiredHeight(metrics.heightDp.dp)
    val flatCorners = SpatialRoundedCornerShape(CornerSize(0.dp))

    if (libass.useLibass) {
        SpatialPanel(
            modifier = panelModifier,
            shape = flatCorners,
        ) {
            val currentBitmap = libass.bitmap
            val frameVersion = libass.frameVersion
            val showLibassContent = libass.hasContent && currentBitmap != null
            if (showLibassContent) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    // Read frameVersion inside draw scope to invalidate on actual frame changes.
                    @Suppress("UNUSED_EXPRESSION")
                    frameVersion
                    val dst = IntSize(
                        size.width.roundToInt().coerceAtLeast(1),
                        size.height.roundToInt().coerceAtLeast(1),
                    )
                    drawImage(
                        image = currentBitmap.asImageBitmap(),
                        dstSize = dst,
                        filterQuality = FilterQuality.High,
                    )
                }
            }
        }
    } else {
        SpatialPanel(
            modifier = panelModifier,
            shape = flatCorners,
        ) {
            val fractionalSize = XrSurfaceCueRenderer.computeFractionalTextSize(xrSubtitleSize)
            AndroidView(
                factory = { ctx ->
                    SubtitleView(ctx).apply {
                        setViewType(SubtitleView.VIEW_TYPE_CANVAS)
                        setBackgroundColor(Color.TRANSPARENT)
                        setBottomPaddingFraction(0.04f)
                        setFractionalTextSize(fractionalSize)
                        setStyle(captionStyle)
                    }
                },
                update = { view ->
                    view.setStyle(captionStyle)
                    view.setFractionalTextSize(fractionalSize)
                    view.setCues(libass.currentCues)
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}
