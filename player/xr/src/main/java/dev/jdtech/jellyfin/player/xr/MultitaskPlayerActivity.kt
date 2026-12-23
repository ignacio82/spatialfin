package dev.jdtech.jellyfin.player.xr

import android.content.Context
import android.content.Intent
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import dev.jdtech.jellyfin.player.core.VideoUriHelper
import android.os.Bundle
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.rememberSliderState
import androidx.compose.runtime.Composable
import dev.jdtech.jellyfin.player.core.transcode.OnDeviceTranscodeState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.session.MediaSession
import androidx.media3.ui.PlayerView
import dagger.hilt.android.AndroidEntryPoint
import dev.jdtech.jellyfin.core.R as CoreR
import dev.jdtech.jellyfin.player.core.audio.AudioPassthroughSinks
import dev.jdtech.jellyfin.player.core.audio.SpatialMediaCodecSelector
import dev.jdtech.jellyfin.player.local.domain.getTrackNames
import dev.jdtech.jellyfin.player.local.domain.serverSideAudioTracks
import dev.jdtech.jellyfin.player.local.presentation.PlayerViewModel
import dev.jdtech.jellyfin.player.local.R as LocalR
import java.util.UUID
import dev.jdtech.jellyfin.player.core.preload.PlaybackPreloadCoordinator
import javax.inject.Inject
import kotlinx.coroutines.delay

@androidx.annotation.OptIn(
    androidx.media3.common.util.UnstableApi::class,
    androidx.media3.common.util.ExperimentalApi::class,
)
@AndroidEntryPoint
class MultitaskPlayerActivity : AppCompatActivity() {

    @Inject lateinit var preloadCoordinator: PlaybackPreloadCoordinator
    @Inject lateinit var contentKeyManager: dev.jdtech.jellyfin.security.ContentKeyManager
    @Inject lateinit var usbObjectReader: dev.jdtech.jellyfin.usb.UsbObjectReader
    @Inject lateinit var serverDatabase: dev.jdtech.jellyfin.database.ServerDatabaseDao
    @Inject lateinit var appLockObserver: dev.spatialfin.unified.applock.AppLockObserver

    private val viewModel: PlayerViewModel by viewModels()
    private var mediaSession: MediaSession? = null

