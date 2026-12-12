package dev.jdtech.jellyfin.player.core.splitav

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

data class TheaterHudBanner(
    val code: String,
    val message: String,
    val retryable: Boolean = false,
    val requiresTakeoverConfirm: Boolean = false,
    val requiresRepair: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("code", code)
        put("message", message)
        put("retryable", retryable)
        put("requires_takeover_confirm", requiresTakeoverConfirm)
        put("requires_repair", requiresRepair)
    }

    companion object {
        fun fromJson(obj: JSONObject): TheaterHudBanner = TheaterHudBanner(
            code = obj.optString("code"),
            message = obj.optString("message"),
            retryable = obj.optBoolean("retryable", false),
            requiresTakeoverConfirm = obj.optBoolean("requires_takeover_confirm", false),
            requiresRepair = obj.optBoolean("requires_repair", false),
        )
    }
}

data class TheaterRoomSummaryContract(
    val receiverId: String,
    val roomId: String,
    val roomName: String,
    val layout: String,
    val isCurrent: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("receiver_id", receiverId)
        put("room_id", roomId)
        put("room_name", roomName)
        put("layout", layout)
        put("is_current", isCurrent)
    }

    companion object {
        fun fromJson(obj: JSONObject): TheaterRoomSummaryContract = TheaterRoomSummaryContract(
            receiverId = obj.optString("receiver_id"),
            roomId = obj.optString("room_id"),
            roomName = obj.optString("room_name"),
            layout = obj.optString("layout"),
            isCurrent = obj.optBoolean("is_current", false),
        )
    }
}

enum class TheaterSessionPhase(val wireName: String) {
    IDLE("idle"),
    CONNECTING("connecting"),
    PLAYING("playing"),
    RECOVERING("recovering"),
    RECOVERY_PROMPT("recovery_prompt"),
    FOLDED_BACK_LOCAL("folded_back_local"),
    ;

    val isActiveSession: Boolean
        get() = this == CONNECTING || this == PLAYING || this == RECOVERING

    companion object {
        fun fromWireName(raw: String?, fallbackActive: Boolean = false): TheaterSessionPhase {
            if (raw != null) {
                entries.firstOrNull { it.wireName == raw }?.let { return it }
            }
            return if (fallbackActive) PLAYING else IDLE
        }
    }
}

enum class TheaterAutoSyncState(val wireName: String) {
    IDLE("idle"),
    PREPARING("preparing"),
    CAPTURING("capturing"),
    CORRELATING("correlating"),
    APPLYING("applying"),
    SUCCEEDED("succeeded"),
    FAILED("failed"),
    ;

    val isInProgress: Boolean
        get() = this == PREPARING || this == CAPTURING || this == CORRELATING || this == APPLYING

    companion object {
        fun fromWireName(raw: String?): TheaterAutoSyncState =
            entries.firstOrNull { it.wireName == raw } ?: IDLE
    }
}

data class TheaterAutoSyncStatus(
    val state: TheaterAutoSyncState = TheaterAutoSyncState.IDLE,
    val message: String? = null,
    val canUndo: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("state", state.wireName)
        put("message", message ?: JSONObject.NULL)
        put("can_undo", canUndo)
    }

    companion object {
        fun fromJson(obj: JSONObject): TheaterAutoSyncStatus = TheaterAutoSyncStatus(
            state = TheaterAutoSyncState.fromWireName(obj.optNullableString("state")),
            message = obj.optNullableString("message"),
            canUndo = obj.optBoolean("can_undo", false),
        )
    }
}

data class AutoSyncPreparedReply(
    val syncAttemptId: String,
    val thetaUs: Long = 0L,
    val clockUncertaintyUs: Long = Long.MAX_VALUE,
    val barrierSeq: Long = 0L,
    val armedAtBoottimeUs: Long = 0L,
    val errorCode: String? = null,
    val errorMessage: String? = null,
)

