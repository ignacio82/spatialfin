package dev.jdtech.jellyfin.usb.scsi

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure binary encoders and decoders for USB Mass Storage Bulk-Only Transport (BOT)
 * wrappers (CBW / CSW) and SCSI Transparent Command Set CDBs.
 */
object ScsiCommands {
    const val CBW_SIZE = 31
    const val CSW_SIZE = 13
    const val CBW_SIGNATURE = 0x43425355 // "USBC" little-endian
    const val CSW_SIGNATURE = 0x53425355 // "USBS" little-endian

    const val DIRECTION_OUT: Byte = 0x00
    const val DIRECTION_IN: Byte = 0x80.toByte()

    const val CSW_STATUS_PASSED = 0
    const val CSW_STATUS_FAILED = 1
    const val CSW_STATUS_PHASE_ERROR = 2

    // SCSI Sense Keys
    const val SENSE_NO_SENSE = 0x00
    const val SENSE_RECOVERED_ERROR = 0x01
    const val SENSE_NOT_READY = 0x02
    const val SENSE_MEDIUM_ERROR = 0x03
    const val SENSE_HARDWARE_ERROR = 0x04
    const val SENSE_ILLEGAL_REQUEST = 0x05
    const val SENSE_UNIT_ATTENTION = 0x06
    const val SENSE_DATA_PROTECT = 0x07

    const val ASC_INVALID_COMMAND_OP_CODE = 0x20

    // Maximum LBA addressable with 32-bit CDBs (READ(10)/WRITE(10))
    const val MAX_LBA_32: Long = 0xFFFF_FFFFL

    data class CommandStatusWrapper(
        val signature: Int,
        val tag: Int,
        val dataResidue: Int,
        val status: Int,
    ) {
        val isSignatureValid: Boolean get() = signature == CSW_SIGNATURE
    }

    data class InquiryResponse(
        val peripheralDeviceType: Int,
        val vendor: String,
        val product: String,
        val revision: String,
    )

    data class CapacityResponse(
        val lastLba: Long,
        val blockLength: Int,
    ) {
        val blockCount: Long get() = lastLba + 1L
    }

    data class SenseResponse(
        val responseCode: Int,
        val senseKey: Int,
        val asc: Int,
        val ascq: Int,
    ) {
        val isRetryable: Boolean
            get() = senseKey == SENSE_NOT_READY || senseKey == SENSE_UNIT_ATTENTION || senseKey == SENSE_RECOVERED_ERROR

        val isIllegalCommand: Boolean
            get() = senseKey == SENSE_ILLEGAL_REQUEST && asc == ASC_INVALID_COMMAND_OP_CODE
    }

