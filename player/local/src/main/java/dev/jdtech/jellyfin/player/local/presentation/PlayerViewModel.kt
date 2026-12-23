package dev.jdtech.jellyfin.player.local.presentation

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Display
import android.widget.Toast
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.annotation.StringRes
import androidx.lifecycle.viewModelScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.util.EventLogger
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.jdtech.jellyfin.api.AniSkipApi
import dev.jdtech.jellyfin.database.ServerDatabaseDao
import dev.jdtech.jellyfin.models.Rating
import dev.jdtech.jellyfin.models.SpatialFinMediaStream
import dev.jdtech.jellyfin.models.SpatialFinSegment
import dev.jdtech.jellyfin.models.SpatialFinSegmentType
import dev.jdtech.jellyfin.models.SyncPlayGroup
import dev.jdtech.jellyfin.player.core.ProjectionModeDetector
import dev.jdtech.jellyfin.player.core.VideoUriHelper
import dev.jdtech.jellyfin.player.core.domain.models.ChapterSegmentDetector
import dev.jdtech.jellyfin.player.core.domain.models.PlayerChapter
import dev.jdtech.jellyfin.player.core.domain.models.PlayerContentSource
import dev.jdtech.jellyfin.player.core.domain.models.PlayerItem
import dev.jdtech.jellyfin.player.core.domain.models.PlayerPerson
import dev.jdtech.jellyfin.player.core.domain.models.Trickplay
import dev.jdtech.jellyfin.player.core.extractor.mkv.SideloadedSubtitleMediaSourceFactory
import dev.jdtech.jellyfin.player.core.sync.AudioSubtitleSyncController
import dev.jdtech.jellyfin.player.local.R
import dev.jdtech.jellyfin.player.local.domain.PlaylistManager
import dev.jdtech.jellyfin.player.local.subtitles.SubtitleCacheManager
import dev.jdtech.jellyfin.repository.AudioPassthroughDetector
import dev.jdtech.jellyfin.repository.JellyfinRepository
import dev.jdtech.jellyfin.repository.LocalMediaRepository
import dev.jdtech.jellyfin.repository.NetworkMediaRepository
import dev.jdtech.jellyfin.session.ActiveSessionObserver
import dev.jdtech.jellyfin.session.ActiveSessionSnapshot
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.settings.domain.Constants
import dev.jdtech.jellyfin.settings.domain.XrProcessPreferenceBridge
import dev.jdtech.jellyfin.settings.presentation.enums.QualityOption
import dev.jdtech.jellyfin.usb.UsbDetachedIOException
import dev.jdtech.jellyfin.usb.UsbObjectReader
import dev.jdtech.jellyfin.usb.UsbVolumeLockedIOException
import dev.jdtech.jellyfin.usb.UsbVolumeUri
import dev.spatialfin.unified.applock.AppLockManager
import dev.spatialfin.unified.applock.AppLockObserver
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlin.math.ceil
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.MediaStreamType
import timber.log.Timber
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import dev.jdtech.jellyfin.network.SafeUrlBlockedException
import dev.jdtech.jellyfin.network.SafeUrlPolicy
import dev.jdtech.jellyfin.network.UrlTargetPolicy
import dev.jdtech.jellyfin.network.withSsrfGuard
import dev.jdtech.jellyfin.player.core.external.PluginHttpDataSourceFactory
import dev.jdtech.jellyfin.player.local.domain.PluginPlaybackCoordinator
import dev.jdtech.jellyfin.plugins.contract.PluginErrorCode
import dev.jdtech.jellyfin.plugins.contract.PluginPlaybackSessionGateway
import dev.jdtech.jellyfin.plugins.contract.PluginRuntimeException
import dev.jdtech.jellyfin.plugins.contract.PreparedPluginSession
import dev.jdtech.jellyfin.plugins.contract.UniversalMediaItem
import java.io.ByteArrayInputStream
import okhttp3.OkHttpClient

private const val ASSISTANT_SUBTITLE_HISTORY_WINDOW_MS = 20 * 60 * 1_000L
private const val ASSISTANT_SUBTITLE_HISTORY_MAX_LINES = 400

