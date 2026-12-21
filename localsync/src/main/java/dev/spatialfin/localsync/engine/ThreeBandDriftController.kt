package dev.spatialfin.localsync.engine

import dev.jdtech.jellyfin.sync.ClockOffsetEstimator
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Pure Kotlin 1 Hz three-band hysteresis drift controller for Local Watch Together.
 *
 * Sign conventions:
 * - `θ = hostMonoMs - guestMonoMs` (`hostTime ≈ guestTime + θ`) from [ClockOffsetEstimator].
 * - `expectedPosMs = hostMediaPosMs + (guestMonoMs + θ - hostMonoMs) * hostSpeed + guestBtNudgeMs`.
 * - `driftMs = expectedPosMs - actualPosMs`, where `actualPosMs = exoPlayer.currentPosition`.
 *   Note: `AudioSyncOffsetSink` already shifts `exoPlayer.currentPosition` backward by
 *   `|audioOffsetMs|` when `audioOffsetMs < 0`, so `actualPosMs` already equals the
 *   viewer-perceived video/heard-audio presentation time and is compared directly.
 * - Positive `driftMs` means the Guest is behind the Host (needs speed-up or forward seek);
 *   negative `driftMs` means the Guest is ahead of the Host (needs slow-down or backward seek).
 */
class ThreeBandDriftController(
    val clockOffsetEstimator: ClockOffsetEstimator = ClockOffsetEstimator(),
    private val ewmaAlpha: Double = DEFAULT_EWMA_ALPHA,
    private val holdThresholdMs: Long = HOLD_THRESHOLD_MS,
    private val lockBackThresholdMs: Long = LOCK_BACK_THRESHOLD_MS,
    private val hardSeekThresholdMs: Long = HARD_SEEK_THRESHOLD_MS,
    private val zone2NudgeFraction: Float = ZONE2_NUDGE_FRACTION,
    private val hardSeekCooldownMs: Long = HARD_SEEK_COOLDOWN_MS,
    private val hardSeekWindowMs: Long = HARD_SEEK_WINDOW_MS,
) {
    sealed interface DriftDecision {
        /** Hold exact [speed] (Zone 1 — SonicAudioProcessor bypassed when speed == 1.0f). */
        data class Hold(
            val speed: Float,
            val smoothedDriftMs: Long,
            val rawDriftMs: Long,
        ) : DriftDecision

        /** Gentle Zone 2 catch-up at [speed] (`hostSpeed * (1 ± 0.025)`). */
        data class SpeedNudge(
            val speed: Float,
            val smoothedDriftMs: Long,
            val rawDriftMs: Long,
        ) : DriftDecision

        /** Hard seek to lead-compensated [targetPositionMs] (Zone 3). */
        data class HardSeek(
            val targetPositionMs: Long,
            val smoothedDriftMs: Long,
            val rawDriftMs: Long,
        ) : DriftDecision
    }

    private var smoothedDrift: Double? = null
    private var inZone2Nudge: Boolean = false
    private var lastHardSeekGuestMonoMs: Long = Long.MIN_VALUE
    private val recentHardSeekTimestamps = ArrayDeque<Long>()

    var guestBtNudgeMs: Long = 0L
        set(value) {
            field = value.coerceIn(-MAX_BT_NUDGE_MS, MAX_BT_NUDGE_MS)
        }

    fun recordClockSample(t1: Long, t2: Long, t3: Long, t4: Long): Boolean =
        clockOffsetEstimator.record(t1, t2, t3, t4)

    fun currentOffsetMs(): Long? = clockOffsetEstimator.offsetMs()

    fun currentMinRttMs(): Long? = clockOffsetEstimator.minRttMs()

    fun currentSmoothedDriftMs(): Long? = smoothedDrift?.roundToLong()

    fun recentHardSeekCount(nowGuestMonoMs: Long): Int {
        pruneHardSeekWindow(nowGuestMonoMs)
        return recentHardSeekTimestamps.size
    }

    /**
     * Evaluates a 1 Hz Host heartbeat at [guestMonoMs] against Guest's [actualPosMs].
     *
     * When [isPassthroughAudio] is true (compressed HDMI passthrough sink), Zone 2 speed nudges
     * are disabled so ExoPlayer never attempts PCM time-stretching; the controller holds
     * [hostSpeed] until Zone 3 (`|smoothedDrift| > 1500 ms`).
     */
    fun evaluate(
        hostMediaPosMs: Long,
        hostMonoMs: Long,
        hostSpeed: Float,
        guestMonoMs: Long,
        actualPosMs: Long,
        isPassthroughAudio: Boolean = false,
        leadCompensationMs: Long = DEFAULT_HARD_SEEK_LEAD_MS,
    ): DriftDecision {
        val thetaMs = clockOffsetEstimator.offsetMs() ?: 0L
        val elapsedSinceHostSampleMs = (guestMonoMs + thetaMs) - hostMonoMs
        val expectedPosMs =
            (hostMediaPosMs + (elapsedSinceHostSampleMs * hostSpeed).roundToLong() + guestBtNudgeMs)
                .coerceAtLeast(0L)
        val rawDriftMs = expectedPosMs - actualPosMs

        val prev = smoothedDrift
        val nextSmoothed = if (prev == null || abs(rawDriftMs) > hardSeekThresholdMs) {
            // Re-seed immediately on large discontinuities (e.g., missed seek or reconnect)
            rawDriftMs.toDouble()
        } else {
            ewmaAlpha * rawDriftMs + (1.0 - ewmaAlpha) * prev
        }
        smoothedDrift = nextSmoothed
        val smoothedMs = nextSmoothed.roundToLong()
        val absDrift = abs(smoothedMs)

        // Zone 3: Hard seek with explicit 3 s cooldown
        if (absDrift > hardSeekThresholdMs) {
            inZone2Nudge = false
            val cooldownElapsed =
                lastHardSeekGuestMonoMs == Long.MIN_VALUE ||
                    (guestMonoMs - lastHardSeekGuestMonoMs) >= hardSeekCooldownMs
            if (cooldownElapsed) {
                lastHardSeekGuestMonoMs = guestMonoMs
                recentHardSeekTimestamps.addLast(guestMonoMs)
                pruneHardSeekWindow(guestMonoMs)
                smoothedDrift = 0.0
                val seekTarget =
                    (expectedPosMs + (leadCompensationMs * hostSpeed).roundToLong()).coerceAtLeast(0L)
                return DriftDecision.HardSeek(
                    targetPositionMs = seekTarget,
                    smoothedDriftMs = smoothedMs,
                    rawDriftMs = rawDriftMs,
                )
            }
            return DriftDecision.Hold(
                speed = hostSpeed,
                smoothedDriftMs = smoothedMs,
                rawDriftMs = rawDriftMs,
            )
        }

        // Zone 2: Gentle ±2.5% catch-up with hysteresis lock-back at <= 40 ms (PCM only)
        if (!isPassthroughAudio) {
            val shouldNudge = if (inZone2Nudge) {
                absDrift > lockBackThresholdMs
            } else {
                absDrift > holdThresholdMs
            }
            if (shouldNudge) {
                inZone2Nudge = true
                val multiplier = if (smoothedMs > 0L) {
                    1.0f + zone2NudgeFraction
                } else {
                    1.0f - zone2NudgeFraction
                }
                return DriftDecision.SpeedNudge(
                    speed = hostSpeed * multiplier,
                    smoothedDriftMs = smoothedMs,
                    rawDriftMs = rawDriftMs,
                )
            }
        }

        // Zone 1: Exact hostSpeed (Sonic bypassed when hostSpeed == 1.0f)
        inZone2Nudge = false
        return DriftDecision.Hold(
            speed = hostSpeed,
            smoothedDriftMs = smoothedMs,
            rawDriftMs = rawDriftMs,
        )
    }

    /** Resets EWMA and hysteresis after a seek, barrier start, or item change (keeps clock offset `θ`). */
    fun resetDriftTracking() {
        smoothedDrift = null
        inZone2Nudge = false
    }

    /** Resets all state including clock offset `θ` on session end. */
    fun resetAll() {
        resetDriftTracking()
        clockOffsetEstimator.reset()
        lastHardSeekGuestMonoMs = Long.MIN_VALUE
        recentHardSeekTimestamps.clear()
    }

    private fun pruneHardSeekWindow(nowGuestMonoMs: Long) {
        while (recentHardSeekTimestamps.isNotEmpty() &&
            (nowGuestMonoMs - recentHardSeekTimestamps.first()) > hardSeekWindowMs
        ) {
            recentHardSeekTimestamps.removeFirst()
        }
    }

    companion object {
        const val DEFAULT_EWMA_ALPHA: Double = 0.35
        const val HOLD_THRESHOLD_MS: Long = 120L
        const val LOCK_BACK_THRESHOLD_MS: Long = 40L
        const val HARD_SEEK_THRESHOLD_MS: Long = 1_500L
        const val ZONE2_NUDGE_FRACTION: Float = 0.025f
        const val HARD_SEEK_COOLDOWN_MS: Long = 3_000L
        const val HARD_SEEK_WINDOW_MS: Long = 30_000L
        const val DEFAULT_HARD_SEEK_LEAD_MS: Long = 80L
        const val BT_NUDGE_STEP_MS: Long = 25L
        const val MAX_BT_NUDGE_MS: Long = 500L
    }
}
