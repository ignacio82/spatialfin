package dev.jdtech.jellyfin.usb.scsi

import java.io.Closeable
import java.io.IOException

/** Metadata reported by SCSI INQUIRY and Android UsbDevice descriptors. */
data class UsbDeviceDescriptorInfo(
    val vendorId: Int = 0,
    val productId: Int = 0,
    val vendor: String = "",
    val product: String = "",
    val revision: String = "",
    val lun: Byte = 0,
) {
    val displayName: String
        get() = listOf(vendor.trim(), product.trim())
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .ifBlank { "USB Storage" }
}

/** Thrown when the USB device is physically disconnected or becomes unreachable. */
class UsbDetachedException(
    message: String = "USB drive disconnected",
    cause: Throwable? = null,
) : IOException(message, cause)

/** Thrown when a SCSI / BOT protocol or media I/O error occurs. */
class UsbProtocolException(
    message: String,
    val senseKey: Int? = null,
    val asc: Int? = null,
    val ascq: Int? = null,
    cause: Throwable? = null,
) : IOException(message, cause)

/** Thrown when an attached USB mass-storage device exposes only UASP (0x62) without BOT (0x50). */
class UnsupportedUsbBridgeException(
    message: String = "Unsupported USB bridge: Bulk-Only Transport (0x50) required",
) : IOException(message)

/** Thrown when the encrypted USB volume has insufficient free 4 MiB slabs for an allocation. */
class UsbVolumeFullException(
    val requiredBytes: Long,
    val availableBytes: Long,
    message: String = "USB encrypted volume is full (required=$requiredBytes, available=$availableBytes)",
) : IOException(message)

/**
 * Low-level block-device abstraction for raw LBA I/O.
 *
 * Isolates cryptography and slab-store logic from Android [android.hardware.usb.UsbManager]
 * so JVM tests can run against an in-memory or file-backed fake block device.
 */
interface RawBlockDevice : Closeable {
    /** Logical sector size in bytes (restricted to 512 or 4096). */
    val logicalBlockSize: Int

    /** Total number of addressable logical blocks on the LUN. */
    val blockCount: Long

    /** Total raw capacity in bytes (`blockCount * logicalBlockSize`). */
    val capacityBytes: Long
        get() = blockCount * logicalBlockSize.toLong()

    /** Hardware descriptor / SCSI INQUIRY metadata. */
    val vendorInfo: UsbDeviceDescriptorInfo

    /** False if the controller returned ILLEGAL REQUEST (0x05 / ASC 0x20) to SYNCHRONIZE CACHE(10). */
    val syncSupported: Boolean

    /** Reads [count] logical blocks starting at [lba] into [dest] at [destOffset]. */
    suspend fun readBlocks(lba: Long, count: Int, dest: ByteArray, destOffset: Int = 0)

    /** Writes [count] logical blocks starting at [lba] from [src] at [srcOffset]. */
    suspend fun writeBlocks(lba: Long, count: Int, src: ByteArray, srcOffset: Int = 0)

    /** Flushes volatile drive caches via SCSI SYNCHRONIZE CACHE(10) when [syncSupported] is true. */
    suspend fun sync()

    override fun close()
}
