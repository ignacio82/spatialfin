package dev.jdtech.jellyfin.player.core.splitav

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure Kotlin two-stage live movie-audio correlator for Phase 3 Tone-Free Auto-Sync.
 *
 * - Stage 1 (Coarse `±500 ms`): `8 kHz` `256`-sample Hann STFT, `40`-sample (`5 ms`) hop,
 *   `250–3500 Hz` log-energy spectral-flux onset envelope cross-correlation.
 * - Stage 2 (Fine `±15 ms`): Welch-averaged `4096`-point band-limited (`250–3500 Hz`) GCC-PHAT
 *   (`eps = 1e-6`) with parabolic sub-sample interpolation.
 * - Gates (a)–(d): Signal RMS/activity/clipping, PSR & mainlobe-excluded second-peak ratio,
 *   overlapping `2.5 s` sub-window consensus, and physical latency bounds + `±10 ms` deadband.
 *
 * Contains zero Android framework dependencies and never retains or logs raw audio samples.
 */
object LiveAutoSyncCorrelator {

    const val SAMPLE_RATE_HZ: Int = 8_000
    const val SAMPLE_PERIOD_US: Double = 1_000_000.0 / SAMPLE_RATE_HZ // 125.0 µs

    // Stage 1 parameters
    const val STFT_SIZE: Int = 256
    const val STFT_HOP: Int = 40 // 5 ms @ 8 kHz
    const val BAND_LOW_HZ: Double = 250.0
    const val BAND_HIGH_HZ: Double = 3_500.0
    const val COARSE_MAX_LAG_US: Long = 500_000L

    // Stage 2 parameters
    const val GCC_FFT_SIZE: Int = 4_096
    const val GCC_HOP_SIZE: Int = 2_048
    const val GCC_EPS: Double = 1e-6
    const val FINE_SEARCH_US: Long = 15_000L
    const val MAINLOBE_EXCLUDE_US: Long = 10_000L

    // Gate thresholds (spec §3.2)
    const val MIN_REF_RMS_DBFS: Double = -42.0
    const val MIN_MIC_RMS_DBFS: Double = -52.0
    const val MIN_ACTIVE_FLUX_FRACTION: Double = 0.25
    const val MAX_CLIPPED_FRACTION: Double = 0.005
    const val CLIP_THRESHOLD_ABS: Int = 32_440 // >= 0.99 full scale (32767 * 0.99)
    const val MIN_FULL_PSR: Double = 8.0
    const val MIN_PEAK_TO_SECOND_RATIO: Double = 1.8
    const val MIN_SUBWINDOW_PSR: Double = 6.0
    const val MAX_SUBWINDOW_SPREAD_US: Long = 10_000L
    const val MAX_ABS_LAG_US: Long = 500_000L
    const val MAX_HW_DELAY_US: Long = 500_000L
    const val DEADBAND_US: Long = 10_000L

    data class SignalGateReport(
        val passed: Boolean,
        val rmsDbfs: Double,
        val clippedFraction: Double,
        val activeFluxFraction: Double,
        val rejectReason: String? = null,
    )

    data class AutoSyncCorrelationInput(
        val micSamples8k: ShortArray,
        val refSamples8k: ShortArray,
        val micStartAvrUs: Long,
        val refStartAvrUs: Long,
        val appliedHwDelayUs: Long,
        val airFlightUs: Long,
    )

    data class AutoSyncCorrelationResult(
        val accepted: Boolean,
        val withinDeadband: Boolean,
        val rejectReason: String?,
        val measuredLagUs: Long,
        val recommendedHwDelayUs: Long,
        val refRmsDbfs: Double,
        val micRmsDbfs: Double,
        val psr: Double,
        val peakToSecondRatio: Double,
        val subwindowSpreadUs: Long,
        val confidence: Double,
    )

    private val hannStft: DoubleArray by lazy {
        DoubleArray(STFT_SIZE) { i -> 0.5 * (1.0 - cos(2.0 * PI * i / (STFT_SIZE - 1))) }
    }

