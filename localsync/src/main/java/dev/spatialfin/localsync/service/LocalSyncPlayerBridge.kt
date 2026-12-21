package dev.spatialfin.localsync.service

import dev.spatialfin.localsync.protocol.HostedItemManifest
import dev.spatialfin.localsync.protocol.LocalSyncFormFactor
import dev.spatialfin.localsync.protocol.LocalSyncRole
import dev.spatialfin.localsync.protocol.LocalSyncSessionState
import dev.spatialfin.localsync.protocol.LocalSyncUnderlay
import dev.spatialfin.localsync.protocol.PauseReason
import dev.spatialfin.localsync.protocol.PeerSummary
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class PendingApprovalUi(
    val pairId: String,
    val deviceName: String,
    val formFactor: LocalSyncFormFactor,
    val sasCode: String,
)

@Serializable
data class GuestStreamCredentials(
    val sessionId: String,
    val peerId: String,
    val hostIp: String,
    val httpPort: Int,
    val wsPort: Int,
    val hostSpki: String,
    val sessionToken: String,
)

@Serializable
data class LocalSyncStatsSnapshot(
    val active: Boolean = false,
    val role: LocalSyncRole = LocalSyncRole.NONE,
    val underlay: LocalSyncUnderlay = LocalSyncUnderlay.LAN,
    val endpointLabel: String = "",
    val peerCount: Int = 0,
    val rttMs: Long? = null,
    val clockOffsetMs: Long? = null,
    val smoothedDriftMs: Long? = null,
    val playbackSpeed: Float = 1.0f,
    val hardSeekCount30s: Int = 0,
    val httpBytesTransferred: Long = 0L,
    val httpErrorCount: Long = 0L,
    val guestRamBufferMs: Long = 0L,
    val lastPauseCause: String? = null,
)

@Serializable
data class LocalSyncUiState(
    val active: Boolean = false,
    val role: LocalSyncRole = LocalSyncRole.NONE,
    val underlay: LocalSyncUnderlay = LocalSyncUnderlay.LAN,
    val sessionId: String? = null,
    val localPeerId: String? = null,
    val state: LocalSyncSessionState = LocalSyncSessionState.IDLE,
    val stateEpoch: Long = 0L,
    val peers: List<PeerSummary> = emptyList(),
    val activeItem: HostedItemManifest? = null,
    val pauseReason: PauseReason? = null,
    val actorName: String? = null,
    val statusBanner: String? = null,
    val qrPayloadText: String? = null,
    val hostEndpointIp: String? = null,
    val hostHttpPort: Int? = null,
    val pendingApprovals: List<PendingApprovalUi> = emptyList(),
    val pendingGuestSasCode: String? = null,
    val showDisconnectGracePrompt: Boolean = false,
    val disconnectedPeerNames: List<String> = emptyList(),
    val showBarrierTimeoutBanner: Boolean = false,
    val barrierMissingPeerNames: List<String> = emptyList(),
    val btNudgeMs: Long = 0L,
    val isAppLocked: Boolean = false,
    val errorMessage: String? = null,
    val isolationDetected: Boolean = false,
    val guestCredentials: GuestStreamCredentials? = null,
) {
    val isHost: Boolean get() = active && role == LocalSyncRole.HOST
    val isGuest: Boolean get() = active && role == LocalSyncRole.GUEST

    fun attributionBadge(): String? {
        if (!active) return null
        val actor = actorName ?: "Partner"
        return when (state) {
            LocalSyncSessionState.PAUSED_USER -> "Paused by $actor"
            LocalSyncSessionState.PAUSED_INTERRUPTION -> when (pauseReason) {
                PauseReason.BT_NOISY -> "Paused — $actor disconnected headphones"
                PauseReason.AUDIO_FOCUS -> "Paused — $actor lost audio focus"
                PauseReason.BACKGROUNDED -> "Paused — $actor switched apps"
                PauseReason.SCREEN_LOCK -> "Paused — $actor locked screen"
                PauseReason.APP_LOCK -> "Paused — $actor locked SpatialFin"
                PauseReason.SOURCE_DETACHED -> "USB drive disconnected on $actor"
                PauseReason.PEER_DISCONNECTED -> "Waiting for $actor to reconnect…"
                else -> "Paused by $actor"
            }
            LocalSyncSessionState.BUFFERING_WAIT -> "Waiting for $actor (buffering…)"
            LocalSyncSessionState.COASTING_RECONNECT,
            LocalSyncSessionState.RECONNECTING,
            -> "Reconnecting…"
            else -> null
        }
    }
}

