package dev.jdtech.jellyfin.player.tv

import android.Manifest
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Looper
import android.util.Rational
import android.view.KeyEvent as AndroidKeyEvent
import dev.jdtech.jellyfin.player.core.transcode.OnDeviceTranscodeState
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.lazy.items
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import com.skydoves.compose.stability.runtime.TraceRecomposition
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.painterResource
import dev.jdtech.jellyfin.core.R as CoreR
import dev.jdtech.jellyfin.player.core.audio.AudioPassthroughSinks
import dev.jdtech.jellyfin.player.core.audio.SpatialMediaCodecSelector
import dev.jdtech.jellyfin.player.session.voice.ActivePlayerSessionHolder
import dev.jdtech.jellyfin.player.local.R as LocalR
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.layout.ContentScale
import androidx.core.content.ContextCompat
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.session.MediaSession
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import android.net.Uri
import dagger.hilt.android.AndroidEntryPoint
import dev.jdtech.jellyfin.deeplink.PlayDeepLink
import dev.jdtech.jellyfin.player.core.VideoUriHelper
import dev.jdtech.jellyfin.models.SpatialFinEpisode
import dev.jdtech.jellyfin.models.SpatialFinItem
import dev.jdtech.jellyfin.models.SpatialFinMovie
import dev.jdtech.jellyfin.models.SpatialFinSegmentType
import dev.jdtech.jellyfin.models.SpatialFinSource
import dev.jdtech.jellyfin.player.core.subtitles.AssFontCoordinator
import dev.jdtech.jellyfin.player.core.subtitles.AssFontDiskCache
import dev.jdtech.jellyfin.player.core.subtitles.LibassRenderer
import dev.jdtech.jellyfin.player.core.subtitles.LibassSubtitleHelper
import dev.jdtech.jellyfin.player.core.subtitles.MatroskaAttachmentExtractor
import dev.jdtech.jellyfin.player.core.subtitles.SubtitleRendererFactory
import dev.jdtech.jellyfin.player.core.subtitles.SubtitleStyleConfig
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import dev.jdtech.jellyfin.player.xr.ProgressSection
import dev.jdtech.jellyfin.player.core.domain.models.PlayerChapter
import dev.jdtech.jellyfin.player.core.domain.models.PlayerItem
import dev.jdtech.jellyfin.player.core.splitav.PlayerSplitAvAdapter
import dev.jdtech.jellyfin.player.core.splitav.SplitAvBridgeIpcMessage
import dev.jdtech.jellyfin.player.core.splitav.SplitAvTheaterBridge
import dev.jdtech.jellyfin.player.core.splitav.SplitAvVideoBridge
import dev.jdtech.jellyfin.player.core.splitav.TheaterClientEvent
import dev.jdtech.jellyfin.player.core.splitav.TheaterHudHelpers
import dev.jdtech.jellyfin.player.core.splitav.TheaterSessionSnapshot
import dev.jdtech.jellyfin.player.local.domain.getTrackNames
import dev.jdtech.jellyfin.player.local.domain.serverSideAudioTracks
import dev.jdtech.jellyfin.player.local.presentation.PlayerEvents
import dev.jdtech.jellyfin.player.local.presentation.PlayerViewModel
import dev.jdtech.jellyfin.settings.presentation.enums.QualityOption
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.lifecycle.lifecycleScope
import timber.log.Timber
import java.util.ArrayList
import java.util.UUID

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@AndroidEntryPoint
class TvPlayerActivity : AppCompatActivity() {
    @javax.inject.Inject lateinit var serverDatabase: dev.jdtech.jellyfin.database.ServerDatabaseDao
    @javax.inject.Inject lateinit var contentKeyManager: dev.jdtech.jellyfin.security.ContentKeyManager
    @javax.inject.Inject lateinit var usbObjectReader: dev.jdtech.jellyfin.usb.UsbObjectReader
    @javax.inject.Inject lateinit var appLockObserver: dev.spatialfin.unified.applock.AppLockObserver
    @javax.inject.Inject lateinit var localSyncSessionManager: dev.spatialfin.localsync.service.LocalSyncSessionManager
    companion object {
        private const val EXTRA_ITEM_ID = "itemId"
        private const val EXTRA_ITEM_KIND = "itemKind"
        private const val EXTRA_START_FROM_BEGINNING = "startFromBeginning"
        private const val EXTRA_LOCAL_MEDIA_ID = "localMediaId"
        private const val EXTRA_NETWORK_VIDEO_ID = "networkVideoId"
        private const val EXTRA_UNIVERSAL_PLUGIN_ID = "universalPluginId"
        private const val EXTRA_UNIVERSAL_ITEM_ID = "universalItemId"
        private const val EXTRA_UNIVERSAL_VIDEO_URL = "universalVideoUrl"
        private const val EXTRA_UNIVERSAL_TITLE = "universalTitle"
        private const val EXTRA_MEDIA_SOURCE_INDEX = "mediaSourceIndex"
        private const val EXTRA_MAX_BITRATE = "maxBitrate"
        private const val EXTRA_TRAILER = "trailer"
        // Placeholder — TV player doesn't show the SyncPlay dialog yet. The
        // extra is threaded through so detail-screen SyncPlay buttons can flip
        // this on once the TV dialog lands.
        const val EXTRA_OPEN_SYNC_PLAY = "openSyncPlayDialog"
        const val EXTRA_AUDIO_STREAM_INDEX = "audioStreamIndex"
        const val EXTRA_SUBTITLE_STREAM_INDEX = "subtitleStreamIndex"
        const val EXTRA_SUBTITLES_DISABLED = "subtitlesDisabled"
        const val EXTRA_START_POSITION_MS = "startPositionMs"
        const val EXTRA_MEDIA_URI = "dev.spatialfin.extra.MEDIA_URI"
        const val EXTRA_MEDIA_TITLE = "dev.spatialfin.extra.MEDIA_TITLE"
        const val EXTRA_SPLIT_AV_VIDEO_ROLE = "splitAv.videoRole"
        const val EXTRA_LOCAL_SYNC_GUEST = "dev.spatialfin.extra.LOCAL_SYNC_GUEST"
        const val EXTRA_JOIN_SYNC_PLAY_GROUP_ID = "dev.spatialfin.extra.JOIN_SYNC_PLAY_GROUP_ID"

        fun createIntentForLocalSyncGuest(context: Context): Intent =
            Intent(context, TvPlayerActivity::class.java).apply {
                putExtra(EXTRA_LOCAL_SYNC_GUEST, true)
            }

        fun createIntentForSyncPlayGroup(context: Context, groupId: UUID): Intent =
            Intent(context, TvPlayerActivity::class.java).apply {
                putExtra(EXTRA_JOIN_SYNC_PLAY_GROUP_ID, groupId.toString())
            }

        fun createIntentForUri(
            context: Context,
            uri: Uri,
            title: String? = null,
            startFromBeginning: Boolean = false,
        ): Intent =
            Intent(context, TvPlayerActivity::class.java).apply {
                data = uri
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                putExtra(EXTRA_MEDIA_URI, uri.toString())
                title?.let { putExtra(EXTRA_MEDIA_TITLE, it) }
                putExtra(EXTRA_START_FROM_BEGINNING, startFromBeginning)
            }

        fun createIntent(
            context: Context,
            itemId: UUID,
            itemKind: String,
            startFromBeginning: Boolean = false,
            mediaSourceIndex: Int? = null,
            maxBitrate: Long? = null,
            openSyncPlayDialogOnStart: Boolean = false,
            watchTogetherMode: String? = null,
            startPositionMs: Long? = null,
            trailer: Boolean = false,
            audioStreamIndex: Int? = null,
            subtitleStreamIndex: Int? = null,
            subtitlesDisabled: Boolean = false,
            splitAvVideoRole: Boolean = false,
            holdAtStart: Boolean = false,
        ): Intent =
            Intent(context, TvPlayerActivity::class.java).apply {
                putExtra(EXTRA_ITEM_ID, itemId.toString())
                putExtra(EXTRA_ITEM_KIND, itemKind)
                putExtra(EXTRA_START_FROM_BEGINNING, startFromBeginning)
                mediaSourceIndex?.let { putExtra(EXTRA_MEDIA_SOURCE_INDEX, it) }
                maxBitrate?.let { putExtra(EXTRA_MAX_BITRATE, it) }
                if (openSyncPlayDialogOnStart) putExtra(EXTRA_OPEN_SYNC_PLAY, true)
                watchTogetherMode?.let {
                    putExtra(dev.spatialfin.localsync.service.WatchTogetherRoutingPolicy.EXTRA_WATCH_TOGETHER_MODE, it)
                }
                startPositionMs?.let { putExtra(EXTRA_START_POSITION_MS, it) }
                if (trailer) putExtra(EXTRA_TRAILER, true)
                audioStreamIndex?.let { putExtra(EXTRA_AUDIO_STREAM_INDEX, it) }
                subtitleStreamIndex?.let { putExtra(EXTRA_SUBTITLE_STREAM_INDEX, it) }
                if (subtitlesDisabled) putExtra(EXTRA_SUBTITLES_DISABLED, true)
                if (splitAvVideoRole) putExtra(EXTRA_SPLIT_AV_VIDEO_ROLE, true)
                if (holdAtStart) putExtra(SplitAvBridgeIpcMessage.EXTRA_SPLIT_AV_HOLD_AT_START, true)
            }

        fun createIntentForLocalMedia(
            context: Context,
            mediaStoreId: Long,
            startFromBeginning: Boolean = false,
            openSyncPlayDialogOnStart: Boolean = false,
            watchTogetherMode: String? = null,
        ): Intent =
            Intent(context, TvPlayerActivity::class.java).apply {
                putExtra(EXTRA_LOCAL_MEDIA_ID, mediaStoreId)
                putExtra(EXTRA_START_FROM_BEGINNING, startFromBeginning)
                if (openSyncPlayDialogOnStart) putExtra(EXTRA_OPEN_SYNC_PLAY, true)
                watchTogetherMode?.let {
                    putExtra(dev.spatialfin.localsync.service.WatchTogetherRoutingPolicy.EXTRA_WATCH_TOGETHER_MODE, it)
                }
            }

        fun createIntentForNetworkMedia(
            context: Context,
            networkVideoId: String,
            startFromBeginning: Boolean = false,
        ): Intent =
            Intent(context, TvPlayerActivity::class.java).apply {
                putExtra(EXTRA_NETWORK_VIDEO_ID, networkVideoId)
                putExtra(EXTRA_START_FROM_BEGINNING, startFromBeginning)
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
        ): Intent =
            Intent(context, TvPlayerActivity::class.java).apply {
                putExtra(EXTRA_UNIVERSAL_PLUGIN_ID, pluginId)
                putExtra(EXTRA_UNIVERSAL_ITEM_ID, itemId)
                putExtra(EXTRA_UNIVERSAL_VIDEO_URL, videoUrl)
                putExtra(EXTRA_UNIVERSAL_TITLE, title)
                playbackSessionId?.let { putExtra("universalPlaybackSessionId", it) }
                if (isDrmProtected) putExtra("universalIsDrmProtected", true)
                if (isAudioOnly) putExtra("universalIsAudioOnly", true)
            }

        fun createIntentForSpatialItem(
            context: Context,
            item: SpatialFinItem,
            startFromBeginning: Boolean = false,
            openSyncPlayDialogOnStart: Boolean = false,
            watchTogetherMode: String? = null,
            startPositionMs: Long? = null,
            trailer: Boolean = false,
            maxBitrate: Long? = null,
            mediaSourceIndex: Int? = null,
            audioStreamIndex: Int? = null,
            subtitleStreamIndex: Int? = null,
            subtitlesDisabled: Boolean = false,
            splitAvVideoRole: Boolean = false,
            holdAtStart: Boolean = false,
        ): Intent? =
            when (item) {
                is SpatialFinMovie ->
                    createIntent(
                        context = context,
                        itemId = item.id,
                        itemKind = "Movie",
                        startFromBeginning = startFromBeginning,
                        mediaSourceIndex = mediaSourceIndex,
                        openSyncPlayDialogOnStart = openSyncPlayDialogOnStart,
                        startPositionMs = startPositionMs,
                        trailer = trailer,
                        maxBitrate = maxBitrate,
                        audioStreamIndex = audioStreamIndex,
                        subtitleStreamIndex = subtitleStreamIndex,
                        subtitlesDisabled = subtitlesDisabled,
                        splitAvVideoRole = splitAvVideoRole,
                        holdAtStart = holdAtStart,
                    )
                is SpatialFinEpisode ->
                    createIntent(
                        context = context,
                        itemId = item.id,
                        itemKind = "Episode",
                        startFromBeginning = startFromBeginning,
                        mediaSourceIndex = mediaSourceIndex,
                        openSyncPlayDialogOnStart = openSyncPlayDialogOnStart,
                        startPositionMs = startPositionMs,
                        trailer = trailer,
                        maxBitrate = maxBitrate,
                        audioStreamIndex = audioStreamIndex,
                        subtitleStreamIndex = subtitleStreamIndex,
                        subtitlesDisabled = subtitlesDisabled,
                        splitAvVideoRole = splitAvVideoRole,
                        holdAtStart = holdAtStart,
                    )
                else -> null
            }
    }

    private val viewModel: PlayerViewModel by viewModels()
    private var mediaSession: MediaSession? = null
    private var libassRenderer: LibassRenderer? = null
    private var fontCoordinator: AssFontCoordinator? = null
    private var localMkvFontExtractor: MatroskaAttachmentExtractor? = null
    private var fontObserversJob: Job? = null
    private var splitAvAdapter: PlayerSplitAvAdapter? = null
    private var localSyncCoordinator: dev.jdtech.jellyfin.player.local.presentation.LocalSyncPlayerCoordinator? = null
    private var localSyncNoisyReceiver: android.content.BroadcastReceiver? = null
    private var displayManager: DisplayManager? = null
    private var displayListener: DisplayManager.DisplayListener? = null
    private val _theaterVolumeHud = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (appLockObserver.lockState.value == dev.spatialfin.unified.applock.AppLockManager.LockState.LOCKED) {
            finish()
            return
        }
        setIntent(intent)
        if (localSyncSessionManager.uiState.value.active || intent.getBooleanExtra(EXTRA_LOCAL_SYNC_GUEST, false)) {
            // Preserve live Watch Together session in-place without Activity recreation.
            return
        }
        recreate()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (appLockObserver.lockState.value == dev.spatialfin.unified.applock.AppLockManager.LockState.LOCKED) {
            finish()
            return
        }
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableEdgeToEdge()

        // ACTION_VIEW with a `spatialfin://play?id=...` URI lands here from the
        // TV Launcher's Watch Next cards (and, eventually, Global Search /
        // AppFunctions). Fold parsed fields into the same locals the explicit
        // `createIntent` path populates, so the rest of onCreate doesn't branch.
        val deepLink =
            if (Intent.ACTION_VIEW == intent.action) PlayDeepLink.parse(intent.data) else null

