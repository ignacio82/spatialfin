package dev.spatialfin.unified.remote

import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import dev.jdtech.jellyfin.remote.RemoteControlSessionCoordinator
import dev.jdtech.jellyfin.remote.RemotePlaybackClock
import dev.jdtech.jellyfin.remote.RemotePlaybackClockState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.SessionInfoDto

/**
 * Media3 [SimpleBasePlayer] mirroring the active own-user Jellyfin remote session
 * as a remote playback control surface (`PLAYBACK_TYPE_REMOTE`) for Phone
 * notification shade and lock-screen controls.
 *
 * Strictly maps [handleStop] to local notification teardown ([onLocalStopTeardown])
 * and NEVER sends `PlaystateCommand.STOP` to the remote device.
 */
@UnstableApi
class RemoteControlMediaPlayer(
    looper: Looper,
    private val delegate: Delegate,
    private val onLocalStopTeardown: () -> Unit,
    private val artworkLoader: suspend (BaseItemDto, String, String?) -> ByteArray?,
    private val elapsedRealtimeProvider: () -> Long = { SystemClock.elapsedRealtime() },
    mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : SimpleBasePlayer(looper) {

    interface Delegate {
        val ownUserRemoteSession: StateFlow<SessionInfoDto?>
        val ownUserRemoteSessions: StateFlow<List<SessionInfoDto>>
        val ownUserPlaybackClockState: StateFlow<RemotePlaybackClockState?>
        val baseUrl: String
        val accessToken: String?
        fun setPlayWhenReady(sessionId: String, playWhenReady: Boolean)
        fun seekTo(sessionId: String, positionTicks: Long, immediate: Boolean)
        fun seekBy(sessionId: String, deltaSeconds: Long)
        fun setVolume(sessionId: String, volumePercent: Int, immediate: Boolean)
        fun adjustVolumeBy(sessionId: String, deltaPercent: Int)
        fun toggleMute(sessionId: String)
    }

    // Plain Dispatchers.Main (NOT .immediate): avoids running invalidateState()
    // synchronously inside SimpleBasePlayer construction.
    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private var artworkCacheKey: Pair<String, String?>? = null
    private var artworkBytes: ByteArray? = null
    private var artworkFetchJob: Job? = null

    init {
        scope.launch {
            combine(
                delegate.ownUserRemoteSession,
                delegate.ownUserRemoteSessions,
                delegate.ownUserPlaybackClockState,
            ) { session, sessions, clock -> Triple(session, sessions, clock) }
                .collect { (session, _, _) ->
                    maybeFetchArtwork(session?.nowPlayingItem)
                    runCatching { invalidateState() }
                }
        }
    }

    private fun maybeFetchArtwork(item: BaseItemDto?) {
        if (item == null) {
            artworkFetchJob?.cancel()
            artworkFetchJob = null
            artworkCacheKey = null
            artworkBytes = null
            return
        }
        val tag = item.imageTags?.get(org.jellyfin.sdk.model.api.ImageType.PRIMARY)
            ?: item.seriesPrimaryImageTag
            ?: item.albumPrimaryImageTag
        val key = item.id.toString() to tag
        if (artworkCacheKey == key) return
        artworkCacheKey = key
        artworkBytes = null
        artworkFetchJob?.cancel()
        val baseUrl = delegate.baseUrl
        val token = delegate.accessToken
        artworkFetchJob = scope.launch(ioDispatcher) {
            val bytes = runCatching { artworkLoader(item, baseUrl, token) }.getOrNull()
            scope.launch {
                if (artworkCacheKey == key) {
                    artworkBytes = bytes
                    runCatching { invalidateState() }
                }
            }
        }
    }

    override fun getState(): State {
        val session = delegate.ownUserRemoteSession.value
        val nowPlaying = session?.nowPlayingItem
        val clock = delegate.ownUserPlaybackClockState.value?.takeIf { it.sessionId == session?.id }

        val deviceInfo = DeviceInfo.Builder(DeviceInfo.PLAYBACK_TYPE_REMOTE)
            .setMinVolume(0)
            .setMaxVolume(100)
            .build()

        val volume = (clock?.volumePercent ?: session?.playState?.volumeLevel ?: 100).coerceIn(0, 100)
        val isMuted = clock?.isMuted ?: (session?.playState?.isMuted == true)

        if (session == null || nowPlaying == null) {
            return State.Builder()
                .setAvailableCommands(BASE_COMMANDS)
                .setDeviceInfo(deviceInfo)
                .setDeviceVolume(volume)
                .setIsDeviceMuted(isMuted)
                .setSeekBackIncrementMs(SEEK_INCREMENT_MS)
                .setSeekForwardIncrementMs(SEEK_INCREMENT_MS)
                .setPlaybackState(Player.STATE_IDLE)
                .setPlayWhenReady(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                .build()
        }

        val isPaused = clock?.isPaused ?: (session.playState?.isPaused == true)
        val playing = !isPaused
        val durationMs = clock?.durationMs
            ?: nowPlaying.runTimeTicks?.takeIf { it > 0L }?.div(RemotePlaybackClock.TICKS_PER_MILLISECOND)
        val durationUs = durationMs?.takeIf { it > 0L }?.times(1_000L) ?: C.TIME_UNSET
        val isSeekable = durationUs != C.TIME_UNSET && (session.playState?.canSeek != false)

        val commands = if (isSeekable) SEEKABLE_COMMANDS else BASE_COMMANDS
        val deviceName = session.deviceName?.takeIf { it.isNotBlank() }
            ?: session.client?.takeIf { it.isNotBlank() }
            ?: "SpatialFin"
        val ownSessions = delegate.ownUserRemoteSessions.value
        val artistLabel = if (ownSessions.size > 1) {
            val activeIndex = ownSessions.indexOfFirst { it.id == session.id }.takeIf { it >= 0 } ?: 0
            "Remote · $deviceName (${activeIndex + 1}/${ownSessions.size})"
        } else {
            "Remote · $deviceName"
        }

        val metadata = MediaMetadata.Builder()
            .setTitle(nowPlaying.name ?: "Now Playing")
            .setArtist(artistLabel)
            .apply {
                nowPlaying.seriesName?.takeIf { it.isNotBlank() }?.let { setAlbumTitle(it) }
                artworkBytes?.let { bytes ->
                    setArtworkData(bytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                }
            }
            .build()

        val mediaId = "${session.id ?: "remote"}:${nowPlaying.id}"
        val mediaItem = MediaItem.Builder()
            .setMediaId(mediaId)
            .setMediaMetadata(metadata)
            .build()
        val itemData = MediaItemData.Builder(mediaId)
            .setMediaItem(mediaItem)
            .setMediaMetadata(metadata)
            .setDurationUs(durationUs)
            .setIsSeekable(isSeekable)
            .build()

        val now = elapsedRealtimeProvider()
        val positionMs = clock?.currentPositionMs(now)
            ?: ((session.playState?.positionTicks ?: 0L) / RemotePlaybackClock.TICKS_PER_MILLISECOND)
                .coerceAtLeast(0L)
        val positionSupplier = if (playing) {
            PositionSupplier.getExtrapolating(positionMs, 1f)
        } else {
            PositionSupplier.getConstant(positionMs)
        }

        return State.Builder()
            .setAvailableCommands(commands)
            .setDeviceInfo(deviceInfo)
            .setDeviceVolume(volume)
            .setIsDeviceMuted(isMuted)
            .setSeekBackIncrementMs(SEEK_INCREMENT_MS)
            .setSeekForwardIncrementMs(SEEK_INCREMENT_MS)
            .setPlaybackState(Player.STATE_READY)
            .setPlayWhenReady(playing, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaylist(listOf(itemData))
            .setCurrentMediaItemIndex(0)
            .setContentPositionMs(positionSupplier)
            .build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        val sessionId = delegate.ownUserRemoteSession.value?.id ?: return Futures.immediateVoidFuture()
        timber.log.Timber.tag("RemoteControl").d(
            "Notification MediaSession handleSetPlayWhenReady=%s session=%s",
            playWhenReady,
            sessionId.take(8),
        )
        delegate.setPlayWhenReady(sessionId, playWhenReady)
        return Futures.immediateVoidFuture()
    }

    /**
     * Dismisses the local Phone remote notification and unbinds the MediaController.
     * Deliberately NEVER sends `PlaystateCommand.STOP` to the remote device.
     */
    override fun handleStop(): ListenableFuture<*> {
        timber.log.Timber.tag("RemoteControl").d("Notification MediaSession handleStop -> local teardown")
        onLocalStopTeardown()
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(
        mediaItemIndex: Int,
        positionMs: Long,
        seekCommand: Int,
    ): ListenableFuture<*> {
        val sessionId = delegate.ownUserRemoteSession.value?.id ?: return Futures.immediateVoidFuture()
        when (seekCommand) {
            Player.COMMAND_SEEK_BACK -> delegate.seekBy(sessionId, -10L)
            Player.COMMAND_SEEK_FORWARD -> delegate.seekBy(sessionId, 10L)
            else -> {
                if (positionMs != C.TIME_UNSET) {
                    val ticks = positionMs.coerceAtLeast(0L) * RemotePlaybackClock.TICKS_PER_MILLISECOND
                    delegate.seekTo(sessionId, ticks, immediate = true)
                }
            }
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleSetDeviceVolume(deviceVolume: Int, flags: Int): ListenableFuture<*> {
        val sessionId = delegate.ownUserRemoteSession.value?.id ?: return Futures.immediateVoidFuture()
        delegate.setVolume(sessionId, deviceVolume.coerceIn(0, 100), immediate = true)
        return Futures.immediateVoidFuture()
    }

    override fun handleIncreaseDeviceVolume(flags: Int): ListenableFuture<*> {
        val sessionId = delegate.ownUserRemoteSession.value?.id ?: return Futures.immediateVoidFuture()
        delegate.adjustVolumeBy(sessionId, VOLUME_STEP_PERCENT)
        return Futures.immediateVoidFuture()
    }

    override fun handleDecreaseDeviceVolume(flags: Int): ListenableFuture<*> {
        val sessionId = delegate.ownUserRemoteSession.value?.id ?: return Futures.immediateVoidFuture()
        delegate.adjustVolumeBy(sessionId, -VOLUME_STEP_PERCENT)
        return Futures.immediateVoidFuture()
    }

    override fun handleSetDeviceMuted(muted: Boolean, flags: Int): ListenableFuture<*> {
        val session = delegate.ownUserRemoteSession.value ?: return Futures.immediateVoidFuture()
        val sessionId = session.id ?: return Futures.immediateVoidFuture()
        val clock = delegate.ownUserPlaybackClockState.value?.takeIf { it.sessionId == sessionId }
        val currentMuted = clock?.isMuted ?: (session.playState?.isMuted == true)
        if (muted != currentMuted) {
            delegate.toggleMute(sessionId)
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleRelease(): ListenableFuture<*> {
        artworkFetchJob?.cancel()
        scope.cancel()
        return Futures.immediateVoidFuture()
    }

    companion object {
        const val SEEK_INCREMENT_MS = 10_000L
        const val VOLUME_STEP_PERCENT = 5

        @Suppress("DEPRECATION")
        val BASE_COMMANDS: Player.Commands = Player.Commands.Builder()
            .addAll(
                Player.COMMAND_PLAY_PAUSE,
                Player.COMMAND_STOP,
                Player.COMMAND_SEEK_BACK,
                Player.COMMAND_SEEK_FORWARD,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_METADATA,
                Player.COMMAND_GET_TIMELINE,
                Player.COMMAND_GET_DEVICE_VOLUME,
                Player.COMMAND_SET_DEVICE_VOLUME,
                Player.COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS,
                Player.COMMAND_ADJUST_DEVICE_VOLUME,
                Player.COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS,
                Player.COMMAND_RELEASE,
            )
            .build()

        val SEEKABLE_COMMANDS: Player.Commands = BASE_COMMANDS.buildUpon()
            .add(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
            .build()

        fun coordinatorDelegate(coordinator: RemoteControlSessionCoordinator): Delegate =
            object : Delegate {
                override val ownUserRemoteSession: StateFlow<SessionInfoDto?>
                    get() = coordinator.ownUserRemoteSession
                override val ownUserRemoteSessions: StateFlow<List<SessionInfoDto>>
                    get() = coordinator.ownUserRemoteSessions
                override val ownUserPlaybackClockState: StateFlow<RemotePlaybackClockState?>
                    get() = coordinator.ownUserPlaybackClockState
                override val baseUrl: String
                    get() = coordinator.baseUrl
                override val accessToken: String?
                    get() = coordinator.accessToken

                override fun setPlayWhenReady(sessionId: String, playWhenReady: Boolean) =
                    coordinator.setPlayWhenReady(sessionId, playWhenReady)

                override fun seekTo(sessionId: String, positionTicks: Long, immediate: Boolean) =
                    coordinator.seekTo(sessionId, positionTicks, immediate = immediate)

                override fun seekBy(sessionId: String, deltaSeconds: Long) =
                    coordinator.seekBy(sessionId, deltaSeconds)

                override fun setVolume(sessionId: String, volumePercent: Int, immediate: Boolean) =
                    coordinator.setVolume(sessionId, volumePercent, immediate = immediate)

                override fun adjustVolumeBy(sessionId: String, deltaPercent: Int) =
                    coordinator.adjustVolumeBy(sessionId, deltaPercent)

                override fun toggleMute(sessionId: String) =
                    coordinator.toggleMute(sessionId)
            }
    }
}