    private val hannGcc: DoubleArray by lazy {
        DoubleArray(GCC_FFT_SIZE) { i -> 0.5 * (1.0 - cos(2.0 * PI * i / (GCC_FFT_SIZE - 1))) }
    }

    /**
     * Local Gate (a) check run on the captured microphone buffer BEFORE issuing any HTTP fetch
     * to `/sync-reference`, saving LAN bandwidth and AVR CPU during quiet/clipped scenes.
     */
    fun checkMicSignalGate(micSamples8k: ShortArray): SignalGateReport =
        evaluateSignalGate(micSamples8k, minRmsDbfs = MIN_MIC_RMS_DBFS)

    /**
     * Runs the full two-stage correlation (Spectral-Flux Envelope -> Band-Limited GCC-PHAT)
     * and enforces Gates (a)–(d).
     */
    fun correlate(input: AutoSyncCorrelationInput): AutoSyncCorrelationResult {
        val micGate = evaluateSignalGate(input.micSamples8k, minRmsDbfs = MIN_MIC_RMS_DBFS)
        val refGate = evaluateSignalGate(input.refSamples8k, minRmsDbfs = MIN_REF_RMS_DBFS)

        if (!micGate.passed) {
            return rejected(
                reason = micGate.rejectReason ?: "low_signal",
                refRmsDbfs = refGate.rmsDbfs,
                micRmsDbfs = micGate.rmsDbfs,
                appliedHwDelayUs = input.appliedHwDelayUs,
            )
        }
        if (!refGate.passed) {
            return rejected(
                reason = refGate.rejectReason ?: "low_signal",
                refRmsDbfs = refGate.rmsDbfs,
                micRmsDbfs = micGate.rmsDbfs,
                appliedHwDelayUs = input.appliedHwDelayUs,
            )
        }

        // Expected acoustic arrival of reference sample 0 at MLP:
        val tExpectedMlpAvrUs = input.refStartAvrUs + input.appliedHwDelayUs + input.airFlightUs
        // Reference sample index corresponding to mic sample 0 under zero residual error:
        val exactRefOffsetSamples = (input.micStartAvrUs - tExpectedMlpAvrUs).toDouble() / SAMPLE_PERIOD_US
        val baseRefOffsetSamples = exactRefOffsetSamples.roundToInt()
        val baseOffsetRemainderUs =
            (input.micStartAvrUs - tExpectedMlpAvrUs) - (baseRefOffsetSamples * SAMPLE_PERIOD_US)

        // Stage 1: Coarse ±500 ms spectral-flux onset envelope cross-correlation
        val micFlux = computeSpectralFluxEnvelope(input.micSamples8k)
        val refFlux = computeSpectralFluxEnvelope(input.refSamples8k)
        if (micFlux.size < 20 || refFlux.size < 20) {
            return rejected("low_signal", refGate.rmsDbfs, micGate.rmsDbfs, input.appliedHwDelayUs)
        }

        val coarseCandidates = findCoarseFluxLagCandidates(
            micFlux = micFlux,
            refFlux = refFlux,
            baseRefOffsetSamples = baseRefOffsetSamples,
            maxLagUs = COARSE_MAX_LAG_US,
        )
        if (coarseCandidates.isEmpty()) {
            return rejected("low_confidence", refGate.rmsDbfs, micGate.rmsDbfs, input.appliedHwDelayUs)
        }

        // Stage 2: Refine top coarse candidates with 4096-pt Welch-averaged GCC-PHAT (±15 ms window)
        var bestStage2: GccPhatResult? = null
        var bestCoarseSamples = 0
        for (coarseLagSamples in coarseCandidates) {
            val res = runGccPhatWindow(
                mic = input.micSamples8k,
                ref = input.refSamples8k,
                micStartSample = 0,
                micLengthSamples = input.micSamples8k.size,
                refOffsetSamples = baseRefOffsetSamples - coarseLagSamples,
                fineSearchSamples = (FINE_SEARCH_US / SAMPLE_PERIOD_US).roundToInt(),
            ) ?: continue
            if (bestStage2 == null || res.psr > bestStage2.psr) {
                bestStage2 = res
                bestCoarseSamples = coarseLagSamples
            }
        }

        val fullGcc = bestStage2 ?: return rejected(
            reason = "low_confidence",
            refRmsDbfs = refGate.rmsDbfs,
            micRmsDbfs = micGate.rmsDbfs,
            appliedHwDelayUs = input.appliedHwDelayUs,
        )

        val totalLagSamples = bestCoarseSamples.toDouble() + fullGcc.fineLagSamples
        val measuredLagUs = (totalLagSamples * SAMPLE_PERIOD_US + baseOffsetRemainderUs).roundToLong()

        // Gate (b): Peak sharpness (PSR >= 8.0 and peak/second >= 1.8 outside ±10 ms mainlobe)
        if (fullGcc.psr < MIN_FULL_PSR) {
            return rejected(
                reason = "low_confidence",
                refRmsDbfs = refGate.rmsDbfs,
                micRmsDbfs = micGate.rmsDbfs,
                appliedHwDelayUs = input.appliedHwDelayUs,
                measuredLagUs = measuredLagUs,
                psr = fullGcc.psr,
                peakToSecond = fullGcc.peakToSecondRatio,
            )
        }
        if (fullGcc.peakToSecondRatio < MIN_PEAK_TO_SECOND_RATIO) {
            return rejected(
                reason = "periodic_ambiguity",
                refRmsDbfs = refGate.rmsDbfs,
                micRmsDbfs = micGate.rmsDbfs,
                appliedHwDelayUs = input.appliedHwDelayUs,
                measuredLagUs = measuredLagUs,
                psr = fullGcc.psr,
                peakToSecond = fullGcc.peakToSecondRatio,
            )
        }

        // Gate (c): Two overlapping 2.5 s sub-windows ([0.0..2.5 s] and [2.0..4.5 s])
        val subWinLen = (2.5 * SAMPLE_RATE_HZ).roundToInt().coerceAtMost(input.micSamples8k.size)
        val sub2Start = (2.0 * SAMPLE_RATE_HZ).roundToInt()
            .coerceIn(0, (input.micSamples8k.size - subWinLen).coerceAtLeast(0))
        val fineSearchSamples = (FINE_SEARCH_US / SAMPLE_PERIOD_US).roundToInt()
        val sub1 = runGccPhatWindow(
            mic = input.micSamples8k,
            ref = input.refSamples8k,
            micStartSample = 0,
            micLengthSamples = subWinLen,
            refOffsetSamples = baseRefOffsetSamples - bestCoarseSamples,
            fineSearchSamples = fineSearchSamples,
        )
        val sub2 = runGccPhatWindow(
            mic = input.micSamples8k,
            ref = input.refSamples8k,
            micStartSample = sub2Start,
            micLengthSamples = (input.micSamples8k.size - sub2Start).coerceAtMost(subWinLen),
            refOffsetSamples = baseRefOffsetSamples - bestCoarseSamples,
            fineSearchSamples = fineSearchSamples,
        )
        if (sub1 == null || sub2 == null ||
            sub1.psr < MIN_SUBWINDOW_PSR ||
            sub2.psr < MIN_SUBWINDOW_PSR
        ) {
            return rejected(
                reason = "low_confidence",
                refRmsDbfs = refGate.rmsDbfs,
                micRmsDbfs = micGate.rmsDbfs,
                appliedHwDelayUs = input.appliedHwDelayUs,
                measuredLagUs = measuredLagUs,
                psr = fullGcc.psr,
                peakToSecond = fullGcc.peakToSecondRatio,
            )
        }
        val spreadUs = abs((sub1.fineLagSamples - sub2.fineLagSamples) * SAMPLE_PERIOD_US).roundToLong()
        if (spreadUs > MAX_SUBWINDOW_SPREAD_US) {
            return rejected(
                reason = "low_confidence",
                refRmsDbfs = refGate.rmsDbfs,
                micRmsDbfs = micGate.rmsDbfs,
                appliedHwDelayUs = input.appliedHwDelayUs,
                measuredLagUs = measuredLagUs,
                psr = fullGcc.psr,
                peakToSecond = fullGcc.peakToSecondRatio,
                subwindowSpreadUs = spreadUs,
            )
        }

        // Gate (d): Physical bounds
        val tMicArrivalAvrUs = tExpectedMlpAvrUs + measuredLagUs
        val recommendedHwDelayUs = input.appliedHwDelayUs + measuredLagUs
        if (abs(measuredLagUs) > MAX_ABS_LAG_US ||
            tMicArrivalAvrUs < input.refStartAvrUs ||
            recommendedHwDelayUs !in 0L..MAX_HW_DELAY_US
        ) {
            return rejected(
                reason = "out_of_range",
                refRmsDbfs = refGate.rmsDbfs,
                micRmsDbfs = micGate.rmsDbfs,
                appliedHwDelayUs = input.appliedHwDelayUs,
                measuredLagUs = measuredLagUs,
                psr = fullGcc.psr,
                peakToSecond = fullGcc.peakToSecondRatio,
                subwindowSpreadUs = spreadUs,
            )
        }

        val withinDeadband = abs(measuredLagUs) <= DEADBAND_US
        val confidence = ((fullGcc.psr / 25.0).coerceIn(0.0, 1.0) * 0.7 +
            (1.0 - (spreadUs.toDouble() / MAX_SUBWINDOW_SPREAD_US.toDouble()).coerceIn(0.0, 1.0)) * 0.3)
            .coerceIn(0.0, 1.0)

        return AutoSyncCorrelationResult(
            accepted = true,
            withinDeadband = withinDeadband,
            rejectReason = null,
            measuredLagUs = measuredLagUs,
            recommendedHwDelayUs = recommendedHwDelayUs,
            refRmsDbfs = refGate.rmsDbfs,
            micRmsDbfs = micGate.rmsDbfs,
            psr = fullGcc.psr,
            peakToSecondRatio = fullGcc.peakToSecondRatio,
            subwindowSpreadUs = spreadUs,
            confidence = confidence,
        )
    }