        val startFromBeginning = intent.getBooleanExtra(EXTRA_START_FROM_BEGINNING, false)
        val itemIdString = deepLink?.itemId?.toString() ?: intent.getStringExtra(EXTRA_ITEM_ID)
        val itemKind = deepLink?.kind ?: intent.getStringExtra(EXTRA_ITEM_KIND)
        val localMediaId = intent.getLongExtra(EXTRA_LOCAL_MEDIA_ID, 0L).takeIf { it > 0L }
        val networkVideoId = intent.getStringExtra(EXTRA_NETWORK_VIDEO_ID)
        val universalPluginId = intent.getStringExtra(EXTRA_UNIVERSAL_PLUGIN_ID)
        val universalItemId = intent.getStringExtra(EXTRA_UNIVERSAL_ITEM_ID)
        val universalVideoUrl = intent.getStringExtra(EXTRA_UNIVERSAL_VIDEO_URL)
        val universalTitle = intent.getStringExtra(EXTRA_UNIVERSAL_TITLE)
        val mediaUri = (if (deepLink == null) intent.data else null)
            ?: intent.getStringExtra(EXTRA_MEDIA_URI)?.let { runCatching { Uri.parse(it) }.getOrNull() }
        val mediaTitle = intent.getStringExtra(EXTRA_MEDIA_TITLE) ?: mediaUri?.let { VideoUriHelper.resolveDisplayName(this, it) }
        val mediaSourceIndex =
            if (intent.hasExtra(EXTRA_MEDIA_SOURCE_INDEX)) {
                intent.getIntExtra(EXTRA_MEDIA_SOURCE_INDEX, -1).takeIf { it >= 0 }
            } else {
                null
            }
        val maxBitrate =
            if (intent.hasExtra(EXTRA_MAX_BITRATE)) {
                intent.getLongExtra(EXTRA_MAX_BITRATE, 0L).takeIf { it > 0L }
            } else {
                null
            }
        val audioStreamIndex =
            if (intent.hasExtra(EXTRA_AUDIO_STREAM_INDEX)) {
                intent.getIntExtra(EXTRA_AUDIO_STREAM_INDEX, -1).takeIf { it >= 0 }
            } else {
                null
            }
        val subtitleStreamIndex =
            if (intent.hasExtra(EXTRA_SUBTITLE_STREAM_INDEX)) {
                intent.getIntExtra(EXTRA_SUBTITLE_STREAM_INDEX, -1).takeIf { it >= 0 }
            } else {
                null
            }
        val subtitlesDisabled = intent.getBooleanExtra(EXTRA_SUBTITLES_DISABLED, false)
        val isSplitAv = intent.getBooleanExtra(EXTRA_SPLIT_AV_VIDEO_ROLE, false)
        val holdAtStart = intent.getBooleanExtra(SplitAvBridgeIpcMessage.EXTRA_SPLIT_AV_HOLD_AT_START, false)
        viewModel.splitAvAudioDisabled = isSplitAv
        val startPositionMs =
            deepLink?.startPositionMs
                ?: if (intent.hasExtra(EXTRA_START_POSITION_MS)) {
                    intent.getLongExtra(EXTRA_START_POSITION_MS, 0L).takeIf { it > 0L }
                } else {
                    null
                }

        Timber.i(
            "TvPlayerActivity launch itemId=%s itemKind=%s localMediaId=%s networkVideoId=%s universalPluginId=%s universalItemId=%s startFromBeginning=%b mediaSourceIndex=%s maxBitrate=%s splitAv=%b holdAtStart=%b",
            itemIdString,
            itemKind,
            localMediaId,
            networkVideoId,
            universalPluginId,
            universalItemId,
            startFromBeginning,
            mediaSourceIndex,
            maxBitrate,
            isSplitAv,
            holdAtStart,
        )

        val isLocalSyncGuest = intent.getBooleanExtra(EXTRA_LOCAL_SYNC_GUEST, false) ||
            localSyncSessionManager.uiState.value.isGuest
        val joinSyncPlayGroupId = intent.getStringExtra(EXTRA_JOIN_SYNC_PLAY_GROUP_ID)
            ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        replacePlayerForTvSubtitles(isLocalSyncGuest = isLocalSyncGuest)
        startFontObservers()