data class AutoSyncReferenceReply(
    val syncAttemptId: String,
    val pcm8kLeI16Bytes: ByteArray = ByteArray(0),
    val refStartAvrUs: Long = 0L,
    val sampleRateHz: Int = 8_000,
    val barrierSeq: Long = 0L,
    val driftEditEpoch: Long = 0L,
    val appliedHwDelayUs: Long = 0L,
    val airFlightUs: Long = 0L,
    val outputMode: String = "lpcm",
    val codecFamily: String = "lpcm",
    val errorCode: String? = null,
    val errorMessage: String? = null,
) {
    fun decodeSamples(): ShortArray {
        val count = pcm8kLeI16Bytes.size / 2
        val out = ShortArray(count)
        for (i in 0 until count) {
            val lo = pcm8kLeI16Bytes[i * 2].toInt() and 0xFF
            val hi = pcm8kLeI16Bytes[i * 2 + 1].toInt()
            out[i] = ((hi shl 8) or lo).toShort()
        }
        return out
    }
}

data class TheaterSessionSnapshot(
    val active: Boolean = false,
    val phase: TheaterSessionPhase = if (active) TheaterSessionPhase.PLAYING else TheaterSessionPhase.IDLE,
    val recoveryAttempt: Int = 0,
    val recoveryRemainingSeconds: Int? = null,
    val canRetryRoom: Boolean = false,
    val serverId: String? = null,
    val serverName: String? = null,
    val sessionId: String? = null,
    val masterVolume: Double = 1.0,
    val maxSafeVolume: Double = 0.90,
    val muted: Boolean = false,
    val eqBypass: Boolean = false,
    val upmixMode: String = "native",
    val hdmiOutputMode: String = "auto",
    val maZoneState: String = "idle",
    val lcrScreenLockEnabled: Boolean = false,
    val anchorUuid: String? = null,
    val anchorToMlpTransform: List<Float>? = null,
    val roomGeometry: RoomGeometryContract? = null,
    val availableRooms: List<TheaterRoomSummaryContract> = emptyList(),
    val telemetry: TheaterAudioTelemetry = TheaterAudioTelemetry(),
    val banner: TheaterHudBanner? = null,
    val lastToast: String? = null,
    val clientDisplayOffsetMs: Int = 0,
    val perCodecDelaysSupported: Boolean = false,
    val liveAutoSyncSupported: Boolean = false,
    val autoSync: TheaterAutoSyncStatus = TheaterAutoSyncStatus(),
) {
    fun toJsonString(): String = JSONObject().apply {
        put("active", phase.isActiveSession)
        put("phase", phase.wireName)
        put("recovery_attempt", recoveryAttempt)
        put("recovery_remaining_seconds", recoveryRemainingSeconds ?: JSONObject.NULL)
        put("can_retry_room", canRetryRoom)
        put("server_id", serverId ?: JSONObject.NULL)
        put("server_name", serverName ?: JSONObject.NULL)
        put("session_id", sessionId ?: JSONObject.NULL)
        put("master_volume", masterVolume)
        put("max_safe_volume", maxSafeVolume)
        put("muted", muted)
        put("eq_bypass", eqBypass)
        put("upmix_mode", upmixMode)
        put("hdmi_output_mode", hdmiOutputMode)
        put("ma_zone_state", maZoneState)
        put("lcr_screen_lock_enabled", lcrScreenLockEnabled)
        put("anchor_uuid", anchorUuid ?: JSONObject.NULL)
        if (anchorToMlpTransform != null) {
            put(
                "anchor_to_mlp_transform",
                JSONArray().apply { anchorToMlpTransform.forEach { put(it.toDouble()) } },
            )
        } else {
            put("anchor_to_mlp_transform", JSONObject.NULL)
        }
        put("room_geometry", roomGeometry?.toJson() ?: JSONObject.NULL)
        put(
            "available_rooms",
            JSONArray().apply { availableRooms.forEach { put(it.toJson()) } },
        )
        put("telemetry", telemetry.toJson())
        put("banner", banner?.toJson() ?: JSONObject.NULL)
        put("last_toast", lastToast ?: JSONObject.NULL)
        put("client_display_offset_ms", clientDisplayOffsetMs)
        put("per_codec_delays_supported", perCodecDelaysSupported)
        put("live_auto_sync_supported", liveAutoSyncSupported)
        put("auto_sync", autoSync.toJson())
    }.toString()

    companion object {
        fun fromJsonString(raw: String): TheaterSessionSnapshot {
            val obj = JSONObject(raw)
            val transform = if (!obj.has("anchor_to_mlp_transform") || obj.isNull("anchor_to_mlp_transform")) {
                null
            } else {
                obj.optJSONArray("anchor_to_mlp_transform")?.let { arr ->
                    List(arr.length()) { i -> arr.optDouble(i, 0.0).toFloat() }
                }
            }
            val roomGeometry = if (!obj.has("room_geometry") || obj.isNull("room_geometry")) {
                null
            } else {
                obj.optJSONObject("room_geometry")?.let(RoomGeometryContract::fromJson)
            }
            val availableRooms = obj.optJSONArray("available_rooms")?.let { arr ->
                buildList {
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { add(TheaterRoomSummaryContract.fromJson(it)) }
                    }
                }
            }.orEmpty()
            val telemetry = obj.optJSONObject("telemetry")?.let(TheaterAudioTelemetry::fromJson)
                ?: TheaterAudioTelemetry()
            val banner = if (!obj.has("banner") || obj.isNull("banner")) {
                null
            } else {
                obj.optJSONObject("banner")?.let(TheaterHudBanner::fromJson)
            }
            val rawActive = obj.optBoolean("active", false)
            val phase = TheaterSessionPhase.fromWireName(
                raw = obj.optNullableString("phase"),
                fallbackActive = rawActive,
            )
            val autoSync = if (!obj.has("auto_sync") || obj.isNull("auto_sync")) {
                TheaterAutoSyncStatus()
            } else {
                obj.optJSONObject("auto_sync")?.let(TheaterAutoSyncStatus::fromJson)
                    ?: TheaterAutoSyncStatus()
            }
            return TheaterSessionSnapshot(
                active = phase.isActiveSession,
                phase = phase,
                recoveryAttempt = obj.optInt("recovery_attempt", 0),
                recoveryRemainingSeconds = obj.optNullableInt("recovery_remaining_seconds"),
                canRetryRoom = obj.optBoolean("can_retry_room", false),
                serverId = obj.optNullableString("server_id"),
                serverName = obj.optNullableString("server_name"),
                sessionId = obj.optNullableString("session_id"),
                masterVolume = obj.optDouble("master_volume", 1.0),
                maxSafeVolume = obj.optDouble("max_safe_volume", 0.90),
                muted = obj.optBoolean("muted", false),
                eqBypass = obj.optBoolean("eq_bypass", false),
                upmixMode = obj.optString("upmix_mode", "native"),
                hdmiOutputMode = obj.optString("hdmi_output_mode", "auto").ifBlank { "auto" },
                maZoneState = obj.optString("ma_zone_state", "idle"),
                lcrScreenLockEnabled = obj.optBoolean("lcr_screen_lock_enabled", false),
                anchorUuid = obj.optNullableString("anchor_uuid"),
                anchorToMlpTransform = transform,
                roomGeometry = roomGeometry,
                availableRooms = availableRooms,
                telemetry = telemetry,
                banner = banner,
                lastToast = obj.optNullableString("last_toast"),
                clientDisplayOffsetMs = obj.optInt("client_display_offset_ms", 0),
                perCodecDelaysSupported = obj.optBoolean("per_codec_delays_supported", false),
                liveAutoSyncSupported = obj.optBoolean("live_auto_sync_supported", false),
                autoSync = autoSync,
            )
        }
    }
}

