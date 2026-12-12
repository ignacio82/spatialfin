package dev.jdtech.jellyfin.player.xr
import dev.jdtech.jellyfin.player.core.ProjectionModeDetector
import dev.jdtech.jellyfin.player.core.StereoModeDetector
import dev.jdtech.jellyfin.player.core.VideoUriHelper

import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.graphics.Color as AndroidColor
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.session.MediaSession
import androidx.xr.runtime.Session
import androidx.xr.runtime.SessionCreateSuccess
import androidx.xr.scenecore.scene
import dagger.hilt.android.AndroidEntryPoint
import dev.jdtech.jellyfin.core.diagnostics.PlayerLaunchBreadcrumbs
import dev.jdtech.jellyfin.models.SpatialFinEpisode
import dev.jdtech.jellyfin.models.SpatialFinItem
import dev.jdtech.jellyfin.models.SpatialFinMovie
import dev.jdtech.jellyfin.models.SpatialFinSeason
import dev.jdtech.jellyfin.models.SpatialFinShow
import dev.jdtech.jellyfin.player.core.audio.AudioPassthroughSinks
import dev.jdtech.jellyfin.player.core.audio.SpatialMediaCodecSelector
import dev.jdtech.jellyfin.player.core.extractor.mkv.SideloadedSubtitleMediaSourceFactory
import dev.jdtech.jellyfin.player.core.splitav.PlayerSplitAvAdapter
import dev.jdtech.jellyfin.player.core.splitav.ReceiverAudioCodecs
import dev.jdtech.jellyfin.player.core.splitav.SplitAvBridgeIpcClient
import dev.jdtech.jellyfin.player.core.splitav.SplitAvBridgeIpcMessage
import dev.jdtech.jellyfin.player.core.splitav.SplitAvTheaterBridge
import dev.jdtech.jellyfin.player.core.splitav.SplitAvVideoBridge
import dev.jdtech.jellyfin.player.core.splitav.TheaterClientEvent
import dev.jdtech.jellyfin.player.local.presentation.PlayerViewModel
import dev.jdtech.jellyfin.repository.JellyfinRepository
import dev.jdtech.jellyfin.settings.voice.VoiceTelemetryStore
import java.util.UUID
import javax.inject.Inject
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.media3.common.Player
import dev.jdtech.jellyfin.core.util.EphemeralDekResult
import dev.jdtech.jellyfin.core.util.RegisterSessionResult
import dev.jdtech.jellyfin.core.util.XrPlayerSessionClient
import dev.jdtech.jellyfin.network.NetworkStreamProxy
import dev.jdtech.jellyfin.session.SessionActivationCoordinator
import dev.jdtech.jellyfin.session.SessionMode
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

@AndroidEntryPoint
class XrPlayerActivity : AppCompatActivity() {
    @Inject lateinit var repository: JellyfinRepository
    @Inject lateinit var serverDatabase: dev.jdtech.jellyfin.database.ServerDatabaseDao
    @Inject lateinit var contentKeyManager: dev.jdtech.jellyfin.security.ContentKeyManager
    @Inject lateinit var usbObjectReader: dev.jdtech.jellyfin.usb.UsbObjectReader
    @Inject lateinit var ipcUsbObjectReader: dev.jdtech.jellyfin.usb.IpcUsbObjectReader
    @Inject lateinit var networkStreamProxy: NetworkStreamProxy
    @Inject lateinit var sessionActivationCoordinator: SessionActivationCoordinator

    @Inject lateinit var voiceTelemetryStore: VoiceTelemetryStore

    @Inject lateinit var fcastController: dev.jdtech.jellyfin.fcast.sender.FCastCastingController

    private val viewModel: PlayerViewModel by viewModels()

    private var xrSession: Session? = null
    private var mediaSession: MediaSession? = null
    private val mediaSessionId = "xrplayer-${UUID.randomUUID()}"
    private var currentStereoMode: String = "mono"
    private var currentProjection: String = ProjectionModeDetector.PROJECTION_FLAT
    private var libassRenderer: LibassRenderer? = null
    private val spatialAudioController = XrSpatialAudioController()
    private var finishRequested = false
    private var homeSpaceRequestIssued = false
    private var initialSessionVerified by mutableStateOf(false)
    private val ephemeralDekReady = mutableStateOf(false)
    @Volatile private var sessionRegistered = false
    private var bindTimeoutJob: Job? = null
    private val fontsDeferred = CompletableDeferred<List<Pair<String, ByteArray>>>()
    private val fontsLoadStarted = AtomicBoolean(false)
    private val splitAvConnected = AtomicBoolean(false)
    private var launchedItemId: UUID? = null
    private var launchedMaxBitrate: Long? = null
    private var splitAvVideoMaster: Boolean = false
    private var splitAvHoldAtStart: Boolean = false
    private var splitAvUnregisterReason: Int = SplitAvBridgeIpcMessage.UNREGISTER_REASON_USER_EXIT
    private var splitAvPlayer: ExoPlayer? = null
    /**
     * Bound when this Activity is launched as the video master in a split-A/V session
     * (XR plays video, paired TV plays audio). Drift correction lives in `SplitAvController`
     * over in `:app:unified`; this side just exposes the master surface and mutes audio.
     */
    private var splitAvAdapter: PlayerSplitAvAdapter? = null
    private var splitAvListener: androidx.media3.common.Player.Listener? = null
    private var splitAvIpcClient: SplitAvBridgeIpcClient? = null
    private var splitAvStateTickerJob: kotlinx.coroutines.Job? = null
    private var splitAvSeekJob: kotlinx.coroutines.Job? = null

