package dev.spatialfin.fcast.session.calibration

import android.content.Context
import android.media.AudioManager
import dev.jdtech.jellyfin.cast.adapter.sendspinavr.CalibrationChimeRequest
import dev.jdtech.jellyfin.cast.adapter.sendspinavr.RoomProfileResponse
import dev.jdtech.jellyfin.cast.adapter.sendspinavr.SendspinAvrHttpClient
import dev.jdtech.jellyfin.core.audio.VoiceCaptureSuspensionRegistry
import dev.jdtech.jellyfin.player.core.splitav.CalibrationCapture
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Guided Auto Speaker Level-Matching orchestrator and pure-Kotlin acoustic solver.
 *
 * Uses `POST /api/v1/calibration/chime` (`signal = "pink_noise_bandlimited"`, `500 Hz – 2 kHz`
 * LR4) and [CalibrationCapture] to measure relative acoustic loudness across configured non-LFE
 * speakers, validate ambient SNR (`>= 15.0 dB`) and mic clipping/AGC behavior, and compute
 * cut-only `trim_db` offsets clamped to `[-12.0, 0.0] dB`.
 */
class TheaterLevelMatcher(
    private val context: Context,
    private val httpClient: SendspinAvrHttpClient,
) {
    enum class ChannelStatus {
        OK,
        LOW_SNR,
        CLIPPED,
    }

    data class SkippedChannel(
        val role: String,
        val reason: String,
    )

    data class ChannelMeasurement(
        val role: String,
        val previousTrimDb: Double,
        val measuredDbfs: Double,
        val snrDb: Double,
        val status: ChannelStatus,
        val agcDriftDetected: Boolean = false,
        val proposedTrimDb: Double? = null,
    )

    data class LevelMatchResult(
        val ambientDbfs: Double,
        val referenceRole: String?,
        val measuredSpreadDb: Double,
        val channels: List<ChannelMeasurement>,
        val skippedChannels: List<SkippedChannel>,
        val agcFallbackWarning: Boolean,
        val agcDriftDetected: Boolean,
        val duplicateRoleWarning: String? = null,
    ) {
        val hasBlockingIssue: Boolean
            get() = channels.isEmpty() || channels.any { it.status != ChannelStatus.OK }

        val proposedTrimsByRole: Map<String, Double>
            get() = channels.mapNotNull { ch ->
                if (ch.status == ChannelStatus.OK && ch.proposedTrimDb != null) {
                    ch.role.uppercase(Locale.US) to ch.proposedTrimDb
                } else {
                    null
                }
            }.toMap()
    }

    sealed interface RunOutcome {
        data class Success(val result: LevelMatchResult) : RunOutcome
        data class ValidationFailed(val message: String) : RunOutcome
        data class HttpFailed(val error: SendspinAvrHttpClient.HttpResult.Error) : RunOutcome
        data class AudioFailed(val message: String) : RunOutcome
    }

    suspend fun runLevelMatch(
        endpoint: SendspinAvrHttpClient.Endpoint,
        bearerToken: String,
        roomProfile: RoomProfileResponse,
        selectedGainDbfs: Double = DEFAULT_GAIN_DBFS,
        onProgress: (role: String?, message: String) -> Unit = { _, _ -> },
    ): RunOutcome = withContext(Dispatchers.IO) {
        val plan = buildChannelPlan(roomProfile)
        if (plan.orderedRoles.size < 2) {
            return@withContext RunOutcome.ValidationFailed(
                "At least 2 non-LFE speakers are required for Auto Level-Matching.",
            )
        }

        val gainDbfs = selectedGainDbfs.coerceIn(-30.0, MAX_LEVEL_MATCH_GAIN_DBFS)
        val audioManager = runCatching {
            context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        }.getOrNull()

        val lease = VoiceCaptureSuspensionRegistry.acquire("theater_level_match")
        try {
            onProgress(null, "Measuring ambient room noise floor (1.5 s)… keep quiet.")
            val ambientCapture = runCatching {
                CalibrationCapture(
                    sampleRateHz = SAMPLE_RATE_HZ,
                    durationSeconds = AMBIENT_DURATION_S,
                    audioManager = audioManager,
                ).capture()
            }.getOrElse { err ->
                return@withContext RunOutcome.AudioFailed(
                    err.message ?: "Microphone capture failed during ambient noise measurement.",
                )
            }
            var agcFallback = !ambientCapture.usedUnprocessedSource
            val ambientFiltered = lr4Bandpass500To2000Hz(ambientCapture.samples, SAMPLE_RATE_HZ)
            val ambientDbfs = rmsDbfs(ambientFiltered)

            val rawMeasurements = mutableListOf<ChannelMeasurement>()
            val skipped = plan.skipped.toMutableList()
            val previousTrimByRole = roomProfile.speakers.associate {
                it.role.uppercase(Locale.US) to it.trimDb
            }

            plan.orderedRoles.forEachIndexed { idx, role ->
                val leadInMs = if (idx == 0) FIRST_SPEAKER_LEAD_IN_MS else null
                onProgress(
                    role,
                    "Measuring $role (${idx + 1}/${plan.orderedRoles.size})…",
                )
                val chimeRes = httpClient.playChime(
                    endpoint = endpoint,
                    bearerToken = bearerToken,
                    request = CalibrationChimeRequest(
                        role = role,
                        signal = SIGNAL_BANDLIMITED_PINK,
                        gainDbfs = gainDbfs,
                        durationMs = BURST_DURATION_MS,
                        leadInMs = leadInMs,
                    ),
                )
                when (chimeRes) {
                    is SendspinAvrHttpClient.HttpResult.Error -> {
                        if (chimeRes.httpStatus == 503 &&
                            chimeRes.errorCode == "speaker_offline_critical"
                        ) {
                            skipped.add(SkippedChannel(role, "offline"))
                            return@forEachIndexed
                        }
                        return@withContext RunOutcome.HttpFailed(chimeRes)
                    }
                    is SendspinAvrHttpClient.HttpResult.Success -> Unit
                }

                val captureDurationS = ((leadInMs ?: 0) + SERVER_LEAD_MS + BURST_DURATION_MS + CAPTURE_TAIL_MS) / 1_000.0
                val capture = runCatching {
                    CalibrationCapture(
                        sampleRateHz = SAMPLE_RATE_HZ,
                        durationSeconds = captureDurationS,
                        audioManager = audioManager,
                    ).capture()
                }.getOrElse { err ->
                    return@withContext RunOutcome.AudioFailed(
                        err.message ?: "Microphone capture failed while measuring $role.",
                    )
                }
                if (!capture.usedUnprocessedSource) {
                    agcFallback = true
                }

                val clipped = hasPcmClipping(capture.samples)
                val filtered = lr4Bandpass500To2000Hz(capture.samples, SAMPLE_RATE_HZ)
                val steady = detectSteadyWindow(filtered, SAMPLE_RATE_HZ, ambientDbfs)
                val measuredDbfs = if (steady.valid) {
                    medianWindowRmsDbfs(steady.windowDbfs)
                } else {
                    ambientDbfs
                }
                val snrDb = measuredDbfs - ambientDbfs
                val agcDrift = steady.valid && hasAgcDrift(steady.windowDbfs)
                val status = when {
                    clipped -> ChannelStatus.CLIPPED
                    !steady.valid || snrDb < MIN_SNR_DB -> ChannelStatus.LOW_SNR
                    else -> ChannelStatus.OK
                }
                rawMeasurements.add(
                    ChannelMeasurement(
                        role = role,
                        previousTrimDb = previousTrimByRole[role] ?: 0.0,
                        measuredDbfs = measuredDbfs,
                        snrDb = snrDb,
                        status = status,
                        agcDriftDetected = agcDrift,
                    ),
                )

                if (idx + 1 < plan.orderedRoles.size) {
                    delay(INTER_SPEAKER_DECAY_MS)
                }
            }

            val solved = solveCutOnlyTrims(rawMeasurements)
            RunOutcome.Success(
                LevelMatchResult(
                    ambientDbfs = ambientDbfs,
                    referenceRole = solved.referenceRole,
                    measuredSpreadDb = solved.spreadDb,
                    channels = solved.channels,
                    skippedChannels = skipped,
                    agcFallbackWarning = agcFallback,
                    agcDriftDetected = solved.channels.any { it.agcDriftDetected },
                    duplicateRoleWarning = plan.duplicateRoleWarning,
                ),
            )
        } finally {
            lease.close()
        }
    }

    data class SteadyWindowResult(
        val valid: Boolean,
        val windowDbfs: List<Double>,
    )

    data class SolvedTrims(
        val referenceRole: String?,
        val referenceDbfs: Double?,
        val spreadDb: Double,
        val channels: List<ChannelMeasurement>,
    )

    data class ChannelPlan(
        val orderedRoles: List<String>,
        val skipped: List<SkippedChannel>,
        val duplicateRoleWarning: String?,
    )

    companion object {
        const val SAMPLE_RATE_HZ: Int = 48_000
        const val SIGNAL_BANDLIMITED_PINK: String = "pink_noise_bandlimited"
        const val DEFAULT_GAIN_DBFS: Double = -24.0
        const val MAX_LEVEL_MATCH_GAIN_DBFS: Double = -18.0
        const val AMBIENT_DURATION_S: Double = 1.5
        const val FIRST_SPEAKER_LEAD_IN_MS: Int = 1_500
        const val SERVER_LEAD_MS: Int = 650
        const val BURST_DURATION_MS: Int = 2_500
        const val CAPTURE_TAIL_MS: Int = 1_000
        const val INTER_SPEAKER_DECAY_MS: Long = 1_000L
        const val WINDOW_MS: Int = 200
        const val PLATEAU_MARGIN_DB: Double = 10.0
        const val MIN_STEADY_WINDOWS: Int = 3
        const val MIN_SNR_DB: Double = 15.0
        const val MIN_TRIM_DB: Double = -12.0
        const val MAX_TRIM_DB: Double = 0.0
        const val CLIP_THRESHOLD_PCM16: Int = 32_700
        const val SILENCE_FLOOR_DBFS: Double = -96.0
        private val FRONT_PRIORITY_ORDER: List<String> = listOf("FC", "FL", "FR", "STEREO_L", "STEREO_R")

        fun buildChannelPlan(roomProfile: RoomProfileResponse): ChannelPlan {
            val skipped = mutableListOf<SkippedChannel>()
            val seenNonLfe = LinkedHashSet<String>()
            val duplicates = LinkedHashSet<String>()

            for (sp in roomProfile.speakers) {
                val role = sp.role.trim().uppercase(Locale.US)
                if (role.isEmpty()) continue
                if (role.startsWith("LFE")) {
                    skipped.add(SkippedChannel(role, "LFE subwoofer skipped (use manual trim or UMIK-1)"))
                    continue
                }
                if (!seenNonLfe.add(role)) {
                    duplicates.add(role)
                }
            }

            val prioritized = mutableListOf<String>()
            for (front in FRONT_PRIORITY_ORDER) {
                if (seenNonLfe.contains(front)) {
                    prioritized.add(front)
                }
            }
            for (role in seenNonLfe) {
                if (role !in prioritized) {
                    prioritized.add(role)
                }
            }

            val dupWarn = if (duplicates.isNotEmpty()) {
                "Duplicate non-LFE role(s) detected (${duplicates.joinToString()}): level-match measures each role once."
            } else {
                null
            }
            return ChannelPlan(
                orderedRoles = prioritized,
                skipped = skipped,
                duplicateRoleWarning = dupWarn,
            )
        }

        fun hasPcmClipping(samples: ShortArray): Boolean {
            for (s in samples) {
                if (abs(s.toInt()) >= CLIP_THRESHOLD_PCM16) return true
            }
            return false
        }

        /**
         * 4th-order Linkwitz-Riley (`LR4`, `500 Hz – 2 kHz`) bandpass filter:
         * two cascaded 2nd-order Butterworth HPF stages (`Q = 0.7071`) + two LPF stages (`Q = 0.7071`).
         */
        fun lr4Bandpass500To2000Hz(
            samples: ShortArray,
            sampleRateHz: Int = SAMPLE_RATE_HZ,
        ): DoubleArray {
            val fs = sampleRateHz.coerceAtLeast(8_000).toDouble()
            val hp1 = Biquad.highpass(500.0, fs)
            val hp2 = Biquad.highpass(500.0, fs)
            val lp1 = Biquad.lowpass(2_000.0, fs)
            val lp2 = Biquad.lowpass(2_000.0, fs)
            val out = DoubleArray(samples.size)
            for (i in samples.indices) {
                val x = samples[i].toDouble() / 32_768.0
                val h = hp2.process(hp1.process(x))
                out[i] = lp2.process(lp1.process(h))
            }
            return out
        }

        fun rmsDbfs(samples: DoubleArray, start: Int = 0, length: Int = samples.size - start): Double {
            if (length <= 0 || start < 0 || start >= samples.size) return SILENCE_FLOOR_DBFS
            val end = (start + length).coerceAtMost(samples.size)
            val count = end - start
            if (count <= 0) return SILENCE_FLOOR_DBFS
            var sumSq = 0.0
            for (i in start until end) {
                val v = samples[i]
                sumSq += v * v
            }
            val rms = sqrt(sumSq / count)
            return if (rms <= 1e-6) {
                SILENCE_FLOOR_DBFS
            } else {
                (20.0 * log10(rms)).coerceAtLeast(SILENCE_FLOOR_DBFS)
            }
        }

        /**
         * Splits [filtered] into 200 ms windows, locates the longest contiguous steady plateau
         * above `ambientDbfs + 10.0 dB`, discards 200 ms (1 window) from both onset and offset
         * edges, and requires at least 3 surviving windows.
         */
        fun detectSteadyWindow(
            filtered: DoubleArray,
            sampleRateHz: Int,
            ambientDbfs: Double,
        ): SteadyWindowResult {
            val winSamples = ((sampleRateHz.coerceAtLeast(1) * WINDOW_MS) / 1_000).coerceAtLeast(1)
            val numWindows = filtered.size / winSamples
            if (numWindows < MIN_STEADY_WINDOWS + 2) {
                return SteadyWindowResult(valid = false, windowDbfs = emptyList())
            }
            val threshold = ambientDbfs + PLATEAU_MARGIN_DB
            val allDbfs = DoubleArray(numWindows) { idx ->
                rmsDbfs(filtered, idx * winSamples, winSamples)
            }

            var bestStart = -1
            var bestLen = 0
            var curStart = -1
            for (i in 0 until numWindows) {
                if (allDbfs[i] > threshold) {
                    if (curStart < 0) curStart = i
                    val len = i - curStart + 1
                    if (len > bestLen) {
                        bestStart = curStart
                        bestLen = len
                    }
                } else {
                    curStart = -1
                }
            }

            if (bestStart < 0 || bestLen < MIN_STEADY_WINDOWS + 2) {
                return SteadyWindowResult(valid = false, windowDbfs = emptyList())
            }

            // Discard 200 ms (1 window) from onset and offset edges
            val trimmedStart = bestStart + 1
            val trimmedEndExclusive = bestStart + bestLen - 1
            val trimmed = (trimmedStart until trimmedEndExclusive).map { allDbfs[it] }
            if (trimmed.size < MIN_STEADY_WINDOWS) {
                return SteadyWindowResult(valid = false, windowDbfs = emptyList())
            }
            return SteadyWindowResult(valid = true, windowDbfs = trimmed)
        }

        fun medianWindowRmsDbfs(windowDbfs: List<Double>): Double {
            if (windowDbfs.isEmpty()) return SILENCE_FLOOR_DBFS
            val sorted = windowDbfs.sorted()
            val mid = sorted.size / 2
            return if (sorted.size % 2 == 1) {
                sorted[mid]
            } else {
                (sorted[mid - 1] + sorted[mid]) * 0.5
            }
        }

        /**
         * Flags suspected mobile-mic AGC pumping when at least 6 steady 200 ms sub-windows exist
         * and the final three drop more than 2.0 dB below the first three.
         */
        fun hasAgcDrift(windowDbfs: List<Double>): Boolean {
            if (windowDbfs.size < 6) return false
            val firstThree = (windowDbfs[0] + windowDbfs[1] + windowDbfs[2]) / 3.0
            val n = windowDbfs.size
            val lastThree = (windowDbfs[n - 3] + windowDbfs[n - 2] + windowDbfs[n - 1]) / 3.0
            return (firstThree - lastThree) > 2.0
        }

        /**
         * Solves cut-only `trim_db` corrections (`[-12.0, 0.0] dB`, `0.1 dB` step) over `OK`
         * channels, excluding `LOW_SNR` and `CLIPPED` channels from reference selection and shift.
         */
        fun solveCutOnlyTrims(measurements: List<ChannelMeasurement>): SolvedTrims {
            val valid = measurements.filter { it.status == ChannelStatus.OK }
            if (valid.isEmpty()) {
                return SolvedTrims(
                    referenceRole = null,
                    referenceDbfs = null,
                    spreadDb = 0.0,
                    channels = measurements.map { it.copy(proposedTrimDb = null) },
                )
            }

            val refChannel = valid.firstOrNull { it.role.equals("FC", ignoreCase = true) }
                ?: valid.firstOrNull { it.role.equals("FL", ignoreCase = true) }
                ?: valid.firstOrNull { it.role.equals("STEREO_L", ignoreCase = true) }
            val refDbfs = refChannel?.measuredDbfs ?: medianWindowRmsDbfs(valid.map { it.measuredDbfs })
            val refRole = refChannel?.role ?: "Median"

            val rawByRole = valid.associate { it.role to (refDbfs - it.measuredDbfs) }
            val shift = max(0.0, rawByRole.values.maxOrNull() ?: 0.0)

            val minMeas = valid.minOf { it.measuredDbfs }
            val maxMeas = valid.maxOf { it.measuredDbfs }
            val spreadDb = (maxMeas - minMeas).coerceAtLeast(0.0)

            val solvedChannels = measurements.map { ch ->
                if (ch.status != ChannelStatus.OK) {
                    ch.copy(proposedTrimDb = null)
                } else {
                    val raw = rawByRole[ch.role] ?: 0.0
                    val cutOnly = (raw - shift).coerceIn(MIN_TRIM_DB, MAX_TRIM_DB)
                    val rounded = (cutOnly * 10.0).roundToInt() / 10.0
                    val clean = if (abs(rounded) < 1e-6) 0.0 else rounded
                    ch.copy(proposedTrimDb = clean)
                }
            }

            return SolvedTrims(
                referenceRole = refRole,
                referenceDbfs = refDbfs,
                spreadDb = spreadDb,
                channels = solvedChannels,
            )
        }
    }

    private class Biquad(
        private val b0: Double,
        private val b1: Double,
        private val b2: Double,
        private val a1: Double,
        private val a2: Double,
    ) {
        private var z1: Double = 0.0
        private var z2: Double = 0.0

        fun process(x: Double): Double {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }

        companion object {
            private const val Q_BUTTERWORTH: Double = 0.7071067811865476

            fun highpass(freqHz: Double, fs: Double): Biquad {
                val w0 = 2.0 * PI * freqHz / fs
                val cosW = cos(w0)
                val alpha = sin(w0) / (2.0 * Q_BUTTERWORTH)
                val a0 = 1.0 + alpha
                return Biquad(
                    b0 = ((1.0 + cosW) * 0.5) / a0,
                    b1 = (-(1.0 + cosW)) / a0,
                    b2 = ((1.0 + cosW) * 0.5) / a0,
                    a1 = (-2.0 * cosW) / a0,
                    a2 = (1.0 - alpha) / a0,
                )
            }

            fun lowpass(freqHz: Double, fs: Double): Biquad {
                val w0 = 2.0 * PI * freqHz / fs
                val cosW = cos(w0)
                val alpha = sin(w0) / (2.0 * Q_BUTTERWORTH)
                val a0 = 1.0 + alpha
                return Biquad(
                    b0 = ((1.0 - cosW) * 0.5) / a0,
                    b1 = (1.0 - cosW) / a0,
                    b2 = ((1.0 - cosW) * 0.5) / a0,
                    a1 = (-2.0 * cosW) / a0,
                    a2 = (1.0 - alpha) / a0,
                )
            }
        }
    }
}
