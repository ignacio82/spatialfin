package dev.jdtech.jellyfin.usb

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import dev.jdtech.jellyfin.database.ServerDatabaseDao
import dev.jdtech.jellyfin.downloads.UsbStorageDelegate
import dev.jdtech.jellyfin.models.UsbVolumeDto
import dev.jdtech.jellyfin.usb.crypto.UsbDeviceKeyStore
import dev.jdtech.jellyfin.usb.scsi.RawBlockDevice
import dev.jdtech.jellyfin.usb.scsi.UnsupportedUsbBridgeException
import dev.jdtech.jellyfin.usb.scsi.UsbDeviceDescriptorInfo
import dev.jdtech.jellyfin.usb.scsi.UsbMassStorageTransport
import dev.jdtech.jellyfin.usb.store.SlabObjectEntry
import dev.jdtech.jellyfin.usb.store.UsbSlabVolume
import dev.jdtech.jellyfin.usb.store.UsbSuperblock
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

sealed interface UsbVolumeState {
    data object Disconnected : UsbVolumeState

    data class PermissionRequired(
        val deviceName: String,
        val vendorId: Int,
        val productId: Int,
        val displayName: String,
    ) : UsbVolumeState

    data class UninitializedDrive(
        val deviceName: String,
        val descriptor: UsbDeviceDescriptorInfo,
        val capacityBytes: Long,
    ) : UsbVolumeState

    data class ForgottenDriveDetected(
        val deviceName: String,
        val volumeId: UUID,
        val descriptor: UsbDeviceDescriptorInfo,
        val capacityBytes: Long,
    ) : UsbVolumeState

    data class LockedByAppLock(
        val deviceName: String,
        val volumeId: UUID,
        val label: String?,
    ) : UsbVolumeState

    data class Initializing(
        val deviceName: String,
        val label: String,
    ) : UsbVolumeState

    data class Mounted(
        val deviceName: String,
        val volumeId: UUID,
        val label: String,
        val capacityBytes: Long,
        val usableCapacityBytes: Long,
        val usableFreeBytes: Long,
        val metadataSeq: Long,
        val rollbackWarning: Boolean = false,
    ) : UsbVolumeState

    data class UnsupportedBridge(
        val deviceName: String,
        val reason: String,
    ) : UsbVolumeState

    data class Error(
        val deviceName: String?,
        val message: String,
    ) : UsbVolumeState
}

/**
 * Main-process singleton owning the active mounted [UsbSlabVolume], active reader/writer counts,
 * [UsbObjectReader] direct access, and [UsbStorageDelegate] hooks for [DownloadStorageManager].
 */