    private val sessionCallbacks = object : XrPlayerSessionClient.SessionCallbacks {
        override fun onRegistered(result: RegisterSessionResult) {
            when (result) {
                RegisterSessionResult.Rejected -> {
                    Timber.w("XrPlayerActivity: session registration rejected by main process; failing closed")
                    fontsDeferred.complete(emptyList())
                    runOnUiThread {
                        bindTimeoutJob?.cancel()
                        bindTimeoutJob = null
                        if (!isFinishing && !isDestroyed) finish()
                    }
                }
                is RegisterSessionResult.Registered -> {
                    runCatching {
                        runBlocking {
                            sessionActivationCoordinator.syncAuthoritativeXrSession(
                                newSessionEpoch = result.authoritativeSessionEpoch,
                                newBaseUrl = result.activeBaseUrl,
                            )
                        }
                    }.onFailure { Timber.w(it, "XrPlayerActivity: syncAuthoritativeXrSession failed") }

                    val dekResult = XrPlayerSessionClient.requestEphemeralDek()
                    when (dekResult) {
                        EphemeralDekResult.LockedRejected -> {
                            Timber.w("XrPlayerActivity: ephemeral DEK rejected (locked); failing closed")
                            fontsDeferred.complete(emptyList())
                            runOnUiThread {
                                bindTimeoutJob?.cancel()
                                bindTimeoutJob = null
                                if (!isFinishing && !isDestroyed) finish()
                            }
                            return
                        }
                        is EphemeralDekResult.DekGranted -> {
                            try {
                                contentKeyManager.installEphemeralDek(dekResult.dek)
                            } finally {
                                dekResult.dek.fill(0)
                            }
                        }
                        EphemeralDekResult.NotNeeded,
                        EphemeralDekResult.Unavailable,
                        -> Unit
                    }

                    runOnUiThread {
                        bindTimeoutJob?.cancel()
                        bindTimeoutJob = null
                        if (isFinishing || isDestroyed || viewModel.forceClosed.value) {
                            fontsDeferred.complete(emptyList())
                            return@runOnUiThread
                        }
                        sessionRegistered = true
                        networkStreamProxy.setPaused(false)
                        val firstVerify = !initialSessionVerified
                        initialSessionVerified = true
                        ephemeralDekReady.value = true

                        if (firstVerify) {
                            viewModel.onProcessSessionVerified()
                            runCatching { xrSession?.scene?.requestFullSpace() }
                                .onFailure { Timber.w(it, "XrPlayer: full space mode request failed") }
                            startSplitAvIfNeeded()
                            startFontsPreloadIfEligible()
                        }

                        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && mediaSession == null) {
                            mediaSession = MediaSession.Builder(this@XrPlayerActivity, viewModel.player)
                                .setId(mediaSessionId)
                                .build()
                        }
                        maybeRestorePlayback()
                    }
                }
            }
        }

        override fun onMainSessionUpdated(newSessionEpoch: Long, newBaseUrl: String?) {
            lifecycleScope.launch {
                sessionActivationCoordinator.syncAuthoritativeXrSession(
                    newSessionEpoch = newSessionEpoch,
                    newBaseUrl = newBaseUrl,
                )
            }
        }

        override fun onForceClose() {
            Timber.w("XrPlayerActivity: received remote ForceClose from main process")
            viewModel.markRemoteForceClosed()
            runCatching { networkStreamProxy.stop() }
            fontsDeferred.complete(emptyList())
            runOnUiThread {
                bindTimeoutJob?.cancel()
                bindTimeoutJob = null
                lifecycleScope.launch { runCatching { fcastController.stopCast() } }
                viewModel.handleRemoteForceClose()
                if (!isFinishing && !isDestroyed) finish()
            }
        }