@HiltViewModel
class PlayerViewModel @Inject constructor(
    private val application: Application,
    private val playlistManager: PlaylistManager,
    val repository: JellyfinRepository,
    private val localMediaRepository: LocalMediaRepository,
    private val networkMediaRepository: NetworkMediaRepository,
    val appPreferences: AppPreferences,
    private val savedStateHandle: SavedStateHandle,
    private val okHttpClient: OkHttpClient,
    private val activeSessionObserver: ActiveSessionObserver,
    private val appLockObserver: AppLockObserver,
    val xrProcessPreferenceBridge: XrProcessPreferenceBridge,
    private val database: ServerDatabaseDao?,
    private val usbObjectReader: UsbObjectReader?,
    private val pluginPlaybackSessionGateway: PluginPlaybackSessionGateway,
) : ViewModel(), Player.Listener {

    constructor(
        application: Application,
        playlistManager: PlaylistManager,
        repository: JellyfinRepository,
        localMediaRepository: LocalMediaRepository,
        networkMediaRepository: NetworkMediaRepository,
        appPreferences: AppPreferences,
        savedStateHandle: SavedStateHandle,
        activeSessionObserver: ActiveSessionObserver = ActiveSessionObserver.NoOp,
        appLockObserver: AppLockObserver = AppLockObserver.NoOp,
        xrProcessPreferenceBridge: XrProcessPreferenceBridge = XrProcessPreferenceBridge.NoOp,
        database: ServerDatabaseDao? = null,
        usbObjectReader: UsbObjectReader? = null,
        pluginPlaybackSessionGateway: PluginPlaybackSessionGateway = NoOpPluginPlaybackSessionGateway,
    ) : this(
        application = application,
        playlistManager = playlistManager,
        repository = repository,
        localMediaRepository = localMediaRepository,
        networkMediaRepository = networkMediaRepository,
        appPreferences = appPreferences,
        savedStateHandle = savedStateHandle,
        okHttpClient = OkHttpClient.Builder().withSsrfGuard(UrlTargetPolicy.PUBLIC_OR_LAN).build(),
        activeSessionObserver = activeSessionObserver,
        appLockObserver = appLockObserver,
        xrProcessPreferenceBridge = xrProcessPreferenceBridge,
        database = database,
        usbObjectReader = usbObjectReader,
        pluginPlaybackSessionGateway = pluginPlaybackSessionGateway,
    )

    data class BoundSessionKey(
        val serverId: String?,
        val userId: UUID?,
        @Volatile var sessionEpoch: Long,
        val isOfflineLocal: Boolean,
        val isStandaloneUniversal: Boolean = false,
    )

    private val isMainProcess: Boolean =
        runCatching { Application.getProcessName() == application.packageName }.getOrDefault(true)

    @Volatile
    internal var boundSessionKey: BoundSessionKey? = null
        private set

    val isOfflineLocalPlayback: Boolean
        get() = boundSessionKey?.isOfflineLocal == true

    private val _forceClosed = MutableStateFlow(false)
    val forceClosed: StateFlow<Boolean> = _forceClosed.asStateFlow()

    var initializeJob: Job? = null
        private set

    private val terminationPrepared = AtomicBoolean(false)
    private val processSessionSubscriptionsStarted = AtomicBoolean(false)

    /** Disk-backed subtitle cache used to provide full-video dialogue context to the AI. */
    val subtitleCacheManager = SubtitleCacheManager(application, okHttpClient)

    private val aniSkipApi = AniSkipApi(okHttpClient)

    private val _playerFlow: MutableStateFlow<Player>
    val playerFlow: kotlinx.coroutines.flow.StateFlow<Player>
    var player: Player
        get() = _playerFlow.value
        private set(value) {
            _playerFlow.value = value
        }

    private val _uiState =
        MutableStateFlow(
            UiState(
                currentItemTitle = "",
                currentItemId = null,
                currentItemKind = null,
                currentMediaSourceId = null,
                currentSegment = null,
                currentSkipButtonStringRes = R.string.player_controls_skip_intro,
                currentTrickplay = null,
                currentChapters = emptyList(),
                currentPeople = emptyList(),
                currentOverview = "",
                currentGenres = emptyList(),
                currentRatings = emptyList(),
                currentSeriesName = null,
                currentSeasonNumber = null,
                currentEpisodeNumber = null,
                currentProductionYear = null,
                nextEpisode = null,
                fileLoaded = false,
                visualSubtitlesEnabled = true,
            )
        )
    val uiState = _uiState.asStateFlow()

    private val _currentPlayerItemFlow = MutableStateFlow<PlayerItem?>(null)
    val currentPlayerItemFlow: StateFlow<PlayerItem?> = _currentPlayerItemFlow.asStateFlow()

    sealed interface SubtitleSearchState {
        data object Idle : SubtitleSearchState
        data object Searching : SubtitleSearchState
        data object Downloading : SubtitleSearchState
        data class Success(val options: List<org.jellyfin.sdk.model.api.RemoteSubtitleInfo>) : SubtitleSearchState
        data class Error(val message: String?, val ex: Exception?) : SubtitleSearchState
    }

    private val _subtitleSearchState = MutableStateFlow<SubtitleSearchState>(SubtitleSearchState.Idle)
    val subtitleSearchState = _subtitleSearchState.asStateFlow()

    data class SyncPlayUiState(
        val isLoading: Boolean = false,
        val activeGroup: SyncPlayGroup? = null,
        val availableGroups: List<SyncPlayGroup> = emptyList(),
        val statusMessage: String? = null,
    )

    private val syncPlay =
        SyncPlayCoordinator(
            application = application,
            repository = repository,
            playlistManager = playlistManager,
            scope = viewModelScope,
            host = object : SyncPlayCoordinator.Host {
                override val player: Player
                    get() = this@PlayerViewModel.player
                override val currentMediaSourceStreams: List<SpatialFinMediaStream>
                    get() = this@PlayerViewModel.currentMediaSourceStreams
                override var playbackPosition: Long
                    get() = this@PlayerViewModel.playbackPosition
                    set(value) {
                        this@PlayerViewModel.playbackPosition = value
                    }

                override fun currentPlayerItem(): PlayerItem? =
                    this@PlayerViewModel.currentPlayerItem()

                override fun currentItemTitle(): String = _uiState.value.currentItemTitle

                override fun updateNextEpisode(nextEpisode: PlayerItem?) {
                    _uiState.update { it.copy(nextEpisode = nextEpisode) }
                }

                override fun replaceItems(items: MutableList<PlayerItem>) {
                    this@PlayerViewModel.items = items
                }

                override fun initializePlayer(
                    itemId: UUID,
                    itemKind: String,
                    startFromBeginning: Boolean,
                    mediaSourceIndex: Int?,
                    autoPlay: Boolean,
                ) {
                    this@PlayerViewModel.initializePlayer(
                        itemId = itemId,
                        itemKind = itemKind,
                        startFromBeginning = startFromBeginning,
                        mediaSourceIndex = mediaSourceIndex,
                        autoPlay = autoPlay,
                    )
                }

                override fun switchToTrack(trackType: Int, index: Int) {
                    this@PlayerViewModel.switchToTrack(trackType, index)
                }

                override fun skipToNextItem() {
                    this@PlayerViewModel.skipToNextItem()
                }

                override fun skipToPreviousItem() {
                    this@PlayerViewModel.skipToPreviousItem(restartIfPastThreshold = true)
                }

                override fun toMediaItem(item: PlayerItem): MediaItem = with(item) { toMediaItem() }
            },
        )
    val syncPlayState = syncPlay.state

    private val trackSelector =
        PlayerTrackSelector(
            application = application,
            appPreferences = appPreferences,
            host = object : PlayerTrackSelector.Host {
                override val player: Player
                    get() = this@PlayerViewModel.player

                override val currentMediaSourceStreams: List<SpatialFinMediaStream>
                    get() = this@PlayerViewModel.currentMediaSourceStreams

                override fun currentPlayerItem(): PlayerItem? =
                    this@PlayerViewModel.currentPlayerItem()

                override fun setVisualSubtitlesEnabled(enabled: Boolean) {
                    _uiState.update { it.copy(visualSubtitlesEnabled = enabled) }
                }
            },
            xrProcessPreferenceBridge = xrProcessPreferenceBridge,
        )

    private val eventsChannel = Channel<PlayerEvents>(Channel.BUFFERED)
    val eventsChannelFlow = eventsChannel.receiveAsFlow()

    private val _currentFrameRate = MutableStateFlow(-1f)
    val currentFrameRate = _currentFrameRate.asStateFlow()

    private val _assistantSubtitleHistory = MutableStateFlow<List<Pair<Long, String>>>(emptyList())
    val assistantSubtitleHistory = _assistantSubtitleHistory.asStateFlow()

    data class UiState(
        val currentItemTitle: String,
        val currentItemId: String? = null,
        val currentItemKind: String? = null,
        val currentItemLogoUri: String? = null,
        val currentMediaSourceId: String? = null,
        val currentSegment: SpatialFinSegment?,        val currentSkipButtonStringRes: Int,
        val currentTrickplay: Trickplay?,
        val currentChapters: List<PlayerChapter>,
        val currentPeople: List<PlayerPerson>,
        val currentOverview: String,
        val currentGenres: List<String> = emptyList(),
        val currentRatings: List<Rating> = emptyList(),
        val currentSeriesName: String? = null,
        val currentSeasonNumber: Int? = null,
        val currentEpisodeNumber: Int? = null,
        val currentProductionYear: Int? = null,
        val currentOfficialRating: String? = null,
        val storySoFarContext: String? = null,
        /** Next episode in the playlist, or null for movies / last episode of a season. */
        val nextEpisode: PlayerItem?,
        val fileLoaded: Boolean,
        val visualSubtitlesEnabled: Boolean = true,
        /**
         * Pre-formatted chip shown in the player overlay describing the active
         * stream — e.g. "Direct Play · 1080p · HEVC". Null while the source is
         * loading or for non-Jellyfin content (local / network file).
         */
        val currentPlaybackInfoLabel: String? = null,
        /**
         * Human-readable explanation if active stream is transcoded (e.g. unsupported codec
         * or bitrate limit), or null if direct-playing or not applicable.
         */
        val currentTranscodeReason: String? = null,
        /**
         * Non-null when playback has failed in a way the user should see (e.g. a
         * format the hardware decoder can't handle — an 8K stream on a 4K-only
         * decoder, an unsupported codec, or a source the server couldn't deliver).
         * Cleared by [dismissPlaybackError]. The XR/Beam/TV players all render this
         * as a blocking error surface instead of leaving a silent black screen.
         */
        val playbackError: PlaybackError? = null,
        /**
         * Jellyfin's authoritative stream list for the source now playing.
         * The container's own headers are not enough: an MKV can ship an
         * untagged audio track whose language only exists in Jellyfin's
         * metadata, and while transcoding the player sees a single audio
         * track even though the source has several. Track dialogs and the
         * voice snapshot read this to label and to switch.
         */
        val currentMediaStreams: List<SpatialFinMediaStream> = emptyList(),
        /**
         * Index into [currentMediaStreams] of the audio stream Jellyfin says
         * it is delivering. While transcoding this is the only way to know
         * which language is playing: the single delivered track carries no
         * dependable language tag of its own.
         */
        val currentAudioStreamIndex: Int? = null,
        val isUniversalPlayback: Boolean = false,
        val isUniversalAudioOnly: Boolean = false,
        val isUniversalDrmProtected: Boolean = false,
        val universalPluginId: String? = null,
        val universalAuthor: String? = null,
        val universalThumbnailUrl: String? = null,
        val unMuxVideoVariants: List<String> = emptyList(),
        val unMuxAudioVariants: List<String> = emptyList(),
        val selectedUnMuxVideoIndex: Int = 0,
        val selectedUnMuxAudioIndex: Int = 0,
        val hasUniversalNext: Boolean = false,
        val hasUniversalPrevious: Boolean = false,
    )

    /**
     * User-facing playback failure. [message] is already resolved to a localized,
     * human-readable string; [detail] carries the raw Media3 error-code name for
     * support/log correlation (shown small, optional).
     * [canTranscodeOffline] indicates whether on-device transcoding is possible for this item.
     */
    data class PlaybackError(
        val message: String,
        val detail: String? = null,
        val canTranscodeOffline: Boolean = false,
    )

    var currentMediaUri: Uri? = null
        private set
    var currentMediaTitle: String? = null
        private set

    val onDeviceTranscoder = dev.jdtech.jellyfin.player.core.transcode.OnDeviceTranscoder(application, viewModelScope)
    val onDeviceTranscodeState = onDeviceTranscoder.state

    val syncController = AudioSubtitleSyncController()
    val subtitleOffsetMs: kotlinx.coroutines.flow.StateFlow<Long> = syncController.subtitleOffsetMs
    val audioOffsetMs: kotlinx.coroutines.flow.StateFlow<Long> = syncController.audioOffsetMs
    val statsCollector = PlaybackStatsCollector()
    private var activeMediaIdForSyncReset: String? = null

    @Volatile
    var localSyncCoordinator: LocalSyncPlayerCoordinator? = null
        private set

    fun attachLocalSyncCoordinator(coordinator: LocalSyncPlayerCoordinator?) {
        localSyncCoordinator = coordinator
    }

    val isLocalSyncActive: Boolean
        get() = localSyncCoordinator?.isActive == true

    val isLocalSyncGuest: Boolean
        get() = localSyncCoordinator?.isGuest == true ||
            currentPlayerItem()?.contentSource == PlayerContentSource.LOCAL_SYNC_GUEST

    fun setSubtitleOffsetMs(offsetMs: Long) = syncController.setSubtitleOffsetMs(offsetMs)

    fun adjustSubtitleOffsetMs(deltaMs: Long) = syncController.adjustSubtitleOffsetMs(deltaMs)

    fun setAudioOffsetMs(offsetMs: Long) = syncController.setAudioOffsetMs(offsetMs)

    fun adjustAudioOffsetMs(deltaMs: Long) = syncController.adjustAudioOffsetMs(deltaMs)

    fun resetSyncOffsets() = syncController.reset()

    private var items: MutableList<PlayerItem> = mutableListOf()

    private val eventTrackSelector = DefaultTrackSelector(application)
    var playWhenReady = false
    private var currentMediaItemIndex = savedStateHandle["mediaItemIndex"] ?: 0
    private var playbackPosition: Long = savedStateHandle["position"] ?: 0
    internal var currentMediaItemSegments: List<SpatialFinSegment> = emptyList()
    /**
     * Mirror of [UiState.currentMediaStreams] for non-Compose callers
     * ([PlayerTrackSelector], [SyncPlayCoordinator]). Assign through
     * [updateCurrentMediaSourceStreams] so both stay in step — :player:local
     * has no Compose dependency, so a plain field read from a composable
     * would never trigger recomposition.
     */
    var currentMediaSourceStreams: List<SpatialFinMediaStream> = emptyList()
        private set

    private fun updateCurrentMediaSourceStreams(
        streams: List<SpatialFinMediaStream>,
        audioStreamIndex: Int?,
    ) {
        currentMediaSourceStreams = streams
        _uiState.update {
            it.copy(currentMediaStreams = streams, currentAudioStreamIndex = audioStreamIndex)
        }
    }

    // Items already auto-marked as played this session (e.g. on outro entry). Stops
    // postPlaybackStop from downgrading the played flag if the user exits during the
    // outro before the >=90% threshold.
    private val sessionMarkedPlayedItemIds: MutableSet<UUID> = mutableSetOf()

    /**
     * Tracks the currently playing media item's last known valid position/duration so stop
     * reporting still works if ExoPlayer resets `duration` to `C.TIME_UNSET` (e.g. after
     * `player.stop()`), and deduplicates stop reports across `onPlayWhenReadyChanged`,
     * `STATE_ENDED`, `onMediaItemTransition`, `skipToNextItem`, and `prepareForProcessTermination`.
     */
    internal data class ActivePlaybackSnapshot(
        val mediaId: String,
        val item: PlayerItem,
        var lastPositionMs: Long,
        var lastDurationMs: Long,
        var stopReported: Boolean = false,
    )

    @Volatile
    private var activePlaybackSnapshot: ActivePlaybackSnapshot? = null

    // Segments preferences
    var segmentsSkipButton: Boolean = false
    private var segmentsSkipButtonTypes: Set<String> = emptySet()
    var segmentsSkipButtonDuration: Long = 0L
    var segmentsAutoSkip: Boolean = false
    private var segmentsAutoSkipTypes: Set<String> = emptySet()
    private var segmentsAutoSkipMode: String = "always"

    var playbackSpeed: Float = 1f

    var isInPictureInPictureMode: Boolean = false

    private var pendingAutoAdvanceMediaId: String? = null

    // Adaptive-auto state. `effectiveAutoBitrate` is the cap currently in use
    // when the user's pref is Auto (0L); a rebuffer storm pushes it down a
    // QualityOption at a time. `recentRebufferMs` holds the timestamps of
    // BUFFERING events that happened after the file was loaded, trimmed to a
    // rolling 60-second window. Reset whenever a new Jellyfin item loads.
    private var effectiveAutoBitrate: Long = 0L
    private val recentRebufferMs: ArrayDeque<Long> = ArrayDeque()
    private var lastPlaybackState: Int = Player.STATE_IDLE
    private var autoDowngradeCooldownUntilMs: Long = 0L
    private var startupWatchdogJob: kotlinx.coroutines.Job? = null

    init {
        // Log HDR capabilities
        val display = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            val displayManager = application.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            displayManager.getDisplay(Display.DEFAULT_DISPLAY)
        } else {
            @Suppress("DEPRECATION")
            (application.getSystemService(android.content.Context.WINDOW_SERVICE) as android.view.WindowManager).defaultDisplay
        }
        
        display?.hdrCapabilities?.let { caps ->
            val types = caps.supportedHdrTypes.joinToString { type ->
                when (type) {
                    android.view.Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION -> "Dolby Vision"
                    android.view.Display.HdrCapabilities.HDR_TYPE_HDR10 -> "HDR10"
                    android.view.Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS -> "HDR10+"
                    android.view.Display.HdrCapabilities.HDR_TYPE_HLG -> "HLG"
                    else -> "Unknown ($type)"
                }
            }
            Timber.i("HDR: Supported types: [%s]", types)
            Timber.i("HDR: Max Luminance: %.2f, Min Luminance: %.2f", caps.desiredMaxLuminance, caps.desiredMinLuminance)
        } ?: Timber.w("HDR: No HDR capabilities found for default display")

        Timber.d("PlayerViewModel init: loading segment preferences")
        segmentsSkipButton = appPreferences.getValue(appPreferences.playerMediaSegmentsSkipButton)
        segmentsSkipButtonTypes =
            appPreferences.getValue(appPreferences.playerMediaSegmentsSkipButtonType)
        segmentsSkipButtonDuration =
            appPreferences.getValue(appPreferences.playerMediaSegmentsSkipButtonDuration)
        segmentsAutoSkip = appPreferences.getValue(appPreferences.playerMediaSegmentsAutoSkip)
        segmentsAutoSkipTypes =
            appPreferences.getValue(appPreferences.playerMediaSegmentsAutoSkipType)
        segmentsAutoSkipMode =
            appPreferences.getValue(appPreferences.playerMediaSegmentsAutoSkipMode)
        Timber.d("PlayerViewModel init: segment preferences loaded")

        // All current player activities replace this constructor-time player instance with
        // an activity-specific ExoPlayer almost immediately. Keep the placeholder minimal so
        // XR launch does not allocate advanced renderer / spatialization resources twice.
        Timber.d("PlayerViewModel init: building placeholder player")
        val initialPlayer = ExoPlayer.Builder(application)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(
                    PluginHttpDataSourceFactory.create(allowNetworkProxyLoopback = false),
                ),
            )
            .setPauseAtEndOfMediaItems(true)
            .build()
        Timber.d("PlayerViewModel init: placeholder player built")
        _playerFlow = MutableStateFlow(initialPlayer)
        playerFlow = _playerFlow.asStateFlow()
        
        // Add comprehensive logging for network, buffering, and dropped frames for ExoPlayer
        (player as? ExoPlayer)?.addAnalyticsListener(EventLogger(eventTrackSelector))
        (player as? ExoPlayer)?.addAnalyticsListener(statsCollector)

        observeSessionAndLockTeardown()
        if (isMainProcess) {
            onProcessSessionVerified()
        }

        viewModelScope.launch {
            while (true) {
                if (player.isPlaying && !_forceClosed.value) {
                    runCatching { updatePlaybackProgress() }
                        .onFailure { Timber.e(it, "Failed to update periodic playback progress") }
                }
                kotlinx.coroutines.delay(10000L)
            }
        }
    }

    private fun isMainProcessLocked(): Boolean =
        isMainProcess && appLockObserver.lockState.value == AppLockManager.LockState.LOCKED

    private fun observeSessionAndLockTeardown() {
        if (isMainProcess) {
            viewModelScope.launch {
                appLockObserver.lockState.collect { lockState ->
                    if (lockState == AppLockManager.LockState.LOCKED) {
                        Timber.i("PlayerViewModel: App Lock LOCKED — triggering immediate teardown")
                        handleRemoteForceClose()
                    }
                }
            }
        }
        viewModelScope.launch {
            activeSessionObserver.activeSessionState.collect { snap ->
                if (snap.isLoading) return@collect
                val bound = boundSessionKey ?: return@collect
                if (bound.isStandaloneUniversal) {
                    return@collect
                }
                if (bound.isOfflineLocal) {
                    if (snap.serverId != bound.serverId || snap.serverId == null) {
                        Timber.i("PlayerViewModel: offline-local server changed/deleted — tearing down")
                        handleRemoteForceClose()
                    }
                } else {
                    if (!snap.isAuthenticated || snap.serverId != bound.serverId || snap.userId != bound.userId) {
                        Timber.i("PlayerViewModel: authenticated session lost or switched — tearing down")
                        handleRemoteForceClose()
                    } else if (snap.sessionEpoch != bound.sessionEpoch) {
                        bound.sessionEpoch = snap.sessionEpoch
                    }
                }
            }
        }
        usbObjectReader?.let { reader ->
            viewModelScope.launch {
                reader.observeDetachEvents().collect { detachedVolumeId ->
                    val activeUri = currentMediaUri?.toString()
                        ?: currentPlayerItem()?.mediaSourceUri
                    val ref = activeUri?.let(UsbVolumeUri::parse)
                    if (ref != null && ref.volumeId == detachedVolumeId) {
                        Timber.w("PlayerViewModel: active USB volume %s detached; stopping playback", detachedVolumeId)
                        runCatching { player.stop() }
                        _uiState.update {
                            it.copy(
                                playbackError = PlaybackError(
                                    message = "USB drive disconnected",
                                    detail = "USB_DETACHED",
                                    canTranscodeOffline = false,
                                ),
                            )
                        }
                    }
                }
            }
        }
    }

    /**
     * Starts session-scoped SyncPlay / remote subscriptions and drains any matching
     * pending SyncPlay leave once the process session is verified (`init` on main process;
     * after `XrPlayerSessionService.registerSession` + `syncAuthoritativeXrSession` in `:xrplayer`).
     */
    fun onProcessSessionVerified() {
        if (!processSessionSubscriptionsStarted.compareAndSet(false, true)) return
        viewModelScope.launch {
            val snap = activeSessionObserver.ensureInitialized()
            if (isMainProcessLocked() || _forceClosed.value) return@launch

            if (isMainProcess && snap.isAuthenticated && snap.serverId != null && snap.userId != null) {
                val pendingServer = appPreferences.getValue(appPreferences.pendingSyncPlayLeaveServerId)
                val pendingUser = appPreferences.getValue(appPreferences.pendingSyncPlayLeaveUserId)
                if (pendingServer != null && pendingUser != null &&
                    pendingServer == snap.serverId &&
                    pendingUser == snap.userId.toString()
                ) {
                    launch(Dispatchers.IO) {
                        runCatching { repository.leaveSyncPlayGroup() }
                            .onSuccess {
                                Timber.i("PlayerViewModel: drained pending SyncPlay leave")
                                xrProcessPreferenceBridge.clearPendingSyncPlayLeave(
                                    serverId = pendingServer,
                                    userId = pendingUser,
                                    expectedSessionEpoch = snap.sessionEpoch,
                                )
                            }
                            .onFailure { Timber.w(it, "PlayerViewModel: pending SyncPlay leave retry failed") }
                    }
                }
            }

            if (snap.isAuthenticated) {
                launch {
                    repository.observePlayStateMessages().collect { message ->
                        if (_forceClosed.value || isOfflineLocalPlayback || isLocalSyncActive || currentPlayerItem()?.contentSource?.allowsJellyfinRemoteControl == false) return@collect
                        message.data?.let { request ->
                            syncPlay.handlePlayStateMessage(request.command, request.seekPositionTicks)
                        }
                    }
                }
                launch {
                    repository.observeSyncPlayCommandMessages().collect { msg ->
                        if (_forceClosed.value || isOfflineLocalPlayback || isLocalSyncActive || currentPlayerItem()?.contentSource?.allowsJellyfinRemoteControl == false) return@collect
                        syncPlay.handleSyncPlayCommandMessage(msg)
                    }
                }
                launch {
                    repository.observeSyncPlayGroupUpdates().collect { msg ->
                        if (_forceClosed.value || isOfflineLocalPlayback || isLocalSyncActive || currentPlayerItem()?.contentSource?.allowsJellyfinRemoteControl == false) return@collect
                        syncPlay.handleSyncPlayGroupUpdate(msg)
                    }
                }
                launch {
                    repository.observeGeneralCommandMessages().collect { msg ->
                        if (_forceClosed.value || isOfflineLocalPlayback || isLocalSyncActive || currentPlayerItem()?.contentSource?.allowsJellyfinRemoteControl == false) return@collect
                        syncPlay.handleGeneralCommandMessage(msg)
                    }
                }
                launch {
                    repository.observeSocketState().collectLatest { state ->
                        if (_forceClosed.value || isOfflineLocalPlayback || isLocalSyncActive || currentPlayerItem()?.contentSource?.allowsJellyfinRemoteControl == false) return@collectLatest
                        syncPlay.handleSocketState(state)
                    }
                }
            }
        }
    }

    /** Safe to call from Binder threads before posting [handleRemoteForceClose] onto Main. */
    fun markRemoteForceClosed() {
        _forceClosed.value = true
    }

    /** Must be invoked on the main thread (posts from Binder `onForceClose()` or main-process lock/session observers). */
    fun handleRemoteForceClose() {
        _forceClosed.value = true
        terminationPrepared.set(true)
        initializeJob?.cancel()
        initializeJob = null
        startupWatchdogJob?.cancel()
        startupWatchdogJob = null
        onDeviceTranscoder.cancel()
        runCatching {
            player.stop()
            player.clearMediaItems()
        }
        eventsChannel.trySend(PlayerEvents.ForceClose)
    }

    fun cancelInFlightInitialization() {
        initializeJob?.cancel()
        initializeJob = null
    }

    /**
     * Captures the latest known valid position and duration for the active item so stop
     * reporting remains accurate even if `player.stop()` clears ExoPlayer's timeline.
     */
    fun capturePlaybackSnapshot() {
        capturePlaybackSnapshotInternal()
    }

    internal fun capturePlaybackSnapshotInternal(): ActivePlaybackSnapshot? {
        val mediaId = player.currentMediaItem?.mediaId
        val item = currentPlayerItem()
        if (mediaId != null && item != null) {
            val rawPos = player.currentPosition.coerceAtLeast(0L)
            val rawDur = player.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L
            val existing = activePlaybackSnapshot
            if (existing != null && existing.mediaId == mediaId) {
                if (rawPos > 0L || player.playbackState == Player.STATE_READY) {
                    existing.lastPositionMs = rawPos
                }
                if (rawDur > 0L) {
                    existing.lastDurationMs = rawDur
                } else if (existing.lastDurationMs <= 0L && item.runtimeMs > 0L) {
                    existing.lastDurationMs = item.runtimeMs
                }
                return existing
            }
            val created = ActivePlaybackSnapshot(
                mediaId = mediaId,
                item = item,
                lastPositionMs = rawPos,
                lastDurationMs = if (rawDur > 0L) rawDur else item.runtimeMs.coerceAtLeast(0L),
            )
            activePlaybackSnapshot = created
            return created
        }
        return activePlaybackSnapshot
    }

    internal fun reportPlaybackStoppedForCurrent(reachedEnd: Boolean): Boolean {
        val snapshot = capturePlaybackSnapshotInternal() ?: return false
        return reportPlaybackStoppedForSnapshot(snapshot = snapshot, reachedEnd = reachedEnd)
    }

    internal fun reportPlaybackStoppedForSnapshot(
        snapshot: ActivePlaybackSnapshot,
        reachedEnd: Boolean,
        positionOverrideMs: Long? = null,
        durationOverrideMs: Long? = null,
    ): Boolean {
        if (_forceClosed.value || isMainProcessLocked()) return false
        if (snapshot.stopReported) return false

        val effectiveDurationMs =
            durationOverrideMs?.takeIf { it > 0L }
                ?: snapshot.lastDurationMs.takeIf { it > 0L }
                ?: snapshot.item.runtimeMs.takeIf { it > 0L }
                ?: 0L
        val effectivePositionMs =
            if (reachedEnd && effectiveDurationMs > 0L) {
                effectiveDurationMs
            } else {
                (positionOverrideMs ?: snapshot.lastPositionMs).coerceAtLeast(0L)
            }
        val itemUuid =
            if (snapshot.item.contentSource == PlayerContentSource.JELLYFIN) {
                runCatching { UUID.fromString(snapshot.mediaId) }.getOrNull() ?: snapshot.item.itemId
            } else {
                null
            }
        val alreadyMarkedPlayed = itemUuid != null && itemUuid in sessionMarkedPlayedItemIds
        if (!reachedEnd && effectiveDurationMs <= 0L && !alreadyMarkedPlayed) {
            return false
        }

        val playedPercentage =
            when {
                reachedEnd -> 100
                effectiveDurationMs > 0L ->
                    ((effectivePositionMs.toFloat() / effectiveDurationMs.toFloat()) * 100f)
                        .toInt()
                        .coerceIn(0, 100)
                else -> 0
            }
        val markedPlayed = reachedEnd || alreadyMarkedPlayed || playedPercentage >= 90
        val bound = boundSessionKey

        when (snapshot.item.contentSource) {
            PlayerContentSource.JELLYFIN -> {
                if (bound == null || bound.isOfflineLocal || bound.serverId == null || bound.userId == null) {
                    return false
                }
                val targetUuid = itemUuid ?: return false
                snapshot.stopReported = true
                if (markedPlayed) {
                    sessionMarkedPlayedItemIds.add(targetUuid)
                }
                xrProcessPreferenceBridge.reportStopAndMaybeRunHygiene(
                    sourceType = XrProcessPreferenceBridge.StopSourceType.JELLYFIN,
                    itemId = targetUuid,
                    localMediaId = null,
                    networkVideoId = null,
                    positionMs = effectivePositionMs,
                    durationMs = effectiveDurationMs,
                    playedPercentage = playedPercentage,
                    markedPlayed = markedPlayed,
                    runHygiene = true,
                    serverId = bound.serverId,
                    userId = bound.userId,
                    expectedSessionEpoch = bound.sessionEpoch,
                )
                return true
            }
            PlayerContentSource.LOCAL -> {
                val localMediaId = snapshot.item.localMediaId ?: return false
                snapshot.stopReported = true
                xrProcessPreferenceBridge.reportStopAndMaybeRunHygiene(
                    sourceType = XrProcessPreferenceBridge.StopSourceType.LOCAL,
                    itemId = null,
                    localMediaId = localMediaId,
                    networkVideoId = null,
                    positionMs = effectivePositionMs,
                    durationMs = effectiveDurationMs,
                    playedPercentage = playedPercentage,
                    markedPlayed = markedPlayed,
                    runHygiene = false,
                    serverId = bound?.serverId,
                    userId = bound?.userId,
                    expectedSessionEpoch = bound?.sessionEpoch ?: 0L,
                )
                return true
            }
            PlayerContentSource.NETWORK -> {
                val videoId = snapshot.item.networkVideoId ?: return false
                snapshot.stopReported = true
                xrProcessPreferenceBridge.reportStopAndMaybeRunHygiene(
                    sourceType = XrProcessPreferenceBridge.StopSourceType.NETWORK,
                    itemId = null,
                    localMediaId = null,
                    networkVideoId = videoId,
                    positionMs = effectivePositionMs,
                    durationMs = effectiveDurationMs,
                    playedPercentage = playedPercentage,
                    markedPlayed = markedPlayed,
                    runHygiene = false,
                    serverId = bound?.serverId,
                    userId = bound?.userId,
                    expectedSessionEpoch = bound?.sessionEpoch ?: 0L,
                )
                return true
            }
            PlayerContentSource.UNIVERSAL,
            PlayerContentSource.LOCAL_SYNC_GUEST -> return false
        }
    }

    /**
     * Synchronous, idempotent termination hook invoked from player activities' `onPause()` when
     * `isFinishing` (and deduplicated with `onCleared()`). Enqueues stop + optional hygiene +
     * pending SyncPlay leave through [XrProcessPreferenceBridge] prior to process exit.
     */
    fun prepareForProcessTermination() {
        if (_forceClosed.value) return
        if (!terminationPrepared.compareAndSet(false, true)) return

        val bound = boundSessionKey
        if (syncPlay.isActive() && bound != null && !bound.isOfflineLocal && bound.serverId != null && bound.userId != null) {
            xrProcessPreferenceBridge.setPendingSyncPlayLeave(
                serverId = bound.serverId,
                userId = bound.userId.toString(),
                expectedSessionEpoch = bound.sessionEpoch,
            )
        }

        reportPlaybackStoppedForCurrent(reachedEnd = player.playbackState == Player.STATE_ENDED)
    }

    private fun isAuthenticatedSessionValidForWrites(): Boolean {
        if (_forceClosed.value || isMainProcessLocked()) return false
        val bound = boundSessionKey ?: return false
        if (bound.isOfflineLocal) return false
        val snap = activeSessionObserver.activeSessionState.value
        return snap.isAuthenticated && snap.serverId == bound.serverId && snap.userId == bound.userId
    }

    private fun isVerifiedLocalDownloadForServer(item: PlayerItem, serverId: String?): Boolean {
        if (serverId.isNullOrBlank()) return false
        val uriStr = item.mediaSourceUri.trim()
        if (uriStr.startsWith("http://", ignoreCase = true) || uriStr.startsWith("https://", ignoreCase = true)) {
            return false
        }
        if (UsbVolumeUri.isUsbUri(uriStr)) {
            val ref = UsbVolumeUri.parse(uriStr) ?: return false
            if (ref.isInProgress) return false
            if (usbObjectReader?.isVolumeMounted(ref.volumeId) != true) return false
            val dao = database ?: return true
            val ownerServerId = dao.getDownloadTaskServerId(item.itemId)
            if (ownerServerId != null && ownerServerId != serverId) return false
            val task = dao.getDownloadTaskByFinalPath(uriStr)
            if (task != null) {
                val taskOwner = dao.resolveDownloadTaskServerId(task)
                if (taskOwner != null && taskOwner != serverId) return false
            }
            return true
        }
        val parsed = runCatching { Uri.parse(uriStr) }.getOrNull() ?: return false
        val scheme = parsed.scheme
        if (scheme != null && !scheme.equals("file", ignoreCase = true)) {
            return false
        }
        val path = parsed.path?.takeIf { it.isNotBlank() } ?: uriStr
        val file = File(path)
        if (!file.exists() || !file.isFile) return false
        val dao = database ?: return true
        val ownerServerId = dao.getDownloadTaskServerId(item.itemId)
        if (ownerServerId != null && ownerServerId != serverId) return false
        val canonicalPath = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
        val task = dao.getDownloadTaskByFinalPath(canonicalPath) ?: dao.getDownloadTaskByFinalPath(path)
        if (task != null) {
            val taskOwner = dao.resolveDownloadTaskServerId(task)
            if (taskOwner != null && taskOwner != serverId) return false
        }
        return true
    }

    private fun isEncryptedLocalUri(uriStr: String?): Boolean {
        if (uriStr.isNullOrBlank()) return false
        if (UsbVolumeUri.isUsbUri(uriStr)) return true
        val dao = database ?: return false
        val parsed = runCatching { Uri.parse(uriStr) }.getOrNull() ?: return false
        val scheme = parsed.scheme
        if (scheme != null && !scheme.equals("file", ignoreCase = true)) return false
        val path = parsed.path?.takeIf { it.isNotBlank() } ?: uriStr
        val canonical = runCatching { File(path).canonicalPath }.getOrDefault(path)
        val task = dao.getDownloadTaskByFinalPath(canonical) ?: dao.getDownloadTaskByFinalPath(path)
        return task?.isEncrypted == true
    }

    private var currentItemKind: String? = null

    fun replacePlayer(newPlayer: Player) {
        Timber.i(
            "Replacing player instance old=%s new=%s currentMediaId=%s",
            player.javaClass.simpleName,
            newPlayer.javaClass.simpleName,
            player.currentMediaItem?.mediaId,
        )
        clearAssistantSubtitleHistory()
        (player as? ExoPlayer)?.removeAnalyticsListener(statsCollector)
        player.removeListener(this)
        player.release()
        player = newPlayer
        player.addListener(this)
        (player as? ExoPlayer)?.addAnalyticsListener(EventLogger(eventTrackSelector))
        (player as? ExoPlayer)?.addAnalyticsListener(statsCollector)
    }

    fun clearAssistantSubtitleHistory() {
        _assistantSubtitleHistory.value = emptyList()
    }

    fun recordAssistantSubtitleLine(timestampMs: Long, text: String) {
        val normalized = text.replace(Regex("\\s+"), " ").trim()
        if (normalized.isBlank()) return

        _assistantSubtitleHistory.update { existing ->
            val cutoff = (timestampMs - ASSISTANT_SUBTITLE_HISTORY_WINDOW_MS).coerceAtLeast(0L)
            val trimmed =
                existing
                    .filter { (lineTimestampMs, _) -> lineTimestampMs in cutoff..timestampMs }
                    .toMutableList()
            val lastLine = trimmed.lastOrNull()
            if (lastLine != null && lastLine.first == timestampMs && lastLine.second == normalized) {
                return@update trimmed
            }
            trimmed.add(timestampMs to normalized)
            trimmed.takeLast(ASSISTANT_SUBTITLE_HISTORY_MAX_LINES)
        }
    }

    /**
     * Downloads and caches the subtitle file for [item] so the AI can answer questions about any
     * part of the video — not just the last 20 minutes captured in the in-memory ring buffer.
     *
     * Strategy:
     * 1. Skip if a cache already exists for this item.
     * 2. Download from an existing external Jellyfin subtitle track (fastest path — the URL is
     *    already embedded in the PlaybackInfo response).
     * 3. Otherwise fall back to an embedded subtitle stream via Jellyfin's deliveryUrl.
     *
     * If neither path yields a cache, the AI gracefully degrades to the in-memory rolling
     * buffer alone. We deliberately do NOT trigger Jellyfin's OpenSubtitles auto-download as
     * a side effect: that writes a sibling `<media>.<lang>.srt` next to the video file, which
     * shifts every embedded MediaStream.Index on the next metadata refresh and desyncs
     * Jellyfin's own subtitle cache — selecting "Spanish" ends up rendering Thai, etc.
     * Users who want a fresh subtitle for an item with none can still use the manual
     * "Search subtitles" dialog (see [searchRemoteSubtitles] / [downloadRemoteSubtitles]).
     *
     * This runs on a background IO dispatcher and never blocks or affects playback.
     */
    private suspend fun prefetchSubtitleCache(item: PlayerItem, itemKind: String) {
        val itemId = item.itemId
        if (subtitleCacheManager.hasCache(itemId)) return

        val isJellyfinItem = item.contentSource == PlayerContentSource.JELLYFIN
        val accessToken = if (isJellyfinItem) repository.getAccessToken() else null
        val allowedBaseUrl = if (isJellyfinItem) repository.getBaseUrl() else null
        Timber.i(
            "SubtitleCache: prefetching for %s extSubs=%d contentSource=%s",
            itemId, item.externalSubtitles.size, item.contentSource,
        )

        // ── Phase 1: existing external subtitle tracks (URI already known) ─────
        val externalSub = item.externalSubtitles
            .firstOrNull { it.mimeType != androidx.media3.common.MimeTypes.TEXT_UNKNOWN }
            ?: item.externalSubtitles.firstOrNull()

        if (externalSub != null) {
            val isRemoteExternal =
                externalSub.uri.scheme.equals("http", ignoreCase = true) ||
                    externalSub.uri.scheme.equals("https", ignoreCase = true)
            if (isOfflineLocalPlayback && isRemoteExternal) {
                return
            }
            val count = subtitleCacheManager.downloadAndCache(
                itemId = itemId,
                uri = externalSub.uri,
                accessToken = accessToken,
                allowedBaseUrl = allowedBaseUrl,
            )
            Timber.i("SubtitleCache: phase1 external → %d lines for %s", count, itemId)
            if (count > 0) return
        }

        // ── Phase 1.5: embedded subtitle streams via Jellyfin delivery API ────
        if (!isJellyfinItem || isOfflineLocalPlayback) return
        runCatching {
            val sources = repository.getMediaSources(itemId, includePath = true)
            val subtitleStream = sources
                .flatMap { it.mediaStreams }
                .filter { it.type == MediaStreamType.SUBTITLE && !it.path.isNullOrBlank() }
                .let { streams ->
                    streams.firstOrNull { it.codec in listOf("srt", "subrip", "ass", "ssa", "vtt", "webvtt") }
                        ?: streams.firstOrNull()
                }
            Timber.i(
                "SubtitleCache: phase1.5 streams=%d chosen=%s path=%s",
                sources.flatMap { it.mediaStreams }.count { it.type == MediaStreamType.SUBTITLE },
                subtitleStream?.codec, subtitleStream?.path?.substringBefore('?')?.take(80),
            )
            if (subtitleStream?.path != null) {
                val count = subtitleCacheManager.downloadAndCache(
                    itemId = itemId,
                    uri = android.net.Uri.parse(subtitleStream.path),
                    accessToken = accessToken,
                    allowedBaseUrl = allowedBaseUrl,
                )
                Timber.i("SubtitleCache: phase1.5 embedded → %d lines for %s", count, itemId)
            }
        }.onFailure { e ->
            Timber.w(e, "SubtitleCache: phase1.5 failed for %s", itemId)
        }
    }

    fun canUseServerSyncPlay(): Boolean = isAuthenticatedSessionValidForWrites()

    fun refreshSyncPlayGroups() {
        if (!isAuthenticatedSessionValidForWrites()) return
        syncPlay.refreshGroups()
    }

    fun createSyncPlayGroup() {
        if (!isAuthenticatedSessionValidForWrites()) return
        syncPlay.createGroup()
    }

    fun joinSyncPlayGroup(groupId: UUID) {
        if (!isAuthenticatedSessionValidForWrites()) return
        syncPlay.joinGroup(groupId)
    }

    fun joinSyncPlayGroupDirect(groupId: UUID) {
        if (_forceClosed.value || isMainProcessLocked()) return
        val snap = activeSessionObserver.activeSessionState.value
        if (!snap.isAuthenticated) return
        if (boundSessionKey == null && !snap.serverId.isNullOrBlank() && snap.userId != null) {
            boundSessionKey = BoundSessionKey(
                serverId = snap.serverId,
                userId = snap.userId,
                sessionEpoch = snap.sessionEpoch,
                isOfflineLocal = false,
            )
        }
        syncPlay.joinGroup(groupId)
    }

    fun leaveSyncPlayGroup() {
        if (!isAuthenticatedSessionValidForWrites()) return
        syncPlay.leaveGroup()
    }

    private var transcodeFallbackAttemptedItem: UUID? = null

    /**
     * The server-side stream selection the current playback was started with.
     *
     * Kept so the automatic transcode fallback in [onPlayerError] can re-request
     * the *same* tracks. Without it, a decode failure right after the user picks
     * an audio track drops the selection and the retry silently comes back in
     * the container's default language — which reads as "switching audio does
     * nothing", the hardest variant of this bug to diagnose.
     */
    private var requestedAudioStreamIndex: Int? = null
    private var requestedSubtitleStreamIndex: Int? = null
    private var requestedSubtitlesDisabled: Boolean = false

    /**
     * Set by `XrPlayerActivity` / `BeamPlayerActivity` while acting as the video master of a
     * Split A/V session so audio track changes emit `TheaterClientEvent.AudioTrackChanged`
     * instead of reinitializing ExoPlayer and episode transitions pause at frame 0 for AVR
     * `playback.load` alignment.
     */
    @Volatile
    var splitAvAudioDisabled: Boolean = false

    fun initializePlayer(
        itemId: UUID,
        itemKind: String,
        startFromBeginning: Boolean,
        mediaSourceIndex: Int? = null,
        maxBitrate: Long? = null,
        autoPlay: Boolean = true,
        startPositionMs: Long? = null,
        audioStreamIndex: Int? = null,
        subtitleStreamIndex: Int? = null,
        subtitlesDisabled: Boolean = false,
        disableDirectPlay: Boolean = false,
    ) {
        if (isMainProcessLocked() || _forceClosed.value) {
            Timber.i("initializePlayer: blocked (locked or forceClosed)")
            return
        }
        if (!autoPlay) {
            playWhenReady = false
        }
        if (activeMediaIdForSyncReset != itemId.toString()) {
            syncController.resetForNewItem()
            statsCollector.reset()
            activeMediaIdForSyncReset = itemId.toString()
        }
        trackSelector.setRequestedTracks(audioStreamIndex, subtitleStreamIndex, subtitlesDisabled)
        requestedAudioStreamIndex = audioStreamIndex
        requestedSubtitleStreamIndex = subtitleStreamIndex
        requestedSubtitlesDisabled = subtitlesDisabled
        currentItemKind = itemKind
        _uiState.update { it.copy(currentItemId = itemId.toString(), currentItemKind = itemKind) }
        if (maxBitrate == null && transcodeFallbackAttemptedItem != itemId) {
            transcodeFallbackAttemptedItem = null
        }
        if (startPositionMs != null && startPositionMs > 0L) {
            playbackPosition = startPositionMs
        }
        player.removeListener(this)
        player.addListener(this)
        Timber.i(
            "initializePlayer itemId=%s kind=%s startFromBeginning=%b mediaSourceIndex=%s maxBitrate=%s autoPlay=%b audioStreamIndex=%s subtitleStreamIndex=%s subtitlesDisabled=%b currentPlayer=%s",
            itemId,
            itemKind,
            startFromBeginning,
            mediaSourceIndex,
            maxBitrate,
            autoPlay,
            audioStreamIndex,
            subtitleStreamIndex,
            subtitlesDisabled,
            player.javaClass.simpleName,
        )

        initializeJob?.cancel()
        initializeJob = viewModelScope.launch {
            val snap = activeSessionObserver.ensureInitialized()
            if (isMainProcessLocked() || _forceClosed.value) return@launch

            val effectiveMaxBitrate = maxBitrate ?: xrProcessPreferenceBridge.getPlayerMaxBitrate()
            val startItem =
                try {
                    playlistManager.getInitialItem(
                        itemId = itemId,
                        itemKind = BaseItemKind.fromName(itemKind),
                        mediaSourceIndex = mediaSourceIndex,
                        maxBitrate = effectiveMaxBitrate,
                        startFromBeginning = startFromBeginning,
                        audioStreamIndex = audioStreamIndex,
                        subtitleStreamIndex = subtitleStreamIndex,
                        ignoreAudioCodecRestrictions = splitAvAudioDisabled,
                        disableDirectPlay = disableDirectPlay,
                    )
                } catch (e: Exception) {
                    Timber.e(e)
                    Toast.makeText(application, e.localizedMessage, Toast.LENGTH_LONG).show()
                    null
                }

            if (isMainProcessLocked() || _forceClosed.value) return@launch
            if (startItem == null) {
                Timber.e("No start item, stopping player initialization")
                if (!snap.isAuthenticated) {
                    handleRemoteForceClose()
                }
                return@launch
            }

            if (snap.isAuthenticated && snap.serverId != null && snap.userId != null) {
                boundSessionKey = BoundSessionKey(
                    serverId = snap.serverId,
                    userId = snap.userId,
                    sessionEpoch = snap.sessionEpoch,
                    isOfflineLocal = false,
                )
            } else if (!snap.isAuthenticated && snap.serverId != null &&
                isVerifiedLocalDownloadForServer(startItem, snap.serverId)
            ) {
                boundSessionKey = BoundSessionKey(
                    serverId = snap.serverId,
                    userId = null,
                    sessionEpoch = snap.sessionEpoch,
                    isOfflineLocal = true,
                )
            } else {
                Timber.w(
                    "initializePlayer: failing closed (unauthenticated & item is not a verified local download for server=%s)",
                    snap.serverId,
                )
                handleRemoteForceClose()
                return@launch
            }

            Timber.i(
                "initializePlayer startItem id=%s mediaSourceId=%s uri=%s source=%s playbackPosition=%d subtitleCount=%d",
                startItem.itemId,
                startItem.mediaSourceId,
                startItem.mediaSourceUri.substringBefore('?'),
                startItem.contentSource,
                startItem.playbackPosition,
                startItem.externalSubtitles.size,
            )

            items = listOfNotNull(startItem).toMutableList()
            currentMediaItemIndex = items.indexOf(startItem)
            _currentPlayerItemFlow.value = startItem
            updateCurrentMediaSourceStreams(startItem.mediaStreams, startItem.audioStreamIndex)

            val mediaItems = mutableListOf<MediaItem>()
            try {
                for (item in items) {
                    mediaItems.add(item.toMediaItem())
                }
            } catch (e: Exception) {
                Timber.e(e)
            }

            val startPosition =
                if (playbackPosition == 0L) {
                    items.getOrNull(currentMediaItemIndex)?.playbackPosition ?: C.TIME_UNSET
                } else {
                    playbackPosition
                }

            player.stop()
            player.clearMediaItems()
            player.setMediaItems(mediaItems, 0, startPosition)
            Timber.i(
                "initializePlayer prepared mediaItems=%d startPosition=%d currentIndex=%d",
                mediaItems.size,
                startPosition,
                currentMediaItemIndex,
            )
            player.prepare()
            armStartupWatchdog()
            if (autoPlay) {
                player.play()
            } else {
                player.pause()
            }

            // Pre-fetch subtitle file for AI context in the background.
            viewModelScope.launch(Dispatchers.IO) {
                prefetchSubtitleCache(startItem, itemKind)
            }
        }
    }

    private var currentUniversalPluginId: String? = null
    private var lastUniversalActiveLibass: Boolean = false
    private val pluginPlaybackCoordinator: PluginPlaybackCoordinator? by lazy {
        pluginPlaybackSessionGateway?.let { PluginPlaybackCoordinator(it) }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun initializePlayerForUniversal(
        pluginId: String,
        itemId: String,
        videoUrl: String,
        title: String,
        autoPlay: Boolean = true,
        playbackSessionId: String? = null,
        queueItems: List<UniversalMediaItem> = emptyList(),
        activeLibass: Boolean = false,
    ) {
        if (isMainProcessLocked() || _forceClosed.value) return
        syncController.resetForNewItem()
        statsCollector.reset()
        activeMediaIdForSyncReset = itemId
        currentUniversalPluginId = pluginId
        lastUniversalActiveLibass = activeLibass
        boundSessionKey = BoundSessionKey(
            serverId = null,
            userId = null,
            sessionEpoch = 0L,
            isOfflineLocal = false,
            isStandaloneUniversal = true,
        )
        Timber.i("initializePlayerForUniversal: plugin=%s itemId=%s hasSession=%b", pluginId, itemId, !playbackSessionId.isNullOrBlank())
        currentItemKind = "Universal"
        player.removeListener(this)
        player.addListener(this)

        initializeJob?.cancel()
        initializeJob = viewModelScope.launch {
            val coordinator = pluginPlaybackCoordinator
            if (coordinator == null) {
                _uiState.update {
                    it.copy(
                        playbackError = PlaybackError(
                            message = "Plugin playback gateway unavailable",
                            detail = PluginErrorCode.RESOLVE_EMPTY.name,
                            canTranscodeOffline = false,
                        ),
                    )
                }
                return@launch
            }
            val loadedResult = coordinator.load(
                pluginId = pluginId,
                itemId = itemId,
                videoUrl = videoUrl,
                playbackSessionId = playbackSessionId,
                queue = queueItems,
                activeLibass = activeLibass,
            )
            loadedResult.fold(
                onSuccess = { loaded ->
                    applyLoadedUniversalSession(coordinator, loaded, autoPlay)
                },
                onFailure = { err ->
                    Timber.w(err, "Failed to initialize universal player for plugin=%s", pluginId)
                    val code = (err as? PluginRuntimeException)?.code
                    if (!isMainProcess && (code == PluginErrorCode.LOGIN_REQUIRED || code == PluginErrorCode.CAPTCHA_REQUIRED)) {
                        eventsChannel.trySend(
                            PlayerEvents.UniversalInteractionRequired(
                                pluginId = pluginId,
                                videoUrl = videoUrl,
                                itemId = itemId,
                                title = title,
                            ),
                        )
                        return@launch
                    }
                    _uiState.update {
                        it.copy(
                            currentItemTitle = title,
                            currentItemKind = "Universal",
                            isUniversalPlayback = true,
                            universalPluginId = pluginId,
                            playbackError = PlaybackError(
                                message = err.message ?: "Unable to resolve plugin stream",
                                detail = code?.name ?: err.javaClass.simpleName,
                                canTranscodeOffline = false,
                            ),
                        )
                    }
                },
            )
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun applyLoadedUniversalSession(
        coordinator: PluginPlaybackCoordinator,
        loaded: PluginPlaybackCoordinator.LoadedUniversalSession,
        autoPlay: Boolean,
    ) {
        val startItem = loaded.playerItem
        val plan = loaded.plan
        items = mutableListOf(startItem)
        currentMediaItemIndex = 0
        _currentPlayerItemFlow.value = startItem
        currentUniversalPluginId = plan.pluginId

        val exoPlayer = player as? ExoPlayer
            ?: throw IllegalStateException("Universal playback requires ExoPlayer")
        exoPlayer.setMediaSource(loaded.builtSource.mediaSource)
        player.prepare()
        armStartupWatchdog()
        if (autoPlay) {
            player.play()
        } else {
            player.pause()
        }

        coordinator.startPlaybackTracker(
            scope = viewModelScope,
            isPlayingProvider = { player.isPlaying },
            positionMsProvider = { player.currentPosition.coerceAtLeast(0L) },
        )

        val videoLabels = if (loaded.builtSource.isUnMuxVariantSwitchable) {
            plan.videoSources.mapIndexed { idx, src ->
                src.name.ifBlank { listOfNotNull(src.height?.let { "${it}p" }, src.codec).joinToString(" ").ifBlank { "Video ${idx + 1}" } }
            }
        } else {
            emptyList()
        }
        val audioLabels = if (loaded.builtSource.isUnMuxVariantSwitchable) {
            plan.audioSources.mapIndexed { idx, src ->
                src.name.ifBlank { listOfNotNull(src.language, src.codec).joinToString(" ").ifBlank { "Audio ${idx + 1}" } }
            }
        } else {
            emptyList()
        }

        _uiState.update {
            it.copy(
                currentItemTitle = plan.title,
                currentItemId = startItem.itemId.toString(),
                currentItemKind = "Universal",
                currentChapters = startItem.chapters,
                fileLoaded = true,
                playbackError = null,
                isUniversalPlayback = true,
                isUniversalAudioOnly = plan.isAudioOnly,
                isUniversalDrmProtected = plan.isDrmProtected,
                universalPluginId = plan.pluginId,
                universalAuthor = plan.author,
                universalThumbnailUrl = plan.thumbnailUrl,
                unMuxVideoVariants = videoLabels,
                unMuxAudioVariants = audioLabels,
                selectedUnMuxVideoIndex = loaded.builtSource.selectedVideoIndex,
                selectedUnMuxAudioIndex = loaded.builtSource.selectedAudioIndex,
                hasUniversalNext = coordinator.hasNextInQueue(),
                hasUniversalPrevious = coordinator.hasPreviousInQueue(),
            )
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun selectUnMuxVariant(videoIndex: Int? = null, audioIndex: Int? = null) {
        val coordinator = pluginPlaybackCoordinator ?: return
        val exoPlayer = player as? ExoPlayer ?: return
        val resumePos = player.currentPosition.coerceAtLeast(0L)
        val wasPlaying = player.playWhenReady
        val rebuilt = coordinator.selectVariant(
            videoIndex = videoIndex ?: coordinator.selectedVideoIndex,
            audioIndex = audioIndex ?: coordinator.selectedAudioIndex,
            activeLibass = lastUniversalActiveLibass,
        ).getOrElse { err ->
            Timber.w(err, "Failed to switch UnMux variant")
            return
        }
        exoPlayer.setMediaSource(rebuilt.mediaSource, resumePos)
        exoPlayer.prepare()
        exoPlayer.playWhenReady = wasPlaying
        _uiState.update {
            it.copy(
                selectedUnMuxVideoIndex = rebuilt.selectedVideoIndex,
                selectedUnMuxAudioIndex = rebuilt.selectedAudioIndex,
            )
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    internal fun buildUniversalMediaSource(item: PlayerItem): MediaSource {
        val httpDataSourceFactory =
            PluginHttpDataSourceFactory.create(allowNetworkProxyLoopback = false)
        val uriStr = item.mediaSourceUri.trim()

        if (uriStr.startsWith("data:application/dash+xml;base64,", ignoreCase = true)) {
            val base64Payload = uriStr.substringAfter("base64,")
            val xmlBytes = android.util.Base64.decode(base64Payload, android.util.Base64.DEFAULT)
            val xmlText = String(xmlBytes, Charsets.UTF_8)
            val baseUrlRegex = Regex("<BaseURL[^>]*>([^<]+)</BaseURL>", RegexOption.IGNORE_CASE)
            for (match in baseUrlRegex.findAll(xmlText)) {
                val rawBaseUrl = match.groupValues[1].trim()
                if (rawBaseUrl.isNotEmpty()) {
                    SafeUrlPolicy.validateInitialUrl(rawBaseUrl, UrlTargetPolicy.PUBLIC_OR_LAN)
                }
            }
            val manifest = DashManifestParser().parse(
                Uri.parse("https://universal.invalid/manifest.mpd"),
                ByteArrayInputStream(xmlBytes),
            )
            for (periodIdx in 0 until manifest.periodCount) {
                val period = manifest.getPeriod(periodIdx)
                for (adaptationSet in period.adaptationSets) {
                    for (rep in adaptationSet.representations) {
                        for (baseUrl in rep.baseUrls) {
                            val resolved = baseUrl.url.trim()
                            if (resolved.isNotEmpty() && !resolved.equals("https://universal.invalid/manifest.mpd", ignoreCase = true)) {
                                SafeUrlPolicy.validateInitialUrl(resolved, UrlTargetPolicy.PUBLIC_OR_LAN)
                            }
                        }
                    }
                }
            }
            return DashMediaSource.Factory(httpDataSourceFactory).createMediaSource(manifest)
        }

        val videoUrl = item.videoUrl?.takeIf { it.isNotBlank() }
        val audioUrl = item.audioUrl?.takeIf { it.isNotBlank() }
        if (videoUrl != null && audioUrl != null) {
            SafeUrlPolicy.validateInitialUrl(videoUrl, UrlTargetPolicy.PUBLIC_OR_LAN)
            SafeUrlPolicy.validateInitialUrl(audioUrl, UrlTargetPolicy.PUBLIC_OR_LAN)
            val videoMediaItem = MediaItem.Builder()
                .setUri(videoUrl)
                .setMimeType(item.videoMimeType ?: "video/mp4")
                .build()
            val audioMediaItem = MediaItem.Builder()
                .setUri(audioUrl)
                .setMimeType(item.audioMimeType ?: "audio/mp4")
                .build()
            val videoSource = ProgressiveMediaSource.Factory(httpDataSourceFactory)
                .createMediaSource(videoMediaItem)
            val audioSource = ProgressiveMediaSource.Factory(httpDataSourceFactory)
                .createMediaSource(audioMediaItem)
            return MergingMediaSource(videoSource, audioSource)
        }

        SafeUrlPolicy.validateInitialUrl(uriStr, UrlTargetPolicy.PUBLIC_OR_LAN)
        val isDash = uriStr.substringBefore('?').endsWith(".mpd", ignoreCase = true) ||
            item.mimeType.equals("application/dash+xml", ignoreCase = true)
        return if (isDash) {
            DashMediaSource.Factory(httpDataSourceFactory).createMediaSource(item.toMediaItem())
        } else {
            DefaultMediaSourceFactory(httpDataSourceFactory).createMediaSource(item.toMediaItem())
        }
    }

    fun changeQuality(itemId: UUID, itemKind: String, newMaxBitrate: Long) {
        val currentPosition = player.currentPosition
        playbackPosition = currentPosition
        xrProcessPreferenceBridge.setPlayerMaxBitrate(newMaxBitrate)
        if (isMainProcess && xrProcessPreferenceBridge === XrProcessPreferenceBridge.NoOp) {
            appPreferences.setValue(appPreferences.playerMaxBitrate, newMaxBitrate)
        }
        // User made an explicit choice — wipe any adaptive-auto history so the
        // rolling rebuffer window starts fresh from this preset.
        effectiveAutoBitrate = newMaxBitrate
        recentRebufferMs.clear()
        autoDowngradeCooldownUntilMs = 0L
        initializePlayer(
            itemId = itemId,
            itemKind = itemKind,
            startFromBeginning = false,
            maxBitrate = newMaxBitrate
        )
    }

    fun changeSource(itemId: UUID, itemKind: String, newSourceIndex: Int) {
        val currentPosition = player.currentPosition
        playbackPosition = currentPosition
        initializePlayer(
            itemId = itemId,
            itemKind = itemKind,
            startFromBeginning = false,
            mediaSourceIndex = newSourceIndex,
            startPositionMs = currentPosition,
        )
    }

    /**
     * Switches the audio track by asking the server for a new stream.
     *
     * Required whenever the source is being transcoded: Jellyfin encodes only
     * ONE audio stream into the HLS playlist — the one named by
     * `AudioStreamIndex` in the PlaybackInfo request — so ExoPlayer's track
     * selector has nothing to switch *to*. The track has to be re-requested
     * from the server and playback rebuilt at the current position.
     *
     * For a direct-played source every audio track is present in the container,
     * and [switchToTrack] handles it locally without touching the network.
     */
    fun changeAudioStream(audioStreamIndex: Int) {
        if (splitAvAudioDisabled) {
            val stream = _uiState.value.currentMediaStreams.firstOrNull {
                it.type == org.jellyfin.sdk.model.api.MediaStreamType.AUDIO && it.index == audioStreamIndex
            }
            _uiState.update { it.copy(currentAudioStreamIndex = audioStreamIndex) }
            dev.jdtech.jellyfin.player.core.splitav.SplitAvTheaterBridge.emitClientEvent(
                dev.jdtech.jellyfin.player.core.splitav.TheaterClientEvent.AudioTrackChanged(
                    mediaStreamIndex = audioStreamIndex,
                    codec = stream?.codec,
                ),
            )
            Timber.i(
                "changeAudioStream routed to Theater Audio Split A/V: streamIndex=%d codec=%s",
                audioStreamIndex,
                stream?.codec,
            )
            return
        }
        reinitializeWithStreams(audioStreamIndex = audioStreamIndex)
    }

    /**
     * Switches the subtitle track server-side. Needed when the subtitle is
     * burned in or delivered by the transcode rather than carried by the
     * container. Pass [subtitlesDisabled] to turn subtitles off entirely.
     */
    fun changeSubtitleStream(subtitleStreamIndex: Int?, subtitlesDisabled: Boolean) {
        reinitializeWithStreams(
            subtitleStreamIndex = subtitleStreamIndex,
            subtitlesDisabled = subtitlesDisabled,
        )
    }

    /**
     * Re-requests the current item with a different server-side stream
     * selection, resuming where playback is now.
     *
     * Only the arguments actually supplied change; everything else carries the
     * selection the current playback was started with. Rebuilding from scratch
     * on every switch would be a way to lose the user's audio choice the moment
     * they touch subtitles.
     */
    private fun reinitializeWithStreams(
        audioStreamIndex: Int? = requestedAudioStreamIndex,
        subtitleStreamIndex: Int? = requestedSubtitleStreamIndex,
        subtitlesDisabled: Boolean = requestedSubtitlesDisabled,
    ) {
        val currentItem = currentPlayerItem() ?: return
        val currentPosition = player.currentPosition.coerceAtLeast(0L)
        playbackPosition = currentPosition
        // This is a fresh user-driven request, not a retry of the one that
        // failed, so the item gets its transcode-fallback attempt back.
        transcodeFallbackAttemptedItem = null
        initializePlayer(
            itemId = currentItem.itemId,
            itemKind = currentItemKind ?: "Movie",
            startFromBeginning = false,
            audioStreamIndex = audioStreamIndex,
            subtitleStreamIndex = subtitleStreamIndex,
            subtitlesDisabled = subtitlesDisabled,
            startPositionMs = currentPosition,
        )
    }

    fun initializeLocalPlayer(localMediaId: Long, startFromBeginning: Boolean) {
        if (isMainProcessLocked() || _forceClosed.value) return
        syncController.resetForNewItem()
        statsCollector.reset()
        activeMediaIdForSyncReset = "local-$localMediaId"
        player.removeListener(this)
        player.addListener(this)
        Timber.i(
            "initializeLocalPlayer mediaStoreId=%d startFromBeginning=%b currentPlayer=%s",
            localMediaId,
            startFromBeginning,
            player.javaClass.simpleName,
        )

        viewModelScope.launch {
            val startItem =
                try {
                    localMediaRepository.getVideo(localMediaId)?.let { item ->
                        PlayerItem(
                            name = item.name,
                            itemId = item.id,
                            mediaSourceId = "local-$localMediaId",
                            playbackPosition =
                                if (startFromBeginning) 0L else item.playbackPositionTicks / 10000L,
                            runtimeMs = (item.runtimeTicks / 10_000L).coerceAtLeast(0L),
                            mediaSourceUri = item.contentUri.toString(),
                            chapters = emptyList(),
                            people = emptyList(),
                            overview = item.overview,
                            backdropImageUri = null,
                            seriesName = null,
                            contentSource = PlayerContentSource.LOCAL,
                            localMediaId = localMediaId,
                        )
                    }
                } catch (e: Exception) {
                    Timber.e(e)
                    Toast.makeText(application, e.localizedMessage, Toast.LENGTH_LONG).show()
                    null
                }

            if (startItem == null) {
                Timber.e("No local start item, stopping player initialization")
                return@launch
            }

            Timber.i(
                "initializeLocalPlayer startItem id=%s uri=%s playbackPosition=%d",
                startItem.itemId,
                startItem.mediaSourceUri,
                startItem.playbackPosition,
            )

            items = mutableListOf(startItem)
            currentMediaItemIndex = 0
            _currentPlayerItemFlow.value = startItem

            val startPosition =
                if (playbackPosition == 0L) {
                    startItem.playbackPosition.takeIf { !startFromBeginning } ?: C.TIME_UNSET
                } else {
                    playbackPosition
                }

            player.setMediaItems(listOf(startItem.toMediaItem()), 0, startPosition)
            Timber.i("initializeLocalPlayer prepared startPosition=%d", startPosition)
            player.prepare()
            player.play()
        }
    }

    fun initializeUriPlayer(
        uri: Uri,
        title: String? = null,
        startFromBeginning: Boolean = false,
    ) {
        if (isMainProcessLocked() || _forceClosed.value) return
        syncController.resetForNewItem()
        statsCollector.reset()
        activeMediaIdForSyncReset = uri.toString()
        player.removeListener(this)
        player.addListener(this)
        Timber.i(
            "initializeUriPlayer uri=%s title=%s startFromBeginning=%b currentPlayer=%s",
            uri,
            title,
            startFromBeginning,
            player.javaClass.simpleName,
        )

        currentMediaUri = uri
        currentMediaTitle = title

        viewModelScope.launch {
            val displayName = title ?: VideoUriHelper.resolveDisplayName(application, uri)
            currentMediaTitle = displayName
            val itemUuid = UUID.nameUUIDFromBytes(uri.toString().toByteArray())

            // Attempt to resolve mediaStoreId if this is a MediaStore URI
            val mediaStoreId = runCatching {
                if (uri.authority == "media" || uri.toString().contains("video/media")) {
                    android.content.ContentUris.parseId(uri).takeIf { it > 0L }
                } else {
                    null
                }
            }.getOrNull()

            val savedState = mediaStoreId?.let { id ->
                runCatching { localMediaRepository.getVideo(id) }.getOrNull()
            }

            val startPosition = if (startFromBeginning) {
                0L
            } else {
                savedState?.playbackPositionTicks?.div(10000L) ?: 0L
            }

            val startItem = PlayerItem(
                name = displayName,
                itemId = itemUuid,
                mediaSourceId = "uri-$itemUuid",
                playbackPosition = startPosition,
                runtimeMs = savedState?.runtimeTicks?.div(10_000L)?.coerceAtLeast(0L) ?: 0L,
                mediaSourceUri = uri.toString(),
                chapters = emptyList(),
                people = emptyList(),
                overview = "",
                backdropImageUri = null,
                seriesName = null,
                contentSource = PlayerContentSource.LOCAL,
                localMediaId = mediaStoreId,
            )

            Timber.i(
                "initializeUriPlayer startItem id=%s uri=%s playbackPosition=%d",
                startItem.itemId,
                startItem.mediaSourceUri,
                startItem.playbackPosition,
            )

            items = mutableListOf(startItem)
            currentMediaItemIndex = 0
            _currentPlayerItemFlow.value = startItem

            val mediaPosition = if (playbackPosition == 0L) {
                startItem.playbackPosition.takeIf { !startFromBeginning } ?: C.TIME_UNSET
            } else {
                playbackPosition
            }

            player.setMediaItems(listOf(startItem.toMediaItem()), 0, mediaPosition)
            Timber.i("initializeUriPlayer prepared mediaPosition=%d", mediaPosition)
            player.prepare()
            player.play()
        }
    }

    /**
     * Phase 3 of the FCast feature: play an arbitrary external HTTP/HLS/DASH stream that did
     * **not** come from a Jellyfin item. Bypasses [JellyfinRepository] entirely — Media3 builds
     * its source from the URL + MIME hint we pass.
     *
     * Headers and DRM are intentionally not threaded through here; the cast surface that calls
     * this (FCast receiver, future Cast / share-sheet flows) deals in public LAN-or-internet URLs
     * where headers are rarely meaningful. Add them when a real flow demands it.
     */
    fun playExternalStream(
        url: String,
        container: String?,
        startPositionMs: Long = 0L,
        title: String? = null,
    ) {
        if (isMainProcessLocked() || _forceClosed.value) return
        syncController.resetForNewItem()
        statsCollector.reset()
        activeMediaIdForSyncReset = "fcast-external"
        player.removeListener(this)
        player.addListener(this)
        Timber.i("playExternalStream url=%s container=%s startMs=%d", url, container, startPositionMs)

        // Drop any prior item bookkeeping — external streams have no Jellyfin item / next-prev queue.
        items = mutableListOf()
        currentMediaItemIndex = 0
        _currentPlayerItemFlow.value = null
        currentMediaItemSegments = emptyList()

        val mediaId = "fcast-external"
        val builder = MediaItem.Builder()
            .setMediaId(mediaId)
            .setUri(url)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title ?: "External stream")
                    .build(),
            )
        when {
            container != null -> builder.setMimeType(container)
            url.contains(".m3u8", ignoreCase = true) ->
                builder.setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8)
            url.contains(".mpd", ignoreCase = true) ->
                builder.setMimeType(androidx.media3.common.MimeTypes.APPLICATION_MPD)
        }

        player.setMediaItem(builder.build(), startPositionMs.coerceAtLeast(0L))
        player.prepare()
        player.play()
    }

    fun initializeNetworkPlayer(networkVideoId: String, startFromBeginning: Boolean) {
        if (isMainProcessLocked() || _forceClosed.value) return
        syncController.resetForNewItem()
        statsCollector.reset()
        activeMediaIdForSyncReset = networkVideoId
        player.removeListener(this)
        player.addListener(this)
        Timber.i(
            "initializeNetworkPlayer networkVideoId=%s startFromBeginning=%b currentPlayer=%s",
            networkVideoId,
            startFromBeginning,
            player.javaClass.simpleName,
        )

        viewModelScope.launch {
            val startItem =
                try {
                    networkMediaRepository.getVideo(networkVideoId)?.let { item ->
                        val streamUrl = networkMediaRepository.getStreamUrl(networkVideoId) ?: ""
                        PlayerItem(
                            name = item.name,
                            itemId = item.id,
                            mediaSourceId = "network-$networkVideoId",
                            playbackPosition =
                                if (startFromBeginning) 0L else item.playbackPositionTicks / 10000L,
                            runtimeMs = (item.runtimeTicks / 10_000L).coerceAtLeast(0L),
                            mediaSourceUri = streamUrl,
                            chapters = emptyList(),
                            people = emptyList(),
                            overview = item.overview,
                            backdropImageUri = item.images.backdrop?.toString(),
                            seriesName = null,
                            contentSource = PlayerContentSource.NETWORK,
                            networkVideoId = networkVideoId,
                        )
                    }
                } catch (e: Exception) {
                    Timber.e(e)
                    Toast.makeText(application, e.localizedMessage, Toast.LENGTH_LONG).show()
                    null
                }

            if (startItem == null) {
                Timber.e("No network start item, stopping player initialization")
                return@launch
            }

            Timber.i(
                "initializeNetworkPlayer startItem id=%s uri=%s playbackPosition=%d",
                startItem.itemId,
                startItem.mediaSourceUri.substringBefore('?'),
                startItem.playbackPosition,
            )

            items = mutableListOf(startItem)
            currentMediaItemIndex = 0
            _currentPlayerItemFlow.value = startItem

            val startPosition =
                if (playbackPosition == 0L) {
                    startItem.playbackPosition.takeIf { !startFromBeginning } ?: C.TIME_UNSET
                } else {
                    playbackPosition
                }

            val mediaItem = startItem.toMediaItem()
            player.setMediaItem(mediaItem, startPosition)

            Timber.i("initializeNetworkPlayer prepared startPosition=%d", startPosition)
            player.prepare()
            player.play()
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun initializeLocalSyncGuest(
        item: PlayerItem,
        mediaSourceFactory: MediaSource.Factory?,
        startPositionMs: Long,
    ) {
        if (isMainProcessLocked() || _forceClosed.value) return
        cancelInFlightInitialization()
        syncController.resetForNewItem()
        statsCollector.reset()
        activeMediaIdForSyncReset = item.localSyncOpaqueId ?: item.itemId.toString()
        player.removeListener(this)
        player.addListener(this)

        items = mutableListOf(item)
        currentMediaItemIndex = 0
        _currentPlayerItemFlow.value = item
        currentMediaTitle = item.name
        currentMediaUri = Uri.parse(item.mediaSourceUri)
        boundSessionKey = null
        currentMediaItemSegments = emptyList()
        updateCurrentMediaSourceStreams(item.mediaStreams, null)
        _uiState.update {
            it.copy(
                currentItemTitle = item.name,
                currentItemId = item.itemId.toString(),
                currentItemKind = if (item.seriesName != null) "Episode" else "Movie",
                currentMediaSourceId = item.mediaSourceId,
                currentChapters = item.chapters,
                currentSeriesName = item.seriesName,
                currentSeasonNumber = item.parentIndexNumber,
                currentEpisodeNumber = item.indexNumber,
                currentOverview = item.overview,
                currentSegment = null,
                nextEpisode = null,
                playbackError = null,
                currentPlaybackInfoLabel = "Watch Together · Direct",
                currentTranscodeReason = null,
                fileLoaded = false,
            )
        }

        val mediaItem = item.toMediaItem()
        val safeStartPos = startPositionMs.coerceAtLeast(0L)
        val exo = player as? ExoPlayer
        if (exo != null && mediaSourceFactory != null) {
            exo.setMediaSource(mediaSourceFactory.createMediaSource(mediaItem), safeStartPos)
        } else {
            player.setMediaItem(mediaItem, safeStartPos)
        }
        player.playWhenReady = false
        player.prepare()
    }

    private fun PlayerItem.toMediaItem(): MediaItem {
        val streamUrl = mediaSourceUri
        val mediaSubtitles =
            externalSubtitles.map { externalSubtitle ->
                MediaItem.SubtitleConfiguration.Builder(externalSubtitle.uri)
                    .setLabel(
                        externalSubtitle.title.ifBlank { application.getString(R.string.external) }
                    )
                    .setMimeType(externalSubtitle.mimeType)
                    .setLanguage(externalSubtitle.language)
                    .build()
            }

        Timber.i(
            "Creating media item id=%s source=%s uri=%s subtitles=%d",
            itemId,
            contentSource,
            streamUrl,
            mediaSubtitles.size,
        )
        val preserveEmbeddedSubtitles =
            contentSource == PlayerContentSource.LOCAL_SYNC_GUEST ||
                (!streamUrl.startsWith("http://", ignoreCase = true) && !streamUrl.startsWith("https://", ignoreCase = true))
        val metadataBuilder = MediaMetadata.Builder().setTitle(name)
        if (preserveEmbeddedSubtitles) {
            metadataBuilder.setExtras(
                Bundle().apply {
                    putBoolean(
                        SideloadedSubtitleMediaSourceFactory.EXTRA_REPLACES_EMBEDDED_SUBTITLES,
                        false,
                    )
                },
            )
        }
        val builder = MediaItem.Builder()
            .setMediaId(itemId.toString())
            .setUri(streamUrl)
            .setMediaMetadata(metadataBuilder.build())
            .setSubtitleConfigurations(mediaSubtitles)
        val normalizedMimeType = when (mimeType?.lowercase()) {
            "hls", "application/x-mpegurl", "application/vnd.apple.mpegurl" -> androidx.media3.common.MimeTypes.APPLICATION_M3U8
            "dash", "application/dash+xml" -> androidx.media3.common.MimeTypes.APPLICATION_MPD
            else -> mimeType
        }

        if (streamUrl.contains(".m3u8", ignoreCase = true) || streamUrl.contains(".m3u", ignoreCase = true)) {
            builder.setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8)
        } else if (streamUrl.contains(".mpd", ignoreCase = true)) {
            builder.setMimeType(androidx.media3.common.MimeTypes.APPLICATION_MPD)
        } else if (normalizedMimeType != null) {
            builder.setMimeType(normalizedMimeType)
        }
        return builder.build()
    }

    private fun releasePlayer() {
        prepareForProcessTermination()
        pluginPlaybackCoordinator?.stopAndEndSession(viewModelScope)
        _uiState.update { it.copy(currentTrickplay = null) }
        playWhenReady = false
        playbackPosition = 0L
        currentMediaItemIndex = 0
        _currentPlayerItemFlow.value = null
        player.removeListener(this)
        player.release()
    }

    fun updatePlaybackProgress() {
        if (_forceClosed.value || isMainProcessLocked() || terminationPrepared.get()) return
        Timber.d("Updating playback progress")
        viewModelScope.launch(Dispatchers.Main) {
            if (_forceClosed.value || isMainProcessLocked() || terminationPrepared.get()) return@launch
            if (player.playbackState == Player.STATE_ENDED) return@launch
            val snapshot = capturePlaybackSnapshotInternal()
            if (snapshot?.stopReported == true) return@launch
            savedStateHandle["position"] = player.currentPosition
            currentPlayerItem()?.let { currentItem ->
                try {
                    when (currentItem.contentSource) {
                        PlayerContentSource.JELLYFIN -> {
                            if (!isAuthenticatedSessionValidForWrites()) return@let
                            val itemId = UUID.fromString(player.currentMediaItem?.mediaId ?: return@let)
                            val volumePercent = Math.round(player.volume * 100f).coerceIn(0, 100)
                            val isMuted = player.volume <= 0.001f
                            repository.postPlaybackProgress(
                                itemId = itemId,
                                positionTicks = player.currentPosition.times(10000),
                                isPaused = !player.isPlaying,
                                volumeLevel = volumePercent,
                                isMuted = isMuted,
                            )
                        }
                        PlayerContentSource.LOCAL -> {
                            currentItem.localMediaId?.let { localMediaId ->
                                localMediaRepository.updatePlaybackState(
                                    mediaStoreId = localMediaId,
                                    positionMs = player.currentPosition,
                                    durationMs = player.duration.coerceAtLeast(0L),
                                )
                            }
                        }
                        PlayerContentSource.NETWORK -> {
                            currentItem.networkVideoId?.let { videoId ->
                                networkMediaRepository.updatePlaybackState(
                                    videoId = videoId,
                                    positionMs = player.currentPosition,
                                    durationMs = player.duration.coerceAtLeast(0L),
                                )
                            }
                        }
                        PlayerContentSource.UNIVERSAL,
                        PlayerContentSource.LOCAL_SYNC_GUEST -> {
                            // Ephemeral sources never persist watch progress
                        }
                    }
                } catch (e: Exception) {
                    Timber.e(e)
                }
            }
        }
    }

    fun updateCurrentSegment() {
        viewModelScope.launch(Dispatchers.Main) {
            capturePlaybackSnapshot()
            if (currentMediaItemSegments.isEmpty()) {
                return@launch
            }

            val milliSeconds = player.currentPosition

            // Once the playhead enters an OUTRO segment, mark the item as watched even
            // if the user closes the player before the >90% threshold.
            if (currentMediaItemSegments.any { segment ->
                    segment.type == SpatialFinSegmentType.OUTRO &&
                        milliSeconds in segment.startTicks..<segment.endTicks
                }
            ) {
                markCurrentItemPlayedOnOutro()
            }

            // Get current segment, - 100 milliseconds to avoid showing button after segment ends
            val currentSegment =
                currentMediaItemSegments.find { segment ->
                    milliSeconds in segment.startTicks..<(segment.endTicks - 100L)
                }

            if (currentSegment == null) {
                // Remove button if not pressed and there is no current segment
                if (_uiState.value.currentSegment != null) {
                    _uiState.update { it.copy(currentSegment = null) }
                }
                return@launch
            }

            Timber.tag("SegmentInfo").d("currentSegment: %s", currentSegment)

            if (
                !isLocalSyncActive &&
                    segmentsAutoSkip &&
                    segmentsAutoSkipTypes.contains(currentSegment.type.toString()) &&
                    segmentsAutoSkipMode == Constants.PlayerMediaSegmentsAutoSkip.ALWAYS
            ) {
                // Auto Skip segment
                skipSegment(currentSegment)
            } else if (segmentsSkipButtonTypes.contains(currentSegment.type.toString())) {
                // Skip Button segment
                _uiState.update {
                    it.copy(
                        currentSegment = currentSegment,
                        currentSkipButtonStringRes = getSkipButtonTextStringId(currentSegment),
                    )
                }
            } else {
                _uiState.update { it.copy(currentSegment = null) }
            }
        }
    }

    private fun markCurrentItemPlayedOnOutro() {
        val item = currentPlayerItem() ?: return
        if (item.contentSource != PlayerContentSource.JELLYFIN) return
        if (!isAuthenticatedSessionValidForWrites()) return
        if (!sessionMarkedPlayedItemIds.add(item.itemId)) return
        viewModelScope.launch {
            try {
                repository.markAsPlayed(item.itemId)
                Timber.i("Marked %s as played (entered outro segment)", item.itemId)
            } catch (e: Exception) {
                Timber.w(e, "markAsPlayed on outro failed for %s", item.itemId)
                sessionMarkedPlayedItemIds.remove(item.itemId)
            }
        }
    }

    fun skipActiveSegmentForVoice(vararg preferredNames: String): SpatialFinSegment? {
        val currentPositionMs = player.currentPosition
        val activeSegment = currentMediaItemSegments.firstOrNull { segment ->
            currentPositionMs in segment.startTicks..<(segment.endTicks - 100L)
        }
        if (activeSegment == null) {
            Timber.i(
                "VOICE: no active segment at posMs=%d availableSegments=%s",
                currentPositionMs,
                currentMediaItemSegments.joinToString { "${it.type}:${it.startTicks}-${it.endTicks}" },
            )
            return null
        }

        val normalizedRequestedNames = preferredNames.map { it.lowercase() }
        val matchesRequestedType =
            normalizedRequestedNames.isEmpty() ||
                normalizedRequestedNames.any { preferredName ->
                    activeSegment.type.matchesVoiceSegmentName(preferredName)
                }

        if (!matchesRequestedType) {
            Timber.i(
                "VOICE: active segment type=%s did not match requested=%s posMs=%d",
                activeSegment.type,
                normalizedRequestedNames,
                currentPositionMs,
            )
            return null
        }

        Timber.i(
            "VOICE: skipping segment type=%s rangeMs=%d-%d requested=%s",
            activeSegment.type,
            activeSegment.startTicks,
            activeSegment.endTicks,
            normalizedRequestedNames,
        )
        skipSegment(activeSegment)
        return activeSegment
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        Timber.d("Playing MediaItem: ${mediaItem?.mediaId}")
        val newMediaId = mediaItem?.mediaId
        // Defense-in-depth: if playback transitioned to a different media item without an
        // explicit stop report (e.g. an automatic transition when pauseAtEndOfMediaItems is off
        // or a direct playlist jump), report the previous item stopped now. Ignore `newMediaId == null`
        // (emitted during `clearMediaItems()` on quality/subtitle reloads of the same item).
        val previousSnapshot = activePlaybackSnapshot
        if (newMediaId != null && previousSnapshot != null && previousSnapshot.mediaId != newMediaId) {
            if (!previousSnapshot.stopReported) {
                reportPlaybackStoppedForSnapshot(
                    snapshot = previousSnapshot,
                    reachedEnd = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO,
                )
            }
            activePlaybackSnapshot = null
        }
        if (newMediaId != null) {
            val newItem = items.firstOrNull { it.itemId.toString() == newMediaId }
            if (newItem != null) {
                _currentPlayerItemFlow.value = newItem
            }
            if (newItem != null && activePlaybackSnapshot?.mediaId != newMediaId) {
                val rawDur = player.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L
                activePlaybackSnapshot = ActivePlaybackSnapshot(
                    mediaId = newMediaId,
                    item = newItem,
                    lastPositionMs = player.currentPosition.coerceAtLeast(0L),
                    lastDurationMs = if (rawDur > 0L) rawDur else newItem.runtimeMs.coerceAtLeast(0L),
                )
            }
        }
        if (newMediaId != null && newMediaId != activeMediaIdForSyncReset) {
            syncController.resetForNewItem()
            statsCollector.reset()
            activeMediaIdForSyncReset = newMediaId
        }
        clearAssistantSubtitleHistory()
        pendingAutoAdvanceMediaId = null
        savedStateHandle["mediaItemIndex"] = player.currentMediaItemIndex
        viewModelScope.launch {
            try {
                (items.firstOrNull { it.itemId.toString() == player.currentMediaItem?.mediaId }
                    ?: items.getOrNull(player.currentMediaItemIndex))
                    ?.let { item ->
                        val itemTitle =
                            if (item.parentIndexNumber != null && item.indexNumber != null) {
                                if (item.indexNumberEnd == null) {
                                    "S${item.parentIndexNumber}:E${item.indexNumber} - ${item.name}"
                                } else {
                                    "S${item.parentIndexNumber}:E${item.indexNumber}-${item.indexNumberEnd} - ${item.name}"
                                }
                            } else {
                                item.name
                            }
                        _uiState.update {
                            it.copy(
                                currentItemTitle = itemTitle,
                                currentItemId = item.itemId.toString(),
                                currentItemKind = currentItemKind,
                                currentItemLogoUri = item.logoImageUri,
                                currentMediaSourceId = item.mediaSourceId,
                                currentSegment = null,
                                currentChapters = item.chapters,
                                currentPeople = item.people,
                                currentOverview = item.overview,
                                currentGenres = item.genres,
                                currentRatings = item.ratings,
                                currentSeriesName = item.seriesName,
                                currentSeasonNumber = item.parentIndexNumber,
                                currentEpisodeNumber = item.indexNumber,
                                currentProductionYear = item.productionYear,
                                currentOfficialRating = item.officialRating,
                                storySoFarContext = playlistManager.getStorySoFarContext(),
                                fileLoaded = false,
                            )
                        }

                        if (splitAvAudioDisabled && (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)) {
                            player.pause()
                            dev.jdtech.jellyfin.player.core.splitav.SplitAvTheaterBridge.emitClientEvent(
                                dev.jdtech.jellyfin.player.core.splitav.TheaterClientEvent.MediaItemChanged(
                                    itemId = item.itemId.toString(),
                                    mediaSourceId = item.mediaSourceId,
                                    audioStreamIndex = item.audioStreamIndex ?: 0,
                                ),
                            )
                        }

                        if (!isOfflineLocalPlayback && !splitAvAudioDisabled) {
                            syncPlay.ensureRemotePlaybackSessionReady()
                        }

                        if (item.contentSource == PlayerContentSource.JELLYFIN) {
                            if (item.mediaStreams.isNotEmpty()) {
                                updateCurrentMediaSourceStreams(item.mediaStreams, item.audioStreamIndex)
                            }
                            if (!isOfflineLocalPlayback) {
                                val activeSource = repository
                                    .getMediaSources(
                                        itemId = item.itemId,
                                        includePath = true,
                                        audioStreamIndex = item.audioStreamIndex,
                                        subtitleStreamIndex = item.subtitleStreamIndex,
                                        mediaSourceId = item.mediaSourceId,
                                    )
                                    .firstOrNull { source -> source.id == item.mediaSourceId }
                                if (activeSource?.mediaStreams?.isNotEmpty() == true) {
                                    updateCurrentMediaSourceStreams(
                                        activeSource.mediaStreams,
                                        item.audioStreamIndex ?: activeSource.defaultAudioStreamIndex,
                                    )
                                }
                                val (playbackInfoLabel, transcodeReason) = buildPlaybackInfo(activeSource)
                                _uiState.update {
                                    it.copy(
                                        currentPlaybackInfoLabel = playbackInfoLabel,
                                        currentTranscodeReason = transcodeReason,
                                    )
                                }
                                if (isAuthenticatedSessionValidForWrites()) {
                                    repository.postPlaybackStart(item.itemId)
                                }
                            } else {
                                _uiState.update {
                                    it.copy(
                                        currentPlaybackInfoLabel = null,
                                        currentTranscodeReason = null,
                                    )
                                }
                            }

                            getSegments(item)

                            if (appPreferences.getValue(appPreferences.playerTrickplay)) {
                                getTrickplay(item)
                            }
                        } else if (item.contentSource == PlayerContentSource.LOCAL_SYNC_GUEST) {
                            updateCurrentMediaSourceStreams(item.mediaStreams, null)
                            _uiState.update {
                                it.copy(
                                    currentPlaybackInfoLabel = "Watch Together · Direct",
                                    currentTranscodeReason = null,
                                )
                            }
                        } else {
                            getSegments(item)
                            updateCurrentMediaSourceStreams(emptyList(), null)
                            _uiState.update {
                                it.copy(
                                    currentPlaybackInfoLabel = null,
                                    currentTranscodeReason = null,
                                )
                            }
                        }

                        if (item.contentSource == PlayerContentSource.JELLYFIN) {
                            playlistManager.setCurrentMediaItemIndex(item.itemId)
                        }

                        if (syncPlay.isActive() && !isOfflineLocalPlayback) {
                            syncPlay.currentPlaylistItemId = item.playlistItemId
                            _uiState.update {
                                it.copy(nextEpisode = items.getOrNull(player.currentMediaItemIndex + 1))
                            }
                        } else if (item.contentSource == PlayerContentSource.JELLYFIN) {
                            val bound = boundSessionKey
                            val rawNext = playlistManager.getNextPlayerItem()
                            val nextItem =
                                if (bound?.isOfflineLocal == true) {
                                    rawNext?.takeIf { isVerifiedLocalDownloadForServer(it, bound.serverId) }
                                } else {
                                    rawNext
                                }
                            _uiState.update { it.copy(nextEpisode = nextItem) }
                            if (nextItem != null) {
                                val queueIndex =
                                    items.indexOfFirst { queuedItem -> queuedItem.itemId == item.itemId }
                                        .takeIf { it >= 0 } ?: player.currentMediaItemIndex.coerceAtLeast(0)
                                if (items.none { it.itemId == nextItem.itemId }) {
                                    items.add((queueIndex + 1).coerceAtMost(items.size), nextItem)
                                }
                                val alreadyQueued = (0 until player.mediaItemCount).any {
                                    player.getMediaItemAt(it).mediaId == nextItem.itemId.toString()
                                }
                                if (!alreadyQueued) {
                                    player.addMediaItem(
                                        (player.currentMediaItemIndex + 1).coerceAtMost(player.mediaItemCount),
                                        nextItem.toMediaItem(),
                                    )
                                }
                            }

                            val rawPrev = playlistManager.getPreviousPlayerItem()
                            val previousItem =
                                if (bound?.isOfflineLocal == true) {
                                    rawPrev?.takeIf { isVerifiedLocalDownloadForServer(it, bound.serverId) }
                                } else {
                                    rawPrev
                                }
                            if (previousItem != null) {
                                // Re-query again after second suspend.
                                val queueIndex =
                                    items.indexOfFirst { queuedItem -> queuedItem.itemId == item.itemId }
                                        .takeIf { it >= 0 } ?: player.currentMediaItemIndex.coerceAtLeast(0)
                                if (items.none { it.itemId == previousItem.itemId }) {
                                    items.add(queueIndex.coerceAtMost(items.size), previousItem)
                                }
                                val alreadyQueued = (0 until player.mediaItemCount).any {
                                    player.getMediaItemAt(it).mediaId == previousItem.itemId.toString()
                                }
                                if (!alreadyQueued) {
                                    player.addMediaItem(
                                        player.currentMediaItemIndex.coerceAtMost(player.mediaItemCount),
                                        previousItem.toMediaItem(),
                                    )
                                }
                            }

                            Timber.i(
                                "Queue around current item current=%s prevAdded=%b nextAdded=%b playerIndex=%d queue=%s",
                                item.itemId,
                                previousItem != null,
                                nextItem != null,
                                player.currentMediaItemIndex,
                                playerQueueDebugString(),
                            )
                        } else {
                            _uiState.update { it.copy(nextEpisode = null) }
                        }

                        trackSelector.resetAutoSelection()
                        trackSelector.applySmart()
                        Timber.tag("PlayerItems").d(items.map { it.indexNumber }.toString())
                    }
            } catch (e: Exception) {
                Timber.e(e)
            }
        }
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        // Report playback stopped for current item and transition to the next one
        if (
            !_forceClosed.value &&
            !isMainProcessLocked() &&
            !playWhenReady &&
                reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM &&
                (player.playbackState == ExoPlayer.STATE_READY || player.playbackState == ExoPlayer.STATE_ENDED)
        ) {
            // Capture and report stop synchronously before advancing or cancelling viewModelScope.
            reportPlaybackStoppedForCurrent(reachedEnd = true)

            if (isLocalSyncActive || currentPlayerItem()?.contentSource?.exitsOnMediaEnd == false) {
                localSyncCoordinator?.onItemEnded()
                return
            }

            val isEndedState = player.playbackState == ExoPlayer.STATE_ENDED
            viewModelScope.launch {
                if (syncPlay.isActive() && !syncPlay.shouldSuppressEvents() && isAuthenticatedSessionValidForWrites()) {
                    val playlistItemId = syncPlay.currentPlaylistItemId
                    if (playlistItemId != null && player.hasNextMediaItem()) {
                        runCatching { repository.nextSyncPlayItem(playlistItemId) }
                            .onFailure { Timber.w(it, "Failed to request next SyncPlay item") }
                    } else {
                        runCatching { repository.stopSyncPlay() }
                            .onFailure { Timber.w(it, "Failed to stop SyncPlay at queue end") }
                    }
                } else if (player.hasNextMediaItem()) {
                    player.seekToNextMediaItem()
                    player.play()
                } else if (_uiState.value.nextEpisode != null) {
                    skipToNextItem()
                } else if (!isEndedState) {
                    // Last item in queue paused at end by setPauseAtEndOfMediaItems(true):
                    // exit cleanly instead of freezing on the final frame.
                    eventsChannel.trySend(PlayerEvents.NavigateBack)
                }
            }
        }
    }

    override fun onPositionDiscontinuity(
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int,
    ) {
        if (reason == Player.DISCONTINUITY_REASON_SEEK) {
            clearAssistantSubtitleHistory()
            val snapshot = activePlaybackSnapshot
            if (snapshot != null && newPosition.mediaItem?.mediaId == snapshot.mediaId) {
                val posMs = newPosition.positionMs.coerceAtLeast(0L)
                snapshot.lastPositionMs = posMs
                if (snapshot.stopReported &&
                    player.playbackState != Player.STATE_ENDED &&
                    (snapshot.lastDurationMs <= 0L || posMs < (snapshot.lastDurationMs * 0.9).toLong())
                ) {
                    snapshot.stopReported = false
                }
            }
        }
        if (
            !syncPlay.isActive() ||
                syncPlay.shouldSuppressEvents() ||
                reason != Player.DISCONTINUITY_REASON_SEEK
        ) {
            return
        }

        viewModelScope.launch {
            runCatching { repository.seekSyncPlay(player.currentPosition.coerceAtLeast(0L) * 10_000L) }
                .onFailure { Timber.w(it, "Failed to push SyncPlay seek") }
        }
    }

    override fun onPlaybackStateChanged(state: Int) {
        var stateString = "UNKNOWN_STATE             -"
        when (state) {
            ExoPlayer.STATE_IDLE -> {
                stateString = "ExoPlayer.STATE_IDLE      -"
            }
            ExoPlayer.STATE_BUFFERING -> {
                stateString = "ExoPlayer.STATE_BUFFERING -"
                // Only count as a rebuffer if we were mid-playback (READY → BUFFERING);
                // the initial load transitions IDLE/BUFFERING → READY and shouldn't count.
                if (lastPlaybackState == ExoPlayer.STATE_READY && playWhenReady) {
                    onRebufferObserved()
                }
            }
            ExoPlayer.STATE_READY -> {
                stateString = "ExoPlayer.STATE_READY     -"
                _uiState.update { it.copy(fileLoaded = true) }
                startupWatchdogJob?.cancel()
                startupWatchdogJob = null
                capturePlaybackSnapshot()
                refreshChapterSegmentsIfNeeded()
            }
            ExoPlayer.STATE_ENDED -> {
                stateString = "ExoPlayer.STATE_ENDED     -"
                // Always report playback stopped & completed immediately on natural EOF
                // (deduplicated with onPlayWhenReadyChanged and prepareForProcessTermination).
                reportPlaybackStoppedForCurrent(reachedEnd = true)

                if (isLocalSyncActive || currentPlayerItem()?.contentSource?.exitsOnMediaEnd == false) {
                    localSyncCoordinator?.onItemEnded()
                } else {
                    val currentMediaId = player.currentMediaItem?.mediaId
                    val nextEpisode = _uiState.value.nextEpisode
                    val shouldAutoAdvance =
                        if (syncPlay.isActive()) {
                            syncPlay.currentPlaylistItemId != null && nextEpisode != null
                        } else {
                            player.hasNextMediaItem() || nextEpisode != null
                        }

                    if (shouldAutoAdvance && pendingAutoAdvanceMediaId != currentMediaId) {
                        pendingAutoAdvanceMediaId = currentMediaId
                        Timber.i(
                            "Playback ended; auto advancing current=%s hasNextMediaItem=%b nextEpisode=%s queue=%s",
                            currentMediaId,
                            player.hasNextMediaItem(),
                            nextEpisode?.itemId,
                            playerQueueDebugString(),
                        )
                        skipToNextItem()
                    } else if (!shouldAutoAdvance) {
                        pendingAutoAdvanceMediaId = null
                        Timber.i(
                            "Playback ended with no next item; navigating back current=%s queue=%s",
                            currentMediaId,
                            playerQueueDebugString(),
                        )
                        eventsChannel.trySend(PlayerEvents.NavigateBack)
                    }
                }
            }
        }
        lastPlaybackState = state
        localSyncCoordinator?.notifyPlaybackStateChanged(state)
        Timber.d(
            "Changed player state to %s playWhenReady=%b isPlaying=%b posMs=%d mediaId=%s error=%s",
            stateString,
            player.playWhenReady,
            player.isPlaying,
            player.currentPosition,
            player.currentMediaItem?.mediaId,
            player.playerError?.errorCodeName,
        )
    }

    /**
     * Records a mid-playback BUFFERING transition and, when the user is on the
     * "Auto" quality preset, steps the streaming cap down one preset if three
     * rebuffers have occurred within the last 60 seconds. A 30-second cooldown
     * after each downgrade prevents a cascade while the new, lower-bitrate
     * stream is re-buffering itself.
     */
    private fun onRebufferObserved() {
        val nowMs = SystemClock.elapsedRealtime()
        // Trim to 60s rolling window
        while (recentRebufferMs.isNotEmpty() && nowMs - recentRebufferMs.first() > 60_000L) {
            recentRebufferMs.removeFirst()
        }
        recentRebufferMs.addLast(nowMs)

        if (!isAdaptiveAutoEligible(nowMs)) return
        if (recentRebufferMs.size < 3) return
        triggerAutoDowngrade(reason = "rebuffer-storm")
    }

    private fun isAdaptiveAutoEligible(nowMs: Long): Boolean {
        if (appPreferences.getValue(appPreferences.playerForceDirectPlay)) return false
        val configuredMaxBitrate = xrProcessPreferenceBridge.getPlayerMaxBitrate() ?: appPreferences.getValue(appPreferences.playerMaxBitrate)
        if (configuredMaxBitrate != 0L) return false
        if (nowMs < autoDowngradeCooldownUntilMs) return false
        return true
    }

    private fun triggerAutoDowngrade(reason: String) {
        if (_uiState.value.currentItemKind == "Universal") {
            Timber.i("Universal item stalled: %s. Skipping auto-downgrade.", reason)
            return
        }
        val nowMs = SystemClock.elapsedRealtime()
        val next = nextLowerAutoStep(effectiveAutoBitrate) ?: return
        effectiveAutoBitrate = next
        autoDowngradeCooldownUntilMs = nowMs + 30_000L
        recentRebufferMs.clear()

        val currentItemId = _uiState.value.currentItemId?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: return
        val currentItemKind = _uiState.value.currentItemKind ?: return

        val newOption = QualityOption.fromBps(next)
        val friendly = application.getString(newOption.labelRes)
        Timber.i("Adaptive auto: downgrading to %s (%d bps) reason=%s", friendly, next, reason)
        Toast.makeText(
            application,
            application.getString(R.string.quality_auto_downgraded, friendly),
            Toast.LENGTH_SHORT,
        ).show()

        playbackPosition = player.currentPosition
        initializePlayer(
            itemId = currentItemId,
            itemKind = currentItemKind,
            startFromBeginning = false,
            maxBitrate = next,
        )
    }

    /**
     * Watchdog that fires when a session never reaches STATE_READY in time —
     * typically because the selected preset is bigger than the network can
     * sustain, so ExoPlayer sits in BUFFERING indefinitely. 45s for the first
     * attempt (accommodates server-side HLS transcode startup), 25s on retries
     * since the transcoder pipeline is already warm.
     */
    private fun armStartupWatchdog() {
        startupWatchdogJob?.cancel()
        val nowMs = SystemClock.elapsedRealtime()
        if (!isAdaptiveAutoEligible(nowMs)) return
        val firstAttempt = effectiveAutoBitrate == 0L && recentRebufferMs.isEmpty()
        val timeoutMs = if (firstAttempt) 45_000L else 25_000L
        startupWatchdogJob = viewModelScope.launch {
            kotlinx.coroutines.delay(timeoutMs)
            if (lastPlaybackState != Player.STATE_READY && player.playWhenReady) {
                triggerAutoDowngrade(reason = "startup-stall-${timeoutMs}ms")
            }
        }
    }

    /**
     * The first rebuffer in Auto caps at 4K (40 Mbps) regardless of source —
     * that's already tight enough for most networks. Subsequent rebuffers walk
     * the QualityOption ladder downward one step at a time.
     */
    private fun nextLowerAutoStep(current: Long): Long? = when {
        current == 0L -> QualityOption.UHD.bps
        current > QualityOption.UHD.bps -> QualityOption.UHD.bps
        current > QualityOption.FHD.bps -> QualityOption.FHD.bps
        current > QualityOption.HD.bps -> QualityOption.HD.bps
        current > QualityOption.SD.bps -> QualityOption.SD.bps
        current > QualityOption.LOW.bps -> QualityOption.LOW.bps
        else -> null
    }

    override fun onPlayerError(error: PlaybackException) {
        startupWatchdogJob?.cancel()
        startupWatchdogJob = null
        Timber.e(
            error,
            "Player error code=%s name=%s mediaId=%s posMs=%d",
            error.errorCode,
            error.errorCodeName,
            player.currentMediaItem?.mediaId,
            player.currentPosition,
        )

        val causeChain = generateSequence<Throwable>(error) { it.cause }
        if (causeChain.any { it is UsbDetachedIOException }) {
            _uiState.update {
                it.copy(
                    playbackError = PlaybackError(
                        message = "USB drive disconnected",
                        detail = "USB_DETACHED",
                        canTranscodeOffline = false,
                    ),
                )
            }
            return
        }
        if (causeChain.any { it is UsbVolumeLockedIOException }) {
            _uiState.update {
                it.copy(
                    playbackError = PlaybackError(
                        message = "Unlock SpatialFin to continue playback",
                        detail = "USB_LOCKED",
                        canTranscodeOffline = false,
                    ),
                )
            }
            return
        }

        val currentItem = currentPlayerItem()
        if (currentItemKind == "Universal" && pluginPlaybackCoordinator != null) {
            val coordinator = pluginPlaybackCoordinator!!
            val resumePos = player.currentPosition.coerceAtLeast(0L)
            val wasPlaying = player.playWhenReady
            viewModelScope.launch {
                when (val recovery = coordinator.maybeRecoverFromError(error, lastUniversalActiveLibass)) {
                    is PluginPlaybackCoordinator.ErrorRecoveryResult.RebuildAndSeek -> {
                        val exoPlayer = player as? ExoPlayer
                        if (exoPlayer != null) {
                            Timber.i("Recovered universal playback via %s at %d ms", recovery.reason, resumePos)
                            exoPlayer.setMediaSource(recovery.builtSource.mediaSource, resumePos)
                            exoPlayer.prepare()
                            exoPlayer.playWhenReady = wasPlaying
                            _uiState.update { it.copy(playbackError = null) }
                            return@launch
                        }
                    }
                    PluginPlaybackCoordinator.ErrorRecoveryResult.NotHandled -> Unit
                }
                val httpErr = generateSequence<Throwable>(error) { it.cause }
                    .filterIsInstance<androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException>()
                    .firstOrNull()
                val messageRes = playbackErrorMessageRes(error.errorCode)
                val message = when {
                    httpErr != null && (httpErr.responseCode == 404 || httpErr.responseCode == 410) ->
                        "Stream unavailable (HTTP ${httpErr.responseCode}). This broadcast may have ended or been removed."
                    httpErr != null ->
                        "Stream error (HTTP ${httpErr.responseCode})."
                    messageRes == R.string.player_error_generic ->
                        application.getString(messageRes, error.errorCodeName)
                    else ->
                        application.getString(messageRes)
                }
                _uiState.update {
                    it.copy(
                        playbackError = PlaybackError(
                            message = message,
                            detail = httpErr?.let { e -> "HTTP_${e.responseCode}" } ?: error.errorCodeName,
                            canTranscodeOffline = false,
                        ),
                    )
                }
            }
            return
        }
        val currentItemId = _uiState.value.currentItemId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        val currentItemKind = _uiState.value.currentItemKind
        // An AudioTrack that won't open or won't accept writes is the signature failure of a
        // bad passthrough chain: the route claimed it could take AC-3/DTS, the AVR or the HDMI
        // link in between disagreed, and the result is a dead player rather than a wrong-codec
        // error. Latch passthrough off for the rest of the process so the retry below asks the
        // server for something the local decoder can handle, and so every later player in this
        // process builds a PCM-only sink.
        val isAudioTrackError = when (error.errorCode) {
            PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED -> true
            else -> false
        }
        if (isAudioTrackError && !AudioPassthroughDetector.isDisabledForSession()) {
            AudioPassthroughDetector.disableForSession()
        }
        val isContainerError = when (error.errorCode) {
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED -> true
            else -> false
        }
        val isDecodeOrFormatError = isAudioTrackError || isContainerError || when (error.errorCode) {
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DECODING_FAILED -> true
            else -> false
        }
        val isTransientIoError = error.errorCode in
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED..PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE
        if (isLocalSyncGuest && isTransientIoError) {
            Timber.w("LocalSyncPlay: suppressing blocking error modal for transient Guest IO error=%s", error.errorCodeName)
            return
        }
        if (isLocalSyncGuest && isDecodeOrFormatError) {
            localSyncCoordinator?.onDecoderUnsupported(error.errorCodeName)
        }
        if (!isLocalSyncGuest &&
            isDecodeOrFormatError &&
            triggerTranscodeFallback(
                reason = "decode/format error code=${error.errorCode} (${error.errorCodeName})",
                isAudioTrackError = isAudioTrackError,
                isContainerError = isContainerError,
            )
        ) {
            return
        }

        val candidateLocalUri = currentMediaUri?.toString() ?: currentItem?.mediaSourceUri
        val isLocalFileOrContentUri =
            candidateLocalUri != null &&
                (candidateLocalUri.startsWith("content://", ignoreCase = true) ||
                    candidateLocalUri.startsWith("file://", ignoreCase = true) ||
                    candidateLocalUri.startsWith("/"))
        val isLocalOrOfflineSource =
            isLocalFileOrContentUri && !isEncryptedLocalUri(candidateLocalUri)
        val canTranscodeOffline = !isLocalSyncGuest && isDecodeOrFormatError && isLocalOrOfflineSource

        // Surface the failure instead of swallowing it into the log: without this
        // an undecodable stream (8K on a 4K decoder, an unsupported codec, a dead
        // source) just leaves a silent black screen with the Play icon stuck on.
        val messageRes = playbackErrorMessageRes(error.errorCode)
        val message = if (messageRes == R.string.player_error_generic) {
            application.getString(messageRes, error.errorCodeName)
        } else {
            application.getString(messageRes)
        }
        _uiState.update {
            it.copy(
                playbackError = PlaybackError(
                    message = message,
                    detail = error.errorCodeName,
                    canTranscodeOffline = canTranscodeOffline,
                )
            )
        }
    }

    /**
     * Converts the current offline/local media item to universal H.264/AAC MP4 on-device
     * using [OnDeviceTranscoder], enabling smooth offline playback in airplane mode.
     */
    fun transcodeCurrentItemForOffline() {
        val currentItem = currentPlayerItem()
        val mediaUri = currentMediaUri
            ?: currentItem?.mediaSourceUri?.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
            ?: return

        val title = currentItem?.name ?: currentMediaTitle ?: "video"
        Timber.i("Starting on-device offline transcode for %s (%s)", mediaUri, title)
        _uiState.update { it.copy(playbackError = null) }

        onDeviceTranscoder.startTranscode(
            inputUri = mediaUri,
            title = title,
            onComplete = { outputFile ->
                if (_forceClosed.value || isMainProcessLocked()) {
                    runCatching { outputFile.delete() }
                    return@startTranscode
                }
                Timber.i("On-device transcode completed: %s, initializing playback", outputFile.absolutePath)
                initializeUriPlayer(
                    uri = Uri.fromFile(outputFile),
                    title = title,
                    startFromBeginning = false,
                )
            },
            onError = { error ->
                Timber.e(error, "On-device transcode failed")
                _uiState.update {
                    it.copy(
                        playbackError = PlaybackError(
                            message = application.getString(R.string.player_error_generic, error.localizedMessage ?: "Transcoding failed"),
                            detail = "ON_DEVICE_TRANSCODE_FAILED",
                            canTranscodeOffline = false,
                        )
                    )
                }
            }
        )
    }

    fun cancelOnDeviceTranscode() {
        onDeviceTranscoder.cancel()
    }

    private fun triggerTranscodeFallback(
        reason: String,
        isAudioTrackError: Boolean = false,
        isContainerError: Boolean = false,
    ): Boolean {
        val currentItem = currentPlayerItem()
        val currentItemId = _uiState.value.currentItemId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        val currentItemKind = _uiState.value.currentItemKind
        if (
            currentItemId != null &&
            currentItem?.contentSource == dev.jdtech.jellyfin.player.core.domain.models.PlayerContentSource.JELLYFIN &&
            transcodeFallbackAttemptedItem != currentItemId
        ) {
            transcodeFallbackAttemptedItem = currentItemId
            val resumePos = player.currentPosition.coerceAtLeast(0L)
            Timber.w(
                "Triggering automatic transcode fallback (%s) on %s at %d ms",
                reason,
                currentItemId,
                resumePos,
            )
            Toast.makeText(
                application,
                if (isAudioTrackError) {
                    R.string.player_error_passthrough_fallback
                } else {
                    R.string.player_error_transcoding_fallback
                },
                Toast.LENGTH_SHORT,
            ).show()
            initializePlayer(
                itemId = currentItemId,
                itemKind = currentItemKind ?: "Movie",
                startFromBeginning = false,
                // An audio-track failure or unsupported container (e.g. Blu-ray .m2ts) says nothing
                // about video decoder capability: keep full bitrate so Jellyfin remuxes with
                // `-codec:v:0 copy` instead of downscaling 4K HDR10 to 1080p SDR. Only genuine
                // video decode/format errors drop to 1080p.
                maxBitrate = if (isAudioTrackError || isContainerError) null else QualityOption.FHD.bps,
                startPositionMs = resumePos,
                audioStreamIndex = requestedAudioStreamIndex,
                subtitleStreamIndex = requestedSubtitleStreamIndex,
                subtitlesDisabled = requestedSubtitlesDisabled,
                disableDirectPlay = isContainerError,
            )
            return true
        }
        return false
    }

    /** Clears the [UiState.playbackError] surface (e.g. on user dismiss / back). */
    fun dismissPlaybackError() {
        _uiState.update { it.copy(playbackError = null) }
    }

    override fun onTracksChanged(tracks: Tracks) {
        val summary = tracks.groups.joinToString(separator = " | ") { group ->
            val formats = (0 until group.length).joinToString { index ->
                val format = group.getTrackFormat(index)
                "${format.sampleMimeType ?: "unknown"}/${format.language ?: "und"}"
            }
            "type=${group.type} selected=${group.isSelected} supported=${group.isSupported} tracks=[$formats]"
        }
        Timber.i("Player tracks changed: %s", summary.ifBlank { "<none>" })

        // Check if the stream contains video tracks that cannot be played on this device
        // (e.g. Dolby Vision Profile 5 on hardware without a DV decoder). ExoPlayer does not
        // throw a fatal PlaybackException if audio can play, causing audio to advance with a blank screen.
        val hasVideoTracks = tracks.groups.any { it.type == C.TRACK_TYPE_VIDEO }
        // Media3 can select tracks beyond a decoder's advertised capabilities. Let those
        // attempt playback; onPlayerError handles an actual decoder failure.
        val hasPlayableVideoTrack = tracks.groups.any {
            it.type == C.TRACK_TYPE_VIDEO && (it.isSupported || it.isSelected)
        }
        if (hasVideoTracks && !hasPlayableVideoTrack) {
            Timber.w("Media contains video tracks, but none are supported by this device's decoders")
            if (isLocalSyncGuest) {
                localSyncCoordinator?.onDecoderUnsupported("NO_SUPPORTED_VIDEO_TRACK")
            } else if (triggerTranscodeFallback("unsupported video track (e.g. Dolby Vision Profile 5 without hardware decoder)")) {
                return
            }
            // If transcode fallback is not possible (e.g. local/SMB/Watch Together Guest media or already attempted),
            // pause playback and surface a clear error rather than playing audio without video.
            player.pause()
            _uiState.update {
                it.copy(
                    playbackError = PlaybackError(
                        message = application.getString(R.string.player_error_decode_unsupported),
                        detail = "NO_SUPPORTED_VIDEO_TRACK",
                        canTranscodeOffline = false,
                    ),
                )
            }
            return
        }

        // Detect frame rate from the active video track for display refresh rate matching.
        val videoGroup = tracks.groups.firstOrNull { it.type == C.TRACK_TYPE_VIDEO && it.isSelected }
        val detectedFrameRate = videoGroup?.let { group ->
            (0 until group.length).firstOrNull { group.isTrackSelected(it) }?.let { idx ->
                group.getTrackFormat(idx).frameRate
            }
        } ?: -1f
        if (detectedFrameRate > 0f) {
            Timber.i("frame-rate: detected %.4f fps from active video track", detectedFrameRate)
            _currentFrameRate.value = detectedFrameRate
        } else {
            _currentFrameRate.value = 0f
        }

        trackSelector.applySmart()
        syncPlay.applyPendingRemoteStreamSelections()
    }

    override fun onCleared() {
        super.onCleared()
        initializeJob?.cancel()
        onDeviceTranscoder.cancel()
        Timber.d("Clearing Player ViewModel")
        releasePlayer()
    }

    fun switchToTrack(trackType: @C.TrackType Int, index: Int) =
        trackSelector.switchToTrack(trackType, index)

    fun skipToNextItem() {
        if (_forceClosed.value || isMainProcessLocked()) return
        viewModelScope.launch {
            if (syncPlay.isActive() && !syncPlay.shouldSuppressEvents() && isAuthenticatedSessionValidForWrites()) {
                syncPlay.currentPlaylistItemId?.let { playlistItemId ->
                    runCatching { repository.nextSyncPlayItem(playlistItemId) }
                        .onFailure { Timber.w(it, "Failed to request next SyncPlay item") }
                }
            } else {
                val nextEpisode = _uiState.value.nextEpisode

                if (currentItemKind == "Universal" && pluginPlaybackCoordinator != null) {
                    val coordinator = pluginPlaybackCoordinator!!
                    when (val step = coordinator.stepQueue(delta = +1, activeLibass = lastUniversalActiveLibass, isXrFullSpaceProcess = !isMainProcess)) {
                        is PluginPlaybackCoordinator.QueueStepResult.ReadyInPlace -> {
                            applyLoadedUniversalSession(coordinator, step.loaded, autoPlay = true)
                        }
                        is PluginPlaybackCoordinator.QueueStepResult.RequiresDrmRelaunch -> {
                            eventsChannel.trySend(PlayerEvents.RelaunchUniversalForDrmChange(step.prepared))
                        }
                        is PluginPlaybackCoordinator.QueueStepResult.RequiresInteraction -> {
                            eventsChannel.trySend(
                                PlayerEvents.UniversalInteractionRequired(
                                    pluginId = step.pluginId,
                                    videoUrl = step.videoUrl,
                                    itemId = step.itemId,
                                    title = step.title,
                                ),
                            )
                        }
                        PluginPlaybackCoordinator.QueueStepResult.NoAdjacentItem -> Unit
                        is PluginPlaybackCoordinator.QueueStepResult.Failed -> {
                            val code = (step.error as? PluginRuntimeException)?.code
                            _uiState.update {
                                it.copy(
                                    playbackError = PlaybackError(
                                        message = step.error.message ?: "Failed to load next plugin item",
                                        detail = code?.name ?: step.error.javaClass.simpleName,
                                        canTranscodeOffline = false,
                                    ),
                                )
                            }
                        }
                    }
                    return@launch
                }

                val prevSnapshot = capturePlaybackSnapshotInternal()

                if (!player.hasNextMediaItem() && nextEpisode != null) {
                    ensureNextEpisodeQueued(nextEpisode)
                }

                var advanced = false
                when {
                    player.hasNextMediaItem() -> {
                        Timber.i(
                            "Advancing to queued next item current=%s nextIndex=%d queue=%s",
                            player.currentMediaItem?.mediaId,
                            player.currentMediaItemIndex + 1,
                            playerQueueDebugString(),
                        )
                        player.seekToNextMediaItem()
                        player.play()
                        advanced = true
                    }
                    nextEpisode != null -> {
                        Timber.w(
                            "Next episode %s was available but not queued; replacing queue to continue autoplay",
                            nextEpisode.itemId,
                        )
                        items = mutableListOf(nextEpisode)
                        player.setMediaItems(listOf(nextEpisode.toMediaItem()), 0, 0L)
                        player.prepare()
                        player.play()
                        advanced = true
                    }
                    else -> {
                        Timber.i("skipToNextItem ignored: no next episode available")
                    }
                }

                if (advanced && prevSnapshot != null && !prevSnapshot.stopReported) {
                    reportPlaybackStoppedForSnapshot(
                        snapshot = prevSnapshot,
                        reachedEnd = false,
                    )
                }
            }
        }
    }

    fun skipToPreviousItem(restartIfPastThreshold: Boolean = false) {
        if (_forceClosed.value || isMainProcessLocked()) return
        viewModelScope.launch {
            if (restartIfPastThreshold && player.currentPosition > 5_000L) {
                player.seekTo(0L)
                return@launch
            }
            if (syncPlay.isActive() && !syncPlay.shouldSuppressEvents()) {
                syncPlay.currentPlaylistItemId?.let { playlistItemId ->
                    runCatching { repository.previousSyncPlayItem(playlistItemId) }
                        .onFailure { Timber.w(it, "Failed to request previous SyncPlay item") }
                }
            } else {
                if (currentItemKind == "Universal" && pluginPlaybackCoordinator != null) {
                    val coordinator = pluginPlaybackCoordinator!!
                    when (val step = coordinator.stepQueue(delta = -1, activeLibass = lastUniversalActiveLibass, isXrFullSpaceProcess = !isMainProcess)) {
                        is PluginPlaybackCoordinator.QueueStepResult.ReadyInPlace -> {
                            applyLoadedUniversalSession(coordinator, step.loaded, autoPlay = true)
                        }
                        is PluginPlaybackCoordinator.QueueStepResult.RequiresDrmRelaunch -> {
                            eventsChannel.trySend(PlayerEvents.RelaunchUniversalForDrmChange(step.prepared))
                        }
                        is PluginPlaybackCoordinator.QueueStepResult.RequiresInteraction -> {
                            eventsChannel.trySend(
                                PlayerEvents.UniversalInteractionRequired(
                                    pluginId = step.pluginId,
                                    videoUrl = step.videoUrl,
                                    itemId = step.itemId,
                                    title = step.title,
                                ),
                            )
                        }
                        PluginPlaybackCoordinator.QueueStepResult.NoAdjacentItem -> Unit
                        is PluginPlaybackCoordinator.QueueStepResult.Failed -> {
                            val code = (step.error as? PluginRuntimeException)?.code
                            _uiState.update {
                                it.copy(
                                    playbackError = PlaybackError(
                                        message = step.error.message ?: "Failed to load previous plugin item",
                                        detail = code?.name ?: step.error.javaClass.simpleName,
                                        canTranscodeOffline = false,
                                    ),
                                )
                            }
                        }
                    }
                    return@launch
                }
                
                if (player.hasPreviousMediaItem()) {
                    player.seekToPreviousMediaItem()
                    player.play()
                }
            }
        }
    }

    fun selectSpeed(speed: Float) {
        player.setPlaybackSpeed(speed)
        playbackSpeed = speed
    }

    private suspend fun getSegments(itemId: UUID) {
        try {
            currentMediaItemSegments = repository.getSegments(itemId)
        } catch (e: Exception) {
            currentMediaItemSegments = emptyList()
            Timber.e(e)
        }
    }

    internal suspend fun getSegments(item: PlayerItem) {
        var segments = emptyList<SpatialFinSegment>()
        if (item.contentSource == PlayerContentSource.JELLYFIN) {
            try {
                // Tier 1 & 2: Server MediaSegments API and legacy Intro Skipper plugin fallback
                segments = repository.getSegments(item.itemId)
            } catch (e: Exception) {
                Timber.e(e, "Failed to load server segments for %s", item.itemId)
            }
        }

        // Tier 3: Client Chapter Heuristic Detection
        // If the server returned no segments (or this is a local/downloaded file), and chapter
        // detection is enabled in preferences, synthesize segments from item.chapters.
        if (segments.isEmpty() && appPreferences.getValue(appPreferences.playerChapterIntroDetection) && item.chapters.isNotEmpty()) {
            val durationMs = player.duration.takeIf { it > 0 } ?: 0L
            val chapterSegments = ChapterSegmentDetector.detectSegments(item.chapters, durationMs)
            if (chapterSegments.isNotEmpty()) {
                Timber.i("ChapterSegmentDetector synthesized %d segment(s) for %s", chapterSegments.size, item.name)
                segments = chapterSegments
            }
        }

        // Tier 4: Community Anime Timestamps (AniSkip)
        // If enabled in preferences and still no segments found, check AniSkip if MAL ID exists
        val episodeNumber = item.indexNumber
        if (segments.isEmpty() && !isOfflineLocalPlayback && appPreferences.getValue(appPreferences.playerAniSkipEnabled) && episodeNumber != null) {
            try {
                val providerIds = repository.getItemProviderIds(item.itemId).ifEmpty {
                    item.seriesId?.let { repository.getItemProviderIds(it) } ?: emptyMap()
                }
                val malId = providerIds["Mal"]?.toLongOrNull()
                    ?: providerIds["MyAnimeList"]?.toLongOrNull()
                if (malId != null) {
                    val aniSkipSegments = aniSkipApi.getSkipTimes(
                        malId = malId,
                        episodeNumber = episodeNumber,
                        episodeLengthSeconds = (player.duration.takeIf { it > 0 } ?: 0L) / 1000L,
                    )
                    if (aniSkipSegments.isNotEmpty()) {
                        Timber.i("AniSkip found %d segment(s) for %s (malId=%d ep=%d)", aniSkipSegments.size, item.name, malId, episodeNumber)
                        segments = aniSkipSegments
                    }
                }
            } catch (e: Exception) {
                Timber.d(e, "AniSkip check skipped or failed for %s", item.name)
            }
        }

        currentMediaItemSegments = segments
        Timber.d("Active segments for %s: %s", item.name, segments.joinToString { "${it.type}:${it.startTicks}-${it.endTicks}" })
    }

    internal fun refreshChapterSegmentsIfNeeded() {
        val item = currentPlayerItem() ?: return
        if (!appPreferences.getValue(appPreferences.playerChapterIntroDetection)) return
        if (item.chapters.isEmpty()) return
        val durationMs = player.duration
        if (durationMs <= 0) return

        // If no outro segment exists yet, see if chapter detection can now resolve an outro with the known duration
        if (currentMediaItemSegments.none { it.type == SpatialFinSegmentType.OUTRO }) {
            val chapterSegments = ChapterSegmentDetector.detectSegments(item.chapters, durationMs)
            val outroSegment = chapterSegments.firstOrNull { it.type == SpatialFinSegmentType.OUTRO }
            if (outroSegment != null) {
                val updated = currentMediaItemSegments.toMutableList()
                if (updated.none { it.type == SpatialFinSegmentType.OUTRO }) {
                    updated.add(outroSegment)
                    currentMediaItemSegments = updated
                    Timber.i("Augmented outro segment from chapters for %s once duration became known (%d ms)", item.name, durationMs)
                }
            }
        }
    }

    private suspend fun getTrickplay(item: PlayerItem) {
        val trickplayInfo = item.trickplayInfo ?: return
        Timber.d("Trickplay Resolution: ${trickplayInfo.width}")

        withContext(Dispatchers.Default) {
            if (trickplayInfo.width <= 0 || trickplayInfo.height <= 0 ||
                trickplayInfo.tileWidth <= 0 || trickplayInfo.tileHeight <= 0
            ) {
                Timber.w("Trickplay: skipping — invalid dimensions w=%d h=%d tw=%d th=%d",
                    trickplayInfo.width, trickplayInfo.height,
                    trickplayInfo.tileWidth, trickplayInfo.tileHeight)
                return@withContext
            }
            val maxIndex =
                ceil(
                        trickplayInfo.thumbnailCount
                            .toDouble()
                            .div(trickplayInfo.tileWidth * trickplayInfo.tileHeight)
                    )
                    .toInt()
            val bitmaps = mutableListOf<Bitmap>()

            for (i in 0..maxIndex) {
                repository.getTrickplayData(item.itemId, trickplayInfo.width, i)?.let { byteArray ->
                    val fullBitmap = BitmapFactory.decodeByteArray(byteArray, 0, byteArray.size)
                    try {
                        for (offsetY in
                            0..<trickplayInfo.height * trickplayInfo.tileHeight step
                                trickplayInfo.height) {
                            for (offsetX in
                                0..<trickplayInfo.width * trickplayInfo.tileWidth step
                                    trickplayInfo.width) {
                                val bitmap =
                                    Bitmap.createBitmap(
                                        fullBitmap,
                                        offsetX,
                                        offsetY,
                                        trickplayInfo.width,
                                        trickplayInfo.height,
                                    )
                                bitmaps.add(bitmap)
                            }
                        }
                    } finally {
                        fullBitmap.recycle()
                    }
                }
            }

            _uiState.update {
                it.copy(currentTrickplay = Trickplay(trickplayInfo.interval, bitmaps))
            }
        }
    }

    @androidx.annotation.VisibleForTesting
    internal fun setQueueItemsForTest(queue: List<PlayerItem>) {
        items = queue.toMutableList()
    }

    internal fun currentPlayerItem(): PlayerItem? {
        return items.firstOrNull { it.itemId.toString() == player.currentMediaItem?.mediaId }
    }

    private fun SpatialFinSegmentType.matchesVoiceSegmentName(requestedName: String): Boolean {
        val normalized = requestedName.lowercase().trim()
        return when (this) {
            SpatialFinSegmentType.INTRO -> normalized in setOf("intro", "opening", "opening credits")
            SpatialFinSegmentType.RECAP -> normalized in setOf("recap", "previously on")
            SpatialFinSegmentType.PREVIEW -> normalized in setOf("preview", "next preview")
            SpatialFinSegmentType.OUTRO -> normalized in setOf("outro", "ending", "credits")
            SpatialFinSegmentType.COMMERCIAL -> normalized in setOf("commercial", "ad", "ads")
            SpatialFinSegmentType.UNKNOWN -> false
        }
    }

    private fun ensureNextEpisodeQueued(nextEpisode: PlayerItem) {
        val currentMediaId = player.currentMediaItem?.mediaId
        val currentQueueIndex =
            items.indexOfFirst { it.itemId.toString() == currentMediaId }
                .takeIf { it >= 0 } ?: items.lastIndex.coerceAtLeast(0)

        if (items.none { it.itemId == nextEpisode.itemId }) {
            items.add((currentQueueIndex + 1).coerceAtMost(items.size), nextEpisode)
        }

        val alreadyQueued =
            (0 until player.mediaItemCount).any { index ->
                player.getMediaItemAt(index).mediaId == nextEpisode.itemId.toString()
            }
        if (!alreadyQueued) {
            val insertIndex = (player.currentMediaItemIndex + 1).coerceIn(0, player.mediaItemCount)
            player.addMediaItem(insertIndex, nextEpisode.toMediaItem())
            Timber.i(
                "Queued next episode on demand next=%s insertIndex=%d queue=%s",
                nextEpisode.itemId,
                insertIndex,
                playerQueueDebugString(),
            )
        }
    }

    private fun playerQueueDebugString(): String {
        if (player.mediaItemCount == 0) return "[]"
        return (0 until player.mediaItemCount).joinToString(prefix = "[", postfix = "]") { index ->
            val marker = if (index == player.currentMediaItemIndex) "*" else ""
            "$marker${player.getMediaItemAt(index).mediaId}"
        }
    }

    fun skipSegment(segment: SpatialFinSegment) {
        if (segment.type == SpatialFinSegmentType.OUTRO) {
            markCurrentItemPlayedOnOutro()
            currentPlayerItem()?.let { item ->
                if (item.contentSource == PlayerContentSource.JELLYFIN) {
                    sessionMarkedPlayedItemIds.add(item.itemId)
                }
            }
        }
        if (shouldSkipToNextEpisode(segment) && !isLocalSyncActive) {
            skipToNextItem()
        } else if (isLocalSyncActive) {
            localSyncCoordinator?.onUserSkipIntro(segment.endTicks)
        } else {
            player.seekTo(segment.endTicks)
        }
        _uiState.update { it.copy(currentSegment = null) }
    }

    // Check if the outro segment's end time is within n milliseconds of the player's total duration
    private fun shouldSkipToNextEpisode(segment: SpatialFinSegment): Boolean {
        return if (segment.type == SpatialFinSegmentType.OUTRO && player.hasNextMediaItem()) {
            val segmentEndTimeMillis = segment.endTicks
            val playerDurationMillis = player.duration
            val thresholdMillis =
                playerDurationMillis -
                    appPreferences.getValue(appPreferences.playerMediaSegmentsNextEpisodeThreshold)

            segmentEndTimeMillis > thresholdMillis
        } else {
            false
        }
    }

    private fun getSkipButtonTextStringId(segment: SpatialFinSegment): Int {
        return when (shouldSkipToNextEpisode(segment)) {
            true -> R.string.player_controls_next_episode
            false ->
                when (segment.type) {
                    SpatialFinSegmentType.INTRO -> R.string.player_controls_skip_intro
                    SpatialFinSegmentType.OUTRO -> R.string.player_controls_skip_outro
                    SpatialFinSegmentType.RECAP -> R.string.player_controls_skip_recap
                    SpatialFinSegmentType.COMMERCIAL -> R.string.player_controls_skip_commercial
                    SpatialFinSegmentType.PREVIEW -> R.string.player_controls_skip_preview
                    else -> R.string.player_controls_skip_unknown
                }
        }
    }

    /**
     * Get chapters of current item
     *
     * @return list of [PlayerChapter]
     */
    private fun getChapters(): List<PlayerChapter> {
        return uiState.value.currentChapters
    }

    /**
     * Get the index of the current chapter
     *
     * @return the index of the current chapter
     */
    private fun getCurrentChapterIndex(): Int? {
        val chapters = getChapters()

        for (i in chapters.indices.reversed()) {
            if (chapters[i].startPosition < player.currentPosition) {
                return i
            }
        }

        return null
    }

    /**
     * Get the index of the next chapter
     *
     * @return the index of the next chapter
     */
    private fun getNextChapterIndex(): Int? {
        val chapters = getChapters()
        val currentChapterIndex = getCurrentChapterIndex() ?: return null

        return minOf(chapters.size - 1, currentChapterIndex + 1)
    }

    /**
     * Get the index of the previous chapter. Only use this for seeking as it will return the
     * current chapter when player position is more than 5 seconds past the start of the chapter
     *
     * @return the index of the previous chapter
     */
    private fun getPreviousChapterIndex(): Int? {
        val chapters = getChapters()
        val currentChapterIndex = getCurrentChapterIndex() ?: return null

        // Return current chapter when more than 5 seconds past chapter start
        if (player.currentPosition > chapters[currentChapterIndex].startPosition + 5000L) {
            return currentChapterIndex
        }

        return maxOf(0, currentChapterIndex - 1)
    }

    fun isLastChapter(): Boolean =
        getChapters().let { chapters -> getCurrentChapterIndex() == chapters.size - 1 }

    /**
     * Seek to chapter
     *
     * @param [chapterIndex] the index of the chapter to seek to
     * @return the [PlayerChapter] which has been sought to
     */
    private fun seekToChapter(chapterIndex: Int): PlayerChapter? {
        return getChapters().getOrNull(chapterIndex)?.also { chapter ->
            player.seekTo(chapter.startPosition)
        }
    }

    /**
     * Seek to the next chapter
     *
     * @return the [PlayerChapter] which has been sought to
     */
    fun seekToNextChapter(): PlayerChapter? {
        return getNextChapterIndex()?.let { seekToChapter(it) }
    }

    /**
     * Seek to the previous chapter Will seek to start of current chapter if player position is more
     * than 5 seconds past start of chapter
     *
     * @return the [PlayerChapter] which has been sought to
     */
    fun seekToPreviousChapter(): PlayerChapter? {
        return getPreviousChapterIndex()?.let { seekToChapter(it) }
    }

    fun seekToChapterIndex(chapterIndex: Int): PlayerChapter? {
        return seekToChapter(chapterIndex)
    }

    fun searchForSubtitles(language: String) {
        if (!isAuthenticatedSessionValidForWrites()) {
            _subtitleSearchState.value = SubtitleSearchState.Error("Sign in required to search subtitles", null)
            return
        }
        val itemIdStr = _uiState.value.currentItemId ?: return
        viewModelScope.launch {
            _subtitleSearchState.value = SubtitleSearchState.Searching
            try {
                val results = repository.searchRemoteSubtitles(UUID.fromString(itemIdStr), language)
                _subtitleSearchState.value = SubtitleSearchState.Success(results)
            } catch (e: Exception) {
                Timber.e(e, "Failed to search subtitles")
                _subtitleSearchState.value = SubtitleSearchState.Error(e.message, e)
            }
        }
    }

    fun downloadAndSwitchSubtitles(subtitleInfo: org.jellyfin.sdk.model.api.RemoteSubtitleInfo) {
        if (!isAuthenticatedSessionValidForWrites()) {
            _subtitleSearchState.value = SubtitleSearchState.Error("Sign in required to download subtitles", null)
            return
        }
        val itemIdStr = _uiState.value.currentItemId ?: return
        val itemKind = _uiState.value.currentItemKind ?: return
        val itemId = UUID.fromString(itemIdStr)
        val subtitleId = subtitleInfo.id ?: return

        viewModelScope.launch {
            _subtitleSearchState.value = SubtitleSearchState.Downloading
            try {
                repository.downloadRemoteSubtitles(itemId, subtitleId)
                
                val currentPos = player.currentPosition
                val isPlaying = player.playWhenReady
                
                savedStateHandle["position"] = currentPos
                
                initializePlayer(
                    itemId = itemId,
                    itemKind = itemKind,
                    startFromBeginning = false,
                    autoPlay = isPlaying
                )

                _subtitleSearchState.value = SubtitleSearchState.Idle
            } catch (e: Exception) {
                Timber.e(e, "Failed to download subtitle")
                _subtitleSearchState.value = SubtitleSearchState.Error(e.message, e)
            }
        }
    }

    fun clearSubtitleSearchState() {
        _subtitleSearchState.value = SubtitleSearchState.Idle
    }

    private var volumeProgressJob: kotlinx.coroutines.Job? = null

    override fun onVolumeChanged(volume: Float) {
        super.onVolumeChanged(volume)
        volumeProgressJob?.cancel()
        volumeProgressJob = viewModelScope.launch {
            kotlinx.coroutines.delay(150L)
            runCatching { updatePlaybackProgress() }
                .onFailure { Timber.e(it, "Failed to update playback progress on volume change") }
        }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        super.onIsPlayingChanged(isPlaying)
        // Immediately report progress on pause/play boundary to ensure Jellyfin session knows state
        runCatching { updatePlaybackProgress() }
            .onFailure { Timber.e(it, "Failed to update playback progress on play state change") }

        if (syncPlay.isActive() && !syncPlay.shouldSuppressEvents() && player.playbackState == Player.STATE_READY) {
            viewModelScope.launch {
                runCatching {
                    if (isPlaying) {
                        repository.unpauseSyncPlay()
                    } else {
                        repository.pauseSyncPlay()
                    }
                }
                    .onFailure { Timber.w(it, "Failed to push SyncPlay play state") }
            }
        }
        eventsChannel.trySend(PlayerEvents.IsPlayingChanged(isPlaying))
    }

    private fun buildPlaybackInfo(source: dev.jdtech.jellyfin.models.SpatialFinSource?): Pair<String?, String?> {
        if (source == null) return null to null
        val videoStream = source.mediaStreams.firstOrNull { it.type == MediaStreamType.VIDEO } ?: return null to null
        val audioStreams = source.mediaStreams.filter { it.type == MediaStreamType.AUDIO }

        val methodLabel: String
        val transcodeReason: String?

        if (source.supportsDirectPlay) {
            methodLabel = application.getString(R.string.playback_method_direct_play)
            transcodeReason = null
        } else {
            val supportedVideoCodecs = dev.jdtech.jellyfin.repository.AndroidCodecDetector.getSupportedVideoCodecs()
            val supportedAudioCodecs = dev.jdtech.jellyfin.repository.AndroidCodecDetector.getSupportedAudioCodecs()

            val isVideoUnsupported = videoStream.codec.isNotBlank() &&
                !supportedVideoCodecs.any { it.equals(videoStream.codec, ignoreCase = true) }
            val isAudioUnsupported = audioStreams.isNotEmpty() &&
                audioStreams.all { stream -> !supportedAudioCodecs.any { it.equals(stream.codec, ignoreCase = true) } }

            val maxBitrate = xrProcessPreferenceBridge.getPlayerMaxBitrate() ?: appPreferences.getValue(appPreferences.playerMaxBitrate)
            val isBitrateCapped = maxBitrate > 0L && (source.bitrate ?: 0) > maxBitrate

            when {
                isVideoUnsupported -> {
                    val codecUpper = videoStream.codec.uppercase()
                    methodLabel = application.getString(R.string.playback_method_transcoding_unsupported_video, codecUpper)
                    transcodeReason = application.getString(R.string.playback_transcode_reason_video, codecUpper)
                }
                isAudioUnsupported -> {
                    val audioCodecUpper = audioStreams.firstOrNull()?.codec?.uppercase() ?: "AUDIO"
                    methodLabel = application.getString(R.string.playback_method_transcoding_unsupported_audio, audioCodecUpper)
                    transcodeReason = application.getString(R.string.playback_transcode_reason_audio, audioCodecUpper)
                }
                isBitrateCapped -> {
                    val optionLabel = application.getString(QualityOption.fromBps(maxBitrate).labelRes)
                    methodLabel = application.getString(R.string.playback_method_transcoding)
                    transcodeReason = application.getString(R.string.playback_transcode_reason_bitrate, optionLabel)
                }
                else -> {
                    methodLabel = application.getString(R.string.playback_method_transcoding)
                    transcodeReason = application.getString(R.string.playback_transcode_reason_generic)
                }
            }
        }

        // Bucket on the 16:9-equivalent height, not the raw frame height.
        // Scope content is letterboxed in the file itself — a 4K 2.39:1 master
        // is 3840x1606 — so bucketing on height alone calls 4K "1440p" and
        // 1080p "720p", under-reporting every widescreen film by a tier.
        val effectiveHeight = videoStream.height?.let { h ->
            maxOf(h, videoStream.width?.let { w -> w * 9 / 16 } ?: 0)
        }
        val resolutionLabel = when (effectiveHeight) {
            null -> null
            in 2000..Int.MAX_VALUE -> "4K"
            in 1400..1999 -> "1440p"
            in 950..1399 -> "1080p"
            in 650..949 -> "720p"
            in 440..649 -> "480p"
            in 300..439 -> "360p"
            else -> "${effectiveHeight}p"
        }
        val codec = videoStream.codec.takeIf { it.isNotBlank() }?.uppercase()
        val infoLabel = listOfNotNull(methodLabel, resolutionLabel, codec).joinToString(" · ")
        return infoLabel to transcodeReason
    }
}

private object NoOpPluginPlaybackSessionGateway : PluginPlaybackSessionGateway {
    override suspend fun preparePlayback(
        pluginId: String,
        videoUrl: String,
        itemId: String,
        queueItems: List<UniversalMediaItem>,
    ) = Result.failure<PreparedPluginSession>(
        PluginRuntimeException(PluginErrorCode.RESOLVE_EMPTY, "No plugin gateway configured", pluginId),
    )

    override suspend fun fetchPlan(playbackSessionId: String) =
        Result.failure<dev.jdtech.jellyfin.plugins.contract.PluginPlaybackPlan>(
            PluginRuntimeException(PluginErrorCode.RESOLVE_EMPTY, "No plugin gateway configured"),
        )

    override suspend fun resolveNextItem(pluginId: String, videoUrl: String, itemId: String) =
        Result.failure<PreparedPluginSession>(
            PluginRuntimeException(PluginErrorCode.RESOLVE_EMPTY, "No plugin gateway configured", pluginId),
        )

    override suspend fun refreshStream(playbackSessionId: String, failedUrl: String, httpCode: Int) =
        Result.failure<dev.jdtech.jellyfin.plugins.contract.PluginPlaybackPlan>(
            PluginRuntimeException(PluginErrorCode.RESOLVE_EMPTY, "No plugin gateway configured"),
        )

    override suspend fun tickPlaybackTracker(playbackSessionId: String, positionSeconds: Long) = Unit

    override suspend fun executeWidevineDrm(
        playbackSessionId: String,
        isProvisioning: Boolean,
        url: String,
        requestBody: ByteArray,
    ) = Result.failure<dev.jdtech.jellyfin.plugins.contract.DrmHttpResponse>(
        PluginRuntimeException(PluginErrorCode.DRM_LICENSE_FAILED, "No plugin gateway configured"),
    )

    override suspend fun endSession(playbackSessionId: String) = Unit
}

sealed interface PlayerEvents {
    data object NavigateBack : PlayerEvents

    data object ForceClose : PlayerEvents

    data class IsPlayingChanged(val isPlaying: Boolean) : PlayerEvents

    data class RelaunchUniversalForDrmChange(val prepared: PreparedPluginSession) : PlayerEvents

    data class UniversalInteractionRequired(
        val pluginId: String,
        val videoUrl: String,
        val itemId: String,
        val title: String,
    ) : PlayerEvents
}

/**
 * Maps a Media3 [PlaybackException] error code to a localized, user-facing
 * explanation. Pure (code → string-res) so it stays unit-testable. The decode
 * cases are the ones an "8K file on a 4K decoder" scenario lands on:
 * [PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES] (the
 * decoder exists but can't handle the resolution/level) and
 * [PlaybackException.ERROR_CODE_DECODER_INIT_FAILED] /
 * [PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED] (no usable decoder).
 */
@StringRes
internal fun playbackErrorMessageRes(errorCode: Int): Int = when (errorCode) {
    PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ->
        R.string.player_error_decode_capabilities
    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
    ->
        R.string.player_error_decode_unsupported
    PlaybackException.ERROR_CODE_IO_NO_PERMISSION ->
        R.string.player_error_no_permission
    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
    PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
    ->
        R.string.player_error_source
    else -> R.string.player_error_generic
}
