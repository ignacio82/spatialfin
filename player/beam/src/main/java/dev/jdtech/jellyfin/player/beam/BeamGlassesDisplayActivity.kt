package dev.jdtech.jellyfin.player.beam

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.os.Build
import android.os.Bundle
import android.os.OutcomeReceiver
import android.util.TypedValue
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.Player
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import dev.jdtech.jellyfin.player.beam.glasses.GlassesRenderTier
import dev.jdtech.jellyfin.player.beam.subtitles.StereoDualEyeCanvasWriter
import dev.jdtech.jellyfin.player.beam.video.StereoRepackGlEffect
import dev.jdtech.jellyfin.player.core.StereoModeDetector
import dev.jdtech.jellyfin.player.core.sync.AudioSubtitleSyncController
import dev.jdtech.jellyfin.player.core.video.SurfaceFrameRateController
import dev.jdtech.jellyfin.player.xr.StereoSubtitleDepthPolicy
import dev.jdtech.jellyfin.player.xr.SubtitleSurfacePresenter
import dev.jdtech.jellyfin.player.xr.XrSurfaceCueRenderer
import dev.spatialfin.unified.ExternalDisplaySelector
import kotlinx.coroutines.delay
import timber.log.Timber

/**
 * Dedicated multi-display fullscreen video Activity launched directly onto an external
 * DisplayPort glasses display (`displayGroupId != 0`, `canHostTasks = true`).
 *
 * Because this Activity lives in its own task (`:glassesdisplay`) on the glasses display, Android's
 * Multi-Resume keeps it `RESUMED` and rendering video, subtitles, and HUD on the glasses while the
 * user switches to other apps on the phone (`displayId = 0`) or locks the phone screen.
 */
@UnstableApi
class BeamGlassesDisplayActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!BeamGlassesExternalSession.isActive()) {
            finishAndRemoveTask()
            return
        }

        BeamGlassesExternalSession.registerDisplayActivity(this)
        // Intentionally do NOT set showWhenLocked/FLAG_SHOW_WHEN_LOCKED here: on Android 17
        // Desktop-first external displays, marking a secondary-display Activity showWhenLocked
        // causes WindowManagerShell.handlePendingOcclusions to launch SecondaryDisplayLauncher
        // over it whenever Keyguard appears, permanently burying the video behind an empty desktop.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableEdgeToEdge()
        applyImmersiveSystemBars()

        val initialProfile = BeamGlassesExternalSession.projectionState.value?.displayProfile
        val currentDisplay = display
        if (currentDisplay != null && initialProfile != null) {
            pinPreferredDisplayMode(currentDisplay, initialProfile)
        }

        Timber.i(
            "GLASSES_DISPLAY BeamGlassesDisplayActivity started on displayId=%d",
            currentDisplay?.displayId ?: -1,
        )

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                val activeSession by BeamGlassesExternalSession.activeSession.collectAsStateWithLifecycle()
                val projection by BeamGlassesExternalSession.projectionState.collectAsStateWithLifecycle()

                LaunchedEffect(activeSession) {
                    if (activeSession == null) {
                        runCatching { finishAndRemoveTask() }
                            .onFailure { finish() }
                    }
                }

                val session = activeSession
                val state = projection
                if (session != null && state != null) {
                    LaunchedEffect(state.displayProfile) {
                        val disp = display
                        if (disp != null) {
                            pinPreferredDisplayMode(disp, state.displayProfile)
                        }
                    }
                    BeamGlassesDisplayScreen(
                        session = session,
                        state = state,
                        hostWindow = window,
                    )
                } else {
                    Box(modifier = Modifier.fillMaxSize().background(Color.Black))
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        applyImmersiveSystemBars()
        requestDesktopFullscreenIfNeeded()
    }

    override fun onStart() {
        super.onStart()
        BeamGlassesExternalSession.setDisplayActivityVisible(this, visible = true)
        Timber.i(
            "GLASSES_DISPLAY BeamGlassesDisplayActivity onStart displayId=%d",
            display?.displayId ?: -1,
        )
        if (BeamGlassesExternalSession.wasPausedByOcclusion()) {
            BeamGlassesExternalSession.setPausedByOcclusion(false)
            BeamGlassesExternalSession.activeSession.value?.player?.play()
        }
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveSystemBars()
        requestDesktopFullscreenIfNeeded()
    }

    override fun onStop() {
        Timber.i(
            "GLASSES_DISPLAY BeamGlassesDisplayActivity onStop displayId=%d isFinishing=%s isChangingConfigs=%s",
            display?.displayId ?: -1,
            isFinishing,
            isChangingConfigurations,
        )
        if (!isChangingConfigurations) {
            BeamGlassesExternalSession.setDisplayActivityVisible(this, visible = false)
        }
        super.onStop()
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        if (isTopResumedActivity) {
            applyImmersiveSystemBars()
            requestDesktopFullscreenIfNeeded()
        }
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        applyImmersiveSystemBars()
        if (isInMultiWindowMode) {
            requestDesktopFullscreenIfNeeded()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyImmersiveSystemBars()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applyImmersiveSystemBars()
            requestDesktopFullscreenIfNeeded()
        }
    }

    private fun requestDesktopFullscreenIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return
        if (!isInMultiWindowMode) return
        runCatching {
            requestFullscreenMode(
                FULLSCREEN_MODE_REQUEST_ENTER,
                object : OutcomeReceiver<Void?, Throwable> {
                    override fun onResult(result: Void?) {
                        Timber.i("GLASSES_DISPLAY BeamGlassesDisplayActivity entered true fullscreen")
                        applyImmersiveSystemBars()
                    }

                    override fun onError(error: Throwable) {
                        Timber.w(error, "GLASSES_DISPLAY requestFullscreenMode(ENTER) rejected")
                    }
                },
            )
        }.onFailure { err ->
            Timber.w(err, "GLASSES_DISPLAY requestFullscreenMode call failed")
        }
    }

    override fun onDestroy() {
        BeamGlassesExternalSession.unregisterDisplayActivity(this)
        super.onDestroy()
    }

    private fun applyImmersiveSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun pinPreferredDisplayMode(
        display: android.view.Display,
        profile: dev.spatialfin.unified.SelectedExternalDisplay,
    ) {
        val preferredModeId = ExternalDisplaySelector.selectPreferredDisplayModeId(display, profile)
            ?: return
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

    companion object {
        fun createLaunchIntent(context: Context): Intent =
            Intent(context, BeamGlassesDisplayActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION,
                )
            }
    }
}