    companion object {
        fun createIntent(
            context: Context,
            itemId: UUID,
            itemKind: String,
            startFromBeginning: Boolean = false,
            mediaSourceIndex: Int? = null,
            audioStreamIndex: Int? = null,
            subtitleStreamIndex: Int? = null,
            subtitlesDisabled: Boolean = false,
            maxBitrate: Long? = null,
        ): Intent {
            return Intent(context, MultitaskPlayerActivity::class.java).apply {
                putExtra("itemId", itemId.toString())
                putExtra("itemKind", itemKind)
                putExtra("startFromBeginning", startFromBeginning)
                mediaSourceIndex?.let { putExtra("mediaSourceIndex", it) }
                audioStreamIndex?.let { putExtra("audioStreamIndex", it) }
                subtitleStreamIndex?.let { putExtra("subtitleStreamIndex", it) }
                if (subtitlesDisabled) putExtra("subtitlesDisabled", true)
                maxBitrate?.let { putExtra("maxBitrate", it) }
            }
        }
        
        fun createIntentForLocalMedia(
            context: Context,
            mediaStoreId: Long,
            startFromBeginning: Boolean = false,
        ): Intent {
            return Intent(context, MultitaskPlayerActivity::class.java).apply {
                putExtra("localMediaId", mediaStoreId)
                putExtra("startFromBeginning", startFromBeginning)
            }
        }

        fun createIntentForNetworkMedia(
            context: Context,
            networkVideoId: String,
            startFromBeginning: Boolean = false,
        ): Intent {
            return Intent(context, MultitaskPlayerActivity::class.java).apply {
                putExtra("networkVideoId", networkVideoId)
                putExtra("startFromBeginning", startFromBeginning)
            }
        }

        fun createIntentForUri(
            context: Context,
            uri: Uri,
            title: String? = null,
            startFromBeginning: Boolean = false,
        ): Intent {
            return Intent(context, MultitaskPlayerActivity::class.java).apply {
                data = uri
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                putExtra("mediaUri", uri.toString())
                title?.let { putExtra("mediaTitle", it) }
                putExtra("startFromBeginning", startFromBeginning)
            }
        }

        fun createIntentForUniversalMedia(
            context: Context,
            pluginId: String,
            itemId: String,
            videoUrl: String,
            title: String,
            playbackSessionId: String? = null,
            isDrmProtected: Boolean = false,
            isAudioOnly: Boolean = false,
        ): Intent {
            return Intent(context, MultitaskPlayerActivity::class.java).apply {
                putExtra("universalPluginId", pluginId)
                putExtra("universalItemId", itemId)
                putExtra("universalVideoUrl", videoUrl)
                putExtra("universalTitle", title)
                playbackSessionId?.let { putExtra("universalPlaybackSessionId", it) }
                if (isDrmProtected) putExtra("universalIsDrmProtected", true)
                if (isAudioOnly) putExtra("universalIsAudioOnly", true)
            }
        }

        fun createIntentForItem(
            context: Context,
            item: dev.jdtech.jellyfin.models.SpatialFinItem,
            startFromBeginning: Boolean = false,
        ): Intent? {
            val itemKind =
                when (item) {
                    is dev.jdtech.jellyfin.models.SpatialFinMovie -> "Movie"
                    is dev.jdtech.jellyfin.models.SpatialFinEpisode -> "Episode"
                    is dev.jdtech.jellyfin.models.SpatialFinSeason -> "Season"
                    is dev.jdtech.jellyfin.models.SpatialFinShow -> "Series"
                    else -> null
                } ?: return null

            return createIntent(
                context = context,
                itemId = item.id,
                itemKind = itemKind,
                startFromBeginning = startFromBeginning,
            )
        }
    }

