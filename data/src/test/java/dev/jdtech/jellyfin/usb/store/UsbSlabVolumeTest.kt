package dev.jdtech.jellyfin.usb.store

import dev.jdtech.jellyfin.usb.crypto.UsbDeviceKeyStore
import dev.jdtech.jellyfin.usb.scsi.RawBlockDevice
import dev.jdtech.jellyfin.usb.scsi.UsbDeviceDescriptorInfo
import dev.jdtech.jellyfin.usb.scsi.UsbVolumeFullException
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** File-backed deterministic [RawBlockDevice] for JVM testing without USB hardware. */
class FakeBlockDevice(
    file: File,
    override val logicalBlockSize: Int = 512,
    totalCapacityBytes: Long = 32L * 1024L * 1024L, // 32 MiB test volume (~6 x 4 MiB slabs)
) : RawBlockDevice {
    private val raf = RandomAccessFile(file, "rw").apply { setLength(totalCapacityBytes) }
    override val blockCount: Long = totalCapacityBytes / logicalBlockSize.toLong()
    override val vendorInfo: UsbDeviceDescriptorInfo = UsbDeviceDescriptorInfo(vendor = "FAKE", product = "USB")
    override val syncSupported: Boolean = true
    var syncCount: Int = 0
        private set

    override suspend fun readBlocks(lba: Long, count: Int, dest: ByteArray, destOffset: Int) {
        raf.seek(lba * logicalBlockSize.toLong())
        raf.readFully(dest, destOffset, count * logicalBlockSize)
    }

    override suspend fun writeBlocks(lba: Long, count: Int, src: ByteArray, srcOffset: Int) {
        raf.seek(lba * logicalBlockSize.toLong())
        raf.write(src, srcOffset, count * logicalBlockSize)
    }

    override suspend fun sync() {
        syncCount++
    }

    override fun close() {
        // Keep underlying backing file reusable across simulated remounts in tests.
    }

    fun realClose() {
        runCatching { raf.close() }
    }
}

class UsbSlabVolumeTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun newKeyStore(): UsbDeviceKeyStore {
        val dek = ByteArray(32) { (it * 5 + 3).toByte() }
        return UsbDeviceKeyStore(
            keyFile = File(tempFolder.root, UsbDeviceKeyStore.KEY_FILENAME),
            getDekOrNull = { dek.copyOf() },
            getOrCreateDek = { dek.copyOf() },
        )
    }

    @Test
    fun `format, mount, Superblock A failover to B, multi-slab write, arbitrary seek, and O1 delete`() = runTest {
        val diskFile = File(tempFolder.root, "usb_disk.img")
        val dev = FakeBlockDevice(diskFile, totalCapacityBytes = 32L * 1024L * 1024L)
        val keyStore = newKeyStore()

        val formatted = UsbSlabVolume.format(dev, label = "Travel Drive", keyStore = keyStore)
        assertEquals("Travel Drive", formatted.volumeLabel)
        assertEquals(6, formatted.totalSlabs) // (32 MiB - 4.125 MiB - 128 KiB) / 4 MiB = 6 slabs
        assertEquals(6L * SlabFormatModels.SLAB_PLAINTEXT_BYTES, formatted.usableFreeBytes())

        // Write a 5.5 MiB object spanning 2 slabs (88 chunks, crossing both 64 KiB and 4 MiB boundaries)
        val objId = UUID.randomUUID()
        val totalLen = 5_500_000
        val payload = ByteArray(totalLen) { ((it * 131) xor (it ushr 8)).toByte() }
        formatted.openObjectForWrite(objId)
        var offset = 0
        var chunkIdx = 0L
        while (offset < totalLen) {
            val len = minOf(SlabFormatModels.DATA_PAYLOAD_SIZE, totalLen - offset)
            formatted.appendBlock(objId, chunkIdx++, payload, offset, len)
            offset += len
        }
        formatted.finalizeObject(objId, totalLen.toLong())
        assertEquals(4L * SlabFormatModels.SLAB_PLAINTEXT_BYTES, formatted.usableFreeBytes())
        assertEquals(2, formatted.writeEpoch) // First write session incremented writeEpoch 1 -> 2
        formatted.closeAndWipe(syncBeforeClose = true)

        // Corrupt Superblock A completely -> mount MUST fail over to Superblock B
        dev.writeBlocks(
            lba = SlabFormatModels.SUPERBLOCK_A_OFFSET / dev.logicalBlockSize,
            count = SlabFormatModels.SUPERBLOCK_SLOT_SIZE / dev.logicalBlockSize,
            src = ByteArray(SlabFormatModels.SUPERBLOCK_SLOT_SIZE) { 0xFF.toByte() },
        )

        val remounted = UsbSlabVolume.mount(dev, keyStore)
        assertNotNull(remounted)
        remounted!!
        assertEquals("Travel Drive", remounted.volumeLabel)
        assertEquals(2, remounted.writeEpoch)

        // Verify arbitrary seek spanning chunk & 4 MiB slab boundary
        val seekPos = SlabFormatModels.SLAB_PLAINTEXT_BYTES - 1_000L
        val readBuf = ByteArray(200_000)
        val n = remounted.readObjectRange(objId, seekPos, readBuf, 0, readBuf.size)
        assertEquals(readBuf.size, n)
        assertArrayEquals(
            payload.copyOfRange(seekPos.toInt(), seekPos.toInt() + readBuf.size),
            readBuf,
        )

        // Verify full sequential read
        val fullRead = ByteArray(totalLen)
        var pos = 0
        while (pos < totalLen) {
            val r = remounted.readObjectRange(objId, pos.toLong(), fullRead, pos, minOf(512 * 1024, totalLen - pos))
            assertTrue(r > 0)
            pos += r
        }
        assertArrayEquals(payload, fullRead)
        assertEquals(-1, remounted.readObjectRange(objId, totalLen.toLong(), ByteArray(16), 0, 16))

        // Delete object -> 100% of slabs freed immediately in O(1)
        val deleted = remounted.deleteObjects(listOf(objId))
        assertEquals(1, deleted)
        assertEquals(6L * SlabFormatModels.SLAB_PLAINTEXT_BYTES, remounted.usableFreeBytes())
        assertNull(remounted.getObject(objId))

        remounted.closeAndWipe(syncBeforeClose = true)
        dev.realClose()
    }

    @Test
    fun `uncommitted crash mid-write leaves committed media intact and advances writeEpoch on next write`() = runTest {
        val diskFile = File(tempFolder.root, "usb_crash.img")
        val dev = FakeBlockDevice(diskFile, totalCapacityBytes = 32L * 1024L * 1024L)
        val keyStore = newKeyStore()

        val vol = UsbSlabVolume.format(dev, label = "CrashTest", keyStore = keyStore)
        val committedId = UUID.randomUUID()
        val committedData = ByteArray(100_000) { (it + 9).toByte() }
        vol.openObjectForWrite(committedId)
        vol.appendBlock(committedId, 0L, committedData, 0, SlabFormatModels.DATA_PAYLOAD_SIZE)
        vol.appendBlock(committedId, 1L, committedData, SlabFormatModels.DATA_PAYLOAD_SIZE, committedData.size - SlabFormatModels.DATA_PAYLOAD_SIZE)
        vol.finalizeObject(committedId, committedData.size.toLong())

        // Start a second object, write 2 blocks, and simulate sudden unplug WITHOUT calling commitMetadata()
        val partialId = UUID.randomUUID()
        vol.openObjectForWrite(partialId)
        vol.appendBlock(partialId, 0L, ByteArray(SlabFormatModels.DATA_PAYLOAD_SIZE) { 0xAA.toByte() })
        val epochBeforePull = vol.writeEpoch
        vol.emergencyWipeAndClose()

        // Remount: committedId must be 100% intact; partialId has 0 committed bytes (safe rollback)
        val recovered = UsbSlabVolume.mount(dev, keyStore)!!
        val readCommitted = ByteArray(committedData.size)
        assertEquals(committedData.size, recovered.readObjectRange(committedId, 0L, readCommitted))
        assertArrayEquals(committedData, readCommitted)
        assertEquals(0L, recovered.getObject(partialId)?.logicalSizeBytes)

        // Next write session MUST advance writeEpoch before writing any data block (preventing GCM nonce reuse)
        recovered.appendBlock(partialId, 0L, ByteArray(1024) { 0xBB.toByte() })
        assertEquals(epochBeforePull + 1, recovered.writeEpoch)
        recovered.finalizeObject(partialId, 1024L)

        // Fill remaining capacity to verify UsbVolumeFullException
        try {
            val hugeId = UUID.randomUUID()
            recovered.openObjectForWrite(hugeId)
            for (slab in 0..10) {
                recovered.appendBlock(hugeId, slab.toLong() * SlabFormatModels.SLAB_BLOCKS, ByteArray(1024))
            }
            fail("Expected UsbVolumeFullException when slabs exhausted")
        } catch (_: UsbVolumeFullException) {
            // Expected
        }

        recovered.closeAndWipe()
        dev.realClose()
    }
}