        displayManager = getSystemService(DisplayManager::class.java)
        displayListener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                splitAvAdapter?.completeDisplayModeSwitch()
            }
        }.also { listener ->
            displayManager?.registerDisplayListener(listener, android.os.Handler(Looper.getMainLooper()))
        }

        when {
            isLocalSyncGuest -> {
                Timber.i("TvPlayerActivity: launching in Local Watch Together Guest mode")
            }
            joinSyncPlayGroupId != null -> {
                Timber.i("TvPlayerActivity: launching directly into Jellyfin SyncPlay group %s", joinSyncPlayGroupId)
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
            !networkVideoId.isNullOrBlank() -> {
                viewModel.initializeNetworkPlayer(
                    networkVideoId = networkVideoId,
                    startFromBeginning = startFromBeginning,
                )
            }
            !universalPluginId.isNullOrBlank() &&
                !universalItemId.isNullOrBlank() &&
                !universalVideoUrl.isNullOrBlank() -> {
                if (intent.getBooleanExtra("universalIsDrmProtected", false)) {
                    window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                }
                viewModel.initializePlayerForUniversal(
                    pluginId = universalPluginId,
                    itemId = universalItemId,
                    videoUrl = universalVideoUrl,
                    title = universalTitle ?: "Unknown",
                    playbackSessionId = intent.getStringExtra("universalPlaybackSessionId"),
                    activeLibass = libassRenderer != null,
                )
            }
            !itemIdString.isNullOrBlank() && !itemKind.isNullOrBlank() -> {
                val itemId = runCatching { UUID.fromString(itemIdString) }.getOrNull()
                if (itemId == null) {
                    finish()
                    return
                }
                viewModel.initializePlayer(
                    itemId = itemId,
                    itemKind = itemKind,
                    startFromBeginning = startFromBeginning,
                    mediaSourceIndex = mediaSourceIndex,
                    maxBitrate = maxBitrate,
                    autoPlay = !holdAtStart,
                    startPositionMs = startPositionMs,
                    audioStreamIndex = audioStreamIndex,
                    subtitleStreamIndex = subtitleStreamIndex,
                    subtitlesDisabled = subtitlesDisabled,
                )
            }
            else -> {
                finish()
                return
            }
        }

        updatePipParams()

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                var isPipMode by remember { mutableStateOf(false) }
                DisposableEffect(Unit) {
                    val listener = androidx.core.util.Consumer<androidx.core.app.PictureInPictureModeChangedInfo> { info ->
                        isPipMode = info.isInPictureInPictureMode
                    }
                    addOnPictureInPictureModeChangedListener(listener)
                    onDispose { removeOnPictureInPictureModeChangedListener(listener) }
                }
                TvPlayerScreen(
                    viewModel = viewModel,
                    libassRenderer = libassRenderer,
                    isPipMode = isPipMode,
                    localSyncSessionManager = localSyncSessionManager,
                    onStartLocalSyncLanHost = { startLocalSyncLanHostForCurrentItem() },
                    theaterVolumeHudFlow = _theaterVolumeHud,
                    onBeginDisplayModeSwitch = { splitAvAdapter?.beginDisplayModeSwitch(2_500L) },
                    onFoldBackToLocal = {
                        SplitAvTheaterBridge.emitClientEvent(TheaterClientEvent.FoldBackRequested)
                        splitAvAdapter?.foldBackToLocal()
                    },
                    onBackClick = { finish() },
                    onSelectQuality = { bitrate ->
                        val itemId = viewModel.uiState.value.currentItemId?.let(UUID::fromString)
                        val itemKindValue = viewModel.uiState.value.currentItemKind
                        if (itemId != null && !itemKindValue.isNullOrBlank()) {
                            viewModel.changeQuality(itemId, itemKindValue, bitrate)
                        }
                    },
                    onSelectSource = { sourceIndex ->
                        val itemId = viewModel.uiState.value.currentItemId?.let(UUID::fromString)
                        val itemKindValue = viewModel.uiState.value.currentItemKind
                        if (itemId != null && !itemKindValue.isNullOrBlank()) {
                            viewModel.changeSource(itemId, itemKindValue, sourceIndex)
                        }
                    },
                )
            }
        }
    }

    private fun updatePipParams() {
        val params = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(16, 9))
            .setAutoEnterEnabled(!localSyncSessionManager.uiState.value.active)
            .build()
        setPictureInPictureParams(params)
    }

    private fun startLocalSyncLanHostForCurrentItem() {
        val item = viewModel.currentPlayerItemFlow.value ?: return
        val uriString = viewModel.currentMediaUri?.toString() ?: item.mediaSourceUri
        if (uriString.isBlank()) return
        val mediaUri = Uri.parse(uriString)
        val ext = uriString.substringBefore('?').substringAfterLast('.', "mkv").lowercase()
        val mime = item.mimeType ?: "video/x-matroska"
        val streamLabels = item.mediaStreams.map { stream ->
            dev.spatialfin.localsync.protocol.HostedStreamLabel(
                index = stream.index ?: 0,
                type = stream.type.name,
                language = stream.language,
                title = stream.title,
                displayTitle = stream.displayTitle,
                codec = stream.codec,
            )
        }
        val externalSubs = item.externalSubtitles.map { sub ->
            val subExt = sub.uri.toString().substringBefore('?').substringAfterLast('.', "srt").lowercase()
            dev.spatialfin.localsync.hosting.HostedExternalSubtitleInput(
                uri = sub.uri,
                mimeType = sub.mimeType,
                fileExtension = subExt,
                language = sub.language,
                title = sub.title,
            )
        }
        val chapters = item.chapters.map { ch ->
            dev.spatialfin.localsync.protocol.HostedChapterRef(
                name = ch.name.orEmpty(),
                startPositionMs = ch.startPosition,
            )
        }
        lifecycleScope.launch {
            localSyncSessionManager.startHostSession(
                underlay = dev.spatialfin.localsync.protocol.LocalSyncUnderlay.LAN,
                formFactor = dev.spatialfin.localsync.protocol.LocalSyncFormFactor.TV,
                mediaUri = mediaUri,
                title = item.name,
                durationMs = viewModel.player.duration.takeIf { it > 0L } ?: item.runtimeMs,
                mimeType = mime,
                fileExtension = ext,
                encryptedAtRest = uriString.contains(".enc", ignoreCase = true),
                seriesName = item.seriesName,
                seasonNumber = item.parentIndexNumber,
                episodeNumber = item.indexNumber,
                mediaStreams = streamLabels,
                externalSubtitles = externalSubs,
                chapters = chapters,
                startPositionMs = viewModel.player.currentPosition.coerceAtLeast(0L),
            )
        }
    }

    override fun onStart() {
        super.onStart()
        mediaSession?.release()
        val sessionPlayer = localSyncCoordinator?.wrapMediaSessionPlayer(viewModel.player) ?: viewModel.player
        mediaSession = MediaSession.Builder(this, sessionPlayer).build()
        if (localSyncNoisyReceiver == null) {
            val receiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.action == android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY &&
                        localSyncSessionManager.uiState.value.active
                    ) {
                        localSyncCoordinator?.onInterruption(
                            dev.spatialfin.localsync.protocol.PauseReason.BT_NOISY,
                        )
                    }
                }
            }
            localSyncNoisyReceiver = receiver
            androidx.core.content.ContextCompat.registerReceiver(
                this,
                receiver,
                android.content.IntentFilter(android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }
    }

    override fun dispatchKeyEvent(event: AndroidKeyEvent): Boolean {
        val snapshot = SplitAvTheaterBridge.snapshot.value
        val isRecovering = snapshot?.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.RECOVERING ||
            snapshot?.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.RECOVERY_PROMPT
        if (snapshot != null && snapshot.active && !isRecovering && event.action == AndroidKeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                AndroidKeyEvent.KEYCODE_VOLUME_UP,
                AndroidKeyEvent.KEYCODE_VOLUME_DOWN,
                AndroidKeyEvent.KEYCODE_VOLUME_MUTE -> {
                    when (snapshot.telemetry.volumeControl) {
                        "hardware_fixed" -> {
                            _theaterVolumeHud.value = "Soundbar controls volume in Bitstream mode"
                            return false
                        }
                        "cec" -> {
                            val step = when (event.keyCode) {
                                AndroidKeyEvent.KEYCODE_VOLUME_UP -> "volume_up"
                                AndroidKeyEvent.KEYCODE_VOLUME_DOWN -> "volume_down"
                                else -> "mute_toggle"
                            }
                            SplitAvTheaterBridge.emitClientEvent(TheaterClientEvent.CecVolumeStep(step))
                            _theaterVolumeHud.value = when (step) {
                                "volume_up" -> "HDMI-CEC Volume +"
                                "volume_down" -> "HDMI-CEC Volume \u2212"
                                else -> "HDMI-CEC Mute Toggle"
                            }
                            return true
                        }
                        else -> when (event.keyCode) {
                            AndroidKeyEvent.KEYCODE_VOLUME_UP -> {
                                val next = (snapshot.masterVolume + 0.02).coerceIn(0.0, 1.0)
                                SplitAvTheaterBridge.emitClientEvent(TheaterClientEvent.SetVolume(next, muted = false))
                                _theaterVolumeHud.value = "Theater Vol ${(next * 100).toInt()}%"
                                return true
                            }
                            AndroidKeyEvent.KEYCODE_VOLUME_DOWN -> {
                                val next = (snapshot.masterVolume - 0.02).coerceIn(0.0, 1.0)
                                SplitAvTheaterBridge.emitClientEvent(TheaterClientEvent.SetVolume(next, muted = false))
                                _theaterVolumeHud.value = "Theater Vol ${(next * 100).toInt()}%"
                                return true
                            }
                            AndroidKeyEvent.KEYCODE_VOLUME_MUTE -> {
                                val nextMuted = !snapshot.muted
                                SplitAvTheaterBridge.emitClientEvent(TheaterClientEvent.SetMuted(nextMuted))
                                _theaterVolumeHud.value = if (nextMuted) {
                                    "Theater Muted"
                                } else {
                                    "Theater Vol ${(snapshot.masterVolume * 100).toInt()}%"
                                }
                                return true
                            }
                        }
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onResume() {
        super.onResume()
        if (splitAvAdapter?.isHoldActive == true) return
        if (localSyncSessionManager.uiState.value.active) return
        // If the first frame hasn't rendered, we may be held back by the audio gate.
        // We restore playWhenReady from the ViewModel; if the gate is active, the
        // DisposableEffect inside TvPlayerScreen will re-intercept this and
        // re-arm gateWantsPlay.
        viewModel.player.playWhenReady = viewModel.playWhenReady
    }

    override fun onPause() {
        super.onPause()
        val isUniversal = viewModel.uiState.value.isUniversalPlayback || intent.hasExtra(EXTRA_UNIVERSAL_PLUGIN_ID)
        if (isInPictureInPictureMode && !isUniversal) return
        viewModel.capturePlaybackSnapshot()
        if (isFinishing) {
            viewModel.prepareForProcessTermination()
        } else {
            viewModel.updatePlaybackProgress()
        }
    }

    override fun onStop() {
        super.onStop()
        localSyncNoisyReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
        }
        localSyncNoisyReceiver = null
        val isUniversal = viewModel.uiState.value.isUniversalPlayback || intent.hasExtra(EXTRA_UNIVERSAL_PLUGIN_ID)
        if (isInPictureInPictureMode && !isUniversal) return
        if (!isChangingConfigurations && localSyncSessionManager.uiState.value.active) {
            localSyncCoordinator?.onInterruption(
                dev.spatialfin.localsync.protocol.PauseReason.BACKGROUNDED,
            )
        }
        viewModel.playWhenReady = viewModel.player.playWhenReady
        viewModel.player.playWhenReady = false
        mediaSession?.release()
        mediaSession = null
        fontCoordinator?.clearSensitiveMemory()
    }

    override fun onDestroy() {
        super.onDestroy()
        localSyncNoisyReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
        }
        localSyncNoisyReceiver = null
        localSyncCoordinator?.stop()
        viewModel.attachLocalSyncCoordinator(null)
        localSyncCoordinator = null
        if (isFinishing && localSyncSessionManager.uiState.value.active) {
            localSyncSessionManager.stopSession(null)
        }
        fontObserversJob?.cancel()
        fontObserversJob = null
        fontCoordinator?.clearSensitiveMemory()
        fontCoordinator = null
        displayListener?.let { displayManager?.unregisterDisplayListener(it) }
        displayListener = null
        displayManager = null
        splitAvAdapter?.let { adapter ->
            SplitAvVideoBridge.unbind(adapter)
            adapter.release()
        }
        splitAvAdapter = null
        libassRenderer?.destroy()
        libassRenderer = null
    }

    @OptIn(UnstableApi::class)
    private fun replacePlayerForTvSubtitles(isLocalSyncGuest: Boolean = false) {
        val libassUsagePref = viewModel.appPreferences.getValue(viewModel.appPreferences.libassSubtitleUsage)
        // xrSubtitleSize defaults to 72 because XR renders subtitles onto a
        // virtual panel where that size reads well. On a real 1080p TV that's
        // oversized — scale down to roughly 55% so the on-screen text is a
        // comfortable reading size without changing the user's chosen pref.
        val subtitleTextSize = (viewModel.appPreferences.getValue(viewModel.appPreferences.xrSubtitleSize) * 55 / 100)
            .coerceAtLeast(18)
        val subtitleTextColor = viewModel.appPreferences.getValue(viewModel.appPreferences.subtitleTextColor)
        val subtitleBackgroundColor = viewModel.appPreferences.getValue(viewModel.appPreferences.subtitleBackgroundColor)
        fontObserversJob?.cancel()
        fontObserversJob = null
        fontCoordinator?.clearSensitiveMemory()
        fontCoordinator = null
        libassRenderer?.destroy()
        libassRenderer = null
        libassRenderer =
            runCatching {
                if (SubtitleRendererFactory.isLibassEnabled(libassUsagePref)) {
                    LibassRenderer(1920, 1080).apply { init() }
                } else {
                    null
                }
            }.onFailure {
                Timber.e(it, "Failed to initialize TV libass renderer")
            }.getOrNull()
        val activeLibass = libassRenderer != null
        fontCoordinator = libassRenderer?.let { renderer ->
            AssFontCoordinator(
                scope = lifecycleScope,
                libassRenderer = renderer,
                diskCache = AssFontDiskCache(
                    cacheDir = cacheDir,
                    maxBytes = AssFontDiskCache.DEFAULT_MAX_BYTES_TV,
                ),
            )
        }
        startFontObservers()

        val renderersFactory =
            object : DefaultRenderersFactory(this) {
                // Honour the audio-passthrough preference for every source, not just
                // Jellyfin streams: local, SMB/NFS and downloaded files run through the
                // same sink. AUTO returns null and keeps Media3's own route-derived sink.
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
                    ) ?: dev.jdtech.jellyfin.player.core.audio.AudioSyncOffsetSink(
                        delegate = checkNotNull(
                            super.buildAudioSink(
                                context,
                                enableFloatOutput,
                                enableAudioTrackPlaybackParams,
                            ),
                        ),
                        syncController = viewModel.syncController,
                    )

                override fun buildTextRenderers(
                    context: Context,
                    output: TextOutput,
                    outputLooper: Looper,
                    extensionRendererMode: Int,
                    out: ArrayList<Renderer>,
                ) {
                    super.buildTextRenderers(context, output, outputLooper, extensionRendererMode, out)
                    SubtitleRendererFactory.wrapAndInstallTextRenderers(
                        out = out,
                        libassRenderer = libassRenderer,
                        usagePref = libassUsagePref,
                        styleConfig = SubtitleStyleConfig(
                            srtFontSize = subtitleTextSize.coerceIn(18, 72),
                            textColor = subtitleTextColor,
                            backgroundColor = subtitleBackgroundColor,
                        ),
                        subtitleOffsetMsProvider = viewModel.syncController::currentSubtitleOffsetMs,
                        onTrackLocaleChanged = { family, lang ->
                            fontCoordinator?.setActiveTrackLocale(family, lang)
                        },
                        activeMediaIdProvider = {
                            viewModel.currentPlayerItemFlow.value?.itemId?.toString()
                                ?: viewModel.uiState.value.currentItemId
                        },
                        onSubtitleText = viewModel::recordAssistantSubtitleLine,
                    )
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
        localMkvFontExtractor = MatroskaAttachmentExtractor(encryptedDataSourceFactory)
        val mediaSourceFactory =
            dev.jdtech.jellyfin.player.core.extractor.mkv.SideloadedSubtitleMediaSourceFactory(
                dataSourceFactory = encryptedDataSourceFactory,
                parseSubtitlesDuringExtraction = !activeLibass,
                stripEmbeddedSubtitlesWhenSideloaded = false,
            )

        val trackSelector = DefaultTrackSelector(this)
        trackSelector.setParameters(trackSelector.buildUponParameters().setPreferredTextLanguage(null))
        val audioAttributes =
            AudioAttributes.Builder()
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .setUsage(C.USAGE_MEDIA)
                .setSpatializationBehavior(C.SPATIALIZATION_BEHAVIOR_AUTO)
                .build()

        val playerBuilder =
            ExoPlayer.Builder(this, renderersFactory)
                .setMediaSourceFactory(mediaSourceFactory)
                .setTrackSelector(trackSelector)
                .setAudioAttributes(audioAttributes, false)
                .setHandleAudioBecomingNoisy(true)
                .setSeekBackIncrementMs(viewModel.appPreferences.getValue(viewModel.appPreferences.playerSeekBackInc))
                .setSeekForwardIncrementMs(viewModel.appPreferences.getValue(viewModel.appPreferences.playerSeekForwardInc))
                .setPauseAtEndOfMediaItems(true)
        if (isLocalSyncGuest) {
            playerBuilder.setLoadControl(
                androidx.media3.exoplayer.DefaultLoadControl.Builder()
                    .setBufferDurationsMs(30_000, 60_000, 2_500, 5_000)
                    .setTargetBufferBytes(64 * 1024 * 1024)
                    .setPrioritizeTimeOverSizeThresholds(false)
                    .build(),
            )
        }
        val player = playerBuilder.build()
        splitAvAdapter?.let { prev ->
            SplitAvVideoBridge.unbind(prev)
            prev.release()
        }
        splitAvAdapter = null

        viewModel.replacePlayer(player)

        localSyncCoordinator?.stop()
        val syncCoord = dev.jdtech.jellyfin.player.local.presentation.LocalSyncPlayerCoordinator(
            scope = lifecycleScope,
            bridge = localSyncSessionManager,
            playerProvider = { viewModel.player },
            isPassthroughAudioProvider = { !viewModel.syncController.isCurrentFormatPcm.value },
            guestOkHttpClientProvider = { localSyncSessionManager.getGuestOkHttpClient() },
            onGuestLoadItem = { guestItem, factory, startPos ->
                viewModel.initializeLocalSyncGuest(guestItem, factory, startPos)
            },
        )
        localSyncCoordinator = syncCoord
        viewModel.attachLocalSyncCoordinator(syncCoord)
        syncCoord.start()

        if (intent.getBooleanExtra(EXTRA_SPLIT_AV_VIDEO_ROLE, false)) {
            val adapter = PlayerSplitAvAdapter(
                player = player,
                onStopFromMaster = { finish() },
                postToPlayer = { runOnUiThread(it) },
                onFoldBackToLocal = {
                    runOnUiThread {
                        viewModel.splitAvAudioDisabled = false
                        if (player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_AUDIO)) {
                            player.trackSelectionParameters = player.trackSelectionParameters
                                .buildUpon()
                                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                                .build()
                            Timber.i("TvPlayer split-A/V fold-back: re-enabled local TV audio track")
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
            player.trackSelectionParameters = player.trackSelectionParameters
                .buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                .build()
            adapter.setAudioMuted(true)
            SplitAvVideoBridge.bind(adapter)
            Timber.i("TvPlayer: bound as split-A/V video master (audio track disabled)")
        }
    }

    private fun startFontObservers() {
        fontObserversJob?.cancel()
        val coordinator = fontCoordinator ?: return
        fontObserversJob = lifecycleScope.launch {
            launch {
                viewModel.currentPlayerItemFlow.collect { item ->
                    val serverId = viewModel.appPreferences.getValue(viewModel.appPreferences.currentServer)
                    val extractor = localMkvFontExtractor
                    coordinator.activate(
                        AssFontCoordinator.specForPlayerItem(
                            item = item,
                            serverId = serverId,
                            fetchAttachment = viewModel.repository::getMediaAttachment,
                            localExtractor = extractor?.let { ext -> { uri -> ext.extractFonts(uri) } },
                            localSyncFontBundleFetcher = { bundleUrl ->
                                val client = localSyncSessionManager.getGuestOkHttpClient()
                                if (client != null) {
                                    val req = okhttp3.Request.Builder().url(bundleUrl).get().build()
                                    client.newCall(req).execute().use { resp ->
                                        if (resp.isSuccessful) {
                                            dev.spatialfin.localsync.hosting.LocalSyncAssetRegistry.decodeFontBundle(resp.body.bytes())
                                        } else {
                                            emptyList()
                                        }
                                    }
                                } else {
                                    emptyList()
                                }
                            },
                        ),
                    )
                }
            }
            launch {
                viewModel.uiState
                    .map { it.nextEpisode }
                    .distinctUntilChanged()
                    .collect { nextItem ->
                        val serverId = viewModel.appPreferences.getValue(viewModel.appPreferences.currentServer)
                        coordinator.prefetch(
                            AssFontCoordinator.specForPlayerItem(
                                item = nextItem,
                                serverId = serverId,
                                fetchAttachment = viewModel.repository::getMediaAttachment,
                            ),
                        )
                    }
            }
        }
    }
}

@Composable
@TraceRecomposition(tag = "tv-player", threshold = 3)
private fun TvPlayerScreen(
    viewModel: PlayerViewModel,
    libassRenderer: LibassRenderer?,
    isPipMode: Boolean,
    localSyncSessionManager: dev.spatialfin.localsync.service.LocalSyncSessionManager,
    onStartLocalSyncLanHost: () -> Unit,
    theaterVolumeHudFlow: kotlinx.coroutines.flow.MutableStateFlow<String?>,
    onBeginDisplayModeSwitch: () -> Unit,
    onFoldBackToLocal: () -> Unit,
    onBackClick: () -> Unit,
    onSelectQuality: (Long) -> Unit,
    onSelectSource: (Int) -> Unit,
) {
    val player = viewModel.player
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val theaterSnapshot by SplitAvTheaterBridge.snapshot.collectAsStateWithLifecycle()
    val theaterVolumeHud by theaterVolumeHudFlow.collectAsStateWithLifecycle()
    LaunchedEffect(theaterVolumeHud) {
        if (theaterVolumeHud != null) {
            delay(2_200L)
            theaterVolumeHudFlow.value = null
        }
    }
    val transcodeState by viewModel.onDeviceTranscodeState.collectAsStateWithLifecycle()
    val subtitleOffsetMs by viewModel.subtitleOffsetMs.collectAsStateWithLifecycle()
    val audioOffsetMs by viewModel.audioOffsetMs.collectAsStateWithLifecycle()
    val currentSubtitleOffsetMs by rememberUpdatedState(subtitleOffsetMs)
    var statsForNerdsEnabled by remember { mutableStateOf(false) }
    val subtitleTextColor = remember(viewModel.appPreferences) { viewModel.appPreferences.getValue(viewModel.appPreferences.subtitleTextColor) }
    val subtitleBackgroundColor = remember(viewModel.appPreferences) { viewModel.appPreferences.getValue(viewModel.appPreferences.subtitleBackgroundColor) }
    // Scale XR's default 72sp down to ~55% for 1080p TVs (see replacePlayerForTvSubtitles).
    val subtitleSizeSp = remember(viewModel.appPreferences) {
        ((viewModel.appPreferences.getValue(viewModel.appPreferences.xrSubtitleSize) * 55) / 100)
            .coerceIn(18, 72).toFloat()
    }
    val context = LocalContext.current
    val openSyncPlayOnStart = remember {
        (context as? TvPlayerActivity)?.intent
            ?.getBooleanExtra(TvPlayerActivity.EXTRA_OPEN_SYNC_PLAY, false) ?: false
    }
    val preferredWatchTogetherMode = remember {
        dev.spatialfin.localsync.service.WatchTogetherPreferredMode.fromWire(
            (context as? TvPlayerActivity)?.intent?.getStringExtra(
                dev.spatialfin.localsync.service.WatchTogetherRoutingPolicy.EXTRA_WATCH_TOGETHER_MODE,
            ),
        )
    }
    var activeDialog by remember {
        mutableStateOf<TvPlayerDialog?>(
            if (openSyncPlayOnStart) TvPlayerDialog.SyncPlay else null,
        )
    }
    val syncPlayState by viewModel.syncPlayState.collectAsStateWithLifecycle()
    LaunchedEffect(openSyncPlayOnStart) {
        if (openSyncPlayOnStart) viewModel.refreshSyncPlayGroups()
    }
    var currentPosition by remember { mutableLongStateOf(0L) }
    var duration by remember { mutableLongStateOf(0L) }
    var isPlaying by remember { mutableStateOf(player.isPlaying) }
    // Until the first video frame is actually on-screen we keep audio held back
    // (see the first-frame gate below) and show a loading state instead of the
    // misleading Play overlay.
    var firstFrameRendered by remember { mutableStateOf(player.isPlaying) }
    var availableSources by remember { mutableStateOf<List<SpatialFinSource>>(emptyList()) }
    var sourcesLoading by remember { mutableStateOf(false) }
    var useLibass by remember { mutableStateOf(false) }
    var libassBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var controlsVisible by remember { mutableStateOf(true) }
    val density = LocalDensity.current
    val latestOnBack by rememberUpdatedState(onBackClick)
    val playPauseFocusRequester = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    var controlsHideJob by remember { mutableStateOf<Job?>(null) }

    fun revealControls() {
        controlsVisible = true
        controlsHideJob?.cancel()
        if (isPlaying && activeDialog == null) {
            controlsHideJob =
                scope.launch {
                    delay(4500L)
                    controlsVisible = false
                }
        }
    }

    fun togglePlaybackFromRemote() {
        if (theaterSnapshot?.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.RECOVERING) {
            return
        }
        if (player.playWhenReady || player.isPlaying) {
            player.pause()
        } else {
            player.play()
        }
    }

    val libassUsagePref = remember(viewModel.appPreferences) {
        viewModel.appPreferences.getValue(viewModel.appPreferences.libassSubtitleUsage)
    }
    DisposableEffect(player, libassRenderer, libassUsagePref) {
        fun syncUseLibass() {
            useLibass = libassRenderer != null &&
                LibassSubtitleHelper.shouldUseLibass(player, libassUsagePref)
        }
        val subtitleTrackListener = object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) {
                syncUseLibass()
            }
        }
        syncUseLibass()
        player.addListener(subtitleTrackListener)
        onDispose { player.removeListener(subtitleTrackListener) }
    }

    LaunchedEffect(uiState.currentItemId, uiState.currentItemKind) {
        val itemId = uiState.currentItemId?.let(UUID::fromString)
        val itemKind = uiState.currentItemKind
        if (itemId == null || itemKind.isNullOrBlank()) {
            availableSources = emptyList()
            sourcesLoading = false
            return@LaunchedEffect
        }

        sourcesLoading = true
        availableSources =
            runCatching {
                viewModel.repository.getMediaSources(itemId = itemId, includePath = true)
            }.getOrDefault(emptyList())
        sourcesLoading = false
    }

    LaunchedEffect(Unit) {
        if (viewModel.forceClosed.value) {
            latestOnBack()
            return@LaunchedEffect
        }
        viewModel.forceClosed.collect { closed ->
            if (closed) latestOnBack()
        }
    }

    LaunchedEffect(Unit) {
        viewModel.eventsChannelFlow.collect { event ->
            when (event) {
                is PlayerEvents.ForceClose -> latestOnBack()
                is PlayerEvents.NavigateBack -> latestOnBack()
                is PlayerEvents.IsPlayingChanged -> Unit
                is PlayerEvents.RelaunchUniversalForDrmChange -> {
                    val p = event.prepared
                    context.startActivity(
                        TvPlayerActivity.createIntentForUniversalMedia(
                            context = context,
                            pluginId = p.pluginId,
                            itemId = p.playbackSessionId,
                            videoUrl = p.videoUrl,
                            title = p.title,
                            playbackSessionId = p.playbackSessionId,
                            isDrmProtected = p.isDrmProtected,
                            isAudioOnly = p.isAudioOnly,
                        ),
                    )
                    latestOnBack()
                }
                is PlayerEvents.UniversalInteractionRequired -> latestOnBack()
            }
        }
    }

    LaunchedEffect(isPlaying, activeDialog, controlsVisible) {
        controlsHideJob?.cancel()
        if (controlsVisible && isPlaying && activeDialog == null) {
            controlsHideJob =
                scope.launch {
                    delay(4500L)
                    controlsVisible = false
                }
        }
    }

    LaunchedEffect(firstFrameRendered, controlsVisible, activeDialog) {
        // The controls overlay (which owns playPauseFocusRequester) is not
        // composed until the first frame is rendered — only request focus once
        // it actually exists.
        if (firstFrameRendered && controlsVisible && activeDialog == null) {
            delay(50L)
            runCatching { playPauseFocusRequester.requestFocus() }
        }
    }

    // First-frame audio gate. ExoPlayer's video renderer reports itself "ready"
    // even before its surface is attached, so without this the player reaches
    // STATE_READY and starts audio while the screen is still black and the
    // overlay shows a stale Play icon. We hold playWhenReady=false until the
    // first video frame is rendered (ExoPlayer still decodes/presents that frame
    // while paused), then resume so audio and video start together. The gate is
    // one-shot — normal pause/resume after startup is untouched.
    val localSyncUiState by localSyncSessionManager.uiState.collectAsStateWithLifecycle()
    val localSyncActive = localSyncUiState.active
    val gateWantsPlay = remember { mutableStateOf(false) }
    val splitAvControlsPlayback = viewModel.splitAvAudioDisabled || theaterSnapshot?.active == true || localSyncActive
    DisposableEffect(player, firstFrameRendered, splitAvControlsPlayback) {
        if (splitAvControlsPlayback) {
            val splitStateListener =
                object : Player.Listener {
                    override fun onIsPlayingChanged(playing: Boolean) {
                        isPlaying = playing
                    }

                    override fun onRenderedFirstFrame() {
                        firstFrameRendered = true
                    }
                }
            if (player.isPlaying) {
                firstFrameRendered = true
            }
            isPlaying = player.isPlaying
            player.addListener(splitStateListener)
            return@DisposableEffect onDispose { player.removeListener(splitStateListener) }
        }
        val listener =
            object : Player.Listener {
                override fun onIsPlayingChanged(playing: Boolean) {
                    isPlaying = playing
                }

                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    if (!firstFrameRendered && playWhenReady) {
                        gateWantsPlay.value = true
                        player.playWhenReady = false
                    }
                }

                override fun onTracksChanged(tracks: Tracks) {
                    // Audio-only stream: no frame will ever render, so release
                    // the gate as soon as we know there is no video track.
                    // We require non-empty groups and at least one supported audio
                    // group to avoid releasing on the empty Tracks emitted during
                    // early preparation.
                    val hasVideo = tracks.groups.any { it.type == C.TRACK_TYPE_VIDEO }
                    val hasAudio = tracks.groups.any { it.type == C.TRACK_TYPE_AUDIO && it.isSupported }
                    if (!firstFrameRendered && !hasVideo && hasAudio) {
                        firstFrameRendered = true
                        if (gateWantsPlay.value) {
                            gateWantsPlay.value = false
                            player.play()
                        }
                    }
                }

                override fun onRenderedFirstFrame() {
                    if (!firstFrameRendered) {
                        firstFrameRendered = true
                        if (gateWantsPlay.value) {
                            gateWantsPlay.value = false
                            player.play()
                        }
                    }
                }
            }
        // Reconcile playback state on entry and after resume (keyed on firstFrameRendered).
        // If the activity was backgrounded and resumed, ExoPlayer may have
        // playWhenReady=true but audio is still held back; we re-intercept it here.
        if (!firstFrameRendered && player.playWhenReady) {
            gateWantsPlay.value = true
            player.playWhenReady = false
        }
        if (player.isPlaying) {
            firstFrameRendered = true
        }
        isPlaying = player.isPlaying
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }

    // Last-resort anti-hang backstop: disabled while Split A/V T_play barrier controls startup.
    LaunchedEffect(player, splitAvControlsPlayback) {
        if (splitAvControlsPlayback) return@LaunchedEffect
        delay(15_000L)
        if (!firstFrameRendered) {
            firstFrameRendered = true
            if (gateWantsPlay.value) {
                gateWantsPlay.value = false
                player.play()
            }
        }
    }

    LaunchedEffect(player) {
        while (true) {
            currentPosition = player.currentPosition
            duration = player.duration.coerceAtLeast(0L)
            viewModel.updateCurrentSegment()
            delay(500L)
        }
    }

    // --- Voice assistant (design ui_kits/tv/TvPlayerScreen.jsx) ---
    // Brings the same assistant the phone + XR players have to the 10-foot
    // surface: the mic control captures speech, commands act on the player, and
    // questions are answered by the on-device/cloud chat engine + spoken back.
    var voiceSearchResults by remember { mutableStateOf<Pair<String, List<SpatialFinItem>>?>(null) }
    val voice = remember(viewModel, player) {
        TvPlayerVoiceController(
            appContext = context.applicationContext,
            viewModel = viewModel,
            player = player,
            scope = scope,
            onNavigateBack = { latestOnBack() },
            onControlsVisibility = { vis -> controlsVisible = vis },
            onLaunchItem = { item ->
                TvPlayerActivity.createIntentForSpatialItem(context, item)?.let(context::startActivity)
            },
            onShowSearchResults = { query, results -> voiceSearchResults = query to results },
            onOpenSyncPlay = { activeDialog = TvPlayerDialog.SyncPlay; viewModel.refreshSyncPlayGroups() },
            setStatsForNerdsEnabled = { statsForNerdsEnabled = it },
            getStatsForNerdsEnabled = { statsForNerdsEnabled },
        )
    }
    DisposableEffect(voice) {
        val activeSession = ActivePlayerSessionHolder.ActiveSession(
            controller = voice.controller,
            snapshotProvider = { buildTvPlayerSnapshot(uiState, player, currentPosition, duration, controlsVisible, uiState.currentMediaStreams) },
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
            onPlayMediaItem = { itemId, _, _ -> voice.playItemById(itemId) },
            onVoiceCommand = { transcript ->
                voice.handleVoiceTranscript(
                    transcript,
                    buildTvPlayerSnapshot(uiState, player, currentPosition, duration, controlsVisible, uiState.currentMediaStreams),
                )
            },
        )
        ActivePlayerSessionHolder.bind(activeSession)
        onDispose {
            ActivePlayerSessionHolder.unbind(activeSession)
            voice.destroy()
        }
    }
    val voiceUi by voice.ui.collectAsStateWithLifecycle()
    val voicePartial by voice.partialTranscript.collectAsStateWithLifecycle()
    val latestStartVoice by rememberUpdatedState({
        voice.toggle(buildTvPlayerSnapshot(uiState, player, currentPosition, duration, controlsVisible, uiState.currentMediaStreams))
    })
    val tvAutoSyncScope = rememberCoroutineScope()
    val tvAutoSyncAudioManager = remember(context) {
        context.getSystemService(android.media.AudioManager::class.java)
    }
    val tvAutoSyncController = remember(tvAutoSyncAudioManager) {
        dev.jdtech.jellyfin.player.core.splitav.LiveAutoSyncController(
            audioManager = tvAutoSyncAudioManager,
            suspendVoiceCapture = {
                dev.jdtech.jellyfin.core.audio.VoiceCaptureSuspensionRegistry.acquire("theater_auto_sync")
            },
        )
    }
    var showTvAutoSyncRationale by remember { mutableStateOf(false) }
    val tvAutoSyncPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            tvAutoSyncScope.launch {
                tvAutoSyncController.runAutoSync(SplitAvTheaterBridge.snapshot.value)
            }
        }
    }
    val triggerTvAutoSync: () -> Unit = {
        val snap = theaterSnapshot
        val eligibility = tvAutoSyncController.checkEligibility(snap)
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
        } else if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            tvAutoSyncScope.launch { tvAutoSyncController.runAutoSync(snap) }
        } else {
            showTvAutoSyncRationale = true
        }
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> if (granted) latestStartVoice() }
    val onVoice = {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            latestStartVoice()
        } else {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    // --- Up Next autoplay card (design components/tv/UpNextCard.jsx) ---
    // Mirrors the XR next-episode panel: offered during the last 2 minutes of an
    // episode when the playlist has a queued next item. "Play Now" skips ahead
    // immediately; "Cancel" dismisses (ExoPlayer still auto-advances at the
    // natural end — the existing behavior is untouched). Re-arms on item change.
    var nextUpDismissed by remember { mutableStateOf(false) }
    LaunchedEffect(uiState.currentItemId ?: uiState.currentItemTitle) { nextUpDismissed = false }
    val nextEpisode = uiState.nextEpisode
    val upNextRemainingMs = (duration - currentPosition).coerceAtLeast(0L)
    val isInOutro = uiState.currentSegment?.type == SpatialFinSegmentType.OUTRO
    val upNextThresholdMs = if (isInOutro && upNextRemainingMs > TV_NEXT_EPISODE_THRESHOLD_MS) {
        upNextRemainingMs.coerceAtMost(60_000L)
    } else {
        TV_NEXT_EPISODE_THRESHOLD_MS
    }
    val showUpNext =
        !nextUpDismissed &&
            nextEpisode != null &&
            duration > TV_NEXT_EPISODE_THRESHOLD_MS * 2 &&
            ((isInOutro && upNextRemainingMs <= 60_000L) || upNextRemainingMs in 0L..TV_NEXT_EPISODE_THRESHOLD_MS)
    val upNextFocusRequester = remember { FocusRequester() }
    LaunchedEffect(showUpNext, controlsVisible) {
        if (showUpNext && !controlsVisible) {
            delay(50L)
            runCatching { upNextFocusRequester.requestFocus() }
        }
    }
    BackHandler(enabled = showUpNext && activeDialog == null && !controlsVisible) {
        nextUpDismissed = true
    }

    BackHandler(enabled = activeDialog != null || controlsVisible) {
        when {
            activeDialog != null -> activeDialog = null
            controlsVisible -> controlsVisible = false
        }
    }

    val visibleSkipPromptSegment =
        uiState.currentSegment.takeIf {
            !controlsVisible &&
                activeDialog == null &&
                !isPipMode &&
                !showUpNext
        }

    BoxWithConstraints(
        modifier =
            Modifier
                .fillMaxSize()
                .background(Color.Black)
                .onPreviewKeyEvent { keyEvent ->
                    val native = keyEvent.nativeKeyEvent
                    if (native.action != AndroidKeyEvent.ACTION_DOWN) return@onPreviewKeyEvent false
                    when (native.keyCode) {
                        AndroidKeyEvent.KEYCODE_DPAD_LEFT,
                        AndroidKeyEvent.KEYCODE_SYSTEM_NAVIGATION_LEFT -> {
                            if (!showUpNext && !controlsVisible && activeDialog == null) {
                                player.seekBack()
                                true
                            } else {
                                false
                            }
                        }
                        AndroidKeyEvent.KEYCODE_DPAD_RIGHT,
                        AndroidKeyEvent.KEYCODE_SYSTEM_NAVIGATION_RIGHT -> {
                            if (!showUpNext && !controlsVisible && activeDialog == null) {
                                player.seekForward()
                                true
                            } else {
                                false
                            }
                        }
                        AndroidKeyEvent.KEYCODE_MEDIA_REWIND -> {
                            player.seekBack()
                            true
                        }
                        AndroidKeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                            player.seekForward()
                            true
                        }
                        AndroidKeyEvent.KEYCODE_DPAD_UP,
                        AndroidKeyEvent.KEYCODE_SYSTEM_NAVIGATION_UP,
                        AndroidKeyEvent.KEYCODE_DPAD_DOWN,
                        AndroidKeyEvent.KEYCODE_SYSTEM_NAVIGATION_DOWN -> {
                            if (!showUpNext && !controlsVisible && activeDialog == null) {
                                revealControls()
                                true
                            } else {
                                false
                            }
                        }
                        AndroidKeyEvent.KEYCODE_DPAD_CENTER,
                        AndroidKeyEvent.KEYCODE_ENTER,
                        AndroidKeyEvent.KEYCODE_NUMPAD_ENTER,
                        AndroidKeyEvent.KEYCODE_SPACE -> {
                            if (!showUpNext && !controlsVisible && activeDialog == null) {
                                if (native.repeatCount == 0) {
                                    val segment = visibleSkipPromptSegment
                                    if (segment != null) {
                                        viewModel.skipSegment(segment)
                                    } else {
                                        togglePlaybackFromRemote()
                                    }
                                }
                                true
                            } else {
                                false
                            }
                        }
                        // Don't intercept Back/Escape — let BackHandler decide:
                        // first press hides any open dialog or the controls, second
                        // press (nothing to close) falls through to the system which
                        // finishes the activity. Intercepting here to "reveal
                        // controls" trapped the user with no way out of playback.
                        AndroidKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                        AndroidKeyEvent.KEYCODE_HEADSETHOOK -> {
                            if (native.repeatCount == 0) togglePlaybackFromRemote()
                            true
                        }
                        AndroidKeyEvent.KEYCODE_MEDIA_PLAY -> {
                            player.play()
                            true
                        }
                        AndroidKeyEvent.KEYCODE_MEDIA_PAUSE -> {
                            player.pause()
                            true
                        }
                        else -> false
                    }
                },
    ) {
        val renderWidth = with(density) { maxWidth.roundToPx() }.coerceAtLeast(1280)
        val renderHeight = with(density) { maxHeight.roundToPx() }.coerceAtLeast(720)
        LaunchedEffect(renderWidth, renderHeight, player.videoSize.width, player.videoSize.height) {
            val renderer = libassRenderer ?: return@LaunchedEffect
            renderer.resize(
                renderWidth,
                renderHeight,
                player.videoSize.width,
                player.videoSize.height,
            )
        }

        // Subtitles are visible only when libass is the active renderer AND the user hasn't
        // turned captions off ("None" in the CC dialog → visualSubtitlesEnabled=false). libass
        // retains the parsed track in native memory, so deselecting the ExoPlayer text track does
        // NOT stop it drawing — we must gate the overlay (and render loop) on this flag. Without
        // it, captions can never be turned off. (Same fix as Beam / XR.)
        val subtitlesVisible = useLibass && uiState.visualSubtitlesEnabled
        LaunchedEffect(subtitlesVisible) {
            val renderer = libassRenderer ?: return@LaunchedEffect
            if (!subtitlesVisible) {
                // Captions off: drop any lingering frame so the retained track stops showing.
                libassBitmap = null
                return@LaunchedEffect
            }
            while (true) {
                val effectivePosMs =
                    dev.jdtech.jellyfin.player.core.sync.AudioSubtitleSyncController.effectiveLibassPositionMs(
                        rawPositionMs = player.currentPosition,
                        subtitleOffsetMs = currentSubtitleOffsetMs,
                    )
                val result = renderer.renderFrame(effectivePosMs)
                libassBitmap =
                    if (result.hasContent) {
                        result.bitmap
                    } else {
                        null
                    }
                delay(33L)
            }
        }

        val context = LocalContext.current
        val playerView =
            remember {
                PlayerView(context).apply {
                    this.player = player
                    useController = false
                    setBackgroundColor(android.graphics.Color.BLACK)
                    // Playback start is owned by the ViewModel and the
                    // first-frame audio gate above — do NOT call player.play()
                    // here, it would let audio race ahead of the surface.
                }
            }

        DisposableEffect(player) {
            playerView.player = player
            playerView.subtitleView?.setStyle(
                CaptionStyleCompat(
                    subtitleTextColor,
                    subtitleBackgroundColor,
                    android.graphics.Color.TRANSPARENT,
                    CaptionStyleCompat.EDGE_TYPE_OUTLINE,
                    android.graphics.Color.BLACK,
                    null,
                )
            )
            playerView.subtitleView?.setFixedTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, subtitleSizeSp)
            onDispose {
                val surface = (playerView.videoSurfaceView as? android.view.SurfaceView)?.holder?.surface
                dev.jdtech.jellyfin.player.core.video.SurfaceFrameRateController.clearFrameRate(
                    surface = surface,
                    window = (context as? android.app.Activity)?.window,
                )
                playerView.player = null
            }
        }

        val currentFrameRate by viewModel.currentFrameRate.collectAsStateWithLifecycle()
        val allowNonSeamlessSwitch = remember {
            viewModel.appPreferences.getValue(viewModel.appPreferences.playerTvNonSeamlessFrameRateSwitch)
        }
        LaunchedEffect(currentFrameRate, playerView, firstFrameRendered) {
            val surface = (playerView.videoSurfaceView as? android.view.SurfaceView)?.holder?.surface
            if (currentFrameRate > 0f && allowNonSeamlessSwitch && theaterSnapshot?.active == true) {
                onBeginDisplayModeSwitch()
            }
            dev.jdtech.jellyfin.player.core.video.SurfaceFrameRateController.applyFrameRate(
                surface = surface,
                window = (context as? android.app.Activity)?.window,
                frameRate = currentFrameRate,
                allowNonSeamlessSwitch = allowNonSeamlessSwitch,
            )
        }

        AndroidView(
            factory = { playerView },
            modifier =
                Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {
                            revealControls()
                            if (isPlaying) player.pause() else player.play()
                        },
                    ),
        )

        if (subtitlesVisible) {
            libassBitmap?.let { bitmap ->
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = "Subtitles",
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        // While the first video frame is still pending (initial buffering /
        // surface attach) show a spinner instead of the misleading Play
        // overlay; the controls and pause overlay below are also held back.
        if (!firstFrameRendered && !isPipMode && uiState.playbackError == null) {
            androidx.compose.material3.CircularProgressIndicator(
                modifier = Modifier.align(Alignment.Center),
                color = Color.White,
            )
        }

        // Playback failure surface (e.g. an 8K stream a 4K decoder can't handle):
        // without it the screen would just stay black with the spinner. Blocks the
        // center, offers a single action that leaves the player.
        uiState.playbackError?.let { error ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.85f))
                    .padding(48.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                androidx.compose.material3.Text(
                    text = stringResource(LocalR.string.player_error_title),
                    color = Color.White,
                    style = androidx.compose.material3.MaterialTheme.typography.headlineSmall,
                )
                androidx.compose.foundation.layout.Spacer(Modifier.height(12.dp))
                androidx.compose.material3.Text(
                    text = error.message,
                    color = Color.White.copy(alpha = 0.85f),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    style = androidx.compose.material3.MaterialTheme.typography.bodyLarge,
                )
                androidx.compose.foundation.layout.Spacer(Modifier.height(24.dp))
                androidx.compose.foundation.layout.Row(
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (error.canTranscodeOffline) {
                        androidx.compose.material3.Button(
                            onClick = { viewModel.transcodeCurrentItemForOffline() },
                        ) {
                            androidx.compose.material3.Text("Transcode for Offline")
                        }
                    }
                    androidx.compose.material3.Button(
                        onClick = { viewModel.dismissPlaybackError(); onBackClick() },
                    ) {
                        androidx.compose.material3.Text(stringResource(CoreR.string.close))
                    }
                }
            }
        }

        (transcodeState as? OnDeviceTranscodeState.InProgress)?.let { inProgress ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.85f))
                    .padding(48.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                androidx.compose.material3.Text(
                    text = "Transcoding for Offline Playback",
                    color = Color.White,
                    style = androidx.compose.material3.MaterialTheme.typography.headlineSmall,
                )
                androidx.compose.foundation.layout.Spacer(Modifier.height(12.dp))
                androidx.compose.material3.Text(
                    text = inProgress.title.orEmpty(),
                    color = Color.White.copy(alpha = 0.85f),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    style = androidx.compose.material3.MaterialTheme.typography.bodyLarge,
                )
                androidx.compose.foundation.layout.Spacer(Modifier.height(16.dp))
                androidx.compose.material3.LinearProgressIndicator(
                    progress = { inProgress.progressPercent / 100f },
                    modifier = Modifier.width(320.dp).height(8.dp),
                )
                androidx.compose.foundation.layout.Spacer(Modifier.height(8.dp))
                androidx.compose.material3.Text(
                    text = "${inProgress.progressPercent}%",
                    color = Color.White.copy(alpha = 0.7f),
                    style = androidx.compose.material3.MaterialTheme.typography.bodyMedium,
                )
                androidx.compose.foundation.layout.Spacer(Modifier.height(24.dp))
                androidx.compose.material3.Button(
                    onClick = { viewModel.cancelOnDeviceTranscode() },
                ) {
                    androidx.compose.material3.Text(stringResource(CoreR.string.cancel))
                }
            }
        }

        val tvRecoverySnapshot = theaterSnapshot
        val tvInRecoveryUi = tvRecoverySnapshot != null && (
            tvRecoverySnapshot.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.RECOVERING ||
            tvRecoverySnapshot.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.RECOVERY_PROMPT
        )
        val tvAutoSyncStatus = theaterSnapshot?.autoSync
        if (!tvInRecoveryUi && !isPipMode && tvAutoSyncStatus != null &&
            tvAutoSyncStatus.state != dev.jdtech.jellyfin.player.core.splitav.TheaterAutoSyncState.IDLE
        ) {
            val pillBg = when (tvAutoSyncStatus.state) {
                dev.jdtech.jellyfin.player.core.splitav.TheaterAutoSyncState.SUCCEEDED -> Color(0xEB143D2B)
                dev.jdtech.jellyfin.player.core.splitav.TheaterAutoSyncState.FAILED -> Color(0xEB7F1D1D)
                else -> Color(0xEB1E293B)
            }
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = pillBg,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 28.dp, start = 48.dp, end = 48.dp)
                    .widthIn(max = 680.dp),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Text(
                        text = tvAutoSyncStatus.message ?: "Auto-Sync",
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (tvAutoSyncStatus.canUndo) {
                        TvOverlayTextButton(
                            label = "Undo",
                            onClick = {
                                SplitAvTheaterBridge.emitClientEvent(TheaterClientEvent.UndoAutoSyncRequested)
                            },
                        )
                    }
                }
            }
        }

        if (showTvAutoSyncRationale) {
            Dialog(onDismissRequest = { showTvAutoSyncRationale = false }) {
                TvDialogSurface(
                    title = "Microphone Access for Auto-Sync",
                    onDismiss = { showTvAutoSyncRationale = false },
                    width = 560.dp,
                ) {
                    Text(
                        text = "Auto-Sync listens for 4.5 seconds to align room speaker timing with video. Microphone audio stays in memory on this device and is never saved or sent over the network.",
                        style = MaterialTheme.typography.bodyLarge,
                        color = Color.White.copy(alpha = 0.85f),
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        TvOverlayTextButton(
                            label = "Continue",
                            onClick = {
                                showTvAutoSyncRationale = false
                                tvAutoSyncPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            },
                        )
                        TvOverlayTextButton(
                            label = "Cancel",
                            onClick = { showTvAutoSyncRationale = false },
                        )
                    }
                }
            }
        }
        val tvRecoveryPrimaryFocus = remember { FocusRequester() }
        LaunchedEffect(tvRecoverySnapshot?.phase) {
            if (tvRecoverySnapshot?.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.RECOVERY_PROMPT) {
                delay(60L)
                runCatching { tvRecoveryPrimaryFocus.requestFocus() }
            }
        }
        if (tvInRecoveryUi && !isPipMode && tvRecoverySnapshot != null) {
            val roomName = tvRecoverySnapshot.availableRooms.firstOrNull { it.isCurrent }?.roomName
                ?: tvRecoverySnapshot.serverName?.takeIf { it.isNotBlank() }
                ?: "Theater"
            val message = tvRecoverySnapshot.banner?.message?.takeIf { it.isNotBlank() }
                ?: TheaterHudHelpers.formatFaultMessage(
                    stage = tvRecoverySnapshot.telemetry.lastFaultStage,
                    code = tvRecoverySnapshot.telemetry.lastFaultCode,
                    roomName = roomName,
                    deviceLabel = "TV",
                )
            val isRecoveringPhase =
                tvRecoverySnapshot.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.RECOVERING
            val remaining = tvRecoverySnapshot.recoveryRemainingSeconds
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = if (isRecoveringPhase) Color(0xEB1E293B) else Color(0xEB7F1D1D),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 28.dp, start = 48.dp, end = 48.dp)
                    .widthIn(max = 760.dp),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = if (isRecoveringPhase && remaining != null) {
                            "$message (${remaining}s)"
                        } else {
                            message
                        },
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (tvRecoverySnapshot.canRetryRoom || isRecoveringPhase) {
                            TvOverlayTextButton(
                                label = TheaterHudHelpers.retryButtonLabel(tvRecoverySnapshot.phase, roomName),
                                onClick = {
                                    SplitAvTheaterBridge.emitClientEvent(TheaterClientEvent.ReconnectRequested)
                                },
                                modifier = Modifier.focusRequester(tvRecoveryPrimaryFocus),
                            )
                        }
                        TvOverlayTextButton(
                            label = TheaterHudHelpers.switchToLocalAudioLabel("TV"),
                            onClick = {
                                SplitAvTheaterBridge.emitClientEvent(TheaterClientEvent.FoldBackRequested)
                            },
                            modifier = if (!(tvRecoverySnapshot.canRetryRoom || isRecoveringPhase)) {
                                Modifier.focusRequester(tvRecoveryPrimaryFocus)
                            } else {
                                Modifier
                            },
                        )
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = firstFrameRendered && controlsVisible && !isPipMode,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            TvControllerOverlay(
                player = player,
                viewModel = viewModel,
                uiState = uiState,
                isPlaying = isPlaying,
                currentPosition = currentPosition,
                duration = duration,
                availableSources = availableSources,
                sourcesLoading = sourcesLoading,
                theaterSnapshot = theaterSnapshot,
                localSyncUiState = localSyncUiState,
                onFoldBackToLocal = onFoldBackToLocal,
                onBackClick = onBackClick,
                playPauseFocusRequester = playPauseFocusRequester,
                onOpenDialog = { activeDialog = it },
                onSelectQuality = onSelectQuality,
                onSelectSource = onSelectSource,
                onInteraction = ::revealControls,
                voiceAvailable = voice.isAvailable(),
                onVoice = { revealControls(); onVoice() },
            )
        }

        // Fladder-style pause overlay: logo / title top-left, wall-clock + ETA top-right.
        // Stays visible whenever the video is paused so the user can glance at the wall-clock;
        // when the full controller overlay is on-screen we drop the gradient and the top-left
        // title (both are already rendered by the controls) and keep only the clock.
        dev.jdtech.jellyfin.core.presentation.components.PlayerPauseOverlay(
            visible = firstFrameRendered && !isPlaying && !isPipMode,
            minimal = controlsVisible,
            title = uiState.currentSeriesName?.takeIf { it.isNotBlank() } ?: uiState.currentItemTitle,
            subtitle = if (!uiState.currentSeriesName.isNullOrBlank()) uiState.currentItemTitle else null,
            positionMs = currentPosition,
            durationMs = duration,
            statusBadge = localSyncUiState.attributionBadge(),
            titleFontSize = androidx.compose.ui.unit.TextUnit(42f, androidx.compose.ui.unit.TextUnitType.Sp),
            subtitleFontSize = androidx.compose.ui.unit.TextUnit(20f, androidx.compose.ui.unit.TextUnitType.Sp),
            clockFontSize = androidx.compose.ui.unit.TextUnit(28f, androidx.compose.ui.unit.TextUnitType.Sp),
            etaFontSize = androidx.compose.ui.unit.TextUnit(18f, androidx.compose.ui.unit.TextUnitType.Sp),
            logoSlot = uiState.currentItemLogoUri?.let { uri ->
                {
                    coil3.compose.AsyncImage(
                        model = uri,
                        contentDescription = null,
                        modifier = Modifier.heightIn(max = 120.dp).widthIn(max = 460.dp),
                        contentScale = ContentScale.Fit,
                    )
                }
            },
        )

        AnimatedVisibility(
            visible = !controlsVisible && !isPipMode && uiState.currentSegment != null && !showUpNext,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(bottom = 64.dp, end = 32.dp),
        ) {
            uiState.currentSegment?.let { segment ->
                Button(
                    onClick = { viewModel.skipSegment(segment) },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color.White.copy(alpha = 0.15f),
                        contentColor = Color.White,
                    ),
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Text(
                        text = stringResource(uiState.currentSkipButtonStringRes) + " \u23CE",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = showUpNext && !isPipMode,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(bottom = 48.dp, end = 48.dp),
        ) {
            nextEpisode?.let { ep ->
                TvUpNextCard(
                    nextEpisode = ep,
                    secondsRemaining = kotlin.math.ceil(upNextRemainingMs / 1000.0).toInt(),
                    fraction = (upNextRemainingMs.toFloat() / upNextThresholdMs).coerceIn(0f, 1f),
                    onPlayNow = {
                        viewModel.skipToNextItem()
                        nextUpDismissed = true
                    },
                    onCancel = { nextUpDismissed = true },
                    playNowFocusRequester = upNextFocusRequester,
                )
            }
        }

        val statsSnapshot =
            dev.jdtech.jellyfin.player.xr.rememberPlaybackStatsSnapshot(
                enabled = statsForNerdsEnabled && !isPipMode,
                player = player,
                viewModel = viewModel,
                subtitleEngineSummaryOverride =
                    when {
                        !uiState.visualSubtitlesEnabled -> "Off"
                        useLibass -> libassRenderer?.runtimeSummary(sinkLabel = "30fps") ?: "libass JNI (30fps)"
                        else -> "Media3 Cue Overlay"
                    },
            )
        if (statsSnapshot != null && !isPipMode) {
            dev.jdtech.jellyfin.player.xr.PlaybackStatsOverlay(
                snapshot = statsSnapshot,
                onClose = { statsForNerdsEnabled = false },
                modifier = Modifier.align(Alignment.TopStart).padding(top = 80.dp, start = 32.dp),
            )
        }

        val floatingTheaterBanner = theaterVolumeHud ?: theaterSnapshot?.lastToast
        if (floatingTheaterBanner != null && !isPipMode) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = Color.Black.copy(alpha = 0.82f),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 24.dp),
            ) {
                Text(
                    text = floatingTheaterBanner,
                    style = MaterialTheme.typography.titleMedium,
                    color = Color(0xFF4FC3F7),
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                )
            }
        }

        // Voice feedback overlay — top-center, parity with phone + XR.
        if (!isPipMode) {
            TvVoiceFeedbackOverlay(
                ui = voiceUi,
                partial = voicePartial,
                onDismiss = { voice.dismiss() },
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 120.dp),
            )
        }

        // Voice "search for…" results — a focusable list that plays on select.
        voiceSearchResults?.takeIf { !isPipMode }?.let { (query, results) ->
            TvVoiceSearchOverlay(
                query = query,
                results = results,
                onPlay = { item ->
                    voiceSearchResults = null
                    TvPlayerActivity.createIntentForSpatialItem(context, item)?.let(context::startActivity)
                },
                onDismiss = { voiceSearchResults = null },
                modifier = Modifier.align(Alignment.Center),
            )
        }
    }

    if (isPipMode) return

    when (activeDialog) {
        TvPlayerDialog.Audio ->
            TvTrackSelectionDialog(
                title = "Audio Track",
                player = player,
                trackType = C.TRACK_TYPE_AUDIO,
                onTrackSelected = { index ->
                    viewModel.switchToTrack(C.TRACK_TYPE_AUDIO, index)
                    activeDialog = null
                },
                onDismiss = { activeDialog = null },
                mediaStreams = uiState.currentMediaStreams,
                activeAudioStreamIndex = uiState.currentAudioStreamIndex,
                onAudioStreamSelected = { streamIndex ->
                    viewModel.changeAudioStream(streamIndex)
                    activeDialog = null
                },
            )
        TvPlayerDialog.Subtitle ->
            TvTrackSelectionDialog(
                title = "Subtitle Track",
                player = player,
                trackType = C.TRACK_TYPE_TEXT,
                onTrackSelected = { index ->
                    viewModel.switchToTrack(C.TRACK_TYPE_TEXT, index)
                    activeDialog = null
                },
                onDismiss = { activeDialog = null },
                mediaStreams = uiState.currentMediaStreams,
                onSearchSubtitles = { activeDialog = TvPlayerDialog.SearchSubtitles },
            )
        TvPlayerDialog.SearchSubtitles ->
            Dialog(onDismissRequest = { 
                activeDialog = null
                viewModel.clearSubtitleSearchState() 
            }) {
                TvSubtitleSearchDialogContent(
                    viewModel = viewModel,
                    onDismiss = { 
                        activeDialog = null
                        viewModel.clearSubtitleSearchState()
                    }
                )
            }
        TvPlayerDialog.Chapters ->
            TvChapterDialog(
                chapters = uiState.currentChapters,
                onSelectChapter = { index ->
                    viewModel.seekToChapterIndex(index)
                    activeDialog = null
                },
                onDismiss = { activeDialog = null },
            )
        TvPlayerDialog.Quality ->
            TvQualityDialog(
                currentMaxBitrate = viewModel.appPreferences.getValue(viewModel.appPreferences.playerMaxBitrate),
                transcodeReason = uiState.currentTranscodeReason,
                statsForNerdsEnabled = statsForNerdsEnabled,
                onToggleStatsForNerds = { statsForNerdsEnabled = !statsForNerdsEnabled },
                onSelectQuality = {
                    onSelectQuality(it)
                    activeDialog = null
                },
                onDismiss = { activeDialog = null },
            )
        TvPlayerDialog.Source ->
            TvSourceDialog(
                sources = availableSources,
                selectedSourceId = uiState.currentMediaSourceId,
                isLoading = sourcesLoading,
                onSelectSource = { sourceIndex ->
                    onSelectSource(sourceIndex)
                    activeDialog = null
                },
                onDismiss = { activeDialog = null },
            )
        TvPlayerDialog.SyncPlay -> {
            val currentItemForHost by viewModel.currentPlayerItemFlow.collectAsStateWithLifecycle()
            val resolvedMediaUri = viewModel.currentMediaUri?.toString()
                ?: currentItemForHost?.mediaSourceUri
            TvWatchTogetherDialog(
                sessionManager = localSyncSessionManager,
                jellyfinSyncPlayState = syncPlayState,
                canHostCurrentItem = !localSyncUiState.isGuest && currentItemForHost != null,
                currentMediaUriString = resolvedMediaUri,
                isCurrentItemJellyfin = currentItemForHost?.contentSource == dev.jdtech.jellyfin.player.core.domain.models.PlayerContentSource.JELLYFIN,
                canUseServerSyncPlay = viewModel.canUseServerSyncPlay(),
                autoStartOnOpen = openSyncPlayOnStart,
                preferredMode = preferredWatchTogetherMode,
                statsForNerdsEnabled = statsForNerdsEnabled,
                onToggleStatsForNerds = { statsForNerdsEnabled = !statsForNerdsEnabled },
                onStartLanHost = onStartLocalSyncLanHost,
                onRefreshJellyfinGroups = { viewModel.refreshSyncPlayGroups() },
                onCreateJellyfinGroup = { viewModel.createSyncPlayGroup() },
                onJoinJellyfinGroup = { viewModel.joinSyncPlayGroup(it) },
                onLeaveJellyfinGroup = { viewModel.leaveSyncPlayGroup() },
                onDismiss = { activeDialog = null },
            )
        }
        TvPlayerDialog.Sync -> {
            val tvAutoSyncEligibility = tvAutoSyncController.checkEligibility(theaterSnapshot)
            TvSyncDialog(
                subtitleOffsetMs = subtitleOffsetMs,
                audioOffsetMs = audioOffsetMs,
                onAdjustSubtitleOffset = { viewModel.adjustSubtitleOffsetMs(it) },
                onResetSubtitleOffset = { viewModel.setSubtitleOffsetMs(0L) },
                onAdjustAudioOffset = { viewModel.adjustAudioOffsetMs(it) },
                onResetAudioOffset = { viewModel.setAudioOffsetMs(0L) },
                theaterSnapshot = theaterSnapshot,
                onEmitTheaterEvent = { SplitAvTheaterBridge.emitClientEvent(it) },
                autoSyncDisabledReason = if (theaterSnapshot?.active == true && !tvAutoSyncEligibility.canRun) {
                    tvAutoSyncEligibility.userMessage
                } else {
                    null
                },
                onTriggerAutoSync = if (theaterSnapshot?.active == true) triggerTvAutoSync else null,
                onDismiss = { activeDialog = null },
            )
        }
        TvPlayerDialog.TheaterRoom ->
            TvTheaterRoomSwitchDialog(
                theaterSnapshot = theaterSnapshot,
                onSelectRoom = { receiverId ->
                    SplitAvTheaterBridge.emitClientEvent(TheaterClientEvent.SwitchRoom(receiverId))
                    activeDialog = null
                },
                onDismiss = { activeDialog = null },
            )
        null -> Unit
    }
}