@UnstableApi
@Composable
private fun BeamGlassesDisplayScreen(
    session: ActiveGlassesSession,
    state: BeamGlassesProjectionState,
    hostWindow: android.view.Window,
) {
    val context = LocalContext.current
    val player = session.player
    val libassRenderer = session.libassRenderer

    val latestUseLibass by rememberUpdatedState(state.useLibass)
    val latestVisualSubtitlesEnabled by rememberUpdatedState(state.visualSubtitlesEnabled)
    val latestDepthStep by rememberUpdatedState(state.stereoSubtitleDepthStep)
    val latestSubtitleOffsetMs by rememberUpdatedState(state.subtitleOffsetMs)

    val captionStyle = remember(state.subtitleTextColor, state.subtitleBackgroundColor) {
        CaptionStyleCompat(
            state.subtitleTextColor,
            state.subtitleBackgroundColor,
            android.graphics.Color.TRANSPARENT,
            CaptionStyleCompat.EDGE_TYPE_OUTLINE,
            android.graphics.Color.BLACK,
            null,
        )
    }

    // Run 60 fps 2D libass ticker inside this RESUMED external-display Activity so subtitles never
    // freeze when BeamPlayerActivity on the phone is in the background or screen-locked.
    var libassBitmap by remember { mutableStateOf<Bitmap?>(null) }
    val shouldTick2DLibass = state.useLibass && state.visualSubtitlesEnabled && !state.isFullSbs
    LaunchedEffect(shouldTick2DLibass, libassRenderer, player) {
        val renderer = libassRenderer ?: return@LaunchedEffect
        if (!shouldTick2DLibass) {
            libassBitmap = null
            return@LaunchedEffect
        }
        while (true) {
            val effectivePosMs = AudioSubtitleSyncController.effectiveLibassPositionMs(
                rawPositionMs = player.currentPosition,
                subtitleOffsetMs = latestSubtitleOffsetMs,
            )
            val result = renderer.renderFrame(effectivePosMs)
            libassBitmap = if (result.hasContent) result.bitmap else null
            delay(16L)
        }
    }

    // Unified Full-SBS dual-eye subtitle presenter when in 3840x1080 3D mode.
    val stereoSubtitlePresenter = remember(state.isFullSbs, libassRenderer, state.displayProfile.width) {
        if (!state.isFullSbs) {
            null
        } else {
            val eyeW = (state.displayProfile.width / 2).coerceAtLeast(1280)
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

    DisposableEffect(stereoSubtitlePresenter, libassRenderer, state.useLibass) {
        val presenter = stereoSubtitlePresenter
        if (presenter != null && state.useLibass) {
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

    DisposableEffect(player, stereoCueRenderer, state.isFullSbs, state.useLibass, state.visualSubtitlesEnabled) {
        val cueRenderer = stereoCueRenderer
        if (!state.isFullSbs || cueRenderer == null) {
            onDispose {}
        } else {
            val (eyeW, eyeH) = computeSingleEyeSubtitleSize(
                displayWidth = state.displayProfile.width,
                displayHeight = state.displayProfile.height,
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
                            xrSubtitleSize = state.xrSubtitleSizePx,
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
            if (state.useLibass || !state.visualSubtitlesEnabled) {
                cueRenderer.clear(force = true)
            }
            player.addListener(cueListener)
            onDispose {
                player.removeListener(cueListener)
                cueRenderer.clear(force = true)
            }
        }
    }

    // Keep live playback state synced directly from ExoPlayer so pause/play from the notification
    // updates the glasses HUD immediately even while BeamPlayerActivity is stopped on the phone.
    var liveIsPlaying by remember(player) { mutableStateOf(player.isPlaying) }
    var liveIsBuffering by remember(player) { mutableStateOf(player.playbackState == Player.STATE_BUFFERING) }
    var liveFirstFrame by remember(player) { mutableStateOf(state.firstFrameRendered) }
    LaunchedEffect(state.firstFrameRendered) {
        if (state.firstFrameRendered) liveFirstFrame = true
    }
    DisposableEffect(player) {
        liveIsPlaying = player.isPlaying
        liveIsBuffering = player.playbackState == Player.STATE_BUFFERING
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                liveIsPlaying = isPlaying
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                liveIsBuffering = playbackState == Player.STATE_BUFFERING
            }

            override fun onRenderedFirstFrame() {
                liveFirstFrame = true
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }

    // Track PlayerView to apply frame rate matching and synchronously detach surface on exit.
    var createdPlayerView by remember { mutableStateOf<PlayerView?>(null) }

    LaunchedEffect(state.currentFrameRate, state.firstFrameRendered, createdPlayerView) {
        val surface = (createdPlayerView?.videoSurfaceView as? SurfaceView)?.holder?.surface
        SurfaceFrameRateController.applyFrameRate(
            surface = surface,
            window = hostWindow,
            frameRate = state.currentFrameRate,
            allowNonSeamlessSwitch = false,
        )
    }

    DisposableEffect(player) {
        onDispose {
            val view = createdPlayerView
            val surface = (view?.videoSurfaceView as? SurfaceView)?.holder?.surface
            SurfaceFrameRateController.clearFrameRate(surface = surface, window = hostWindow)
            view?.player = null
            (player as? ExoPlayer)?.setVideoSurface(null)
            createdPlayerView = null
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        val effectiveScale = if (state.isFullSbs) 1.0f else state.virtualScale.coerceIn(0.75f, 1.0f)
        val useHalfSbsTier0Fill =
            state.isFullSbs &&
                state.renderTier == GlassesRenderTier.TIER_0_SURFACE_VIEW &&
                state.stereoLayout == StereoModeDetector.StereoLayout.HALF_SBS

        val boxModifier = if (useHalfSbsTier0Fill) {
            val targetHeightPx = StereoRepackGlEffect.computeTier0HalfSbsBoxHeightPx(
                fullDisplayWidth = state.displayProfile.width,
                fullDisplayHeight = state.displayProfile.height,
                videoWidth = state.videoWidth,
                videoHeight = state.videoHeight,
                pixelWidthHeightRatio = state.pixelWidthHeightRatio,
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
                        subtitleView?.visibility = if (state.isFullSbs) View.GONE else View.VISIBLE
                        subtitleView?.setStyle(captionStyle)
                        subtitleView?.setFixedTextSize(
                            TypedValue.COMPLEX_UNIT_SP,
                            state.subtitleSizeSp,
                        )
                    }.also { createdPlayerView = it }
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
                    view.subtitleView?.visibility = if (state.isFullSbs) View.GONE else View.VISIBLE
                    view.subtitleView?.setStyle(captionStyle)
                    view.subtitleView?.setFixedTextSize(
                        TypedValue.COMPLEX_UNIT_SP,
                        state.subtitleSizeSp,
                    )
                },
                modifier = Modifier.fillMaxSize(),
            )

            if (shouldTick2DLibass) {
                libassBitmap?.let { bitmap ->
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = "Subtitles",
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }

        if (state.isFullSbs && stereoSubtitlePresenter != null) {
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

        // Non-interactive head-locked glasses HUD
        BeamGlassesHud(
            isFullSbs = state.isFullSbs,
            firstFrameRendered = liveFirstFrame || state.firstFrameRendered,
            isPlaying = liveIsPlaying,
            isBuffering = liveIsBuffering,
            hasPhoneModalOpen = state.hasPhoneModalOpen,
            title = state.title,
            subtitle = state.subtitle,
            logoUri = state.logoUri,
            positionMs = player.currentPosition.coerceAtLeast(0L),
            durationMs = player.duration.coerceAtLeast(state.durationMs),
            playbackErrorMessage = state.playbackErrorMessage,
            scrubToastText = state.scrubToastText,
            transientNoticeText = state.transientNoticeText,
            voiceState = state.voiceState,
            partialTranscript = state.partialTranscript,
            voiceFeedback = state.voiceFeedback,
            voiceMicLevel = state.voiceMicLevel,
            statsSnapshot = state.statsSnapshot,
            theaterSnapshot = state.theaterSnapshot,
        )
    }
}