class UsbVolumeManager(
    private val database: ServerDatabaseDao,
    private val keyStore: UsbDeviceKeyStore,
) : UsbObjectReader, UsbStorageDelegate {

    private val lifecycleMutex = Mutex()
    private val writerMutex = Mutex()

    private val _state = MutableStateFlow<UsbVolumeState>(UsbVolumeState.Disconnected)
    val state: StateFlow<UsbVolumeState> = _state.asStateFlow()

    private val _detachEvents = MutableSharedFlow<UUID>(extraBufferCapacity = 8)

    private val activeReadersCount = AtomicInteger(0)
    private val _playbackActive = MutableStateFlow(false)
    val playbackActive: StateFlow<Boolean> = _playbackActive.asStateFlow()

    @Volatile
    private var activeVolume: UsbSlabVolume? = null

    @Volatile
    private var activeDeviceName: String? = null

    @Volatile
    private var pendingDevice: UsbDevice? = null

    @Volatile
    private var pendingBlockDevice: RawBlockDevice? = null

    @Volatile
    private var pendingSuperblock: UsbSuperblock? = null

    @Volatile
    private var appLocked: Boolean = false

    fun activeVolumeIdOrNull(): UUID? = activeVolume?.volumeId

    fun activeDeviceNameOrNull(): String? = activeDeviceName ?: pendingDevice?.deviceName

    fun hasActiveReaders(): Boolean = activeReadersCount.get() > 0

    fun acquireReader(): Boolean {
        val vol = activeVolume
        if (vol == null || appLocked) return false
        val count = activeReadersCount.incrementAndGet()
        if (count == 1) {
            _playbackActive.value = true
        }
        return true
    }

    fun releaseReader() {
        val count = activeReadersCount.decrementAndGet().coerceAtLeast(0)
        if (count == 0) {
            activeReadersCount.set(0)
            _playbackActive.value = false
        }
    }

    /** Executes [block] exclusively as the single active USB download writer. */
    suspend fun <T> withSingleWriter(
        volumeId: UUID,
        block: suspend (UsbSlabVolume) -> T,
    ): T = writerMutex.withLock {
        if (appLocked) throw UsbVolumeLockedIOException()
        val vol = activeVolume ?: throw UsbDetachedIOException("USB drive disconnected")
        if (vol.volumeId != volumeId) {
            throw UsbDetachedIOException("Target USB volume $volumeId is not mounted")
        }
        val prevSeq = vol.metadataSeq
        val result = block(vol)
        if (vol.metadataSeq > prevSeq) {
            runCatching {
                database.updateUsbVolumeMountState(
                    volumeId = vol.volumeId.toString(),
                    label = vol.volumeLabel,
                    metadataSeq = vol.metadataSeq,
                    usableCapacityBytes = vol.totalUsableBytes(),
                    mountedAt = System.currentTimeMillis(),
                )
            }
        }
        refreshMountedStateLocked(vol)
        result
    }

    suspend fun usableFreeBytes(volumeId: UUID): Long {
        val vol = activeVolume ?: return 0L
        if (vol.volumeId != volumeId || appLocked) return 0L
        return runCatching { vol.usableFreeBytes() }.getOrDefault(0L)
    }

    /** Called by lifecycle coordinator when a USB device needs user permission first. */
    suspend fun markPermissionRequired(device: UsbDevice) = lifecycleMutex.withLock {
        pendingDevice = device
        activeDeviceName = device.deviceName
        _state.value = UsbVolumeState.PermissionRequired(
            deviceName = device.deviceName,
            vendorId = device.vendorId,
            productId = device.productId,
            displayName = listOfNotNull(device.manufacturerName, device.productName)
                .filter { it.isNotBlank() }
                .joinToString(" ")
                .ifBlank { "USB Storage" },
        )
    }

    /**
     * Probes an attached USB Mass Storage device via [UsbMassStorageTransport] and either:
     * - Mounts it automatically if initialized for this device & registered in Room & unlocked.
     * - Enters [UsbVolumeState.LockedByAppLock] if initialized but App Lock is locked.
     * - Enters [UsbVolumeState.ForgottenDriveDetected] if initialized for this device but forgotten in Room.
     * - Enters [UsbVolumeState.UninitializedDrive] if no valid SpatialFin superblock is present.
     */
    suspend fun probeAndMount(
        usbManager: UsbManager,
        device: UsbDevice,
        activeServerId: String?,
        activeUserId: UUID?,
        onMountedReconcile: suspend (volumeId: UUID, serverId: String?, userId: UUID?) -> Unit = { _, _, _ -> },
    ) {
        val transport = try {
            UsbMassStorageTransport.open(
                usbManager = usbManager,
                device = device,
                onFatalDetach = { onFatalHardwareDetach(device.deviceName) },
            )
        } catch (e: UnsupportedUsbBridgeException) {
            lifecycleMutex.withLock {
                _state.value = UsbVolumeState.UnsupportedBridge(device.deviceName, e.message ?: "Unsupported USB bridge")
            }
            return
        } catch (t: Throwable) {
            Timber.w(t, "UsbVolumeManager: failed opening USB device %s", device.deviceName)
            lifecycleMutex.withLock {
                _state.value = UsbVolumeState.Error(device.deviceName, t.message ?: "Failed to open USB drive")
            }
            return
        }

        val serialHash = runCatching {
            device.serialNumber?.takeIf { it.isNotBlank() }?.let(::sha256Hex)
        }.getOrNull()

        probeAndMountBlockDevice(
            blockDevice = transport,
            deviceName = device.deviceName,
            usbDevice = device,
            serialHash = serialHash,
            activeServerId = activeServerId,
            activeUserId = activeUserId,
            onMountedReconcile = onMountedReconcile,
        )
    }

    internal suspend fun probeAndMountBlockDevice(
        blockDevice: RawBlockDevice,
        deviceName: String,
        usbDevice: UsbDevice? = null,
        serialHash: String? = null,
        activeServerId: String?,
        activeUserId: UUID?,
        onMountedReconcile: suspend (volumeId: UUID, serverId: String?, userId: UUID?) -> Unit = { _, _, _ -> },
    ) = lifecycleMutex.withLock {
        closeActiveAndPendingLocked(syncBeforeClose = false)
        pendingDevice = usbDevice
        pendingBlockDevice = blockDevice
        activeDeviceName = deviceName

        val superblock = try {
            UsbSlabVolume.probeSuperblock(blockDevice)
        } catch (t: Throwable) {
            Timber.w(t, "UsbVolumeManager: superblock probe failed")
            runCatching { blockDevice.close() }
            pendingBlockDevice = null
            _state.value = UsbVolumeState.Error(deviceName, t.message ?: "Failed to read USB drive")
            return@withLock
        }

        if (superblock == null) {
            pendingSuperblock = null
            _state.value = UsbVolumeState.UninitializedDrive(
                deviceName = deviceName,
                descriptor = blockDevice.vendorInfo,
                capacityBytes = blockDevice.capacityBytes,
            )
            return@withLock
        }

        val existingPub = keyStore.getExistingPublicKeysOrNull()
        val matchesThisDevice = existingPub != null &&
            MessageDigest.isEqual(existingPub.fingerprint(), superblock.deviceKeyFingerprint)
        if (!matchesThisDevice) {
            pendingSuperblock = null
            _state.value = UsbVolumeState.UninitializedDrive(
                deviceName = deviceName,
                descriptor = blockDevice.vendorInfo,
                capacityBytes = blockDevice.capacityBytes,
            )
            return@withLock
        }

        val volumeRow = database.getUsbVolume(superblock.volumeId.toString())
        if (volumeRow == null) {
            pendingSuperblock = superblock
            _state.value = UsbVolumeState.ForgottenDriveDetected(
                deviceName = deviceName,
                volumeId = superblock.volumeId,
                descriptor = blockDevice.vendorInfo,
                capacityBytes = blockDevice.capacityBytes,
            )
            return@withLock
        }

        // Enforce multi-user / multi-server isolation
        if (activeServerId != null && activeUserId != null &&
            (volumeRow.serverId != activeServerId || volumeRow.userId != activeUserId.toString())
        ) {
            Timber.i("UsbVolumeManager: USB volume %s belongs to another account; staying unmounted", superblock.volumeId)
            runCatching { blockDevice.close() }
            pendingBlockDevice = null
            _state.value = UsbVolumeState.Error(deviceName, "USB drive belongs to another Jellyfin account on this device")
            return@withLock
        }

        if (appLocked) {
            pendingSuperblock = superblock
            _state.value = UsbVolumeState.LockedByAppLock(
                deviceName = deviceName,
                volumeId = superblock.volumeId,
                label = volumeRow.label,
            )
            return@withLock
        }

        mountPreparedVolumeLocked(
            blockDevice = blockDevice,
            deviceName = deviceName,
            volumeRow = volumeRow,
            serialHash = serialHash,
            activeServerId = activeServerId,
            activeUserId = activeUserId,
            onMountedReconcile = onMountedReconcile,
        )
    }

    /**
     * Destructively initializes the currently attached uninitialized (or forgotten) drive
     * as a SpatialFin post-quantum encrypted 4 MiB fixed-slab volume.
     */
    suspend fun initializeAttachedDrive(
        label: String,
        setAsDefault: Boolean,
        serverId: String,
        userId: UUID,
    ): UsbVolumeDto = lifecycleMutex.withLock {
        if (appLocked) throw UsbVolumeLockedIOException()
        val dev = pendingBlockDevice
            ?: throw UsbDetachedIOException("No uninitialized USB drive is currently attached")
        val devName = activeDeviceName ?: "usb"
        val cleanLabel = label.trim().ifBlank { "SpatialFin USB" }
        _state.value = UsbVolumeState.Initializing(devName, cleanLabel)

        val formatted = try {
            UsbSlabVolume.format(dev, label = cleanLabel, keyStore = keyStore)
        } catch (t: Throwable) {
            _state.value = UsbVolumeState.Error(devName, t.message ?: "USB initialization failed")
            throw t
        }

        val now = System.currentTimeMillis()
        val serialHash = runCatching {
            pendingDevice?.serialNumber?.takeIf { it.isNotBlank() }?.let(::sha256Hex)
        }.getOrNull()
        val dto = UsbVolumeDto(
            volumeId = formatted.volumeId.toString(),
            serverId = serverId,
            userId = userId.toString(),
            label = cleanLabel,
            usbVendorId = dev.vendorInfo.vendorId,
            usbProductId = dev.vendorInfo.productId,
            usbSerialHash = serialHash,
            capacityBytes = dev.capacityBytes,
            usableCapacityBytes = formatted.totalUsableBytes(),
            lastMetadataSeq = formatted.metadataSeq,
            lastMountedAt = now,
            createdAt = now,
            isDefaultTarget = setAsDefault,
        )
        database.insertUsbVolume(dto)
        if (setAsDefault) {
            database.setDefaultUsbVolume(dto.volumeId)
        }

        activeVolume = formatted
        pendingBlockDevice = null
        pendingSuperblock = null
        refreshMountedStateLocked(formatted, rollbackWarning = false)
        dto
    }

    /** Called when App Lock transitions to LOCKED: zeroes keys and blocks all USB reads immediately. */
    suspend fun onAppLocked() = lifecycleMutex.withLock {
        appLocked = true
        val vol = activeVolume
        if (vol != null) {
            val volId = vol.volumeId
            val label = vol.volumeLabel
            val devName = activeDeviceName ?: "usb"
            vol.closeAndWipe(syncBeforeClose = true)
            activeVolume = null
            _detachEvents.tryEmit(volId)
            _state.value = UsbVolumeState.LockedByAppLock(devName, volId, label)
        }
    }

    /** Called when App Lock transitions to UNLOCKED; triggers re-mount if a locked drive is still attached. */
    suspend fun onAppUnlocked(
        usbManager: UsbManager,
        activeServerId: String?,
        activeUserId: UUID?,
        onMountedReconcile: suspend (UUID, String?, UUID?) -> Unit = { _, _, _ -> },
    ) {
        val deviceToRemount = lifecycleMutex.withLock {
            appLocked = false
            val current = _state.value
            if (current is UsbVolumeState.LockedByAppLock) pendingDevice else null
        }
        if (deviceToRemount != null && usbManager.hasPermission(deviceToRemount)) {
            probeAndMount(usbManager, deviceToRemount, activeServerId, activeUserId, onMountedReconcile)
        }
    }

    /** Gracefully flushes pending cache, zeroes keys, releases the USB interface, and marks disconnected. */
    suspend fun safeEject() = lifecycleMutex.withLock {
        val volId = activeVolume?.volumeId
        closeActiveAndPendingLocked(syncBeforeClose = true)
        pendingDevice = null
        activeDeviceName = null
        _state.value = UsbVolumeState.Disconnected
        if (volId != null) {
            _detachEvents.tryEmit(volId)
        }
    }

    /**
     * Forgets a registered USB drive in Room (removing its volume record, USB download tasks,
     * and USB sources) and unmounts it if currently active. Re-plugging the drive will surface
     * [UsbVolumeState.ForgottenDriveDetected].
     */
    suspend fun forgetVolume(volumeId: UUID) = lifecycleMutex.withLock {
        val isActive = activeVolume?.volumeId == volumeId
        if (isActive) {
            closeActiveAndPendingLocked(syncBeforeClose = true)
            pendingDevice = null
            activeDeviceName = null
            _state.value = UsbVolumeState.Disconnected
        }
        database.deleteDownloadTasksByStorageVolume(volumeId.toString())
        database.deleteSourcesByStorageVolume(volumeId.toString())
        database.deleteUsbVolume(volumeId.toString())
        if (isActive) {
            _detachEvents.tryEmit(volumeId)
        }
    }

    /** Sets [volumeId] (or onboard storage when `null`) as the default download target. */
    fun setDefaultTargetVolume(volumeId: UUID?) {
        database.setDefaultUsbVolume(volumeId?.toString())
    }

    /** Called when Android reports `ACTION_USB_DEVICE_DETACHED` for [deviceName]. */
    suspend fun onDeviceDetached(deviceName: String) = lifecycleMutex.withLock {
        if (activeDeviceName != null && activeDeviceName != deviceName) return@withLock
        val volId = activeVolume?.volumeId
        closeActiveAndPendingLocked(syncBeforeClose = false)
        pendingDevice = null
        activeDeviceName = null
        _state.value = UsbVolumeState.Disconnected
        if (volId != null) {
            _detachEvents.tryEmit(volId)
        }
    }

    /** Synchronous emergency detach + key wipe invoked by `PreWipeHook` during App Lock wipe. */
    fun lockAndDetachImmediate() {
        appLocked = true
        val vol = activeVolume
        activeVolume = null
        vol?.emergencyWipeAndClose()
        runCatching { pendingBlockDevice?.close() }
        pendingBlockDevice = null
        pendingSuperblock = null
        pendingDevice = null
        activeDeviceName = null
        _state.value = UsbVolumeState.Disconnected
        vol?.volumeId?.let { _detachEvents.tryEmit(it) }
    }

    /**
     * Invoked during biometric DEK rotation (`EncryptedDownloadsPurgeHook`): because USB PQ private
     * keys are wrapped by [ContentKeyManager]'s DEK, rotating DEK renders existing USB volumes
     * undecryptable, so we detach, destroy the stale key file, and remove USB Room metadata.
     */
    suspend fun purgeAllForDekRotation() {
        lockAndDetachImmediate()
        keyStore.destroyDeviceKeys()
        for (vol in database.getAllUsbVolumes()) {
            database.deleteDownloadTasksByStorageVolume(vol.volumeId)
            database.deleteSourcesByStorageVolume(vol.volumeId)
        }
        database.deleteAllUsbVolumes()
    }

    private fun onFatalHardwareDetach(deviceName: String) {
        val vol = activeVolume
        if (activeDeviceName != null && activeDeviceName != deviceName) return
        activeVolume = null
        vol?.emergencyWipeAndClose()
        runCatching { pendingBlockDevice?.close() }
        pendingBlockDevice = null
        pendingSuperblock = null
        pendingDevice = null
        activeDeviceName = null
        _state.value = UsbVolumeState.Disconnected
        vol?.volumeId?.let { _detachEvents.tryEmit(it) }
    }

    private suspend fun mountPreparedVolumeLocked(
        blockDevice: RawBlockDevice,
        deviceName: String,
        volumeRow: UsbVolumeDto,
        serialHash: String?,
        activeServerId: String?,
        activeUserId: UUID?,
        onMountedReconcile: suspend (UUID, String?, UUID?) -> Unit,
    ) {
        val mounted = try {
            UsbSlabVolume.mount(blockDevice, keyStore)
        } catch (t: Throwable) {
            Timber.w(t, "UsbVolumeManager: failed mounting USB volume %s", volumeRow.volumeId)
            runCatching { blockDevice.close() }
            pendingBlockDevice = null
            _state.value = UsbVolumeState.Error(deviceName, t.message ?: "Failed to unlock USB drive")
            return
        }

        if (mounted == null) {
            _state.value = UsbVolumeState.LockedByAppLock(
                deviceName = deviceName,
                volumeId = UUID.fromString(volumeRow.volumeId),
                label = volumeRow.label,
            )
            return
        }

        val rollbackDetected = mounted.metadataSeq < volumeRow.lastMetadataSeq
        if (rollbackDetected) {
            Timber.w(
                "UsbVolumeManager: offline metadata rollback detected on %s (drive=%d < room=%d)",
                mounted.volumeId,
                mounted.metadataSeq,
                volumeRow.lastMetadataSeq,
            )
        }

        activeVolume = mounted
        pendingBlockDevice = null
        pendingSuperblock = null

        val now = System.currentTimeMillis()
        database.updateUsbVolumeMountState(
            volumeId = mounted.volumeId.toString(),
            label = mounted.volumeLabel,
            metadataSeq = maxOf(mounted.metadataSeq, volumeRow.lastMetadataSeq),
            usableCapacityBytes = mounted.totalUsableBytes(),
            mountedAt = now,
        )
        refreshMountedStateLocked(mounted, rollbackWarning = rollbackDetected)

        // Run Room-authoritative mount reconciliation outside lock via callback?
        // Safe to run here since DownloadStorageManager only queries Room + deleteObjects on activeVolume.
        runCatching { onMountedReconcile(mounted.volumeId, activeServerId, activeUserId) }
            .onFailure { Timber.w(it, "UsbVolumeManager: mount reconciliation failed for %s", mounted.volumeId) }
        refreshMountedStateLocked(mounted, rollbackWarning = rollbackDetected)
    }

    private suspend fun refreshMountedStateLocked(vol: UsbSlabVolume, rollbackWarning: Boolean = false) {
        val free = runCatching { vol.usableFreeBytes() }.getOrDefault(0L)
        val prevRollback = (_state.value as? UsbVolumeState.Mounted)?.rollbackWarning ?: false
        _state.value = UsbVolumeState.Mounted(
            deviceName = activeDeviceName ?: "usb",
            volumeId = vol.volumeId,
            label = vol.volumeLabel,
            capacityBytes = vol.totalUsableBytes(),
            usableCapacityBytes = vol.totalUsableBytes(),
            usableFreeBytes = free,
            metadataSeq = vol.metadataSeq,
            rollbackWarning = rollbackWarning || prevRollback,
        )
    }

    private suspend fun closeActiveAndPendingLocked(syncBeforeClose: Boolean) {
        activeVolume?.closeAndWipe(syncBeforeClose = syncBeforeClose)
        activeVolume = null
        runCatching { pendingBlockDevice?.close() }
        pendingBlockDevice = null
        pendingSuperblock = null
    }

    // --- UsbObjectReader (Direct in-process implementation for main-process players) ---

    override fun isVolumeMounted(volumeId: UUID): Boolean {
        if (appLocked) return false
        return activeVolume?.volumeId == volumeId
    }

    override fun stat(volumeId: UUID, objectId: UUID): Long {
        if (appLocked) throw UsbVolumeLockedIOException()
        val vol = activeVolume ?: throw UsbDetachedIOException()
        if (vol.volumeId != volumeId) throw UsbDetachedIOException()
        val entry = runBlocking { vol.getObject(objectId) }
            ?: throw IOException("USB object $objectId not found")
        return entry.logicalSizeBytes
    }

    override fun readRange(
        volumeId: UUID,
        objectId: UUID,
        offset: Long,
        dest: ByteArray,
        destOffset: Int,
        length: Int,
    ): Int {
        if (appLocked) throw UsbVolumeLockedIOException()
        val vol = activeVolume ?: throw UsbDetachedIOException()
        if (vol.volumeId != volumeId) throw UsbDetachedIOException()
        if (!acquireReader()) throw UsbVolumeLockedIOException()
        return try {
            runBlocking { vol.readObjectRange(objectId, offset, dest, destOffset, length) }
        } catch (e: IOException) {
            if (activeVolume == null) throw UsbDetachedIOException(cause = e)
            if (appLocked) throw UsbVolumeLockedIOException(cause = e)
            throw e
        } finally {
            releaseReader()
        }
    }

    override fun observeDetachEvents(): Flow<UUID> = _detachEvents.asSharedFlow()

    // --- UsbStorageDelegate (for DownloadStorageManager in :data) ---

    override suspend fun listMountedObjectIds(volumeId: UUID): Set<UUID>? {
        if (appLocked) return null
        val vol = activeVolume ?: return null
        if (vol.volumeId != volumeId) return null
        return vol.listObjects().mapTo(LinkedHashSet()) { it.objectId }
    }

    override suspend fun deleteObjects(volumeId: UUID, objectIds: Collection<UUID>): Int {
        if (appLocked) return 0
        val vol = activeVolume ?: return 0
        if (vol.volumeId != volumeId) return 0
        val deleted = vol.deleteObjects(objectIds)
        if (deleted > 0) {
            database.updateUsbVolumeMountState(
                volumeId = vol.volumeId.toString(),
                label = vol.volumeLabel,
                metadataSeq = vol.metadataSeq,
                usableCapacityBytes = vol.totalUsableBytes(),
                mountedAt = System.currentTimeMillis(),
            )
            refreshMountedStateLocked(vol)
        }
        return deleted
    }

    suspend fun getObjectEntry(volumeId: UUID, objectId: UUID): SlabObjectEntry? {
        if (appLocked) return null
        val vol = activeVolume ?: return null
        if (vol.volumeId != volumeId) return null
        return vol.getObject(objectId)
    }

    companion object {
        private fun sha256Hex(input: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(input.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}