private enum class TvPlayerDialog {
    Audio,
    Subtitle,
    SearchSubtitles,
    Chapters,
    Quality,
    Source,
    SyncPlay,
    Sync,
    TheaterRoom,
}

@Composable
private fun TvTheaterRoomSwitchDialog(
    theaterSnapshot: TheaterSessionSnapshot?,
    onSelectRoom: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val rooms = theaterSnapshot?.availableRooms.orEmpty()
    val localSelected = theaterSnapshot?.active != true
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Switch Theater Audio Room") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                rooms.forEach { room ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectRoom(room.receiverId) }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = room.isCurrent,
                            onClick = { onSelectRoom(room.receiverId) },
                        )
                        Spacer(Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = room.roomName,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = if (room.isCurrent) FontWeight.Bold else FontWeight.Normal,
                            )
                            if (room.layout.isNotBlank()) {
                                Text(
                                    text = room.layout,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSelectRoom(TheaterClientEvent.LOCAL_AUDIO_RECEIVER_ID) }
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = localSelected,
                        onClick = { onSelectRoom(TheaterClientEvent.LOCAL_AUDIO_RECEIVER_ID) },
                    )
                    Spacer(Modifier.width(8.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "This TV",
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = if (localSelected) FontWeight.Bold else FontWeight.Normal,
                        )
                        Text(
                            text = "Play audio through TV speakers / HDMI ARC",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Close")
            }
        },
    )
}