    private fun evaluateSignalGate(samples: ShortArray, minRmsDbfs: Double): SignalGateReport {
        if (samples.size < STFT_SIZE * 4) {
            return SignalGateReport(false, -96.0, 0.0, 0.0, "low_signal")
        }
        var sumSq = 0.0
        var clipped = 0
        for (s in samples) {
            val v = s.toInt()
            if (abs(v) >= CLIP_THRESHOLD_ABS) clipped++
            val norm = v / 32768.0
            sumSq += norm * norm
        }
        val rms = sqrt(sumSq / samples.size)
        val rmsDbfs = if (rms > 1e-9) 20.0 * log10(rms) else -96.0
        val clippedFraction = clipped.toDouble() / samples.size.toDouble()

        if (clippedFraction >= MAX_CLIPPED_FRACTION) {
            return SignalGateReport(false, rmsDbfs, clippedFraction, 0.0, "clipped_audio")
        }
        if (rmsDbfs < minRmsDbfs) {
            return SignalGateReport(false, rmsDbfs, clippedFraction, 0.0, "low_signal")
        }

        val flux = computeSpectralFluxEnvelope(samples)
        if (flux.isEmpty()) {
            return SignalGateReport(false, rmsDbfs, clippedFraction, 0.0, "low_signal")
        }
        // Adaptive activity check: a steady tonal drone has near-zero spectral flux across frames;
        // dialogue/action has >= 25% of frames with meaningful positive spectral change.
        var activeFrames = 0
        for (v in flux) {
            if (v > FLUX_ACTIVE_FRAME_THRESHOLD) activeFrames++
        }
        val activeFraction = activeFrames.toDouble() / flux.size.toDouble()
        if (activeFraction < MIN_ACTIVE_FLUX_FRACTION) {
            return SignalGateReport(false, rmsDbfs, clippedFraction, activeFraction, "low_signal")
        }
        return SignalGateReport(true, rmsDbfs, clippedFraction, activeFraction, null)
    }

