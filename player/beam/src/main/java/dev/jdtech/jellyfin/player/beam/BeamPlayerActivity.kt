package dev.jdtech.jellyfin.player.beam

import android.Manifest
import android.os.Build
import dev.jdtech.jellyfin.player.core.audio.AudioPassthroughSinks
import dev.jdtech.jellyfin.player.core.splitav.ReceiverAudioCodecs
import dev.jdtech.jellyfin.player.core.VideoUriHelper
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.util.Rational
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.lazy.items
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import org.jellyfin.sdk.model.api.RemoteSubtitleInfo
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Image
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import dev.jdtech.jellyfin.player.core.transcode.OnDeviceTranscodeState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import com.skydoves.compose.stability.runtime.TraceRecomposition
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.C
import androidx.media3.common.AudioAttributes
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.session.MediaSession
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import dagger.hilt.android.AndroidEntryPoint
import dev.jdtech.jellyfin.core.R as CoreR
import dev.jdtech.jellyfin.models.SpatialFinBoxSet
import dev.jdtech.jellyfin.models.SpatialFinEpisode
import dev.jdtech.jellyfin.models.SpatialFinItem
import dev.jdtech.jellyfin.models.SpatialFinMovie
import dev.jdtech.jellyfin.models.SpatialFinSeason
import dev.jdtech.jellyfin.models.SpatialFinShow
import dev.jdtech.jellyfin.models.SpatialFinSource
import dev.jdtech.jellyfin.models.SyncPlayGroup
import dev.jdtech.jellyfin.player.core.domain.models.PlayerChapter
import dev.jdtech.jellyfin.player.core.domain.models.PlayerContentSource
import dev.jdtech.jellyfin.player.core.domain.models.PlayerItem
import dev.jdtech.jellyfin.player.core.extractor.mkv.SideloadedSubtitleMediaSourceFactory
import dev.jdtech.jellyfin.player.core.splitav.PlayerSplitAvAdapter
import dev.jdtech.jellyfin.player.core.splitav.SplitAvBridgeIpcMessage
import dev.jdtech.jellyfin.player.core.splitav.SplitAvTheaterBridge
import dev.jdtech.jellyfin.player.core.splitav.SplitAvVideoBridge
import dev.jdtech.jellyfin.player.core.splitav.TheaterClientEvent
import dev.jdtech.jellyfin.player.core.splitav.TheaterHudHelpers
import dev.jdtech.jellyfin.player.core.splitav.TheaterRoomSummaryContract
import dev.jdtech.jellyfin.player.core.splitav.TheaterSessionSnapshot
import dev.jdtech.jellyfin.player.local.presentation.PlayerEvents
import dev.jdtech.jellyfin.player.local.domain.getTrackNames
import dev.jdtech.jellyfin.player.local.domain.serverSideAudioTracks
import dev.jdtech.jellyfin.player.local.presentation.PlayerViewModel
import dev.jdtech.jellyfin.player.local.R as LocalR
import dev.jdtech.jellyfin.player.session.voice.ActivePlayerSessionHolder
import dev.jdtech.jellyfin.player.session.voice.PlayerSessionController
import dev.jdtech.jellyfin.player.session.voice.PlayerStateSnapshot
import kotlinx.collections.immutable.toImmutableList
import dev.jdtech.jellyfin.settings.presentation.enums.QualityOption
import dev.jdtech.jellyfin.player.session.voice.XrPlayerAction
import dev.jdtech.jellyfin.player.beam.voice.BeamChatEngine
import dev.jdtech.jellyfin.player.beam.voice.BeamCommandCoordinator
import dev.jdtech.jellyfin.player.beam.voice.BeamGeminiCloudService
import dev.jdtech.jellyfin.player.beam.voice.BeamGeminiNanoService
import dev.jdtech.jellyfin.player.beam.voice.BeamVoiceService
import dev.jdtech.jellyfin.player.beam.voice.BeamVoiceState
import dev.jdtech.jellyfin.repository.JellyfinRepository
import javax.inject.Inject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import androidx.lifecycle.lifecycleScope
import timber.log.Timber
import java.util.ArrayList
import java.util.Locale
import java.util.UUID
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
import dev.jdtech.jellyfin.player.xr.voice.VoiceOrbOverlay
import dev.jdtech.jellyfin.player.xr.voice.VoiceState as XrVoiceState

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@AndroidEntryPoint
class BeamPlayerActivity : AppCompatActivity() {
    companion object {
        private const val EXTRA_ITEM_ID = "itemId"
        private const val EXTRA_ITEM_KIND = "itemKind"
        private const val EXTRA_START_FROM_BEGINNING = "startFromBeginning"
        private const val EXTRA_LOCAL_MEDIA_ID = "localMediaId"
        private const val EXTRA_NETWORK_VIDEO_ID = "networkVideoId"
        private const val EXTRA_MEDIA_SOURCE_INDEX = "mediaSourceIndex"
        private const val EXTRA_MAX_BITRATE = "maxBitrate"
        const val EXTRA_OPEN_SYNC_PLAY = "openSyncPlayDialog"
        const val EXTRA_START_POSITION_MS = "startPositionMs"
        const val EXTRA_AUDIO_STREAM_INDEX = "audioStreamIndex"
        const val EXTRA_SUBTITLE_STREAM_INDEX = "subtitleStreamIndex"
        const val EXTRA_SUBTITLES_DISABLED = "subtitlesDisabled"
        const val EXTRA_MEDIA_URI = "dev.spatialfin.extra.MEDIA_URI"
        const val EXTRA_MEDIA_TITLE = "dev.spatialfin.extra.MEDIA_TITLE"
        const val EXTRA_VIDEO_3D_FORMAT = "video3DFormat"
        const val EXTRA_LOCAL_SYNC_GUEST = "dev.spatialfin.extra.LOCAL_SYNC_GUEST"
        const val EXTRA_JOIN_SYNC_PLAY_GROUP_ID = "dev.spatialfin.extra.JOIN_SYNC_PLAY_GROUP_ID"

        fun createIntentForLocalSyncGuest(context: Context): Intent =
            Intent(context, BeamPlayerActivity::class.java).apply {
                putExtra(EXTRA_LOCAL_SYNC_GUEST, true)
            }

        fun createIntentForSyncPlayGroup(context: Context, groupId: UUID): Intent =
            Intent(context, BeamPlayerActivity::class.java).apply {
                putExtra(EXTRA_JOIN_SYNC_PLAY_GROUP_ID, groupId.toString())
            }

        fun createIntentForUri(
            context: Context,
            uri: Uri,
            title: String? = null,
            startFromBeginning: Boolean = false,
            video3DFormat: String? = null,
        ): Intent =
            Intent(context, BeamPlayerActivity::class.java).apply {
                data = uri
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                putExtra(EXTRA_MEDIA_URI, uri.toString())
                title?.let { putExtra(EXTRA_MEDIA_TITLE, it) }
                putExtra(EXTRA_START_FROM_BEGINNING, startFromBeginning)
                video3DFormat?.let { putExtra(EXTRA_VIDEO_3D_FORMAT, it) }
            }

        /**
         * Boolean Intent extra: when true, this Activity binds itself as the
         * [dev.jdtech.jellyfin.player.core.splitav.SplitAvVideoBridge] master so a split-A/V
         * session's drift controller can drive the local player. Mirror of the matching extra
         * on `XrPlayerActivity` — see that class for the wider design.
         */
        const val EXTRA_SPLIT_AV_VIDEO_ROLE = "splitAv.videoRole"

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
            splitAvVideoRole: Boolean = false,
            holdAtStart: Boolean = false,
            audioStreamIndex: Int? = null,
            subtitleStreamIndex: Int? = null,
            subtitlesDisabled: Boolean = false,
            video3DFormat: String? = null,
        ): Intent =
            Intent(context, BeamPlayerActivity::class.java).apply {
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
                if (splitAvVideoRole) putExtra(EXTRA_SPLIT_AV_VIDEO_ROLE, true)
                if (holdAtStart) putExtra(SplitAvBridgeIpcMessage.EXTRA_SPLIT_AV_HOLD_AT_START, true)
                audioStreamIndex?.let { putExtra(EXTRA_AUDIO_STREAM_INDEX, it) }
                subtitleStreamIndex?.let { putExtra(EXTRA_SUBTITLE_STREAM_INDEX, it) }
                if (subtitlesDisabled) putExtra(EXTRA_SUBTITLES_DISABLED, true)
                video3DFormat?.let { putExtra(EXTRA_VIDEO_3D_FORMAT, it) }
            }

        fun createIntentForLocalMedia(
            context: Context,
            mediaStoreId: Long,
            startFromBeginning: Boolean = false,
            video3DFormat: String? = null,
            openSyncPlayDialogOnStart: Boolean = false,
            watchTogetherMode: String? = null,
        ): Intent =
            Intent(context, BeamPlayerActivity::class.java).apply {
                putExtra(EXTRA_LOCAL_MEDIA_ID, mediaStoreId)
                putExtra(EXTRA_START_FROM_BEGINNING, startFromBeginning)
                video3DFormat?.let { putExtra(EXTRA_VIDEO_3D_FORMAT, it) }
                if (openSyncPlayDialogOnStart) putExtra(EXTRA_OPEN_SYNC_PLAY, true)
                watchTogetherMode?.let {
                    putExtra(dev.spatialfin.localsync.service.WatchTogetherRoutingPolicy.EXTRA_WATCH_TOGETHER_MODE, it)
                }
            }

        fun createIntentForNetworkMedia(
            context: Context,
            networkVideoId: String,
            startFromBeginning: Boolean = false,
            video3DFormat: String? = null,
        ): Intent =
            Intent(context, BeamPlayerActivity::class.java).apply {
                putExtra(EXTRA_NETWORK_VIDEO_ID, networkVideoId)
                putExtra(EXTRA_START_FROM_BEGINNING, startFromBeginning)
                video3DFormat?.let { putExtra(EXTRA_VIDEO_3D_FORMAT, it) }
            }

        fun createIntentForUniversalMedia(
            context: Context,
            pluginId: String,
            itemId: String,
            videoUrl: String,
            title: String,
            video3DFormat: String? = null,
            playbackSessionId: String? = null,
            isDrmProtected: Boolean = false,
            isAudioOnly: Boolean = false,
        ): Intent =
            Intent(context, BeamPlayerActivity::class.java).apply {
                putExtra("universalPluginId", pluginId)
                putExtra("universalItemId", itemId)
                putExtra("universalVideoUrl", videoUrl)
                putExtra("universalTitle", title)
                playbackSessionId?.let { putExtra("universalPlaybackSessionId", it) }
                if (isDrmProtected) putExtra("universalIsDrmProtected", true)
                if (isAudioOnly) putExtra("universalIsAudioOnly", true)
                video3DFormat?.let { putExtra(EXTRA_VIDEO_3D_FORMAT, it) }
            }

        fun createIntentForSpatialItem(
            context: Context,
            item: SpatialFinItem,
            startFromBeginning: Boolean = false,
            openSyncPlayDialogOnStart: Boolean = false,
            watchTogetherMode: String? = null,
            startPositionMs: Long? = null,
            splitAvVideoRole: Boolean = false,
            holdAtStart: Boolean = false,
            mediaSourceIndex: Int? = null,
            audioStreamIndex: Int? = null,
            video3DFormat: String? = null,
        ): Intent? {
            val resolved3D = video3DFormat ?: (item as? SpatialFinMovie)?.video3DFormat
            return when (item) {
                is SpatialFinMovie ->
                    createIntent(
                        context = context,
                        itemId = item.id,
                        itemKind = "Movie",
                        startFromBeginning = startFromBeginning,
                        mediaSourceIndex = mediaSourceIndex,
                        openSyncPlayDialogOnStart = openSyncPlayDialogOnStart,
                        startPositionMs = startPositionMs,
                        splitAvVideoRole = splitAvVideoRole,
                        holdAtStart = holdAtStart,
                        audioStreamIndex = audioStreamIndex,
                        video3DFormat = resolved3D,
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
                        splitAvVideoRole = splitAvVideoRole,
                        holdAtStart = holdAtStart,
                        audioStreamIndex = audioStreamIndex,
                        video3DFormat = resolved3D,
                    )
                is dev.jdtech.jellyfin.plugins.contract.UniversalSpatialFinItem ->
                    createIntentForUniversalMedia(
                        context = context,
                        pluginId = item.universalMediaItem.pluginId,
                        itemId = item.universalMediaItem.id,
                        videoUrl = item.universalMediaItem.videoUrl,
                        title = item.name,
                        video3DFormat = resolved3D,
                    )
                else -> null
            }
        }

