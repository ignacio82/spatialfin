package dev.jdtech.jellyfin.player.local.presentation

import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import dev.jdtech.jellyfin.models.SpatialFinMediaStream
import dev.jdtech.jellyfin.player.core.domain.models.ExternalSubtitle
import dev.jdtech.jellyfin.player.core.domain.models.PlayerChapter
import dev.jdtech.jellyfin.player.core.domain.models.PlayerContentSource
import dev.jdtech.jellyfin.player.core.domain.models.PlayerItem
import dev.spatialfin.localsync.protocol.HostedItemManifest
import dev.spatialfin.localsync.protocol.LocalSyncSessionState
import dev.spatialfin.localsync.protocol.PauseReason
import dev.spatialfin.localsync.service.GuestStreamCredentials
import dev.spatialfin.localsync.service.LocalSyncPlayerBridge
import dev.spatialfin.localsync.service.LocalSyncPlayerCommand
import dev.spatialfin.localsync.service.LocalSyncStatsSnapshot
import dev.spatialfin.localsync.service.LocalSyncUiState
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import org.jellyfin.sdk.model.api.MediaStreamType
import timber.log.Timber

/**
 * Player-layer coordinator connecting [PlayerViewModel] / [ExoPlayer] to a [LocalSyncPlayerBridge]
 * (either `LocalSyncSessionManager` in-process on Beam/TV or `LocalSyncBridgeIpcClient` inside
 * `:xrplayer`).
 */