    @OptIn(androidx.media3.common.util.UnstableApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        window.decorView

        if (appLockObserver.lockState.value == dev.spatialfin.unified.applock.AppLockManager.LockState.LOCKED) {
            finish()
            return
        }

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setBackgroundDrawable(ColorDrawable(android.graphics.Color.BLACK))
        // Enable wide color gamut for HDR support
        window.colorMode = android.content.pm.ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT

        val itemIdString = intent.extras?.getString("itemId")
        val localMediaId = intent.extras?.getLong("localMediaId")?.takeIf { it > 0L }
        val networkVideoId = intent.extras?.getString("networkVideoId")
        val universalPluginId = intent.extras?.getString("universalPluginId")
        val universalItemId = intent.extras?.getString("universalItemId")
        val universalVideoUrl = intent.extras?.getString("universalVideoUrl")
        val universalTitle = intent.extras?.getString("universalTitle")
        val universalPlaybackSessionId = intent.extras?.getString("universalPlaybackSessionId")
        val universalIsDrmProtected = intent.getBooleanExtra("universalIsDrmProtected", false)
        if (universalIsDrmProtected) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        val mediaUri = intent.data ?: intent.extras?.getString("mediaUri")?.let { runCatching { Uri.parse(it) }.getOrNull() }
        val mediaTitle = intent.extras?.getString("mediaTitle") ?: mediaUri?.let { VideoUriHelper.resolveDisplayName(this, it) }

        if (itemIdString == null && localMediaId == null && networkVideoId == null && universalVideoUrl == null && mediaUri == null) {
            finish()
            return
        }
        
        val itemId = itemIdString?.let(UUID::fromString)
        val itemKind = intent.extras?.getString("itemKind") ?: ""
        val startFromBeginning = intent.getBooleanExtra("startFromBeginning", false)
        val mediaSourceIndex = if (intent.hasExtra("mediaSourceIndex")) intent.getIntExtra("mediaSourceIndex", -1).takeIf { it >= 0 } else null
        val audioStreamIndex = if (intent.hasExtra("audioStreamIndex")) intent.getIntExtra("audioStreamIndex", -1).takeIf { it >= 0 } else null
        val subtitleStreamIndex = if (intent.hasExtra("subtitleStreamIndex")) intent.getIntExtra("subtitleStreamIndex", -1).takeIf { it >= 0 } else null
        val subtitlesDisabled = intent.getBooleanExtra("subtitlesDisabled", false)
        val maxBitrate = if (intent.hasExtra("maxBitrate")) intent.getLongExtra("maxBitrate", 0L).takeIf { it > 0L } else null

        val audioAttributes = AudioAttributes.Builder()
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .setUsage(C.USAGE_MEDIA)
            .build()

        // Default renderers except for the audio sink, which honours the passthrough
        // preference like every other player. AUTO (the default) returns null and leaves
        // Media3's own sink in place, so this is behaviour-neutral unless the user opts in.
        //
        // EXTENSION_RENDERER_MODE_ON matches the other four players. This Activity previously
        // passed no factory at all, so it silently ran with the default MODE_OFF and was the
        // one player that could not use the bundled FFmpeg audio decoders — which the device
        // profile now advertises to the server. Extension renderers are appended after the
        // platform ones, so MediaCodec still wins wherever it can.
        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink =
                AudioPassthroughSinks.buildOverride(
                    context = context,
                    appPreferences = viewModel.appPreferences,
                    enableFloatOutput = enableFloatOutput,
                    enableAudioTrackPlaybackParams = enableAudioTrackPlaybackParams,
                    syncController = viewModel.syncController,
                ) ?: checkNotNull(
                    super.buildAudioSink(
                        context,
                        enableFloatOutput,
                        enableAudioTrackPlaybackParams,
                    ),
                )

            override fun buildTextRenderers(
                context: Context,
                output: androidx.media3.exoplayer.text.TextOutput,
                outputLooper: android.os.Looper,
                extensionRendererMode: Int,
                out: java.util.ArrayList<androidx.media3.exoplayer.Renderer>,
            ) {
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
        val mediaSourceFactory =
            dev.jdtech.jellyfin.player.core.extractor.mkv.SideloadedSubtitleMediaSourceFactory(
                dataSourceFactory = encryptedDataSourceFactory,
                parseSubtitlesDuringExtraction = true,
                stripEmbeddedSubtitlesWhenSideloaded = false,
            )

        val player = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(mediaSourceFactory)
            .setAudioAttributes(audioAttributes, true)
            .setSeekBackIncrementMs(viewModel.appPreferences.getValue(viewModel.appPreferences.playerSeekBackInc))
            .setSeekForwardIncrementMs(viewModel.appPreferences.getValue(viewModel.appPreferences.playerSeekForwardInc))
            .setPauseAtEndOfMediaItems(true)
            .build()

        viewModel.replacePlayer(player)
        
        if (mediaUri != null) {
            viewModel.initializeUriPlayer(mediaUri, mediaTitle, startFromBeginning)
        } else if (localMediaId != null) {
            viewModel.initializeLocalPlayer(localMediaId, startFromBeginning)
        } else if (networkVideoId != null) {
            viewModel.initializeNetworkPlayer(networkVideoId, startFromBeginning)
        } else if (itemId != null) {
            viewModel.initializePlayer(
                itemId = itemId,
                itemKind = itemKind,
                startFromBeginning = startFromBeginning,
                mediaSourceIndex = mediaSourceIndex,
                maxBitrate = maxBitrate,
                audioStreamIndex = audioStreamIndex,
                subtitleStreamIndex = subtitleStreamIndex,
                subtitlesDisabled = subtitlesDisabled,
            )
        } else if (universalVideoUrl != null && universalItemId != null && universalPluginId != null) {
            viewModel.initializePlayerForUniversal(
                pluginId = universalPluginId,
                itemId = universalItemId,
                videoUrl = universalVideoUrl,
                title = universalTitle ?: "External Video",
                playbackSessionId = universalPlaybackSessionId,
            )
        }

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                LaunchedEffect(Unit) {
                    if (viewModel.forceClosed.value) {
                        finish()
                        return@LaunchedEffect
                    }
                    viewModel.forceClosed.collect { closed ->
                        if (closed) finish()
                    }
                }
                LaunchedEffect(Unit) {
                    viewModel.eventsChannelFlow.collect { event ->
                        when (event) {
                            is dev.jdtech.jellyfin.player.local.presentation.PlayerEvents.ForceClose,
                            is dev.jdtech.jellyfin.player.local.presentation.PlayerEvents.NavigateBack,
                            -> finish()
                            is dev.jdtech.jellyfin.player.local.presentation.PlayerEvents.IsPlayingChanged -> Unit
                            is dev.jdtech.jellyfin.player.local.presentation.PlayerEvents.RelaunchUniversalForDrmChange -> {
                                val p = event.prepared
                                startActivity(
                                    createIntentForUniversalMedia(
                                        context = this@MultitaskPlayerActivity,
                                        pluginId = p.pluginId,
                                        itemId = p.playbackSessionId,
                                        videoUrl = p.videoUrl,
                                        title = p.title,
                                        playbackSessionId = p.playbackSessionId,
                                        isDrmProtected = p.isDrmProtected,
                                        isAudioOnly = p.isAudioOnly,
                                    ),
                                )
                                finish()
                            }
                            is dev.jdtech.jellyfin.player.local.presentation.PlayerEvents.UniversalInteractionRequired -> finish()
                        }
                    }
                }

                Surface(modifier = Modifier.fillMaxSize(), color = Color.Black) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        val context = LocalContext.current
                        val playerView = remember { createPlayerView(context, player) }

                        DisposableEffect(Unit) {
                            onDispose {
                                playerView.player = null
                            }
                        }

                        AndroidView(
                            factory = { playerView },
                            modifier = Modifier.fillMaxSize()
                        )

                        MultitaskControllerOverlay(
                            player = player,
                            viewModel = viewModel,
                            onBackClick = { finish() }
                        )
                    }
                }
            }
        }
    }

    @OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun createPlayerView(context: Context, player: Player): PlayerView =
        PlayerView(context).apply {
            this.player = player
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            useController = false // Use custom controller
            setBackgroundColor(android.graphics.Color.BLACK)
            setEnableComposeSurfaceSyncWorkaround(true)
        }

    override fun onStart() {
        super.onStart()
        mediaSession?.release()
        mediaSession = MediaSession.Builder(this, viewModel.player).build()
    }

    override fun onResume() {
        super.onResume()
        viewModel.player.playWhenReady = viewModel.playWhenReady
    }

    override fun onPause() {
        super.onPause()
        viewModel.capturePlaybackSnapshot()
        if (isFinishing) {
            viewModel.prepareForProcessTermination()
        } else {
            viewModel.updatePlaybackProgress()
        }
    }

    override fun onStop() {
        super.onStop()
        viewModel.playWhenReady = viewModel.player.playWhenReady
        viewModel.player.playWhenReady = false
        mediaSession?.release()
        mediaSession = null
    }
}