        /**
         * Resolves a Show / Season / BoxSet to a playable next-up episode and
         * builds an intent for it. Movies and Episodes pass through unchanged
         * (no repository round-trip). Returns null only when the item really
         * has nothing playable — e.g. a fully-watched show with no next-up,
         * or a BoxSet of non-episode children — and the caller should fall
         * back to a detail screen instead of silently dropping the tap.
         *
         * Voice "play <show>" used to silently drop here; this routes it to
         * the obvious continuation episode the way Jellyfin web does.
         */
        suspend fun resolveAndCreateIntentForSpatialItem(
            context: Context,
            repository: JellyfinRepository,
            item: SpatialFinItem,
            startFromBeginning: Boolean = false,
            openSyncPlayDialogOnStart: Boolean = false,
            watchTogetherMode: String? = null,
            startPositionMs: Long? = null,
        ): Intent? {
            createIntentForSpatialItem(
                context = context,
                item = item,
                startFromBeginning = startFromBeginning,
                openSyncPlayDialogOnStart = openSyncPlayDialogOnStart,
                startPositionMs = startPositionMs,
            )?.let { return it }

            val nextEpisode =
                runCatching {
                    when (item) {
                        is SpatialFinShow -> repository.getNextUp(seriesId = item.id).firstOrNull()
                        is SpatialFinSeason ->
                            repository.getNextUp(seriesId = item.seriesId).firstOrNull()
                                ?: repository.getEpisodes(
                                    seriesId = item.seriesId,
                                    seasonId = item.id,
                                ).firstOrNull { !it.played }
                        is SpatialFinBoxSet ->
                            repository.getNextUp().firstOrNull { it.seriesId == item.id }
                        else -> null
                    }
                }
                    .onFailure { Timber.w(it, "resolveAndCreateIntent: next-up lookup failed for %s", item.id) }
                    .getOrNull()
            return nextEpisode?.let {
                createIntent(
                    context = context,
                    itemId = it.id,
                    itemKind = "Episode",
                    startFromBeginning = startFromBeginning,
                    openSyncPlayDialogOnStart = openSyncPlayDialogOnStart,
                    startPositionMs = startPositionMs,
                )
            }
        }
    }

    @Inject lateinit var repository: JellyfinRepository
    @Inject lateinit var serverDatabase: dev.jdtech.jellyfin.database.ServerDatabaseDao
    @Inject lateinit var contentKeyManager: dev.jdtech.jellyfin.security.ContentKeyManager
    @Inject lateinit var usbObjectReader: dev.jdtech.jellyfin.usb.UsbObjectReader
    @Inject lateinit var fcastController: dev.jdtech.jellyfin.fcast.sender.FCastCastingController
    @Inject lateinit var appLockObserver: dev.spatialfin.unified.applock.AppLockObserver
    @Inject lateinit var glassesBridgeManager: dev.spatialfin.glasses.GlassesBridgeManager
    @Inject lateinit var glassesUsbPermissionCoordinator: dev.spatialfin.glasses.usb.GlassesUsbPermissionCoordinator
    @Inject lateinit var glassesDisplayStateMachine: dev.jdtech.jellyfin.player.beam.glasses.GlassesDisplayStateMachine
    @Inject lateinit var localSyncSessionManager: dev.spatialfin.localsync.service.LocalSyncSessionManager
    @Inject lateinit var systemModalGraceState: dev.spatialfin.unified.applock.SystemModalGraceState

    private val viewModel: PlayerViewModel by viewModels()
    private var localSyncCoordinator: dev.jdtech.jellyfin.player.local.presentation.LocalSyncPlayerCoordinator? = null
    private var localSyncNoisyReceiver: android.content.BroadcastReceiver? = null
    private var localSyncAudioFocusRequest: android.media.AudioFocusRequest? = null
    private lateinit var glassesSessionBinder: BeamGlassesSessionBinder
    private var intentVideo3DFormat by mutableStateOf<String?>(null)
    private var sdrTransferRejectedTransfer by mutableIntStateOf(androidx.media3.common.Format.NO_VALUE)
    private var keepPresentationWhileStopped by mutableStateOf(false)
    private var keptExternalPlaybackInStop: Boolean = false
    private var screenOffWakeLock: android.os.PowerManager.WakeLock? = null
    private var mediaSession: MediaSession? = null
    private var libassRenderer by mutableStateOf<LibassRenderer?>(null)
    private var fontCoordinator: AssFontCoordinator? = null
    private var localMkvFontExtractor: MatroskaAttachmentExtractor? = null
    private var fontObserversJob: kotlinx.coroutines.Job? = null
    private var pendingAudioPermissionResult: ((Boolean) -> Unit)? = null
    private val recordAudioPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            pendingAudioPermissionResult?.invoke(granted)
            pendingAudioPermissionResult = null
        }

    private fun isAppLocked(): Boolean =
        appLockObserver.lockState.value == dev.spatialfin.unified.applock.AppLockManager.LockState.LOCKED

    private fun isDeviceScreenLockedOrOff(): Boolean {
        val pm = getSystemService(android.os.PowerManager::class.java)
        val km = getSystemService(android.app.KeyguardManager::class.java)
        return (pm != null && !pm.isInteractive) || (km != null && km.isKeyguardLocked)
    }

    private fun acquireScreenOffWakeLock() {
        val existing = screenOffWakeLock
        if (existing?.isHeld == true) return
        val pm = getSystemService(android.os.PowerManager::class.java) ?: return
        val lock = pm.newWakeLock(
            android.os.PowerManager.PARTIAL_WAKE_LOCK,
            "SpatialFin:GlassesScreenOffFallback",
        ).apply {
            setReferenceCounted(false)
        }
        runCatching {
            lock.acquire(6L * 60L * 60L * 1000L)
            screenOffWakeLock = lock
        }.onFailure { err ->
            Timber.w(err, "GLASSES_DISPLAY failed to acquire fallback screen-off wake lock")
        }
    }

    private fun releaseScreenOffWakeLock() {
        val lock = screenOffWakeLock ?: return
        screenOffWakeLock = null
        if (lock.isHeld) {
            runCatching { lock.release() }
        }
    }

    private fun applyTouchpadBrightness(dim: Boolean) {
        val target = if (dim) {
            0.01f
        } else {
            android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        val attrs = window.attributes
        if (attrs.screenBrightness != target) {
            attrs.screenBrightness = target
            window.attributes = attrs
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (appLockObserver.lockState.value == dev.spatialfin.unified.applock.AppLockManager.LockState.LOCKED) {
            finish()
            return
        }
        Timber.e("BeamPlayerActivity onCreate started")
        enableEdgeToEdge()
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyImmersiveSystemBars()

        glassesSessionBinder = BeamGlassesSessionBinder(
            appPreferences = viewModel.appPreferences,
            routeSyncCoordinator = dev.jdtech.jellyfin.player.core.sync.AudioRouteSyncProfileCoordinator(
                applicationContext,
            ),
        )
        glassesSessionBinder.attachAudioRouteSync(lifecycleScope, viewModel.syncController)

        applyIntent(intent)

        updatePipParams(allowAutoEnter = false)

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
                val splitAvActive = splitAvAdapter
                    ?.splitAvActive
                    ?.collectAsStateWithLifecycle()
                    ?.value
                    ?: intent.getBooleanExtra(EXTRA_SPLIT_AV_VIDEO_ROLE, false)
                BeamPlayerScreen(
                    viewModel = viewModel,
                    libassRenderer = libassRenderer,
                    isPipMode = isPipMode,
                    fcastController = fcastController,
                    localSyncSessionManager = localSyncSessionManager,
                    systemModalGraceState = systemModalGraceState,
                    onStartLocalSyncHost = { underlay -> startLocalSyncHostForCurrentItem(underlay) },
                    splitAvVideoRole = splitAvActive,
                    glassesDisplayStateMachine = glassesDisplayStateMachine,
                    glassesSessionBinder = glassesSessionBinder,
                    glassesBridgeManager = glassesBridgeManager,
                    intentVideo3DFormat = intentVideo3DFormat,
                    sdrTransferRejectedTransfer = sdrTransferRejectedTransfer,
                    keepPresentationWhileStopped = keepPresentationWhileStopped,
                    onResetSdrTransferRejection = { sdrTransferRejectedTransfer = androidx.media3.common.Format.NO_VALUE },
                    onUpdateTouchpadBrightness = ::applyTouchpadBrightness,
                    onUpdatePipAutoEnter = { allowAutoEnter -> updatePipParams(allowAutoEnter) },
                    onEndSplitAvFromMaster = {
                        SplitAvTheaterBridge.emitClientEvent(TheaterClientEvent.FoldBackRequested)
                        splitAvAdapter?.foldBackToLocal()
                    },
                    onBackClick = { finish() },
                    onSelectQuality = { bitrate ->
                        val itemId = viewModel.uiState.value.currentItemId?.let(UUID::fromString)
                        val itemKind = viewModel.uiState.value.currentItemKind
                        if (itemId != null && !itemKind.isNullOrBlank()) {
                            viewModel.changeQuality(itemId, itemKind, bitrate)
                        }
                    },
                    onSelectSource = { sourceIndex ->
                        val itemId = viewModel.uiState.value.currentItemId?.let(UUID::fromString)
                        val itemKind = viewModel.uiState.value.currentItemKind
                        if (itemId != null && !itemKind.isNullOrBlank()) {
                            viewModel.changeSource(itemId, itemKind, sourceIndex)
                        }
                    },
                    ensureRecordAudioPermission = { onResult ->
                        ensureRecordAudioPermission(onResult)
                    },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (appLockObserver.lockState.value == dev.spatialfin.unified.applock.AppLockManager.LockState.LOCKED) {
            finish()
            return
        }
        setIntent(intent)
        applyIntent(intent)
    }

    private fun applyIntent(intent: Intent) {
        intentVideo3DFormat = intent.getStringExtra(EXTRA_VIDEO_3D_FORMAT)
        sdrTransferRejectedTransfer = androidx.media3.common.Format.NO_VALUE
        val startFromBeginning = intent.getBooleanExtra(EXTRA_START_FROM_BEGINNING, false)
        val itemIdString = intent.getStringExtra(EXTRA_ITEM_ID)
        val itemKind = intent.getStringExtra(EXTRA_ITEM_KIND)
        val localMediaId = intent.getLongExtra(EXTRA_LOCAL_MEDIA_ID, 0L).takeIf { it > 0L }
        val networkVideoId = intent.getStringExtra(EXTRA_NETWORK_VIDEO_ID)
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
        val startPositionMs =
            if (intent.hasExtra(EXTRA_START_POSITION_MS)) {
                intent.getLongExtra(EXTRA_START_POSITION_MS, 0L).takeIf { it > 0L }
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

        val universalPluginId = intent.getStringExtra("universalPluginId")
        val universalItemId = intent.getStringExtra("universalItemId")
        val universalVideoUrl = intent.getStringExtra("universalVideoUrl")
        val universalTitle = intent.getStringExtra("universalTitle")
        val mediaUri = intent.data ?: intent.getStringExtra(EXTRA_MEDIA_URI)?.let { runCatching { Uri.parse(it) }.getOrNull() }
        val mediaTitle = intent.getStringExtra(EXTRA_MEDIA_TITLE) ?: mediaUri?.let { VideoUriHelper.resolveDisplayName(this, it) }

        Timber.e(
            "BeamPlayerActivity applyIntent: universalPluginId=%s universalItemId=%s universalVideoUrl=%s universalTitle=%s mediaUri=%s",
            universalPluginId,
            universalItemId,
            universalVideoUrl,
            universalTitle,
            mediaUri,
        )

        Timber.i(
            "BeamPlayerActivity launch itemId=%s itemKind=%s localMediaId=%s networkVideoId=%s startFromBeginning=%b mediaSourceIndex=%s maxBitrate=%s audioStreamIndex=%s subtitleStreamIndex=%s subtitlesDisabled=%b intent=%s",
            itemIdString,
            itemKind,
            localMediaId,
            networkVideoId,
            startFromBeginning,
            mediaSourceIndex,
            maxBitrate,
            audioStreamIndex,
            subtitleStreamIndex,
            subtitlesDisabled,
            intent.extras,
        )

        // The player must be swapped before initializePlayer below, or the item
        // loads into the player this call is about to throw away.
        val isLocalSyncGuest = intent.getBooleanExtra(EXTRA_LOCAL_SYNC_GUEST, false) ||
            localSyncSessionManager.uiState.value.isGuest
        val joinSyncPlayGroupId = intent.getStringExtra(EXTRA_JOIN_SYNC_PLAY_GROUP_ID)
            ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        replacePlayerForBeamSubtitles(isLocalSyncGuest = isLocalSyncGuest)
        startFontObservers()

        when {
            isLocalSyncGuest -> {
                Timber.i("BeamPlayerActivity: launching in Local Watch Together Guest mode")
            }
            joinSyncPlayGroupId != null -> {
                Timber.i("BeamPlayerActivity: launching directly into Jellyfin SyncPlay group %s", joinSyncPlayGroupId)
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
            !universalPluginId.isNullOrBlank() && !universalItemId.isNullOrBlank() && !universalVideoUrl.isNullOrBlank() -> {
                Timber.i("BeamPlayerActivity: Launching Universal Media - plugin=%s id=%s", universalPluginId, universalItemId)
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
    }

    /**
     * Picture-in-Picture: MIN_SDK is 31 so we always use S-era `setAutoEnterEnabled`,
     * letting Android transition into PiP automatically when the user swipes home.
     * Aspect ratio is fixed at 16:9 — common enough that a PiP landing on a 4:3 or
     * ultra-wide file is still usable, and Android clamps to the allowed range.
     */
    private fun updatePipParams(allowAutoEnter: Boolean = !glassesDisplayStateMachine.isProjectingExternally() && viewModel.player.isPlaying) {
        val localSyncActive = localSyncSessionManager.uiState.value.active
        val isUniversal = viewModel.uiState.value.isUniversalPlayback || intent.hasExtra("universalPluginId")
        val params = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(16, 9))
            .setAutoEnterEnabled(allowAutoEnter && !localSyncActive && !isUniversal)
            .build()
        setPictureInPictureParams(params)
    }

    private fun startLocalSyncHostForCurrentItem(underlay: dev.spatialfin.localsync.protocol.LocalSyncUnderlay) {
        val item = viewModel.currentPlayerItemFlow.value ?: return
        val uriString = viewModel.currentMediaUri?.toString() ?: item.mediaSourceUri
        if (uriString.isBlank()) return
        val mediaUri = Uri.parse(uriString)
        val ext = uriString.substringBefore('?').substringAfterLast('.', "mkv").lowercase()
        val mime = item.mimeType ?: when (ext) {
            "mp4", "m4v" -> "video/mp4"
            "webm" -> "video/webm"
            else -> "video/x-matroska"
        }
        val encrypted = uriString.contains(".enc", ignoreCase = true)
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
                underlay = underlay,
                formFactor = dev.spatialfin.localsync.protocol.LocalSyncFormFactor.BEAM,
                mediaUri = mediaUri,
                title = item.name,
                durationMs = viewModel.player.duration.takeIf { it > 0L } ?: item.runtimeMs,
                mimeType = mime,
                fileExtension = ext,
                encryptedAtRest = encrypted,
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
        keepPresentationWhileStopped = false
        releaseScreenOffWakeLock()
        val resumingFromExternalKeepAlive = keptExternalPlaybackInStop
        keptExternalPlaybackInStop = false
        if (!resumingFromExternalKeepAlive) {
            glassesUsbPermissionCoordinator.acquireReceiver()
        }
        glassesBridgeManager.scanAttachedDevices(requestPermissionIfMissing = false)
        if (mediaSession == null) {
            val sessionPlayer = localSyncCoordinator?.wrapMediaSessionPlayer(viewModel.player) ?: viewModel.player
            mediaSession =
                MediaSession.Builder(this, sessionPlayer)
                    .setId("beam-${System.identityHashCode(this)}")
                    .build()
        }
        registerLocalSyncAudioInterruptions()
    }

    private fun registerLocalSyncAudioInterruptions() {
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
        val audioManager = getSystemService(android.media.AudioManager::class.java) ?: return
        if (localSyncAudioFocusRequest == null) {
            val req = android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build(),
                )
                .setOnAudioFocusChangeListener { change ->
                    if (!localSyncSessionManager.uiState.value.active) return@setOnAudioFocusChangeListener
                    if (change == android.media.AudioManager.AUDIOFOCUS_LOSS ||
                        change == android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                    ) {
                        localSyncCoordinator?.onInterruption(
                            dev.spatialfin.localsync.protocol.PauseReason.AUDIO_FOCUS,
                        )
                    }
                }
                .build()
            localSyncAudioFocusRequest = req
            runCatching { audioManager.requestAudioFocus(req) }
        }
    }

    private fun unregisterLocalSyncAudioInterruptions() {
        localSyncNoisyReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
        }
        localSyncNoisyReceiver = null
        localSyncAudioFocusRequest?.let { req ->
            val audioManager = getSystemService(android.media.AudioManager::class.java)
            runCatching { audioManager?.abandonAudioFocusRequest(req) }
        }
        localSyncAudioFocusRequest = null
    }

    @Volatile
    private var lastHardwareVolumeToastMs: Long = 0L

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
                        "hardware_fixed" -> {
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (now - lastHardwareVolumeToastMs >= 2_500L) {
                                lastHardwareVolumeToastMs = now
                                android.widget.Toast.makeText(
                                    this,
                                    "Soundbar controls volume in Bitstream mode",
                                    android.widget.Toast.LENGTH_SHORT,
                                ).show()
                            }
                            return false
                        }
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

    override fun onResume() {
        super.onResume()
        // Never release a Spec 0 T_play hold barrier or a Local Watch Together pause/barrier on resume.
        if (splitAvAdapter?.isHoldActive == true) return
        if (localSyncSessionManager.uiState.value.active) return
        // If playback continued seamlessly on the external glasses display while the phone screen
        // was locked or another phone app was in front, preserve its live play/pause state and
        // restore BeamGlassesDisplayActivity if the OS pushed it behind the desktop launcher.
        if (BeamGlassesExternalSession.isActive() && glassesDisplayStateMachine.isProjectingExternally()) {
            if (!BeamGlassesExternalSession.isDisplayActivityVisible()) {
                Timber.i("GLASSES_DISPLAY BeamPlayerActivity.onResume restoring hidden BeamGlassesDisplayActivity")
                BeamGlassesExternalSession.bringDisplayActivityToFront(this)
            }
            return
        }
        // Route resume through PauseOwner arbiter so wear-sensor and HPD pauses stay latched.
        val shouldPlay = if (::glassesSessionBinder.isInitialized) {
            glassesSessionBinder.shouldRestorePlayWhenReadyOnResume(viewModel.playWhenReady)
        } else {
            viewModel.playWhenReady
        }
        viewModel.player.playWhenReady = shouldPlay
    }

    /**
     * Hide the status + navigation bars while the player is on screen so the projected
     * frame on Beam Pro doesn't have system chrome overlaid on it. Swipe from edge still
     * reveals the bars transiently per [BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE].
     */
    private fun applyImmersiveSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Re-assert immersive on every focus regain — the platform shows the bars again
        // whenever an overlay (dialog, notification shade, app switcher peek) takes focus.
        if (hasFocus) applyImmersiveSystemBars()
    }

    override fun onPause() {
        super.onPause()
        applyTouchpadBrightness(false)
        // In PiP the user hasn't actually left the session — the video keeps
        // playing and will hit this pause lifecycle every time. Don't treat it
        // as a stop for progress-reporting purposes.
        if (isInPictureInPictureMode) return
        Timber.d(
            "BeamPlayerActivity onPause mediaId=%s posMs=%d state=%d",
            viewModel.player.currentMediaItem?.mediaId,
            viewModel.player.currentPosition,
            viewModel.player.playbackState,
        )
        viewModel.capturePlaybackSnapshot()
        if (isFinishing) {
            viewModel.prepareForProcessTermination()
        } else {
            viewModel.updatePlaybackProgress()
        }
    }

    override fun onStop() {
        val isUniversal = viewModel.uiState.value.isUniversalPlayback || intent.hasExtra("universalPluginId")
        val projectingExternal = glassesDisplayStateMachine.isProjectingExternally()
        val hasMultiDisplaySession = BeamGlassesExternalSession.isActive()
        val keepExternalPlayback =
            !isUniversal &&
                !isFinishing &&
                !isChangingConfigurations &&
                !isInPictureInPictureMode &&
                !isAppLocked() &&
                projectingExternal &&
                (hasMultiDisplaySession || isDeviceScreenLockedOrOff())

        if (keepExternalPlayback && !hasMultiDisplaySession) {
            // Fallback Presentation path (devices where external displays cannot host tasks):
            // keep Presentation + ExoPlayer alive across phone screen lock.
            keepPresentationWhileStopped = true
            acquireScreenOffWakeLock()
        }

        super.onStop()
        unregisterLocalSyncAudioInterruptions()
        applyTouchpadBrightness(false)
        // Google Play foreground-only compliance: universal plugin streams NEVER continue in PiP or background.
        if (isInPictureInPictureMode && !isUniversal) {
            glassesUsbPermissionCoordinator.releaseReceiver()
            return
        }
        if (keepExternalPlayback) {
            keptExternalPlaybackInStop = true
            Timber.i(
                "GLASSES_DISPLAY keeping external glasses playback alive across onStop (multiDisplay=%s screenLocked=%s)",
                hasMultiDisplaySession,
                isDeviceScreenLockedOrOff(),
            )
            return
        }

        if (!isChangingConfigurations && localSyncSessionManager.uiState.value.active) {
            val reason = if (isDeviceScreenLockedOrOff()) {
                dev.spatialfin.localsync.protocol.PauseReason.SCREEN_LOCK
            } else {
                dev.spatialfin.localsync.protocol.PauseReason.BACKGROUNDED
            }
            localSyncCoordinator?.onInterruption(reason)
        }

        keptExternalPlaybackInStop = false
        keepPresentationWhileStopped = false
        releaseScreenOffWakeLock()
        BeamGlassesExternalSession.clearSession(closeDisplayActivity = true)
        BeamGlassesPlaybackService.stop(this)
        glassesUsbPermissionCoordinator.releaseReceiver()
        if (glassesBridgeManager.capabilities.value.supportsElectrochromicTint) {
            lifecycleScope.launch {
                glassesBridgeManager.setTint(dev.spatialfin.glasses.GlassesTintLevel.CLEAR)
            }
        }
        val shouldRecordPlayWhenReady = if (::glassesSessionBinder.isInitialized) {
            glassesSessionBinder.onActivityStopShouldRecordPlayWhenReady()
        } else {
            true
        }
        if (shouldRecordPlayWhenReady) {
            viewModel.playWhenReady = viewModel.player.playWhenReady
        }
        viewModel.player.playWhenReady = false
        mediaSession?.release()
        mediaSession = null
        fontCoordinator?.clearSensitiveMemory()
    }

    override fun onDestroy() {
        if (keptExternalPlaybackInStop) {
            keptExternalPlaybackInStop = false
            glassesUsbPermissionCoordinator.releaseReceiver()
        }
        keepPresentationWhileStopped = false
        releaseScreenOffWakeLock()
        BeamGlassesExternalSession.clearSession(closeDisplayActivity = true)
        BeamGlassesPlaybackService.stop(this)
        mediaSession?.release()
        mediaSession = null
        applyTouchpadBrightness(false)
        if (::glassesSessionBinder.isInitialized) {
            glassesSessionBinder.detachAudioRouteSync()
            glassesSessionBinder.updateCrashContext(
                displayState = dev.jdtech.jellyfin.player.beam.glasses.GlassesDisplayState.PhoneOnly,
                renderTier = dev.jdtech.jellyfin.player.beam.glasses.GlassesRenderTier.TIER_0_SURFACE_VIEW,
                connectedPid = null,
            )
        }
        super.onDestroy()
        Timber.d(
            "BeamPlayerActivity onDestroy mediaId=%s posMs=%d error=%s",
            viewModel.player.currentMediaItem?.mediaId,
            viewModel.player.currentPosition,
            viewModel.player.playerError?.errorCodeName,
        )
        unregisterLocalSyncAudioInterruptions()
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
        splitAvListener?.let {
            viewModel.player.removeListener(it)
        }
        splitAvListener = null
        splitAvAdapter?.let { adapter ->
            SplitAvVideoBridge.unbind(adapter)
            adapter.release()
        }
        splitAvAdapter = null
        libassRenderer?.destroy()
        libassRenderer = null
    }

    private fun ensureRecordAudioPermission(onResult: (Boolean) -> Unit) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            onResult(true)
            return
        }
        pendingAudioPermissionResult = onResult
        recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    @OptIn(UnstableApi::class)
    private fun replacePlayerForBeamSubtitles(isLocalSyncGuest: Boolean = false) {
        val libassUsagePref = viewModel.appPreferences.getValue(viewModel.appPreferences.libassSubtitleUsage)
        val subtitleTextSize = viewModel.appPreferences.getValue(viewModel.appPreferences.xrSubtitleSize)
        val subtitleTextColor = viewModel.appPreferences.getValue(viewModel.appPreferences.subtitleTextColor)
        val subtitleBackgroundColor = viewModel.appPreferences.getValue(viewModel.appPreferences.subtitleBackgroundColor)
        Timber.i("Replacing Beam player for subtitles libassPref=%s", libassUsagePref)
        // Destroy any prior renderer on onNewIntent() before allocating a fresh native context.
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
                Timber.e(it, "Failed to initialize Beam libass renderer")
            }.getOrNull()
        val activeLibass = libassRenderer != null
        fontCoordinator = libassRenderer?.let { renderer ->
            AssFontCoordinator(
                scope = lifecycleScope,
                libassRenderer = renderer,
                diskCache = AssFontDiskCache(
                    cacheDir = cacheDir,
                    maxBytes = AssFontDiskCache.DEFAULT_MAX_BYTES_STANDARD,
                ),
            )
        }

        val renderersFactory =
            object : DefaultRenderersFactory(this) {
                override fun buildVideoRenderers(
                    context: Context,
                    extensionRendererMode: Int,
                    mediaCodecSelector: androidx.media3.exoplayer.mediacodec.MediaCodecSelector,
                    enableDecoderFallback: Boolean,
                    eventHandler: android.os.Handler,
                    eventListener: androidx.media3.exoplayer.video.VideoRendererEventListener,
                    allowedVideoJoiningTimeMs: Long,
                    out: ArrayList<Renderer>,
                ) {
                    val sdrRenderer =
                        dev.jdtech.jellyfin.player.beam.video.SdrTargetMediaCodecVideoRenderer(
                            context = context,
                            mediaCodecSelector = mediaCodecSelector,
                            allowedJoiningTimeMs = allowedVideoJoiningTimeMs,
                            eventHandler = eventHandler,
                            eventListener = eventListener,
                            maxDroppedFramesToNotify = MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY,
                            shouldRequestSdrTransfer = {
                                val ext = (glassesDisplayStateMachine.state.value as?
                                    dev.jdtech.jellyfin.player.beam.glasses.GlassesDisplayState.ExternalActive)?.display
                                val prefMode = viewModel.appPreferences.getValue(
                                    viewModel.appPreferences.glassesForceSdrTonemap,
                                )
                                ext != null && dev.spatialfin.unified.ExternalDisplaySelector.shouldForceSdrToneMap(ext, prefMode)
                            },
                            onSdrTransferRejected = { _, inputTransfer ->
                                runOnUiThread {
                                    sdrTransferRejectedTransfer = inputTransfer
                                }
                            },
                        )
                    out.add(sdrRenderer)
                }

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
                    ) ?: checkNotNull(
                        super.buildAudioSink(
                            context,
                            enableFloatOutput,
                            enableAudioTrackPlaybackParams,
                        ),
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
                            srtFontSize = subtitleTextSize.coerceIn(28, 96),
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
                .setMediaCodecSelector(dev.jdtech.jellyfin.player.core.audio.SpatialMediaCodecSelector)

        // Disable Media3 in-pipeline subtitle transcoding when libass is active so raw ASS/SSA bytes reach libass.
        // Only sideloaded Jellyfin subtitle items drop embedded Matroska text; network/local
        // MKVs need embedded tracks to remain visible because they have no Jellyfin sidecars.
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
            SideloadedSubtitleMediaSourceFactory(
                dataSourceFactory = encryptedDataSourceFactory,
                parseSubtitlesDuringExtraction = !activeLibass,
            )

        val trackSelector = DefaultTrackSelector(this)
        trackSelector.setParameters(
            trackSelector.buildUponParameters().setPreferredTextLanguage(null)
        )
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
                    .setTargetBufferBytes(128 * 1024 * 1024)
                    .setPrioritizeTimeOverSizeThresholds(false)
                    .build(),
            )
        }
        val player = playerBuilder.build()
        Timber.i(
            "Beam player replacement ready player=%s libassEnabled=%b seekBackMs=%d seekForwardMs=%d",
            player::class.java.simpleName,
            libassRenderer != null,
            viewModel.appPreferences.getValue(viewModel.appPreferences.playerSeekBackInc),
            viewModel.appPreferences.getValue(viewModel.appPreferences.playerSeekForwardInc),
        )
        // Detach any prior Split A/V listener/adapter before swapping players on onNewIntent().
        splitAvListener?.let { viewModel.player.removeListener(it) }
        splitAvListener = null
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
                    // Fold audio back to this phone (user "Stop split-A/V" or receiver-ended).
                    // Re-enable C.TRACK_TYPE_AUDIO so ExoPlayer decodes locally again.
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

            // Keep C.TRACK_TYPE_AUDIO disabled on StandaloneMediaClock for the entire Split A/V
            // session until foldBackToLocal() so Atmos / TrueHD / DTS-HD decoders never initialize
            // locally and local audio never races the remote AVR.
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_AUDIO, true)
                .build()
            adapter.setAudioMuted(true)
            SplitAvVideoBridge.bind(adapter)
            Timber.i("BeamPlayer: bound as split-A/V video master (audio track disabled)")
        }
    }

    /** Bound only when this Activity is the video master in a split-A/V session. */
    private var splitAvAdapter: PlayerSplitAvAdapter? = null
    private var splitAvListener: androidx.media3.common.Player.Listener? = null

    private fun createIntentForPlayerItem(context: Context, item: PlayerItem): Intent =
        when (item.contentSource) {
            PlayerContentSource.JELLYFIN ->
                createIntent(
                    context = context,
                    itemId = item.itemId,
                    itemKind =
                        if (item.seriesId != null || item.parentIndexNumber != null || item.indexNumber != null) {
                            "Episode"
                        } else {
                            viewModel.uiState.value.currentItemKind ?: "Movie"
                        },
                    startFromBeginning = false,
                )
            PlayerContentSource.LOCAL ->
                createIntentForLocalMedia(
                    context = context,
                    mediaStoreId = item.localMediaId ?: error("Missing local media id"),
                    startFromBeginning = false,
                )
            PlayerContentSource.NETWORK ->
                createIntentForNetworkMedia(
                    context = context,
                    networkVideoId = item.networkVideoId ?: error("Missing network video id"),
                    startFromBeginning = false,
                )
            PlayerContentSource.UNIVERSAL -> {
                // Fallback for universal sources on Beam
                Intent(context, BeamPlayerActivity::class.java).apply {
                    putExtra("itemId", item.itemId.toString())
                    putExtra("universalVideoUrl", item.mediaSourceUri)
                    putExtra("universalTitle", item.name)
                }
            }
            PlayerContentSource.LOCAL_SYNC_GUEST -> createIntentForLocalSyncGuest(context)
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
                            fetchAttachment = repository::getMediaAttachment,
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
                                fetchAttachment = repository::getMediaAttachment,
                            ),
                        )
                    }
            }
        }
    }
}

@OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
@TraceRecomposition(tag = "beam-player", threshold = 3)
private fun BeamPlayerScreen(
    viewModel: PlayerViewModel,
    libassRenderer: LibassRenderer?,
    isPipMode: Boolean,
    fcastController: dev.jdtech.jellyfin.fcast.sender.FCastCastingController,
    localSyncSessionManager: dev.spatialfin.localsync.service.LocalSyncSessionManager,
    systemModalGraceState: dev.spatialfin.unified.applock.SystemModalGraceState,
    onStartLocalSyncHost: (dev.spatialfin.localsync.protocol.LocalSyncUnderlay) -> Unit,
    splitAvVideoRole: Boolean,
    glassesDisplayStateMachine: dev.jdtech.jellyfin.player.beam.glasses.GlassesDisplayStateMachine,
    glassesSessionBinder: BeamGlassesSessionBinder,
    glassesBridgeManager: dev.spatialfin.glasses.GlassesBridgeManager,
    intentVideo3DFormat: String?,
    sdrTransferRejectedTransfer: Int,
    keepPresentationWhileStopped: Boolean,
    onResetSdrTransferRejection: () -> Unit,
    onUpdateTouchpadBrightness: (Boolean) -> Unit,
    onUpdatePipAutoEnter: (Boolean) -> Unit,
    onEndSplitAvFromMaster: () -> Unit,
    onBackClick: () -> Unit,
    onSelectQuality: (Long) -> Unit,
    onSelectSource: (Int) -> Unit,
    ensureRecordAudioPermission: ((Boolean) -> Unit) -> Unit,
) {
    val player = viewModel.player
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val localSyncUiState by localSyncSessionManager.uiState.collectAsStateWithLifecycle()
    val localSyncActive = localSyncUiState.active
    val isLocalSyncGuest = localSyncUiState.isGuest
    val theaterSnapshot by SplitAvTheaterBridge.snapshot.collectAsStateWithLifecycle()
    val transcodeState by viewModel.onDeviceTranscodeState.collectAsStateWithLifecycle()
    val syncPlayState by viewModel.syncPlayState.collectAsStateWithLifecycle()
    val subtitleOffsetMs by viewModel.subtitleOffsetMs.collectAsStateWithLifecycle()
    val audioOffsetMs by viewModel.audioOffsetMs.collectAsStateWithLifecycle()
    val currentSubtitleOffsetMs by rememberUpdatedState(subtitleOffsetMs)
    var statsForNerdsEnabled by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val subtitleTextColor = remember(viewModel.appPreferences) { viewModel.appPreferences.getValue(viewModel.appPreferences.subtitleTextColor) }
    val subtitleBackgroundColor = remember(viewModel.appPreferences) { viewModel.appPreferences.getValue(viewModel.appPreferences.subtitleBackgroundColor) }
    val subtitleSizeSp = remember(viewModel.appPreferences) { viewModel.appPreferences.getValue(viewModel.appPreferences.xrSubtitleSize).coerceIn(28, 96).toFloat() }
    var controlsVisible by remember { mutableStateOf(true) }
    var autoHideTrigger by remember { mutableIntStateOf(0) }
    var isScrubbing by remember { mutableStateOf(false) }
    var scrubToastText by remember { mutableStateOf<String?>(null) }
    var transientGlassesNotice by remember { mutableStateOf<String?>(null) }
    var phoneSurfaceMode by remember {
        mutableStateOf(dev.jdtech.jellyfin.player.beam.glasses.PhoneSurfaceMode.ACTIVE_CONTROLS)
    }
    var virtualScale by remember {
        mutableFloatStateOf(
            viewModel.appPreferences.getValue(viewModel.appPreferences.glassesVirtualScale).coerceIn(0.75f, 1.0f),
        )
    }
    val glassesDisplayState by glassesDisplayStateMachine.state.collectAsStateWithLifecycle()
    val glassesOutputTarget by glassesDisplayStateMachine.outputTarget.collectAsStateWithLifecycle()
    val attachedExternalProfile by glassesDisplayStateMachine.attachedDisplay.collectAsStateWithLifecycle()
    val audioRouteState by glassesSessionBinder.audioRouteState.collectAsStateWithLifecycle()
    val glassesHwState by glassesBridgeManager.state.collectAsStateWithLifecycle()
    val glassesCapabilities by glassesBridgeManager.capabilities.collectAsStateWithLifecycle()
    val glassesWearState by glassesBridgeManager.wearState.collectAsStateWithLifecycle()
    val glassesBrightness by glassesBridgeManager.currentBrightness.collectAsStateWithLifecycle()
    val glassesTint by glassesBridgeManager.currentTint.collectAsStateWithLifecycle()
    val manualTintOverride by glassesSessionBinder.manualSessionTintOverride.collectAsStateWithLifecycle()
    val autoDimEnabled by viewModel.appPreferences
        .observe(viewModel.appPreferences.glassesAutoDim)
        .collectAsStateWithLifecycle(initialValue = viewModel.appPreferences.getValue(viewModel.appPreferences.glassesAutoDim))
    val wearAutoPauseEnabled by viewModel.appPreferences
        .observe(viewModel.appPreferences.glassesWearAutoPause)
        .collectAsStateWithLifecycle(initialValue = viewModel.appPreferences.getValue(viewModel.appPreferences.glassesWearAutoPause))
    val forceSdrTonemapPref by viewModel.appPreferences
        .observe(viewModel.appPreferences.glassesForceSdrTonemap)
        .collectAsStateWithLifecycle(initialValue = viewModel.appPreferences.getValue(viewModel.appPreferences.glassesForceSdrTonemap))
    val hpdModeSwitchEnabled by viewModel.appPreferences
        .observe(viewModel.appPreferences.glassesHpdModeSwitchEnabled)
        .collectAsStateWithLifecycle(initialValue = viewModel.appPreferences.getValue(viewModel.appPreferences.glassesHpdModeSwitchEnabled))
    val connectedUsbPid = glassesCapabilities.productId.takeIf { it != 0 }
    val isProjectingExternal =
        glassesDisplayState is dev.jdtech.jellyfin.player.beam.glasses.GlassesDisplayState.ExternalActive
    val activeExternalDisplayProfile =
        (glassesDisplayState as? dev.jdtech.jellyfin.player.beam.glasses.GlassesDisplayState.ExternalActive)?.display
    val isHpdSwitching = glassesDisplayStateMachine.isHpdTransitionActive()

    // Phase 3: Stereo 3D layout detection + session-ephemeral manual override + depth slider (0..5)
    var manualStereoLayoutOverride by remember(uiState.currentItemId) {
        mutableStateOf<dev.jdtech.jellyfin.player.core.StereoModeDetector.StereoLayout?>(null)
    }
    var stereoSubtitleDepthStep by remember {
        mutableIntStateOf(dev.jdtech.jellyfin.player.xr.StereoSubtitleDepthPolicy.DEFAULT_STEP)
    }
    val currentPlayerItem by viewModel.currentPlayerItemFlow.collectAsStateWithLifecycle()
    val videoSize = player.videoSize
    val detectedStereoLayout = remember(
        uiState.currentItemTitle,
        currentPlayerItem?.video3DFormat,
        intentVideo3DFormat,
        videoSize.width,
        videoSize.height,
        videoSize.pixelWidthHeightRatio,
    ) {
        dev.jdtech.jellyfin.player.core.StereoModeDetector.detectLayout(
            title = uiState.currentItemTitle,
            video3DFormat = currentPlayerItem?.video3DFormat ?: intentVideo3DFormat,
            sourceNames = listOfNotNull(currentPlayerItem?.mediaSourceUri, uiState.currentItemTitle),
            frameWidth = videoSize.width,
            frameHeight = videoSize.height,
            pixelWidthHeightRatio = videoSize.pixelWidthHeightRatio,
        )
    }
    val effectiveStereoLayout = manualStereoLayoutOverride ?: detectedStereoLayout
    val supportsHwMvHevc = remember {
        dev.jdtech.jellyfin.player.core.video.MultiviewDecoderProbe.supportsHardwareMultiviewHevc()
    }
    val activeVideoFormat = (player as? ExoPlayer)?.videoFormat
    val hasDrmProtection = activeVideoFormat?.drmInitData != null
    val inputColorTransfer = activeVideoFormat?.colorInfo?.colorTransfer ?: androidx.media3.common.Format.NO_VALUE
    val shouldForceSdr = activeExternalDisplayProfile != null &&
        dev.spatialfin.unified.ExternalDisplaySelector.shouldForceSdrToneMap(
            activeExternalDisplayProfile,
            forceSdrTonemapPref,
        )
    val needsTier1SdrTonemap =
        isProjectingExternal &&
            !hasDrmProtection &&
            shouldForceSdr &&
            dev.jdtech.jellyfin.player.beam.video.SdrTargetMediaCodecVideoRenderer.isHdrTransfer(inputColorTransfer) &&
            (
                sdrTransferRejectedTransfer == inputColorTransfer ||
                    dev.jdtech.jellyfin.player.beam.video.SdrTargetMediaCodecVideoRenderer.isInputTransferKnownRejected(inputColorTransfer)
                )
    val displayIsFullSbsCapable = (activeExternalDisplayProfile?.width ?: 0) >= 3840
    val isFullSbs =
        isProjectingExternal &&
            displayIsFullSbsCapable &&
            effectiveStereoLayout.isPacked3D
    val needsTier1StereoRepack =
        isFullSbs &&
            !hasDrmProtection &&
            dev.jdtech.jellyfin.player.beam.video.StereoRepackGlEffect.requiresTier1Repack(
                layout = effectiveStereoLayout,
                videoWidth = videoSize.width,
                videoHeight = videoSize.height,
                pixelWidthHeightRatio = videoSize.pixelWidthHeightRatio,
            )
    val renderTier = when {
        hasDrmProtection -> dev.jdtech.jellyfin.player.beam.glasses.GlassesRenderTier.TIER_0_SURFACE_VIEW
        needsTier1StereoRepack || needsTier1SdrTonemap ->
            dev.jdtech.jellyfin.player.beam.glasses.GlassesRenderTier.TIER_1_MEDIA3_EFFECT
        else -> dev.jdtech.jellyfin.player.beam.glasses.GlassesRenderTier.TIER_0_SURFACE_VIEW
    }
    val openSyncPlayOnStart = remember {
        (context as? BeamPlayerActivity)?.intent
            ?.getBooleanExtra(BeamPlayerActivity.EXTRA_OPEN_SYNC_PLAY, false) ?: false
    }
    val preferredWatchTogetherMode = remember {
        dev.spatialfin.localsync.service.WatchTogetherPreferredMode.fromWire(
            (context as? BeamPlayerActivity)?.intent?.getStringExtra(
                dev.spatialfin.localsync.service.WatchTogetherRoutingPolicy.EXTRA_WATCH_TOGETHER_MODE,
            ),
        )
    }
    var activeDialog by remember {
        mutableStateOf<BeamPlayerDialog?>(
            if (openSyncPlayOnStart) BeamPlayerDialog.SyncPlay else null,
        )
    }
    var currentPosition by remember { mutableLongStateOf(0L) }
    var duration by remember { mutableLongStateOf(0L) }
    var isPlaying by remember { mutableStateOf(player.isPlaying) }
    // Until the first video frame is actually on-screen we hold audio back
    // (see the first-frame gate below) and show a loading state instead of the
    // misleading Play overlay.
    var firstFrameRendered by remember { mutableStateOf(player.isPlaying) }
    val gateWantsPlay = remember { mutableStateOf(false) }
    var availableSources by remember { mutableStateOf<List<SpatialFinSource>>(emptyList()) }
    var sourcesLoading by remember { mutableStateOf(false) }
    var useLibass by remember { mutableStateOf(false) }
    var libassBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var voiceFeedback by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(voiceFeedback) {
        if (voiceFeedback != null) {
            delay(4_000L)
            voiceFeedback = null
        }
    }
    var voiceResults by remember { mutableStateOf<List<SpatialFinItem>>(emptyList()) }
    var voiceSearchQuery by remember { mutableStateOf<String?>(null) }
    var voiceSearchError by remember { mutableStateOf<String?>(null) }
    val coroutineScope = rememberCoroutineScope()
    val density = LocalDensity.current
    val voiceService = remember(context) { BeamVoiceService(context) }
    val nanoService = remember(context) { BeamGeminiNanoService(context.applicationContext) }
    val cloudService = remember(context, viewModel.repository, viewModel.appPreferences) {
        BeamGeminiCloudService(context.applicationContext, viewModel.appPreferences, viewModel.repository)
    }
    val commandCoordinator = remember(context) {
        BeamCommandCoordinator(context.applicationContext, nanoService, cloudService)
    }
    val chatEngine = remember(context) {
        BeamChatEngine(context.applicationContext, nanoService, cloudService, viewModel.appPreferences)
    }
    val voiceState by voiceService.state.collectAsStateWithLifecycle()
    val partialTranscript by voiceService.partialTranscript.collectAsStateWithLifecycle()
    val voiceMicLevel by voiceService.micLevel.collectAsStateWithLifecycle()
    val conversationHistory = remember { androidx.compose.runtime.mutableStateListOf<Pair<String, String>>() }
    LaunchedEffect(uiState.currentItemTitle) { conversationHistory.clear() }
    val latestContext by rememberUpdatedState(context)
    val latestSyncPlayState by rememberUpdatedState(syncPlayState)
    val latestControlsVisible by rememberUpdatedState(controlsVisible)
    val speechSynthesizer = remember(context) { BeamSpeechSynthesizer(context.applicationContext) }

    // FCast casting controller — process-singleton so an active cast survives Activity rotation
    // and any later launch through the global picker. Never call shutdown() here.
    val fcastCastingController = fcastController

    val sessionController =
        remember(viewModel, player) {
            PlayerSessionController(
                viewModel = viewModel,
                player = player,
                onControlsVisibilityChange = { controlsVisible = it },
                onNavigateBack = onBackClick,
                onShowVoiceSearch = { query, results, error ->
                    voiceSearchQuery = query
                    voiceResults = results
                    voiceSearchError = error
                    voiceFeedback = error ?: "Found ${results.size} result(s)"
                },
                onShowSyncPlayDialog = { activeDialog = BeamPlayerDialog.SyncPlay },
                onGoHome = {
                    onBackClick()
                    true
                },
                onCloseApp = onBackClick,
                onLaunchSearchResult = { item ->
                    coroutineScope.launch {
                        BeamPlayerActivity.resolveAndCreateIntentForSpatialItem(
                            context = latestContext,
                            repository = viewModel.repository,
                            item = item,
                        )?.let { intent -> latestContext.startActivity(intent) }
                    }
                },
                onSearchQuery = { query -> viewModel.repository.getSearchItems(query) },
                getAvailableSyncPlayGroups = { latestSyncPlayState.availableGroups },
                setPassthroughEnabled = {},
                getPassthroughEnabled = { false },
                setStatsForNerdsEnabled = { statsForNerdsEnabled = it },
                getStatsForNerdsEnabled = { statsForNerdsEnabled },
                onCastToFCastReceiver = onCastToFCastReceiver@{ action ->
                    val item = player.currentMediaItem
                    val cfg = item?.localConfiguration
                    val url = cfg?.uri?.toString()
                        ?: return@onCastToFCastReceiver "Nothing is playing to cast"
                    val container = cfg.mimeType
                        ?: dev.jdtech.jellyfin.fcast.sender.PlayMessageBuilder.guessContainer(url)
                        ?: "video/mp4"
                    val title = viewModel.uiState.value.currentItemTitle
                    val play = dev.jdtech.jellyfin.fcast.sender.PlayMessageBuilder.build(
                        url = url,
                        container = container,
                        positionSeconds = (player.currentPosition.coerceAtLeast(0L)) / 1000.0,
                        title = title,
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
                        activeDialog = BeamPlayerDialog.Cast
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
                onGlassesAction = { action ->
                    glassesSessionBinder.handleGlassesVoiceAction(
                        action = action,
                        bridge = glassesBridgeManager,
                        isProjectingExternal = glassesDisplayStateMachine.isProjectingExternally(),
                    )
                },
            )
        }

    DisposableEffect(sessionController) {
        val activeSession = ActivePlayerSessionHolder.ActiveSession(
            controller = sessionController,
            // Reuse the assistant's own snapshot builder rather than a second, thinner
            // copy: it is the only one that fills in track names, chapters and the
            // current selections, which is exactly what the watch's switcher sheets read.
            snapshotProvider = {
                buildVoiceSnapshot(
                    uiState = viewModel.uiState.value,
                    player = player,
                    controlsVisible = latestControlsVisible,
                    syncPlayState = latestSyncPlayState,
                    mediaStreams = uiState.currentMediaStreams,
                )
            },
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
                runCatching {
                    val item = viewModel.repository.getItem(java.util.UUID.fromString(itemId))
                        ?: return@runCatching "Item not found"
                    val intent = BeamPlayerActivity.resolveAndCreateIntentForSpatialItem(
                        context = latestContext,
                        repository = viewModel.repository,
                        item = item,
                    ) ?: return@runCatching "Can't play that item here"
                    latestContext.startActivity(intent)
                    "Playing ${item.name}"
                }.getOrElse { "Could not start that item" }
            },
            onVoiceCommand = { transcript ->
                val snapshot = buildVoiceSnapshot(
                    uiState = viewModel.uiState.value,
                    player = player,
                    controlsVisible = latestControlsVisible,
                    syncPlayState = latestSyncPlayState,
                    mediaStreams = uiState.currentMediaStreams,
                )
                val parsed = commandCoordinator.parse(transcript, snapshot)
                when (val action = parsed.action) {
                    is XrPlayerAction.ChatQuery -> chatEngine.query(
                        question = action.query,
                        playerState = snapshot,
                        verbosity = viewModel.appPreferences.getValue(viewModel.appPreferences.voiceAssistantVerbosity),
                        spoilerPolicy = viewModel.appPreferences.getValue(viewModel.appPreferences.voiceAssistantSpoilerPolicy),
                        conversationHistory = emptyList(),
                        onGetSuggestions = { viewModel.repository.getSuggestions() },
                    ) ?: "No answer"
                    else -> sessionController.dispatch(action)
                }
            },
        )
        ActivePlayerSessionHolder.bind(activeSession)
        onDispose {
            ActivePlayerSessionHolder.unbind(activeSession)
        }
    }

    LaunchedEffect(player.currentTracks) {
        val libassPref = viewModel.appPreferences.getValue(viewModel.appPreferences.libassSubtitleUsage)
        useLibass = LibassSubtitleHelper.shouldUseLibass(player, libassPref)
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
            onBackClick()
            return@LaunchedEffect
        }
        viewModel.forceClosed.collect { closed ->
            if (closed) onBackClick()
        }
    }

    LaunchedEffect(Unit) {
        viewModel.eventsChannelFlow.collect { event ->
            when (event) {
                is PlayerEvents.ForceClose -> onBackClick()
                is PlayerEvents.NavigateBack -> {
                    if (player.hasNextMediaItem()) {
                        player.seekToNextMediaItem()
                        player.play()
                    } else {
                        onBackClick()
                    }
                }
                is PlayerEvents.IsPlayingChanged -> Unit
                is PlayerEvents.RelaunchUniversalForDrmChange -> {
                    val p = event.prepared
                    context.startActivity(
                        BeamPlayerActivity.createIntentForUniversalMedia(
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
                    onBackClick()
                }
                is PlayerEvents.UniversalInteractionRequired -> onBackClick()
            }
        }
    }

    // Surface non-blocking Theater Audio push toasts (speaker.degraded, decoder.fallback, etc.).
    val theaterToast = theaterSnapshot?.lastToast
    LaunchedEffect(theaterToast) {
        if (!theaterToast.isNullOrBlank()) {
            android.widget.Toast.makeText(context, theaterToast, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    // First-frame audio gate. Bypassed during Split A/V video-master mode or Local Watch Together
    // so synchronized start barriers own playWhenReady without competing with the local audio gate.
    DisposableEffect(player, firstFrameRendered, splitAvVideoRole, localSyncActive) {
        if (splitAvVideoRole || localSyncActive) {
            firstFrameRendered = true
            val splitStateListener = object : Player.Listener {
                override fun onIsPlayingChanged(playing: Boolean) {
                    isPlaying = playing
                }

                override fun onTracksChanged(tracks: Tracks) {
                    val libassPref = viewModel.appPreferences.getValue(viewModel.appPreferences.libassSubtitleUsage)
                    useLibass = LibassSubtitleHelper.shouldUseLibass(player, libassPref)
                }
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
                    val libassPref = viewModel.appPreferences.getValue(viewModel.appPreferences.libassSubtitleUsage)
                    useLibass = LibassSubtitleHelper.shouldUseLibass(player, libassPref)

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

    // Last-resort anti-hang backstop: disabled while Split A/V or Local Watch Together controls startup.
    LaunchedEffect(player, splitAvVideoRole, localSyncActive) {
        if (splitAvVideoRole || localSyncActive) return@LaunchedEffect
        delay(15_000L)
        if (!firstFrameRendered) {
            firstFrameRendered = true
            if (gateWantsPlay.value) {
                gateWantsPlay.value = false
                player.play()
            }
        }
    }

    var isBuffering by remember { mutableStateOf(player.playbackState == Player.STATE_BUFFERING) }
    LaunchedEffect(player) {
        while (true) {
            currentPosition = player.currentPosition
            duration = player.duration.coerceAtLeast(0L)
            isBuffering = player.playbackState == Player.STATE_BUFFERING
            viewModel.updateCurrentSegment()
            delay(500L)
        }
    }

    LaunchedEffect(transientGlassesNotice) {
        if (!transientGlassesNotice.isNullOrBlank()) {
            delay(2_500L)
            transientGlassesNotice = null
        }
    }

    val voiceSearchDialogActive =
        voiceSearchQuery != null || voiceSearchError != null || voiceResults.isNotEmpty()
    var showBeamAutoSyncRationale by remember { mutableStateOf(false) }
    val hasPhoneModalOpen = BeamGlassesSessionBinder.computeHasPhoneModalOpen(
        activeDialogNonNull = activeDialog != null,
        playbackErrorNonNull = uiState.playbackError != null,
        transcodeInProgress = transcodeState is OnDeviceTranscodeState.InProgress,
        showBeamAutoSyncRationale = showBeamAutoSyncRationale,
        voiceSearchDialogActive = voiceSearchDialogActive,
    )

    LaunchedEffect(hasPhoneModalOpen, isProjectingExternal) {
        if (!isProjectingExternal) {
            phoneSurfaceMode = dev.jdtech.jellyfin.player.beam.glasses.PhoneSurfaceMode.ACTIVE_CONTROLS
        } else if (hasPhoneModalOpen) {
            phoneSurfaceMode = dev.jdtech.jellyfin.player.beam.glasses.PhoneSurfaceMode.ACTIVE_CONTROLS
            controlsVisible = true
        }
    }

    LaunchedEffect(isProjectingExternal, phoneSurfaceMode, hasPhoneModalOpen) {
        val shouldDim =
            isProjectingExternal &&
                phoneSurfaceMode != dev.jdtech.jellyfin.player.beam.glasses.PhoneSurfaceMode.ACTIVE_CONTROLS &&
                !hasPhoneModalOpen
        onUpdateTouchpadBrightness(shouldDim)
    }

    LaunchedEffect(isProjectingExternal, isPlaying, localSyncActive) {
        onUpdatePipAutoEnter(!isProjectingExternal && isPlaying && !localSyncActive)
    }

    DisposableEffect(player, glassesSessionBinder) {
        val userPlayListener = object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) {
                    if (playWhenReady) {
                        BeamGlassesExternalSession.setPausedByOcclusion(false)
                        glassesSessionBinder.onExplicitUserPlay()
                        viewModel.playWhenReady = true
                    } else if (!BeamGlassesExternalSession.isActive() || BeamGlassesExternalSession.isDisplayActivityVisible()) {
                        BeamGlassesExternalSession.setPausedByOcclusion(false)
                        glassesSessionBinder.onExplicitUserPause()
                    }
                }
            }
        }
        player.addListener(userPlayListener)
        onDispose { player.removeListener(userPlayListener) }
    }

    // Phase 3: Reset SDR rejection state on item change and resume after HPD transition completes
    LaunchedEffect(uiState.currentItemId) {
        onResetSdrTransferRejection()
    }
    LaunchedEffect(glassesDisplayState) {
        if (!glassesDisplayStateMachine.isHpdTransitionActive() &&
            glassesSessionBinder.hasPauseOwner(PauseOwner.HPD_SWITCH)
        ) {
            if (glassesSessionBinder.endHpdPauseShouldResume()) {
                player.play()
            }
        }
        val notice = glassesDisplayStateMachine.lastNotice.value
        if (!notice.isNullOrBlank()) {
            transientGlassesNotice = notice
            glassesDisplayStateMachine.clearNotice()
        }
    }

    // Phase 3: Explicit 2D fallback HUD notices
    LaunchedEffect(
        effectiveStereoLayout,
        isProjectingExternal,
        displayIsFullSbsCapable,
        supportsHwMvHevc,
    ) {
        if (!isProjectingExternal) return@LaunchedEffect
        when {
            effectiveStereoLayout == dev.jdtech.jellyfin.player.core.StereoModeDetector.StereoLayout.MULTIVIEW && !supportsHwMvHevc -> {
                transientGlassesNotice = "MV-HEVC · 2D Fallback"
            }
            effectiveStereoLayout.isPacked3D && !displayIsFullSbsCapable -> {
                transientGlassesNotice = "3D display mode unavailable — playing 2D"
            }
        }
    }

    // Phase 3: Stateless attach-time recovery when Air 2 / Air 2 Pro attaches stuck in 1280x720@60
    LaunchedEffect(activeExternalDisplayProfile, glassesCapabilities.supportsDisplayModeSwitch) {
        val profile = activeExternalDisplayProfile ?: return@LaunchedEffect
        if (dev.jdtech.jellyfin.player.beam.glasses.GlassesDisplayStateMachine.isStuckIn720pFallback(profile)) {
            if (glassesCapabilities.supportsDisplayModeSwitch && glassesBridgeManager.isConnectionHealthy()) {
                glassesDisplayStateMachine.triggerStatelessRecoveryTo1080p60(glassesBridgeManager)
            } else {
                transientGlassesNotice = "Glasses in 720p fallback — reconnect USB-C for 1080p"
            }
        }
    }

    // Phase 3: Tier 0 <-> Tier 1 Media3 GlEffect boundary handoff (StereoRepackGlEffect + SDR tone-map).
    // Start at "t0" so we NEVER call exo.setVideoEffects(emptyList()) on plain Tier 0 / Tier 2 playback:
    // in Media3 1.11.1, even an empty setVideoEffects() call installs PlaybackVideoGraphWrapper, which
    // rejects SurfaceTexture outputs (w=-1, h=-1) with ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED.
    var appliedTier1Key by remember(player) { mutableStateOf("t0") }
    LaunchedEffect(
        player,
        renderTier,
        needsTier1StereoRepack,
        needsTier1SdrTonemap,
        effectiveStereoLayout,
        videoSize.width,
        videoSize.height,
        videoSize.pixelWidthHeightRatio,
    ) {
        val exo = player as? ExoPlayer ?: return@LaunchedEffect
        val isTier1 = renderTier == dev.jdtech.jellyfin.player.beam.glasses.GlassesRenderTier.TIER_1_MEDIA3_EFFECT
        val targetKey = if (isTier1) {
            "t1:$needsTier1StereoRepack:$needsTier1SdrTonemap:${effectiveStereoLayout.extraKey}:${videoSize.width}x${videoSize.height}"
        } else {
            "t0"
        }
        if (targetKey == appliedTier1Key) return@LaunchedEffect
        val effects: List<androidx.media3.common.Effect> = if (!isTier1) {
            emptyList()
        } else {
            buildList {
                if (needsTier1StereoRepack) {
                    val perEyeAspect = dev.jdtech.jellyfin.player.beam.video.StereoRepackGlEffect.computePerEyeAspect(
                        layout = effectiveStereoLayout,
                        videoWidth = videoSize.width,
                        videoHeight = videoSize.height,
                        pixelWidthHeightRatio = videoSize.pixelWidthHeightRatio,
                    )
                    add(
                        dev.jdtech.jellyfin.player.beam.video.StereoRepackGlEffect(
                            layout = effectiveStereoLayout,
                            perEyeAspect = perEyeAspect,
                        ),
                    )
                } else if (needsTier1SdrTonemap) {
                    // Identity ScaleAndRotateTransformation engages Media3's DefaultVideoFrameProcessor,
                    // which tone-maps HDR10 PQ to SDR when the output display is SDR.
                    add(
                        androidx.media3.effect.ScaleAndRotateTransformation.Builder().build(),
                    )
                }
            }
        }
        val crossingEffectBoundary = (appliedTier1Key.startsWith("t1") != targetKey.startsWith("t1"))
        appliedTier1Key = targetKey
        if (crossingEffectBoundary && exo.isCurrentMediaItemSeekable && exo.playbackState != Player.STATE_IDLE) {
            val savedPos = exo.currentPosition.coerceAtLeast(0L)
            val wasPlaying = exo.playWhenReady
            glassesSessionBinder.beginHpdPause(wasPlaying)
            exo.stop()
            exo.setVideoEffects(effects)
            exo.prepare()
            exo.seekTo(savedPos)
            val resume = glassesSessionBinder.endHpdPauseShouldResume()
            exo.playWhenReady = resume
        } else {
            exo.setVideoEffects(effects)
        }
    }

    LaunchedEffect(glassesDisplayState, renderTier, connectedUsbPid) {
        glassesSessionBinder.updateCrashContext(
            displayState = glassesDisplayState,
            renderTier = renderTier,
            connectedPid = connectedUsbPid,
        )
    }

    // Air 2 Pro automatic electrochromic cinema dimming (800 ms pause-clear debounce, suppressed
    // during seeks, buffering, and TheaterSessionPhase.RECOVERING; temporarily clears when any
    // phone modal opens; always yields to session manual override).
    var debouncedPlayWhenReady by remember { mutableStateOf(player.playWhenReady) }
    val rawPlayWhenReady = player.playWhenReady
    val isTheaterRecovering =
        theaterSnapshot?.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.RECOVERING
    LaunchedEffect(rawPlayWhenReady, isBuffering, isScrubbing, isTheaterRecovering) {
        if (rawPlayWhenReady || isBuffering || isScrubbing || isTheaterRecovering) {
            debouncedPlayWhenReady = true
        } else {
            delay(800L)
            debouncedPlayWhenReady = false
        }
    }
    LaunchedEffect(
        glassesCapabilities.supportsElectrochromicTint,
        isProjectingExternal,
        hasPhoneModalOpen,
        autoDimEnabled,
        debouncedPlayWhenReady,
        manualTintOverride,
    ) {
        if (!glassesCapabilities.supportsElectrochromicTint) return@LaunchedEffect
        val targetTint = glassesSessionBinder.resolveTargetTint(
            isProjectingExternal = isProjectingExternal,
            isStoppingOrLocked = false,
            hasPhoneModalOpen = hasPhoneModalOpen,
            autoDimEnabled = autoDimEnabled,
            debouncedPlayWhenReady = debouncedPlayWhenReady,
        )
        glassesBridgeManager.setTint(targetTint)
    }

    // Opt-in wear-sensor auto-pause (OFF by default, pause-only, >= 1,500 ms debounce,
    // disabled during SyncPlay, Split-A/V, or Phone output, latched under PauseOwner.WEAR_SENSOR).
    LaunchedEffect(
        glassesWearState,
        wearAutoPauseEnabled,
        isProjectingExternal,
        isPlaying,
        syncPlayState.activeGroup,
        localSyncActive,
        splitAvVideoRole,
    ) {
        if (glassesWearState == dev.spatialfin.glasses.WearState.REMOVED &&
            glassesSessionBinder.canTriggerWearAutoPause(
                wearAutoPauseEnabled = wearAutoPauseEnabled,
                isProjectingExternal = isProjectingExternal,
                isPlaying = isPlaying,
                syncPlayActive = syncPlayState.activeGroup != null || localSyncActive,
                splitAvActive = splitAvVideoRole,
            )
        ) {
            delay(1_500L)
            if (glassesBridgeManager.wearState.value == dev.spatialfin.glasses.WearState.REMOVED &&
                player.isPlaying
            ) {
                glassesSessionBinder.addPauseOwner(PauseOwner.WEAR_SENSOR)
                viewModel.playWhenReady = false
                player.pause()
                transientGlassesNotice = "Paused (glasses removed)"
            }
        }
    }

    LaunchedEffect(controlsVisible, isPlaying, hasPhoneModalOpen, isScrubbing, autoHideTrigger, isProjectingExternal) {
        if (controlsVisible && isPlaying && !hasPhoneModalOpen && !isScrubbing) {
            delay(5000L)
            controlsVisible = false
            if (isProjectingExternal &&
                phoneSurfaceMode == dev.jdtech.jellyfin.player.beam.glasses.PhoneSurfaceMode.ACTIVE_CONTROLS
            ) {
                phoneSurfaceMode = dev.jdtech.jellyfin.player.beam.glasses.PhoneSurfaceMode.OLED_BLACKOUT_TOUCHPAD
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            voiceService.destroy()
            speechSynthesizer.destroy()
        }
    }

    val beamAutoSyncScope = rememberCoroutineScope()
    val beamAutoSyncAudioManager = remember(context) {
        context.getSystemService(android.media.AudioManager::class.java)
    }
    val beamAutoSyncController = remember(beamAutoSyncAudioManager, speechSynthesizer) {
        dev.jdtech.jellyfin.player.core.splitav.LiveAutoSyncController(
            audioManager = beamAutoSyncAudioManager,
            suspendVoiceCapture = {
                dev.jdtech.jellyfin.core.audio.VoiceCaptureSuspensionRegistry.acquire("theater_auto_sync")
            },
            onStopTts = { speechSynthesizer.stop() },
        )
    }
    val beamAutoSyncPermissionLauncher =
        androidx.activity.compose.rememberLauncherForActivityResult(
            androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
        ) { granted ->
            if (granted) {
                beamAutoSyncScope.launch {
                    beamAutoSyncController.runAutoSync(SplitAvTheaterBridge.snapshot.value)
                }
            }
        }
    val triggerBeamAutoSync: () -> Unit = {
        val snap = theaterSnapshot
        val eligibility = beamAutoSyncController.checkEligibility(snap)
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
            beamAutoSyncScope.launch { beamAutoSyncController.runAutoSync(snap) }
        } else {
            showBeamAutoSyncRationale = true
        }
    }

    BoxWithConstraints(
        modifier =
            Modifier
                .fillMaxSize()
                .background(Color.Black)
    ) {
        var externalDisplay by remember { mutableStateOf<android.view.Display?>(null) }

        // Render libass at the single-eye resolution of wherever the video actually lands: the
        // external display's native single-eye size (<= 1920x1080) when projecting, otherwise
        // the phone surface size.
        val targetDisplay = if (isProjectingExternal) externalDisplay else null
        val renderWidth: Int
        val renderHeight: Int
        if (targetDisplay != null) {
            val (eyeW, eyeH) = computeSingleEyeSubtitleSize(
                displayWidth = targetDisplay.mode.physicalWidth,
                displayHeight = targetDisplay.mode.physicalHeight,
                isFullSbs = isFullSbs,
            )
            renderWidth = eyeW
            renderHeight = eyeH
        } else {
            renderWidth = with(density) { maxWidth.roundToPx() }.coerceAtLeast(1280)
            renderHeight = with(density) { maxHeight.roundToPx() }.coerceAtLeast(720)
        }
        LaunchedEffect(libassRenderer, renderWidth, renderHeight, player.videoSize.width, player.videoSize.height) {
            val renderer = libassRenderer ?: return@LaunchedEffect
            renderer.resize(
                renderWidth,
                renderHeight,
                player.videoSize.width,
                player.videoSize.height,
            )
        }

        // Multi-display Activity hosting (Android canHostTasks=true): launches BeamGlassesDisplayActivity
        // directly on the external glasses display + BeamGlassesPlaybackService so video, audio, and
        // subtitles keep playing when switching to other apps on the phone or locking the phone screen.
        val activeExternalDisplayId = activeExternalDisplayProfile?.displayId
        var externalActivityLaunchFailed by remember(activeExternalDisplayId) { mutableStateOf(false) }
        val useExternalDisplayActivity = remember(activeExternalDisplayId, externalActivityLaunchFailed, context) {
            activeExternalDisplayId != null &&
                !externalActivityLaunchFailed &&
                BeamGlassesExternalSession.canHostExternalDisplayActivity(context, activeExternalDisplayId)
        }

        val subtitlesVisible = useLibass && uiState.visualSubtitlesEnabled
        LaunchedEffect(subtitlesVisible, libassRenderer, isProjectingExternal, useExternalDisplayActivity) {
            val renderer = libassRenderer ?: return@LaunchedEffect
            if (!subtitlesVisible || (isProjectingExternal && useExternalDisplayActivity)) {
                libassBitmap = null
                return@LaunchedEffect
            }
            while (true) {
                val effectivePosMs = dev.jdtech.jellyfin.player.core.sync.AudioSubtitleSyncController
                    .effectiveLibassPositionMs(
                        rawPositionMs = player.currentPosition,
                        subtitleOffsetMs = currentSubtitleOffsetMs,
                    )
                val result = renderer.renderFrame(effectivePosMs)
                if (result.hasContent) {
                    result.bitmap?.let {
                        libassBitmap = it
                    }
                } else {
                    libassBitmap = null
                }
                delay(16L)
            }
        }

        val statsSnapshot = dev.jdtech.jellyfin.player.xr.rememberPlaybackStatsSnapshot(
            enabled = statsForNerdsEnabled && !isPipMode,
            player = player,
            viewModel = viewModel,
            displayRefreshRateHz = targetDisplay?.refreshRate ?: 0f,
            subtitleEngineSummaryOverride = when {
                !uiState.visualSubtitlesEnabled -> "Off"
                useLibass -> libassRenderer?.runtimeSummary(sinkLabel = "60fps") ?: "libass JNI (60fps)"
                else -> "Media3 Cue Overlay"
            },
            glassesTelemetryProvider = {
                val tintBrightness = buildList {
                    glassesBrightness?.let { b ->
                        val maxStep = glassesCapabilities.maxBrightnessSteps.coerceAtLeast(1)
                        add("OLED ${(b * 100) / maxStep}%")
                    }
                    glassesTint?.let { t -> add("Tint ${t.label}") }
                }.takeIf { it.isNotEmpty() }?.joinToString(" · ")
                glassesSessionBinder.buildTelemetry(
                    displayState = glassesDisplayState,
                    renderTier = renderTier,
                    colorPipeline = when {
                        needsTier1SdrTonemap -> "Tier 1 PQ→SDR"
                        shouldForceSdr && dev.jdtech.jellyfin.player.beam.video.SdrTargetMediaCodecVideoRenderer.isHdrTransfer(inputColorTransfer) ->
                            "Tier 0 HW SDR"
                        else -> "Tier 0 Direct"
                    },
                    hidStatus = glassesHwState.label,
                    tintAndBrightness = tintBrightness,
                )
            },
        )

        Box(
            modifier = Modifier.fillMaxSize()
        ) {
            val currentFrameRate by viewModel.currentFrameRate.collectAsStateWithLifecycle()
            var externalPlayerView by remember { mutableStateOf<PlayerView?>(null) }
            var externalPresentationWindow by remember { mutableStateOf<android.view.Window?>(null) }
            var localPlayerView by remember { mutableStateOf<PlayerView?>(null) }

            val activeProfileForExternal = activeExternalDisplayProfile
            if (isProjectingExternal && useExternalDisplayActivity && activeProfileForExternal != null) {
                androidx.compose.runtime.SideEffect {
                    BeamGlassesExternalSession.updateProjectionState(
                        BeamGlassesProjectionState(
                            displayProfile = activeProfileForExternal,
                            renderTier = renderTier,
                            virtualScale = virtualScale,
                            isFullSbs = isFullSbs,
                            stereoLayout = effectiveStereoLayout,
                            stereoSubtitleDepthStep = stereoSubtitleDepthStep,
                            videoWidth = videoSize.width,
                            videoHeight = videoSize.height,
                            pixelWidthHeightRatio = videoSize.pixelWidthHeightRatio,
                            currentFrameRate = currentFrameRate,
                            subtitleTextColor = subtitleTextColor,
                            subtitleBackgroundColor = subtitleBackgroundColor,
                            subtitleSizeSp = subtitleSizeSp,
                            xrSubtitleSizePx = viewModel.appPreferences.getValue(viewModel.appPreferences.xrSubtitleSize),
                            useLibass = useLibass,
                            visualSubtitlesEnabled = uiState.visualSubtitlesEnabled,
                            subtitleOffsetMs = subtitleOffsetMs,
                            firstFrameRendered = firstFrameRendered,
                            isPlaying = isPlaying,
                            isBuffering = isBuffering,
                            hasPhoneModalOpen = hasPhoneModalOpen,
                            title = uiState.currentSeriesName?.takeIf { it.isNotBlank() } ?: uiState.currentItemTitle,
                            subtitle = if (!uiState.currentSeriesName.isNullOrBlank()) uiState.currentItemTitle else null,
                            logoUri = uiState.currentItemLogoUri,
                            positionMs = currentPosition,
                            durationMs = duration,
                            playbackErrorMessage = uiState.playbackError?.message,
                            scrubToastText = scrubToastText,
                            transientNoticeText = transientGlassesNotice,
                            voiceState = voiceState,
                            partialTranscript = partialTranscript,
                            voiceFeedback = voiceFeedback,
                            voiceMicLevel = voiceMicLevel,
                            statsSnapshot = statsSnapshot,
                            theaterSnapshot = theaterSnapshot,
                        ),
                    )
                }
            }

            DisposableEffect(
                isProjectingExternal,
                useExternalDisplayActivity,
                activeExternalDisplayId,
                player,
                libassRenderer,
            ) {
                if (!isProjectingExternal || !useExternalDisplayActivity || activeExternalDisplayId == null) {
                    onDispose {}
                } else {
                    val session = BeamGlassesExternalSession.startOrUpdateSession(
                        targetDisplayId = activeExternalDisplayId,
                        player = player,
                        libassRenderer = libassRenderer,
                        syncController = viewModel.syncController,
                        onRequestStopFromService = {
                            onBackClick()
                        },
                        onExternalDisplayDetached = {
                            glassesDisplayStateMachine.onExternalDisplayObserved(null)
                        },
                    )
                    BeamGlassesPlaybackService.start(context)
                    val launchOk = runCatching {
                        val launchIntent = BeamGlassesDisplayActivity.createLaunchIntent(context)
                        val options = android.app.ActivityOptions.makeBasic()
                            .setLaunchDisplayId(activeExternalDisplayId)
                        context.startActivity(launchIntent, options.toBundle())
                        true
                    }.onFailure { err ->
                        Timber.w(
                            err,
                            "GLASSES_DISPLAY failed to launch BeamGlassesDisplayActivity on displayId=%d; falling back to Presentation",
                            activeExternalDisplayId,
                        )
                    }.getOrDefault(false)
                    if (!launchOk) {
                        BeamGlassesExternalSession.clearSession(session.sessionId, closeDisplayActivity = true)
                        BeamGlassesPlaybackService.stop(context)
                        externalActivityLaunchFailed = true
                    }
                    onDispose {
                        BeamGlassesExternalSession.clearSession(session.sessionId, closeDisplayActivity = true)
                        BeamGlassesPlaybackService.stop(context)
                    }
                }
            }

            BeamPresentationHost(
                player = player,
                libassRenderer = libassRenderer,
                stateMachine = glassesDisplayStateMachine,
                renderTier = renderTier,
                connectedUsbPid = connectedUsbPid,
                virtualScale = virtualScale,
                isFullSbs = isFullSbs,
                stereoLayout = effectiveStereoLayout,
                stereoSubtitleDepthStep = stereoSubtitleDepthStep,
                videoWidth = videoSize.width,
                videoHeight = videoSize.height,
                pixelWidthHeightRatio = videoSize.pixelWidthHeightRatio,
                subtitleTextColor = subtitleTextColor,
                subtitleBackgroundColor = subtitleBackgroundColor,
                subtitleSizeSp = subtitleSizeSp,
                xrSubtitleSizePx = viewModel.appPreferences.getValue(viewModel.appPreferences.xrSubtitleSize),
                useLibass = useLibass,
                visualSubtitlesEnabled = uiState.visualSubtitlesEnabled,
                libassBitmapProvider = { libassBitmap },
                onExternalPlayerViewChanged = { externalPlayerView = it },
                onExternalWindowChanged = { externalPresentationWindow = it },
                onActiveDisplayChanged = { disp, _ -> externalDisplay = disp },
                useExternalDisplayActivity = useExternalDisplayActivity,
                keepAliveWhenStopped = keepPresentationWhileStopped,
                hudContent = {
                    BeamGlassesHud(
                        isFullSbs = isFullSbs,
                        firstFrameRendered = firstFrameRendered,
                        isPlaying = isPlaying,
                        isBuffering = isBuffering,
                        hasPhoneModalOpen = hasPhoneModalOpen,
                        title = uiState.currentSeriesName?.takeIf { it.isNotBlank() } ?: uiState.currentItemTitle,
                        subtitle = if (!uiState.currentSeriesName.isNullOrBlank()) uiState.currentItemTitle else null,
                        logoUri = uiState.currentItemLogoUri,
                        positionMs = currentPosition,
                        durationMs = duration,
                        playbackErrorMessage = uiState.playbackError?.message,
                        scrubToastText = scrubToastText,
                        transientNoticeText = transientGlassesNotice,
                        voiceState = voiceState,
                        partialTranscript = partialTranscript,
                        voiceFeedback = voiceFeedback,
                        voiceMicLevel = voiceMicLevel,
                        statsSnapshot = statsSnapshot,
                        theaterSnapshot = theaterSnapshot,
                    )
                },
            )

            if (!isProjectingExternal && !isHpdSwitching) {
                val playerView =
                    remember {
                        PlayerView(context).apply {
                            useController = false
                            setBackgroundColor(android.graphics.Color.BLACK)
                        }
                    }

                DisposableEffect(player, subtitleTextColor, subtitleBackgroundColor, subtitleSizeSp) {
                    localPlayerView = playerView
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
                        localPlayerView = null
                        playerView.player = null
                    }
                }

                AndroidView(
                    factory = { playerView },
                    modifier = Modifier.fillMaxSize(),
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
            } else if (isHpdSwitching) {
                // Static holding banner during HPD reconnect without mounting local PlayerView.
                Box(
                    modifier = Modifier.fillMaxSize().background(Color.Black),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "Switching glasses display mode\u2026",
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
            } else {
                // Pure OLED black backdrop on phone while projecting externally.
                Box(modifier = Modifier.fillMaxSize().background(Color.Black))
            }

            LaunchedEffect(
                currentFrameRate,
                firstFrameRendered,
                isProjectingExternal,
                externalPlayerView,
                localPlayerView,
            ) {
                val activeView = if (isProjectingExternal) externalPlayerView else localPlayerView
                val activeWindow = if (isProjectingExternal) {
                    externalPresentationWindow
                } else {
                    (context as? android.app.Activity)?.window
                }
                val surface = (activeView?.videoSurfaceView as? android.view.SurfaceView)?.holder?.surface
                dev.jdtech.jellyfin.player.core.video.SurfaceFrameRateController.applyFrameRate(
                    surface = surface,
                    window = activeWindow,
                    frameRate = currentFrameRate,
                    allowNonSeamlessSwitch = false,
                )
            }

            // Touch interceptor overlay: sits above the local player/subtitles but below controls.
            // Disabled during Universal vertical-swipe conflict while projecting onto glasses.
            if (!isProjectingExternal || phoneSurfaceMode == dev.jdtech.jellyfin.player.beam.glasses.PhoneSurfaceMode.ACTIVE_CONTROLS) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(uiState.currentItemKind, isProjectingExternal) {
                            if (!isProjectingExternal && uiState.currentItemKind == "Universal") {
                                var totalDrag = 0f
                                var triggered = false
                                detectDragGestures(
                                    onDragStart = { _ ->
                                        totalDrag = 0f
                                        triggered = false
                                    },
                                    onDragEnd = { },
                                ) { change, dragAmount ->
                                    change.consume()
                                    totalDrag += dragAmount.y
                                    if (!triggered) {
                                        if (totalDrag < -50f) {
                                            viewModel.skipToNextItem()
                                            triggered = true
                                        } else if (totalDrag > 50f) {
                                            viewModel.skipToPreviousItem()
                                            triggered = true
                                        }
                                    }
                                }
                            }
                        }
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {
                                if (isProjectingExternal) {
                                    controlsVisible = !controlsVisible
                                    if (controlsVisible) {
                                        autoHideTrigger++
                                    } else {
                                        phoneSurfaceMode =
                                            dev.jdtech.jellyfin.player.beam.glasses.PhoneSurfaceMode.OLED_BLACKOUT_TOUCHPAD
                                    }
                                } else {
                                    controlsVisible = !controlsVisible
                                    if (controlsVisible) autoHideTrigger++
                                }
                            },
                        )
                )
            }

            // While the first video frame is still pending (initial buffering /
            // surface attach) show a spinner instead of the misleading Play
            // overlay; the controls and pause overlay below are held back too.
            if (!firstFrameRendered && !isPipMode && uiState.playbackError == null) {
                androidx.compose.material3.CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.Center),
                    color = Color.White,
                )
            }

            // Playback failure surface (e.g. an 8K stream a 4K decoder can't
            // handle): without it the screen would stay black with the spinner.
            uiState.playbackError?.let { error ->
                AlertDialog(
                    onDismissRequest = { viewModel.dismissPlaybackError(); onBackClick() },
                    title = { Text(stringResource(LocalR.string.player_error_title)) },
                    text = { Text(error.message) },
                    confirmButton = {
                        if (error.canTranscodeOffline) {
                            TextButton(onClick = { viewModel.transcodeCurrentItemForOffline() }) {
                                Text("Transcode for Offline")
                            }
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { viewModel.dismissPlaybackError(); onBackClick() }) {
                            Text(stringResource(CoreR.string.close))
                        }
                    },
                )
            }

            (transcodeState as? OnDeviceTranscodeState.InProgress)?.let { inProgress ->
                AlertDialog(
                    onDismissRequest = { viewModel.cancelOnDeviceTranscode() },
                    title = { Text("Transcoding for Offline Playback") },
                    text = {
                        Column {
                            Text(inProgress.title.orEmpty())
                            Spacer(Modifier.height(12.dp))
                            LinearProgressIndicator(
                                progress = { inProgress.progressPercent / 100f },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = "${inProgress.progressPercent}%",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    },
                    confirmButton = {},
                    dismissButton = {
                        TextButton(onClick = { viewModel.cancelOnDeviceTranscode() }) {
                            Text(stringResource(CoreR.string.cancel))
                        }
                    },
                )
            }

            val beamRecoverySnapshot = theaterSnapshot
            val beamInRecoveryUi = beamRecoverySnapshot != null && (
                beamRecoverySnapshot.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.RECOVERING ||
                beamRecoverySnapshot.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.RECOVERY_PROMPT
            )
            if (beamInRecoveryUi && !isPipMode && beamRecoverySnapshot != null) {
                val isTablet = androidx.compose.ui.platform.LocalConfiguration.current.smallestScreenWidthDp >= 600
                val deviceLabel = if (isTablet) "Tablet" else "Phone"
                val roomName = beamRecoverySnapshot.availableRooms.firstOrNull { it.isCurrent }?.roomName
                    ?: beamRecoverySnapshot.serverName?.takeIf { it.isNotBlank() }
                    ?: "Theater"
                val message = beamRecoverySnapshot.banner?.message?.takeIf { it.isNotBlank() }
                    ?: TheaterHudHelpers.formatFaultMessage(
                        stage = beamRecoverySnapshot.telemetry.lastFaultStage,
                        code = beamRecoverySnapshot.telemetry.lastFaultCode,
                        roomName = roomName,
                        deviceLabel = deviceLabel,
                    )
                val isRecoveringPhase =
                    beamRecoverySnapshot.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.RECOVERING
                val remaining = beamRecoverySnapshot.recoveryRemainingSeconds
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = if (isRecoveringPhase) Color(0xE61E293B) else Color(0xE67F1D1D),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .windowInsetsPadding(
                            WindowInsets.safeDrawing.only(
                                WindowInsetsSides.Top + WindowInsetsSides.Horizontal,
                            ),
                        )
                        .padding(top = 12.dp, start = 16.dp, end = 16.dp)
                        .widthIn(max = 600.dp),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            if (isRecoveringPhase) {
                                androidx.compose.material3.CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = Color(0xFF4FC3F7),
                                )
                            }
                            Text(
                                text = if (isRecoveringPhase && remaining != null) {
                                    "$message (${remaining}s)"
                                } else {
                                    message
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = Color.White,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (beamRecoverySnapshot.canRetryRoom || isRecoveringPhase) {
                                TextButton(
                                    onClick = {
                                        SplitAvTheaterBridge.emitClientEvent(TheaterClientEvent.ReconnectRequested)
                                    },
                                ) {
                                    Text(
                                        text = TheaterHudHelpers.retryButtonLabel(beamRecoverySnapshot.phase, roomName),
                                        color = Color(0xFF4FC3F7),
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                            }
                            TextButton(
                                onClick = {
                                    SplitAvTheaterBridge.emitClientEvent(TheaterClientEvent.FoldBackRequested)
                                },
                            ) {
                                Text(
                                    text = TheaterHudHelpers.switchToLocalAudioLabel(deviceLabel),
                                    color = Color(0xFF81C784),
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }
                }
            }

            val beamAutoSyncStatus = theaterSnapshot?.autoSync
            if (!beamInRecoveryUi && !isPipMode && beamAutoSyncStatus != null &&
                beamAutoSyncStatus.state != dev.jdtech.jellyfin.player.core.splitav.TheaterAutoSyncState.IDLE
            ) {
                val pillBg = when (beamAutoSyncStatus.state) {
                    dev.jdtech.jellyfin.player.core.splitav.TheaterAutoSyncState.SUCCEEDED -> Color(0xE6143D2B)
                    dev.jdtech.jellyfin.player.core.splitav.TheaterAutoSyncState.FAILED -> Color(0xE67F1D1D)
                    else -> Color(0xE61E293B)
                }
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = pillBg,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .windowInsetsPadding(
                            WindowInsets.safeDrawing.only(
                                WindowInsetsSides.Top + WindowInsetsSides.Horizontal,
                            ),
                        )
                        .padding(top = 12.dp, start = 16.dp, end = 16.dp)
                        .widthIn(max = 540.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (beamAutoSyncStatus.state.isInProgress) {
                            androidx.compose.material3.CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = Color(0xFF4FC3F7),
                            )
                        }
                        Text(
                            text = beamAutoSyncStatus.message ?: "Auto-Sync",
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color.White,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (beamAutoSyncStatus.canUndo) {
                            TextButton(
                                onClick = {
                                    SplitAvTheaterBridge.emitClientEvent(TheaterClientEvent.UndoAutoSyncRequested)
                                },
                            ) {
                                Text(
                                    text = "Undo",
                                    color = Color(0xFF4FC3F7),
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }
                }
            }

            if (showBeamAutoSyncRationale) {
                AlertDialog(
                    onDismissRequest = { showBeamAutoSyncRationale = false },
                    title = { Text("Microphone Access for Auto-Sync") },
                    text = {
                        Text(
                            "Auto-Sync listens for 4.5 seconds to align room speaker timing with video. Microphone audio stays in memory on this device and is never saved or sent over the network.",
                        )
                    },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                showBeamAutoSyncRationale = false
                                beamAutoSyncPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            },
                        ) {
                            Text("Continue")
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { showBeamAutoSyncRationale = false }) {
                            Text(stringResource(CoreR.string.cancel))
                        }
                    },
                )
            }

            AnimatedVisibility(
                visible = firstFrameRendered && controlsVisible && !isPipMode &&
                    (!isProjectingExternal || phoneSurfaceMode == dev.jdtech.jellyfin.player.beam.glasses.PhoneSurfaceMode.ACTIVE_CONTROLS),
                enter = fadeIn(),
                exit = fadeOut(),
            ) {
                BeamControllerOverlay(
                    player = player,
                    viewModel = viewModel,
                    uiState = uiState,
                    isPlaying = isPlaying,
                    currentPosition = currentPosition,
                    duration = duration,
                    availableSources = availableSources,
                    sourcesLoading = sourcesLoading,
                    syncPlayState = syncPlayState,
                    localSyncUiState = localSyncUiState,
                    voiceState = voiceState,
                    splitAvVideoRole = splitAvVideoRole,
                    theaterSnapshot = theaterSnapshot,
                    hasExternalDisplay = attachedExternalProfile != null,
                    isProjectingExternal = isProjectingExternal,
                    onEnterTouchpadBlackout = {
                        controlsVisible = false
                        phoneSurfaceMode =
                            dev.jdtech.jellyfin.player.beam.glasses.PhoneSurfaceMode.OLED_BLACKOUT_TOUCHPAD
                    },
                    onEnterPocketLock = {
                        controlsVisible = false
                        phoneSurfaceMode =
                            dev.jdtech.jellyfin.player.beam.glasses.PhoneSurfaceMode.POCKET_LOCK
                    },
                    onResetAutoHide = { autoHideTrigger++ },
                    onEndSplitAvFromMaster = onEndSplitAvFromMaster,
                    onTriggerAutoSync = triggerBeamAutoSync,
                    onBackClick = onBackClick,
                onOpenDialog = { activeDialog = it },
                onSelectQuality = onSelectQuality,
                    onSelectSource = onSelectSource,
                    onVoiceClick = {
                        if (!viewModel.appPreferences.getValue(viewModel.appPreferences.voiceControlEnabled)) {
                            voiceFeedback = "Voice commands are disabled in settings."
                            return@BeamControllerOverlay
                        }
                        ensureRecordAudioPermission { granted ->
                            if (!granted) {
                                voiceFeedback = "Microphone permission was denied."
                                return@ensureRecordAudioPermission
                            }
                            if (voiceState == BeamVoiceState.LISTENING) {
                                voiceService.stopListening()
                            } else {
                                voiceFeedback = null
                                voiceService.startListening { transcript ->
                                    coroutineScope.launch {
                                        val snapshot = buildVoiceSnapshot(
                                            uiState = uiState,
                                            player = player,
                                            controlsVisible = latestControlsVisible,
                                            syncPlayState = latestSyncPlayState,
                                            mediaStreams = uiState.currentMediaStreams,
                                        )
                                        val result = commandCoordinator.parse(transcript, snapshot)
                                        val feedback =
                                            when (val action = result.action) {
                                                is XrPlayerAction.ChatQuery -> {
                                                    val reply = chatEngine.query(
                                                        question = action.query,
                                                        playerState = snapshot,
                                                        verbosity = viewModel.appPreferences.getValue(viewModel.appPreferences.voiceAssistantVerbosity),
                                                        spoilerPolicy = viewModel.appPreferences.getValue(viewModel.appPreferences.voiceAssistantSpoilerPolicy),
                                                        conversationHistory = conversationHistory.toList(),
                                                        onGetSuggestions = { viewModel.repository.getSuggestions() },
                                                    )
                                                    if (reply != null) {
                                                        conversationHistory.add(action.query to reply)
                                                        if (conversationHistory.size > 6) conversationHistory.removeAt(0)
                                                    }
                                                    reply
                                                }
                                                else -> sessionController.dispatch(action)
                                            }
                                        voiceFeedback = feedback
                                        if (viewModel.appPreferences.getValue(viewModel.appPreferences.voiceAssistantSpokenReplies)) {
                                            speechSynthesizer.speak(feedback)
                                        }
                                        voiceService.resetState()
                                    }
                                }
                            }
                        }
                    },
                    onPlayNext = { nextEpisode ->
                        if (player.hasNextMediaItem()) {
                            player.seekToNextMediaItem()
                            player.play()
                        } else {
                            coroutineScope.launch {
                                playStandaloneNextItem(
                                    viewModel = viewModel,
                                    nextEpisode = nextEpisode,
                                )
                            }
                        }
                    },
                )
            }

            // Inline non-blocking Watch Together status / disconnect grace / barrier banner.
            if (localSyncActive && !isPipMode &&
                (localSyncUiState.statusBanner != null ||
                    localSyncUiState.showDisconnectGracePrompt ||
                    localSyncUiState.showBarrierTimeoutBanner)
            ) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = Color(0xD91A2232),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .windowInsetsPadding(
                            WindowInsets.safeDrawing.only(
                                WindowInsetsSides.Top + WindowInsetsSides.Horizontal,
                            ),
                        )
                        .padding(top = 72.dp, start = 16.dp, end = 16.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val bannerText = when {
                            localSyncUiState.showDisconnectGracePrompt ->
                                "${localSyncUiState.disconnectedPeerNames.joinToString(", ").ifBlank { "Partner" }} disconnected"
                            localSyncUiState.showBarrierTimeoutBanner ->
                                "Waiting on ${localSyncUiState.barrierMissingPeerNames.joinToString(", ").ifBlank { "partner" }}…"
                            else -> localSyncUiState.statusBanner ?: ""
                        }
                        Text(
                            text = bannerText,
                            style = MaterialTheme.typography.labelMedium,
                            color = Color(0xFFFFCC80),
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (localSyncUiState.isHost && localSyncUiState.showDisconnectGracePrompt) {
                            TextButton(onClick = { localSyncSessionManager.keepWaiting() }) {
                                Text("Keep waiting", color = Color.White)
                            }
                            TextButton(onClick = { localSyncSessionManager.continueSolo() }) {
                                Text("Continue solo", color = Color(0xFF4FC3F7))
                            }
                        } else if (localSyncUiState.isHost && localSyncUiState.showBarrierTimeoutBanner) {
                            TextButton(onClick = { localSyncSessionManager.continueSolo() }) {
                                Text("Continue solo", color = Color(0xFF4FC3F7))
                            }
                        }
                    }
                }
            }

            // Fladder-style pause overlay — logo / title top-left, wall-clock + ETA top-right.
            // Hidden while the full controller overlay is on-screen so the top-right clock doesn't
            // collide with the top action row (Mic / SyncPlay / Quality). The controls auto-hide,
            // at which point the pause overlay takes over.
            dev.jdtech.jellyfin.core.presentation.components.PlayerPauseOverlay(
                visible = !isProjectingExternal && firstFrameRendered && !isPlaying && !isPipMode && !controlsVisible,
                title = uiState.currentSeriesName?.takeIf { it.isNotBlank() } ?: uiState.currentItemTitle,
                subtitle = if (!uiState.currentSeriesName.isNullOrBlank()) uiState.currentItemTitle else null,
                positionMs = currentPosition,
                durationMs = duration,
                statusBadge = localSyncUiState.attributionBadge(),
                logoSlot = uiState.currentItemLogoUri?.let { uri ->
                    {
                        coil3.compose.AsyncImage(
                            model = uri,
                            contentDescription = null,
                            modifier = Modifier.heightIn(max = 72.dp).widthIn(max = 320.dp),
                            contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                        )
                    }
                },
            )

            if (statsSnapshot != null && !isPipMode &&
                (!isProjectingExternal || phoneSurfaceMode == dev.jdtech.jellyfin.player.beam.glasses.PhoneSurfaceMode.ACTIVE_CONTROLS)
            ) {
                dev.jdtech.jellyfin.player.xr.PlaybackStatsOverlay(
                    snapshot = statsSnapshot,
                    onClose = { statsForNerdsEnabled = false },
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .windowInsetsPadding(
                            WindowInsets.safeDrawing.only(
                                WindowInsetsSides.Top + WindowInsetsSides.Horizontal
                            )
                        )
                        .padding(top = 72.dp, start = 16.dp),
                )
            }

            if (!isPipMode &&
                (!isProjectingExternal || phoneSurfaceMode == dev.jdtech.jellyfin.player.beam.glasses.PhoneSurfaceMode.ACTIVE_CONTROLS)
            ) {
                VoiceOrbOverlay(
                    state = when (voiceState) {
                        BeamVoiceState.IDLE -> XrVoiceState.IDLE
                        BeamVoiceState.LISTENING -> XrVoiceState.LISTENING
                        BeamVoiceState.PROCESSING -> XrVoiceState.PROCESSING
                        BeamVoiceState.ERROR -> XrVoiceState.ERROR
                    },
                    partialTranscript = partialTranscript,
                    feedbackText = voiceFeedback,
                    micLevel = voiceMicLevel,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .windowInsetsPadding(
                            WindowInsets.safeDrawing.only(
                                WindowInsetsSides.Top + WindowInsetsSides.Horizontal
                            )
                        )
                        .padding(top = 72.dp),
                )
            }

            // OLED blackout touchpad and Pocket Lock overlay while projecting to glasses.
            if (isProjectingExternal && !isPipMode && !hasPhoneModalOpen &&
                phoneSurfaceMode != dev.jdtech.jellyfin.player.beam.glasses.PhoneSurfaceMode.ACTIVE_CONTROLS
            ) {
                BeamTouchpadOverlay(
                    mode = phoneSurfaceMode,
                    seekBackIncrementMs = viewModel.appPreferences.getValue(viewModel.appPreferences.playerSeekBackInc),
                    seekForwardIncrementMs = viewModel.appPreferences.getValue(viewModel.appPreferences.playerSeekForwardInc),
                    currentPositionMs = currentPosition,
                    durationMs = duration,
                    theaterSnapshot = theaterSnapshot,
                    onWakeControls = {
                        phoneSurfaceMode =
                            dev.jdtech.jellyfin.player.beam.glasses.PhoneSurfaceMode.ACTIVE_CONTROLS
                        controlsVisible = true
                        autoHideTrigger++
                    },
                    onUnlockPocketLock = {
                        phoneSurfaceMode =
                            dev.jdtech.jellyfin.player.beam.glasses.PhoneSurfaceMode.ACTIVE_CONTROLS
                        controlsVisible = true
                        autoHideTrigger++
                    },
                    onSeekPreviewChanged = { scrubbing, previewMs ->
                        isScrubbing = scrubbing
                        scrubToastText = if (scrubbing && previewMs != null) {
                            formatBeamScrubTimestamp(previewMs, duration)
                        } else {
                            null
                        }
                    },
                    onSeekCommit = { targetMs ->
                        player.seekTo(targetMs)
                        currentPosition = targetMs
                        scrubToastText = null
                    },
                    onSkipByDelta = { deltaMs ->
                        val maxDur = duration.coerceAtLeast(0L)
                        val target = if (maxDur > 0L) {
                            (player.currentPosition + deltaMs).coerceIn(0L, maxDur)
                        } else {
                            (player.currentPosition + deltaMs).coerceAtLeast(0L)
                        }
                        player.seekTo(target)
                        currentPosition = target
                        val sign = if (deltaMs >= 0L) "+" else ""
                        transientGlassesNotice = "Seek ${sign}${deltaMs / 1000L}s · ${formatBeamScrubTimestamp(target, duration)}"
                    },
                    onTransientGlassesNotice = { msg -> transientGlassesNotice = msg },
                )
            }
        }
    }

    if (isPipMode) return

    when (activeDialog) {
        BeamPlayerDialog.Audio ->
            BeamTrackSelectionDialog(
                title = stringResource(LocalR.string.select_audio_track),
                player = player,
                trackType = C.TRACK_TYPE_AUDIO,
                onTrackSelected = { index ->
                    viewModel.switchToTrack(C.TRACK_TYPE_AUDIO, index)
                    activeDialog = null
                },
                onStreamSelected = { streamIndex ->
                    viewModel.changeAudioStream(streamIndex)
                    activeDialog = null
                },
                onDismiss = { activeDialog = null },
                mediaStreams = uiState.currentMediaStreams,
                activeAudioStreamIndex = uiState.currentAudioStreamIndex,
                forceServerSideAudio = splitAvVideoRole,
            )
        BeamPlayerDialog.Subtitle ->
            BeamTrackSelectionDialog(
                title = stringResource(LocalR.string.select_subtitle_track),
                player = player,
                trackType = C.TRACK_TYPE_TEXT,
                onTrackSelected = { index ->
                    viewModel.switchToTrack(C.TRACK_TYPE_TEXT, index)
                    activeDialog = null
                },
                onDismiss = { activeDialog = null },
                onSearchSubtitles = if (isLocalSyncGuest) null else ({ activeDialog = BeamPlayerDialog.SearchSubtitles }),
                mediaStreams = uiState.currentMediaStreams,
            )
        BeamPlayerDialog.SearchSubtitles ->
            Dialog(onDismissRequest = { 
                activeDialog = null
                viewModel.clearSubtitleSearchState() 
            }) {
                BeamSubtitleSearchDialogContent(
                    viewModel = viewModel,
                    onDismiss = { 
                        activeDialog = null
                        viewModel.clearSubtitleSearchState()
                    }
                )
            }
        BeamPlayerDialog.Chapters ->
            BeamChapterDialog(
                chapters = uiState.currentChapters,
                onSelectChapter = { index ->
                    viewModel.seekToChapterIndex(index)
                    activeDialog = null
                },
                onDismiss = { activeDialog = null },
            )
        BeamPlayerDialog.Quality ->
            BeamQualityDialog(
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
        BeamPlayerDialog.Sync -> {
            val beamAutoSyncEligibility = beamAutoSyncController.checkEligibility(theaterSnapshot)
            Dialog(
                onDismissRequest = { activeDialog = null },
                properties = DialogProperties(usePlatformDefaultWidth = false),
            ) {
                dev.jdtech.jellyfin.player.xr.SyncOffsetDialogContent(
                    subtitleOffsetMs = subtitleOffsetMs,
                    audioOffsetMs = audioOffsetMs,
                    onAdjustSubtitleOffsetMs = { viewModel.adjustSubtitleOffsetMs(it) },
                    onResetSubtitleOffset = { viewModel.setSubtitleOffsetMs(0L) },
                    onAdjustAudioOffsetMs = { viewModel.adjustAudioOffsetMs(it) },
                    onResetAudioOffset = { viewModel.setAudioOffsetMs(0L) },
                    theaterSnapshot = theaterSnapshot,
                    onTriggerAutoSync = if (theaterSnapshot?.active == true) triggerBeamAutoSync else null,
                    autoSyncDisabledReason = if (theaterSnapshot?.active == true && !beamAutoSyncEligibility.canRun) {
                        beamAutoSyncEligibility.userMessage
                    } else {
                        null
                    },
                    onDismiss = { activeDialog = null },
                    showPassthroughControls = false,
                )
            }
        }
        BeamPlayerDialog.Source ->
            BeamSourceDialog(
                sources = availableSources,
                selectedSourceId = uiState.currentMediaSourceId,
                isLoading = sourcesLoading,
                onSelectSource = { sourceIndex ->
                    onSelectSource(sourceIndex)
                    activeDialog = null
                },
                onDismiss = { activeDialog = null },
            )
        BeamPlayerDialog.SyncPlay -> {
            val currentItemForHost by viewModel.currentPlayerItemFlow.collectAsStateWithLifecycle()
            val resolvedMediaUri = viewModel.currentMediaUri?.toString()
                ?: currentItemForHost?.mediaSourceUri
            LocalWatchTogetherPlayerDialog(
                sessionManager = localSyncSessionManager,
                systemModalGraceState = systemModalGraceState,
                jellyfinSyncPlayState = syncPlayState,
                canHostCurrentItem = !isLocalSyncGuest && currentItemForHost != null,
                currentMediaUriString = resolvedMediaUri,
                isCurrentItemJellyfin = currentItemForHost?.contentSource == PlayerContentSource.JELLYFIN,
                canUseServerSyncPlay = viewModel.canUseServerSyncPlay(),
                autoStartOnOpen = openSyncPlayOnStart,
                preferredMode = preferredWatchTogetherMode,
                statsForNerdsEnabled = statsForNerdsEnabled,
                onToggleStatsForNerds = { statsForNerdsEnabled = !statsForNerdsEnabled },
                onStartHost = onStartLocalSyncHost,
                onJoinedAsGuest = { /* LocalSyncPlayerCoordinator loads item automatically */ },
                onRefreshJellyfinGroups = { viewModel.refreshSyncPlayGroups() },
                onCreateJellyfinGroup = { viewModel.createSyncPlayGroup() },
                onJoinJellyfinGroup = { viewModel.joinSyncPlayGroup(it) },
                onLeaveJellyfinGroup = { viewModel.leaveSyncPlayGroup() },
                onDismiss = { activeDialog = null },
            )
        }
        BeamPlayerDialog.Cast -> {
            // The picker + casting controller live in :fcast. The controller is the
            // process-singleton, so a cast started here keeps streaming after the
            // Activity exits.
            dev.jdtech.jellyfin.fcast.ui.FCastSenderHost(
                visible = true,
                buildPlayMessage = {
                    val item = player.currentMediaItem ?: return@FCastSenderHost null
                    val cfg = item.localConfiguration ?: return@FCastSenderHost null
                    val url = cfg.uri.toString()
                    val container =
                        cfg.mimeType
                            ?: dev.jdtech.jellyfin.fcast.sender.PlayMessageBuilder.guessContainer(url)
                            ?: "video/mp4"
                    // Pause-on-cast: stop the local decoder so the receiver takes over.
                    player.pause()
                    dev.jdtech.jellyfin.fcast.sender.PlayMessageBuilder.build(
                        url = url,
                        container = container,
                        positionSeconds = (player.currentPosition.coerceAtLeast(0L)) / 1000.0,
                        title = uiState.currentItemTitle,
                    )
                },
                controller = fcastCastingController,
                onDismiss = { activeDialog = null },
                onCastFailed = { reason -> voiceFeedback = "Cast failed: $reason" },
            )
        }
        BeamPlayerDialog.TheaterRoom -> {
            BeamTheaterRoomDialog(
                theaterSnapshot = theaterSnapshot,
                onSelectRoom = { receiverId ->
                    SplitAvTheaterBridge.emitClientEvent(
                        TheaterClientEvent.SwitchRoom(receiverId),
                    )
                    activeDialog = null
                },
                onDismiss = { activeDialog = null },
            )
        }
        BeamPlayerDialog.GlassesControl -> {
            BeamGlassesControlSheet(
                attachedDisplay = attachedExternalProfile,
                outputTarget = glassesOutputTarget,
                virtualScale = virtualScale,
                isFullSbsActive = isFullSbs,
                audioRouteState = audioRouteState,
                onSetOutputTarget = { target ->
                    glassesDisplayStateMachine.setVideoOutputTarget(target)
                    if (target == dev.jdtech.jellyfin.player.beam.glasses.GlassesVideoOutputTarget.PHONE) {
                        phoneSurfaceMode =
                            dev.jdtech.jellyfin.player.beam.glasses.PhoneSurfaceMode.ACTIVE_CONTROLS
                        onUpdateTouchpadBrightness(false)
                    }
                },
                onSetVirtualScale = { newScale ->
                    val clamped = newScale.coerceIn(0.75f, 1.0f)
                    virtualScale = clamped
                    viewModel.appPreferences.setValue(viewModel.appPreferences.glassesVirtualScale, clamped)
                },
                onEnterTouchpadBlackout = {
                    controlsVisible = false
                    phoneSurfaceMode =
                        dev.jdtech.jellyfin.player.beam.glasses.PhoneSurfaceMode.OLED_BLACKOUT_TOUCHPAD
                },
                onEnterPocketLock = {
                    controlsVisible = false
                    phoneSurfaceMode =
                        dev.jdtech.jellyfin.player.beam.glasses.PhoneSurfaceMode.POCKET_LOCK
                },
                onOpenSyncDialog = { activeDialog = BeamPlayerDialog.Sync },
                onDismiss = { activeDialog = null },
                extraControls = {
                    BeamXrealHidControlsSection(
                        hwState = glassesHwState,
                        capabilities = glassesCapabilities,
                        currentBrightness = glassesBrightness,
                        currentTint = glassesTint,
                        manualTintOverride = manualTintOverride,
                        wearAutoPauseEnabled = wearAutoPauseEnabled,
                        onSetBrightness = { step ->
                            coroutineScope.launch { glassesBridgeManager.setBrightness(step) }
                        },
                        onSelectTint = { level ->
                            glassesSessionBinder.setManualSessionTintOverride(level)
                            if (level != null) {
                                coroutineScope.launch { glassesBridgeManager.setTint(level) }
                            }
                        },
                        onToggleWearAutoPause = { enabled ->
                            viewModel.appPreferences.setValue(viewModel.appPreferences.glassesWearAutoPause, enabled)
                        },
                        onRetryPermission = { glassesBridgeManager.requestOrRetryPermission() },
                    )
                    androidx.compose.material3.HorizontalDivider()
                    val verifiedModes = remember(glassesCapabilities.productId, glassesCapabilities.firmwareVersion) {
                        glassesDisplayStateMachine.verifiedModesForCurrentHost(
                            productId = glassesCapabilities.productId,
                            firmwareVersion = glassesCapabilities.firmwareVersion.orEmpty(),
                        )
                    }
                    BeamGlassesStereoAndModeSection(
                        detectedLayout = detectedStereoLayout,
                        manualLayoutOverride = manualStereoLayoutOverride,
                        isFullSbsActive = isFullSbs,
                        stereoSubtitleDepthStep = stereoSubtitleDepthStep,
                        hpdModeSwitchEnabled = hpdModeSwitchEnabled,
                        verifiedModeKeys = verifiedModes,
                        isSplitAvActive = splitAvVideoRole,
                        onSelectLayoutOverride = { manualStereoLayoutOverride = it },
                        onSetStereoSubtitleDepthStep = { stereoSubtitleDepthStep = it },
                        onRequestVerifiedMode = { targetMode ->
                            val wasPlaying = player.playWhenReady
                            glassesSessionBinder.beginHpdPause(wasPlaying)
                            player.pause()
                            (player as? ExoPlayer)?.setVideoSurface(null)
                            val started = glassesDisplayStateMachine.beginModeSwitch(
                                targetMode = targetMode,
                                bridge = glassesBridgeManager,
                                requiresUserConfirmation = false,
                            )
                            if (!started && glassesSessionBinder.endHpdPauseShouldResume()) {
                                player.play()
                            }
                            activeDialog = null
                        },
                    )
                },
            )
        }
        null -> Unit
    }

    if (voiceSearchQuery != null || voiceSearchError != null || voiceResults.isNotEmpty()) {
        BeamVoiceSearchDialog(
            query = voiceSearchQuery.orEmpty(),
            results = voiceResults,
            error = voiceSearchError,
            onDismiss = {
                sessionController.clearPendingSelection()
                voiceSearchQuery = null
                voiceResults = emptyList()
                voiceSearchError = null
            },
            onSelect = { item ->
                coroutineScope.launch {
                    BeamPlayerActivity.resolveAndCreateIntentForSpatialItem(
                        context = context,
                        repository = viewModel.repository,
                        item = item,
                    )?.let { intent -> context.startActivity(intent) }
                }
            },
        )
    }
}

internal enum class BeamPlayerDialog {
    Audio,
    Subtitle,
    SearchSubtitles,
    Chapters,
    Quality,
    Sync,
    Source,
    SyncPlay,
    Cast,
    TheaterRoom,
    GlassesControl,
}

private fun formatBeamScrubTimestamp(positionMs: Long, durationMs: Long): String {
    fun fmt(ms: Long): String {
        val totalSec = (ms.coerceAtLeast(0L) / 1_000L)
        val hours = totalSec / 3600L
        val minutes = (totalSec % 3600L) / 60L
        val seconds = totalSec % 60L
        return if (hours > 0L) {
            String.format(java.util.Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(java.util.Locale.US, "%d:%02d", minutes, seconds)
        }
    }
    return if (durationMs > 0L) "${fmt(positionMs)} / ${fmt(durationMs)}" else fmt(positionMs)
}

@Composable
private fun BeamTheaterRoomDialog(
    theaterSnapshot: TheaterSessionSnapshot?,
    onSelectRoom: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val rooms = theaterSnapshot?.availableRooms.orEmpty()
    val localSelected = theaterSnapshot?.active != true
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Switch Audio Room") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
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
                                fontWeight = if (room.isCurrent) FontWeight.SemiBold else FontWeight.Normal,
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
                            text = "This Device",
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = if (localSelected) FontWeight.SemiBold else FontWeight.Normal,
                        )
                        Text(
                            text = "Play audio locally",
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

@Composable
private fun BeamControllerOverlay(
    player: Player,
    viewModel: PlayerViewModel,
    uiState: PlayerViewModel.UiState,
    isPlaying: Boolean,
    currentPosition: Long,
    duration: Long,
    availableSources: List<SpatialFinSource>,
    sourcesLoading: Boolean,
    syncPlayState: PlayerViewModel.SyncPlayUiState,
    localSyncUiState: dev.spatialfin.localsync.service.LocalSyncUiState,
    voiceState: BeamVoiceState,
    splitAvVideoRole: Boolean,
    theaterSnapshot: TheaterSessionSnapshot?,
    hasExternalDisplay: Boolean,
    isProjectingExternal: Boolean,
    onEnterTouchpadBlackout: () -> Unit,
    onEnterPocketLock: () -> Unit,
    onResetAutoHide: () -> Unit,
    onEndSplitAvFromMaster: () -> Unit,
    onTriggerAutoSync: (() -> Unit)? = null,
    onBackClick: () -> Unit,
    onOpenDialog: (BeamPlayerDialog) -> Unit,
    onSelectQuality: (Long) -> Unit,
    onSelectSource: (Int) -> Unit,
    onVoiceClick: () -> Unit,
    onPlayNext: (PlayerItem) -> Unit,
) {
    val subtitleOffsetMs by viewModel.subtitleOffsetMs.collectAsStateWithLifecycle()
    val audioOffsetMs by viewModel.audioOffsetMs.collectAsStateWithLifecycle()
    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.42f)),
    ) {
        val topBarCompact = LocalBeamWidth.current.isCompact
        val topBarScroll = rememberScrollState()
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing.only(
                            WindowInsetsSides.Top + WindowInsetsSides.Horizontal
                        )
                    )
                    .padding(16.dp)
                    .let { if (topBarCompact) it.horizontalScroll(topBarScroll) else it },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBackClick) {
                Icon(painterResource(CoreR.drawable.ic_arrow_left), "Back", tint = Color.White)
            }
            Column(
                modifier = if (topBarCompact) {
                    Modifier.widthIn(max = 160.dp).padding(start = 8.dp)
                } else {
                    Modifier.weight(1f).padding(start = 8.dp)
                },
            ) {
                val pauseLogoUri = uiState.currentItemLogoUri?.takeIf { !isPlaying }
                if (pauseLogoUri != null) {
                    coil3.compose.AsyncImage(
                        model = pauseLogoUri,
                        contentDescription = uiState.currentItemTitle,
                        modifier = Modifier.heightIn(max = 48.dp).widthIn(max = 240.dp),
                        contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                        alignment = Alignment.CenterStart,
                    )
                } else {
                    Text(
                        text = uiState.currentItemTitle,
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                buildBeamPlayerSubtitle(uiState)?.let { subtitle ->
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White.copy(alpha = 0.8f),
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
            if (hasExternalDisplay) {
                TextButton(onClick = {
                    onResetAutoHide()
                    onOpenDialog(BeamPlayerDialog.GlassesControl)
                }) {
                    Text(
                        if (isProjectingExternal) "Glasses" else "Video: Phone",
                        color = Color(0xFF81C784),
                    )
                }
            }
            if (isProjectingExternal) {
                TextButton(onClick = onEnterTouchpadBlackout) {
                    Text("Touchpad", color = Color.White)
                }
                TextButton(onClick = onEnterPocketLock) {
                    Text("Lock", color = Color.White)
                }
            }
            val isLocalSyncGuest = localSyncUiState.isGuest
            val isLocalSyncActive = localSyncUiState.active
            if (!isLocalSyncGuest) {
                IconButton(onClick = { onOpenDialog(BeamPlayerDialog.Cast) }) {
                    Icon(painterResource(CoreR.drawable.ic_cast), "Cast to FCast receiver", tint = Color.White)
                }
            }
            IconButton(onClick = { onOpenDialog(BeamPlayerDialog.Audio) }) {
                Icon(painterResource(CoreR.drawable.ic_speaker), "Audio", tint = Color.White)
            }
            IconButton(onClick = { onOpenDialog(BeamPlayerDialog.Subtitle) }) {
                Icon(painterResource(CoreR.drawable.ic_closed_caption), "Subtitles", tint = Color.White)
            }
            IconButton(onClick = { onOpenDialog(BeamPlayerDialog.Sync) }) {
                Icon(
                    painterResource(CoreR.drawable.ic_arrow_down_up),
                    "A/V & Subtitle Sync",
                    tint = if (subtitleOffsetMs != 0L || audioOffsetMs != 0L) Color(0xFF4FC3F7) else Color.White,
                )
            }
            if (uiState.currentChapters.isNotEmpty()) {
                TextButton(onClick = { onOpenDialog(BeamPlayerDialog.Chapters) }) {
                    Text("Chapters", color = Color.White, maxLines = 1, softWrap = false)
                }
            }
            if (!isLocalSyncGuest && (sourcesLoading || availableSources.size > 1)) {
                TextButton(onClick = { onOpenDialog(BeamPlayerDialog.Source) }) {
                    Text("Source", color = Color.White, maxLines = 1, softWrap = false)
                }
            }
            if (!uiState.currentItemId.isNullOrBlank() && !uiState.currentItemKind.isNullOrBlank()) {
                IconButton(onClick = onVoiceClick) {
                    Icon(
                        painterResource(CoreR.drawable.ic_microphone),
                        "Voice",
                        tint = if (voiceState == BeamVoiceState.LISTENING) Color(0xFF4FC3F7) else Color.White,
                    )
                }
            }
            if (!splitAvVideoRole) {
                val watchTogetherActive = isLocalSyncActive || syncPlayState.activeGroup != null
                IconButton(onClick = { onOpenDialog(BeamPlayerDialog.SyncPlay) }) {
                    Box(contentAlignment = Alignment.Center) {
                        if (watchTogetherActive) {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .background(
                                        color = Color(0xFF4FC3F7).copy(alpha = 0.22f),
                                        shape = androidx.compose.foundation.shape.CircleShape,
                                    ),
                            )
                        }
                        Icon(
                            painter = painterResource(CoreR.drawable.ic_watch_together),
                            contentDescription = if (watchTogetherActive) "Watch Together active" else "Watch Together",
                            tint = if (watchTogetherActive) Color(0xFF4FC3F7) else Color.White,
                        )
                        if (watchTogetherActive) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .size(8.dp)
                                    .background(
                                        color = Color(0xFF4FC3F7),
                                        shape = androidx.compose.foundation.shape.CircleShape,
                                    ),
                            )
                        }
                    }
                }
            }
            if (!isLocalSyncGuest) {
                TextButton(onClick = { onOpenDialog(BeamPlayerDialog.Quality) }) {
                    Text("Quality", color = Color.White, maxLines = 1, softWrap = false)
                }
            }
        }

        val theaterBanner = theaterSnapshot?.banner
        val isBannerInRecovery = theaterSnapshot?.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.RECOVERING ||
            theaterSnapshot?.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.RECOVERY_PROMPT
        val hasRoomBar = theaterSnapshot != null && (theaterSnapshot.active || theaterSnapshot.availableRooms.isNotEmpty())
        if (theaterBanner != null && !theaterSnapshot.active && !isBannerInRecovery && !hasRoomBar) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = Color(0xFFB71C1C).copy(alpha = 0.88f),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing.only(
                            WindowInsetsSides.Top + WindowInsetsSides.Horizontal,
                        ),
                    )
                    .padding(top = 72.dp, start = 16.dp, end = 16.dp),
            ) {
                Text(
                    text = theaterBanner.message,
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                )
            }
        }

        if (hasRoomBar && !isBannerInRecovery) {
            val activeRoomName = if (theaterSnapshot.active) {
                theaterSnapshot.availableRooms.firstOrNull { it.isCurrent }?.roomName
                    ?: theaterSnapshot.serverName?.takeIf { it.isNotBlank() }
                    ?: "Theater"
            } else {
                "This Device"
            }
            val atmosBadge = if (theaterSnapshot.active) {
                TheaterHudHelpers.formatAtmosBadge(theaterSnapshot.telemetry)
            } else {
                null
            }
            val decodeLabel = theaterSnapshot.telemetry.activeDecodeChain
                ?: theaterSnapshot.serverName
                ?: "Theater Audio"
            val nextUpmix = TheaterHudHelpers.nextUpmixMode(theaterSnapshot.upmixMode)
            val upmixLabel = TheaterHudHelpers.upmixModeLabel(theaterSnapshot.upmixMode)
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = Color.Black.copy(alpha = 0.78f),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing.only(
                            WindowInsetsSides.Top + WindowInsetsSides.Horizontal,
                        ),
                    )
                    .padding(top = 72.dp, start = 16.dp, end = 16.dp),
            ) {
                Row(
                    modifier = Modifier
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (theaterSnapshot.availableRooms.isNotEmpty()) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (theaterSnapshot.active) {
                                Color(0xFF4FC3F7).copy(alpha = 0.2f)
                            } else {
                                Color.White.copy(alpha = 0.14f)
                            },
                        ) {
                            TextButton(onClick = { onOpenDialog(BeamPlayerDialog.TheaterRoom) }) {
                                Text(
                                    text = "Room: $activeRoomName \u25BE",
                                    color = if (theaterSnapshot.active) Color(0xFF4FC3F7) else Color.White,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }
                    if (theaterSnapshot.active) {
                        if (atmosBadge != null) {
                            val isFallback = theaterSnapshot.telemetry.fallbackActive
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (isFallback) {
                                    Color(0xFFFFB74D).copy(alpha = 0.22f)
                                } else {
                                    Color(0xFF4FC3F7).copy(alpha = 0.22f)
                                },
                            ) {
                                Text(
                                    text = atmosBadge,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (isFallback) Color(0xFFFFB74D) else Color(0xFF4FC3F7),
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                )
                            }
                        } else {
                            Text(
                                text = decodeLabel,
                                style = MaterialTheme.typography.labelMedium,
                                color = Color(0xFF4FC3F7),
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        TextButton(
                            onClick = {
                                SplitAvTheaterBridge.emitClientEvent(
                                    TheaterClientEvent.SetEqBypass(!theaterSnapshot.eqBypass),
                                )
                            },
                        ) {
                            Text(
                                text = if (theaterSnapshot.eqBypass) "EQ: Bypass" else "EQ: On",
                                color = if (theaterSnapshot.eqBypass) Color(0xFFFFB74D) else Color.White,
                            )
                        }
                        TextButton(
                            onClick = {
                                SplitAvTheaterBridge.emitClientEvent(
                                    TheaterClientEvent.SetUpmixMode(nextUpmix),
                                )
                            },
                        ) {
                            Text(upmixLabel, color = Color.White)
                        }
                        if (theaterSnapshot.liveAutoSyncSupported && onTriggerAutoSync != null) {
                            val syncBusy = theaterSnapshot.autoSync.state.isInProgress
                            TextButton(
                                enabled = !syncBusy,
                                onClick = { onTriggerAutoSync() },
                            ) {
                                Text(
                                    text = if (syncBusy) "Syncing…" else "Auto-Sync",
                                    color = if (syncBusy) Color.White.copy(alpha = 0.5f) else Color(0xFF4FC3F7),
                                )
                            }
                        }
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
                                        style = MaterialTheme.typography.labelMedium,
                                        color = Color.White.copy(alpha = 0.85f),
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    )
                                }
                            }
                            "cec" -> {
                                TextButton(
                                    onClick = {
                                        SplitAvTheaterBridge.emitClientEvent(
                                            TheaterClientEvent.CecVolumeStep("volume_down"),
                                        )
                                    },
                                ) { Text("Vol \u2212", color = Color.White) }
                                TextButton(
                                    onClick = {
                                        SplitAvTheaterBridge.emitClientEvent(
                                            TheaterClientEvent.CecVolumeStep("volume_up"),
                                        )
                                    },
                                ) { Text("Vol +", color = Color.White) }
                                TextButton(
                                    onClick = {
                                        SplitAvTheaterBridge.emitClientEvent(
                                            TheaterClientEvent.CecVolumeStep("mute_toggle"),
                                        )
                                    },
                                ) { Text("Mute", color = Color.White) }
                            }
                            else -> {
                                TextButton(
                                    onClick = {
                                        SplitAvTheaterBridge.emitClientEvent(
                                            TheaterClientEvent.SetMuted(!theaterSnapshot.muted),
                                        )
                                    },
                                ) {
                                    Text(
                                        text = TheaterHudHelpers.formatVolumeControlLabel(
                                            volumeControl = theaterSnapshot.telemetry.volumeControl,
                                            masterVolume = theaterSnapshot.masterVolume,
                                            muted = theaterSnapshot.muted,
                                        ),
                                        color = Color.White,
                                    )
                                }
                            }
                        }
                        TextButton(onClick = onEndSplitAvFromMaster) {
                            val isTablet = androidx.compose.ui.platform.LocalConfiguration.current.smallestScreenWidthDp >= 600
                            Text(
                                text = if (isTablet) "Play on Tablet" else "Play on Phone",
                                color = Color(0xFF81C784),
                            )
                        }
                    } else if (
                        theaterSnapshot.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.FOLDED_BACK_LOCAL &&
                        theaterSnapshot.canRetryRoom
                    ) {
                        val retryRoom = theaterSnapshot.availableRooms.firstOrNull { it.isCurrent }?.roomName
                            ?: theaterSnapshot.serverName
                            ?: "Room"
                        TextButton(
                            onClick = {
                                SplitAvTheaterBridge.emitClientEvent(TheaterClientEvent.ReconnectRequested)
                            },
                        ) {
                            Text(
                                text = TheaterHudHelpers.retryButtonLabel(theaterSnapshot.phase, retryRoom),
                                color = Color(0xFF4FC3F7),
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }
        }

        Row(
            modifier = Modifier.align(Alignment.Center),
            horizontalArrangement = Arrangement.spacedBy(20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (uiState.currentChapters.isNotEmpty()) {
                TextButton(onClick = { viewModel.seekToPreviousChapter() }) {
                    Text("Prev Chapter", color = Color.White)
                }
            }
            IconButton(
                onClick = {
                    if (localSyncUiState.active) {
                        val backInc = viewModel.appPreferences.getValue(viewModel.appPreferences.playerSeekBackInc)
                        viewModel.localSyncCoordinator?.onUserSeek((player.currentPosition - backInc).coerceAtLeast(0L))
                    } else {
                        player.seekBack()
                    }
                },
                modifier = Modifier.size(48.dp),
            ) {
                Icon(painterResource(CoreR.drawable.ic_rewind), null, tint = Color.White, modifier = Modifier.size(30.dp))
            }
            IconButton(
                onClick = {
                    if (theaterSnapshot?.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.RECOVERING) {
                        return@IconButton
                    }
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
                modifier = Modifier.size(64.dp),
            ) {
                Icon(
                    painterResource(if (isPlaying) CoreR.drawable.ic_pause else CoreR.drawable.ic_play),
                    null,
                    tint = Color.White,
                    modifier = Modifier.size(44.dp),
                )
            }
            IconButton(
                onClick = {
                    if (localSyncUiState.active) {
                        val fwdInc = viewModel.appPreferences.getValue(viewModel.appPreferences.playerSeekForwardInc)
                        val maxDur = duration.takeIf { it > 0L } ?: Long.MAX_VALUE
                        viewModel.localSyncCoordinator?.onUserSeek((player.currentPosition + fwdInc).coerceAtMost(maxDur))
                    } else {
                        player.seekForward()
                    }
                },
                modifier = Modifier.size(48.dp),
            ) {
                Icon(painterResource(CoreR.drawable.ic_fast_forward), null, tint = Color.White, modifier = Modifier.size(30.dp))
            }
            if (uiState.currentChapters.isNotEmpty()) {
                TextButton(onClick = { viewModel.seekToNextChapter() }) {
                    Text("Next Chapter", color = Color.White)
                }
            }
        }

        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing.only(
                            WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal
                        )
                    )
                    .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            uiState.currentSegment?.let { segment ->
                Button(
                    onClick = { viewModel.skipSegment(segment) },
                    modifier = Modifier.align(Alignment.End),
                ) {
                    Text(stringResource(uiState.currentSkipButtonStringRes))
                }
            }
            uiState.nextEpisode?.let { nextEpisode ->
                Button(
                    onClick = { onPlayNext(nextEpisode) },
                    modifier = Modifier.align(Alignment.End),
                ) {
                    val nextLabel =
                        buildNextEpisodeLabel(nextEpisode)?.let { "$it - ${nextEpisode.name}" }
                            ?: nextEpisode.name
                    Text("Play Next: $nextLabel")
                }
            }
            ProgressSection(
                uiState = uiState,
                player = player,
                currentPosition = currentPosition,
                duration = duration,
                resetAutoHide = onResetAutoHide,
                onSeekTo = if (localSyncUiState.active) {
                    { targetMs -> viewModel.localSyncCoordinator?.onUserSeek(targetMs) }
                } else {
                    null
                },
            )
            if (!localSyncUiState.isGuest && !uiState.currentItemId.isNullOrBlank() && !uiState.currentItemKind.isNullOrBlank()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (availableSources.size > 1) {
                            TextButton(onClick = { onOpenDialog(BeamPlayerDialog.Source) }) {
                                Text("Switch Source", color = Color.White)
                            }
                        }
                        TextButton(onClick = { onSelectQuality(0L) }) {
                            Text("Auto Quality", color = Color.White)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BeamVoiceSearchDialog(
    query: String,
    results: List<SpatialFinItem>,
    error: String?,
    onDismiss: () -> Unit,
    onSelect: (SpatialFinItem) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
        title = { Text(if (query.isBlank()) "Voice Search" else "Voice Search: $query") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (results.isEmpty()) {
                    Text("No playable results.")
                } else {
                    results.take(5).forEach { item ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(item.name, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            TextButton(onClick = { onSelect(item) }) {
                                Text("Play")
                            }
                        }
                    }
                }
            }
        },
    )
}

private fun buildVoiceSnapshot(
    uiState: PlayerViewModel.UiState,
    player: Player,
    controlsVisible: Boolean,
    syncPlayState: PlayerViewModel.SyncPlayUiState,
    mediaStreams: List<dev.jdtech.jellyfin.models.SpatialFinMediaStream> = emptyList(),
): PlayerStateSnapshot {
    val audioGroups = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
    val subtitleGroups = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
    val audioNames = audioGroups.getTrackNames(mediaStreams).toList()
    val subtitleNames = subtitleGroups.getTrackNames(mediaStreams).toList()
    return PlayerStateSnapshot(
        isPlaying = player.isPlaying,
        positionSeconds = player.currentPosition / 1000L,
        durationSeconds = player.duration.coerceAtLeast(0L) / 1000L,
        controlsVisible = controlsVisible,
        currentItemTitle = uiState.currentItemTitle,
        currentOverview = uiState.currentOverview,
        currentSeriesName = uiState.currentSeriesName,
        currentSeasonNumber = uiState.currentSeasonNumber,
        currentEpisodeNumber = uiState.currentEpisodeNumber,
        currentChapterName = currentChapterLabel(uiState.currentChapters, player.currentPosition),
        nextEpisodeTitle = uiState.nextEpisode?.name,
        currentGenres = uiState.currentGenres.toImmutableList(),
        castNames = uiState.currentPeople.filter { it.type.equals("Actor", ignoreCase = true) }.map { it.name }.toImmutableList(),
        directors = uiState.currentPeople.filter { it.type.equals("Director", ignoreCase = true) }.map { it.name }.toImmutableList(),
        writers = uiState.currentPeople.filter { it.type.equals("Writer", ignoreCase = true) }.map { it.name }.toImmutableList(),
        productionYear = uiState.currentProductionYear,
        officialRating = uiState.currentOfficialRating,
        audioTrackNames = audioNames.toImmutableList(),
        subtitleTrackNames = subtitleNames.toImmutableList(),
        chapterNames = uiState.currentChapters.mapNotNull { it.name }.toImmutableList(),
        currentAudioTrack = audioGroups.getOrNull(audioGroups.indexOfFirst { it.isSelected }.coerceAtLeast(0))?.let {
            audioNames.getOrNull(audioGroups.indexOf(it))
        },
        currentSubtitleTrack = subtitleGroups.getOrNull(subtitleGroups.indexOfFirst { it.isSelected }.coerceAtLeast(0))?.let {
            subtitleNames.getOrNull(subtitleGroups.indexOf(it))
        },
        syncPlayActive = syncPlayState.activeGroup != null,
        syncPlayGroupName = syncPlayState.activeGroup?.name,
        syncPlayParticipantNames = syncPlayState.activeGroup?.participants.orEmpty().toImmutableList(),
        currentRatings = uiState.currentRatings.map { it.value }.toImmutableList(),
    )
}

private class BeamSpeechSynthesizer(context: Context) : TextToSpeech.OnInitListener {
    private var textToSpeech: TextToSpeech? = TextToSpeech(context, this)
    private var ready = false

    override fun onInit(status: Int) {
        ready = status == TextToSpeech.SUCCESS
        if (ready) {
            textToSpeech?.language = Locale.getDefault()
        }
    }

    fun speak(text: String?) {
        if (!ready || text.isNullOrBlank()) return
        textToSpeech?.speak(text.take(320), TextToSpeech.QUEUE_FLUSH, null, "beam-voice-feedback")
    }

    fun stop() {
        textToSpeech?.stop()
    }

    fun destroy() {
        textToSpeech?.stop()
        textToSpeech?.shutdown()
        textToSpeech = null
        ready = false
    }
}

@Composable
private fun BeamSyncPlayDialog(
    state: PlayerViewModel.SyncPlayUiState,
    onRefresh: () -> Unit,
    onCreateGroup: () -> Unit,
    onJoinGroup: (UUID) -> Unit,
    onLeaveGroup: () -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier =
                Modifier
                    .widthIn(max = 520.dp)
                    .fillMaxWidth(0.95f)
                    .heightIn(max = 680.dp),
            shape = RoundedCornerShape(24.dp),
            color = Color(0xFF1C1C1C),
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text("SyncPlay", style = MaterialTheme.typography.titleLarge, color = Color.White, fontWeight = FontWeight.Bold)
                state.activeGroup?.let { group ->
                    BeamSyncPlayGroupCard(
                        group = group,
                        isActive = true,
                        onJoin = {},
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(onClick = onLeaveGroup, enabled = !state.isLoading) {
                            Text("Leave Group")
                        }
                        TextButton(onClick = onRefresh, enabled = !state.isLoading) {
                            Text("Refresh")
                        }
                    }
                } ?: Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = onCreateGroup, enabled = !state.isLoading) {
                        Text("Create Group")
                    }
                    TextButton(onClick = onRefresh, enabled = !state.isLoading) {
                        Text("Refresh")
                    }
                }
                state.statusMessage?.let { message ->
                    Text(
                        text = message,
                        color = MaterialTheme.colorScheme.secondary,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (state.isLoading) {
                    Text("Loading SyncPlay groups...", color = Color.White.copy(alpha = 0.8f))
                }
                Column(
                    modifier =
                        Modifier
                            .weight(1f, fill = false)
                            .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    state.availableGroups.forEach { group ->
                        BeamSyncPlayGroupCard(
                            group = group,
                            isActive = state.activeGroup?.id == group.id,
                            onJoin = { onJoinGroup(group.id) },
                        )
                    }
                    if (state.availableGroups.isEmpty() && !state.isLoading) {
                        Text(
                            "No active SyncPlay groups on this server.",
                            color = Color.White.copy(alpha = 0.7f),
                        )
                    }
                }
                TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) {
                    Text("Close")
                }
            }
        }
    }
}