// Offer the Up Next card in the last 30 seconds of an episode (or during outro credits) —
// same window the XR next-episode panel uses (SpatialPlayerScreen.NEXT_EPISODE_THRESHOLD_MS), so
// the autoplay affordance is consistent across surfaces.
private const val TV_NEXT_EPISODE_THRESHOLD_MS = 30 * 1_000L

/**
 * UpNextCard (design components/tv/UpNextCard.jsx): a glass card that slides in
 * over the player bottom-right as an episode ends. Shows the next item's still,
 * an "UP NEXT" eyebrow, the title + series/episode line, and a Play Now button
 * wrapping a countdown ring (fills as the remaining time drops), plus Cancel.
 * The host owns the timer (`secondsRemaining` / `fraction`) and the actions.
 */
@Composable
private fun TvUpNextCard(
    nextEpisode: PlayerItem,
    secondsRemaining: Int,
    fraction: Float,
    onPlayNow: () -> Unit,
    onCancel: () -> Unit,
    playNowFocusRequester: FocusRequester,
) {
    val episodeLabel =
        nextEpisode.parentIndexNumber?.let { s ->
            nextEpisode.indexNumber?.let { ep -> "S${s}E$ep" }
        }
    val supporting =
        listOfNotNull(nextEpisode.seriesName, episodeLabel)
            .joinToString("  ·  ")
            .takeIf { it.isNotBlank() }
    Surface(
        shape = RoundedCornerShape(28.dp),
        color = Color(0xF20D1824),
        modifier = Modifier.width(500.dp),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Box(
                modifier = Modifier
                    .width(150.dp)
                    .height(84.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xFF0F1720)),
            ) {
                nextEpisode.backdropImageUri?.let { uri ->
                    coil3.compose.AsyncImage(
                        model = uri,
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop,
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "UP NEXT",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.sp,
                )
                Text(
                    text = nextEpisode.name,
                    style = MaterialTheme.typography.titleLarge,
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                supporting?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White.copy(alpha = 0.7f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.height(2.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TvUpNextPlayButton(
                        secondsRemaining = secondsRemaining,
                        fraction = fraction,
                        onClick = onPlayNow,
                        modifier = Modifier.focusRequester(playNowFocusRequester),
                    )
                    TvOverlayTextButton(label = "Cancel", onClick = onCancel)
                }
            }
        }
    }
}

@Composable
private fun TvUpNextPlayButton(
    secondsRemaining: Int,
    fraction: Float,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val container = if (isFocused) Color.White else MaterialTheme.colorScheme.primary
    val content = if (isFocused) Color.Black else MaterialTheme.colorScheme.onPrimary
    Surface(
        onClick = onClick,
        modifier = modifier.height(48.dp),
        shape = RoundedCornerShape(999.dp),
        color = container,
        contentColor = content,
        interactionSource = interactionSource,
    ) {
        Row(
            modifier = Modifier.padding(start = 6.dp, end = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(modifier = Modifier.size(36.dp), contentAlignment = Alignment.Center) {
                Canvas(modifier = Modifier.size(36.dp)) {
                    val stroke = 3.dp.toPx()
                    drawArc(
                        color = content.copy(alpha = 0.25f),
                        startAngle = -90f,
                        sweepAngle = 360f,
                        useCenter = false,
                        style = androidx.compose.ui.graphics.drawscope.Stroke(
                            width = stroke,
                            cap = androidx.compose.ui.graphics.StrokeCap.Round,
                        ),
                    )
                    drawArc(
                        color = content,
                        startAngle = -90f,
                        sweepAngle = 360f * fraction.coerceIn(0f, 1f),
                        useCenter = false,
                        style = androidx.compose.ui.graphics.drawscope.Stroke(
                            width = stroke,
                            cap = androidx.compose.ui.graphics.StrokeCap.Round,
                        ),
                    )
                }
                Icon(
                    painter = painterResource(CoreR.drawable.ic_play),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
            }
            Text(
                text = "Play Now · ${secondsRemaining}s",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
private fun TvControllerOverlay(
    player: Player,
    viewModel: PlayerViewModel,
    uiState: PlayerViewModel.UiState,
    isPlaying: Boolean,
    currentPosition: Long,
    duration: Long,
    availableSources: List<SpatialFinSource>,
    sourcesLoading: Boolean,
    theaterSnapshot: TheaterSessionSnapshot?,
    localSyncUiState: dev.spatialfin.localsync.service.LocalSyncUiState,
    onFoldBackToLocal: () -> Unit,
    onBackClick: () -> Unit,
    playPauseFocusRequester: FocusRequester,
    onOpenDialog: (TvPlayerDialog) -> Unit,
    onSelectQuality: (Long) -> Unit,
    onSelectSource: (Int) -> Unit,
    onInteraction: () -> Unit,
    voiceAvailable: Boolean,
    onVoice: () -> Unit,
) {
    val overlayAlpha by animateFloatAsState(targetValue = 1f, label = "tvControlsAlpha")
    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.28f * overlayAlpha)),
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .padding(20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TvOverlayTextButton(
                label = "Back",
                onClick = {
                    onInteraction()
                    onBackClick()
                },
            )
            Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
                val pauseLogoUri = uiState.currentItemLogoUri?.takeIf { !isPlaying }
                if (pauseLogoUri != null) {
                    coil3.compose.AsyncImage(
                        model = pauseLogoUri,
                        contentDescription = uiState.currentItemTitle,
                        modifier = Modifier.heightIn(max = 72.dp).widthIn(max = 360.dp),
                        contentScale = ContentScale.Fit,
                        alignment = Alignment.CenterStart,
                    )
                } else {
                    Text(
                        text = uiState.currentItemTitle,
                        style = MaterialTheme.typography.titleLarge,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                buildPlayerSubtitle(uiState)?.let { subtitle ->
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White.copy(alpha = 0.82f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                uiState.currentPlaybackInfoLabel?.let { label ->
                    Spacer(Modifier.height(4.dp))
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
        }

        if (theaterSnapshot != null && (theaterSnapshot.active || theaterSnapshot.availableRooms.isNotEmpty())) {
            val activeRoomName = if (theaterSnapshot.active) {
                theaterSnapshot.availableRooms.firstOrNull { it.isCurrent }?.roomName
                    ?: theaterSnapshot.serverName?.takeIf { it.isNotBlank() }
                    ?: "Theater"
            } else {
                "This TV"
            }
            val atmosBadge = if (theaterSnapshot.active) {
                TheaterHudHelpers.formatAtmosBadge(theaterSnapshot.telemetry)
            } else {
                null
            }
            val nextUpmix = TheaterHudHelpers.nextUpmixMode(theaterSnapshot.upmixMode)
            val upmixLabel = TheaterHudHelpers.upmixModeLabel(theaterSnapshot.upmixMode)
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = Color.Black.copy(alpha = 0.78f),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 104.dp, start = 24.dp, end = 24.dp),
            ) {
                Row(
                    modifier = Modifier
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (theaterSnapshot.availableRooms.isNotEmpty()) {
                        TvOverlayTextButton(
                            label = "Room: $activeRoomName \u25BE",
                            onClick = {
                                onInteraction()
                                onOpenDialog(TvPlayerDialog.TheaterRoom)
                            },
                        )
                    }
                    if (theaterSnapshot.active) {
                        val badgeText = atmosBadge
                            ?: theaterSnapshot.telemetry.activeDecodeChain
                            ?: theaterSnapshot.serverName
                            ?: "Theater Audio"
                        val isFallback = theaterSnapshot.telemetry.fallbackActive
                        Text(
                            text = badgeText,
                            style = MaterialTheme.typography.labelLarge,
                            color = if (isFallback) Color(0xFFFFB74D) else Color(0xFF4FC3F7),
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 6.dp),
                        )
                        TvOverlayTextButton(
                            label = if (theaterSnapshot.eqBypass) "EQ: Bypass" else "EQ: On",
                            onClick = {
                                onInteraction()
                                SplitAvTheaterBridge.emitClientEvent(
                                    TheaterClientEvent.SetEqBypass(!theaterSnapshot.eqBypass),
                                )
                            },
                        )
                        TvOverlayTextButton(
                            label = upmixLabel,
                            onClick = {
                                onInteraction()
                                SplitAvTheaterBridge.emitClientEvent(
                                    TheaterClientEvent.SetUpmixMode(nextUpmix),
                                )
                            },
                        )
                        when (theaterSnapshot.telemetry.volumeControl) {
                            "hardware_fixed" -> {
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = Color.White.copy(alpha = 0.08f),
                                ) {
                                    Text(
                                        text = TheaterHudHelpers.formatVolumeControlLabel(
                                            volumeControl = theaterSnapshot.telemetry.volumeControl,
                                            masterVolume = theaterSnapshot.masterVolume,
                                            muted = theaterSnapshot.muted,
                                        ),
                                        style = MaterialTheme.typography.labelLarge,
                                        color = Color.White.copy(alpha = 0.85f),
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    )
                                }
                            }
                            "cec" -> {
                                TvOverlayTextButton(
                                    label = "Vol \u2212",
                                    onClick = {
                                        onInteraction()
                                        SplitAvTheaterBridge.emitClientEvent(
                                            TheaterClientEvent.CecVolumeStep("volume_down"),
                                        )
                                    },
                                )
                                TvOverlayTextButton(
                                    label = "Vol +",
                                    onClick = {
                                        onInteraction()
                                        SplitAvTheaterBridge.emitClientEvent(
                                            TheaterClientEvent.CecVolumeStep("volume_up"),
                                        )
                                    },
                                )
                                TvOverlayTextButton(
                                    label = "Mute",
                                    onClick = {
                                        onInteraction()
                                        SplitAvTheaterBridge.emitClientEvent(
                                            TheaterClientEvent.CecVolumeStep("mute_toggle"),
                                        )
                                    },
                                )
                            }
                            else -> {
                                TvOverlayTextButton(
                                    label = TheaterHudHelpers.formatVolumeControlLabel(
                                        volumeControl = theaterSnapshot.telemetry.volumeControl,
                                        masterVolume = theaterSnapshot.masterVolume,
                                        muted = theaterSnapshot.muted,
                                    ),
                                    onClick = {
                                        onInteraction()
                                        SplitAvTheaterBridge.emitClientEvent(
                                            TheaterClientEvent.SetMuted(!theaterSnapshot.muted),
                                        )
                                    },
                                )
                            }
                        }
                        TvOverlayTextButton(
                            label = "TV Audio",
                            onClick = {
                                onInteraction()
                                onFoldBackToLocal()
                            },
                        )
                    } else if (
                        theaterSnapshot.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.FOLDED_BACK_LOCAL &&
                        theaterSnapshot.canRetryRoom
                    ) {
                        val retryRoom = theaterSnapshot.availableRooms.firstOrNull { it.isCurrent }?.roomName
                            ?: theaterSnapshot.serverName
                            ?: "Room"
                        TvOverlayTextButton(
                            label = TheaterHudHelpers.retryButtonLabel(theaterSnapshot.phase, retryRoom),
                            onClick = {
                                onInteraction()
                                SplitAvTheaterBridge.emitClientEvent(TheaterClientEvent.ReconnectRequested)
                            },
                        )
                    }
                }
            }
        }

        // Bottom transport (design ui_kits/tv/TvPlayerScreen.jsx): the scrubber
        // with timecodes, then one control row — left transport cluster, right
        // options cluster — all circular glass icon buttons.
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = 56.dp, vertical = 40.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            uiState.currentSegment?.let { segment ->
                TvOverlayTextButton(
                    label = stringResource(uiState.currentSkipButtonStringRes),
                    onClick = {
                        onInteraction()
                        viewModel.skipSegment(segment)
                    },
                    modifier = Modifier.align(Alignment.End),
                )
            }

            ProgressSection(
                uiState = uiState,
                player = player,
                currentPosition = currentPosition,
                duration = duration,
                resetAutoHide = onInteraction,
                onSeekTo = if (localSyncUiState.active) {
                    { targetMs -> viewModel.localSyncCoordinator?.onUserSeek(targetMs) }
                } else {
                    null
                },
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Left: transport cluster
                Row(
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (uiState.currentChapters.isNotEmpty()) {
                        TvTransportIconButton(
                            iconRes = CoreR.drawable.ic_skip_back,
                            contentDescription = "Previous chapter",
                            onClick = {
                                onInteraction()
                                viewModel.seekToPreviousChapter()
                            },
                        )
                    }
                    TvTransportIconButton(
                        iconRes = CoreR.drawable.ic_rewind,
                        contentDescription = "Rewind",
                        onClick = {
                            onInteraction()
                            if (localSyncUiState.active) {
                                val backInc = viewModel.appPreferences.getValue(viewModel.appPreferences.playerSeekBackInc)
                                viewModel.localSyncCoordinator?.onUserSeek((player.currentPosition - backInc).coerceAtLeast(0L))
                            } else {
                                player.seekBack()
                            }
                        },
                    )
                    TvTransportIconButton(
                        iconRes = if (isPlaying) CoreR.drawable.ic_pause else CoreR.drawable.ic_play,
                        contentDescription = if (isPlaying) "Pause" else "Play",
                        modifier = Modifier.focusRequester(playPauseFocusRequester),
                        large = true,
                        onClick = {
                            onInteraction()
                            if (localSyncUiState.active) {
                                if (isPlaying) {
                                    viewModel.localSyncCoordinator?.onUserPause()
                                } else {
                                    viewModel.localSyncCoordinator?.onUserPlay()
                                }
                            } else {
                                if (isPlaying) player.pause() else player.play()
                            }
                        },
                    )
                    TvTransportIconButton(
                        iconRes = CoreR.drawable.ic_fast_forward,
                        contentDescription = "Forward",
                        onClick = {
                            onInteraction()
                            if (localSyncUiState.active) {
                                val fwdInc = viewModel.appPreferences.getValue(viewModel.appPreferences.playerSeekForwardInc)
                                val maxDur = duration.takeIf { it > 0L } ?: Long.MAX_VALUE
                                viewModel.localSyncCoordinator?.onUserSeek((player.currentPosition + fwdInc).coerceAtMost(maxDur))
                            } else {
                                player.seekForward()
                            }
                        },
                    )
                    if (uiState.currentChapters.isNotEmpty()) {
                        TvTransportIconButton(
                            iconRes = CoreR.drawable.ic_skip_forward,
                            contentDescription = "Next chapter",
                            onClick = {
                                onInteraction()
                                viewModel.seekToNextChapter()
                            },
                        )
                    }
                }

                // Right: options cluster — same dialogs as before, now icons
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (voiceAvailable) {
                        TvTransportIconButton(
                            iconRes = CoreR.drawable.ic_microphone,
                            contentDescription = "Voice",
                            onClick = onVoice,
                        )
                    }
                    TvTransportIconButton(
                        iconRes = CoreR.drawable.ic_closed_caption,
                        contentDescription = "Subtitles",
                        onClick = {
                            onInteraction()
                            onOpenDialog(TvPlayerDialog.Subtitle)
                        },
                    )
                    TvTransportIconButton(
                        iconRes = CoreR.drawable.ic_volume,
                        contentDescription = "Audio track",
                        onClick = {
                            onInteraction()
                            onOpenDialog(TvPlayerDialog.Audio)
                        },
                    )
                    TvTransportIconButton(
                        iconRes = CoreR.drawable.ic_arrow_down_up,
                        contentDescription = "Sync offsets",
                        onClick = {
                            onInteraction()
                            onOpenDialog(TvPlayerDialog.Sync)
                        },
                    )
                    if (uiState.currentChapters.isNotEmpty()) {
                        TvTransportIconButton(
                            iconRes = CoreR.drawable.ic_logs,
                            contentDescription = "Chapters",
                            onClick = {
                                onInteraction()
                                onOpenDialog(TvPlayerDialog.Chapters)
                            },
                        )
                    }
                    TvTransportIconButton(
                        iconRes = CoreR.drawable.ic_watch_together,
                        contentDescription = "Watch Together",
                        onClick = {
                            onInteraction()
                            onOpenDialog(TvPlayerDialog.SyncPlay)
                        },
                    )
                    if (!localSyncUiState.isGuest && !uiState.currentItemId.isNullOrBlank() && !uiState.currentItemKind.isNullOrBlank()) {
                        TvTransportIconButton(
                            iconRes = CoreR.drawable.ic_gauge,
                            contentDescription = "Quality",
                            onClick = {
                                onInteraction()
                                onOpenDialog(TvPlayerDialog.Quality)
                            },
                        )
                    }
                    if (!localSyncUiState.isGuest && (sourcesLoading || availableSources.size > 1)) {
                        TvTransportIconButton(
                            iconRes = CoreR.drawable.ic_film,
                            contentDescription = "Media source",
                            onClick = {
                                onInteraction()
                                onOpenDialog(TvPlayerDialog.Source)
                            },
                        )
                    }
                    if (!localSyncUiState.isGuest) {
                        TvTransportIconButton(
                            iconRes = CoreR.drawable.ic_sparkles,
                            contentDescription = "Auto quality",
                            onClick = {
                                onInteraction()
                                onSelectQuality(0L)
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TvOverlayTextButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    TextButton(
        onClick = onClick,
        modifier = modifier,
        interactionSource = interactionSource,
        colors =
            ButtonDefaults.textButtonColors(
                containerColor =
                    if (isFocused) {
                        Color.White.copy(alpha = 0.18f)
                    } else {
                        Color.Transparent
                    },
                contentColor = Color.White,
            ),
    ) {
        Text(
            text = label, 
            color = Color.White,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun TvTransportIconButton(
    iconRes: Int,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    large: Boolean = false,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val size = if (large) 72.dp else 56.dp
    val iconSize = if (large) 36.dp else 26.dp
    val background =
        if (isFocused) MaterialTheme.colorScheme.primary
        else Color.White.copy(alpha = 0.12f)
    val contentColor = if (isFocused) Color.White else Color.White.copy(alpha = 0.92f)
    Box(
        modifier = modifier
            .size(size)
            .clip(androidx.compose.foundation.shape.CircleShape)
            .background(background)
            .onPreviewKeyEvent { keyEvent ->
                val native = keyEvent.nativeKeyEvent
                if (
                    native.action == AndroidKeyEvent.ACTION_DOWN &&
                    native.repeatCount == 0 &&
                    (
                        native.keyCode == AndroidKeyEvent.KEYCODE_DPAD_CENTER ||
                            native.keyCode == AndroidKeyEvent.KEYCODE_ENTER ||
                            native.keyCode == AndroidKeyEvent.KEYCODE_NUMPAD_ENTER
                    )
                ) {
                    onClick()
                    true
                } else {
                    false
                }
            }
            .focusable(interactionSource = interactionSource)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = contentDescription,
            modifier = Modifier.size(iconSize),
            tint = contentColor,
        )
    }
}

@Composable
private fun TvVoiceFeedbackOverlay(
    ui: TvVoiceUi,
    partial: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    LaunchedEffect(ui) {
        if (ui is TvVoiceUi.Answered || ui is TvVoiceUi.Error) {
            delay(6000L)
            onDismiss()
        }
    }
    AnimatedVisibility(
        visible = ui !is TvVoiceUi.Idle,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier,
    ) {
        val accent = if (ui is TvVoiceUi.Error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
        val label = when (ui) {
            is TvVoiceUi.Listening -> "Listening…"
            is TvVoiceUi.Processing -> "Thinking…"
            else -> null
        }
        val body = when (ui) {
            is TvVoiceUi.Listening -> partial.takeIf { it.isNotBlank() }
            is TvVoiceUi.Answered -> ui.text
            is TvVoiceUi.Error -> ui.text
            else -> null
        }
        Surface(shape = RoundedCornerShape(28.dp), color = Color(0xF20D1824), modifier = Modifier.widthIn(max = 760.dp)) {
            Row(
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                if (ui is TvVoiceUi.Processing) {
                    androidx.compose.material3.CircularProgressIndicator(modifier = Modifier.size(30.dp), color = accent, strokeWidth = 3.dp)
                } else {
                    Box(
                        modifier = Modifier.size(42.dp).clip(androidx.compose.foundation.shape.CircleShape).background(accent.copy(alpha = 0.18f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(painterResource(CoreR.drawable.ic_microphone), contentDescription = null, modifier = Modifier.size(22.dp), tint = accent)
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    label?.let { Text(it, color = accent, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold) }
                    body?.let { Text(it, color = Color.White, style = MaterialTheme.typography.titleMedium, maxLines = 4, overflow = TextOverflow.Ellipsis) }
                }
            }
        }
    }
}

@Composable
private fun TvVoiceSearchOverlay(
    query: String,
    results: List<SpatialFinItem>,
    onPlay: (SpatialFinItem) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onDismiss)
    val firstRowFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        delay(80L)
        runCatching { firstRowFocus.requestFocus() }
    }
    Surface(
        modifier = modifier.widthIn(max = 720.dp).heightIn(max = 560.dp),
        shape = RoundedCornerShape(28.dp),
        color = Color(0xF20D1824),
    ) {
        Column(modifier = Modifier.padding(28.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("Results for “$query”", style = MaterialTheme.typography.titleLarge, color = Color.White, fontWeight = FontWeight.Bold)
            if (results.isEmpty()) {
                Text("No matches.", color = Color.White.copy(alpha = 0.7f))
            } else {
                androidx.compose.foundation.lazy.LazyColumn(
                    modifier = Modifier.weight(1f, fill = false),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(results.take(20)) { item ->
                        val isFirst = item.id == results.first().id
                        TvVoiceSearchRow(
                            item = item,
                            modifier = if (isFirst) Modifier.focusRequester(firstRowFocus) else Modifier,
                            onClick = { onPlay(item) },
                        )
                    }
                }
            }
            TvOverlayTextButton(label = "Close", onClick = onDismiss, modifier = Modifier.align(Alignment.End))
        }
    }
}

@Composable
private fun TvVoiceSearchRow(item: SpatialFinItem, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    Row(
        modifier = modifier
            .fillMaxWidth()
            .focusable(interactionSource = interactionSource)
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .background(
                if (isFocused) MaterialTheme.colorScheme.primary.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.05f),
                RoundedCornerShape(14.dp),
            )
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(painterResource(CoreR.drawable.ic_play), contentDescription = null, modifier = Modifier.size(20.dp), tint = Color.White)
        Text(item.name, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun TvTrackSelectionDialog(
    title: String,
    player: Player,
    trackType: Int,
    onTrackSelected: (Int) -> Unit,
    onDismiss: () -> Unit,
    onSearchSubtitles: (() -> Unit)? = null,
    mediaStreams: List<dev.jdtech.jellyfin.models.SpatialFinMediaStream> = emptyList(),
    activeAudioStreamIndex: Int? = null,
    onAudioStreamSelected: ((Int) -> Unit)? = null,
) {
    val trackGroups = player.currentTracks.groups.filter { it.type == trackType }
    // See serverSideAudioTracks: while the server transcodes it delivers one
    // audio track, so switching language means asking Jellyfin for a different
    // stream rather than re-pointing the local track selector.
    val serverAudioTracks = remember(trackGroups, mediaStreams, activeAudioStreamIndex, trackType) {
        if (trackType != C.TRACK_TYPE_AUDIO || onAudioStreamSelected == null) {
            emptyList()
        } else {
            serverSideAudioTracks(trackGroups, mediaStreams, activeAudioStreamIndex)
        }
    }
    val trackNames = trackGroups.getTrackNames(mediaStreams)
    val selectedIndex = trackGroups.indexOfFirst { it.isSelected }
    val initialFocusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        initialFocusRequester.requestFocus()
    }

    Dialog(onDismissRequest = onDismiss) {
        TvDialogSurface(
            title = title,
            onDismiss = onDismiss,
            width = 460.dp,
            onSearchSubtitles = onSearchSubtitles,
            trackType = trackType,
        ) {
            if (serverAudioTracks.isNotEmpty()) {
                serverAudioTracks.forEachIndexed { index, track ->
                    TvDialogOptionRow(
                        label = track.label,
                        selected = track.isSelected,
                        supportingText = track.detail,
                        onClick = { onAudioStreamSelected?.invoke(track.streamIndex) },
                        modifier = if (index == 0) Modifier.focusRequester(initialFocusRequester) else Modifier,
                    )
                }
            } else {
                // Audio always has a track playing; only subtitles can be turned off.
                if (trackType == C.TRACK_TYPE_TEXT) {
                    TvDialogOptionRow(
                        label = "None",
                        selected = selectedIndex == -1,
                        onClick = { onTrackSelected(-1) },
                        modifier = Modifier.focusRequester(initialFocusRequester),
                    )
                }
                trackNames.forEachIndexed { index, name ->
                    TvDialogOptionRow(
                        label = name,
                        selected = index == selectedIndex,
                        onClick = { onTrackSelected(index) },
                        modifier = if (index == 0 && trackType != C.TRACK_TYPE_TEXT) {
                            Modifier.focusRequester(initialFocusRequester)
                        } else {
                            Modifier
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun TvChapterDialog(
    chapters: List<PlayerChapter>,
    onSelectChapter: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val initialFocusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        initialFocusRequester.requestFocus()
    }

    Dialog(onDismissRequest = onDismiss) {
        TvDialogSurface(
            title = "Chapters",
            onDismiss = onDismiss,
            width = 460.dp,
        ) {
            chapters.forEachIndexed { index, chapter ->
                TvDialogOptionRow(
                    label = chapter.name?.ifBlank { "Chapter ${index + 1}" } ?: "Chapter ${index + 1}",
                    selected = false,
                    supportingText = formatTime(chapter.startPosition),
                    onClick = { onSelectChapter(index) },
                    modifier = if (index == 0) Modifier.focusRequester(initialFocusRequester) else Modifier,
                )
            }
        }
    }
}

@Composable
private fun TvSourceDialog(
    sources: List<SpatialFinSource>,
    selectedSourceId: String?,
    isLoading: Boolean,
    onSelectSource: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val initialFocusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        initialFocusRequester.requestFocus()
    }

    Dialog(onDismissRequest = onDismiss) {
        TvDialogSurface(
            title = "Media Source",
            onDismiss = onDismiss,
            width = 520.dp,
        ) {
            when {
                isLoading -> Text("Loading sources...", color = Color.White.copy(alpha = 0.8f))
                sources.isEmpty() -> Text("No alternate sources available.", color = Color.White.copy(alpha = 0.8f))
                else -> {
                    sources.forEachIndexed { index, source ->
                        TvDialogOptionRow(
                            label = source.name.ifBlank { "Source ${index + 1}" },
                            selected = source.id == selectedSourceId,
                            supportingText = buildSourceDescription(source),
                            onClick = { onSelectSource(index) },
                            modifier = if (index == 0) Modifier.focusRequester(initialFocusRequester) else Modifier,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TvQualityDialog(
    currentMaxBitrate: Long,
    transcodeReason: String? = null,
    statsForNerdsEnabled: Boolean = false,
    onToggleStatsForNerds: () -> Unit = {},
    onSelectQuality: (Long) -> Unit,
    onDismiss: () -> Unit,
) {
    val currentOption = QualityOption.fromBps(currentMaxBitrate)
    val initialFocusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        initialFocusRequester.requestFocus()
    }

    Dialog(onDismissRequest = onDismiss) {
        TvDialogSurface(
            title = "Playback Quality",
            onDismiss = onDismiss,
            width = 460.dp,
        ) {
            if (transcodeReason != null) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f),
                    modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                ) {
                    Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            painter = painterResource(CoreR.drawable.ic_info),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = transcodeReason,
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White.copy(alpha = 0.9f),
                        )
                    }
                }
            }
            QualityOption.entries.forEachIndexed { index, option ->
                TvDialogOptionRow(
                    label = stringResource(option.labelRes),
                    selected = currentOption == option,
                    onClick = { onSelectQuality(option.bps) },
                    modifier = if (index == 0) Modifier.focusRequester(initialFocusRequester) else Modifier,
                )
            }
            TvDialogOptionRow(
                label = "Stats for Nerds",
                selected = statsForNerdsEnabled,
                supportingText = if (statsForNerdsEnabled) "Visible" else "Hidden",
                onClick = onToggleStatsForNerds,
            )
        }
    }
}

@Composable
private fun TvSyncDialog(
    subtitleOffsetMs: Long,
    audioOffsetMs: Long,
    onAdjustSubtitleOffset: (Long) -> Unit,
    onResetSubtitleOffset: () -> Unit,
    onAdjustAudioOffset: (Long) -> Unit,
    onResetAudioOffset: () -> Unit,
    theaterSnapshot: TheaterSessionSnapshot? = null,
    onEmitTheaterEvent: (TheaterClientEvent) -> Unit = {},
    autoSyncDisabledReason: String? = null,
    onTriggerAutoSync: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val initialFocusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        initialFocusRequester.requestFocus()
    }

    val theaterActive = theaterSnapshot?.active == true

    Dialog(onDismissRequest = onDismiss) {
        TvDialogSurface(
            title = if (theaterActive) "Theater Audio & Subtitle Sync" else "Audio & Subtitle Sync",
            onDismiss = onDismiss,
            width = 620.dp,
        ) {
            val subtitleFormatted = if (subtitleOffsetMs > 0) "+${subtitleOffsetMs} ms" else "$subtitleOffsetMs ms"
            Text(
                text = "Subtitle Offset: $subtitleFormatted",
                style = MaterialTheme.typography.titleMedium,
                color = Color.White,
                fontWeight = FontWeight.SemiBold,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TvOverlayTextButton(
                    label = "-500ms",
                    onClick = { onAdjustSubtitleOffset(-500L) },
                    modifier = Modifier.focusRequester(initialFocusRequester),
                )
                TvOverlayTextButton(label = "-100ms", onClick = { onAdjustSubtitleOffset(-100L) })
                TvOverlayTextButton(label = "0ms", onClick = onResetSubtitleOffset)
                TvOverlayTextButton(label = "+100ms", onClick = { onAdjustSubtitleOffset(100L) })
                TvOverlayTextButton(label = "+500ms", onClick = { onAdjustSubtitleOffset(500L) })
            }

            Spacer(Modifier.height(12.dp))

            if (theaterActive && theaterSnapshot != null) {
                val telemetry = theaterSnapshot.telemetry
                val serverDelayUs = (telemetry.effectiveHwDelayUs ?: 0L).coerceIn(0L, 500_000L)
                var localDelayUs by remember(theaterSnapshot.sessionId, serverDelayUs) {
                    mutableStateOf(serverDelayUs)
                }
                val roomName = theaterSnapshot.serverName?.takeIf { it.isNotBlank() } ?: "Room"
                val modeLabel = if (telemetry.rendererMode == "hdmi_bitstream") {
                    val c = (telemetry.bitstreamCodec ?: telemetry.codecActive)?.uppercase().orEmpty()
                    if (c.isNotBlank()) "$c Bitstream" else "HDMI Bitstream"
                } else {
                    "LPCM"
                }
                val sourceLabel = when (telemetry.hwDelaySource?.lowercase()) {
                    "auto_sync" -> "Auto-Sync"
                    "manual" -> "Manual"
                    "chirp" -> "Chirp"
                    else -> "Default"
                }

                Text(
                    text = "Theater Sync ($modeLabel): ${localDelayUs / 1_000L} ms ($sourceLabel)",
                    style = MaterialTheme.typography.titleMedium,
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Positive advances room audio; negative delays it (0–500 ms).",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = 0.7f),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TvOverlayTextButton(
                        label = "-100ms",
                        onClick = {
                            val next = (localDelayUs - 100_000L).coerceIn(0L, 500_000L)
                            localDelayUs = next
                            onEmitTheaterEvent(TheaterClientEvent.AdjustTheaterSyncDelay(next, persist = false))
                        },
                    )
                    TvOverlayTextButton(
                        label = "-25ms",
                        onClick = {
                            val next = (localDelayUs - 25_000L).coerceIn(0L, 500_000L)
                            localDelayUs = next
                            onEmitTheaterEvent(TheaterClientEvent.AdjustTheaterSyncDelay(next, persist = false))
                        },
                    )
                    TvOverlayTextButton(
                        label = "+25ms",
                        onClick = {
                            val next = (localDelayUs + 25_000L).coerceIn(0L, 500_000L)
                            localDelayUs = next
                            onEmitTheaterEvent(TheaterClientEvent.AdjustTheaterSyncDelay(next, persist = false))
                        },
                    )
                    TvOverlayTextButton(
                        label = "+100ms",
                        onClick = {
                            val next = (localDelayUs + 100_000L).coerceIn(0L, 500_000L)
                            localDelayUs = next
                            onEmitTheaterEvent(TheaterClientEvent.AdjustTheaterSyncDelay(next, persist = false))
                        },
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TvOverlayTextButton(
                        label = "Save for $roomName",
                        onClick = {
                            onEmitTheaterEvent(
                                TheaterClientEvent.AdjustTheaterSyncDelay(
                                    delayUs = localDelayUs,
                                    persist = true,
                                    source = "manual",
                                ),
                            )
                        },
                    )
                    TvOverlayTextButton(
                        label = "Reset Learned",
                        onClick = {
                            onEmitTheaterEvent(TheaterClientEvent.ResetTheaterSyncDelays(key = null))
                        },
                    )
                    if (onTriggerAutoSync != null && autoSyncDisabledReason == null) {
                        TvOverlayTextButton(
                            label = "Auto-Sync",
                            onClick = {
                                onDismiss()
                                onTriggerAutoSync()
                            },
                        )
                    }
                }
                if (autoSyncDisabledReason != null) {
                    Text(
                        text = autoSyncDisabledReason,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFFFB74D),
                    )
                }

                Spacer(Modifier.height(8.dp))

                val displayOffsetMs = theaterSnapshot.clientDisplayOffsetMs.coerceIn(-300, 300)
                val displayFormatted = if (displayOffsetMs > 0) "+${displayOffsetMs} ms" else "$displayOffsetMs ms"
                Text(
                    text = "Device Display Offset: $displayFormatted",
                    style = MaterialTheme.typography.titleMedium,
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TvOverlayTextButton(
                        label = "-50ms",
                        onClick = {
                            onEmitTheaterEvent(TheaterClientEvent.SetClientDisplayOffset((displayOffsetMs - 50).coerceIn(-300, 300)))
                        },
                    )
                    TvOverlayTextButton(
                        label = "-10ms",
                        onClick = {
                            onEmitTheaterEvent(TheaterClientEvent.SetClientDisplayOffset((displayOffsetMs - 10).coerceIn(-300, 300)))
                        },
                    )
                    TvOverlayTextButton(
                        label = "0ms",
                        onClick = { onEmitTheaterEvent(TheaterClientEvent.SetClientDisplayOffset(0)) },
                    )
                    TvOverlayTextButton(
                        label = "+10ms",
                        onClick = {
                            onEmitTheaterEvent(TheaterClientEvent.SetClientDisplayOffset((displayOffsetMs + 10).coerceIn(-300, 300)))
                        },
                    )
                    TvOverlayTextButton(
                        label = "+50ms",
                        onClick = {
                            onEmitTheaterEvent(TheaterClientEvent.SetClientDisplayOffset((displayOffsetMs + 50).coerceIn(-300, 300)))
                        },
                    )
                }
            } else {
                val audioFormatted = if (audioOffsetMs > 0) "+${audioOffsetMs} ms" else "$audioOffsetMs ms"
                Text(
                    text = "Audio Delay: $audioFormatted",
                    style = MaterialTheme.typography.titleMedium,
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TvOverlayTextButton(label = "-500ms", onClick = { onAdjustAudioOffset(-500L) })
                    TvOverlayTextButton(label = "-100ms", onClick = { onAdjustAudioOffset(-100L) })
                    TvOverlayTextButton(label = "0ms (Reset)", onClick = onResetAudioOffset)
                    TvOverlayTextButton(label = "+100ms", onClick = { onAdjustAudioOffset(100L) })
                    TvOverlayTextButton(label = "+500ms", onClick = { onAdjustAudioOffset(500L) })
                }
            }
        }
    }
}

@Composable
private fun TvDialogSurface(
    title: String,
    onDismiss: () -> Unit,
    width: androidx.compose.ui.unit.Dp,
    onSearchSubtitles: (() -> Unit)? = null,
    trackType: Int? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = Modifier.width(width).heightIn(max = 560.dp),
        shape = RoundedCornerShape(24.dp),
        color = Color(0xFF1C1C1C),
    ) {
        Column(modifier = Modifier.padding(24.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                color = Color.White,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(16.dp))
            Column(
                modifier =
                    Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                content = content,
            )
            Spacer(Modifier.height(16.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                if (trackType == C.TRACK_TYPE_TEXT && onSearchSubtitles != null) {
                    TvOverlayTextButton(
                        label = "SEARCH SUBTITLES",
                        onClick = {
                            onDismiss()
                            onSearchSubtitles()
                        }
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                TvOverlayTextButton(
                    label = "Close",
                    onClick = onDismiss,
                )
            }
        }
    }
}

@Composable
private fun TvDialogOptionRow(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    supportingText: String? = null,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()

    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .focusable(interactionSource = interactionSource)
                .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
                .background(
                    color =
                        when {
                            isFocused -> MaterialTheme.colorScheme.primary.copy(alpha = 0.20f)
                            selected -> Color.White.copy(alpha = 0.10f)
                            else -> Color.Transparent
                        },
                    shape = RoundedCornerShape(16.dp),
                )
                .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                color = Color.White,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!supportingText.isNullOrBlank()) {
                Text(
                    text = supportingText,
                    color = Color.White.copy(alpha = 0.7f),
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private fun buildPlayerSubtitle(uiState: PlayerViewModel.UiState): String? {
    val parts = mutableListOf<String>()
    uiState.currentSeriesName?.takeIf { it.isNotBlank() }?.let(parts::add)
    if (uiState.currentSeasonNumber != null && uiState.currentEpisodeNumber != null) {
        parts += "S${uiState.currentSeasonNumber}E${uiState.currentEpisodeNumber}"
    }
    uiState.currentProductionYear?.let { parts += it.toString() }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" • ")
}

private fun currentChapterLabel(chapters: List<PlayerChapter>, currentPosition: Long): String? {
    if (chapters.isEmpty()) return null
    val currentIndex = chapters.indexOfLast { it.startPosition <= currentPosition }.takeIf { it >= 0 } ?: return null
    val chapter = chapters[currentIndex]
    return chapter.name?.ifBlank { null } ?: "Chapter ${currentIndex + 1}"
}

private fun buildSourceDescription(source: SpatialFinSource): String? {
    val parts = mutableListOf<String>()
    if (source.size > 0L) {
        parts += formatBytes(source.size)
    }
    source.path.takeIf { it.isNotBlank() }?.let(parts::add)
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" • ")
}

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val units = listOf("B", "KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var index = 0
    while (value >= 1024.0 && index < units.lastIndex) {
        value /= 1024.0
        index++
    }
    return if (index == 0) {
        "${value.toInt()} ${units[index]}"
    } else {
        String.format("%.1f %s", value, units[index])
    }
}

private fun formatTime(ms: Long): String {
    val totalSeconds = ms / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        String.format("%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format("%d:%02d", minutes, seconds)
    }
}

@Composable
private fun TvSubtitleSearchDialogContent(
    viewModel: dev.jdtech.jellyfin.player.local.presentation.PlayerViewModel,
    onDismiss: () -> Unit,
) {
    val searchState by viewModel.subtitleSearchState.collectAsStateWithLifecycle()
    var language by remember { mutableStateOf(java.util.Locale.getDefault().language) }

    TvDialogSurface(
        title = "Search Subtitles",
        onDismiss = onDismiss,
        width = 460.dp,
    ) {
        androidx.compose.material3.OutlinedTextField(
            value = language,
            onValueChange = { language = it },
            label = { Text("Language Code (e.g. eng, spa, fre)", color = Color.White) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            keyboardActions = androidx.compose.foundation.text.KeyboardActions(
                onSearch = { viewModel.searchForSubtitles(language) }
            ),
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Search),
            colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                focusedTextColor = Color.White,
                unfocusedTextColor = Color.White,
                cursorColor = Color.White
            )
        )
        
        Spacer(Modifier.height(8.dp))
        
        TvOverlayTextButton(
            label = "Search",
            onClick = { viewModel.searchForSubtitles(language) },
            modifier = Modifier.align(Alignment.End)
        )
        
        Spacer(Modifier.height(16.dp))
        
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (val state = searchState) {
                is dev.jdtech.jellyfin.player.local.presentation.PlayerViewModel.SubtitleSearchState.Idle -> {
                    Text("Enter a language and click search.", color = Color.White, modifier = Modifier.align(Alignment.Center))
                }
                is dev.jdtech.jellyfin.player.local.presentation.PlayerViewModel.SubtitleSearchState.Searching -> {
                    androidx.compose.material3.CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                }
                is dev.jdtech.jellyfin.player.local.presentation.PlayerViewModel.SubtitleSearchState.Downloading -> {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.align(Alignment.Center)) {
                        androidx.compose.material3.CircularProgressIndicator()
                        Spacer(Modifier.height(8.dp))
                        Text("Downloading...", color = Color.White)
                    }
                }
                is dev.jdtech.jellyfin.player.local.presentation.PlayerViewModel.SubtitleSearchState.Error -> {
                    Text("Error: ${state.message}", color = MaterialTheme.colorScheme.error)
                }
                is dev.jdtech.jellyfin.player.local.presentation.PlayerViewModel.SubtitleSearchState.Success -> {
                    if (state.options.isEmpty()) {
                        Text("No subtitles found.", color = Color.White, modifier = Modifier.align(Alignment.Center))
                    } else {
                        androidx.compose.foundation.lazy.LazyColumn(modifier = Modifier.fillMaxSize()) {
                            items(state.options) { option: org.jellyfin.sdk.model.api.RemoteSubtitleInfo ->
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { viewModel.downloadAndSwitchSubtitles(option) }
                                        .padding(vertical = 12.dp, horizontal = 8.dp)
                                ) {
                                    Text(option.name ?: "Unknown", style = MaterialTheme.typography.titleMedium, color = Color.White)
                                    Text("Format: ${option.format} • Rating: ${option.communityRating ?: 0}", style = MaterialTheme.typography.bodyMedium, color = Color.Gray)
                                }
                                androidx.compose.material3.HorizontalDivider(color = Color.DarkGray)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TvSyncPlayDialog(
    state: PlayerViewModel.SyncPlayUiState,
    onRefresh: () -> Unit,
    onCreateGroup: () -> Unit,
    onJoinGroup: (UUID) -> Unit,
    onLeaveGroup: () -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .widthIn(max = 720.dp)
                .fillMaxWidth(0.65f)
                .heightIn(max = 560.dp),
            shape = RoundedCornerShape(28.dp),
            color = Color(0xFF0F141C),
        ) {
            Column(
                modifier = Modifier.padding(28.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    text = "SyncPlay",
                    style = MaterialTheme.typography.headlineSmall,
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                )
                val active = state.activeGroup
                if (active != null) {
                    Text(
                        text = "In group: ${active.name}",
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White,
                    )
                    Text(
                        text = "Participants: ${active.participants.joinToString()}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White.copy(alpha = 0.75f),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(onClick = onLeaveGroup, enabled = !state.isLoading) {
                            Text("Leave Group")
                        }
                        OutlinedButton(onClick = onRefresh, enabled = !state.isLoading) {
                            Text("Refresh")
                        }
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(onClick = onCreateGroup, enabled = !state.isLoading) {
                            Text("Create Group")
                        }
                        OutlinedButton(onClick = onRefresh, enabled = !state.isLoading) {
                            Text("Refresh")
                        }
                    }
                }
                state.statusMessage?.let { msg ->
                    Text(
                        text = msg,
                        color = Color(0xFFB6D3F4),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (state.isLoading) {
                    Text("Loading SyncPlay groups…", color = Color.White.copy(alpha = 0.75f))
                }
                if (state.availableGroups.isNotEmpty()) {
                    Column(
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        state.availableGroups.forEach { group ->
                            androidx.compose.material3.Card(
                                onClick = { onJoinGroup(group.id) },
                                colors = androidx.compose.material3.CardDefaults.cardColors(
                                    containerColor = Color(0xFF1A2433),
                                ),
                                shape = RoundedCornerShape(18.dp),
                            ) {
                                Column(
                                    modifier = Modifier.padding(18.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        text = group.name,
                                        style = MaterialTheme.typography.titleMedium,
                                        color = Color.White,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    if (group.participants.isNotEmpty()) {
                                        Text(
                                            text = group.participants.joinToString(),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = Color.White.copy(alpha = 0.7f),
                                        )
                                    }
                                }
                            }
                        }
                    }
                } else if (!state.isLoading && active == null) {
                    Text(
                        text = "No active SyncPlay groups on this server.",
                        color = Color.White.copy(alpha = 0.65f),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                OutlinedButton(
                    onClick = onDismiss,
                    modifier = Modifier.align(Alignment.End),
                ) {
                    Text("Close")
                }
            }
        }
    }
}
