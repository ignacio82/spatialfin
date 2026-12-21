package dev.spatialfin.localsync.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

object LocalSyncProtocol {
    const val PROTOCOL_VERSION: Int = 1
    const val MIN_SUPPORTED_VERSION: Int = 1
    const val MAX_GUESTS: Int = 4
    const val AUTH_HEADER_NAME: String = "X-SyncPlay-Token"
    const val NSD_SERVICE_TYPE: String = "_spatialfin-watch._tcp."

    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        classDiscriminator = "type"
    }
}

@Serializable
enum class LocalSyncUnderlay {
    @SerialName("lan")
    LAN,

    @SerialName("hotspot")
    HOTSPOT,
}

@Serializable
enum class HotspotSecurityType {
    @SerialName("WPA2")
    WPA2,

    @SerialName("WPA3_SAE")
    WPA3_SAE,
}

@Serializable
enum class LocalSyncFormFactor {
    @SerialName("beam")
    BEAM,

    @SerialName("xr")
    XR,

    @SerialName("tv")
    TV,
}

@Serializable
enum class LocalSyncRole {
    @SerialName("none")
    NONE,

    @SerialName("host")
    HOST,

    @SerialName("guest")
    GUEST,
}

@Serializable
enum class LocalSyncSessionState {
    @SerialName("IDLE")
    IDLE,

    @SerialName("LOBBY")
    LOBBY,

    @SerialName("PREPARING_BARRIER")
    PREPARING_BARRIER,

    @SerialName("SCHEDULED_START")
    SCHEDULED_START,

    @SerialName("PLAYING")
    PLAYING,

    @SerialName("COASTING_RECONNECT")
    COASTING_RECONNECT,

    @SerialName("PAUSED_USER")
    PAUSED_USER,

    @SerialName("PAUSED_INTERRUPTION")
    PAUSED_INTERRUPTION,

    @SerialName("BUFFERING_WAIT")
    BUFFERING_WAIT,

    @SerialName("RECONNECTING")
    RECONNECTING,

    @SerialName("ENDED")
    ENDED,
}

@Serializable
enum class PauseReason {
    @SerialName("USER")
    USER,

    @SerialName("BT_NOISY")
    BT_NOISY,

    @SerialName("AUDIO_FOCUS")
    AUDIO_FOCUS,

    @SerialName("BACKGROUNDED")
    BACKGROUNDED,

    @SerialName("SCREEN_LOCK")
    SCREEN_LOCK,

    @SerialName("APP_LOCK")
    APP_LOCK,

    @SerialName("SOURCE_DETACHED")
    SOURCE_DETACHED,

    @SerialName("BUFFERING")
    BUFFERING,

    @SerialName("PEER_DISCONNECTED")
    PEER_DISCONNECTED,
}

@Serializable
enum class TransportAction {
    @SerialName("PLAY")
    PLAY,

    @SerialName("PAUSE")
    PAUSE,

    @SerialName("SEEK")
    SEEK,

    @SerialName("SKIP_INTRO")
    SKIP_INTRO,

    @SerialName("SELECT_ITEM")
    SELECT_ITEM,
}

@Serializable
enum class LeaveReason {
    @SerialName("USER_EXIT")
    USER_EXIT,

    @SerialName("APP_TERMINATING")
    APP_TERMINATING,

    @SerialName("CODEC_UNSUPPORTED")
    CODEC_UNSUPPORTED,
}

@Serializable
enum class RejectCode {
    @SerialName("STALE_EPOCH")
    STALE_EPOCH,

    @SerialName("INVALID_STATE")
    INVALID_STATE,
}

@Serializable
data class QrPairingPayload(
    val v: Int = LocalSyncProtocol.PROTOCOL_VERSION,
    val minSupportedVersion: Int = LocalSyncProtocol.MIN_SUPPORTED_VERSION,
    val mode: LocalSyncUnderlay = LocalSyncUnderlay.HOTSPOT,
    val sid: String,
    val ssid: String? = null,
    val psk: String? = null,
    val secType: HotspotSecurityType? = null,
    val bssid: String? = null,
    val ip: String,
    val port: Int,
    val spki: String,
    val sec: String,
    val capabilities: List<String> = DEFAULT_CAPABILITIES,
) {
    companion object {
        val DEFAULT_CAPABILITIES: List<String> = listOf("fonts_bundle_v1", "coasting_reconnect_v1")
    }
}

@Serializable
data class QrPairRequest(
    val v: Int = LocalSyncProtocol.PROTOCOL_VERSION,
    val deviceName: String,
    val formFactor: LocalSyncFormFactor = LocalSyncFormFactor.BEAM,
    val sec: String,
)

@Serializable
data class PairStartRequest(
    val v: Int = LocalSyncProtocol.PROTOCOL_VERSION,
    val deviceName: String,
    val formFactor: LocalSyncFormFactor = LocalSyncFormFactor.BEAM,
    val clientCommit: String,
)

@Serializable
data class PairStartResponse(
    val pairId: String,
    val serverNonce: String,
    val sessionId: String,
)

