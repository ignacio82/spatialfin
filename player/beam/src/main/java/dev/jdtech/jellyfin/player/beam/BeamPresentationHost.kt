package dev.jdtech.jellyfin.player.beam

import android.app.Presentation
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Display
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.Window
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.media3.common.Player
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import dev.jdtech.jellyfin.player.beam.glasses.GlassesDisplayState
import dev.jdtech.jellyfin.player.beam.glasses.GlassesDisplayStateMachine
import dev.jdtech.jellyfin.player.beam.glasses.GlassesRenderTier
import dev.jdtech.jellyfin.player.beam.subtitles.StereoDualEyeCanvasWriter
import dev.jdtech.jellyfin.player.beam.video.StereoRepackGlEffect
import dev.jdtech.jellyfin.player.core.StereoModeDetector
import dev.jdtech.jellyfin.player.core.subtitles.LibassRenderer
import dev.jdtech.jellyfin.player.core.video.SurfaceFrameRateController
import dev.jdtech.jellyfin.player.xr.StereoSubtitleDepthPolicy
import dev.jdtech.jellyfin.player.xr.SubtitleSurfacePresenter
import dev.jdtech.jellyfin.player.xr.XrSurfaceCueRenderer
import dev.spatialfin.unified.ExternalDisplaySelector
import dev.spatialfin.unified.SelectedExternalDisplay
import dev.spatialfin.unified.deviceCapabilities
import timber.log.Timber

/**
 * Observes [DisplayManager] using public-API [ExternalDisplaySelector], feeds
 * [GlassesDisplayStateMachine], and hosts the external `android.app.Presentation` window across
 * Render Tiers 0 and 1:
 * - Stable [DisposableEffect] keying on `(activeDisplayId, renderTier, player, hostActivity)`
 * - Air 2 / Air 2 Pro `>= 1920x1080` `preferredDisplayModeId` floor pinning
 * - Synchronous `externalPlayerView?.player = null` and `exoPlayer.setVideoSurface(null)` on dispose
 * - Zero-copy `75%–100%` 2D virtual scaling over `#000000`
 * - Aspect-preserving Tier 0 Half-SBS (`>= 16:9`) and Full-SBS (`3840x1080`) playback
 * - Unified surface-backed dual-eye negative-parallax ASS/PGS/VobSub stereo subtitles via
 *   [SubtitleSurfacePresenter] + [StereoDualEyeCanvasWriter] + [XrSurfaceCueRenderer]
 */
