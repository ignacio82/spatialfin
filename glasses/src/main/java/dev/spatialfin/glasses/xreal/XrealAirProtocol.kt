package dev.spatialfin.glasses.xreal

import android.hardware.usb.UsbDevice
import dev.spatialfin.glasses.GlassesTintLevel
import java.util.zip.CRC32

/**
 * Wire protocol codec for XREAL Air / Air 2 / Air 2 Pro `MI_04` MCU control HID reports
 * (Interface 4, `EP 0x86` IN / `EP 0x07` OUT, 64-byte interrupt reports).
 *
 * All packet framing, CRC32 range, and opcodes are frozen from Gate 2a live captures on
 * `nyan` MCU `09.1.00.180_20240507` / DP `1140` (`PID 0x0432`).
 */
object XrealAirProtocol {

    const val XREAL_VENDOR_ID: Int = 0x3318
    const val PID_AIR: Int = 0x0424
    const val PID_AIR_2: Int = 0x0428
    const val PID_AIR_2_PRO: Int = 0x0432

    /** Strict Air-family allowlist: explicitly excludes XREAL One and unknown VID 0x3318 PIDs. */
    val ALLOWED_AIR_PRODUCT_IDS: Set<Int> = setOf(
        PID_AIR,
        PID_AIR_2,
        PID_AIR_2_PRO,
    )

    const val REPORT_SIZE: Int = 64
    const val MAGIC_MI04: Byte = 0xFD.toByte()
    const val HEADER_LEN_OVERHEAD: Int = 17 // bytes [5..21] inclusive before payload at [22]
    const val PAYLOAD_OFFSET: Int = 22

    // Verified MI_04 opcodes (Gate 2a on MCU 09.1.00.180_20240507)
    const val MSG_GET_BRIGHTNESS: Int = 0x0003
    const val MSG_SET_BRIGHTNESS: Int = 0x0004
    const val MSG_GET_DISP_MODE: Int = 0x0007
    const val MSG_SET_DISP_MODE: Int = 0x0008
    const val MSG_GET_DP_FW: Int = 0x0016
    const val MSG_GET_DSP_FW: Int = 0x0021
    const val MSG_GET_MCU_FW: Int = 0x0026
    const val MSG_GET_EC_GEAR_COUNT: Int = 0x00B0
    const val MSG_GET_EC_GEAR: Int = 0x00B1
    const val MSG_SET_EC_GEAR: Int = 0x00B2
    const val MSG_GET_EC_AUTO_FLAG: Int = 0x00B3

    // Verified async push event msgIds (seq == 0)
    const val EVENT_HEARTBEAT: Int = 0x6C02
    const val EVENT_DISPLAY_TOGGLED: Int = 0x6C04
    const val EVENT_BUTTON_PRESSED: Int = 0x6C05
    const val EVENT_DP_LINK_STATE: Int = 0x6C18

    // Brightness range verified in air2-mcu.bin:0x13D1E (9 discrete steps: 0..8, 0 = lowest visible)
    const val MIN_BRIGHTNESS_STEP: Int = 0
    const val MAX_BRIGHTNESS_STEP: Int = 8

    // Verified display modes for msgid 0x08 (never send gap values 2, 6, 7, 8 or unpatched 9)
    const val DISP_MODE_2D_60HZ: Int = 1
    const val DISP_MODE_3D_60HZ: Int = 3
    const val DISP_MODE_3D_72HZ: Int = 4
    const val DISP_MODE_2D_72HZ: Int = 5
    const val DISP_MODE_2D_90HZ: Int = 10
    const val DISP_MODE_2D_120HZ: Int = 11

    fun isAllowedAirDevice(device: UsbDevice): Boolean =
        isAllowedAirIds(device.vendorId, device.productId)

    fun isAllowedAirIds(vendorId: Int, productId: Int): Boolean =
        vendorId == XREAL_VENDOR_ID && productId in ALLOWED_AIR_PRODUCT_IDS

    fun modelNameForPid(productId: Int): String = when (productId) {
        PID_AIR -> "XREAL Air"
        PID_AIR_2 -> "XREAL Air 2"
        PID_AIR_2_PRO -> "XREAL Air 2 Pro"
        else -> "XREAL Glasses"
    }

    /**
     * Builds a 64-byte zero-padded `MI_04` TX packet:
     * `[0]=0xFD`, `[1..4]=CRC32-LE([5..5+len))`, `[5..6]=len(17+payload.size)`,
     * `[7..10]=seq`, `[11..14]=ts(0)`, `[15..16]=msgId`, `[17..21]=0`, `[22..]=payload`.
     */
    fun buildMi04Command(
        msgId: Int,
        seq: Int,
        payload: ByteArray = ByteArray(0),
        timestamp: Int = 0,
    ): ByteArray {
        require(payload.size <= REPORT_SIZE - PAYLOAD_OFFSET) {
            "MI_04 payload too large: ${payload.size}"
        }
        val packet = ByteArray(REPORT_SIZE)
        val len = HEADER_LEN_OVERHEAD + payload.size
        packet[0] = MAGIC_MI04
        putU16Le(packet, 5, len)
        putU32Le(packet, 7, seq)
        putU32Le(packet, 11, timestamp)
        putU16Le(packet, 15, msgId)
        if (payload.isNotEmpty()) {
            System.arraycopy(payload, 0, packet, PAYLOAD_OFFSET, payload.size)
        }
        val crc = computeCrc32(packet, 5, len)
        putU32Le(packet, 1, crc)
        return packet
    }

