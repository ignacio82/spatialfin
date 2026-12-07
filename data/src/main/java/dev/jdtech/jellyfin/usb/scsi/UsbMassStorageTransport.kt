package dev.jdtech.jellyfin.usb.scsi

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Android [UsbManager] Bulk-Only Transport (BOT, protocol 0x50) implementation of [RawBlockDevice].
 *
 * Key hardware invariants:
 * - Exclusively claims the `(class=8, subclass=6, protocol=0x50)` interface (`force = true`).
 * - Rejects UASP-only (0x62) bridges with [UnsupportedUsbBridgeException].
 * - Caps individual SCSI transfers at 64-120 KiB (with automatic backoff to 64 KiB on STALL)
 *   and loops `UsbDeviceConnection.bulkTransfer` in <= 16 KiB chunks to honor Linux `usbdevfs`.
 * - Probes `GET MAX LUN` (`0xA1 / 0xFE`) with fallback to LUN 0 and probes `SYNCHRONIZE CACHE(10)`
 *   with graceful downgrade on `ILLEGAL REQUEST (0x05 / ASC 0x20)`.
 */
class UsbMassStorageTransport internal constructor(
    private val connection: UsbDeviceConnection,
    private val usbInterface: UsbInterface,
    private val bulkIn: UsbEndpoint,
    private val bulkOut: UsbEndpoint,
    private val lun: Byte,
    override val logicalBlockSize: Int,
    override val blockCount: Long,
    override val vendorInfo: UsbDeviceDescriptorInfo,
    initialSyncSupported: Boolean,
    private val onFatalDetach: () -> Unit,
    initialMaxScsiTransferBytes: Int = DEFAULT_MAX_SCSI_TRANSFER_BYTES,
) : RawBlockDevice {

    private val closed = AtomicBoolean(false)
    private val tagCounter = AtomicInteger(1)
    private val ioMutex = Mutex()
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "spatialfin-usb-scsi").apply { isDaemon = true }
    }
    private val scsiDispatcher = ioExecutor.asCoroutineDispatcher()

    @Volatile
    private var maxScsiTransferBytes: Int =
        initialMaxScsiTransferBytes.coerceIn(MIN_SCSI_TRANSFER_BYTES, MAX_BOT_SCSI_TRANSFER_BYTES)

    @Volatile
    override var syncSupported: Boolean = initialSyncSupported
        private set

    override suspend fun readBlocks(lba: Long, count: Int, dest: ByteArray, destOffset: Int) {
        validateRange(lba, count, dest.size, destOffset)
        withContext(scsiDispatcher) {
            ioMutex.withLock {
                ensureOpen()
                var remainingBlocks = count
                var currentLba = lba
                var currentOffset = destOffset
                while (remainingBlocks > 0) {
                    val maxBlocksPerCmd = (maxScsiTransferBytes / logicalBlockSize).coerceAtLeast(1)
                    val batchBlocks = minOf(remainingBlocks, maxBlocksPerCmd)
                    val batchBytes = batchBlocks * logicalBlockSize
                    val cdb = ScsiCommands.buildReadCdb(currentLba, batchBlocks)
                    try {
                        executeScsiWithRetry(
                            cdb = cdb,
                            direction = ScsiCommands.DIRECTION_IN,
                            buffer = dest,
                            offset = currentOffset,
                            length = batchBytes,
                            timeoutMs = IO_TIMEOUT_MS,
                        )
                    } catch (e: UsbProtocolException) {
                        if (maxScsiTransferBytes > MIN_SCSI_TRANSFER_BYTES) {
                            Timber.w(
                                e,
                                "USB READ failed at %d KiB; backing off SCSI transfer cap to %d KiB",
                                maxScsiTransferBytes / 1024,
                                MIN_SCSI_TRANSFER_BYTES / 1024,
                            )
                            maxScsiTransferBytes = MIN_SCSI_TRANSFER_BYTES
                            continue
                        }
                        throw e
                    }
                    remainingBlocks -= batchBlocks
                    currentLba += batchBlocks
                    currentOffset += batchBytes
                }
            }
        }
    }

    override suspend fun writeBlocks(lba: Long, count: Int, src: ByteArray, srcOffset: Int) {
        validateRange(lba, count, src.size, srcOffset)
        withContext(scsiDispatcher) {
            ioMutex.withLock {
                ensureOpen()
                var remainingBlocks = count
                var currentLba = lba
                var currentOffset = srcOffset
                while (remainingBlocks > 0) {
                    val maxBlocksPerCmd = (maxScsiTransferBytes / logicalBlockSize).coerceAtLeast(1)
                    val batchBlocks = minOf(remainingBlocks, maxBlocksPerCmd)
                    val batchBytes = batchBlocks * logicalBlockSize
                    val cdb = ScsiCommands.buildWriteCdb(currentLba, batchBlocks)
                    try {
                        executeScsiWithRetry(
                            cdb = cdb,
                            direction = ScsiCommands.DIRECTION_OUT,
                            buffer = src,
                            offset = currentOffset,
                            length = batchBytes,
                            timeoutMs = IO_TIMEOUT_MS,
                        )
                    } catch (e: UsbProtocolException) {
                        if (maxScsiTransferBytes > MIN_SCSI_TRANSFER_BYTES) {
                            Timber.w(
                                e,
                                "USB WRITE failed at %d KiB; backing off SCSI transfer cap to %d KiB",
                                maxScsiTransferBytes / 1024,
                                MIN_SCSI_TRANSFER_BYTES / 1024,
                            )
                            maxScsiTransferBytes = MIN_SCSI_TRANSFER_BYTES
                            continue
                        }
                        throw e
                    }
                    remainingBlocks -= batchBlocks
                    currentLba += batchBlocks
                    currentOffset += batchBytes
                }
            }
        }
    }

    override suspend fun sync() {
        if (!syncSupported) return
        withContext(scsiDispatcher) {
            ioMutex.withLock {
                ensureOpen()
                if (!syncSupported) return@withLock
                val cdb = ScsiCommands.buildSynchronizeCache10Cdb()
                try {
                    executeScsiWithRetry(
                        cdb = cdb,
                        direction = ScsiCommands.DIRECTION_OUT,
                        buffer = EMPTY_BYTES,
                        offset = 0,
                        length = 0,
                        timeoutMs = SYNC_TIMEOUT_MS,
                    )
                } catch (e: UsbProtocolException) {
                    if (e.senseKey == ScsiCommands.SENSE_ILLEGAL_REQUEST &&
                        e.asc == ScsiCommands.ASC_INVALID_COMMAND_OP_CODE
                    ) {
                        Timber.i("USB drive does not support SYNCHRONIZE CACHE(10); downgrading sync() to no-op")
                        syncSupported = false
                    } else {
                        throw e
                    }
                }
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { connection.releaseInterface(usbInterface) }
        runCatching { connection.close() }
        ioExecutor.shutdown()
    }

    private fun ensureOpen() {
        if (closed.get()) throw UsbDetachedException("USB transport is closed")
    }

    private fun validateRange(lba: Long, count: Int, arraySize: Int, offset: Int) {
        require(lba >= 0L && count >= 0) { "Invalid LBA=$lba count=$count" }
        require(lba + count.toLong() <= blockCount) {
            "LBA range [$lba, ${lba + count}) exceeds blockCount=$blockCount"
        }
        val needed = count.toLong() * logicalBlockSize.toLong()
        require(offset >= 0 && offset.toLong() + needed <= arraySize.toLong()) {
            "Buffer too small: offset=$offset needed=$needed arraySize=$arraySize"
        }
    }

    private suspend fun executeScsiWithRetry(
        cdb: ByteArray,
        direction: Byte,
        buffer: ByteArray,
        offset: Int,
        length: Int,
        timeoutMs: Int,
    ) {
        var attempt = 0
        while (true) {
            attempt++
            val csw = executeSingleTransaction(
                connection = connection,
                usbInterface = usbInterface,
                bulkIn = bulkIn,
                bulkOut = bulkOut,
                lun = lun,
                tag = tagCounter.getAndIncrement(),
                cdb = cdb,
                direction = direction,
                buffer = buffer,
                offset = offset,
                length = length,
                timeoutMs = timeoutMs,
                onFatalDetach = ::triggerDetach,
            )
            when (csw.status) {
                ScsiCommands.CSW_STATUS_PASSED -> {
                    if (csw.dataResidue != 0 && length > 0) {
                        throw UsbProtocolException(
                            "Unexpected non-zero CSW residue (${csw.dataResidue}) for $length-byte SCSI transfer",
                        )
                    }
                    return
                }
                ScsiCommands.CSW_STATUS_FAILED -> {
                    val sense = requestSenseInternal(
                        connection = connection,
                        usbInterface = usbInterface,
                        bulkIn = bulkIn,
                        bulkOut = bulkOut,
                        lun = lun,
                        tag = tagCounter.getAndIncrement(),
                        onFatalDetach = ::triggerDetach,
                    )
                    if (sense.isRetryable && attempt < MAX_SCSI_RETRIES) {
                        delay(RETRY_BACKOFF_MS * attempt)
                        continue
                    }
                    throw UsbProtocolException(
                        message = "SCSI CHECK CONDITION (sense=0x${sense.senseKey.toString(16)}, asc=0x${sense.asc.toString(16)}, ascq=0x${sense.ascq.toString(16)})",
                        senseKey = sense.senseKey,
                        asc = sense.asc,
                        ascq = sense.ascq,
                    )
                }
                else -> {
                    performBotResetRecovery(connection, usbInterface, bulkIn, bulkOut)
                    if (attempt < MAX_SCSI_RETRIES) {
                        delay(RETRY_BACKOFF_MS * attempt)
                        continue
                    }
                    throw UsbProtocolException("Unrecoverable USB BOT phase error (status=${csw.status})")
                }
            }
        }
    }

    private fun triggerDetach() {
        if (closed.compareAndSet(false, true)) {
            runCatching { connection.releaseInterface(usbInterface) }
            runCatching { connection.close() }
            runCatching { onFatalDetach() }
        }
    }

    data class BotInterfaceMatch(
        val usbInterface: UsbInterface,
        val bulkIn: UsbEndpoint,
        val bulkOut: UsbEndpoint,
    )

    companion object {
        const val USB_CLASS_MASS_STORAGE = UsbConstants.USB_CLASS_MASS_STORAGE // 8
        const val USB_SUBCLASS_SCSI = 0x06
        const val USB_PROTOCOL_BOT = 0x50
        const val USB_PROTOCOL_UASP = 0x62

        /** Linux usbdevfs MAX_USBFS_BUFFER_SIZE per bulkTransfer call. */
        const val MAX_USBFS_BULK_CHUNK_BYTES = 16 * 1024

        /** Default BOT SCSI transfer size (64 KiB = one full encrypted block). */
        const val MIN_SCSI_TRANSFER_BYTES = 64 * 1024
        const val DEFAULT_MAX_SCSI_TRANSFER_BYTES = 64 * 1024

        /** Linux usb-storage BOT max_sectors cap (240 * 512 B = 120 KiB). */
        const val MAX_BOT_SCSI_TRANSFER_BYTES = 120 * 1024

        const val MIN_DRIVE_CAPACITY_BYTES: Long = 1L * 1024L * 1024L * 1024L // 1 GiB
        val ALLOWED_LOGICAL_BLOCK_SIZES = setOf(512, 4096)

        const val IO_TIMEOUT_MS = 5_000
        const val SYNC_TIMEOUT_MS = 15_000
        const val CONTROL_TIMEOUT_MS = 2_000

        private const val MAX_SCSI_RETRIES = 3
        private const val TUR_MAX_ATTEMPTS = 5
        private const val TUR_RETRY_DELAY_MS = 400L
        private const val RETRY_BACKOFF_MS = 100L

        private const val REQUEST_GET_MAX_LUN = 0xFE
        private const val REQUEST_BOT_MASS_STORAGE_RESET = 0xFF
        private const val REQUEST_CLEAR_FEATURE = 0x01
        private const val FEATURE_ENDPOINT_HALT = 0x00

        private val EMPTY_BYTES = ByteArray(0)

        /**
         * Inspects [device] for a USB Mass Storage SCSI BOT (`class=8, subclass=6, protocol=0x50`)
         * interface. Throws [UnsupportedUsbBridgeException] if only UASP (`0x62`) is exposed.
         */
        fun findBotInterface(device: UsbDevice): BotInterfaceMatch? {
            var sawUasp = false
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                if (iface.interfaceClass != USB_CLASS_MASS_STORAGE || iface.interfaceSubclass != USB_SUBCLASS_SCSI) {
                    continue
                }
                if (iface.interfaceProtocol == USB_PROTOCOL_UASP) {
                    sawUasp = true
                    continue
                }
                if (iface.interfaceProtocol != USB_PROTOCOL_BOT) continue
                var inEp: UsbEndpoint? = null
                var outEp: UsbEndpoint? = null
                for (e in 0 until iface.endpointCount) {
                    val ep = iface.getEndpoint(e)
                    if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        if (ep.direction == UsbConstants.USB_DIR_IN) inEp = ep
                        else if (ep.direction == UsbConstants.USB_DIR_OUT) outEp = ep
                    }
                }
                if (inEp != null && outEp != null) {
                    return BotInterfaceMatch(iface, inEp, outEp)
                }
            }
            if (sawUasp) throw UnsupportedUsbBridgeException()
            return null
        }

        /**
         * Opens, exclusively claims, initializes (GET MAX LUN, INQUIRY, TEST UNIT READY,
         * READ CAPACITY(10/16), SYNCHRONIZE CACHE probe), and validates a USB BOT drive.
         */
        suspend fun open(
            usbManager: UsbManager,
            device: UsbDevice,
            onFatalDetach: () -> Unit = {},
            maxScsiTransferBytes: Int = DEFAULT_MAX_SCSI_TRANSFER_BYTES,
        ): UsbMassStorageTransport {
            val match = findBotInterface(device)
                ?: throw UsbProtocolException("Device ${device.deviceName} has no USB Mass Storage BOT interface")
            val conn = usbManager.openDevice(device)
                ?: throw UsbDetachedException("Failed to open USB device ${device.deviceName} (missing permission or detached)")
            return openWithConnection(
                connection = conn,
                vendorId = device.vendorId,
                productId = device.productId,
                match = match,
                onFatalDetach = onFatalDetach,
                maxScsiTransferBytes = maxScsiTransferBytes,
            )
        }

        internal suspend fun openWithConnection(
            connection: UsbDeviceConnection,
            vendorId: Int,
            productId: Int,
            match: BotInterfaceMatch,
            onFatalDetach: () -> Unit = {},
            maxScsiTransferBytes: Int = DEFAULT_MAX_SCSI_TRANSFER_BYTES,
        ): UsbMassStorageTransport {
            if (!connection.claimInterface(match.usbInterface, true)) {
                runCatching { connection.close() }
                throw UsbProtocolException("Failed to exclusively claim USB Mass Storage interface")
            }

            try {
                val maxLun = probeMaxLun(connection, match.usbInterface.id)
                val tag = AtomicInteger(1)

                var lastError: Throwable? = null
                for (lunIdx in 0..maxLun) {
                    val lun = lunIdx.toByte()
                    try {
                        val inquiryBuf = ByteArray(36)
                        executeCheckedOnce(
                            connection, match.usbInterface, match.bulkIn, match.bulkOut, lun, tag,
                            ScsiCommands.buildInquiryCdb(36), ScsiCommands.DIRECTION_IN,
                            inquiryBuf, 0, 36, IO_TIMEOUT_MS, onFatalDetach,
                        )
                        val inquiry = ScsiCommands.parseInquiry(inquiryBuf)
                        if (inquiry.peripheralDeviceType != 0x00) {
                            // Skip non-direct-access LUNs (e.g. virtual CD-ROM / enclosure LUNs).
                            continue
                        }

                        waitForUnitReady(connection, match.usbInterface, match.bulkIn, match.bulkOut, lun, tag, onFatalDetach)

                        val cap10Buf = ByteArray(8)
                        executeCheckedOnce(
                            connection, match.usbInterface, match.bulkIn, match.bulkOut, lun, tag,
                            ScsiCommands.buildReadCapacity10Cdb(), ScsiCommands.DIRECTION_IN,
                            cap10Buf, 0, 8, IO_TIMEOUT_MS, onFatalDetach,
                        )
                        var cap = ScsiCommands.parseReadCapacity10(cap10Buf)
                        if (cap.lastLba == ScsiCommands.MAX_LBA_32) {
                            val cap16Buf = ByteArray(32)
                            executeCheckedOnce(
                                connection, match.usbInterface, match.bulkIn, match.bulkOut, lun, tag,
                                ScsiCommands.buildReadCapacity16Cdb(32), ScsiCommands.DIRECTION_IN,
                                cap16Buf, 0, 32, IO_TIMEOUT_MS, onFatalDetach,
                            )
                            cap = ScsiCommands.parseReadCapacity16(cap16Buf)
                        }

                        if (cap.blockLength !in ALLOWED_LOGICAL_BLOCK_SIZES) {
                            throw UsbProtocolException(
                                "Unsupported logical sector size ${cap.blockLength} B (allowed: $ALLOWED_LOGICAL_BLOCK_SIZES)",
                            )
                        }
                        val totalCapacityBytes = cap.blockCount * cap.blockLength.toLong()
                        if (totalCapacityBytes < MIN_DRIVE_CAPACITY_BYTES) {
                            throw UsbProtocolException(
                                "USB drive capacity too small ($totalCapacityBytes bytes; minimum $MIN_DRIVE_CAPACITY_BYTES bytes)",
                            )
                        }

                        val syncSupported = probeSyncSupport(
                            connection, match.usbInterface, match.bulkIn, match.bulkOut, lun, tag, onFatalDetach,
                        )

                        return UsbMassStorageTransport(
                            connection = connection,
                            usbInterface = match.usbInterface,
                            bulkIn = match.bulkIn,
                            bulkOut = match.bulkOut,
                            lun = lun,
                            logicalBlockSize = cap.blockLength,
                            blockCount = cap.blockCount,
                            vendorInfo = UsbDeviceDescriptorInfo(
                                vendorId = vendorId,
                                productId = productId,
                                vendor = inquiry.vendor,
                                product = inquiry.product,
                                revision = inquiry.revision,
                                lun = lun,
                            ),
                            initialSyncSupported = syncSupported,
                            onFatalDetach = onFatalDetach,
                            initialMaxScsiTransferBytes = maxScsiTransferBytes,
                        )
                    } catch (e: UsbDetachedException) {
                        throw e
                    } catch (e: Throwable) {
                        lastError = e
                    }
                }
                throw lastError ?: UsbProtocolException("No usable direct-access block LUN found")
            } catch (t: Throwable) {
                runCatching { connection.releaseInterface(match.usbInterface) }
                runCatching { connection.close() }
                throw t
            }
        }

        internal fun probeMaxLun(connection: UsbDeviceConnection, interfaceId: Int): Int {
            val buf = ByteArray(1)
            val rc = connection.controlTransfer(
                0xA1, // DIR_IN | TYPE_CLASS | RECIP_INTERFACE
                REQUEST_GET_MAX_LUN,
                0,
                interfaceId,
                buf,
                1,
                CONTROL_TIMEOUT_MS,
            )
            return if (rc == 1) (buf[0].toInt() and 0x0F) else 0
        }

        private suspend fun waitForUnitReady(
            connection: UsbDeviceConnection,
            usbInterface: UsbInterface,
            bulkIn: UsbEndpoint,
            bulkOut: UsbEndpoint,
            lun: Byte,
            tag: AtomicInteger,
            onFatalDetach: () -> Unit,
        ) {
            var lastSense: ScsiCommands.SenseResponse? = null
            for (attempt in 1..TUR_MAX_ATTEMPTS) {
                val csw = executeSingleTransaction(
                    connection, usbInterface, bulkIn, bulkOut, lun, tag.getAndIncrement(),
                    ScsiCommands.buildTestUnitReadyCdb(), ScsiCommands.DIRECTION_OUT,
                    EMPTY_BYTES, 0, 0, IO_TIMEOUT_MS, onFatalDetach,
                )
                if (csw.status == ScsiCommands.CSW_STATUS_PASSED) return
                if (csw.status == ScsiCommands.CSW_STATUS_PHASE_ERROR) {
                    performBotResetRecovery(connection, usbInterface, bulkIn, bulkOut)
                } else {
                    val sense = requestSenseInternal(
                        connection, usbInterface, bulkIn, bulkOut, lun, tag.getAndIncrement(), onFatalDetach,
                    )
                    lastSense = sense
                    if (!sense.isRetryable) {
                        throw UsbProtocolException(
                            "USB unit not ready (sense=0x${sense.senseKey.toString(16)}, asc=0x${sense.asc.toString(16)})",
                            senseKey = sense.senseKey,
                            asc = sense.asc,
                            ascq = sense.ascq,
                        )
                    }
                }
                if (attempt < TUR_MAX_ATTEMPTS) delay(TUR_RETRY_DELAY_MS)
            }
            throw UsbProtocolException(
                "USB unit failed to become ready after $TUR_MAX_ATTEMPTS attempts (lastSense=$lastSense)",
                senseKey = lastSense?.senseKey,
                asc = lastSense?.asc,
                ascq = lastSense?.ascq,
            )
        }

        private fun probeSyncSupport(
            connection: UsbDeviceConnection,
            usbInterface: UsbInterface,
            bulkIn: UsbEndpoint,
            bulkOut: UsbEndpoint,
            lun: Byte,
            tag: AtomicInteger,
            onFatalDetach: () -> Unit,
        ): Boolean {
            val csw = executeSingleTransaction(
                connection, usbInterface, bulkIn, bulkOut, lun, tag.getAndIncrement(),
                ScsiCommands.buildSynchronizeCache10Cdb(), ScsiCommands.DIRECTION_OUT,
                EMPTY_BYTES, 0, 0, SYNC_TIMEOUT_MS, onFatalDetach,
            )
            if (csw.status == ScsiCommands.CSW_STATUS_PASSED) return true
            if (csw.status == ScsiCommands.CSW_STATUS_FAILED) {
                val sense = requestSenseInternal(
                    connection, usbInterface, bulkIn, bulkOut, lun, tag.getAndIncrement(), onFatalDetach,
                )
                if (sense.isIllegalCommand) {
                    Timber.i("USB drive rejected SYNCHRONIZE CACHE(10) with ILLEGAL REQUEST/0x20; disabling sync")
                    return false
                }
            } else {
                performBotResetRecovery(connection, usbInterface, bulkIn, bulkOut)
            }
            return true
        }

        private fun executeCheckedOnce(
            connection: UsbDeviceConnection,
            usbInterface: UsbInterface,
            bulkIn: UsbEndpoint,
            bulkOut: UsbEndpoint,
            lun: Byte,
            tag: AtomicInteger,
            cdb: ByteArray,
            direction: Byte,
            buffer: ByteArray,
            offset: Int,
            length: Int,
            timeoutMs: Int,
            onFatalDetach: () -> Unit,
        ) {
            val csw = executeSingleTransaction(
                connection, usbInterface, bulkIn, bulkOut, lun, tag.getAndIncrement(),
                cdb, direction, buffer, offset, length, timeoutMs, onFatalDetach,
            )
            if (csw.status == ScsiCommands.CSW_STATUS_PASSED) return
            if (csw.status == ScsiCommands.CSW_STATUS_FAILED) {
                val sense = requestSenseInternal(
                    connection, usbInterface, bulkIn, bulkOut, lun, tag.getAndIncrement(), onFatalDetach,
                )
                throw UsbProtocolException(
                    "SCSI command 0x${(cdb[0].toInt() and 0xFF).toString(16)} failed (sense=0x${sense.senseKey.toString(16)}, asc=0x${sense.asc.toString(16)})",
                    senseKey = sense.senseKey,
                    asc = sense.asc,
                    ascq = sense.ascq,
                )
            }
            performBotResetRecovery(connection, usbInterface, bulkIn, bulkOut)
            throw UsbProtocolException("SCSI BOT phase error (status=${csw.status})")
        }

        private fun requestSenseInternal(
            connection: UsbDeviceConnection,
            usbInterface: UsbInterface,
            bulkIn: UsbEndpoint,
            bulkOut: UsbEndpoint,
            lun: Byte,
            tag: Int,
            onFatalDetach: () -> Unit,
        ): ScsiCommands.SenseResponse {
            val senseBuf = ByteArray(18)
            val csw = executeSingleTransaction(
                connection, usbInterface, bulkIn, bulkOut, lun, tag,
                ScsiCommands.buildRequestSenseCdb(18), ScsiCommands.DIRECTION_IN,
                senseBuf, 0, 18, IO_TIMEOUT_MS, onFatalDetach,
            )
            if (csw.status != ScsiCommands.CSW_STATUS_PASSED) {
                throw UsbProtocolException("REQUEST SENSE failed with CSW status=${csw.status}")
            }
            return ScsiCommands.parseRequestSense(senseBuf)
        }

        /**
         * Executes one CBW -> chunked Data (<= 16 KiB per bulkTransfer) -> CSW cycle.
         */
        internal fun executeSingleTransaction(
            connection: UsbDeviceConnection,
            usbInterface: UsbInterface,
            bulkIn: UsbEndpoint,
            bulkOut: UsbEndpoint,
            lun: Byte,
            tag: Int,
            cdb: ByteArray,
            direction: Byte,
            buffer: ByteArray,
            offset: Int,
            length: Int,
            timeoutMs: Int,
            onFatalDetach: () -> Unit,
        ): ScsiCommands.CommandStatusWrapper {
            val cbw = ScsiCommands.buildCbw(
                tag = tag,
                dataTransferLength = length,
                direction = direction,
                lun = lun,
                cdb = cdb,
            )
            val cbwWritten = connection.bulkTransfer(bulkOut, cbw, cbw.size, timeoutMs)
            if (cbwWritten != ScsiCommands.CBW_SIZE) {
                clearEndpointHalt(connection, bulkOut)
                val retryWritten = connection.bulkTransfer(bulkOut, cbw, cbw.size, timeoutMs)
                if (retryWritten != ScsiCommands.CBW_SIZE) {
                    onFatalDetach()
                    throw UsbDetachedException("CBW transfer failed (rc=$retryWritten)")
                }
            }

            // Data stage: loop in <= 16 KiB chunks to respect Linux MAX_USBFS_BUFFER_SIZE.
            if (length > 0) {
                val ep = if (direction == ScsiCommands.DIRECTION_IN) bulkIn else bulkOut
                var transferred = 0
                while (transferred < length) {
                    val chunk = minOf(MAX_USBFS_BULK_CHUNK_BYTES, length - transferred)
                    val rc = connection.bulkTransfer(ep, buffer, offset + transferred, chunk, timeoutMs)
                    if (rc < 0) {
                        clearEndpointHalt(connection, ep)
                        break // Proceed to CSW read per USB BOT §6.7
                    }
                    if (rc == 0) break
                    transferred += rc
                    if (rc < chunk) break // Short packet terminates data phase
                }
            }

            // Status stage (CSW)
            val cswBuf = ByteArray(ScsiCommands.CSW_SIZE)
            var cswRead = connection.bulkTransfer(bulkIn, cswBuf, ScsiCommands.CSW_SIZE, timeoutMs)
            if (cswRead < 0) {
                clearEndpointHalt(connection, bulkIn)
                cswRead = connection.bulkTransfer(bulkIn, cswBuf, ScsiCommands.CSW_SIZE, timeoutMs)
                if (cswRead < 0) {
                    performBotResetRecovery(connection, usbInterface, bulkIn, bulkOut)
                    onFatalDetach()
                    throw UsbDetachedException("CSW transfer failed after STALL recovery (rc=$cswRead)")
                }
            }
            val csw = ScsiCommands.parseCsw(cswBuf, cswRead)
            if (!csw.isSignatureValid || csw.tag != tag) {
                performBotResetRecovery(connection, usbInterface, bulkIn, bulkOut)
                throw UsbProtocolException(
                    "Invalid CSW (sig=0x${csw.signature.toString(16)}, expectedTag=$tag, actualTag=${csw.tag})",
                )
            }
            return csw
        }

        internal fun clearEndpointHalt(connection: UsbDeviceConnection, endpoint: UsbEndpoint) {
            connection.controlTransfer(
                0x02, // DIR_OUT | TYPE_STANDARD | RECIP_ENDPOINT
                REQUEST_CLEAR_FEATURE,
                FEATURE_ENDPOINT_HALT,
                endpoint.address,
                null,
                0,
                CONTROL_TIMEOUT_MS,
            )
        }

        internal fun performBotResetRecovery(
            connection: UsbDeviceConnection,
            usbInterface: UsbInterface,
            bulkIn: UsbEndpoint,
            bulkOut: UsbEndpoint,
        ) {
            connection.controlTransfer(
                0x21, // DIR_OUT | TYPE_CLASS | RECIP_INTERFACE
                REQUEST_BOT_MASS_STORAGE_RESET,
                0,
                usbInterface.id,
                null,
                0,
                CONTROL_TIMEOUT_MS,
            )
            clearEndpointHalt(connection, bulkIn)
            clearEndpointHalt(connection, bulkOut)
        }
    }
}