    private fun computeSpectralFluxEnvelope(samples: ShortArray): DoubleArray {
        if (samples.size < STFT_SIZE) return DoubleArray(0)
        val numFrames = ((samples.size - STFT_SIZE) / STFT_HOP) + 1
        if (numFrames <= 1) return DoubleArray(0)

        val binLow = ((BAND_LOW_HZ * STFT_SIZE) / SAMPLE_RATE_HZ).roundToInt().coerceAtLeast(1)
        val binHigh = ((BAND_HIGH_HZ * STFT_SIZE) / SAMPLE_RATE_HZ).roundToInt().coerceAtMost(STFT_SIZE / 2 - 1)
        val bandWidth = (binHigh - binLow + 1).coerceAtLeast(1)

        val re = DoubleArray(STFT_SIZE)
        val im = DoubleArray(STFT_SIZE)
        val prevLogMag = DoubleArray(bandWidth)
        val flux = DoubleArray(numFrames)
        val win = hannStft

        for (f in 0 until numFrames) {
            val start = f * STFT_HOP
            for (i in 0 until STFT_SIZE) {
                re[i] = (samples[start + i].toDouble() / 32768.0) * win[i]
                im[i] = 0.0
            }
            fftInPlace(re, im, inverse = false)
            var frameFlux = 0.0
            for (k in binLow..binHigh) {
                val mag = sqrt(re[k] * re[k] + im[k] * im[k])
                val logMag = ln(1.0 + 10.0 * mag)
                val idx = k - binLow
                if (f > 0) {
                    val diff = logMag - prevLogMag[idx]
                    if (diff > 0.0) frameFlux += diff
                }
                prevLogMag[idx] = logMag
            }
            flux[f] = frameFlux
        }
        return flux
    }