        override fun onBindFailed(reason: String) {
            Timber.w("XrPlayerActivity: session bind failed (%s); failing closed", reason)
            fontsDeferred.complete(emptyList())
            runOnUiThread {
                bindTimeoutJob?.cancel()
                bindTimeoutJob = null
                sessionRegistered = false
                if (!isFinishing && !isDestroyed) finish()
            }
        }
    }

    companion object {
        /**
         * Boolean Intent extra: when true, this Activity binds itself as the [SplitAvVideoBridge]
         * master so a split-A/V session's drift controller can drive its player. The Activity
         * still receives the Jellyfin `itemId` extra in the normal way; both ends resolve their
         * stream URL from the same item id.
         */
        const val EXTRA_SPLIT_AV_VIDEO_ROLE: String = "splitAv.videoRole"

        fun createIntent(
            context: android.content.Context,
            itemId: UUID,
            itemKind: String,
            startFromBeginning: Boolean = false,
            stereoMode: String = "mono",
            projection: String = ProjectionModeDetector.PROJECTION_FLAT,
            mediaSourceIndex: Int? = null,
            audioStreamIndex: Int? = null,
            subtitleStreamIndex: Int? = null,
            subtitlesDisabled: Boolean = false,
            maxBitrate: Long? = null,
            openSyncPlayDialogOnStart: Boolean = false,
            splitAvVideoRole: Boolean = false,
            holdAtStart: Boolean = false,
        ): android.content.Intent {
            return android.content.Intent(context, XrPlayerActivity::class.java).apply {
                putExtra("itemId", itemId.toString())
                putExtra("itemKind", itemKind)
                putExtra("startFromBeginning", startFromBeginning)
                putExtra("stereoMode", stereoMode)
                putExtra("projection", projection)
                putExtra("openSyncPlayDialogOnStart", openSyncPlayDialogOnStart)
                mediaSourceIndex?.let { putExtra("mediaSourceIndex", it) }
                audioStreamIndex?.let { putExtra("audioStreamIndex", it) }
                subtitleStreamIndex?.let { putExtra("subtitleStreamIndex", it) }
                if (subtitlesDisabled) putExtra("subtitlesDisabled", true)
                maxBitrate?.let { putExtra("maxBitrate", it) }
                if (splitAvVideoRole) putExtra(EXTRA_SPLIT_AV_VIDEO_ROLE, true)
                if (holdAtStart) putExtra(SplitAvBridgeIpcMessage.EXTRA_SPLIT_AV_HOLD_AT_START, true)
            }
        }

        fun createIntentForLocalMedia(
            context: android.content.Context,
            mediaStoreId: Long,
            startFromBeginning: Boolean = false,
            stereoMode: String = "mono",
            projection: String = ProjectionModeDetector.PROJECTION_FLAT,
        ): android.content.Intent {
            return android.content.Intent(context, XrPlayerActivity::class.java).apply {
                putExtra("localMediaId", mediaStoreId)
                putExtra("startFromBeginning", startFromBeginning)
                putExtra("stereoMode", stereoMode)
                putExtra("projection", projection)
            }
        }

        fun createIntentForNetworkMedia(
            context: android.content.Context,
            networkVideoId: String,
            startFromBeginning: Boolean = false,
            stereoMode: String = "mono",
            projection: String = ProjectionModeDetector.PROJECTION_FLAT,
        ): android.content.Intent {
            return android.content.Intent(context, XrPlayerActivity::class.java).apply {
                putExtra("networkVideoId", networkVideoId)
                putExtra("startFromBeginning", startFromBeginning)
                putExtra("stereoMode", stereoMode)
                putExtra("projection", projection)
            }
        }

        fun createIntentForUri(
            context: android.content.Context,
            uri: Uri,
            title: String? = null,
            startFromBeginning: Boolean = false,
            stereoMode: String = "mono",
            projection: String = ProjectionModeDetector.PROJECTION_FLAT,
        ): android.content.Intent {
            return android.content.Intent(context, XrPlayerActivity::class.java).apply {
                data = uri
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                putExtra("mediaUri", uri.toString())
                title?.let { putExtra("mediaTitle", it) }
                putExtra("startFromBeginning", startFromBeginning)
                putExtra("stereoMode", stereoMode)
                putExtra("projection", projection)
            }
        }

        fun createIntentForUniversalMedia(
            context: android.content.Context,
            pluginId: String,
            itemId: String,
            videoUrl: String,
            title: String,
            stereoMode: String? = null,
            projection: String? = null,
        ): android.content.Intent {
            // Plugins may declare projection / stereo explicitly (their content,
            // their call); otherwise fall back to detecting from the title + URL.
            // Plugin-streamed files (e.g. Pexels) usually carry no spherical
            // container metadata, so this is the only reliable signal.
            val resolvedProjection = projection
                ?: ProjectionModeDetector.asExtra(
                    ProjectionModeDetector.detect(title, listOf(videoUrl)),
                )
            return android.content.Intent(context, XrPlayerActivity::class.java).apply {
                putExtra("universalPluginId", pluginId)
                putExtra("universalItemId", itemId)
                putExtra("universalVideoUrl", videoUrl)
                putExtra("universalTitle", title)
                putExtra("stereoMode", stereoMode ?: "mono")
                putExtra("projection", resolvedProjection)
            }
        }

        fun createIntentForItem(
            context: android.content.Context,
            item: SpatialFinItem,
            startFromBeginning: Boolean = false,
            splitAvVideoRole: Boolean = false,
            holdAtStart: Boolean = false,
            mediaSourceIndex: Int? = null,
            audioStreamIndex: Int? = null,
        ): android.content.Intent? {
            val itemKind =
                when (item) {
                    is SpatialFinMovie -> "Movie"
                    is SpatialFinEpisode -> "Episode"
                    is SpatialFinSeason -> "Season"
                    is SpatialFinShow -> "Series"
                    else -> null
                } ?: return null

            return createIntent(
                context = context,
                itemId = item.id,
                itemKind = itemKind,
                startFromBeginning = startFromBeginning,
                mediaSourceIndex = mediaSourceIndex,
                audioStreamIndex = audioStreamIndex,
                splitAvVideoRole = splitAvVideoRole,
                holdAtStart = holdAtStart,
            )
        }
    }

    @OptIn(androidx.media3.common.util.UnstableApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        recordLaunchPhase("onCreate:start")

        // Crucial for Android XR: ensure DecorView is instantiated immediately.
        // Galaxy XR's platform extension (android.extensions.xr.node.Node.setIsRenderableAndAttached,
        // Node.java:561) invokes `window.peekDecorView().getWindowToken()` during the compositor's
        // initial window-leash transform callback. If the DecorView hasn't been instantiated yet,
        // peekDecorView() returns null and throws an unhandled NullPointerException on the binder
        // stub, causing the compositor transaction to fail and getSpatialState() to deadlock the
        // main thread indefinitely.
        enableEdgeToEdge()
        window.decorView

        // Enable wide color gamut for HDR support
        window.colorMode = android.content.pm.ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT

        // Ensure window is transparent so we can see the XR scene behind the UI
        window.setBackgroundDrawable(ColorDrawable(AndroidColor.TRANSPARENT))

        val extras = intent.extras
        val itemIdString = extras?.getString("itemId")
        val localMediaId = extras?.getLong("localMediaId")?.takeIf { it > 0L }
        val networkVideoId = extras?.getString("networkVideoId")
        val universalPluginId = extras?.getString("universalPluginId")
        val universalItemId = extras?.getString("universalItemId")
        val universalVideoUrl = extras?.getString("universalVideoUrl")
        val universalTitle = extras?.getString("universalTitle")
        val mediaUri = intent.data ?: extras?.getString("mediaUri")?.let { runCatching { Uri.parse(it) }.getOrNull() }
        val mediaTitle = extras?.getString("mediaTitle") ?: mediaUri?.let { VideoUriHelper.resolveDisplayName(this, it) }

        if (itemIdString == null && localMediaId == null && networkVideoId == null && universalVideoUrl == null && mediaUri == null) {
            Timber.w("Player launch rejected: missing itemId/localMediaId/networkVideoId/universalVideoUrl/mediaUri extras")
            finish()
            return
        }
        val itemId =
            itemIdString?.let { rawId ->
                runCatching { UUID.fromString(rawId) }
                    .onFailure { Timber.e(it, "Player launch rejected: invalid itemId=%s", rawId) }
                    .getOrNull()
            }
        if (itemIdString != null && itemId == null) {
            finish()
            return
        }
        val itemKind = extras?.getString("itemKind").orEmpty()
        val startFromBeginning = intent.getBooleanExtra("startFromBeginning", false)
        val mediaSourceIndex = if (intent.hasExtra("mediaSourceIndex")) intent.getIntExtra("mediaSourceIndex", -1).takeIf { it >= 0 } else null
        val audioStreamIndex = if (intent.hasExtra("audioStreamIndex")) intent.getIntExtra("audioStreamIndex", -1).takeIf { it >= 0 } else null
        val subtitleStreamIndex = if (intent.hasExtra("subtitleStreamIndex")) intent.getIntExtra("subtitleStreamIndex", -1).takeIf { it >= 0 } else null
        val subtitlesDisabled = intent.getBooleanExtra("subtitlesDisabled", false)
        val maxBitrate = if (intent.hasExtra("maxBitrate")) intent.getLongExtra("maxBitrate", 0L).takeIf { it > 0L } else null
        val openSyncPlayDialogOnStart = intent.getBooleanExtra("openSyncPlayDialogOnStart", false)
        launchedItemId = itemId
        launchedMaxBitrate = maxBitrate
        currentStereoMode = extras?.getString("stereoMode") ?: mediaTitle?.let { title ->
            when (StereoModeDetector.detect(title, null, listOf(title))) {
                StereoModeDetector.StereoMode.SIDE_BY_SIDE -> "sbs"
                StereoModeDetector.StereoMode.TOP_BOTTOM -> "top_bottom"
                StereoModeDetector.StereoMode.MULTIVIEW -> "multiview"
                else -> "mono"
            }
        } ?: "mono"
        currentProjection = extras?.getString("projection") ?: mediaTitle?.let { title ->
            ProjectionModeDetector.asExtra(ProjectionModeDetector.detect(title, listOf(title)))
        } ?: ProjectionModeDetector.PROJECTION_FLAT
        val immersiveProjection = isImmersiveProjection(currentProjection)
        // libass renders a flat ASS overlay panel that can't map onto a sphere/
        // hemisphere; immersive 180/360 falls back to Media3 subtitles, same as the
        // stereo modes. Treat both as "skip libass".
        val stereoPlayback =
            currentStereoMode == "sbs" || currentStereoMode == "top_bottom" ||
                currentStereoMode == "multiview" || immersiveProjection
        recordLaunchPhase("onCreate:inputs-validated")

        // Bind to main-process XrPlayerSessionService BEFORE Session.create(this).
        startSessionBinding()

        recordLaunchPhase("onCreate:before-viewmodel-preferences")
        val libassUsagePref = viewModel.appPreferences.getValue(viewModel.appPreferences.libassSubtitleUsage)
        val xrSubtitleSize = viewModel.appPreferences.getValue(viewModel.appPreferences.xrSubtitleSize)
        val libassFontLoader: (() -> List<Pair<String, ByteArray>>)? =
            itemId?.let {
                {
                    runCatching {
                        runBlocking { withTimeoutOrNull(15_000L) { fontsDeferred.await() } }
                    }.getOrNull().orEmpty()
                }
            }
        Timber.i(
            "subtitle: libassUsagePref=%s libassAvailable=%b stereoMode=%s",
            libassUsagePref,
            LibassRenderer.isAvailable(),
            currentStereoMode,
        )
        recordLaunchPhase("onCreate:subtitle-prefs-ready")

        if (!stereoPlayback) {
            // Initial dimensions are a placeholder — we resize() below as soon as
            // ExoPlayer reports the actual Format size via onVideoSizeChanged so
            // libass renders at the native video resolution (pixel-perfect cues).
            libassRenderer =
                runCatching { LibassRenderer(1920, 1080).apply { init() } }
                    .onFailure { Timber.w(it, "subtitle: failed to initialize LibassRenderer") }
                    .getOrNull()
        }
        if (stereoPlayback) {
            Timber.i("subtitle: stereo playback detected — skipping libass renderer registration")
        }

        // Replace PlayerViewModel's ExoPlayer with one that uses LibassTextRenderer
        val renderersFactory = object : DefaultRenderersFactory(this) {
            // Honour the audio-passthrough preference for every source, not just Jellyfin
            // streams: local, SMB/NFS and downloaded files run through the same sink.
            // AUTO returns null and keeps Media3's own route-derived sink.
            override fun buildAudioSink(
                context: android.content.Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink =
                AudioPassthroughSinks.buildOverride(
                    context = context,
                    appPreferences = viewModel.appPreferences,
                    enableFloatOutput = enableFloatOutput,
                    enableAudioTrackPlaybackParams = enableAudioTrackPlaybackParams,
                    audioTrackProvider = spatialAudioController,
                    syncController = viewModel.syncController,
                ) ?: checkNotNull(
                    super.buildAudioSink(
                        context,
                        enableFloatOutput,
                        enableAudioTrackPlaybackParams,
                    ),
                )

            override fun buildTextRenderers(
                context: android.content.Context,
                output: TextOutput,
                outputLooper: Looper,
                extensionRendererMode: Int,
                out: java.util.ArrayList<Renderer>
            ) {
                val renderer = libassRenderer
                if (renderer != null) {
                    // libass claims text tracks exclusively for the formats it supports.
                    // We add it first so it gets priority for ASS/SRT/VTT.
                    out.add(
                        LibassTextRenderer(
                            renderer,
                            onTrackInitialized = {},
                            fontLoader = libassFontLoader,
                            usagePref = libassUsagePref,
                            srtFontSize = xrSubtitleSize,
                        ).apply {
                            onSubtitleText = viewModel::recordAssistantSubtitleLine
                        }
                    )
                    Timber.i("subtitle: LibassTextRenderer registered (pref=%s)", libassUsagePref)
                }
                // Always add ExoPlayer's default renderers so we don't lose support for PGS,
                // TTML, tx3g, and other formats that libass doesn't handle.
                super.buildTextRenderers(context, output, outputLooper, extensionRendererMode, out)
                out.filterIsInstance<androidx.media3.exoplayer.text.TextRenderer>().forEach {
                    it.experimentalSetLegacyDecodingEnabled(true)
                    val index = out.indexOf(it)
                    if (index != -1) {
                        out[index] = dev.jdtech.jellyfin.player.core.FallbackTextRenderer(
                            delegate = it,
                            subtitleOffsetMsProvider = viewModel.syncController::currentSubtitleOffsetMs,
                        )
                    }
                }
            }
        }.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
         .setEnableDecoderFallback(true)
         .setMediaCodecSelector(SpatialMediaCodecSelector)

        // Jellyfin subtitles are sideloaded via MediaItem.SubtitleConfiguration using
        // per-stream delivery URLs (see PlaylistManager). Only those items drop embedded MKV
        // text tracks; local/network MKVs need embedded tracks because they have no sidecars.
        val encryptedDataSourceFactory =
            dev.jdtech.jellyfin.player.core.security.EncryptedLocalDataSourceFactory(
                context = this,
                delegate = androidx.media3.datasource.DefaultDataSource.Factory(
                    this,
                    dev.jdtech.jellyfin.player.core.external.PluginHttpDataSourceFactory.create(
                        allowNetworkProxyLoopback = true,
                    ),
                ),
                contentKeyManager = contentKeyManager,
                database = serverDatabase,
                usbObjectReader = usbObjectReader,
            )
        val mediaSourceFactory = SideloadedSubtitleMediaSourceFactory(
            dataSourceFactory = encryptedDataSourceFactory,
            parseSubtitlesDuringExtraction = stereoPlayback,
        )
        if (stereoPlayback) {
            Timber.i("subtitle: stereo playback — using Media3 subtitle parsing/transcoding for fallback renderer")
        } else {
            Timber.i("subtitle: subtitle transcoding disabled — raw ASS bytes will flow to LibassTextRenderer")
        }

        val trackSelector = DefaultTrackSelector(this)
        val audioAttributes = AudioAttributes.Builder()
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .setUsage(C.USAGE_MEDIA)
            .setSpatializationBehavior(C.SPATIALIZATION_BEHAVIOR_AUTO)
            .build()

        val player = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(mediaSourceFactory)
            .setAudioAttributes(audioAttributes, false)
            .setTrackSelector(trackSelector)
            .setSeekBackIncrementMs(viewModel.appPreferences.getValue(viewModel.appPreferences.playerSeekBackInc))
            .setSeekForwardIncrementMs(viewModel.appPreferences.getValue(viewModel.appPreferences.playerSeekForwardInc))
            .setPauseAtEndOfMediaItems(true)
            .build()
        
        Timber.d("XrPlayer: step 1 — calling replacePlayer (libassRenderer=%b)", libassRenderer != null)
        viewModel.replacePlayer(player)

        // If launched as the video master for a split-A/V session, expose the player to the
        // SplitAvController via the cross-process bridge. XrPlayerActivity runs in
        // `:xrplayer` while the controller lives in main; SplitAvVideoBridge alone is a
        // per-process singleton, so binding here would be invisible. Instead, we bind to
        // SplitAvBridgeService (main-process) via Messenger and push player state to it; the
        // service exposes a ProxyVideoMaster to the main-process bridge so the controller
        // sees a master and drives it via inbound Messenger commands.
        splitAvVideoMaster = intent.getBooleanExtra(EXTRA_SPLIT_AV_VIDEO_ROLE, false)
        splitAvHoldAtStart = intent.getBooleanExtra(SplitAvBridgeIpcMessage.EXTRA_SPLIT_AV_HOLD_AT_START, false)
        viewModel.splitAvAudioDisabled = splitAvVideoMaster
        if (splitAvVideoMaster) {
            splitAvPlayer = player
            val adapter = PlayerSplitAvAdapter(
                player = player,
                onStopFromMaster = { requestFinish("split-av-stop") },
                postToPlayer = { runOnUiThread(it) },
                onFoldBackToLocal = {
                    runOnUiThread {
                        viewModel.splitAvAudioDisabled = false
                        if (player.trackSelectionParameters.disabledTrackTypes.contains(androidx.media3.common.C.TRACK_TYPE_AUDIO)) {
                            player.trackSelectionParameters = player.trackSelectionParameters
                                .buildUpon()
                                .setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_AUDIO, false)
                                .build()
                            Timber.i("split-A/V fold-back: re-enabled local audio track")
                        }
                    }
                },
                onSplitAvAudioDisabledChanged = { disabled ->
                    runOnUiThread {
                        viewModel.splitAvAudioDisabled = disabled
                    }
                },
            )
            splitAvAdapter = adapter

            // Keep C.TRACK_TYPE_AUDIO disabled on StandaloneMediaClock until foldBackToLocal()
            // so Atmos / TrueHD / DTS-HD decoders never initialize locally and audio stays owned
            // by the remote receiver / AVR.
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_AUDIO, true)
                .build()
            adapter.setAudioMuted(true)
            // IPC connect + 50 ms ticker are deferred until initialSessionVerified == true.
            Timber.i("XrPlayer: prepared split-A/V video master (holdAtStart=%b, awaiting session verification)", splitAvHoldAtStart)
        }

        // Match the libass render resolution to the actual video size. Without this
        // we render 1080p ASS cues and upscale them into the panel, which shows as
        // fuzzy edges on 4K content.
        if (libassRenderer != null) {
            player.addListener(
                object : androidx.media3.common.Player.Listener {
                    override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                        val w = videoSize.width
                        val h = videoSize.height
                        if (w > 0 && h > 0) {
                            Timber.i("subtitle: video size changed %dx%d — resizing libass renderer", w, h)
                            libassRenderer?.resize(w, h, w, h)
                        }
                    }
                }
            )
        }
        Timber.d("XrPlayer: step 2 — replacePlayer done")
        recordLaunchPhase("onCreate:player-replaced")

        // Initialize XR Session synchronously in onCreate(); requestFullSpace() is gated on
        // initialSessionVerified == true.
        Timber.d("XrPlayer: step 3 — calling Session.create")
        try {
            val result = Session.create(this)
            Timber.d("XrPlayer: step 4 — Session.create returned %s", result.javaClass.simpleName)
            if (result is SessionCreateSuccess) {
                xrSession = result.session
                recordLaunchPhase("onCreate:session-created")
            } else {
                recordLaunchPhase("onCreate:session-unavailable")
                Timber.w("XrPlayer: step 4 — Session.create returned non-success: %s", result)
            }
        } catch (e: Exception) {
            Timber.e(e, "XrPlayer: step 3 FAILED — Session.create threw exception")
        }

        Timber.d("XrPlayer: step 6 — calling setContent")
        recordLaunchPhase("onCreate:setContent")
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                val session = xrSession
                val verified = initialSessionVerified
                val dekReady by ephemeralDekReady
                val sessionState by sessionActivationCoordinator.sessionState.collectAsState()
                val isAuthenticated = sessionState.sessionMode == SessionMode.SERVER_AUTHENTICATED
                if (!verified) {
                    Box(modifier = Modifier.fillMaxSize())
                } else if (session != null) {
                    val splitAvActive = splitAvAdapter
                        ?.splitAvActive
                        ?.collectAsState()
                        ?.value
                        ?: splitAvVideoMaster
                    SpatialPlayerScreen(
                        viewModel = viewModel,
                        session = session,
                        initialStereoMode = currentStereoMode,
                        initialProjection = currentProjection,
                        itemId = itemId,
                        localMediaId = localMediaId,
                        networkVideoId = networkVideoId,
                        universalPluginId = universalPluginId,
                        universalItemId = universalItemId,
                        universalVideoUrl = universalVideoUrl,
                        universalTitle = universalTitle,
                        mediaUri = mediaUri,
                        mediaTitle = mediaTitle,
                        itemKind = itemKind,
                        startFromBeginning = startFromBeginning,
                        mediaSourceIndex = mediaSourceIndex,
                        maxBitrate = maxBitrate,
                        audioStreamIndex = audioStreamIndex,
                        subtitleStreamIndex = subtitleStreamIndex,
                        subtitlesDisabled = subtitlesDisabled,
                        openSyncPlayDialogOnStart = openSyncPlayDialogOnStart,
                        libassRenderer = libassRenderer,
                        onSearchQuery = { query ->
                            if (
                                !viewModel.isOfflineLocalPlayback &&
                                sessionActivationCoordinator.sessionState.value.sessionMode ==
                                    SessionMode.SERVER_AUTHENTICATED
                            ) {
                                repository.getSearchItems(query)
                            } else {
                                emptyList()
                            }
                        },
                        onLaunchSearchResult = { item ->
                            splitAvUnregisterReason = SplitAvBridgeIpcMessage.UNREGISTER_REASON_HANDOFF
                            createIntentForItem(
                                context = this,
                                item = item,
                                splitAvVideoRole = splitAvVideoMaster,
                                holdAtStart = splitAvHoldAtStart,
                            )?.let { launchIntent ->
                                XrPlayerSessionClient.notifyPendingLaunch(launchIntent)
                                startActivity(launchIntent)
                                requestFinish("launch-search-result")
                            }
                        },
                        telemetryStore = voiceTelemetryStore,
                        fcastController = fcastController,
                        onBackClick = {
                            splitAvUnregisterReason = SplitAvBridgeIpcMessage.UNREGISTER_REASON_USER_EXIT
                            requestFinish("xr-player-back")
                        },
                        splitAvVideoRole = splitAvActive,
                        splitAvHoldAtStart = splitAvHoldAtStart,
                        onEndSplitAvFromMaster = {
                            if (SplitAvTheaterBridge.snapshot.value?.active == true) {
                                SplitAvTheaterBridge.emitClientEvent(TheaterClientEvent.FoldBackRequested)
                            } else {
                                splitAvIpcClient?.requestEndFromMaster()
                            }
                        },
                        spatialAudioController = spatialAudioController,
                        ephemeralDekReady = dekReady,
                        isAuthenticated = isAuthenticated,
                    )
                } else {
                    // Fallback UI or close if session failed
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("XR Session not available", color = Color.White)
                        LaunchedEffect(Unit) {
                            delay(2000)
                            finish()
                        }
                    }
                }
            }
        }
    }

    private fun startSessionBinding() {
        bindTimeoutJob?.cancel()
        bindTimeoutJob = lifecycleScope.launch {
            delay(5_000L)
            if (!sessionRegistered && !isFinishing && !isDestroyed) {
                Timber.w("XrPlayerActivity: XrPlayerSessionService registration timed out (5s); failing closed")
                fontsDeferred.complete(emptyList())
                finish()
            }
        }
        XrPlayerSessionClient.attachIpcUsbObjectReader(ipcUsbObjectReader)
        val bound = XrPlayerSessionClient.bindAndRegister(this, sessionCallbacks)
        if (!bound && !isFinishing && !isDestroyed) {
            bindTimeoutJob?.cancel()
            bindTimeoutJob = null
            fontsDeferred.complete(emptyList())
            finish()
        }
    }

    private fun startSplitAvIfNeeded() {
        if (!splitAvVideoMaster) return
        if (!splitAvConnected.compareAndSet(false, true)) return
        val adapter = splitAvAdapter ?: return
        val player = splitAvPlayer ?: return
        val ipc = SplitAvBridgeIpcClient(applicationContext, adapter)
        splitAvIpcClient = ipc
        ipc.connect()
        splitAvStateTickerJob = lifecycleScope.launch {
            while (isActive) {
                ipc.pushState(
                    positionMs = player.currentPosition.coerceAtLeast(0L),
                    playing = player.playWhenReady,
                    videoTiming = adapter.renderedVideoTiming(),
                )
                delay(50L)
            }
        }
        splitAvSeekJob = lifecycleScope.launch {
            adapter.userSeeks.collect { positionMs -> ipc.pushUserSeek(positionMs) }
        }
        Timber.i("XrPlayer: bound as split-A/V video master (cross-process IPC)")
    }

    private fun startFontsPreloadIfEligible() {
        if (!fontsLoadStarted.compareAndSet(false, true)) return
        val id = launchedItemId
        val isAuth =
            sessionActivationCoordinator.sessionState.value.sessionMode == SessionMode.SERVER_AUTHENTICATED
        if (!initialSessionVerified || !isAuth || viewModel.isOfflineLocalPlayback || id == null) {
            fontsDeferred.complete(emptyList())
            return
        }
        val bitrate = launchedMaxBitrate
        lifecycleScope.launch(Dispatchers.IO) {
            var loaded: List<Pair<String, ByteArray>> = emptyList()
            try {
                loaded = runCatching { loadLibassFonts(id, bitrate) }
                    .onFailure { err -> Timber.w(err, "subtitle: preload embedded ASS fonts failed") }
                    .getOrDefault(emptyList())
            } finally {
                fontsDeferred.complete(loaded)
            }
        }
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val snapshot = SplitAvTheaterBridge.snapshot.value
        val isRecovering = snapshot?.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.RECOVERING ||
            snapshot?.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.RECOVERY_PROMPT
        if (snapshot != null && snapshot.active && !isRecovering && event.action == android.view.KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                android.view.KeyEvent.KEYCODE_VOLUME_UP,
                android.view.KeyEvent.KEYCODE_VOLUME_DOWN,
                android.view.KeyEvent.KEYCODE_VOLUME_MUTE -> {
                    when (snapshot.telemetry.volumeControl) {
                        "hardware_fixed" -> return false
                        "cec" -> {
                            val step = when (event.keyCode) {
                                android.view.KeyEvent.KEYCODE_VOLUME_UP -> "volume_up"
                                android.view.KeyEvent.KEYCODE_VOLUME_DOWN -> "volume_down"
                                else -> "mute_toggle"
                            }
                            SplitAvTheaterBridge.emitClientEvent(TheaterClientEvent.CecVolumeStep(step))
                            return true
                        }
                        else -> when (event.keyCode) {
                            android.view.KeyEvent.KEYCODE_VOLUME_UP -> {
                                val next = (snapshot.masterVolume + 0.02).coerceIn(0.0, 1.0)
                                SplitAvTheaterBridge.emitClientEvent(TheaterClientEvent.SetVolume(next, muted = false))
                                return true
                            }
                            android.view.KeyEvent.KEYCODE_VOLUME_DOWN -> {
                                val next = (snapshot.masterVolume - 0.02).coerceIn(0.0, 1.0)
                                SplitAvTheaterBridge.emitClientEvent(TheaterClientEvent.SetVolume(next, muted = false))
                                return true
                            }
                            android.view.KeyEvent.KEYCODE_VOLUME_MUTE -> {
                                SplitAvTheaterBridge.emitClientEvent(TheaterClientEvent.SetMuted(!snapshot.muted))
                                return true
                            }
                        }
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun maybeRestorePlayback() {
        if (!ephemeralDekReady.value) return
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        if (viewModel.forceClosed.value || isFinishing) return
        if (splitAvAdapter?.isHoldActive == true) return
        val player = viewModel.player
        if (player.playbackState == Player.STATE_IDLE && player.mediaItemCount > 0) {
            player.prepare()
        }
        player.playWhenReady = viewModel.playWhenReady
    }

    override fun onStart() {
        super.onStart()
        if (!sessionRegistered) {
            startSessionBinding()
        }
        if (ephemeralDekReady.value && mediaSession == null) {
            mediaSession = MediaSession.Builder(this, viewModel.player)
                .setId(mediaSessionId)
                .build()
        }
    }

    override fun onResume() {
        super.onResume()
        maybeRestorePlayback()
    }

    override fun onPause() {
        if (finishRequested) {
            recordLaunchPhase("exit:onPause")
        }
        Timber.d(
            "XrPlayerActivity onPause mediaId=%s posMs=%d state=%d finishRequested=%b isFinishing=%b",
            viewModel.player.currentMediaItem?.mediaId,
            viewModel.player.currentPosition,
            viewModel.player.playbackState,
            finishRequested,
            isFinishing,
        )
        super.onPause()
        viewModel.capturePlaybackSnapshot()
        if (isFinishing) {
            viewModel.prepareForProcessTermination()
        } else if (viewModel.appPreferences.isMainProcess) {
            viewModel.updatePlaybackProgress()
        }
        killProcessIfFinishing("onPause")
    }

    override fun onStop() {
        if (finishRequested) {
            recordLaunchPhase("exit:onStop")
        }
        Timber.d(
            "XrPlayerActivity onStop mediaId=%s posMs=%d state=%d isFinishing=%b finishRequested=%b",
            viewModel.player.currentMediaItem?.mediaId,
            viewModel.player.currentPosition,
            viewModel.player.playbackState,
            isFinishing,
            finishRequested,
        )
        super.onStop()
        viewModel.capturePlaybackSnapshot()
        sessionRegistered = false
        bindTimeoutJob?.cancel()
        bindTimeoutJob = null
        viewModel.cancelInFlightInitialization()
        lifecycleScope.launch { runCatching { fcastController.stopCast() } }
        if (isFinishing) {
            runCatching { networkStreamProxy.stop() }
        } else {
            runCatching { networkStreamProxy.setPaused(true) }
        }
        viewModel.playWhenReady = viewModel.player.playWhenReady
        viewModel.player.playWhenReady = false
        // Stop ExoPlayer BEFORE revoking the ephemeral DEK and releasing MediaSession so no
        // in-flight encrypted read observes a zeroed key.
        runCatching { viewModel.player.stop() }
        ephemeralDekReady.value = false
        contentKeyManager.lock()
        try {
            val returnOnFinish = viewModel.appPreferences.getValue(
                viewModel.appPreferences.xrReturnHomeSpaceAfterPlayback
            )
            // Only force a Home Space transition during an explicit exit flow or when a
            // finishing player should return home by preference. Let ordinary background
            // stops follow the XR runtime's own lifecycle to avoid teardown races.
            if (finishRequested || (isFinishing && returnOnFinish)) {
                requestHomeSpace("onStop")
            } else {
                Timber.d(
                    "XrPlayerActivity skipping home space request onStop isFinishing=%b finishRequested=%b returnOnFinish=%b",
                    isFinishing,
                    finishRequested,
                    returnOnFinish,
                )
            }
        } catch (e: Exception) {
            Timber.w(e, "Failed to request home space mode")
        }
        mediaSession?.release()
        mediaSession = null
        if (!isFinishing && !isChangingConfigurations) {
            val shouldFinish = XrPlayerSessionClient.unregisterAndUnbind(this, isFinishing = false)
            if (shouldFinish && !isFinishing && !isDestroyed) {
                finish()
            }
        }
        killProcessIfFinishing("onStop")
    }

    override fun onDestroy() {
        if (finishRequested) {
            recordLaunchPhase("exit:onDestroy")
        }
        Timber.d(
            "XrPlayerActivity onDestroy mediaId=%s posMs=%d state=%d error=%s finishRequested=%b",
            viewModel.player.currentMediaItem?.mediaId,
            viewModel.player.currentPosition,
            viewModel.player.playbackState,
            viewModel.player.playerError?.errorCodeName,
            finishRequested,
        )
        bindTimeoutJob?.cancel()
        bindTimeoutJob = null
        XrPlayerSessionClient.setPermissionPromptPending(false)
        fontsDeferred.complete(emptyList())
        runCatching { networkStreamProxy.stop() }
        lifecycleScope.launch { runCatching { fcastController.stopCast() } }
        // Tear down split-A/V plumbing.
        splitAvListener?.let {
            viewModel.player.removeListener(it)
        }
        splitAvListener = null
        splitAvStateTickerJob?.cancel()
        splitAvStateTickerJob = null
        splitAvSeekJob?.cancel()
        splitAvSeekJob = null
        splitAvIpcClient?.disconnect()
        splitAvIpcClient = null
        splitAvAdapter?.let { adapter ->
            SplitAvVideoBridge.unbind(adapter)
            adapter.release()
        }
        splitAvAdapter = null
        // Flush prefs + IPC and kill :xrplayer before super.onDestroy() if finishing.
        killProcessIfFinishing("onDestroy")
        XrPlayerSessionClient.unregisterAndUnbind(this, isFinishing = false)
        super.onDestroy()
        spatialAudioController.release()
        xrSession = null
        libassRenderer?.destroy()
        libassRenderer = null
        PlayerLaunchBreadcrumbs.clear(this)
    }

    private fun requestFinish(reason: String) {
        if (finishRequested || isFinishing) {
            Timber.d("XrPlayerActivity finish already requested reason=%s", reason)
            return
        }
        finishRequested = true
        recordLaunchPhase("exit:finish-requested:$reason")
        Timber.i(
            "XrPlayerActivity finish requested reason=%s mediaId=%s posMs=%d state=%d useLibass=%b",
            reason,
            viewModel.player.currentMediaItem?.mediaId,
            viewModel.player.currentPosition,
            viewModel.player.playbackState,
            libassRenderer != null,
        )
        viewModel.capturePlaybackSnapshot()
        // Do not force XR teardown before finish(). SpatialPlayerScreen.onDispose() already
        // detaches the SurfaceEntity, and preemptive home-space/surface work has proven
        // crash-prone on device during player shutdown.
        recordLaunchPhase("exit:finish-called:$reason")
        finish()
    }

    private fun recordLaunchPhase(phase: String) {
        PlayerLaunchBreadcrumbs.markPending(this, "XrPlayerActivity:$phase")
    }

    /**
     * Workaround for https://issuetracker.google.com/issues/503521336.
     * `SurfaceEntity.dispose()` leaks 2 per-eye `MaterialInstance`s of Filament's "Split
     * Engine Placeholder" material. When `Session.destroy()` runs at ON_DESTROY (via the
     * observer registered by `Session.create()`), `FMaterial::terminate` asserts and the
     * process SIGABRTs. We host this Activity in a `:xrplayer` process and end the process
     * ourselves before the lifecycle observer fires; any `startActivity()` queued before
     * `finish()` is honored by the system in a fresh `:xrplayer` instance.
     */
    private fun killProcessIfFinishing(stage: String) {
        if (!isFinishing) return
        runCatching { splitAvIpcClient?.disconnect(splitAvUnregisterReason) }
        splitAvIpcClient = null
        viewModel.prepareForProcessTermination()
        runCatching { viewModel.appPreferences.flushXrPlayerPrefsSync(500L) }
        runCatching { XrPlayerSessionClient.unregisterAndUnbind(this, isFinishing = true) }
        recordLaunchPhase("exit:kill-process:$stage")
        Timber.w("XrPlayerActivity killing :xrplayer process at %s to bypass Session.destroy SIGABRT", stage)
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    private fun requestHomeSpace(stage: String) {
        if (homeSpaceRequestIssued) {
            Timber.d("XrPlayerActivity home space already requested; skipping stage=%s", stage)
            return
        }
        homeSpaceRequestIssued = true
        runCatching {
            xrSession?.scene?.requestHomeSpace()
        }.onSuccess {
            recordLaunchPhase("exit:home-space-requested:$stage")
            Timber.d("XrPlayerActivity requested home space mode stage=%s", stage)
        }.onFailure { error ->
            homeSpaceRequestIssued = false
            Timber.w(error, "XrPlayerActivity failed to request home space mode stage=%s", stage)
        }
    }

    private suspend fun loadLibassFonts(
        itemId: UUID,
        maxBitrate: Long?,
    ): List<Pair<String, ByteArray>> {
        val sources = repository.getMediaSources(itemId, includePath = false, maxBitrate = maxBitrate)
        val fontAttachments = sources.flatMap { source ->
            source.mediaAttachments.map { attachment -> source to attachment }
        }.filter { (_, attachment) ->
            isFontAttachment(attachment.fileName, attachment.mimeType, attachment.codec)
        }
        Timber.i("subtitle: candidate embedded ASS fonts=%d itemId=%s", fontAttachments.size, itemId)
        val loadedFonts = fontAttachments.mapNotNull { (source, attachment) ->
            val fileName = attachment.fileName.ifBlank { "attachment-${source.id}-${attachment.index}" }
            repository.getMediaAttachment(itemId, source.id, attachment.index)?.let { bytes ->
                fileName to bytes
            }
        }
        Timber.i("subtitle: loaded embedded ASS fonts=%d itemId=%s", loadedFonts.size, itemId)
        return loadedFonts
    }

    private fun isFontAttachment(fileName: String, mimeType: String, codec: String): Boolean {
        val normalizedName = fileName.lowercase()
        val normalizedMime = mimeType.lowercase()
        val normalizedCodec = codec.lowercase()
        return normalizedMime.contains("font") ||
            normalizedMime.contains("truetype") ||
            normalizedMime.contains("opentype") ||
            normalizedName.endsWith(".ttf") ||
            normalizedName.endsWith(".otf") ||
            normalizedName.endsWith(".ttc") ||
            normalizedName.endsWith(".otc") ||
            normalizedCodec.contains("ttf") ||
            normalizedCodec.contains("otf")
    }
}