@OptIn(UnstableApi::class)
class LocalSyncPlayerCoordinator(
    private val scope: CoroutineScope,
    private val bridge: LocalSyncPlayerBridge,
    private val playerProvider: () -> Player,
    private val isPassthroughAudioProvider: () -> Boolean,
    private val guestOkHttpClientProvider: () -> OkHttpClient?,
    private val onGuestLoadItem: (
        item: PlayerItem,
        mediaSourceFactory: MediaSource.Factory?,
        startPositionMs: Long,
    ) -> Unit,
    private val mainHandler: Handler = Handler(Looper.getMainLooper()),
) {
    val uiState: StateFlow<LocalSyncUiState> = bridge.uiState
    val statsSnapshot: StateFlow<LocalSyncStatsSnapshot?> = bridge.statsSnapshot

    private val suppressingOutbound = AtomicBoolean(false)
    private var pendingStartRunnable: Runnable? = null
    private var pendingBarrierSeq: Long? = null
    private var commandJob: Job? = null
    private var samplerJob: Job? = null

    /** Remembered Guest audio/subtitle language choice across episode switches (in memory only). */
    var rememberedGuestAudioLanguage: String? = null
    var rememberedGuestSubtitleLanguage: String? = null

    val isActive: Boolean
        get() = bridge.uiState.value.active

    val isGuest: Boolean
        get() = bridge.uiState.value.isGuest

    val isHost: Boolean
        get() = bridge.uiState.value.isHost

    fun start() {
        if (commandJob?.isActive == true) return
        commandJob = scope.launch {
            bridge.commands.collect { cmd ->
                mainHandler.post { handleCommandOnMain(cmd) }
            }
        }
        // If Guest joined before the player Activity started collecting commands, hydrate the
        // active item immediately from uiState so playback does not wait on a missed SharedFlow event.
        val snap = bridge.uiState.value
        if (snap.isGuest && snap.activeItem != null && snap.guestCredentials != null) {
            mainHandler.post {
                val player = playerProvider()
                if (player.currentMediaItem == null) {
                    handleCommandOnMain(
                        LocalSyncPlayerCommand.LoadItem(
                            item = snap.activeItem!!,
                            startPositionMs = 0L,
                            credentials = snap.guestCredentials,
                        ),
                    )
                }
            }
        }
        samplerJob = scope.launch {
            while (isActive) {
                delay(500L)
                if (bridge.uiState.value.active) {
                    mainHandler.post {
                        val player = playerProvider()
                        bridge.onPositionSample(
                            currentPositionMs = player.currentPosition.coerceAtLeast(0L),
                            bufferedDurationMs = player.totalBufferedDuration.coerceAtLeast(0L),
                            isPlaying = player.isPlaying,
                            isPassthroughAudio = isPassthroughAudioProvider(),
                        )
                    }
                }
            }
        }
    }

    fun stop() {
        cancelPendingStart()
        commandJob?.cancel()
        commandJob = null
        samplerJob?.cancel()
        samplerJob = null
    }

    fun isSuppressingOutbound(): Boolean = suppressingOutbound.get()

    fun notifyPlaybackStateChanged(playbackState: Int) {
        if (!isActive) return
        val player = playerProvider()
        val bufferedMs = player.totalBufferedDuration.coerceAtLeast(0L)
        if (playbackState == Player.STATE_READY) {
            pendingBarrierSeq?.let { seq ->
                pendingBarrierSeq = null
                bridge.onBarrierPlayerReady(seq)
            }
            bridge.onBufferingChanged(
                buffering = false,
                bufferedDurationMs = bufferedMs,
                currentPositionMs = player.currentPosition.coerceAtLeast(0L),
            )
        } else if (playbackState == Player.STATE_BUFFERING) {
            bridge.onBufferingChanged(
                buffering = true,
                bufferedDurationMs = bufferedMs,
                currentPositionMs = player.currentPosition.coerceAtLeast(0L),
            )
        }
    }

    fun onUserPlay() {
        if (!isActive || suppressingOutbound.get()) return
        bridge.onUserPlay(playerProvider().currentPosition.coerceAtLeast(0L))
    }

    fun onUserPause() {
        if (!isActive || suppressingOutbound.get()) return
        bridge.onUserPause(playerProvider().currentPosition.coerceAtLeast(0L))
    }

    fun onUserSeek(targetPositionMs: Long) {
        if (!isActive || suppressingOutbound.get()) return
        bridge.onUserSeek(targetPositionMs.coerceAtLeast(0L))
    }

    fun onUserSkipIntro(targetPositionMs: Long) {
        if (!isActive || suppressingOutbound.get()) return
        bridge.onUserSkipIntro(targetPositionMs.coerceAtLeast(0L))
    }

    fun onInterruption(reason: PauseReason) {
        if (!isActive) return
        cancelPendingStart()
        val player = playerProvider()
        withOutboundSuppressed { player.pause() }
        bridge.onInterruption(reason, player.currentPosition.coerceAtLeast(0L))
    }

    fun onDecoderUnsupported(reason: String) {
        if (!isActive) return
        bridge.onDecoderUnsupported(reason)
    }

    fun onItemEnded() {
        if (!isActive) return
        bridge.onItemEnded()
    }

    /**
     * Wraps [delegate] for `MediaSession` while Watch Together is active so headset `MEDIA_PLAY`,
     * `MEDIA_PAUSE`, and `MEDIA_NEXT` events route through [LocalSyncPlayerCoordinator] and never
     * auto-unpause over a partner's interruption pause.
     */
    fun wrapMediaSessionPlayer(delegate: Player): Player =
        LocalSyncForwardingPlayer(delegate = delegate, coordinator = this)

    fun currentTelemetryOrNull(): LocalSyncPlaybackTelemetry? {
        val snap = bridge.statsSnapshot.value ?: return null
        if (!snap.active) return null
        return LocalSyncPlaybackTelemetry(
            role = snap.role.name,
            underlay = snap.underlay.name,
            endpointLabel = snap.endpointLabel,
            peerCount = snap.peerCount,
            rttMs = snap.rttMs,
            clockOffsetMs = snap.clockOffsetMs,
            smoothedDriftMs = snap.smoothedDriftMs,
            playbackSpeed = snap.playbackSpeed,
            hardSeekCount30s = snap.hardSeekCount30s,
            httpBytesTransferred = snap.httpBytesTransferred,
            httpErrorCount = snap.httpErrorCount,
            guestRamBufferMs = snap.guestRamBufferMs,
            lastPauseCause = snap.lastPauseCause,
        )
    }

    private fun handleCommandOnMain(cmd: LocalSyncPlayerCommand) {
        val player = playerProvider()
        when (cmd) {
            is LocalSyncPlayerCommand.LoadItem -> {
                cancelPendingStart()
                val creds = cmd.credentials ?: bridge.uiState.value.guestCredentials
                if (creds != null && bridge.uiState.value.isGuest) {
                    val item = buildGuestPlayerItem(cmd.item, creds)
                    val okHttp = guestOkHttpClientProvider()
                    val mediaSourceFactory = okHttp?.let { buildGuestMediaSourceFactory(it) }
                    withOutboundSuppressed {
                        onGuestLoadItem(item, mediaSourceFactory, cmd.startPositionMs)
                    }
                }
            }

            is LocalSyncPlayerCommand.PrepareBarrier -> {
                cancelPendingStart()
                pendingBarrierSeq = cmd.barrierSeq
                withOutboundSuppressed {
                    player.playWhenReady = false
                    player.setPlaybackSpeed(cmd.playbackSpeed)
                    player.seekTo(cmd.targetPosMs.coerceAtLeast(0L))
                    if (player.playbackState == Player.STATE_IDLE) {
                        player.prepare()
                    }
                }
                if (player.playbackState == Player.STATE_READY) {
                    pendingBarrierSeq = null
                    bridge.onBarrierPlayerReady(cmd.barrierSeq)
                }
            }

            is LocalSyncPlayerCommand.StartAt -> {
                cancelPendingStart()
                val runnable = Runnable {
                    pendingStartRunnable = null
                    withOutboundSuppressed {
                        val currentPos = player.currentPosition.coerceAtLeast(0L)
                        if (kotlin.math.abs(currentPos - cmd.targetPosMs) > 150L) {
                            player.seekTo(cmd.targetPosMs)
                        }
                        player.setPlaybackSpeed(cmd.playbackSpeed)
                        player.playWhenReady = true
                        player.play()
                    }
                    bridge.onScheduledStartExecuted(cmd.barrierSeq)
                }
                pendingStartRunnable = runnable
                if (cmd.delayMs <= 0L) {
                    runnable.run()
                } else {
                    mainHandler.postDelayed(runnable, cmd.delayMs)
                }
            }

            is LocalSyncPlayerCommand.Pause -> {
                cancelPendingStart()
                pendingBarrierSeq = null
                withOutboundSuppressed {
                    player.playWhenReady = false
                    player.pause()
                }
            }

            is LocalSyncPlayerCommand.SeekTo -> {
                withOutboundSuppressed {
                    player.seekTo(cmd.positionMs.coerceAtLeast(0L))
                }
            }

            is LocalSyncPlayerCommand.SetSpeedMultiplier -> {
                withOutboundSuppressed {
                    if (kotlin.math.abs(player.playbackParameters.speed - cmd.speed) > 0.001f) {
                        player.setPlaybackSpeed(cmd.speed)
                    }
                }
            }

            LocalSyncPlayerCommand.CancelPendingStart -> {
                cancelPendingStart()
            }

            is LocalSyncPlayerCommand.EndSession -> {
                cancelPendingStart()
                pendingBarrierSeq = null
                withOutboundSuppressed {
                    player.setPlaybackSpeed(1.0f)
                }
            }
        }
    }

    private fun cancelPendingStart() {
        pendingStartRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingStartRunnable = null
    }

    private inline fun withOutboundSuppressed(block: () -> Unit) {
        suppressingOutbound.set(true)
        try {
            block()
        } finally {
            suppressingOutbound.set(false)
        }
    }

    @Suppress("DEPRECATION")
    private fun buildGuestMediaSourceFactory(client: OkHttpClient): MediaSource.Factory {
        val dataSourceFactory = OkHttpDataSource.Factory(client)
        return DefaultMediaSourceFactory(dataSourceFactory)
            .experimentalParseSubtitlesDuringExtraction(true)
            .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy())
    }

    companion object {
        /**
         * Converts a Host [HostedItemManifest] + [GuestStreamCredentials] into a `:player:core`
         * [PlayerItem] marked [PlayerContentSource.LOCAL_SYNC_GUEST] with readable stream labels,
         * local sidecar subtitle URLs, chapters, and `/fonts.bundle` URL.
         */
        fun buildGuestPlayerItem(
            manifest: HostedItemManifest,
            credentials: GuestStreamCredentials,
        ): PlayerItem {
            val baseUrl = "https://${credentials.hostIp}:${credentials.httpPort}"
            val streamUrl = "$baseUrl/v1/media/${manifest.opaqueId}/stream.${manifest.fileExtension}"
            val fontBundleUrl = manifest.fontBundlePath?.let { "$baseUrl$it" }
            val externalSubs = manifest.externalSubtitles.map { sub ->
                ExternalSubtitle(
                    title = sub.title ?: sub.language ?: "Subtitle ${sub.index + 1}",
                    language = sub.language ?: "und",
                    uri = Uri.parse("$baseUrl${sub.path}"),
                    mimeType = sub.mimeType,
                )
            }
            val streams = manifest.mediaStreams.map { label ->
                SpatialFinMediaStream(
                    title = label.title ?: label.displayTitle.orEmpty(),
                    displayTitle = label.displayTitle ?: label.title,
                    language = label.language.orEmpty(),
                    type = when (label.type.lowercase()) {
                        "video" -> MediaStreamType.VIDEO
                        "audio" -> MediaStreamType.AUDIO
                        "subtitle" -> MediaStreamType.SUBTITLE
                        else -> MediaStreamType.DATA
                    },
                    codec = label.codec.orEmpty(),
                    isExternal = false,
                    path = null,
                    channelLayout = null,
                    videoRangeType = null,
                    height = null,
                    width = null,
                    videoDoViTitle = null,
                    isDefault = label.isDefault,
                    index = label.index,
                )
            }
            val chapters = manifest.chapters.map { ch ->
                PlayerChapter(startPosition = ch.startPositionMs, name = ch.name)
            }
            return PlayerItem(
                name = manifest.title,
                itemId = UUID.nameUUIDFromBytes("localsync:${credentials.sessionId}:${manifest.opaqueId}".toByteArray()),
                mediaSourceId = manifest.opaqueId,
                playbackPosition = 0L,
                runtimeMs = manifest.durationMs.coerceAtLeast(0L),
                mediaSourceUri = streamUrl,
                parentIndexNumber = manifest.seasonNumber,
                indexNumber = manifest.episodeNumber,
                externalSubtitles = externalSubs,
                chapters = chapters,
                seriesName = manifest.seriesName,
                contentSource = PlayerContentSource.LOCAL_SYNC_GUEST,
                mimeType = manifest.mimeType,
                mediaStreams = streams,
                localSyncOpaqueId = manifest.opaqueId,
                localSyncFontBundleUrl = fontBundleUrl,
            )
        }
    }
}