@Composable
private fun BeamSyncPlayGroupCard(
    group: SyncPlayGroup,
    isActive: Boolean,
    onJoin: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color =
            if (isActive) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.22f)
            else Color.White.copy(alpha = 0.06f),
        onClick = { if (!isActive) onJoin() },
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(group.name, color = Color.White, fontWeight = FontWeight.SemiBold)
            Text(
                text = "${group.participants.size} participant(s) • ${group.state}",
                color = Color.White.copy(alpha = 0.8f),
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                text = "Participants: ${group.participants.joinToString().ifBlank { "Just you" }}",
                color = Color.White.copy(alpha = 0.7f),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun BeamTrackSelectionDialog(
    title: String,
    player: Player,
    trackType: @C.TrackType Int,
    onTrackSelected: (Int) -> Unit,
    onDismiss: () -> Unit,
    onSearchSubtitles: (() -> Unit)? = null,
    onStreamSelected: ((Int) -> Unit)? = null,
    mediaStreams: List<dev.jdtech.jellyfin.models.SpatialFinMediaStream> = emptyList(),
    activeAudioStreamIndex: Int? = null,
    forceServerSideAudio: Boolean = false,
) {
    var trackGroups by remember(player, trackType) {
        mutableStateOf(player.currentTracks.groups.filter { it.type == trackType })
    }
    DisposableEffect(player, trackType) {
        val listener = object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) {
                trackGroups = tracks.groups.filter { it.type == trackType }
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }

    // Non-empty only while the server is delivering a single audio track out of
    // several — then the player has nothing to switch between and the choice
    // has to go back to Jellyfin. See serverSideAudioTracks.
    val serverAudioTracks = remember(trackGroups, mediaStreams, activeAudioStreamIndex, trackType, forceServerSideAudio) {
        if (trackType != C.TRACK_TYPE_AUDIO) {
            emptyList()
        } else {
            serverSideAudioTracks(
                audioTrackGroups = trackGroups,
                mediaStreams = mediaStreams,
                activeStreamIndex = activeAudioStreamIndex,
                forceServerSide = forceServerSideAudio,
            )
        }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier =
                Modifier
                    .widthIn(max = 420.dp)
                    .fillMaxWidth(0.95f)
                    .heightIn(max = 480.dp),
            shape = RoundedCornerShape(24.dp),
            color = Color(0xFF1C1C1C),
        ) {
            Column(modifier = Modifier.padding(24.dp)) {
                Text(title, style = MaterialTheme.typography.titleLarge, color = Color.White, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(16.dp))
                Column(
                    modifier =
                        Modifier
                            .weight(1f, fill = false)
                            .verticalScroll(rememberScrollState()),
                ) {
                    if (serverAudioTracks.isNotEmpty()) {
                        serverAudioTracks.forEach { track ->
                            Row(
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .clickable { onStreamSelected?.invoke(track.streamIndex) }
                                        .padding(vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(
                                    selected = track.isSelected,
                                    onClick = { onStreamSelected?.invoke(track.streamIndex) },
                                )
                                Spacer(Modifier.width(12.dp))
                                Text(
                                    track.label,
                                    color = Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    } else {
                        val trackNames = trackGroups.getTrackNames(mediaStreams)
                        val selectedIndex = trackGroups.indexOfFirst { it.isSelected }

                        if (trackType == C.TRACK_TYPE_TEXT) {
                            Row(
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            onTrackSelected(-1)
                                        }.padding(vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(selected = selectedIndex == -1, onClick = { onTrackSelected(-1) })
                                Spacer(Modifier.width(12.dp))
                                Text(stringResource(LocalR.string.none), color = Color.White)
                            }
                        }
                        trackNames.forEachIndexed { index, name ->
                            Row(
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .clickable { onTrackSelected(index) }
                                        .padding(vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(selected = index == selectedIndex, onClick = { onTrackSelected(index) })
                                Spacer(Modifier.width(12.dp))
                                Text(name, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    if (trackType == C.TRACK_TYPE_TEXT && onSearchSubtitles != null) {
                        TextButton(onClick = {
                            onDismiss()
                            onSearchSubtitles()
                        }) {
                            Text("SEARCH SUBTITLES")
                        }
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                    TextButton(onClick = onDismiss) {
                        Text("Close")
                    }
                }
            }
        }
    }
}

@Composable
private fun BeamChapterDialog(
    chapters: List<PlayerChapter>,
    onSelectChapter: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier =
                Modifier
                    .widthIn(max = 420.dp)
                    .fillMaxWidth(0.95f)
                    .heightIn(max = 480.dp),
            shape = RoundedCornerShape(24.dp),
            color = Color(0xFF1C1C1C),
        ) {
            Column(modifier = Modifier.padding(24.dp)) {
                Text("Chapters", style = MaterialTheme.typography.titleLarge, color = Color.White, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(16.dp))
                Column(
                    modifier =
                        Modifier
                            .weight(1f, fill = false)
                            .verticalScroll(rememberScrollState()),
                ) {
                    chapters.forEachIndexed { index, chapter ->
                        Row(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .clickable { onSelectChapter(index) }
                                    .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = chapter.name?.ifBlank { "Chapter ${index + 1}" } ?: "Chapter ${index + 1}",
                                color = Color.White,
                                style = MaterialTheme.typography.bodyLarge,
                            )
                            Spacer(Modifier.weight(1f))
                            Text(formatTime(chapter.startPosition), color = Color.White.copy(alpha = 0.7f))
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) {
                    Text("Close")
                }
            }
        }
    }
}

@Composable
private fun BeamSourceDialog(
    sources: List<SpatialFinSource>,
    selectedSourceId: String?,
    isLoading: Boolean,
    onSelectSource: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier =
                Modifier
                    .widthIn(max = 480.dp)
                    .fillMaxWidth(0.95f)
                    .heightIn(max = 520.dp),
            shape = RoundedCornerShape(24.dp),
            color = Color(0xFF1C1C1C),
        ) {
            Column(modifier = Modifier.padding(24.dp)) {
                Text("Media Source", style = MaterialTheme.typography.titleLarge, color = Color.White, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(16.dp))
                when {
                    isLoading -> {
                        Text("Loading sources...", color = Color.White.copy(alpha = 0.8f))
                    }
                    sources.isEmpty() -> {
                        Text("No alternate sources available.", color = Color.White.copy(alpha = 0.8f))
                    }
                    else -> {
                        Column(
                            modifier =
                                Modifier
                                    .weight(1f, fill = false)
                                    .verticalScroll(rememberScrollState()),
                        ) {
                            sources.forEachIndexed { index, source ->
                                val selected = source.id == selectedSourceId
                                Row(
                                    modifier =
                                        Modifier
                                            .fillMaxWidth()
                                            .clickable { onSelectSource(index) }
                                            .padding(vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    RadioButton(selected = selected, onClick = { onSelectSource(index) })
                                    Spacer(Modifier.width(12.dp))
                                    Column {
                                        Text(
                                            text = source.name.ifBlank { "Source ${index + 1}" },
                                            color = Color.White,
                                            style = MaterialTheme.typography.bodyLarge,
                                        )
                                        buildSourceDescription(source)?.let { description ->
                                            Text(
                                                text = description,
                                                color = Color.White.copy(alpha = 0.7f),
                                                style = MaterialTheme.typography.bodySmall,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) {
                    Text("Close")
                }
            }
        }
    }
}

@Composable
private fun BeamQualityDialog(
    currentMaxBitrate: Long,
    transcodeReason: String? = null,
    statsForNerdsEnabled: Boolean = false,
    onToggleStatsForNerds: (() -> Unit)? = null,
    onSelectQuality: (Long) -> Unit,
    onDismiss: () -> Unit,
) {
    val currentOption = QualityOption.fromBps(currentMaxBitrate)

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier =
                Modifier
                    .widthIn(max = 360.dp)
                    .fillMaxWidth(0.95f)
                    .heightIn(max = 560.dp),
            shape = RoundedCornerShape(24.dp),
            color = Color(0xFF1C1C1C),
        ) {
            Column(modifier = Modifier.padding(24.dp).verticalScroll(rememberScrollState())) {
                Text("Playback Quality", style = MaterialTheme.typography.titleLarge, color = Color.White, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(12.dp))
                if (transcodeReason != null) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f),
                        modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                    ) {
                        Row(modifier = Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                painter = painterResource(CoreR.drawable.ic_info),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = transcodeReason,
                                style = MaterialTheme.typography.bodySmall,
                                color = Color.White.copy(alpha = 0.9f),
                            )
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))
                QualityOption.entries.forEach { option ->
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .clickable { onSelectQuality(option.bps) }
                                .padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = currentOption == option,
                            onClick = { onSelectQuality(option.bps) },
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(stringResource(option.labelRes), color = Color.White, style = MaterialTheme.typography.bodyLarge)
                    }
                }
                if (onToggleStatsForNerds != null) {
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                onToggleStatsForNerds()
                                onDismiss()
                            }
                            .padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            painter = painterResource(CoreR.drawable.ic_info),
                            contentDescription = null,
                            tint = if (statsForNerdsEnabled) Color(0xFF4FC3F7) else Color.White,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(
                            text = if (statsForNerdsEnabled) "Stats for Nerds: On" else "Stats for Nerds: Off",
                            color = if (statsForNerdsEnabled) Color(0xFF4FC3F7) else Color.White,
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) {
                    Text("Close")
                }
            }
        }
    }
}

private fun buildBeamPlayerSubtitle(uiState: PlayerViewModel.UiState): String? {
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

private suspend fun playStandaloneNextItem(
    viewModel: PlayerViewModel,
    nextEpisode: PlayerItem,
) {
    viewModel.initializePlayer(
        itemId = nextEpisode.itemId,
        itemKind = "Episode",
        startFromBeginning = false,
    )
}

private fun buildNextEpisodeLabel(item: PlayerItem): String? {
    val season = item.parentIndexNumber ?: return null
    val episode = item.indexNumber ?: return null
    return "S${season}E${episode}"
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
    return if (hours > 0) String.format("%d:%02d:%02d", hours, minutes, seconds) else String.format("%d:%02d", minutes, seconds)
}

@Composable
private fun BeamSubtitleSearchDialogContent(
    viewModel: dev.jdtech.jellyfin.player.local.presentation.PlayerViewModel,
    onDismiss: () -> Unit,
) {
    val searchState by viewModel.subtitleSearchState.collectAsStateWithLifecycle()
    var language by remember { mutableStateOf(java.util.Locale.getDefault().language) }

    Surface(
        modifier = Modifier
            .widthIn(max = 420.dp)
            .fillMaxWidth(0.95f)
            .heightIn(max = 480.dp),
        shape = RoundedCornerShape(24.dp),
        color = Color(0xFF1C1C1C),
    ) {
        Column(modifier = Modifier.padding(24.dp)) {
            Text("Search Subtitles", style = MaterialTheme.typography.titleLarge, color = Color.White, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(16.dp))
            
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
            
            Spacer(Modifier.height(16.dp))
            
            Button(
                onClick = { viewModel.searchForSubtitles(language) },
                modifier = Modifier.align(Alignment.End)
            ) {
                Text("Search")
            }
            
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
                                items(state.options) { option: RemoteSubtitleInfo ->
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
            
            Spacer(Modifier.height(16.dp))
            TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) {
                Text("Close")
            }
        }
    }
}
