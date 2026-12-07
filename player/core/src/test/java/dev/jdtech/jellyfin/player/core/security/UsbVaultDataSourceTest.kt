package dev.jdtech.jellyfin.player.core.security

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import dev.jdtech.jellyfin.database.ServerDatabaseDao
import dev.jdtech.jellyfin.security.ContentKeyManager
import dev.jdtech.jellyfin.usb.UsbDetachedIOException
import dev.jdtech.jellyfin.usb.UsbObjectReader
import dev.jdtech.jellyfin.usb.UsbVolumeLockedIOException
import dev.jdtech.jellyfin.usb.UsbVolumeUri
import io.mockk.mockk
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UsbVaultDataSourceTest {

    private class FakeUsbObjectReader(
        private val volumeId: UUID,
        private val objectId: UUID,
        private val payload: ByteArray,
    ) : UsbObjectReader {
        var mounted = true
        var locked = false
        var readCalls = 0
            private set

        override fun isVolumeMounted(volumeId: UUID): Boolean = mounted && volumeId == this.volumeId

        override fun stat(volumeId: UUID, objectId: UUID): Long {
            if (locked) throw UsbVolumeLockedIOException()
            if (!isVolumeMounted(volumeId)) throw UsbDetachedIOException()
            if (objectId != this.objectId) throw IOException("Not found")
            return payload.size.toLong()
        }

        override fun readRange(
            volumeId: UUID,
            objectId: UUID,
            offset: Long,
            dest: ByteArray,
            destOffset: Int,
            length: Int,
        ): Int {
            readCalls++
            if (locked) throw UsbVolumeLockedIOException()
            if (!isVolumeMounted(volumeId)) throw UsbDetachedIOException()
            if (offset >= payload.size.toLong()) return -1
            val avail = minOf(length, payload.size - offset.toInt())
            System.arraycopy(payload, offset.toInt(), dest, destOffset, avail)
            return avail
        }

        override fun observeDetachEvents(): Flow<UUID> = emptyFlow()
    }

    @Test
    fun sequentialReadsAndArbitrarySeeks_matchPayloadExactlyWithReadAheadBuffering() {
        val volId = UUID.randomUUID()
        val objId = UUID.randomUUID()
        // 1.3 MiB payload (crosses multiple 512 KiB read-ahead buffers)
        val payload = ByteArray(1_300_000) { ((it * 29 + 3) and 0xFF).toByte() }
        val reader = FakeUsbObjectReader(volId, objId, payload)
        val uri = Uri.parse(UsbVolumeUri.build(volId, objId, inProgress = false))

        val ds = UsbVaultDataSource(reader)
        assertEquals(payload.size.toLong(), ds.open(DataSpec(uri)))

        val out = ByteArray(payload.size)
        var pos = 0
        while (pos < payload.size) {
            val r = ds.read(out, pos, minOf(16_384, payload.size - pos))
            assertEquals(true, r > 0)
            pos += r
        }
        assertEquals(C.RESULT_END_OF_INPUT, ds.read(ByteArray(16), 0, 16))
        assertArrayEquals(payload, out)
        // 1.3 MiB read in 16 KiB steps should take only 3 underlying 512 KiB reader calls
        assertEquals(3, reader.readCalls)
        ds.close()

        // Arbitrary bounded seek near the end
        val seekStart = 1_200_123L
        val seekLen = 4096L
        assertEquals(seekLen, ds.open(DataSpec(uri, seekStart, seekLen)))
        val slice = ByteArray(seekLen.toInt())
        var slicePos = 0
        while (slicePos < slice.size) {
            val r = ds.read(slice, slicePos, slice.size - slicePos)
            assertEquals(true, r > 0)
            slicePos += r
        }
        assertEquals(C.RESULT_END_OF_INPUT, ds.read(ByteArray(4), 0, 4))
        assertArrayEquals(payload.copyOfRange(seekStart.toInt(), (seekStart + seekLen).toInt()), slice)
        ds.close()
    }

    @Test
    fun open_rejectsInProgressDownloadUri() {
        val volId = UUID.randomUUID()
        val objId = UUID.randomUUID()
        val reader = FakeUsbObjectReader(volId, objId, ByteArray(1024))
        val uri = Uri.parse(UsbVolumeUri.build(volId, objId, inProgress = true))

        val ds = UsbVaultDataSource(reader)
        try {
            ds.open(DataSpec(uri))
            fail("Expected IOException for in-progress .download URI")
        } catch (_: IOException) {
            // expected
        } finally {
            ds.close()
        }
    }

    @Test
    fun midReadDetachAndAppLock_propagateTypedExceptions() {
        val volId = UUID.randomUUID()
        val objId = UUID.randomUUID()
        val payload = ByteArray(UsbVaultDataSource.LOCAL_BUFFER_BYTES * 2) { 0x42 }
        val reader = FakeUsbObjectReader(volId, objId, payload)
        val uri = Uri.parse(UsbVolumeUri.build(volId, objId, inProgress = false))

        val ds = UsbVaultDataSource(reader)
        ds.open(DataSpec(uri))
        // Consume first 512 KiB buffer
        val buf = ByteArray(UsbVaultDataSource.LOCAL_BUFFER_BYTES)
        assertEquals(buf.size, ds.read(buf, 0, buf.size))

        // Detach before second buffer refill
        reader.mounted = false
        try {
            ds.read(buf, 0, 1024)
            fail("Expected UsbDetachedIOException")
        } catch (_: UsbDetachedIOException) {
            // expected
        }
        ds.close()

        // App Lock mid-read
        reader.mounted = true
        ds.open(DataSpec(uri))
        reader.locked = true
        try {
            ds.read(buf, 0, 1024)
            fail("Expected UsbVolumeLockedIOException")
        } catch (_: UsbVolumeLockedIOException) {
            // expected
        }
        ds.close()
    }

    @Test
    fun encryptedLocalDataSourceFactory_routesSpatialfinUsbSchemeAndFailsClosedWithoutReader() {
        val volId = UUID.randomUUID()
        val objId = UUID.randomUUID()
        val payload = "Hello USB Vault!".toByteArray()
        val reader = FakeUsbObjectReader(volId, objId, payload)
        val uri = Uri.parse(UsbVolumeUri.build(volId, objId, inProgress = false))
        val context = RuntimeEnvironment.getApplication()
        val delegate = DefaultDataSource.Factory(context)
        val keyManager = mockk<ContentKeyManager>(relaxed = true)
        val dao = mockk<ServerDatabaseDao>(relaxed = true)

        // With reader: succeeds
        val factoryWithReader = EncryptedLocalDataSourceFactory(context, delegate, keyManager, dao, reader)
        val ds = factoryWithReader.createDataSource()
        assertEquals(payload.size.toLong(), ds.open(DataSpec(uri)))
        val out = ByteArray(payload.size)
        assertEquals(payload.size, ds.read(out, 0, out.size))
        assertArrayEquals(payload, out)
        ds.close()

        // Without reader: fails closed with IOException
        val factoryWithoutReader = EncryptedLocalDataSourceFactory(context, delegate, keyManager, dao, null)
        val failingDs = factoryWithoutReader.createDataSource()
        try {
            failingDs.open(DataSpec(uri))
            fail("Expected IOException when usbObjectReader is null")
        } catch (_: IOException) {
            // expected
        } finally {
            failingDs.close()
        }
    }
}