sealed interface TheaterClientEvent {
    data class BufferingStall(val barrierSeq: Long, val stalled: Boolean) : TheaterClientEvent
    data class AudioTrackChanged(val mediaStreamIndex: Int, val codec: String?) : TheaterClientEvent
    data class MediaItemChanged(
        val itemId: String,
        val mediaSourceId: String?,
        val audioStreamIndex: Int,
    ) : TheaterClientEvent

    data class SetVolume(val volume: Double, val muted: Boolean) : TheaterClientEvent
    data class SetMuted(val muted: Boolean) : TheaterClientEvent
    data class CecVolumeStep(val action: String) : TheaterClientEvent
    data class SetEqBypass(val bypass: Boolean) : TheaterClientEvent
    data class SetUpmixMode(val mode: String) : TheaterClientEvent
    data class SetLcrScreenLockPref(val enabled: Boolean) : TheaterClientEvent
    data class CenterSnap(val durationMs: Int = 200, val gainDbfs: Double = -18.0) : TheaterClientEvent
    data class ConfirmTakeover(val confirm: Boolean) : TheaterClientEvent
    data class SwitchRoom(val receiverId: String) : TheaterClientEvent
    data object ReconnectRequested : TheaterClientEvent
    data object FoldBackRequested : TheaterClientEvent
    data class AdjustTheaterSyncDelay(
        val delayUs: Long,
        val persist: Boolean,
        val source: String = "manual",
        val confidence: Double? = null,
    ) : TheaterClientEvent
    data class ResetTheaterSyncDelays(val key: String? = null) : TheaterClientEvent
    data class SetClientDisplayOffset(val offsetMs: Int) : TheaterClientEvent
    data class AutoSyncStartRequested(
        val syncAttemptId: String,
        val durationMs: Int = 15_000,
    ) : TheaterClientEvent
    data class AutoSyncReferenceRequested(
        val syncAttemptId: String,
        val windowStartAvrUs: Long,
        val windowEndAvrUs: Long,
        val barrierSeq: Long,
    ) : TheaterClientEvent
    data class AutoSyncResult(
        val syncAttemptId: String,
        val accepted: Boolean,
        val withinDeadband: Boolean,
        val rejectReason: String?,
        val measuredLagUs: Long,
        val recommendedHwDelayUs: Long,
        val appliedHwDelayUs: Long,
        val clockUncertaintyUs: Long,
        val refRmsDbfs: Double,
        val micRmsDbfs: Double,
        val psr: Double,
        val subwindowSpreadUs: Long,
        val confidence: Double,
        val micSource: String,
        val routedDeviceType: Int,
        val outputMode: String,
        val codecFamily: String,
    ) : TheaterClientEvent
    data class AutoSyncStatusUpdate(
        val status: TheaterAutoSyncStatus,
    ) : TheaterClientEvent
    data object UndoAutoSyncRequested : TheaterClientEvent

