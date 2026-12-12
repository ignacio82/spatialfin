package dev.jdtech.jellyfin.player.core.splitav

import android.annotation.SuppressLint
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Shared one-shot volatile-RAM microphone capture used by room calibration wizards and
 * Phase 3 tone-free Live Auto-Sync.
 *
 * Security & privacy invariant: samples stay strictly in volatile RAM, are never written to
 * disk or logged, and are zeroed on error/cancellation (callers should call [zeroSamples]
 * in `finally` after consuming [Result.samples]).
 */
class CalibrationCapture(
    private val sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ,
    private val durationSeconds: Double = DEFAULT_LIVE_AUTO_SYNC_DURATION_SECONDS,
    private val preferredInputDevice: AudioDeviceInfo? = null,
    private val audioManager: AudioManager? = null,
    private val suspendVoiceCapture: (() -> AutoCloseable)? = null,
    private val rejectBluetoothRoutedDevice: Boolean = false,
    private val requireMonotonicTimestamps: Boolean = false,
) {

    class CaptureRejectedException(
        val rejectReason: String,
        message: String,
    ) : IllegalStateException(message)

    data class TimestampValidation(
        val valid: Boolean,
        val medianAnchorBoottimeUs: Long?,
        val driftUs: Long,
        val sampleCount: Int,
    )

    data class Result(
        val samples: ShortArray,
        /** Wall-clock time the AudioRecord was started — anchor for onset latency math. */
        val captureStartWallMs: Long,
        /** `CLOCK_BOOTTIME` (`SystemClock.elapsedRealtime()`) time of the first captured sample. */
        val captureStartMonotonicMs: Long,
        /** True when [captureStartMonotonicMs] came from AudioRecord.getTimestamp(TIMEBASE_BOOTTIME). */
        val usedAudioRecordTimestamp: Boolean,
        /** True when [MediaRecorder.AudioSource.UNPROCESSED] was supported and selected. */
        val usedUnprocessedSource: Boolean = false,
        /** Microsecond-precision `CLOCK_BOOTTIME` anchor of sample 0 (`AudioTimestamp.nanoTime / 1_000`). */
        val captureStartBoottimeUs: Long = captureStartMonotonicMs * 1_000L,
        /** AudioSource label for numeric-only diagnostics (`UNPROCESSED` or `MIC`). */
        val micSourceName: String = if (usedUnprocessedSource) "UNPROCESSED" else "MIC",
        /** Routed [AudioDeviceInfo.getType] if reported by Android, or `-1`. */
        val routedDeviceType: Int = -1,
        /** Max spread across mid/late `AudioTimestamp(TIMEBASE_BOOTTIME)` reads in microseconds. */
        val timestampDriftUs: Long = 0L,
        /** Number of monotonic timestamp reads collected. */
        val timestampSampleCount: Int = if (usedAudioRecordTimestamp) 1 else 0,
    )

    /**
     * Block until [durationSeconds] of audio have been captured. Caller must hold RECORD_AUDIO
     * permission; throws [CaptureRejectedException] on BT routing or invalid timestamps.
     */
    @SuppressLint("MissingPermission")
    suspend fun capture(): Result = withContext(Dispatchers.IO) {
        val totalSamples = (sampleRateHz * durationSeconds).toInt().coerceAtLeast(1)
        val minBufferBytes = AudioRecord.getMinBufferSize(
            sampleRateHz,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(MIN_BUFFER_BYTES)

        val useUnprocessed = audioManager != null && supportsUnprocessedAudioSource(audioManager)
        val audioSource = if (useUnprocessed) {
            MediaRecorder.AudioSource.UNPROCESSED
        } else {
            MediaRecorder.AudioSource.MIC
        }
        val micSourceLabel = if (useUnprocessed) "UNPROCESSED" else "MIC"

        val voiceSuspension = suspendVoiceCapture?.invoke()
        var record: AudioRecord? = null
        val buffer = ShortArray(totalSamples)
        var succeeded = false
        try {
            val rec = AudioRecord(
                audioSource,
                sampleRateHz,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBufferBytes,
            )
            record = rec
            check(rec.state == AudioRecord.STATE_INITIALIZED) {
                "AudioRecord init failed (state=${rec.state})"
            }
            val preferred = preferredInputDevice ?: findPreferredBuiltInMic(audioManager)
            preferred?.let { device ->
                rec.setPreferredDevice(device)
            }

            val startMs: Long
            val startBoottimeUs: Long
            val timestampAnchors = ArrayList<Long>(6)
            var routedType = -1
            var checkedRouted = false

            rec.startRecording()
            startMs = System.currentTimeMillis()
            startBoottimeUs = runCatching { SystemClock.elapsedRealtimeNanos() / 1_000L }
                .getOrElse { SystemClock.elapsedRealtime() * 1_000L }

            val tsCheckFractions = doubleArrayOf(0.25, 0.50, 0.75, 0.90)
            var nextTsIdx = 0
            var read = 0
            while (read < totalSamples) {
                val remaining = totalSamples - read
                val chunkReq = remaining.coerceAtMost(READ_CHUNK_SAMPLES)
                val n = rec.read(buffer, read, chunkReq, AudioRecord.READ_BLOCKING)
                if (n < 0) {
                    throw IllegalStateException("AudioRecord.read() failed with error code $n")
                }
                if (n == 0) {
                    delay(10)
                    continue
                }
                read += n

                if (!checkedRouted && read >= sampleRateHz / 20) {
                    checkedRouted = true
                    val routed = runCatching { rec.routedDevice }.getOrNull()
                    if (routed != null) {
                        routedType = routed.type
                        if (rejectBluetoothRoutedDevice && isBluetoothInputDeviceType(routedType)) {
                            throw CaptureRejectedException(
                                rejectReason = "bt_mic_rejected",
                                message = "AudioRecord routed to Bluetooth input (type=$routedType)",
                            )
                        }
                    }
                }

                if (nextTsIdx < tsCheckFractions.size) {
                    val threshold = (totalSamples * tsCheckFractions[nextTsIdx]).toInt()
                    if (read >= threshold) {
                        readFirstSampleBoottimeUs(rec, sampleRateHz)?.let { timestampAnchors.add(it) }
                        nextTsIdx++
                    }
                } else if (timestampAnchors.isEmpty()) {
                    readFirstSampleBoottimeUs(rec, sampleRateHz)?.let { timestampAnchors.add(it) }
                }
            }

            // Final routed-device check if capture was very short
            if (!checkedRouted) {
                val routed = runCatching { rec.routedDevice }.getOrNull()
                if (routed != null) {
                    routedType = routed.type
                    if (rejectBluetoothRoutedDevice && isBluetoothInputDeviceType(routedType)) {
                        throw CaptureRejectedException(
                            rejectReason = "bt_mic_rejected",
                            message = "AudioRecord routed to Bluetooth input (type=$routedType)",
                        )
                    }
                }
            }

            if (timestampAnchors.size < MIN_MONOTONIC_TIMESTAMP_READS) {
                readFirstSampleBoottimeUs(rec, sampleRateHz)?.let { timestampAnchors.add(it) }
            }

            val tsValidation = validateMonotonicTimestamps(timestampAnchors)
            if (requireMonotonicTimestamps && !tsValidation.valid) {
                throw CaptureRejectedException(
                    rejectReason = "invalid_timestamp",
                    message = "AudioTimestamp validation failed (count=${tsValidation.sampleCount}, driftUs=${tsValidation.driftUs})",
                )
            }

            val anchorBoottimeUs = tsValidation.medianAnchorBoottimeUs
                ?: timestampAnchors.firstOrNull()
                ?: startBoottimeUs

            succeeded = true
            Result(
                samples = buffer,
                captureStartWallMs = startMs,
                captureStartMonotonicMs = anchorBoottimeUs / 1_000L,
                usedAudioRecordTimestamp = timestampAnchors.isNotEmpty(),
                usedUnprocessedSource = useUnprocessed,
                captureStartBoottimeUs = anchorBoottimeUs,
                micSourceName = micSourceLabel,
                routedDeviceType = routedType,
                timestampDriftUs = tsValidation.driftUs,
                timestampSampleCount = timestampAnchors.size,
            )
        } finally {
            if (!succeeded) {
                zeroSamples(buffer)
            }
            record?.let { rec ->
                try { rec.stop() } catch (_: Exception) {}
                try { rec.release() } catch (_: Exception) {}
            }
            try { voiceSuspension?.close() } catch (_: Exception) {}
        }
    }

    private fun readFirstSampleBoottimeUs(record: AudioRecord, sampleRateHz: Int): Long? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return null
        val ts = AudioTimestamp()
        val result = record.getTimestamp(ts, TIMESTAMP_TIMEBASE)
        if (result != AudioRecord.SUCCESS) return null
        return firstSampleBoottimeUs(
            timestampFramePosition = ts.framePosition,
            timestampNanoTime = ts.nanoTime,
            sampleRateHz = sampleRateHz,
        )
    }

    companion object {
        const val DEFAULT_SAMPLE_RATE_HZ: Int = 48_000
        const val AUTO_SYNC_TARGET_SAMPLE_RATE_HZ: Int = 8_000
        const val DEFAULT_LIVE_AUTO_SYNC_DURATION_SECONDS: Double = 4.5
        const val EXTRA_TAIL_SECONDS: Double = 1.5
        const val TIMESTAMP_TIMEBASE: Int = AudioTimestamp.TIMEBASE_BOOTTIME
        const val MIN_MONOTONIC_TIMESTAMP_READS: Int = 3
        const val MAX_TIMESTAMP_DRIFT_US: Long = 2_000L

        private const val MIN_BUFFER_BYTES: Int = 8 * 1024
        private const val READ_CHUNK_SAMPLES: Int = 4_800 // 100 ms @ 48 kHz
        private const val DECIMATION_FACTOR: Int = 6 // 48 kHz -> 8 kHz
        private const val FIR_TAPS: Int = 63
        private const val FIR_CUTOFF_HZ: Double = 3_600.0

        private val antiAliasFirKernel: DoubleArray by lazy {
            val half = FIR_TAPS / 2
            val fc = FIR_CUTOFF_HZ / DEFAULT_SAMPLE_RATE_HZ.toDouble()
            val kernel = DoubleArray(FIR_TAPS)
            var sum = 0.0
            for (i in 0 until FIR_TAPS) {
                val n = i - half
                val sinc = if (n == 0) {
                    2.0 * fc
                } else {
                    sin(2.0 * PI * fc * n) / (PI * n)
                }
                val window = 0.54 - 0.46 * cos(2.0 * PI * i / (FIR_TAPS - 1)) // Hamming
                val v = sinc * window
                kernel[i] = v
                sum += v
            }
            if (abs(sum) > 1e-12) {
                for (i in kernel.indices) kernel[i] /= sum
            }
            kernel
        }

        fun supportsUnprocessedAudioSource(audioManager: AudioManager?): Boolean =
            audioManager?.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED)
                ?.equals("true", ignoreCase = true) == true

        /**
         * Returns true if [deviceType] is a Bluetooth capture route that must be rejected for
         * Auto-Sync due to variable HFP/SCO/BLE codec buffering.
         */
        fun isBluetoothInputDeviceType(deviceType: Int): Boolean {
            if (deviceType == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                deviceType == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
            ) {
                return true
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                deviceType == AudioDeviceInfo.TYPE_BLE_HEADSET
            ) {
                return true
            }
            return false
        }

        /**
         * Pre-permission allowlist for Live Auto-Sync input devices: built-in microphone or
         * wired non-Bluetooth USB mic only (rejects BT SCO, BLE headset, TV BT remotes, etc.).
         */
        fun isAllowedAutoSyncInputDeviceType(deviceType: Int): Boolean {
            if (isBluetoothInputDeviceType(deviceType)) return false
            return deviceType == AudioDeviceInfo.TYPE_BUILTIN_MIC ||
                deviceType == AudioDeviceInfo.TYPE_USB_DEVICE ||
                deviceType == AudioDeviceInfo.TYPE_USB_HEADSET ||
                deviceType == AudioDeviceInfo.TYPE_WIRED_HEADSET
        }

        /** Pure JVM-testable pre-permission allowlist check over raw [AudioDeviceInfo.getType] values. */
        fun hasAllowedAutoSyncInputDeviceTypes(inputDeviceTypes: Iterable<Int>): Boolean =
            inputDeviceTypes.any { isAllowedAutoSyncInputDeviceType(it) }

        /**
         * Pre-permission device check via `AudioManager.getDevices(GET_DEVICES_INPUTS)`.
         * Safe to call on Android TV boxes without requesting `RECORD_AUDIO`.
         */
        fun hasSupportedLiveAutoSyncMic(audioManager: AudioManager?): Boolean {
            val devices = runCatching {
                audioManager?.getDevices(AudioManager.GET_DEVICES_INPUTS)
            }.getOrNull() ?: return false
            return hasAllowedAutoSyncInputDeviceTypes(devices.map { it.type })
        }

        /** Finds the preferred built-in mic (or wired USB mic fallback) for `setPreferredDevice`. */
        fun findPreferredBuiltInMic(audioManager: AudioManager?): AudioDeviceInfo? {
            val devices = runCatching {
                audioManager?.getDevices(AudioManager.GET_DEVICES_INPUTS)
            }.getOrNull() ?: return null
            return devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
                ?: devices.firstOrNull { isAllowedAutoSyncInputDeviceType(it.type) }
        }

        /**
         * Validates `>= 3` `AudioTimestamp(TIMEBASE_BOOTTIME)` anchor estimates for sample 0,
         * requiring max spread `<= 2 ms` (`2_000 µs`).
         */
        fun validateMonotonicTimestamps(
            anchorsBoottimeUs: List<Long>,
            minReads: Int = MIN_MONOTONIC_TIMESTAMP_READS,
            maxDriftUs: Long = MAX_TIMESTAMP_DRIFT_US,
        ): TimestampValidation {
            if (anchorsBoottimeUs.isEmpty()) {
                return TimestampValidation(
                    valid = false,
                    medianAnchorBoottimeUs = null,
                    driftUs = Long.MAX_VALUE,
                    sampleCount = 0,
                )
            }
            val sorted = anchorsBoottimeUs.sorted()
            val spread = (sorted.last() - sorted.first()).coerceAtLeast(0L)
            val median = sorted[sorted.size / 2]
            val valid = sorted.size >= minReads && spread <= maxDriftUs
            return TimestampValidation(
                valid = valid,
                medianAnchorBoottimeUs = median,
                driftUs = spread,
                sampleCount = sorted.size,
            )
        }

        /**
         * Anti-alias low-pass FIR (`3.6 kHz` cutoff) + `6:1` decimation (`48 kHz -> 8 kHz`)
         * preserving exact sample-0 phase (symmetric odd-tap linear-phase FIR compensated by half-tap offset).
         */
        fun decimate48kTo8kAntiAlias(samples48k: ShortArray): ShortArray {
            val outLen = samples48k.size / DECIMATION_FACTOR
            if (outLen <= 0) return ShortArray(0)
            val kernel = antiAliasFirKernel
            val half = FIR_TAPS / 2
            val n = samples48k.size
            val out = ShortArray(outLen)
            for (o in 0 until outLen) {
                val center = o * DECIMATION_FACTOR
                var acc = 0.0
                for (k in 0 until FIR_TAPS) {
                    val idx = center + k - half
                    if (idx in 0 until n) {
                        acc += samples48k[idx].toDouble() * kernel[k]
                    }
                }
                out[o] = acc.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
            return out
        }

        /** Zeroes a PCM buffer in volatile RAM so room audio never lingers on the heap. */
        fun zeroSamples(samples: ShortArray) {
            samples.fill(0)
        }

        fun firstSampleBoottimeUs(
            timestampFramePosition: Long,
            timestampNanoTime: Long,
            sampleRateHz: Int,
        ): Long {
            val frameOffsetUs = timestampFramePosition * 1_000_000L / sampleRateHz.coerceAtLeast(1)
            return (timestampNanoTime / 1_000L) - frameOffsetUs
        }

        fun firstSampleMonotonicMs(
            timestampFramePosition: Long,
            timestampNanoTime: Long,
            sampleRateHz: Int,
        ): Long = firstSampleBoottimeUs(timestampFramePosition, timestampNanoTime, sampleRateHz) / 1_000L
    }
}
