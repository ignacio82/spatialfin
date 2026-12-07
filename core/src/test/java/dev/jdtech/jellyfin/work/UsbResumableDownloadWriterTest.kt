package dev.jdtech.jellyfin.work

import dev.jdtech.jellyfin.usb.crypto.UsbDeviceKeyStore
import dev.jdtech.jellyfin.usb.scsi.RawBlockDevice
import dev.jdtech.jellyfin.usb.scsi.UsbDeviceDescriptorInfo
import dev.jdtech.jellyfin.usb.store.SlabFormatModels
import dev.jdtech.jellyfin.usb.store.SlabObjectState
import dev.jdtech.jellyfin.usb.store.UsbSlabVolume
import java.io.ByteArrayInputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UsbResumableDownloadWriterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class InMemoryBlockDevice(
        val data: ByteArray,
    ) : RawBlockDevice {
        override val logicalBlockSize: Int = 512
        override val blockCount: Long = data.size.toLong() / 512L
        override val vendorInfo: UsbDeviceDescriptorInfo = UsbDeviceDescriptorInfo(vendor = "Test", product = "USB")
        override val syncSupported: Boolean = true

        override suspend fun readBlocks(lba: Long, count: Int, dest: ByteArray, destOffset: Int) {
            System.arraycopy(data, (lba * 512L).toInt(), dest, destOffset, count * 512)
        }

        override suspend fun writeBlocks(lba: Long, count: Int, src: ByteArray, srcOffset: Int) {
            System.arraycopy(src, srcOffset, data, (lba * 512L).toInt(), count * 512)
        }

        override suspend fun sync() = Unit
        override fun close() = Unit
    }

    private fun testKeyStore(): UsbDeviceKeyStore {
        val dek = ByteArray(32) { (it * 7 + 11).toByte() }
        return UsbDeviceKeyStore(
            keyFile = File(tempFolder.root, UsbDeviceKeyStore.KEY_FILENAME),
            getDekOrNull = { dek.copyOf() },
            getOrCreateDek = { dek.copyOf() },
        )
    }

    @Test
    fun streamToVolume_streamsAcrossMultipleSlabsWithCheckpointAndByteExactReadback() = runTest {
        // 36 MiB backing store (enough for header + 4 MiB ring + 7 slabs + backup superblock)
        val device = InMemoryBlockDevice(ByteArray(36 * 1024 * 1024))
        val keyStore = testKeyStore()
        val volume = UsbSlabVolume.format(device, label = "TestDrive", keyStore = keyStore)

        // Payload slightly over 1 checkpoint stride (16,756,736 + 100,000 bytes)
        val payloadSize = UsbResumableDownloadWriter.CHECKPOINT_STRIDE_BYTES.toInt() + 100_000
        val payload = ByteArray(payloadSize) { ((it * 31) and 0xFF).toByte() }

        val objectId = UUID.randomUUID()
        volume.openObjectForWrite(objectId)

        val checkpoints = mutableListOf<Long>()
        val outcome = UsbResumableDownloadWriter.streamToVolume(
            volume = volume,
            objectId = objectId,
            startOffsetBytes = 0L,
            inputStream = ByteArrayInputStream(payload),
            shouldStop = { false },
            shouldPauseForPlayback = { false },
            onCheckpointCommitted = { checkpoints.add(it) },
        )

        assertTrue(outcome is UsbResumableDownloadWriter.StreamOutcome.Completed)
        assertEquals(payloadSize.toLong(), (outcome as UsbResumableDownloadWriter.StreamOutcome.Completed).totalBytesWritten)
        assertEquals(listOf(UsbResumableDownloadWriter.CHECKPOINT_STRIDE_BYTES, payloadSize.toLong()), checkpoints)

        val entry = volume.getObject(objectId)!!
        assertEquals(SlabObjectState.COMMITTED, entry.state)
        assertEquals(payloadSize.toLong(), entry.logicalSizeBytes)

        val head = ByteArray(1024)
        volume.readObjectRange(objectId, 0L, head, 0, head.size)
        assertArrayEquals(payload.copyOfRange(0, 1024), head)

        val midOff = UsbResumableDownloadWriter.CHECKPOINT_STRIDE_BYTES - 512L
        val mid = ByteArray(2048)
        volume.readObjectRange(objectId, midOff, mid, 0, mid.size)
        assertArrayEquals(payload.copyOfRange(midOff.toInt(), midOff.toInt() + mid.size), mid)

        val tailOff = payloadSize - 2048L
        val tail = ByteArray(2048)
        volume.readObjectRange(objectId, tailOff, tail, 0, tail.size)
        assertArrayEquals(payload.copyOfRange(tailOff.toInt(), payloadSize), tail)
    }

    @Test
    fun streamToVolume_pausesForPlaybackAndResumesCleanlyToExactMatch() = runTest {
        val device = InMemoryBlockDevice(ByteArray(16 * 1024 * 1024))
        val keyStore = testKeyStore()
        val volume = UsbSlabVolume.format(device, label = "ResumeDrive", keyStore = keyStore)

        val payloadSize = SlabFormatModels.DATA_PAYLOAD_SIZE * 5 + 12345
        val payload = ByteArray(payloadSize) { ((it * 17 + 7) and 0xFF).toByte() }
        val objectId = UUID.randomUUID()
        volume.openObjectForWrite(objectId)

        val pauseFlag = AtomicBoolean(false)
        var bytesFed = 0
        val pausingInput = object : ByteArrayInputStream(payload) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = super.read(b, off, minOf(len, 16384))
                if (n > 0) {
                    bytesFed += n
                    if (bytesFed >= SlabFormatModels.DATA_PAYLOAD_SIZE * 2) {
                        pauseFlag.set(true)
                    }
                }
                return n
            }
        }

        val firstOutcome = UsbResumableDownloadWriter.streamToVolume(
            volume = volume,
            objectId = objectId,
            startOffsetBytes = 0L,
            inputStream = pausingInput,
            shouldStop = { false },
            shouldPauseForPlayback = { pauseFlag.get() },
            onCheckpointCommitted = {},
        )
        assertTrue(firstOutcome is UsbResumableDownloadWriter.StreamOutcome.PausedForPlayback)
        val resumeOffset = (firstOutcome as UsbResumableDownloadWriter.StreamOutcome.PausedForPlayback).checkpointedBytes
        assertTrue(resumeOffset > 0L)
        assertEquals(0L, resumeOffset % SlabFormatModels.DATA_PAYLOAD_SIZE.toLong())

        // Simulate remount after pause and resume from checkpointed byte offset
        volume.closeAndWipe(syncBeforeClose = true)
        val remounted = UsbSlabVolume.mount(device, keyStore)!!
        val secondOutcome = UsbResumableDownloadWriter.streamToVolume(
            volume = remounted,
            objectId = objectId,
            startOffsetBytes = resumeOffset,
            inputStream = ByteArrayInputStream(payload, resumeOffset.toInt(), payloadSize - resumeOffset.toInt()),
            shouldStop = { false },
            shouldPauseForPlayback = { false },
            onCheckpointCommitted = {},
        )
        assertTrue(secondOutcome is UsbResumableDownloadWriter.StreamOutcome.Completed)
        assertEquals(payloadSize.toLong(), (secondOutcome as UsbResumableDownloadWriter.StreamOutcome.Completed).totalBytesWritten)

        val readBack = ByteArray(payloadSize)
        var pos = 0
        while (pos < payloadSize) {
            val r = remounted.readObjectRange(objectId, pos.toLong(), readBack, pos, minOf(65536, payloadSize - pos))
            assertTrue(r > 0)
            pos += r
        }
        assertArrayEquals(payload, readBack)
    }

    @Test(expected = IllegalArgumentException::class)
    fun streamToVolume_rejectsUnalignedStartOffset() = runTest {
        val device = InMemoryBlockDevice(ByteArray(12 * 1024 * 1024))
        val keyStore = testKeyStore()
        val volume = UsbSlabVolume.format(device, label = "UnalignedTest", keyStore = keyStore)
        val objectId = UUID.randomUUID()
        volume.openObjectForWrite(objectId)

        UsbResumableDownloadWriter.streamToVolume(
            volume = volume,
            objectId = objectId,
            startOffsetBytes = 1024L,
            inputStream = ByteArrayInputStream(ByteArray(10)),
            shouldStop = { false },
            shouldPauseForPlayback = { false },
            onCheckpointCommitted = {},
        )
    }
}