@Serializable
sealed interface LocalSyncPlayerCommand {
    @Serializable
    @SerialName("load_item")
    data class LoadItem(
        val item: HostedItemManifest,
        val startPositionMs: Long,
        val credentials: GuestStreamCredentials? = null,
    ) : LocalSyncPlayerCommand

    @Serializable
    @SerialName("prepare")
    data class PrepareBarrier(
        val barrierSeq: Long,
        val itemSeq: Int,
        val targetPosMs: Long,
        val playbackSpeed: Float,
    ) : LocalSyncPlayerCommand

    @Serializable
    @SerialName("start_at")
    data class StartAt(
        val barrierSeq: Long,
        val targetPosMs: Long,
        val delayMs: Long,
        val playbackSpeed: Float,
    ) : LocalSyncPlayerCommand

    @Serializable
    @SerialName("pause")
    data class Pause(
        val reason: PauseReason,
        val actorName: String?,
    ) : LocalSyncPlayerCommand

    @Serializable
    @SerialName("seek_to")
    data class SeekTo(val positionMs: Long) : LocalSyncPlayerCommand

    @Serializable
    @SerialName("set_speed")
    data class SetSpeedMultiplier(val speed: Float) : LocalSyncPlayerCommand

    @Serializable
    @SerialName("cancel_start")
    data object CancelPendingStart : LocalSyncPlayerCommand

    @Serializable
    @SerialName("end_session")
    data class EndSession(val message: String?) : LocalSyncPlayerCommand
}

@Serializable
sealed interface LocalSyncUiAction {
    @Serializable
    @SerialName("start_host")
    data class StartHost(
        val underlay: LocalSyncUnderlay,
        val mediaUriString: String,
        val title: String,
        val durationMs: Long,
        val mimeType: String,
        val fileExtension: String = "mkv",
        val encryptedAtRest: Boolean = false,
        val startPositionMs: Long = 0L,
        val formFactor: LocalSyncFormFactor = LocalSyncFormFactor.XR,
    ) : LocalSyncUiAction

    @Serializable
    @SerialName("approve_peer")
    data class ApprovePeer(val pairId: String) : LocalSyncUiAction

    @Serializable
    @SerialName("reject_peer")
    data class RejectPeer(val pairId: String) : LocalSyncUiAction

    @Serializable
    @SerialName("continue_solo")
    data object ContinueSolo : LocalSyncUiAction

    @Serializable
    @SerialName("keep_waiting")
    data object KeepWaiting : LocalSyncUiAction

    @Serializable
    @SerialName("set_bt_nudge")
    data class SetBtNudge(val nudgeMs: Long) : LocalSyncUiAction

    @Serializable
    @SerialName("start_lan_discovery")
    data object StartLanDiscovery : LocalSyncUiAction

    @Serializable
    @SerialName("stop_lan_discovery")
    data object StopLanDiscovery : LocalSyncUiAction

    @Serializable
    @SerialName("join_lan_host")
    data class JoinLanHost(
        val hostIp: String,
        val httpPort: Int,
        val formFactor: LocalSyncFormFactor = LocalSyncFormFactor.XR,
    ) : LocalSyncUiAction

    @Serializable
    @SerialName("rotate_qr")
    data object RotateQr : LocalSyncUiAction

    @Serializable
    @SerialName("leave")
    data object Leave : LocalSyncUiAction
}

/**
 * Symmetric bidirectional boundary between `:localsync` (main app process) and `:player:local`
 * (`LocalSyncPlayerCoordinator`, running either in-process on Beam/TV or over `LocalSyncBridgeIpc`
 * inside `:xrplayer`).
 */
interface LocalSyncPlayerBridge {
    val uiState: StateFlow<LocalSyncUiState>
    val statsSnapshot: StateFlow<LocalSyncStatsSnapshot?>
    val commands: SharedFlow<LocalSyncPlayerCommand>

    fun dispatchUiAction(action: LocalSyncUiAction)

    fun onUserPlay(currentPositionMs: Long)
    fun onUserPause(currentPositionMs: Long)
    fun onUserSeek(targetPositionMs: Long)
    fun onUserSkipIntro(targetPositionMs: Long)
    fun onUserSelectItem(itemSeq: Int)
    fun onInterruption(reason: PauseReason, currentPositionMs: Long)
    fun onBufferingChanged(buffering: Boolean, bufferedDurationMs: Long, currentPositionMs: Long)
    fun onBarrierPlayerReady(barrierSeq: Long)
    fun onScheduledStartExecuted(barrierSeq: Long)
    fun onItemEnded()
    fun onDecoderUnsupported(reason: String)
    fun onPositionSample(
        currentPositionMs: Long,
        bufferedDurationMs: Long,
        isPlaying: Boolean,
        isPassthroughAudio: Boolean,
    )
}