    fun toJsonString(): String = JSONObject().apply {
        when (this@TheaterClientEvent) {
            is BufferingStall -> {
                put("type", TYPE_BUFFERING_STALL)
                put("barrier_seq", barrierSeq)
                put("stalled", stalled)
            }
            is AudioTrackChanged -> {
                put("type", TYPE_AUDIO_TRACK_CHANGED)
                put("media_stream_index", mediaStreamIndex)
                put("codec", codec ?: JSONObject.NULL)
            }
            is MediaItemChanged -> {
                put("type", TYPE_MEDIA_ITEM_CHANGED)
                put("item_id", itemId)
                put("media_source_id", mediaSourceId ?: JSONObject.NULL)
                put("audio_stream_index", audioStreamIndex)
            }
            is SetVolume -> {
                put("type", TYPE_SET_VOLUME)
                put("volume", volume)
                put("muted", muted)
            }
            is SetMuted -> {
                put("type", TYPE_SET_MUTED)
                put("muted", muted)
            }
            is CecVolumeStep -> {
                put("type", TYPE_CEC_VOLUME_STEP)
                put("action", action)
            }
            is SetEqBypass -> {
                put("type", TYPE_SET_EQ_BYPASS)
                put("bypass", bypass)
            }
            is SetUpmixMode -> {
                put("type", TYPE_SET_UPMIX_MODE)
                put("mode", mode)
            }
            is SetLcrScreenLockPref -> {
                put("type", TYPE_SET_LCR_SCREEN_LOCK_PREF)
                put("enabled", enabled)
            }
            is CenterSnap -> {
                put("type", TYPE_CENTER_SNAP)
                put("duration_ms", durationMs)
                put("gain_dbfs", gainDbfs)
            }
            is ConfirmTakeover -> {
                put("type", TYPE_CONFIRM_TAKEOVER)
                put("confirm", confirm)
            }
            is SwitchRoom -> {
                put("type", TYPE_SWITCH_ROOM)
                put("receiver_id", receiverId)
            }
            ReconnectRequested -> put("type", TYPE_RECONNECT_REQUESTED)
            FoldBackRequested -> put("type", TYPE_FOLD_BACK_REQUESTED)
            is AdjustTheaterSyncDelay -> {
                put("type", TYPE_ADJUST_THEATER_SYNC_DELAY)
                put("delay_us", delayUs)
                put("persist", persist)
                put("source", source)
                put("confidence", confidence ?: JSONObject.NULL)
            }
            is ResetTheaterSyncDelays -> {
                put("type", TYPE_RESET_THEATER_SYNC_DELAYS)
                put("key", key ?: JSONObject.NULL)
            }
            is SetClientDisplayOffset -> {
                put("type", TYPE_SET_CLIENT_DISPLAY_OFFSET)
                put("offset_ms", offsetMs)
            }
            is AutoSyncStartRequested -> {
                put("type", TYPE_AUTO_SYNC_START_REQUESTED)
                put("sync_attempt_id", syncAttemptId)
                put("duration_ms", durationMs)
            }
            is AutoSyncReferenceRequested -> {
                put("type", TYPE_AUTO_SYNC_REFERENCE_REQUESTED)
                put("sync_attempt_id", syncAttemptId)
                put("window_start_avr_us", windowStartAvrUs)
                put("window_end_avr_us", windowEndAvrUs)
                put("barrier_seq", barrierSeq)
            }
            is AutoSyncResult -> {
                put("type", TYPE_AUTO_SYNC_RESULT)
                put("sync_attempt_id", syncAttemptId)
                put("accepted", accepted)
                put("within_deadband", withinDeadband)
                put("reject_reason", rejectReason ?: JSONObject.NULL)
                put("measured_lag_us", measuredLagUs)
                put("recommended_hw_delay_us", recommendedHwDelayUs)
                put("applied_hw_delay_us", appliedHwDelayUs)
                put("clock_uncertainty_us", clockUncertaintyUs)
                put("ref_rms_dbfs", refRmsDbfs)
                put("mic_rms_dbfs", micRmsDbfs)
                put("psr", psr)
                put("subwindow_spread_us", subwindowSpreadUs)
                put("confidence", confidence)
                put("mic_source", micSource)
                put("routed_device_type", routedDeviceType)
                put("output_mode", outputMode)
                put("codec_family", codecFamily)
            }
            is AutoSyncStatusUpdate -> {
                put("type", TYPE_AUTO_SYNC_STATUS_UPDATE)
                put("status", status.toJson())
            }
            UndoAutoSyncRequested -> put("type", TYPE_UNDO_AUTO_SYNC_REQUESTED)
        }
    }.toString()