@Composable
private fun MultitaskControllerOverlay(
    player: Player,
    viewModel: PlayerViewModel,
    onBackClick: () -> Unit,
) {
    var visible by remember { mutableStateOf(true) }
    var activeDialog by remember { mutableStateOf<String?>(null) }
    var statsForNerdsEnabled by remember { mutableStateOf(false) }
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val transcodeState by viewModel.onDeviceTranscodeState.collectAsStateWithLifecycle()
    val subtitleOffsetMs by viewModel.subtitleOffsetMs.collectAsStateWithLifecycle()
    val audioOffsetMs by viewModel.audioOffsetMs.collectAsStateWithLifecycle()
    val statsSnapshot = rememberPlaybackStatsSnapshot(
        enabled = statsForNerdsEnabled,
        player = player,
        viewModel = viewModel,
    )
    
    var currentPosition by remember { mutableLongStateOf(0L) }
    var duration by remember { mutableLongStateOf(0L) }
    var isPlaying by remember { mutableStateOf(player.isPlaying) }

    LaunchedEffect(player) {
        var tick = 0
        while (true) {
            currentPosition = player.currentPosition
            duration = player.duration.coerceAtLeast(0L)
            isPlaying = player.isPlaying
            if (isPlaying && tick % 2 == 0) {
                viewModel.updateCurrentSegment()
            }
            tick++
            delay(500L)
        }
    }

    LaunchedEffect(visible) {
        if (visible && isPlaying) {
            delay(5000L)
            visible = false
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = { visible = !visible }
            )
    ) {
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.4f))
            ) {
                // Top: Title
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onBackClick) {
                        Icon(painterResource(CoreR.drawable.ic_arrow_left), "Back", tint = Color.White)
                    }
                    Column(modifier = Modifier.padding(start = 8.dp).weight(1f)) {
                        Text(
                            text = uiState.currentItemTitle,
                            style = MaterialTheme.typography.titleMedium,
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        uiState.currentPlaybackInfoLabel?.let { label ->
                            Spacer(Modifier.height(2.dp))
                            dev.jdtech.jellyfin.core.presentation.components.MetadataPill {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color.White.copy(alpha = 0.9f),
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                    
                    IconButton(onClick = { activeDialog = "sync" }) {
                        Icon(
                            painterResource(CoreR.drawable.ic_arrow_down_up),
                            "A/V & Subtitle Sync",
                            tint = if (subtitleOffsetMs != 0L || audioOffsetMs != 0L) MaterialTheme.colorScheme.primary else Color.White,
                        )
                    }
                    IconButton(onClick = { statsForNerdsEnabled = !statsForNerdsEnabled }) {
                        Icon(
                            painterResource(CoreR.drawable.ic_info),
                            "Stats for Nerds",
                            tint = if (statsForNerdsEnabled) MaterialTheme.colorScheme.primary else Color.White,
                        )
                    }
                    IconButton(onClick = { activeDialog = "audio" }) {
                        Icon(painterResource(CoreR.drawable.ic_speaker), "Audio", tint = Color.White)
                    }
                    IconButton(onClick = { activeDialog = "subtitle" }) {
                        Icon(painterResource(CoreR.drawable.ic_closed_caption), "Subtitles", tint = Color.White)
                    }
                }

                // Middle: Play/Pause
                Row(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalArrangement = Arrangement.spacedBy(24.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = { player.seekBack() }, modifier = Modifier.size(48.dp)) {
                        Icon(painterResource(CoreR.drawable.ic_rewind), null, tint = Color.White, modifier = Modifier.size(32.dp))
                    }
                    
                    IconButton(
                        onClick = { if (isPlaying) player.pause() else player.play() },
                        modifier = Modifier.size(64.dp)
                    ) {
                        Icon(
                            painterResource(if (isPlaying) CoreR.drawable.ic_pause else CoreR.drawable.ic_play),
                            null,
                            tint = Color.White,
                            modifier = Modifier.size(48.dp)
                        )
                    }

                    IconButton(onClick = { player.seekForward() }, modifier = Modifier.size(48.dp)) {
                        Icon(painterResource(CoreR.drawable.ic_fast_forward), null, tint = Color.White, modifier = Modifier.size(32.dp))
                    }
                }

                // Bottom: Progress
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .padding(16.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(formatTime(currentPosition), color = Color.White, style = MaterialTheme.typography.labelMedium)
                        Text(formatTime(duration), color = Color.White, style = MaterialTheme.typography.labelMedium)
                    }
                    @kotlin.OptIn(ExperimentalMaterial3Api::class)
                    run {
                        val seekFraction = if (duration > 0) (currentPosition.toFloat() / duration.toFloat()).coerceIn(0f, 1f) else 0f
                        val seekSliderState = rememberSliderState(value = seekFraction)
                        if (!seekSliderState.isDragging) seekSliderState.value = seekFraction
                        Slider(
                            state = seekSliderState,
                            onValueChange = {
                                seekSliderState.value = it
                                player.seekTo((it * duration).toLong())
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        }

        if (statsSnapshot != null) {
            PlaybackStatsOverlay(
                snapshot = statsSnapshot,
                onClose = { statsForNerdsEnabled = false },
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(top = 72.dp, start = 16.dp),
            )
        }
    }

    if (activeDialog == "sync") {
        Dialog(onDismissRequest = { activeDialog = null }) {
            SyncOffsetDialogContent(
                subtitleOffsetMs = subtitleOffsetMs,
                audioOffsetMs = audioOffsetMs,
                onAdjustSubtitleOffsetMs = { viewModel.adjustSubtitleOffsetMs(it) },
                onResetSubtitleOffset = { viewModel.setSubtitleOffsetMs(0L) },
                onAdjustAudioOffsetMs = { viewModel.adjustAudioOffsetMs(it) },
                onResetAudioOffset = { viewModel.setAudioOffsetMs(0L) },
                onDismiss = { activeDialog = null },
                showPassthroughControls = false,
            )
        }
    }

    if (activeDialog == "audio") {
        Dialog(onDismissRequest = { activeDialog = null }) {
            TrackSelectionDialogContent(
                title = stringResource(LocalR.string.select_audio_track),
                player = player,
                trackType = C.TRACK_TYPE_AUDIO,
                onTrackSelected = { index -> viewModel.switchToTrack(C.TRACK_TYPE_AUDIO, index) },
                onDismiss = { activeDialog = null },
                mediaStreams = uiState.currentMediaStreams,
                activeAudioStreamIndex = uiState.currentAudioStreamIndex,
                onAudioStreamSelected = { streamIndex -> viewModel.changeAudioStream(streamIndex) },
            )
        }
    }
    if (activeDialog == "subtitle") {
        Dialog(onDismissRequest = { activeDialog = null }) {
            TrackSelectionDialogContent(
                title = stringResource(LocalR.string.select_subtitle_track),
                player = player,
                trackType = C.TRACK_TYPE_TEXT,
                onTrackSelected = { index -> viewModel.switchToTrack(C.TRACK_TYPE_TEXT, index) },
                onDismiss = { activeDialog = null },
                mediaStreams = uiState.currentMediaStreams,
            )
        }
    }

    // Playback failure surface (e.g. an 8K stream a 4K decoder can't handle):
    // without it the multitask panel would stay black. Dismissing exits.
    uiState.playbackError?.let { error ->
        Dialog(onDismissRequest = { viewModel.dismissPlaybackError(); onBackClick() }) {
            Surface(shape = RoundedCornerShape(16.dp), color = Color(0xFF1C1C1E)) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = stringResource(LocalR.string.player_error_title),
                        style = MaterialTheme.typography.titleLarge,
                        color = Color.White,
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = error.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White.copy(alpha = 0.85f),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    )
                    Spacer(Modifier.height(20.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (error.canTranscodeOffline) {
                            Button(onClick = { viewModel.transcodeCurrentItemForOffline() }) {
                                Text("Transcode for Offline")
                            }
                        }
                        Button(onClick = { viewModel.dismissPlaybackError(); onBackClick() }) {
                            Text(stringResource(CoreR.string.close))
                        }
                    }
                }
            }
        }
    }

    (transcodeState as? OnDeviceTranscodeState.InProgress)?.let { inProgress ->
        Dialog(onDismissRequest = { viewModel.cancelOnDeviceTranscode() }) {
            Surface(shape = RoundedCornerShape(16.dp), color = Color(0xFF1C1C1E)) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = "Transcoding for Offline Playback",
                        style = MaterialTheme.typography.titleLarge,
                        color = Color.White,
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = inProgress.title.orEmpty(),
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White.copy(alpha = 0.85f),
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
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White.copy(alpha = 0.7f),
                    )
                    Spacer(Modifier.height(20.dp))
                    Button(onClick = { viewModel.cancelOnDeviceTranscode() }) {
                        Text(stringResource(CoreR.string.cancel))
                    }
                }
            }
        }
    }
}