@Serializable
data class PairConfirmRequest(
    val pairId: String,
    val clientNonce: String,
)

@Serializable
enum class PairStatus {
    @SerialName("pending")
    PENDING,

    @SerialName("approved")
    APPROVED,

    @SerialName("rejected")
    REJECTED,

    @SerialName("expired")
    EXPIRED,
}

@Serializable
data class PairStatusResponse(
    val status: PairStatus,
    val peerId: String? = null,
    val sessionToken: String? = null,
    val wsPort: Int? = null,
    val sessionId: String? = null,
)

@Serializable
data class SupportedCodecTuple(
    val mimeType: String,
    val profile: Int = -1,
    val level: Int = -1,
)

@Serializable
data class HostedStreamLabel(
    val index: Int,
    val type: String, // "video", "audio", "subtitle"
    val codec: String? = null,
    val language: String? = null,
    val title: String? = null,
    val displayTitle: String? = null,
    val isDefault: Boolean = false,
    val isForced: Boolean = false,
    val channels: Int? = null,
)

@Serializable
data class HostedSubtitleRef(
    val index: Int,
    val path: String,
    val mimeType: String,
    val language: String? = null,
    val title: String? = null,
    val isForced: Boolean = false,
)

@Serializable
data class HostedChapterRef(
    val name: String,
    val startPositionMs: Long,
)

@Serializable
data class HostedItemManifest(
    val itemSeq: Int,
    val mediaRevision: Long,
    val opaqueId: String,
    val title: String,
    val seriesName: String? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val durationMs: Long,
    val byteLength: Long,
    val mimeType: String,
    val fileExtension: String = "mkv",
    val encryptedAtRest: Boolean = false,
    val mediaStreams: List<HostedStreamLabel> = emptyList(),
    val externalSubtitles: List<HostedSubtitleRef> = emptyList(),
    val fontBundlePath: String? = null,
    val chapters: List<HostedChapterRef> = emptyList(),
)

@Serializable
data class SessionManifest(
    val v: Int = LocalSyncProtocol.PROTOCOL_VERSION,
    val minSupportedVersion: Int = LocalSyncProtocol.MIN_SUPPORTED_VERSION,
    val sessionId: String,
    val hostName: String,
    val capabilities: List<String> = QrPairingPayload.DEFAULT_CAPABILITIES,
    val activeItem: HostedItemManifest? = null,
)

@Serializable
data class PeerSummary(
    val peerId: String,
    val deviceName: String,
    val formFactor: LocalSyncFormFactor,
    val isHost: Boolean = false,
    val connected: Boolean = true,
    val buffering: Boolean = false,
    val rttMs: Long? = null,
)

@Serializable
sealed interface SyncWsMessage {
    val v: Int
    val minSupportedVersion: Int
    val sessionId: String
    val peerId: String
    val stateEpoch: Long
    val commandId: String

    @Serializable
    @SerialName("HELLO")
    data class Hello(
        override val v: Int = LocalSyncProtocol.PROTOCOL_VERSION,
        override val minSupportedVersion: Int = LocalSyncProtocol.MIN_SUPPORTED_VERSION,
        override val sessionId: String,
        override val peerId: String,
        override val stateEpoch: Long = 0L,
        override val commandId: String,
        val deviceName: String,
        val formFactor: LocalSyncFormFactor,
        val supportedCodecs: List<SupportedCodecTuple> = emptyList(),
        val appVersion: String = "",
        val capabilities: List<String> = QrPairingPayload.DEFAULT_CAPABILITIES,
    ) : SyncWsMessage

    @Serializable
    @SerialName("SESSION_STATE")
    data class SessionState(
        override val v: Int = LocalSyncProtocol.PROTOCOL_VERSION,
        override val minSupportedVersion: Int = LocalSyncProtocol.MIN_SUPPORTED_VERSION,
        override val sessionId: String,
        override val peerId: String,
        override val stateEpoch: Long,
        override val commandId: String,
        val peers: List<PeerSummary>,
        val state: LocalSyncSessionState,
        val pauseReason: PauseReason? = null,
        val actorName: String? = null,
        val activeItem: HostedItemManifest? = null,
        val graceUntilHostMonoMs: Long? = null,
    ) : SyncWsMessage

    @Serializable
    @SerialName("CLOCK_PING")
    data class ClockPing(
        override val v: Int = LocalSyncProtocol.PROTOCOL_VERSION,
        override val minSupportedVersion: Int = LocalSyncProtocol.MIN_SUPPORTED_VERSION,
        override val sessionId: String,
        override val peerId: String,
        override val stateEpoch: Long = 0L,
        override val commandId: String,
        val t1: Long,
    ) : SyncWsMessage

    @Serializable
    @SerialName("CLOCK_PONG")
    data class ClockPong(
        override val v: Int = LocalSyncProtocol.PROTOCOL_VERSION,
        override val minSupportedVersion: Int = LocalSyncProtocol.MIN_SUPPORTED_VERSION,
        override val sessionId: String,
        override val peerId: String,
        override val stateEpoch: Long = 0L,
        override val commandId: String,
        val t1: Long,
        val t2: Long,
        val t3: Long,
    ) : SyncWsMessage