    companion object {
        const val LOCAL_AUDIO_RECEIVER_ID: String = "__local_audio__"

        private const val TYPE_BUFFERING_STALL = "buffering_stall"
        private const val TYPE_AUDIO_TRACK_CHANGED = "audio_track_changed"
        private const val TYPE_MEDIA_ITEM_CHANGED = "media_item_changed"
        private const val TYPE_SET_VOLUME = "set_volume"
        private const val TYPE_SET_MUTED = "set_muted"
        private const val TYPE_CEC_VOLUME_STEP = "cec_volume_step"
        private const val TYPE_SET_EQ_BYPASS = "set_eq_bypass"
        private const val TYPE_SET_UPMIX_MODE = "set_upmix_mode"
        private const val TYPE_SET_LCR_SCREEN_LOCK_PREF = "set_lcr_screen_lock_pref"
        private const val TYPE_CENTER_SNAP = "center_snap"
        private const val TYPE_CONFIRM_TAKEOVER = "confirm_takeover"
        private const val TYPE_SWITCH_ROOM = "switch_room"
        private const val TYPE_RECONNECT_REQUESTED = "reconnect_requested"
        private const val TYPE_FOLD_BACK_REQUESTED = "fold_back_requested"
        private const val TYPE_ADJUST_THEATER_SYNC_DELAY = "adjust_theater_sync_delay"
        private const val TYPE_RESET_THEATER_SYNC_DELAYS = "reset_theater_sync_delays"
        private const val TYPE_SET_CLIENT_DISPLAY_OFFSET = "set_client_display_offset"
        private const val TYPE_AUTO_SYNC_START_REQUESTED = "auto_sync_start_requested"
        private const val TYPE_AUTO_SYNC_REFERENCE_REQUESTED = "auto_sync_reference_requested"
        private const val TYPE_AUTO_SYNC_RESULT = "auto_sync_result"
        private const val TYPE_AUTO_SYNC_STATUS_UPDATE = "auto_sync_status_update"
        private const val TYPE_UNDO_AUTO_SYNC_REQUESTED = "undo_auto_sync_requested"

        fun fromJsonString(raw: String): TheaterClientEvent {
            val obj = JSONObject(raw)
            return when (val type = obj.getString("type")) {
                TYPE_BUFFERING_STALL -> BufferingStall(
                    barrierSeq = obj.optLong("barrier_seq", 0L),
                    stalled = obj.optBoolean("stalled", true),
                )
                TYPE_AUDIO_TRACK_CHANGED -> AudioTrackChanged(
                    mediaStreamIndex = obj.getInt("media_stream_index"),
                    codec = obj.optNullableString("codec"),
                )
                TYPE_MEDIA_ITEM_CHANGED -> MediaItemChanged(
                    itemId = obj.getString("item_id"),
                    mediaSourceId = obj.optNullableString("media_source_id"),
                    audioStreamIndex = obj.getInt("audio_stream_index"),
                )
                TYPE_SET_VOLUME -> SetVolume(
                    volume = obj.getDouble("volume"),
                    muted = obj.optBoolean("muted", false),
                )
                TYPE_SET_MUTED -> SetMuted(muted = obj.getBoolean("muted"))
                TYPE_CEC_VOLUME_STEP -> CecVolumeStep(action = obj.getString("action"))
                TYPE_SET_EQ_BYPASS -> SetEqBypass(bypass = obj.getBoolean("bypass"))
                TYPE_SET_UPMIX_MODE -> SetUpmixMode(mode = obj.getString("mode"))
                TYPE_SET_LCR_SCREEN_LOCK_PREF -> SetLcrScreenLockPref(
                    enabled = obj.getBoolean("enabled"),
                )
                TYPE_CENTER_SNAP -> CenterSnap(
                    durationMs = obj.optInt("duration_ms", 200),
                    gainDbfs = obj.optDouble("gain_dbfs", -18.0),
                )
                TYPE_CONFIRM_TAKEOVER -> ConfirmTakeover(
                    confirm = obj.optBoolean("confirm", false),
                )
                TYPE_SWITCH_ROOM -> SwitchRoom(
                    receiverId = obj.getString("receiver_id"),
                )
                TYPE_RECONNECT_REQUESTED -> ReconnectRequested
                TYPE_FOLD_BACK_REQUESTED -> FoldBackRequested
                TYPE_ADJUST_THEATER_SYNC_DELAY -> AdjustTheaterSyncDelay(
                    delayUs = obj.getLong("delay_us"),
                    persist = obj.optBoolean("persist", false),
                    source = obj.optString("source", "manual").ifBlank { "manual" },
                    confidence = if (!obj.has("confidence") || obj.isNull("confidence")) {
                        null
                    } else {
                        obj.optDouble("confidence").takeUnless { it.isNaN() }
                    },
                )
                TYPE_RESET_THEATER_SYNC_DELAYS -> ResetTheaterSyncDelays(
                    key = obj.optNullableString("key"),
                )
                TYPE_SET_CLIENT_DISPLAY_OFFSET -> SetClientDisplayOffset(
                    offsetMs = obj.getInt("offset_ms"),
                )
                TYPE_AUTO_SYNC_START_REQUESTED -> AutoSyncStartRequested(
                    syncAttemptId = obj.getString("sync_attempt_id"),
                    durationMs = obj.optInt("duration_ms", 15_000),
                )
                TYPE_AUTO_SYNC_REFERENCE_REQUESTED -> AutoSyncReferenceRequested(
                    syncAttemptId = obj.getString("sync_attempt_id"),
                    windowStartAvrUs = obj.getLong("window_start_avr_us"),
                    windowEndAvrUs = obj.getLong("window_end_avr_us"),
                    barrierSeq = obj.getLong("barrier_seq"),
                )
                TYPE_AUTO_SYNC_RESULT -> AutoSyncResult(
                    syncAttemptId = obj.getString("sync_attempt_id"),
                    accepted = obj.optBoolean("accepted", false),
                    withinDeadband = obj.optBoolean("within_deadband", false),
                    rejectReason = obj.optNullableString("reject_reason"),
                    measuredLagUs = obj.optLong("measured_lag_us", 0L),
                    recommendedHwDelayUs = obj.optLong("recommended_hw_delay_us", 0L),
                    appliedHwDelayUs = obj.optLong("applied_hw_delay_us", 0L),
                    clockUncertaintyUs = obj.optLong("clock_uncertainty_us", 0L),
                    refRmsDbfs = obj.optDouble("ref_rms_dbfs", -96.0),
                    micRmsDbfs = obj.optDouble("mic_rms_dbfs", -96.0),
                    psr = obj.optDouble("psr", 0.0),
                    subwindowSpreadUs = obj.optLong("subwindow_spread_us", 0L),
                    confidence = obj.optDouble("confidence", 0.0),
                    micSource = obj.optString("mic_source", "MIC"),
                    routedDeviceType = obj.optInt("routed_device_type", -1),
                    outputMode = obj.optString("output_mode", "lpcm"),
                    codecFamily = obj.optString("codec_family", "lpcm"),
                )
                TYPE_AUTO_SYNC_STATUS_UPDATE -> AutoSyncStatusUpdate(
                    status = obj.optJSONObject("status")?.let(TheaterAutoSyncStatus::fromJson)
                        ?: TheaterAutoSyncStatus(),
                )
                TYPE_UNDO_AUTO_SYNC_REQUESTED -> UndoAutoSyncRequested
                else -> throw IllegalArgumentException("Unknown TheaterClientEvent type: $type")
            }
        }
    }
}