    fun buildCbw(
        tag: Int,
        dataTransferLength: Int,
        direction: Byte,
        lun: Byte,
        cdb: ByteArray,
    ): ByteArray {
        require(cdb.size in 1..16) { "SCSI CDB length must be 1..16, got ${cdb.size}" }
        val buf = ByteBuffer.allocate(CBW_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(CBW_SIGNATURE)
        buf.putInt(tag)
        buf.putInt(dataTransferLength)
        buf.put(direction)
        buf.put((lun.toInt() and 0x0F).toByte())
        buf.put(cdb.size.toByte())
        buf.put(cdb)
        // Remaining bytes in the 16-byte CBWCB field remain zeroed.
        return buf.array()
    }

    fun parseCsw(bytes: ByteArray, length: Int = bytes.size): CommandStatusWrapper {
        if (length < CSW_SIZE) {
            throw UsbProtocolException("Truncated CSW: expected $CSW_SIZE bytes, got $length")
        }
        val buf = ByteBuffer.wrap(bytes, 0, CSW_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        return CommandStatusWrapper(
            signature = buf.int,
            tag = buf.int,
            dataResidue = buf.int,
            status = buf.get().toInt() and 0xFF,
        )
    }

    fun buildTestUnitReadyCdb(): ByteArray = byteArrayOf(0x00, 0x00, 0x00, 0x00, 0x00, 0x00)

    fun buildRequestSenseCdb(allocationLength: Int = 18): ByteArray =
        byteArrayOf(
            0x03,
            0x00,
            0x00,
            0x00,
            (allocationLength and 0xFF).toByte(),
            0x00,
        )

    fun parseRequestSense(bytes: ByteArray): SenseResponse {
        if (bytes.size < 14) {
            throw UsbProtocolException("Truncated REQUEST SENSE response: ${bytes.size} bytes")
        }
        val responseCode = bytes[0].toInt() and 0x7F
        val senseKey = bytes[2].toInt() and 0x0F
        val asc = bytes[12].toInt() and 0xFF
        val ascq = bytes[13].toInt() and 0xFF
        return SenseResponse(responseCode, senseKey, asc, ascq)
    }

    fun buildInquiryCdb(allocationLength: Int = 36): ByteArray =
        byteArrayOf(
            0x12,
            0x00,
            0x00,
            0x00,
            (allocationLength and 0xFF).toByte(),
            0x00,
        )

    fun parseInquiry(bytes: ByteArray): InquiryResponse {
        if (bytes.size < 36) {
            throw UsbProtocolException("Truncated INQUIRY response: ${bytes.size} bytes")
        }
        val pdt = bytes[0].toInt() and 0x1F
        val vendor = String(bytes, 8, 8, Charsets.US_ASCII).trim()
        val product = String(bytes, 16, 16, Charsets.US_ASCII).trim()
        val revision = String(bytes, 32, 4, Charsets.US_ASCII).trim()
        return InquiryResponse(pdt, vendor, product, revision)
    }

    fun buildReadCapacity10Cdb(): ByteArray = ByteArray(10).also { it[0] = 0x25 }

    fun parseReadCapacity10(bytes: ByteArray): CapacityResponse {
        if (bytes.size < 8) {
            throw UsbProtocolException("Truncated READ CAPACITY(10) response: ${bytes.size} bytes")
        }
        val buf = ByteBuffer.wrap(bytes, 0, 8).order(ByteOrder.BIG_ENDIAN)
        val lastLba = buf.int.toLong() and 0xFFFF_FFFFL
        val blockLen = buf.int
        return CapacityResponse(lastLba = lastLba, blockLength = blockLen)
    }

    fun buildReadCapacity16Cdb(allocationLength: Int = 32): ByteArray {
        val cdb = ByteArray(16)
        cdb[0] = 0x9E.toByte() // SERVICE ACTION IN(16)
        cdb[1] = 0x10 // READ CAPACITY(16)
        val buf = ByteBuffer.wrap(cdb).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(10, allocationLength)
        return cdb
    }

    fun parseReadCapacity16(bytes: ByteArray): CapacityResponse {
        if (bytes.size < 12) {
            throw UsbProtocolException("Truncated READ CAPACITY(16) response: ${bytes.size} bytes")
        }
        val buf = ByteBuffer.wrap(bytes, 0, 12).order(ByteOrder.BIG_ENDIAN)
        val lastLba = buf.long
        val blockLen = buf.int
        return CapacityResponse(lastLba = lastLba, blockLength = blockLen)
    }

    fun buildReadCdb(lba: Long, blockCount: Int): ByteArray {
        require(lba >= 0L) { "Negative LBA: $lba" }
        require(blockCount > 0) { "blockCount must be > 0, got $blockCount" }
        return if (lba + blockCount.toLong() <= MAX_LBA_32 && blockCount <= 0xFFFF) {
            val buf = ByteBuffer.allocate(10).order(ByteOrder.BIG_ENDIAN)
            buf.put(0x28.toByte()) // READ(10)
            buf.put(0x00)
            buf.putInt(lba.toInt())
            buf.put(0x00)
            buf.putShort(blockCount.toShort())
            buf.put(0x00)
            buf.array()
        } else {
            val buf = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
            buf.put(0x88.toByte()) // READ(16)
            buf.put(0x00)
            buf.putLong(lba)
            buf.putInt(blockCount)
            buf.put(0x00)
            buf.put(0x00)
            buf.array()
        }
    }

    fun buildWriteCdb(lba: Long, blockCount: Int): ByteArray {
        require(lba >= 0L) { "Negative LBA: $lba" }
        require(blockCount > 0) { "blockCount must be > 0, got $blockCount" }
        return if (lba + blockCount.toLong() <= MAX_LBA_32 && blockCount <= 0xFFFF) {
            val buf = ByteBuffer.allocate(10).order(ByteOrder.BIG_ENDIAN)
            buf.put(0x2A.toByte()) // WRITE(10)
            buf.put(0x00)
            buf.putInt(lba.toInt())
            buf.put(0x00)
            buf.putShort(blockCount.toShort())
            buf.put(0x00)
            buf.array()
        } else {
            val buf = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
            buf.put(0x8A.toByte()) // WRITE(16)
            buf.put(0x00)
            buf.putLong(lba)
            buf.putInt(blockCount)
            buf.put(0x00)
            buf.put(0x00)
            buf.array()
        }
    }

    fun buildSynchronizeCache10Cdb(): ByteArray = ByteArray(10).also { it[0] = 0x35 }
}