    fun buildGetMcuFirmware(seq: Int): ByteArray = buildMi04Command(MSG_GET_MCU_FW, seq)
    fun buildGetDpFirmware(seq: Int): ByteArray = buildMi04Command(MSG_GET_DP_FW, seq)
    fun buildGetDspFirmware(seq: Int): ByteArray = buildMi04Command(MSG_GET_DSP_FW, seq)
    fun buildGetBrightness(seq: Int): ByteArray = buildMi04Command(MSG_GET_BRIGHTNESS, seq)
    fun buildSetBrightness(seq: Int, level: Int): ByteArray =
        buildMi04Command(
            msgId = MSG_SET_BRIGHTNESS,
            seq = seq,
            payload = byteArrayOf(level.coerceIn(MIN_BRIGHTNESS_STEP, MAX_BRIGHTNESS_STEP).toByte()),
        )

    fun buildGetEcGearCount(seq: Int): ByteArray = buildMi04Command(MSG_GET_EC_GEAR_COUNT, seq)
    fun buildGetEcGear(seq: Int): ByteArray = buildMi04Command(MSG_GET_EC_GEAR, seq)
    fun buildSetEcGear(seq: Int, tint: GlassesTintLevel): ByteArray =
        buildMi04Command(
            msgId = MSG_SET_EC_GEAR,
            seq = seq,
            payload = byteArrayOf(tint.gearIndex.toByte()),
        )

    fun buildGetDisplayMode(seq: Int): ByteArray = buildMi04Command(MSG_GET_DISP_MODE, seq)
    fun buildSetDisplayMode(seq: Int, modeCode: Int): ByteArray {
        val payload = ByteArray(4)
        putU32Le(payload, 0, modeCode)
        return buildMi04Command(MSG_SET_DISP_MODE, seq, payload)
    }

    data class Mi04Frame(
        val msgId: Int,
        val seq: Int,
        val timestamp: Int,
        val payload: ByteArray,
        val crcValid: Boolean,
    ) {
        val isAsyncEvent: Boolean
            get() = (msgId and 0xFF00) == 0x6C00

        /** Response status byte at payload[0] (`0x00` = success) for synchronous replies. */
        val status: Int
            get() = if (payload.isNotEmpty()) payload[0].toInt() and 0xFF else -1

        /** Response body bytes after the leading status byte. */
        val data: ByteArray
            get() = if (payload.size > 1) payload.copyOfRange(1, payload.size) else ByteArray(0)

        fun dataAsAscii(): String =
            data.takeWhile { it != 0.toByte() }.toByteArray().toString(Charsets.US_ASCII).trim()

        fun dataAsU32Le(): Int? =
            if (data.size >= 4) getU32Le(data, 0) else if (data.size == 1) data[0].toInt() and 0xFF else null

        fun dataAsU8(): Int? =
            if (data.isNotEmpty()) data[0].toInt() and 0xFF else null
    }

    /**
     * Parses a 64-byte `MI_04` RX report, validating the `0xFD` magic, length bounds, and IEEE CRC32.
     * Returns `null` if the buffer is not a valid `0xFD` frame.
     */
    fun parseMi04Frame(buffer: ByteArray, length: Int = buffer.size): Mi04Frame? {
        if (length < PAYLOAD_OFFSET || buffer.size < PAYLOAD_OFFSET) return null
        if (buffer[0] != MAGIC_MI04) return null
        val frameLen = getU16Le(buffer, 5)
        if (frameLen < HEADER_LEN_OVERHEAD || 5 + frameLen > buffer.size) return null
        val expectedCrc = getU32Le(buffer, 1)
        val actualCrc = computeCrc32(buffer, 5, frameLen)
        val seq = getU32Le(buffer, 7)
        val ts = getU32Le(buffer, 11)
        val msgId = getU16Le(buffer, 15)
        val payloadLen = frameLen - HEADER_LEN_OVERHEAD
        val payload = if (payloadLen > 0) {
            buffer.copyOfRange(PAYLOAD_OFFSET, PAYLOAD_OFFSET + payloadLen)
        } else {
            ByteArray(0)
        }
        return Mi04Frame(
            msgId = msgId,
            seq = seq,
            timestamp = ts,
            payload = payload,
            crcValid = expectedCrc == actualCrc,
        )
    }

    internal fun computeCrc32(data: ByteArray, offset: Int, length: Int): Int {
        val crc = CRC32()
        crc.update(data, offset, length)
        return crc.value.toInt()
    }

    internal fun putU16Le(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    internal fun putU32Le(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        buf[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    internal fun getU16Le(buf: ByteArray, offset: Int): Int =
        (buf[offset].toInt() and 0xFF) or
            ((buf[offset + 1].toInt() and 0xFF) shl 8)

    internal fun getU32Le(buf: ByteArray, offset: Int): Int =
        (buf[offset].toInt() and 0xFF) or
            ((buf[offset + 1].toInt() and 0xFF) shl 8) or
            ((buf[offset + 2].toInt() and 0xFF) shl 16) or
            ((buf[offset + 3].toInt() and 0xFF) shl 24)
}