/** Shared Theater Audio HUD helpers used across XR, Beam, and TV player overlays. */
object TheaterHudHelpers {
    val UPMIX_CYCLE: List<String> = listOf(
        "native",
        "all_channel_stereo",
        "dts_height_upmix",
        "neural_height",
    )

    fun nextUpmixMode(current: String): String {
        val idx = UPMIX_CYCLE.indexOf(current)
        return UPMIX_CYCLE[(idx + 1) % UPMIX_CYCLE.size]
    }

    fun upmixModeLabel(mode: String): String = when (mode) {
        "all_channel_stereo" -> "Upmix: All-Ch"
        "dts_height_upmix" -> "Upmix: Height"
        "neural_height" -> "Upmix: Neural"
        else -> "Upmix: Native"
    }

    /** Formats live Atmos/OAMD, HDMI bitstream, or bed-fallback status for the player HUD and Stats for Nerds. */
    fun formatAtmosBadge(telemetry: TheaterAudioTelemetry): String? = when {
        telemetry.fallbackActive -> {
            val reason = telemetry.fallbackReason?.takeIf { it.isNotBlank() }
            if (reason != null) "Bed Fallback ($reason)" else "Bed Fallback"
        }
        telemetry.rendererMode == "hdmi_bitstream" -> when (telemetry.bitstreamCodec) {
            "truehd-atmos" -> "TrueHD Atmos · Bitstream"
            "eac3-joc" -> "Dolby Atmos · Bitstream"
            "dtsx" -> "DTS:X · Bitstream"
            "truehd" -> "TrueHD · Bitstream"
            "eac3" -> "E-AC-3 · Bitstream"
            "ac3" -> "AC-3 · Bitstream"
            "dts" -> "DTS · Bitstream"
            "dts-hd" -> "DTS-HD · Bitstream"
            else -> "HDMI Bitstream"
        }
        telemetry.rendererMode == "truehd_vbap" -> {
            val objs = telemetry.activeOamdObjects
            if (objs != null && objs > 0) "Atmos VBAP · $objs obj" else "Atmos VBAP"
        }
        telemetry.rendererMode == "eac3_joc" -> {
            val objs = telemetry.activeOamdObjects
            if (objs != null && objs > 0) "Atmos JOC · $objs obj" else "Atmos JOC"
        }
        else -> null
    }