@Composable
private fun TrackSelectionDialogContent(
    title: String,
    player: Player,
    trackType: @C.TrackType Int,
    onTrackSelected: (Int) -> Unit,
    onDismiss: () -> Unit,
    onSearchSubtitles: (() -> Unit)? = null,
    mediaStreams: List<dev.jdtech.jellyfin.models.SpatialFinMediaStream> = emptyList(),
    activeAudioStreamIndex: Int? = null,
    onAudioStreamSelected: ((Int) -> Unit)? = null,
) {
    var trackGroups by remember(player, trackType) {
        mutableStateOf(player.currentTracks.groups.filter { it.type == trackType && (trackType == C.TRACK_TYPE_TEXT || it.isSupported) })
    }
    DisposableEffect(player, trackType) {
        val listener = object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) {
                trackGroups = tracks.groups.filter { it.type == trackType && (trackType == C.TRACK_TYPE_TEXT || it.isSupported) }
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }
    // See serverSideAudioTracks: a transcode delivers a single audio track, so
    // switching language means re-requesting the stream from Jellyfin.
    val serverAudioTracks = remember(trackGroups, mediaStreams, activeAudioStreamIndex, trackType) {
        if (trackType != C.TRACK_TYPE_AUDIO || onAudioStreamSelected == null) {
            emptyList()
        } else {
            serverSideAudioTracks(trackGroups, mediaStreams, activeAudioStreamIndex)
        }
    }
    val trackNames = trackGroups.getTrackNames(mediaStreams)
    val selectedIndex = trackGroups.indexOfFirst { it.isSelected }

    Surface(
        modifier = Modifier
            .width(400.dp)
            .heightIn(max = 450.dp),
        shape = RoundedCornerShape(24.dp),
        color = Color(0xFF1C1C1C),
        tonalElevation = 8.dp,
    ) {
        Column(modifier = Modifier.padding(24.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge, color = Color.White, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(16.dp))
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
            ) {
                if (serverAudioTracks.isNotEmpty()) {
                    serverAudioTracks.forEach { track ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onAudioStreamSelected?.invoke(track.streamIndex); onDismiss() }
                                .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = track.isSelected,
                                onClick = { onAudioStreamSelected?.invoke(track.streamIndex); onDismiss() },
                            )
                            Spacer(Modifier.width(12.dp))
                            Text(
                                track.label,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodyLarge,
                            )
                        }
                    }
                } else {
                    // Audio always has a track playing; "None" only makes sense
                    // for subtitles.
                    if (trackType == C.TRACK_TYPE_TEXT) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onTrackSelected(-1); onDismiss() }
                                .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = selectedIndex == -1,
                                onClick = { onTrackSelected(-1); onDismiss() },
                            )
                            Spacer(Modifier.width(12.dp))
                            Text(stringResource(LocalR.string.none), color = Color.White, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                    trackNames.forEachIndexed { index, name ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onTrackSelected(index); onDismiss() }
                                .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = index == selectedIndex,
                                onClick = { onTrackSelected(index); onDismiss() },
                            )
                            Spacer(Modifier.width(12.dp))
                            Text(
                                name,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodyLarge,
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                if (trackType == C.TRACK_TYPE_TEXT && onSearchSubtitles != null) {
                    TextButton(onClick = {
                        onDismiss()
                        onSearchSubtitles()
                    }) {
                        Text("SEARCH SUBTITLES", color = MaterialTheme.colorScheme.primary)
                    }
                } else {
                    Spacer(Modifier.weight(1f))
                }
                TextButton(onClick = onDismiss) {
                    Text("CLOSE", color = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}

// formatTime moved to PlayerTrackUtils.kt (shared across XR player screens).
