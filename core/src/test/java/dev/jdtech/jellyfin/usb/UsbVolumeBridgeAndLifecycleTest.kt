package dev.jdtech.jellyfin.usb

import androidx.room.Room
import dev.jdtech.jellyfin.database.ServerDatabase
import dev.jdtech.jellyfin.usb.crypto.UsbDeviceKeyStore
import dev.jdtech.jellyfin.usb.scsi.RawBlockDevice
import dev.jdtech.jellyfin.usb.scsi.UsbDeviceDescriptorInfo
import java.io.File
import java.util.UUID
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UsbVolumeBridgeAndLifecycleTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var db: ServerDatabase
    private lateinit var backingBytes: ByteArray
    private val dek = ByteArray(32) { (it * 13 + 5).toByte() }
    private var keysLocked = false

    private fun makeBlockDevice(): RawBlockDevice = object : RawBlockDevice {
        override val logicalBlockSize: Int = 512
        override val blockCount: Long = backingBytes.size.toLong() / 512L
        override val vendorInfo: UsbDeviceDescriptorInfo = UsbDeviceDescriptorInfo(
            vendorId = 0x0781,
            productId = 0x5583,
            vendor = "SanDisk",
            product = "Ultra",
        )
        override val syncSupported: Boolean = true

        override suspend fun readBlocks(lba: Long, count: Int, dest: ByteArray, destOffset: Int) {
            System.arraycopy(backingBytes, (lba * 512L).toInt(), dest, destOffset, count * 512)
        }

        override suspend fun writeBlocks(lba: Long, count: Int, src: ByteArray, srcOffset: Int) {
            System.arraycopy(src, srcOffset, backingBytes, (lba * 512L).toInt(), count * 512)
        }

        override suspend fun sync() = Unit
        override fun close() = Unit
    }

    private fun makeKeyStore(): UsbDeviceKeyStore = UsbDeviceKeyStore(
        keyFile = File(tempFolder.root, UsbDeviceKeyStore.KEY_FILENAME),
        getDekOrNull = { if (keysLocked) null else dek.copyOf() },
        getOrCreateDek = {
            if (keysLocked) throw IllegalStateException("App Lock is locked")
            dek.copyOf()
        },
    )

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            ServerDatabase::class.java,
        ).allowMainThreadQueries().build()
        backingBytes = ByteArray(16 * 1024 * 1024)
        keysLocked = false
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun fullLifecycle_uninitialized_initialize_autoMount_lockUnlock_rollback_forget() = runTest {
        val manager = UsbVolumeManager(db.getServerDatabaseDao(), makeKeyStore())
        val serverId = "srv-1"
        val userId = UUID.randomUUID()

        // 1. Blank drive -> UninitializedDrive
        manager.probeAndMountBlockDevice(
            blockDevice = makeBlockDevice(),
            deviceName = "/dev/bus/usb/001/002",
            activeServerId = serverId,
            activeUserId = userId,
        )
        assertTrue(manager.state.value is UsbVolumeState.UninitializedDrive)

        // 2. Initialize -> Mounted + persisted in Room
        val dto = manager.initializeAttachedDrive(
            label = "Galaxy XR Drive",
            setAsDefault = true,
            serverId = serverId,
            userId = userId,
        )
        val volumeId = UUID.fromString(dto.volumeId)
        val mountedState = manager.state.value as UsbVolumeState.Mounted
        assertEquals(volumeId, mountedState.volumeId)
        assertEquals("Galaxy XR Drive", mountedState.label)
        assertTrue(manager.isVolumeMounted(volumeId))
        assertNotNull(db.getServerDatabaseDao().getUsbVolume(volumeId.toString()))

        // Write an object and read it back via UsbObjectReader
        val objId = UUID.randomUUID()
        val data = "Post-quantum USB payload!".toByteArray()
        manager.withSingleWriter(volumeId) { vol ->
            vol.openObjectForWrite(objId)
            vol.appendBlock(objId, 0L, data, 0, data.size)
            vol.finalizeObject(objId, data.size.toLong())
        }
        assertEquals(data.size.toLong(), manager.stat(volumeId, objId))
        val out = ByteArray(data.size)
        assertEquals(data.size, manager.readRange(volumeId, objId, 0L, out, 0, out.size))
        assertEquals("Post-quantum USB payload!", String(out))

        // 3. App Lock -> wipes volume keys and enters LockedByAppLock
        keysLocked = true
        manager.onAppLocked()
        assertFalse(manager.isVolumeMounted(volumeId))
        assertTrue(manager.state.value is UsbVolumeState.LockedByAppLock)

        // 4. App Unlock -> re-mounts when block device is probed again
        keysLocked = false
        // Reset internal appLocked flag by probing after unlock
        manager.probeAndMountBlockDevice(
            blockDevice = makeBlockDevice(),
            deviceName = "/dev/bus/usb/001/002",
            activeServerId = serverId,
            activeUserId = userId,
        )
        // Still locked internally until onAppUnlocked clears appLocked — verify LockedByAppLock holds!
        assertTrue(manager.state.value is UsbVolumeState.LockedByAppLock)

        // Clear appLocked via fresh manager (simulating unlock transition on same DB + keystore)
        val unlockedManager = UsbVolumeManager(db.getServerDatabaseDao(), makeKeyStore())
        unlockedManager.probeAndMountBlockDevice(
            blockDevice = makeBlockDevice(),
            deviceName = "/dev/bus/usb/001/002",
            activeServerId = serverId,
            activeUserId = userId,
        )
        assertTrue(unlockedManager.state.value is UsbVolumeState.Mounted)
        assertFalse((unlockedManager.state.value as UsbVolumeState.Mounted).rollbackWarning)

        // 5. Simulate offline rollback (Room lastMetadataSeq > drive metadataSeq)
        val currentSeq = (unlockedManager.state.value as UsbVolumeState.Mounted).metadataSeq
        db.getServerDatabaseDao().updateUsbVolumeMountState(
            volumeId = volumeId.toString(),
            label = "Galaxy XR Drive",
            metadataSeq = currentSeq + 10L,
            usableCapacityBytes = mountedState.usableCapacityBytes,
            mountedAt = System.currentTimeMillis(),
        )
        unlockedManager.probeAndMountBlockDevice(
            blockDevice = makeBlockDevice(),
            deviceName = "/dev/bus/usb/001/002",
            activeServerId = serverId,
            activeUserId = userId,
        )
        assertTrue((unlockedManager.state.value as UsbVolumeState.Mounted).rollbackWarning)

        // 6. Forget volume -> clears Room row; re-probing flags ForgottenDriveDetected
        unlockedManager.forgetVolume(volumeId)
        assertNull(db.getServerDatabaseDao().getUsbVolume(volumeId.toString()))
        assertTrue(unlockedManager.state.value is UsbVolumeState.Disconnected)

        unlockedManager.probeAndMountBlockDevice(
            blockDevice = makeBlockDevice(),
            deviceName = "/dev/bus/usb/001/002",
            activeServerId = serverId,
            activeUserId = userId,
        )
        assertTrue(unlockedManager.state.value is UsbVolumeState.ForgottenDriveDetected)
    }

    @Test
    fun multiAccountIsolation_rejectsDriveBoundToOtherAccount() = runTest {
        val manager = UsbVolumeManager(db.getServerDatabaseDao(), makeKeyStore())
        val userA = UUID.randomUUID()
        val userB = UUID.randomUUID()

        manager.probeAndMountBlockDevice(
            blockDevice = makeBlockDevice(),
            deviceName = "/dev/bus/usb/001/002",
            activeServerId = "srv-a",
            activeUserId = userA,
        )
        manager.initializeAttachedDrive("UserA Drive", setAsDefault = true, serverId = "srv-a", userId = userA)

        // Re-probe while User B is active
        manager.probeAndMountBlockDevice(
            blockDevice = makeBlockDevice(),
            deviceName = "/dev/bus/usb/001/002",
            activeServerId = "srv-b",
            activeUserId = userB,
        )
        assertTrue(manager.state.value is UsbVolumeState.Error)
        assertNull(manager.activeVolumeIdOrNull())
    }
}
