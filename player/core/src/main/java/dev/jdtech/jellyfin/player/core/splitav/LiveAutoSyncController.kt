package dev.jdtech.jellyfin.player.core.splitav

import android.media.AudioManager
import android.os.SystemClock
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/**
 * Foreground player-side orchestrator for Phase 3 Tone-Free Live Auto-Sync.
 *
 * Runs inside the foreground player process (`:main` on Beam/TV, `:xrplayer` on XR) so
 * microphone PCM stays strictly in local volatile RAM with zero disk writes, zero LAN audio
 * upload, and zero cross-process microphone IPC.
 */
class LiveAutoSyncController(
    private val audioManager: AudioManager?,
    private val suspendVoiceCapture: (() -> AutoCloseable)? = null,
    private val onStopTts: () -> Unit = {},
    private val boottimeUs: () -> Long = {
        runCatching { SystemClock.elapsedRealtimeNanos() / 1_000L }
            .getOrElse { SystemClock.elapsedRealtime() * 1_000L }
    },
    private val emitEvent: (TheaterClientEvent) -> Unit = SplitAvTheaterBridge::emitClientEvent,
) {
    private val running = AtomicBoolean(false)

    data class PreCheckResult(
        val canRun: Boolean,
        val rejectReason: String? = null,
        val userMessage: String? = null,
    )

    /**
     * Pre-permission check suitable for UI gating (e.g. Android TV boxes without a non-BT mic,
     * older `spatialfin-avr` daemons, or muted rooms).
     */
    fun checkEligibility(snapshot: TheaterSessionSnapshot?): PreCheckResult {
        if (snapshot == null || !snapshot.active || snapshot.phase != TheaterSessionPhase.PLAYING) {
            return PreCheckResult(
                canRun = false,
                rejectReason = "session_inactive",
                userMessage = "Auto-Sync requires active Theater Audio playback.",
            )
        }
        if (!snapshot.liveAutoSyncSupported) {
            return PreCheckResult(
                canRun = false,
                rejectReason = "server_unsupported",
                userMessage = "Update spatialfin-avr to enable Auto-Sync (use manual Sync below).",
            )
        }
        if (snapshot.muted || snapshot.masterVolume <= MIN_UNMUTED_VOLUME) {
            return PreCheckResult(
                canRun = false,
                rejectReason = "room_muted",
                userMessage = "Unmute Theater room audio before running Auto-Sync.",
            )
        }
        if (!CalibrationCapture.hasSupportedLiveAutoSyncMic(audioManager)) {
            return PreCheckResult(
                canRun = false,
                rejectReason = "unsupported_mic",
                userMessage = "No built-in or wired USB microphone detected — use manual Sync controls.",
            )
        }
        return PreCheckResult(canRun = true)
    }

    /**
     * Executes one full Auto-Sync attempt:
     * 1. Pre-check unmuted room & non-BT mic.
     * 2. Request `:main` arm + 5-sample clock burst (`<= 5 ms` uncertainty).
     * 3. Wait remaining lead up to `1.0 s` so armed tap accumulates lookback audio.
     * 4. Suspend voice capture + stop TTS, record `4.5 s` @ `48 kHz` mono -> decimate to `8 kHz` in RAM.
     * 5. Local Gate (a) pre-check before fetching reference audio.
     * 6. Request compact `<= 128 KiB` reference slice `[t_mic_start - 550 ms, t_mic_end + 50 ms]`.
     * 7. Run two-stage [LiveAutoSyncCorrelator] locally, zero both buffers in `finally`, and emit [TheaterClientEvent.AutoSyncResult].
     */
    suspend fun runAutoSync(snapshot: TheaterSessionSnapshot?): Boolean {
        if (!running.compareAndSet(false, true)) return false
        val attemptId = "sync-${UUID.randomUUID().toString().take(8)}"
        var mic48k: ShortArray? = null
        var mic8k: ShortArray? = null
        var ref8k: ShortArray? = null

        try {
            val pre = checkEligibility(snapshot)
            if (!pre.canRun) {
                emitFailureStatus(pre.userMessage ?: "Auto-Sync unavailable")
                emitRejectedResult(attemptId, pre.rejectReason ?: "unsupported_mic", snapshot)
                return false
            }

            emitStatus(TheaterAutoSyncState.PREPARING, "Preparing Auto-Sync…")

            // Step 2: Arm AVR tap + run fresh 5-sample clock sync burst via :main
            val prepared = coroutineScope {
                val replyDeferred = async {
                    withTimeoutOrNull(PREPARE_TIMEOUT_MS) {
                        SplitAvTheaterBridge.autoSyncPrepared.first { it.syncAttemptId == attemptId }
                    }
                }
                emitEvent(TheaterClientEvent.AutoSyncStartRequested(attemptId, ARM_DURATION_MS))
                replyDeferred.await()
            }

            if (prepared == null) {
                emitFailureStatus("Auto-Sync timed out contacting room")
                emitRejectedResult(attemptId, "prepare_timeout", snapshot)
                return false
            }
            if (prepared.errorCode != null) {
                emitFailureStatus(formatAutoSyncErrorMessage(prepared.errorCode, prepared.errorMessage))
                emitRejectedResult(
                    attemptId = attemptId,
                    reason = prepared.errorCode,
                    snapshot = snapshot,
                    clockUncertaintyUs = prepared.clockUncertaintyUs,
                )
                return false
            }
            if (prepared.clockUncertaintyUs > MAX_CLOCK_UNCERTAINTY_US) {
                emitFailureStatus("Wi-Fi jitter too high for Auto-Sync — retry in a moment")
                emitRejectedResult(
                    attemptId = attemptId,
                    reason = "high_clock_uncertainty",
                    snapshot = snapshot,
                    clockUncertaintyUs = prepared.clockUncertaintyUs,
                )
                return false
            }

            // Step 3: Ensure ~1.0 s total arm/settle lead so reference ring holds >= 550 ms pre-capture audio
            val armedAtUs = if (prepared.armedAtBoottimeUs > 0L) prepared.armedAtBoottimeUs else boottimeUs()
            val elapsedUs = (boottimeUs() - armedAtUs).coerceAtLeast(0L)
            val remainingLeadMs = ((ARM_SETTLE_LEAD_US - elapsedUs) / 1_000L).coerceIn(0L, 1_000L)
            if (remainingLeadMs > 0L) {
                delay(remainingLeadMs)
            }

            // Step 4: Capture 4.5 s in volatile RAM
            emitStatus(TheaterAutoSyncState.CAPTURING, "Listening to movie audio (4.5 s)…")
            runCatching { onStopTts() }
            val captureResult = try {
                CalibrationCapture(
                    sampleRateHz = CalibrationCapture.DEFAULT_SAMPLE_RATE_HZ,
                    durationSeconds = CAPTURE_DURATION_SECONDS,
                    audioManager = audioManager,
                    suspendVoiceCapture = suspendVoiceCapture,
                    rejectBluetoothRoutedDevice = true,
                    requireMonotonicTimestamps = true,
                ).capture()
            } catch (e: CalibrationCapture.CaptureRejectedException) {
                emitFailureStatus(formatAutoSyncErrorMessage(e.rejectReason, e.message))
                emitRejectedResult(
                    attemptId = attemptId,
                    reason = e.rejectReason,
                    snapshot = snapshot,
                    clockUncertaintyUs = prepared.clockUncertaintyUs,
                )
                return false
            }

            mic48k = captureResult.samples
            mic8k = withContext(Dispatchers.Default) {
                CalibrationCapture.decimate48kTo8kAntiAlias(mic48k)
            }
            // Release 48 kHz buffer immediately after decimation
            CalibrationCapture.zeroSamples(mic48k)
            mic48k = null

            // Step 5: Local Gate (a) before any network reference fetch
            val localGate = withContext(Dispatchers.Default) {
                LiveAutoSyncCorrelator.checkMicSignalGate(mic8k)
            }
            if (!localGate.passed) {
                val reason = localGate.rejectReason ?: "low_signal"
                emitFailureStatus(formatAutoSyncErrorMessage(reason, null))
                emitRejectedResult(
                    attemptId = attemptId,
                    reason = reason,
                    snapshot = snapshot,
                    clockUncertaintyUs = prepared.clockUncertaintyUs,
                    micRmsDbfs = localGate.rmsDbfs,
                    micSource = captureResult.micSourceName,
                    routedDeviceType = captureResult.routedDeviceType,
                )
                return false
            }

            // Step 6: Fetch compact ~64-96 KiB reference slice with [-550 ms, +50 ms] wire lookback
            emitStatus(TheaterAutoSyncState.CORRELATING, "Measuring lip-sync…")
            val tMicStartAvrUs = captureResult.captureStartBoottimeUs + prepared.thetaUs
            val captureDurationUs = (mic8k.size * 1_000_000L) / LiveAutoSyncCorrelator.SAMPLE_RATE_HZ
            val tMicEndAvrUs = tMicStartAvrUs + captureDurationUs
            val windowStartAvrUs = tMicStartAvrUs - WIRE_LOOKBACK_PRE_US
            val windowEndAvrUs = tMicEndAvrUs + WIRE_LOOKBACK_POST_US

            val refReply = coroutineScope {
                val replyDeferred = async {
                    withTimeoutOrNull(REFERENCE_FETCH_TIMEOUT_MS) {
                        SplitAvTheaterBridge.autoSyncReference.first { it.syncAttemptId == attemptId }
                    }
                }
                emitEvent(
                    TheaterClientEvent.AutoSyncReferenceRequested(
                        syncAttemptId = attemptId,
                        windowStartAvrUs = windowStartAvrUs,
                        windowEndAvrUs = windowEndAvrUs,
                        barrierSeq = prepared.barrierSeq,
                    ),
                )
                replyDeferred.await()
            }

            if (refReply == null) {
                emitFailureStatus("Timed out fetching reference audio from room")
                emitRejectedResult(
                    attemptId = attemptId,
                    reason = "sync_decode_timeout",
                    snapshot = snapshot,
                    clockUncertaintyUs = prepared.clockUncertaintyUs,
                    micRmsDbfs = localGate.rmsDbfs,
                    micSource = captureResult.micSourceName,
                    routedDeviceType = captureResult.routedDeviceType,
                )
                return false
            }
            if (refReply.errorCode != null || refReply.pcm8kLeI16Bytes.isEmpty()) {
                val code = refReply.errorCode ?: "sync_discontinuity"
                emitFailureStatus(formatAutoSyncErrorMessage(code, refReply.errorMessage))
                emitRejectedResult(
                    attemptId = attemptId,
                    reason = code,
                    snapshot = snapshot,
                    clockUncertaintyUs = prepared.clockUncertaintyUs,
                    micRmsDbfs = localGate.rmsDbfs,
                    micSource = captureResult.micSourceName,
                    routedDeviceType = captureResult.routedDeviceType,
                    outputMode = refReply.outputMode,
                    codecFamily = refReply.codecFamily,
                )
                return false
            }

            ref8k = refReply.decodeSamples()
            // Zero raw byte array right after decoding
            refReply.pcm8kLeI16Bytes.fill(0)

            // Step 7: Local two-stage correlation
            val corr = withContext(Dispatchers.Default) {
                LiveAutoSyncCorrelator.correlate(
                    LiveAutoSyncCorrelator.AutoSyncCorrelationInput(
                        micSamples8k = mic8k,
                        refSamples8k = ref8k,
                        micStartAvrUs = tMicStartAvrUs,
                        refStartAvrUs = refReply.refStartAvrUs,
                        appliedHwDelayUs = refReply.appliedHwDelayUs,
                        airFlightUs = refReply.airFlightUs,
                    ),
                )
            }

            if (corr.accepted && !corr.withinDeadband) {
                emitStatus(TheaterAutoSyncState.APPLYING, "Applying sync adjustment…")
            } else if (!corr.accepted) {
                emitFailureStatus(formatAutoSyncErrorMessage(corr.rejectReason ?: "low_confidence", null))
            }

            emitEvent(
                TheaterClientEvent.AutoSyncResult(
                    syncAttemptId = attemptId,
                    accepted = corr.accepted,
                    withinDeadband = corr.withinDeadband,
                    rejectReason = corr.rejectReason,
                    measuredLagUs = corr.measuredLagUs,
                    recommendedHwDelayUs = corr.recommendedHwDelayUs,
                    appliedHwDelayUs = refReply.appliedHwDelayUs,
                    clockUncertaintyUs = prepared.clockUncertaintyUs,
                    refRmsDbfs = corr.refRmsDbfs,
                    micRmsDbfs = corr.micRmsDbfs,
                    psr = corr.psr,
                    subwindowSpreadUs = corr.subwindowSpreadUs,
                    confidence = corr.confidence,
                    micSource = captureResult.micSourceName,
                    routedDeviceType = captureResult.routedDeviceType,
                    outputMode = refReply.outputMode,
                    codecFamily = refReply.codecFamily,
                ),
            )
            return corr.accepted
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Live Auto-Sync failed attempt=%s", attemptId)
            emitFailureStatus("Auto-Sync failed — try again during dialogue or use manual Sync.")
            emitRejectedResult(attemptId, "internal_error", snapshot)
            return false
        } finally {
            mic48k?.let(CalibrationCapture::zeroSamples)
            mic8k?.let(CalibrationCapture::zeroSamples)
            ref8k?.let(CalibrationCapture::zeroSamples)
            running.set(false)
        }
    }

    private fun emitStatus(state: TheaterAutoSyncState, message: String) {
        emitEvent(
            TheaterClientEvent.AutoSyncStatusUpdate(
                TheaterAutoSyncStatus(state = state, message = message, canUndo = false),
            ),
        )
    }

    private fun emitFailureStatus(message: String) {
        emitEvent(
            TheaterClientEvent.AutoSyncStatusUpdate(
                TheaterAutoSyncStatus(state = TheaterAutoSyncState.FAILED, message = message, canUndo = false),
            ),
        )
    }

    private fun emitRejectedResult(
        attemptId: String,
        reason: String,
        snapshot: TheaterSessionSnapshot?,
        clockUncertaintyUs: Long = 0L,
        micRmsDbfs: Double = -96.0,
        micSource: String = "NONE",
        routedDeviceType: Int = -1,
        outputMode: String = snapshot?.telemetry?.rendererMode ?: "lpcm",
        codecFamily: String = snapshot?.telemetry?.bitstreamCodec ?: snapshot?.telemetry?.codecActive ?: "lpcm",
    ) {
        emitEvent(
            TheaterClientEvent.AutoSyncResult(
                syncAttemptId = attemptId,
                accepted = false,
                withinDeadband = false,
                rejectReason = reason,
                measuredLagUs = 0L,
                recommendedHwDelayUs = snapshot?.telemetry?.effectiveHwDelayUs ?: 0L,
                appliedHwDelayUs = snapshot?.telemetry?.effectiveHwDelayUs ?: 0L,
                clockUncertaintyUs = clockUncertaintyUs,
                refRmsDbfs = -96.0,
                micRmsDbfs = micRmsDbfs,
                psr = 0.0,
                subwindowSpreadUs = 0L,
                confidence = 0.0,
                micSource = micSource,
                routedDeviceType = routedDeviceType,
                outputMode = outputMode,
                codecFamily = codecFamily,
            ),
        )
    }

    companion object {
        private const val TAG = "TheaterAutoSync"
        const val ARM_DURATION_MS: Int = 15_000
        const val ARM_SETTLE_LEAD_US: Long = 1_000_000L
        const val CAPTURE_DURATION_SECONDS: Double = 4.5
        const val WIRE_LOOKBACK_PRE_US: Long = 550_000L
        const val WIRE_LOOKBACK_POST_US: Long = 50_000L
        const val MAX_CLOCK_UNCERTAINTY_US: Long = 5_000L
        const val MIN_UNMUTED_VOLUME: Double = 0.05
        const val PREPARE_TIMEOUT_MS: Long = 6_000L
        const val REFERENCE_FETCH_TIMEOUT_MS: Long = 8_000L

        fun formatAutoSyncErrorMessage(code: String, fallback: String?): String = when (code) {
            "room_muted" -> "Unmute Theater room audio before running Auto-Sync."
            "unsupported_mic" -> "No built-in or wired USB mic available — use manual Sync."
            "bt_mic_rejected" -> "Bluetooth mic detected — disconnect BT mic or use manual Sync."
            "invalid_timestamp" -> "Microphone clock unstable — retry Auto-Sync or use manual Sync."
            "high_clock_uncertainty" -> "Wi-Fi jitter too high right now — retry Auto-Sync in a moment."
            "low_signal" -> "Scene too quiet — try Auto-Sync during dialogue or action."
            "clipped_audio" -> "Audio too loud for mic — lower volume slightly and retry."
            "periodic_ambiguity", "low_confidence" ->
                "Could not lock cleanly — retry during clear dialogue or use manual Sync."
            "out_of_range" -> "Measured offset out of 0–500 ms range — check soundbar delay or use manual Sync."
            "sync_discontinuity" -> "Playback changed during Auto-Sync — retry while playing steadily."
            "sync_busy" -> "Auto-Sync already running for this room — wait a moment and retry."
            "sync_not_owner" -> "Only the active playback device can run Auto-Sync."
            "sync_decode_timeout" -> "Room audio reference decode timed out — retry Auto-Sync."
            else -> fallback?.takeIf { it.isNotBlank() } ?: "Auto-Sync could not complete — retry or use manual Sync."
        }
    }
}
