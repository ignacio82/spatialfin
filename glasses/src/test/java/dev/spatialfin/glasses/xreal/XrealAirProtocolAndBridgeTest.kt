package dev.spatialfin.glasses.xreal

import dev.spatialfin.glasses.GlassesTintLevel
import dev.spatialfin.glasses.GlassesTelemetryCounters
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [XrealAirProtocol] verified against live Gate 2a hex captures from
 * patched XREAL Air 2 Pro (`PID 0x0432`, `nyan` MCU `09.1.00.180_20240507`, DP `1140`).
 */
class XrealAirProtocolAndBridgeTest {

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.replace(" ", "").trim()
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun ByteArray.toHex(len: Int = size): String =
        take(len).joinToString("") { "%02X".format(it.toInt() and 0xFF) }

    @Test
    fun `PID allowlist accepts Air, Air 2, Air 2 Pro and rejects XREAL One and non-XREAL`() {
        assertTrue(XrealAirProtocol.isAllowedAirIds(0x3318, 0x0424))
        assertTrue(XrealAirProtocol.isAllowedAirIds(0x3318, 0x0428))
        assertTrue(XrealAirProtocol.isAllowedAirIds(0x3318, 0x0432))

        // Reject XREAL One / unknown XREAL PIDs and other vendors
        assertFalse(XrealAirProtocol.isAllowedAirIds(0x3318, 0x0435))
        assertFalse(XrealAirProtocol.isAllowedAirIds(0x3318, 0x0500))
        assertFalse(XrealAirProtocol.isAllowedAirIds(0x1234, 0x0432))
    }

    @Test
    fun `TX packet builders match exact Gate 2a golden hex captures`() {
        // Gate 2a capture line 6: MI04 TX msg=0x26 seq=0x9100 -> FDDD9DBB8D1100009100000000000026000000000000
        val txMcuFw = XrealAirProtocol.buildGetMcuFirmware(seq = 0x00009100)
        assertEquals(64, txMcuFw.size)
        assertEquals(
            "FDDD9DBB8D1100009100000000000026000000000000",
            txMcuFw.toHex(22),
        )

        // Gate 2a capture line 30: MI04 TX msg=0x04 seq=0x9108 brightness=4 -> FD6619460F120008910000000000000400000000000004
        val txBrightness = XrealAirProtocol.buildSetBrightness(seq = 0x00009108, level = 4)
        assertEquals(
            "FD6619460F120008910000000000000400000000000004",
            txBrightness.toHex(23),
        )

        // Gate 2a capture line 53: MI04 TX msg=0xB2 seq=0x9111 gear=3 (DARK) -> FDA563E7BA12001191000000000000B200000000000003
        val txEcDark = XrealAirProtocol.buildSetEcGear(seq = 0x00009111, tint = GlassesTintLevel.DARK)
        assertEquals(
            "FDA563E7BA12001191000000000000B200000000000003",
            txEcDark.toHex(23),
        )

        // Gate 3a capture line 48: MI04 TX msg=0x08 seq=0x9206 mode=1 -> FD6B0C7C9D150006920000000000000800000000000001000000
        val txMode60 = XrealAirProtocol.buildSetDisplayMode(seq = 0x00009206, modeCode = XrealAirProtocol.DISP_MODE_2D_60HZ)
        assertEquals(
            "FD6B0C7C9D150006920000000000000800000000000001000000",
            txMode60.toHex(26),
        )
    }

    @Test
    fun `RX parser decodes live Gate 2a MCU FW, DP FW, brightness, EC gears, and async events`() {
        // MCU FW response (09.1.00.180_20240507)
        val rxMcu = hexToBytes(
            "FD3846C6F6260000910000F110142C260000000000000030392E312E30302E3138305F3230323430353037",
        )
        val mcuFrame = XrealAirProtocol.parseMi04Frame(rxMcu)
        assertNotNull(mcuFrame)
        assertTrue(mcuFrame!!.crcValid)
        assertEquals(0x0026, mcuFrame.msgId)
        assertEquals(0, mcuFrame.status)
        assertEquals("09.1.00.180_20240507", mcuFrame.dataAsAscii())

        // DP FW response (1140)
        val rxDp = hexToBytes("FDE484BB26160001910000DF21142C160000000000000031313430")
        val dpFrame = XrealAirProtocol.parseMi04Frame(rxDp)!!
        assertTrue(dpFrame.crcValid)
        assertEquals("1140", dpFrame.dataAsAscii())

        // Brightness readback = 7
        val rxBrightness = hexToBytes("FD661879F01600049100002B42142C030000000000000007000000")
        val brightnessFrame = XrealAirProtocol.parseMi04Frame(rxBrightness)!!
        assertTrue(brightnessFrame.crcValid)
        assertEquals(7, brightnessFrame.dataAsU32Le())

        // EC Gear Count = 4
        val rxEcCount = hexToBytes("FDC74B7730130005910000714E142CB00000000000000004")
        val ecCountFrame = XrealAirProtocol.parseMi04Frame(rxEcCount)!!
        assertTrue(ecCountFrame.crcValid)
        assertEquals(4, ecCountFrame.dataAsU8())

        // Async DP link up event (0x6C18, payload=0x01)
        val rxAsync = hexToBytes("FD3E6A913612000000000093D8792E186C000000000001")
        val asyncFrame = XrealAirProtocol.parseMi04Frame(rxAsync)!!
        assertTrue(asyncFrame.crcValid)
        assertTrue(asyncFrame.isAsyncEvent)
        assertEquals(XrealAirProtocol.EVENT_DP_LINK_STATE, asyncFrame.msgId)
        assertArrayEquals(byteArrayOf(0x01), asyncFrame.payload)

        // Corrupt CRC detection
        val corrupt = rxDp.copyOf()
        corrupt[corrupt.lastIndex] = (corrupt.last().toInt() xor 0xFF).toByte()
        val corruptFrame = XrealAirProtocol.parseMi04Frame(corrupt)!!
        assertFalse(corruptFrame.crcValid)

        // Bad magic rejected
        assertNull(XrealAirProtocol.parseMi04Frame(ByteArray(64)))
    }

    @Test
    fun `passthrough opacity inversion maps onto all four Air 2 Pro tint levels`() {
        assertEquals(GlassesTintLevel.CLEAR, GlassesTintLevel.fromPassthroughOpacity(1.0f))
        assertEquals(GlassesTintLevel.CLEAR, GlassesTintLevel.fromPassthroughOpacity(0.90f))
        assertEquals(GlassesTintLevel.LOW, GlassesTintLevel.fromPassthroughOpacity(0.75f))
        assertEquals(GlassesTintLevel.MEDIUM, GlassesTintLevel.fromPassthroughOpacity(0.35f))
        assertEquals(GlassesTintLevel.DARK, GlassesTintLevel.fromPassthroughOpacity(0.10f))
        assertEquals(GlassesTintLevel.DARK, GlassesTintLevel.fromPassthroughOpacity(0.0f))
    }

    @Test
    fun `telemetry counters format aggregated GLASSES_HID summary`() {
        val counters = GlassesTelemetryCounters()
        counters.txOk.addAndGet(12)
        counters.txErr.addAndGet(1)
        counters.crcErr.addAndGet(0)
        assertEquals(
            "GLASSES_HID txOk=12 txErr=1 crcErr=0",
            counters.formatSummary(),
        )
    }
}
