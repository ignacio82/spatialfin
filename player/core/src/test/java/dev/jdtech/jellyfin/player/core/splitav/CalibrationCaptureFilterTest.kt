package dev.jdtech.jellyfin.player.core.splitav

import android.media.AudioDeviceInfo
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CalibrationCaptureFilterTest {

    @Test
    fun `input device allowlist accepts built-in and USB mics and rejects Bluetooth inputs`() {
        assertTrue(CalibrationCapture.isBluetoothInputDeviceType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertTrue(CalibrationCapture.isBluetoothInputDeviceType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
        assertFalse(CalibrationCapture.isAllowedAutoSyncInputDeviceType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertFalse(CalibrationCapture.isAllowedAutoSyncInputDeviceType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))

        assertTrue(CalibrationCapture.isAllowedAutoSyncInputDeviceType(AudioDeviceInfo.TYPE_BUILTIN_MIC))
        assertTrue(CalibrationCapture.isAllowedAutoSyncInputDeviceType(AudioDeviceInfo.TYPE_USB_DEVICE))
        assertTrue(CalibrationCapture.isAllowedAutoSyncInputDeviceType(AudioDeviceInfo.TYPE_USB_HEADSET))

        // TV box with only a Bluetooth remote mic must fail pre-permission check
        assertFalse(
            CalibrationCapture.hasAllowedAutoSyncInputDeviceTypes(
                listOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_REMOTE_SUBMIX),
            ),
        )
        // Phone/tablet/headset with built-in mic + BT headset passes because built-in mic exists
        assertTrue(
            CalibrationCapture.hasAllowedAutoSyncInputDeviceTypes(
                listOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BUILTIN_MIC),
            ),
        )
    }

    @Test
    fun `monotonic AudioTimestamp validation enforces minimum 3 reads and 2ms drift ceiling`() {
        // Fewer than 3 reads fails
        val tooFew = CalibrationCapture.validateMonotonicTimestamps(listOf(1_000_000L, 1_000_200L))
        assertFalse(tooFew.valid)
        assertEquals(2, tooFew.sampleCount)

        // Spread > 2 ms fails
        val drifty = CalibrationCapture.validateMonotonicTimestamps(
            listOf(1_000_000L, 1_000_500L, 1_002_500L),
        )
        assertFalse(drifty.valid)
        assertEquals(2_500L, drifty.driftUs)

        // 4 reads within 900 µs passes and returns median anchor
        val good = CalibrationCapture.validateMonotonicTimestamps(
            listOf(1_000_400L, 1_000_100L, 1_000_900L, 1_000_300L),
        )
        assertTrue(good.valid)
        assertEquals(800L, good.driftUs)
        assertEquals(1_000_400L, good.medianAnchorBoottimeUs)
    }

    @Test
    fun `anti-alias 48k to 8k FIR decimation preserves passband attenuates alias and zeroSamples clears RAM`() {
        val n48 = 48_000 // 1.0 s
        val passband48 = ShortArray(n48) { i ->
            (sin(2.0 * PI * 1_000.0 * i / 48_000.0) * 16_000.0).roundToInt().toShort()
        }
        val alias48 = ShortArray(n48) { i ->
            (sin(2.0 * PI * 6_000.0 * i / 48_000.0) * 16_000.0).roundToInt().toShort()
        }

        val passband8 = CalibrationCapture.decimate48kTo8kAntiAlias(passband48)
        val alias8 = CalibrationCapture.decimate48kTo8kAntiAlias(alias48)
        assertEquals(8_000, passband8.size)
        assertEquals(8_000, alias8.size)

        fun rms(arr: ShortArray): Double {
            var sum = 0.0
            for (i in 100 until arr.size - 100) {
                val v = arr[i].toDouble() / 32768.0
                sum += v * v
            }
            return sqrt(sum / (arr.size - 200))
        }

        val passRms = rms(passband8)
        val aliasRms = rms(alias8)
        assertTrue("Expected passband RMS > 0.30, got $passRms", passRms > 0.30)
        assertTrue("Expected 6 kHz alias suppressed > 35 dB below passband (ratio=${aliasRms / passRms})", aliasRms < passRms * 0.02)

        CalibrationCapture.zeroSamples(passband8)
        assertTrue(passband8.all { it == 0.toShort() })
    }
}