@UnstableApi
@Composable
fun BeamPresentationHost(
    player: Player,
    libassRenderer: LibassRenderer?,
    stateMachine: GlassesDisplayStateMachine,
    renderTier: GlassesRenderTier,
    connectedUsbPid: Int?,
    virtualScale: Float,
    isFullSbs: Boolean,
    stereoLayout: StereoModeDetector.StereoLayout,
    stereoSubtitleDepthStep: Int,
    videoWidth: Int,
    videoHeight: Int,
    pixelWidthHeightRatio: Float,
    subtitleTextColor: Int,
    subtitleBackgroundColor: Int,
    subtitleSizeSp: Float,
    xrSubtitleSizePx: Int,
    useLibass: Boolean,
    visualSubtitlesEnabled: Boolean,
    libassBitmapProvider: () -> Bitmap?,
    onExternalPlayerViewChanged: (PlayerView?) -> Unit,
    onExternalWindowChanged: (Window?) -> Unit,
    onActiveDisplayChanged: (Display?, SelectedExternalDisplay?) -> Unit,
    useExternalDisplayActivity: Boolean = false,
    keepAliveWhenStopped: Boolean = false,
    hudContent: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = context as? AppCompatActivity
    val isNativeGlassesDevice = remember(context) {
        context.deviceCapabilities().isNativeGlassesDevice
    }
    val displayManager = remember(context) {
        context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    }

    var observedDisplay by remember {
        mutableStateOf(
            if (isNativeGlassesDevice) null
            else ExternalDisplaySelector.selectExternalPresentationDisplay(displayManager),
        )
    }

    val latestConnectedUsbPid by rememberUpdatedState(connectedUsbPid)
    val latestVirtualScale by rememberUpdatedState(virtualScale)
    val latestIsFullSbs by rememberUpdatedState(isFullSbs)
    val latestStereoLayout by rememberUpdatedState(stereoLayout)
    val latestDepthStep by rememberUpdatedState(stereoSubtitleDepthStep)
    val latestVideoWidth by rememberUpdatedState(videoWidth)
    val latestVideoHeight by rememberUpdatedState(videoHeight)
    val latestPixelAspect by rememberUpdatedState(pixelWidthHeightRatio)
    val latestUseLibass by rememberUpdatedState(useLibass)
    val latestVisualSubtitlesEnabled by rememberUpdatedState(visualSubtitlesEnabled)
    val latestLibassBitmapProvider by rememberUpdatedState(libassBitmapProvider)
    val latestHudContent by rememberUpdatedState(hudContent)

    fun refreshExternalDisplay() {
        if (isNativeGlassesDevice) {
            observedDisplay = null
            stateMachine.onExternalDisplayObserved(null)
            onActiveDisplayChanged(null, null)
            return
        }
        val selected = ExternalDisplaySelector.selectExternalPresentationDisplay(displayManager)
        observedDisplay = selected
        val described = selected?.let { ExternalDisplaySelector.describe(it, latestConnectedUsbPid) }
        stateMachine.onExternalDisplayObserved(described)
        onActiveDisplayChanged(selected, described)
    }

    LaunchedEffect(isNativeGlassesDevice, connectedUsbPid) {
        refreshExternalDisplay()
    }

    DisposableEffect(displayManager, isNativeGlassesDevice) {
        if (isNativeGlassesDevice) {
            onDispose {}
        } else {
            val listener = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) = refreshExternalDisplay()
                override fun onDisplayRemoved(displayId: Int) = refreshExternalDisplay()
                override fun onDisplayChanged(displayId: Int) = refreshExternalDisplay()
            }
            displayManager.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
            onDispose { displayManager.unregisterDisplayListener(listener) }
        }
    }

    var currentDisplayState by remember { mutableStateOf<GlassesDisplayState>(stateMachine.state.value) }
    LaunchedEffect(stateMachine) {
        stateMachine.state.collect { currentDisplayState = it }
    }

    val activeExternalProfile = (currentDisplayState as? GlassesDisplayState.ExternalActive)?.display
    val activeDisplayId = activeExternalProfile?.displayId
    val activeDisplay = remember(activeDisplayId, observedDisplay) {
        if (activeDisplayId == null) null
        else observedDisplay?.takeIf { it.displayId == activeDisplayId }
            ?: displayManager.getDisplay(activeDisplayId)
    }

    // Unified single-eye dual-eye stereo subtitle presenter for Tier 0/1 Full-SBS.
    val captionStyle = remember(subtitleTextColor, subtitleBackgroundColor) {
        CaptionStyleCompat(
            subtitleTextColor,
            subtitleBackgroundColor,
            android.graphics.Color.TRANSPARENT,
            CaptionStyleCompat.EDGE_TYPE_OUTLINE,
            android.graphics.Color.BLACK,
            null,
        )
    }

    val useFullSbsStereoSubtitles = activeDisplay != null && isFullSbs && !useExternalDisplayActivity

    val stereoSubtitlePresenter = remember(useFullSbsStereoSubtitles, libassRenderer) {
        if (!useFullSbsStereoSubtitles) {
            null
        } else {
            val eyeW = (activeExternalProfile?.width ?: 3840) / 2
            val writer = StereoDualEyeCanvasWriter(
                convergenceOffsetPxProvider = {
                    StereoSubtitleDepthPolicy.computeFullSbsConvergenceOffsetPx(
                        step = latestDepthStep,
                        eyeWidthPx = eyeW,
                    )
                },
            )
            SubtitleSurfacePresenter.create(
                sharedWorkerHandler = libassRenderer?.workerHandler,
                canvasWriter = writer,
            )
        }
    }
    val stereoCueRenderer = remember(stereoSubtitlePresenter, context) {
        stereoSubtitlePresenter?.let { presenter ->
            XrSurfaceCueRenderer(context = context, presenter = presenter)
        }
    }

    DisposableEffect(stereoSubtitlePresenter, libassRenderer, useLibass) {
        val presenter = stereoSubtitlePresenter
        if (presenter != null && useLibass) {
            libassRenderer?.setSurfaceSink(presenter)
        }
        onDispose {
            if (presenter != null) {
                libassRenderer?.setSurfaceSink(null)
                stereoCueRenderer?.release()
                presenter.release()
            }
        }
    }

    // Subscribe Player.Listener.onCues for non-libass (PGS/VobSub/SRT) cues in Full-SBS mode.
    DisposableEffect(player, stereoCueRenderer, useFullSbsStereoSubtitles, useLibass, visualSubtitlesEnabled) {
        val cueRenderer = stereoCueRenderer
        if (!useFullSbsStereoSubtitles || cueRenderer == null) {
            onDispose {}
        } else {
            val (eyeW, eyeH) = computeSingleEyeSubtitleSize(
                displayWidth = activeExternalProfile?.width ?: 3840,
                displayHeight = activeExternalProfile?.height ?: 1080,
                isFullSbs = true,
            )
            val cueListener = object : Player.Listener {
                override fun onCues(cueGroup: CueGroup) {
                    if (latestUseLibass || !latestVisualSubtitlesEnabled) {
                        cueRenderer.clear(force = true)
                    } else {
                        cueRenderer.renderCues(
                            cues = cueGroup.cues,
                            bufferWidth = eyeW,
                            bufferHeight = eyeH,
                            xrSubtitleSize = xrSubtitleSizePx,
                            captionStyle = captionStyle,
                            visualSubtitlesEnabled = true,
                        )
                    }
                }

                override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                    if (latestUseLibass || !latestVisualSubtitlesEnabled) {
                        cueRenderer.clear(force = true)
                    }
                }
            }
            if (useLibass || !visualSubtitlesEnabled) {
                cueRenderer.clear(force = true)
            }
            player.addListener(cueListener)
            onDispose {
                player.removeListener(cueListener)
                cueRenderer.clear(force = true)
            }
        }
    }

    val hostLifecycleState = lifecycleOwner?.lifecycle?.currentStateAsState()?.value
    val isHostStarted = hostLifecycleState == null || hostLifecycleState.isAtLeast(Lifecycle.State.STARTED)
    val shouldShowPresentation = !useExternalDisplayActivity && (isHostStarted || keepAliveWhenStopped)

    DisposableEffect(activeDisplayId, renderTier, player, lifecycleOwner, shouldShowPresentation) {
        val display = activeDisplay
        val profile = activeExternalProfile
        if (!shouldShowPresentation || display == null || profile == null || lifecycleOwner == null) {
            onExternalPlayerViewChanged(null)
            onExternalWindowChanged(null)
            onDispose {}
        } else {
            val presentation = Presentation(context, display)
            val window = presentation.window
            onExternalWindowChanged(window)

            if (window != null) {
                val preferredModeId = ExternalDisplaySelector.selectPreferredDisplayModeId(display, profile)
                if (preferredModeId != null) {
                    runCatching {
                        val attrs = window.attributes
                        if (attrs.preferredDisplayModeId != preferredModeId) {
                            attrs.preferredDisplayModeId = preferredModeId
                            window.attributes = attrs
                        }
                    }.onFailure { err ->
                        Timber.w(err, "GLASSES_DISPLAY failed to pin preferredDisplayModeId=%d", preferredModeId)
                    }
                }
                @Suppress("DEPRECATION")
                window.addFlags(
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                        WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                        WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
                )
            }

            var createdPlayerView: PlayerView? = null
            val composeView = ComposeView(presentation.context).apply {
                setViewTreeLifecycleOwner(lifecycleOwner)
                setViewTreeSavedStateRegistryOwner(lifecycleOwner)
                setContent {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color.Black),
                        contentAlignment = Alignment.Center,
                    ) {
                        val effectiveScale = if (latestIsFullSbs) {
                            1.0f
                        } else {
                            latestVirtualScale.coerceIn(0.75f, 1.0f)
                        }
                        val useHalfSbsTier0Fill =
                            latestIsFullSbs &&
                                renderTier == GlassesRenderTier.TIER_0_SURFACE_VIEW &&
                                latestStereoLayout == StereoModeDetector.StereoLayout.HALF_SBS

                        val boxModifier = if (useHalfSbsTier0Fill) {
                            val targetHeightPx = StereoRepackGlEffect.computeTier0HalfSbsBoxHeightPx(
                                fullDisplayWidth = profile.width,
                                fullDisplayHeight = profile.height,
                                videoWidth = latestVideoWidth,
                                videoHeight = latestVideoHeight,
                                pixelWidthHeightRatio = latestPixelAspect,
                            )
                            val targetHeightDp = with(LocalDensity.current) { targetHeightPx.toDp() }
                            Modifier
                                .fillMaxWidth()
                                .height(targetHeightDp)
                                .background(Color.Black)
                        } else {
                            Modifier
                                .fillMaxSize(effectiveScale)
                                .background(Color.Black)
                        }

                        Box(
                            modifier = boxModifier,
                            contentAlignment = Alignment.Center,
                        ) {
                            AndroidView(
                                factory = { factoryContext ->
                                    PlayerView(factoryContext).apply {
                                        useController = false
                                        setBackgroundColor(android.graphics.Color.BLACK)
                                        resizeMode = if (useHalfSbsTier0Fill) {
                                            AspectRatioFrameLayout.RESIZE_MODE_FILL
                                        } else {
                                            AspectRatioFrameLayout.RESIZE_MODE_FIT
                                        }
                                        this.player = player
                                        subtitleView?.visibility =
                                            if (latestIsFullSbs) View.GONE else View.VISIBLE
                                        subtitleView?.setStyle(captionStyle)
                                        subtitleView?.setFixedTextSize(
                                            TypedValue.COMPLEX_UNIT_SP,
                                            subtitleSizeSp,
                                        )
                                    }.also { view ->
                                        createdPlayerView = view
                                        onExternalPlayerViewChanged(view)
                                    }
                                },
                                update = { view ->
                                    if (view.player !== player) {
                                        view.player = player
                                    }
                                    val desiredResizeMode = if (useHalfSbsTier0Fill) {
                                        AspectRatioFrameLayout.RESIZE_MODE_FILL
                                    } else {
                                        AspectRatioFrameLayout.RESIZE_MODE_FIT
                                    }
                                    if (view.resizeMode != desiredResizeMode) {
                                        view.resizeMode = desiredResizeMode
                                    }
                                    view.subtitleView?.visibility =
                                        if (latestIsFullSbs) View.GONE else View.VISIBLE
                                    view.subtitleView?.setStyle(captionStyle)
                                    view.subtitleView?.setFixedTextSize(
                                        TypedValue.COMPLEX_UNIT_SP,
                                        subtitleSizeSp,
                                    )
                                },
                                modifier = Modifier.fillMaxSize(),
                            )

                            if (latestUseLibass && latestVisualSubtitlesEnabled && !latestIsFullSbs) {
                                latestLibassBitmapProvider()?.let { bitmap ->
                                    Image(
                                        bitmap = bitmap.asImageBitmap(),
                                        contentDescription = "Subtitles",
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                }
                            }
                        }

                        // Single transparent SurfaceView overlay for dual-eye negative-parallax
                        // Full-SBS subtitles via SubtitleSurfacePresenter + StereoDualEyeCanvasWriter.
                        if (latestIsFullSbs && stereoSubtitlePresenter != null) {
                            AndroidView(
                                factory = { factoryContext ->
                                    SurfaceView(factoryContext).apply {
                                        setZOrderMediaOverlay(true)
                                        holder.setFormat(PixelFormat.TRANSLUCENT)
                                        holder.addCallback(
                                            object : SurfaceHolder.Callback {
                                                override fun surfaceCreated(holder: SurfaceHolder) {
                                                    stereoSubtitlePresenter.attachSurface(holder.surface) { err ->
                                                        Timber.w(err, "GLASSES_SUBTITLE Full-SBS surface error")
                                                    }
                                                }

                                                override fun surfaceChanged(
                                                    holder: SurfaceHolder,
                                                    format: Int,
                                                    width: Int,
                                                    height: Int,
                                                ) = Unit

                                                override fun surfaceDestroyed(holder: SurfaceHolder) {
                                                    stereoSubtitlePresenter.detachSurface()
                                                }
                                            },
                                        )
                                    }
                                },
                                modifier = Modifier.fillMaxSize(),
                            )
                        }

                        // Native head-locked Compose HUD sibling overlay above all video/subtitle layers.
                        latestHudContent()
                    }
                }
            }

            presentation.setContentView(composeView)
            val shown = try {
                presentation.show()
                true
            } catch (e: Exception) {
                Timber.w(e, "GLASSES_DISPLAY presentation.show() failed; keeping playback on phone")
                false
            }

            onDispose {
                stereoSubtitlePresenter?.detachSurface()
                val view = createdPlayerView
                val surface = (view?.videoSurfaceView as? SurfaceView)?.holder?.surface
                SurfaceFrameRateController.clearFrameRate(
                    surface = surface,
                    window = presentation.window,
                )
                view?.player = null
                (player as? ExoPlayer)?.setVideoSurface(null)
                createdPlayerView = null
                onExternalPlayerViewChanged(null)
                onExternalWindowChanged(null)
                if (shown) {
                    runCatching { presentation.dismiss() }
                        .onFailure { Timber.w(it, "GLASSES_DISPLAY presentation.dismiss() failed") }
                }
            }
        }
    }
}

/**
 * Computes the single-eye subtitle render dimensions capped to `<= 1920x1080` so `LibassRenderer`
 * never allocates oversized `3840x1080` bitmaps in Full-SBS 3D modes.
 */
internal fun computeSingleEyeSubtitleSize(
    displayWidth: Int,
    displayHeight: Int,
    isFullSbs: Boolean,
): Pair<Int, Int> {
    val rawEyeW = if (isFullSbs) displayWidth / 2 else displayWidth
    val eyeW = rawEyeW.coerceIn(1280, 1920)
    val eyeH = displayHeight.coerceIn(720, 1080)
    return eyeW to eyeH
}
