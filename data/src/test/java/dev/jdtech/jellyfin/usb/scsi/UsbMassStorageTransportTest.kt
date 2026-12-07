package dev.jdtech.jellyfin.usb.scsi

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import io.mockk.every
import io.mockk.mockk
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class UsbMassStorageTransportTest {

    @Test
    fun `CBW and CSW round-trip framing matches USB BOT specification`() {
        val cdb = ScsiCommands.buildReadCdb(lba = 128L, blockCount = 16)
        val cbw = ScsiCommands.buildCbw(
            tag = 42,
            dataTransferLength = 8192,
            direction = ScsiCommands.DIRECTION_IN,
            lun = 1,
            cdb = cdb,
        )
        assertEquals(ScsiCommands.CBW_SIZE, cbw.size)
        val buf = ByteBuffer.wrap(cbw).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(ScsiCommands.CBW_SIGNATURE, buf.int)
        assertEquals(42, buf.int)
        assertEquals(8192, buf.int)
        assertEquals(ScsiCommands.DIRECTION_IN, buf.get())
        assertEquals(1.toByte(), buf.get())
        assertEquals(10.toByte(), buf.get())
        assertEquals(0x28.toByte(), cbw[15]) // READ(10)

        val cswBytes = ByteBuffer.allocate(13).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(ScsiCommands.CSW_SIGNATURE)
            putInt(42)
            putInt(0)
            put(0)
        }.array()
        val csw = ScsiCommands.parseCsw(cswBytes)
        assertTrue(csw.isSignatureValid)
        assertEquals(42, csw.tag)
        assertEquals(0, csw.dataResidue)
        assertEquals(ScsiCommands.CSW_STATUS_PASSED, csw.status)
    }

    @Test
    fun `READ and WRITE switch to 16-byte CDB above 32-bit LBA boundary`() {
        val read10 = ScsiCommands.buildReadCdb(lba = 100L, blockCount = 8)
        assertEquals(10, read10.size)
        assertEquals(0x28.toByte(), read10[0])

        val highLba = ScsiCommands.MAX_LBA_32 + 10L
        val read16 = ScsiCommands.buildReadCdb(lba = highLba, blockCount = 8)
        assertEquals(16, read16.size)
        assertEquals(0x88.toByte(), read16[0])
        assertEquals(highLba, ByteBuffer.wrap(read16, 2, 8).order(ByteOrder.BIG_ENDIAN).long)

        val write16 = ScsiCommands.buildWriteCdb(lba = highLba, blockCount = 8)
        assertEquals(16, write16.size)
        assertEquals(0x8A.toByte(), write16[0])
    }

    @Test
    fun `findBotInterface rejects UASP-only USB bridges`() {
        val uaspIface = mockk<UsbInterface> {
            every { interfaceClass } returns UsbMassStorageTransport.USB_CLASS_MASS_STORAGE
            every { interfaceSubclass } returns UsbMassStorageTransport.USB_SUBCLASS_SCSI
            every { interfaceProtocol } returns UsbMassStorageTransport.USB_PROTOCOL_UASP
        }
        val device = mockk<UsbDevice> {
            every { interfaceCount } returns 1
            every { getInterface(0) } returns uaspIface
        }
        try {
            UsbMassStorageTransport.findBotInterface(device)
            fail("Expected UnsupportedUsbBridgeException")
        } catch (_: UnsupportedUsbBridgeException) {
            // Expected
        }
    }

    @Test
    fun `open probes GET MAX LUN, READ CAPACITY 16, downgrades SYNCHRONIZE CACHE on 0x05_0x20, and loops bulkTransfer in 16 KiB chunks`() =
        runTest {
            val bulkIn = mockk<UsbEndpoint> {
                every { address } returns 0x81
                every { type } returns UsbConstants.USB_ENDPOINT_XFER_BULK
                every { direction } returns UsbConstants.USB_DIR_IN
            }
            val bulkOut = mockk<UsbEndpoint> {
                every { address } returns 0x02
                every { type } returns UsbConstants.USB_ENDPOINT_XFER_BULK
                every { direction } returns UsbConstants.USB_DIR_OUT
            }
            val iface = mockk<UsbInterface> {
                every { id } returns 0
                every { interfaceClass } returns UsbMassStorageTransport.USB_CLASS_MASS_STORAGE
                every { interfaceSubclass } returns UsbMassStorageTransport.USB_SUBCLASS_SCSI
                every { interfaceProtocol } returns UsbMassStorageTransport.USB_PROTOCOL_BOT
                every { endpointCount } returns 2
                every { getEndpoint(0) } returns bulkIn
                every { getEndpoint(1) } returns bulkOut
            }

            // Simulated 3 TiB drive (> 32-bit LBA count at 512 B sectors) with unsupported SYNCHRONIZE CACHE(10)
            val totalSectors3TiB = 6_000_000_000L
            val pattern64KiB = ByteArray(65_536) { (it * 31).toByte() }
            var lastTag = 0
            var lastOpcode = 0
            var pendingDataIn: ByteArray = ByteArray(0)
            var pendingDataCursor = 0
            var pendingCswStatus = 0
            val maxBulkChunkObserved = mutableListOf<Int>()

            val conn = mockk<UsbDeviceConnection>(relaxed = true)
            every { conn.claimInterface(iface, true) } returns true
            // GET MAX LUN returns STALL (-1) -> must safely fallback to LUN 0
            every { conn.controlTransfer(0xA1, 0xFE, 0, 0, any(), 1, any()) } returns -1

            // 4-arg bulkTransfer (used for CBW and CSW)
            every { conn.bulkTransfer(bulkOut, any(), any(), any()) } answers {
                val data = secondArg<ByteArray>()
                val len = thirdArg<Int>()
                val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
                assertEquals(ScsiCommands.CBW_SIGNATURE, buf.int)
                lastTag = buf.int
                val xferLen = buf.int
                lastOpcode = data[15].toInt() and 0xFF
                pendingDataCursor = 0
                pendingCswStatus = ScsiCommands.CSW_STATUS_PASSED
                when (lastOpcode) {
                    0x12 -> { // INQUIRY
                        val resp = ByteArray(36)
                        "SPATIAL ".toByteArray().copyInto(resp, 8)
                        "USB-TEST-DRIVE  ".toByteArray().copyInto(resp, 16)
                        "1.00".toByteArray().copyInto(resp, 32)
                        pendingDataIn = resp
                    }
                    0x00 -> { // TEST UNIT READY
                        pendingDataIn = ByteArray(0)
                    }
                    0x25 -> { // READ CAPACITY(10) -> return 0xFFFFFFFF to trigger READ CAPACITY(16)
                        pendingDataIn = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
                            .putInt(-1)
                            .putInt(512)
                            .array()
                    }
                    0x9E -> { // READ CAPACITY(16)
                        pendingDataIn = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN)
                            .putLong(totalSectors3TiB - 1L)
                            .putInt(512)
                            .array()
                    }
                    0x35 -> { // SYNCHRONIZE CACHE(10) -> fail with CHECK CONDITION
                        pendingDataIn = ByteArray(0)
                        pendingCswStatus = ScsiCommands.CSW_STATUS_FAILED
                    }
                    0x03 -> { // REQUEST SENSE -> ILLEGAL REQUEST / 0x20
                        val sense = ByteArray(18)
                        sense[0] = 0x70
                        sense[2] = ScsiCommands.SENSE_ILLEGAL_REQUEST.toByte()
                        sense[12] = ScsiCommands.ASC_INVALID_COMMAND_OP_CODE.toByte()
                        pendingDataIn = sense
                    }
                    0x28, 0x88 -> { // READ(10)/(16)
                        pendingDataIn = pattern64KiB.copyOf(xferLen)
                    }
                    else -> pendingDataIn = ByteArray(xferLen)
                }
                len
            }

            every { conn.bulkTransfer(bulkIn, any(), any(), any()) } answers {
                val dest = secondArg<ByteArray>()
                val len = thirdArg<Int>()
                assertEquals(ScsiCommands.CSW_SIZE, len)
                ByteBuffer.wrap(dest).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(ScsiCommands.CSW_SIGNATURE)
                    .putInt(lastTag)
                    .putInt(0)
                    .put(pendingCswStatus.toByte())
                ScsiCommands.CSW_SIZE
            }

            // 5-arg bulkTransfer (used for chunked <= 16 KiB data stage)
            every { conn.bulkTransfer(bulkIn, any(), any(), any(), any()) } answers {
                val dest = secondArg<ByteArray>()
                val off = thirdArg<Int>()
                val len = arg<Int>(3)
                maxBulkChunkObserved.add(len)
                val avail = minOf(len, pendingDataIn.size - pendingDataCursor)
                System.arraycopy(pendingDataIn, pendingDataCursor, dest, off, avail)
                pendingDataCursor += avail
                avail
            }

            val detachFired = AtomicBoolean(false)
            val transport = UsbMassStorageTransport.openWithConnection(
                connection = conn,
                vendorId = 0x1234,
                productId = 0x5678,
                match = UsbMassStorageTransport.BotInterfaceMatch(iface, bulkIn, bulkOut),
                onFatalDetach = { detachFired.set(true) },
            )

            assertEquals(512, transport.logicalBlockSize)
            assertEquals(totalSectors3TiB, transport.blockCount)
            assertFalse(transport.syncSupported)
            assertEquals("SPATIAL USB-TEST-DRIVE", transport.vendorInfo.displayName)

            val readOut = ByteArray(65_536)
            transport.readBlocks(lba = 0L, count = 128, dest = readOut)
            assertArrayEquals(pattern64KiB, readOut)
            // Every single bulkTransfer call must respect Linux MAX_USBFS_BUFFER_SIZE (16 KiB)
            assertTrue(maxBulkChunkObserved.all { it <= UsbMassStorageTransport.MAX_USBFS_BULK_CHUNK_BYTES })
            assertTrue(maxBulkChunkObserved.count { it == UsbMassStorageTransport.MAX_USBFS_BULK_CHUNK_BYTES } >= 4)

            // sync() is a safe no-op after probe downgrade
            transport.sync()
            assertFalse(detachFired.get())
            transport.close()
        }
}