    private fun findCoarseFluxLagCandidates(
        micFlux: DoubleArray,
        refFlux: DoubleArray,
        baseRefOffsetSamples: Int,
        maxLagUs: Long,
    ): List<Int> {
        val baseRefOffsetFrames = (baseRefOffsetSamples.toDouble() / STFT_HOP).roundToInt()
        val maxLagFrames = (maxLagUs.toDouble() / (STFT_HOP * SAMPLE_PERIOD_US)).roundToInt()

        val micZ = zNormalize(micFlux)
        val refZ = zNormalize(refFlux)

        val scores = ArrayList<Pair<Int, Double>>(maxLagFrames * 2 + 1)
        for (lagFrames in -maxLagFrames..maxLagFrames) {
            // Positive measured_lag means mic[i] aligns with ref[i + baseRefOffset - lag]
            val refShift = baseRefOffsetFrames - lagFrames
            val iStart = max(0, -refShift)
            val iEnd = min(micZ.size, refZ.size - refShift)
            val count = iEnd - iStart
            if (count < 40) continue // Need >= 200 ms overlap
            var dot = 0.0
            for (i in iStart until iEnd) {
                dot += micZ[i] * refZ[i + refShift]
            }
            scores.add(lagFrames to (dot / count.toDouble()))
        }
        if (scores.isEmpty()) return emptyList()
        scores.sortByDescending { it.second }

        // Pick top 3 well-separated coarse peaks (>= 15 ms / 3 hops apart) to refine in Stage 2
        val chosen = ArrayList<Int>(3)
        for ((lagF, _) in scores) {
            if (chosen.none { abs(it - lagF) < 3 }) {
                chosen.add(lagF)
                if (chosen.size >= 3) break
            }
        }
        return chosen.map { it * STFT_HOP }
    }

    private data class GccPhatResult(
        val fineLagSamples: Double,
        val psr: Double,
        val peakToSecondRatio: Double,
    )