    /** Formats the shared volume control status pill/label across XR, Beam, and TV HUDs. */
    fun formatVolumeControlLabel(
        volumeControl: String,
        masterVolume: Double,
        muted: Boolean,
    ): String = when (volumeControl) {
        "hardware_fixed" -> "Hardware Volume (Soundbar Remote)"
        "cec" -> "HDMI-CEC Volume"
        else -> if (muted) "Muted" else "Vol ${(masterVolume * 100).toInt()}%"
    }

    /**
     * Maps server fault `(stage, code)` pairs onto user-facing recovery copy per Phase 1 §1.4.
     */
    fun formatFaultMessage(
        stage: String?,
        code: String?,
        roomName: String,
        deviceLabel: String = "Device",
    ): String {
        val room = roomName.ifBlank { "Theater Room" }
        val normalizedCode = code?.lowercase().orEmpty()
        val normalizedStage = stage?.lowercase().orEmpty()
        return when (normalizedCode) {
            "http_timeout", "http_reset", "http_5xx", "http_truncated" ->
                "Connection to media server interrupted — reconnecting to $room…"
            "http_auth", "http_not_found", "ssrf_rejected" ->
                "Media stream unavailable for $room. Switch to $deviceLabel Audio or retry."
            "decode_error", "codec_unsupported", "fatal_decode_error" ->
                "$room could not decode this audio track. Switch to $deviceLabel Audio."
            "alsa_xrun", "alsa_io", "alsa_stalled" ->
                "HDMI audio output stalled on $room — reconnecting…"
            "hdmi_unplugged", "alsa_open_failed" ->
                "HDMI output unavailable on $room. Check soundbar power or switch to $deviceLabel Audio."
            "critical_speaker_offline", "speaker_offline_critical" ->
                "Front speaker offline in $room — waiting to reconnect…"
            "taken_over" ->
                "$room is now playing from another device."
            "ws_disconnected", "disconnected" ->
                "Lost connection to $room — reconnecting…"
            else -> when (normalizedStage) {
                "ingest" -> "Connection to media server interrupted — reconnecting to $room…"
                "decode" -> "$room could not decode this audio track. Switch to $deviceLabel Audio."
                "alsa" -> "HDMI audio output stalled on $room — reconnecting…"
                "speaker" -> "Front speaker offline in $room — waiting to reconnect…"
                "transport" -> "Lost connection to $room — reconnecting…"
                else -> "Reconnecting to $room audio…"
            }
        }
    }

