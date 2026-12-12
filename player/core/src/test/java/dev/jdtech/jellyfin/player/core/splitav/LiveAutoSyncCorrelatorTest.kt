package dev.jdtech.jellyfin.player.core.splitav

import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveAutoSyncCorrelatorTest {

    private val sr = LiveAutoSyncCorrelator.SAMPLE_RATE_HZ

    /**
     * Generates a realistic broadband speech/action-like reference signal (6.5 s @ 8 kHz):
     * syllable-modulated band-limited bursts with varied onsets so both Stage 1 spectral flux
     * and Stage 2 GCC-PHAT behave like real movie dialogue/effects.
     */
    private fun synthMovieClip(durationSec: Double = 6.5, seed: Long = 42L): ShortArray {
        val n = (durationSec * sr).roundToInt()
        val rng = Random(seed)
        val raw = DoubleArray(n)
        // Syllable / transient bursts every ~140-260 ms
        var t = 0
        while (t < n) {
            val burstLen = ((0.06 + rng.nextDouble() * 0.14) * sr).roundToInt()
            val gapLen = ((0.03 + rng.nextDouble() * 0.09) * sr).roundToInt()
            val f0 = 320.0 + rng.nextDouble() * 1400.0
            val f1 = 1100.0 + rng.nextDouble() * 1800.0
            for (i in 0 until burstLen) {
                val idx = t + i
                if (idx >= n) break
                val env = sin(PI * i / burstLen) * exp(-2.0 * i / burstLen)
                val noise = (rng.nextDouble() * 2.0 - 1.0) * 0.55
                val tonal = 0.25 * sin(2.0 * PI * f0 * idx / sr) + 0.20 * sin(2.0 * PI * f1 * idx / sr)
                raw[idx] = env * (noise + tonal)
            }
            t += burstLen + gapLen
        }
        // Normalize to ~ -16 dBFS
        var sumSq = 0.0
        for (v in raw) sumSq += v * v
        val rms = kotlin.math.sqrt(sumSq / n).coerceAtLeast(1e-9)
        val scale = (0.16 * 32768.0) / rms
        return ShortArray(n) { i ->
            (raw[i] * scale).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }

    /**
     * Simulates room acoustic propagation: shifts [ref] by [actualTotalDelayUs] relative to
     * [refStartUs] -> [micStartUs], convolves with a realistic multi-reflection RIR, and adds
     * room noise.
     */
    private fun simulateRoomMic(
        ref: ShortArray,
        refStartUs: Long,
        micStartUs: Long,
        actualTotalDelayUs: Long,
        micDurationSec: Double = 4.5,
        noiseAmplitude: Double = 0.015,
        seed: Long = 101L,
    ): ShortArray {
        val micLen = (micDurationSec * sr).roundToInt()
        val out = ShortArray(micLen)
        val rng = Random(seed)
        // Multi-tap RIR: direct path + early reflections at 4 ms, 11 ms, 23 ms
        val rirTaps = listOf(0 to 0.72, 32 to 0.24, 88 to 0.14, 184 to 0.08)
        val offsetSamples = ((micStartUs - (refStartUs + actualTotalDelayUs)) * sr / 1_000_000.0).roundToInt()
        for (i in 0 until micLen) {
            var acc = 0.0
            for ((tapDelay, gain) in rirTaps) {
                val rIdx = i + offsetSamples - tapDelay
                if (rIdx in ref.indices) {
                    acc += (ref[rIdx].toDouble() / 32768.0) * gain
                }
            }
            acc += (rng.nextDouble() * 2.0 - 1.0) * noiseAmplitude
            out[i] = (acc * 32768.0).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }

    @Test
    fun `recovers known lags across -180ms 0ms +145ms +380ms within 5ms with exact polarity`() {
        val ref = synthMovieClip(durationSec = 7.0)
        val refStartUs = 10_000_000L
        val micStartUs = refStartUs + 700_000L // 700 ms wire lookback
        val airFlightUs = 8_000L

        data class Case(val appliedHwUs: Long, val trueLagUs: Long, val expectDeadband: Boolean)
        val cases = listOf(
            Case(appliedHwUs = 240_000L, trueLagUs = -180_000L, expectDeadband = false),
            Case(appliedHwUs = 80_000L, trueLagUs = 0L, expectDeadband = true),
            Case(appliedHwUs = 20_000L, trueLagUs = +145_000L, expectDeadband = false),
            Case(appliedHwUs = 40_000L, trueLagUs = +380_000L, expectDeadband = false),
        )

        for (c in cases) {
            val actualHwUs = c.appliedHwUs + c.trueLagUs
            val mic = simulateRoomMic(
                ref = ref,
                refStartUs = refStartUs,
                micStartUs = micStartUs,
                actualTotalDelayUs = actualHwUs + airFlightUs,
            )
            val result = LiveAutoSyncCorrelator.correlate(
                LiveAutoSyncCorrelator.AutoSyncCorrelationInput(
                    micSamples8k = mic,
                    refSamples8k = ref,
                    micStartAvrUs = micStartUs,
                    refStartAvrUs = refStartUs,
                    appliedHwDelayUs = c.appliedHwUs,
                    airFlightUs = airFlightUs,
                ),
            )
            assertTrue(
                "Case lag=${c.trueLagUs}us rejected with ${result.rejectReason} (psr=${result.psr}, p2s=${result.peakToSecondRatio}, spread=${result.subwindowSpreadUs})",
                result.accepted,
            )
            val errorUs = abs(result.measuredLagUs - c.trueLagUs)
            assertTrue(
                "Case lag=${c.trueLagUs}us error=${errorUs}us exceeded 5000us (measured=${result.measuredLagUs}us)",
                errorUs <= 5_000L,
            )
            assertEquals("Deadband mismatch for lag=${c.trueLagUs}us", c.expectDeadband, result.withinDeadband)
            assertTrue(
                "Recommended delay polarity wrong for lag=${c.trueLagUs}us: got ${result.recommendedHwDelayUs} expected ~${actualHwUs}",
                abs(result.recommendedHwDelayUs - actualHwUs) <= 5_000L,
            )
        }
    }

    @Test
    fun `rejects silence tonal drone clipped audio uncorrelated noise and out-of-range delay`() {
        val ref = synthMovieClip(durationSec = 7.0)
        val refStartUs = 10_000_000L
        val micStartUs = refStartUs + 700_000L
        val micLen = (4.5 * sr).roundToInt()

        // 1. Silence
        val silence = ShortArray(micLen)
        val silRes = LiveAutoSyncCorrelator.correlate(
            LiveAutoSyncCorrelator.AutoSyncCorrelationInput(silence, ref, micStartUs, refStartUs, 20_000L, 8_000L),
        )
        assertFalse(silRes.accepted)
        assertEquals("low_signal", silRes.rejectReason)

        // 2. Steady tonal drone (fails spectral flux activity gate)
        val drone = ShortArray(micLen) { i -> (sin(2.0 * PI * 440.0 * i / sr) * 8000.0).roundToInt().toShort() }
        val droneGate = LiveAutoSyncCorrelator.checkMicSignalGate(drone)
        assertFalse(droneGate.passed)
        assertEquals("low_signal", droneGate.rejectReason)

        // 3. Clipped audio (>= 0.5% clipped)
        val clipped = ShortArray(micLen) { i -> if (i % 20 == 0) Short.MAX_VALUE else 1000 }
        val clipGate = LiveAutoSyncCorrelator.checkMicSignalGate(clipped)
        assertFalse(clipGate.passed)
        assertEquals("clipped_audio", clipGate.rejectReason)

        // 4. Uncorrelated noise (different random broadband clip -> fails PSR/sub-window consensus)
        val unrelatedMic = synthMovieClip(durationSec = 4.5, seed = 9999L)
        val noiseRes = LiveAutoSyncCorrelator.correlate(
            LiveAutoSyncCorrelator.AutoSyncCorrelationInput(unrelatedMic, ref, micStartUs, refStartUs, 20_000L, 8_000L),
        )
        assertFalse(noiseRes.accepted)
        assertTrue(noiseRes.rejectReason in setOf("low_confidence", "periodic_ambiguity", "out_of_range"))

        // 5. Out-of-range resulting hardware delay (> 500 ms ceiling: applied=400ms + lag=+200ms = 600ms)
        val micLate = simulateRoomMic(
            ref = ref,
            refStartUs = refStartUs,
            micStartUs = micStartUs,
            actualTotalDelayUs = 600_000L + 8_000L,
        )
        val oorRes = LiveAutoSyncCorrelator.correlate(
            LiveAutoSyncCorrelator.AutoSyncCorrelationInput(micLate, ref, micStartUs, refStartUs, 400_000L, 8_000L),
        )
        assertFalse(oorRes.accepted)
        assertEquals("out_of_range", oorRes.rejectReason)
    }
}