    private fun runGccPhatWindow(
        mic: ShortArray,
        ref: ShortArray,
        micStartSample: Int,
        micLengthSamples: Int,
        refOffsetSamples: Int,
        fineSearchSamples: Int,
    ): GccPhatResult? {
        if (micLengthSamples < GCC_FFT_SIZE) return null

        val micRe = DoubleArray(GCC_FFT_SIZE)
        val micIm = DoubleArray(GCC_FFT_SIZE)
        val refRe = DoubleArray(GCC_FFT_SIZE)
        val refIm = DoubleArray(GCC_FFT_SIZE)
        val crossRe = DoubleArray(GCC_FFT_SIZE)
        val crossIm = DoubleArray(GCC_FFT_SIZE)
        val win = hannGcc

        var framesUsed = 0
        var pos = micStartSample
        val micLimit = min(mic.size, micStartSample + micLengthSamples)
        while (pos + GCC_FFT_SIZE <= micLimit) {
            val rPos = pos + refOffsetSamples
            if (rPos >= 0 && rPos + GCC_FFT_SIZE <= ref.size) {
                for (i in 0 until GCC_FFT_SIZE) {
                    micRe[i] = (mic[pos + i].toDouble() / 32768.0) * win[i]
                    micIm[i] = 0.0
                    refRe[i] = (ref[rPos + i].toDouble() / 32768.0) * win[i]
                    refIm[i] = 0.0
                }
                fftInPlace(micRe, micIm, inverse = false)
                fftInPlace(refRe, refIm, inverse = false)
                for (k in 0 until GCC_FFT_SIZE) {
                    // X[k] * conj(Y[k]) -> peak at positive lag +d when mic[n] = ref[n - d]
                    crossRe[k] += micRe[k] * refRe[k] + micIm[k] * refIm[k]
                    crossIm[k] += micIm[k] * refRe[k] - micRe[k] * refIm[k]
                }
                framesUsed++
            }
            pos += GCC_HOP_SIZE
        }
        if (framesUsed == 0) return null

        // Band-limited (250–3500 Hz) PHAT weighting with eps = 1e-6
        val kLow = ((BAND_LOW_HZ * GCC_FFT_SIZE) / SAMPLE_RATE_HZ).roundToInt().coerceAtLeast(1)
        val kHigh = ((BAND_HIGH_HZ * GCC_FFT_SIZE) / SAMPLE_RATE_HZ).roundToInt().coerceAtMost(GCC_FFT_SIZE / 2 - 1)
        val phatRe = DoubleArray(GCC_FFT_SIZE)
        val phatIm = DoubleArray(GCC_FFT_SIZE)
        for (k in kLow..kHigh) {
            val re = crossRe[k]
            val im = crossIm[k]
            val mag = sqrt(re * re + im * im) + GCC_EPS
            val wr = re / mag
            val wi = im / mag
            phatRe[k] = wr
            phatIm[k] = wi
            // Conjugate symmetry for real IFFT
            val mk = GCC_FFT_SIZE - k
            phatRe[mk] = wr
            phatIm[mk] = -wi
        }
        fftInPlace(phatRe, phatIm, inverse = true)

        // Search peak in [-fineSearchSamples, +fineSearchSamples]
        val searchRadius = fineSearchSamples.coerceIn(8, GCC_FFT_SIZE / 4)
        var bestLag = 0
        var bestVal = Double.NEGATIVE_INFINITY
        for (lag in -searchRadius..searchRadius) {
            val idx = if (lag >= 0) lag else GCC_FFT_SIZE + lag
            val v = phatRe[idx]
            if (v > bestVal) {
                bestVal = v
                bestLag = lag
            }
        }
        if (!bestVal.isFinite() || bestVal <= 0.0) return null

        // Parabolic sub-sample interpolation around bestLag
        val idxM1 = if (bestLag - 1 >= 0) bestLag - 1 else GCC_FFT_SIZE + (bestLag - 1)
        val idx0 = if (bestLag >= 0) bestLag else GCC_FFT_SIZE + bestLag
        val idxP1 = if (bestLag + 1 >= 0) bestLag + 1 else GCC_FFT_SIZE + (bestLag + 1)
        val yM1 = phatRe[idxM1]
        val y0 = phatRe[idx0]
        val yP1 = phatRe[idxP1]
        val denom = yM1 - 2.0 * y0 + yP1
        val subDelta = if (abs(denom) > 1e-12) {
            (0.5 * (yM1 - yP1) / denom).coerceIn(-0.5, 0.5)
        } else {
            0.0
        }

        // Compute background median, MAD, and second peak outside ±10 ms mainlobe across ±60 ms evaluation band
        val mainlobeSamples = (MAINLOBE_EXCLUDE_US / SAMPLE_PERIOD_US).roundToInt()
        val evalRadius = max(searchRadius * 2, mainlobeSamples * 4).coerceAtMost(GCC_FFT_SIZE / 4)
        val bgValues = ArrayList<Double>(evalRadius * 2)
        var secondPeak = 0.0
        for (lag in -evalRadius..evalRadius) {
            if (abs(lag - bestLag) <= mainlobeSamples) continue
            val idx = if (lag >= 0) lag else GCC_FFT_SIZE + lag
            val v = phatRe[idx]
            bgValues.add(v)
            if (v > secondPeak) secondPeak = v
        }
        if (bgValues.isEmpty()) return null
        bgValues.sort()
        val median = bgValues[bgValues.size / 2]
        val absDevs = DoubleArray(bgValues.size) { abs(bgValues[it] - median) }
        absDevs.sort()
        val mad = absDevs[absDevs.size / 2].coerceAtLeast(1e-6)
        val psr = (bestVal - median) / mad
        val peakToSecond = if (secondPeak > 1e-9) bestVal / secondPeak else 999.0

        return GccPhatResult(
            fineLagSamples = bestLag.toDouble() + subDelta,
            psr = psr,
            peakToSecondRatio = peakToSecond,
        )
    }

