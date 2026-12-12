package dev.jdtech.jellyfin.player.core.splitav

import org.json.JSONObject

/**
 * Live Theater Audio telemetry surfaced inside XR `PlaybackStatsOverlay` and diagnostic logs.
 */
data class TheaterAudioTelemetry(
    val sessionId: String? = null,
    val state: String = "idle",
    val driftUs: Long = 0L,
    val resamplerPpm: Double = 0.0,
    val clockUncertaintyUs: Long = 0L,
    val tPlayLaunchErrorUs: Long? = null,
    val dspGroupDelayUs: Long = 0L,
    val codecActive: String? = null,
    val rendererMode: String? = null,
    val activeDecodeChain: String? = null,
    val activeOamdObjects: Int? = null,
    val eqBypass: Boolean = false,
    val degradedSpeaker: String? = null,
    val fallbackActive: Boolean = false,
    val fallbackReason: String? = null,
    val bitstreamCodec: String? = null,
    val volumeControl: String = "software",
    val hdmiRouteReason: String? = null,
    val pipelineHealth: String? = null,
    val lastFaultStage: String? = null,
    val lastFaultCode: String? = null,
    val httpRetries: Long = 0L,
    val decodeSkips: Long = 0L,
    val alsaXruns: Long = 0L,
    val alsaReopens: Long = 0L,
    val effectiveHwDelayUs: Long? = null,
    val hwDelaySource: String? = null,
    val delayKey: String? = null,
    val actualPrerollUs: Long = 0L,
    val maxAirFlightUs: Long = 0L,
    val totalLeadUs: Long = 0L,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("session_id", sessionId ?: JSONObject.NULL)
        put("state", state)
        put("drift_us", driftUs)
        put("resampler_ppm", resamplerPpm)
        put("clock_uncertainty_us", clockUncertaintyUs)
        put("t_play_launch_error_us", tPlayLaunchErrorUs ?: JSONObject.NULL)
        put("dsp_group_delay_us", dspGroupDelayUs)
        put("codec_active", codecActive ?: JSONObject.NULL)
        put("renderer_mode", rendererMode ?: JSONObject.NULL)
        put("active_decode_chain", activeDecodeChain ?: JSONObject.NULL)
        put("active_oamd_objects", activeOamdObjects ?: JSONObject.NULL)
        put("eq_bypass", eqBypass)
        put("degraded_speaker", degradedSpeaker ?: JSONObject.NULL)
        put("fallback_active", fallbackActive)
        put("fallback_reason", fallbackReason ?: JSONObject.NULL)
        put("bitstream_codec", bitstreamCodec ?: JSONObject.NULL)
        put("volume_control", volumeControl)
        put("hdmi_route_reason", hdmiRouteReason ?: JSONObject.NULL)
        put("pipeline_health", pipelineHealth ?: JSONObject.NULL)
        put("last_fault_stage", lastFaultStage ?: JSONObject.NULL)
        put("last_fault_code", lastFaultCode ?: JSONObject.NULL)
        put("http_retries", httpRetries)
        put("decode_skips", decodeSkips)
        put("alsa_xruns", alsaXruns)
        put("alsa_reopens", alsaReopens)
        put("effective_hw_delay_us", effectiveHwDelayUs ?: JSONObject.NULL)
        put("hw_delay_source", hwDelaySource ?: JSONObject.NULL)
        put("delay_key", delayKey ?: JSONObject.NULL)
        put("actual_preroll_us", actualPrerollUs)
        put("max_air_flight_us", maxAirFlightUs)
        put("total_lead_us", totalLeadUs)
    }

    companion object {
        fun fromJson(obj: JSONObject): TheaterAudioTelemetry = TheaterAudioTelemetry(
            sessionId = obj.optNullableString("session_id"),
            state = obj.optString("state", "idle"),
            driftUs = obj.optLong("drift_us", 0L),
            resamplerPpm = obj.optDouble("resampler_ppm", 0.0),
            clockUncertaintyUs = obj.optLong("clock_uncertainty_us", 0L),
            tPlayLaunchErrorUs = obj.optNullableLong("t_play_launch_error_us"),
            dspGroupDelayUs = obj.optLong("dsp_group_delay_us", 0L),
            codecActive = obj.optNullableString("codec_active"),
            rendererMode = obj.optNullableString("renderer_mode"),
            activeDecodeChain = obj.optNullableString("active_decode_chain"),
            activeOamdObjects = obj.optNullableInt("active_oamd_objects"),
            eqBypass = obj.optBoolean("eq_bypass", false),
            degradedSpeaker = obj.optNullableString("degraded_speaker"),
            fallbackActive = obj.optBoolean("fallback_active", false),
            fallbackReason = obj.optNullableString("fallback_reason"),
            bitstreamCodec = obj.optNullableString("bitstream_codec"),
            volumeControl = obj.optString("volume_control", "software").ifBlank { "software" },
            hdmiRouteReason = obj.optNullableString("hdmi_route_reason"),
            pipelineHealth = obj.optNullableString("pipeline_health"),
            lastFaultStage = obj.optNullableString("last_fault_stage"),
            lastFaultCode = obj.optNullableString("last_fault_code"),
            httpRetries = obj.optLong("http_retries", 0L),
            decodeSkips = obj.optLong("decode_skips", 0L),
            alsaXruns = obj.optLong("alsa_xruns", 0L),
            alsaReopens = obj.optLong("alsa_reopens", 0L),
            effectiveHwDelayUs = obj.optNullableLong("effective_hw_delay_us"),
            hwDelaySource = obj.optNullableString("hw_delay_source"),
            delayKey = obj.optNullableString("delay_key"),
            actualPrerollUs = obj.optLong("actual_preroll_us", 0L),
            maxAirFlightUs = obj.optLong("max_air_flight_us", 0L),
            totalLeadUs = obj.optLong("total_lead_us", 0L),
        )
    }
}

internal fun JSONObject.optNullableString(key: String): String? =
    if (!has(key) || isNull(key)) null else optString(key).takeIf { it.isNotEmpty() }

internal fun JSONObject.optNullableLong(key: String): Long? =
    if (!has(key) || isNull(key)) null else optLong(key)

internal fun JSONObject.optNullableInt(key: String): Int? =
    if (!has(key) || isNull(key)) null else optInt(key)