    /** Formats the primary retry button label for the active recovery phase. */
    fun retryButtonLabel(phase: TheaterSessionPhase, roomName: String?): String {
        val room = roomName?.takeIf { it.isNotBlank() } ?: "Room"
        return when (phase) {
            TheaterSessionPhase.RECOVERING -> "Retry Now"
            else -> "Retry $room"
        }
    }

    /** Formats the local fallback button label for the active form factor (`Tablet`/`Phone`/`Headset`/`TV`). */
    fun switchToLocalAudioLabel(deviceLabel: String): String =
        "Switch to ${deviceLabel.ifBlank { "Device" }} Audio"
}

/**
 * Shared Theater Audio snapshot/event bridge. Runs directly in-process for Beam and is mirrored
 * across `SplitAvBridgeIpc` (`MSG_THEATER_SNAPSHOT` / `MSG_THEATER_EVENT`) for `:xrplayer`.
 */
object SplitAvTheaterBridge {
    private val _snapshot = MutableStateFlow<TheaterSessionSnapshot?>(null)
    val snapshot: StateFlow<TheaterSessionSnapshot?> = _snapshot.asStateFlow()

    private val _clientEvents = MutableSharedFlow<TheaterClientEvent>(
        replay = 0,
        extraBufferCapacity = 32,
    )
    val clientEvents: SharedFlow<TheaterClientEvent> = _clientEvents.asSharedFlow()

    private val _autoSyncPrepared = MutableSharedFlow<AutoSyncPreparedReply>(
        replay = 0,
        extraBufferCapacity = 8,
    )
    val autoSyncPrepared: SharedFlow<AutoSyncPreparedReply> = _autoSyncPrepared.asSharedFlow()

    private val _autoSyncReference = MutableSharedFlow<AutoSyncReferenceReply>(
        replay = 0,
        extraBufferCapacity = 4,
    )
    val autoSyncReference: SharedFlow<AutoSyncReferenceReply> = _autoSyncReference.asSharedFlow()

    @Volatile
    private var outboundEventForwarder: ((TheaterClientEvent) -> Unit)? = null

    fun updateSnapshot(snapshot: TheaterSessionSnapshot?) {
        _snapshot.value = snapshot
    }

    fun emitAutoSyncPrepared(reply: AutoSyncPreparedReply) {
        _autoSyncPrepared.tryEmit(reply)
    }

    fun emitAutoSyncReference(reply: AutoSyncReferenceReply) {
        _autoSyncReference.tryEmit(reply)
    }

    fun setOutboundEventForwarder(forwarder: ((TheaterClientEvent) -> Unit)?) {
        outboundEventForwarder = forwarder
    }

    fun emitClientEvent(event: TheaterClientEvent) {
        val forwarder = outboundEventForwarder
        if (forwarder != null) {
            forwarder(event)
        } else {
            _clientEvents.tryEmit(event)
        }
    }
}