    private fun zNormalize(values: DoubleArray): DoubleArray {
        var sum = 0.0
        for (v in values) sum += v
        val mean = sum / values.size.coerceAtLeast(1)
        var varSum = 0.0
        for (v in values) {
            val d = v - mean
            varSum += d * d
        }
        val std = sqrt(varSum / values.size.coerceAtLeast(1)).coerceAtLeast(1e-9)
        return DoubleArray(values.size) { (values[it] - mean) / std }
    }

    /** In-place iterative radix-2 Cooley-Tukey FFT (`n` must be a power of 2). */
    internal fun fftInPlace(re: DoubleArray, im: DoubleArray, inverse: Boolean) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]
                re[i] = re[j]
                re[j] = tr
                val ti = im[i]
                im[i] = im[j]
                im[j] = ti
            }
        }
        val sign = if (inverse) 1.0 else -1.0
        var len = 2
        while (len <= n) {
            val half = len shr 1
            val ang = sign * 2.0 * PI / len
            val wLenRe = cos(ang)
            val wLenIm = sin(ang)
            var i = 0
            while (i < n) {
                var wRe = 1.0
                var wIm = 0.0
                for (k in 0 until half) {
                    val uRe = re[i + k]
                    val uIm = im[i + k]
                    val vRe = re[i + k + half] * wRe - im[i + k + half] * wIm
                    val vIm = re[i + k + half] * wIm + im[i + k + half] * wRe
                    re[i + k] = uRe + vRe
                    im[i + k] = uIm + vIm
                    re[i + k + half] = uRe - vRe
                    im[i + k + half] = uIm - vIm
                    val nextWRe = wRe * wLenRe - wIm * wLenIm
                    wIm = wRe * wLenIm + wIm * wLenRe
                    wRe = nextWRe
                }
                i += len
            }
            len = len shl 1
        }
        if (inverse) {
            val invN = 1.0 / n.toDouble()
            for (i in 0 until n) {
                re[i] *= invN
                im[i] *= invN
            }
        }
    }

    private fun rejected(
        reason: String,
        refRmsDbfs: Double,
        micRmsDbfs: Double,
        appliedHwDelayUs: Long,
        measuredLagUs: Long = 0L,
        psr: Double = 0.0,
        peakToSecond: Double = 0.0,
        subwindowSpreadUs: Long = 0L,
    ): AutoSyncCorrelationResult = AutoSyncCorrelationResult(
        accepted = false,
        withinDeadband = false,
        rejectReason = reason,
        measuredLagUs = measuredLagUs,
        recommendedHwDelayUs = appliedHwDelayUs,
        refRmsDbfs = refRmsDbfs,
        micRmsDbfs = micRmsDbfs,
        psr = psr,
        peakToSecondRatio = peakToSecond,
        subwindowSpreadUs = subwindowSpreadUs,
        confidence = 0.0,
    )

    private const val FLUX_ACTIVE_FRAME_THRESHOLD: Double = 0.05
}