    @Serializable
    @SerialName("LOAD_ITEM")
    data class LoadItem(
        override val v: Int = LocalSyncProtocol.PROTOCOL_VERSION,
        override val minSupportedVersion: Int = LocalSyncProtocol.MIN_SUPPORTED_VERSION,
        override val sessionId: String,
        override val peerId: String,
        override val stateEpoch: Long,
        override val commandId: String,
        val item: HostedItemManifest,
        val startPositionMs: Long = 0L,
    ) : SyncWsMessage

    @Serializable
    @SerialName("PREPARE")
    data class Prepare(
        override val v: Int = LocalSyncProtocol.PROTOCOL_VERSION,
        override val minSupportedVersion: Int = LocalSyncProtocol.MIN_SUPPORTED_VERSION,
        override val sessionId: String,
        override val peerId: String,
        override val stateEpoch: Long,
        override val commandId: String,
        val barrierSeq: Long,
        val itemSeq: Int,
        val targetPosMs: Long,
        val playbackSpeed: Float = 1.0f,
    ) : SyncWsMessage

    @Serializable
    @SerialName("READY")
    data class Ready(
        override val v: Int = LocalSyncProtocol.PROTOCOL_VERSION,
        override val minSupportedVersion: Int = LocalSyncProtocol.MIN_SUPPORTED_VERSION,
        override val sessionId: String,
        override val peerId: String,
        override val stateEpoch: Long,
        override val commandId: String,
        val barrierSeq: Long,
        val codecSupported: Boolean = true,
        val unsupportedReason: String? = null,
    ) : SyncWsMessage

    @Serializable
    @SerialName("START_AT")
    data class StartAt(
        override val v: Int = LocalSyncProtocol.PROTOCOL_VERSION,
        override val minSupportedVersion: Int = LocalSyncProtocol.MIN_SUPPORTED_VERSION,
        override val sessionId: String,
        override val peerId: String,
        override val stateEpoch: Long,
        override val commandId: String,
        val barrierSeq: Long,
        val targetPosMs: Long,
        val startHostMonoMs: Long,
        val playbackSpeed: Float = 1.0f,
    ) : SyncWsMessage

    @Serializable
    @SerialName("TRANSPORT_REQ")
    data class TransportRequest(
        override val v: Int = LocalSyncProtocol.PROTOCOL_VERSION,
        override val minSupportedVersion: Int = LocalSyncProtocol.MIN_SUPPORTED_VERSION,
        override val sessionId: String,
        override val peerId: String,
        override val stateEpoch: Long,
        override val commandId: String,
        val action: TransportAction,
        val posMs: Long? = null,
        val itemSeq: Int? = null,
        val reason: PauseReason = PauseReason.USER,
    ) : SyncWsMessage

    @Serializable
    @SerialName("BUFFERING_STATE")
    data class BufferingState(
        override val v: Int = LocalSyncProtocol.PROTOCOL_VERSION,
        override val minSupportedVersion: Int = LocalSyncProtocol.MIN_SUPPORTED_VERSION,
        override val sessionId: String,
        override val peerId: String,
        override val stateEpoch: Long,
        override val commandId: String,
        val buffering: Boolean,
        val bufferedDurationMs: Long,
    ) : SyncWsMessage

    @Serializable
    @SerialName("LEAVE")
    data class Leave(
        override val v: Int = LocalSyncProtocol.PROTOCOL_VERSION,
        override val minSupportedVersion: Int = LocalSyncProtocol.MIN_SUPPORTED_VERSION,
        override val sessionId: String,
        override val peerId: String,
        override val stateEpoch: Long,
        override val commandId: String,
        val reason: LeaveReason = LeaveReason.USER_EXIT,
    ) : SyncWsMessage

    @Serializable
    @SerialName("COMMAND_REJECTED")
    data class CommandRejected(
        override val v: Int = LocalSyncProtocol.PROTOCOL_VERSION,
        override val minSupportedVersion: Int = LocalSyncProtocol.MIN_SUPPORTED_VERSION,
        override val sessionId: String,
        override val peerId: String,
        override val stateEpoch: Long,
        override val commandId: String,
        val rejectedCommandId: String,
        val code: RejectCode,
        val message: String? = null,
    ) : SyncWsMessage

    @Serializable
    @SerialName("HEARTBEAT")
    data class Heartbeat(
        override val v: Int = LocalSyncProtocol.PROTOCOL_VERSION,
        override val minSupportedVersion: Int = LocalSyncProtocol.MIN_SUPPORTED_VERSION,
        override val sessionId: String,
        override val peerId: String,
        override val stateEpoch: Long,
        override val commandId: String,
        val playing: Boolean,
        val itemSeq: Int,
        val hostMediaPosMs: Long,
        val hostMonoMs: Long,
        val playbackSpeed: Float = 1.0f,
    ) : SyncWsMessage
}