/**
 * Intercepts `MediaSession` hardware/headset transport commands (`MEDIA_PLAY`, `MEDIA_PAUSE`,
 * `seekTo`) during active Watch Together sessions so earbud re-insertion cannot silently unpause
 * a paused group.
 */
@OptIn(UnstableApi::class)
class LocalSyncForwardingPlayer(
    delegate: Player,
    private val coordinator: LocalSyncPlayerCoordinator,
) : ForwardingPlayer(delegate) {

    override fun play() {
        if (!coordinator.isActive) {
            super.play()
            return
        }
        val state = coordinator.uiState.value.state
        if (state == LocalSyncSessionState.PAUSED_INTERRUPTION) {
            Timber.i("LocalSyncPlay: blocked automatic MediaSession play() during PAUSED_INTERRUPTION")
            return
        }
        coordinator.onUserPlay()
    }

    override fun setPlayWhenReady(playWhenReady: Boolean) {
        if (!coordinator.isActive) {
            super.setPlayWhenReady(playWhenReady)
            return
        }
        if (playWhenReady) {
            play()
        } else {
            pause()
        }
    }

    override fun pause() {
        if (!coordinator.isActive) {
            super.pause()
            return
        }
        coordinator.onUserPause()
    }

    override fun seekTo(positionMs: Long) {
        if (!coordinator.isActive) {
            super.seekTo(positionMs)
            return
        }
        coordinator.onUserSeek(positionMs)
    }
}
