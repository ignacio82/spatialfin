package dev.jdtech.jellyfin.usb

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.RemoteException
import android.os.SharedMemory
import dev.jdtech.jellyfin.usb.scsi.UsbMassStorageTransport
import dev.spatialfin.unified.applock.AppLockManager
import dev.spatialfin.unified.applock.AppLockObserver
import java.io.IOException
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/** Wire constants shared between [XrPlayerSessionService] (main process) and [IpcUsbObjectReader] (`:xrplayer`). */
object UsbVolumeIpcContract {
    const val DESCRIPTOR_USB_READER = "dev.jdtech.jellyfin.usb.IUsbObjectReader"

    const val TX_USB_IS_MOUNTED = IBinder.FIRST_CALL_TRANSACTION + 0
    const val TX_USB_OPEN = IBinder.FIRST_CALL_TRANSACTION + 1
    const val TX_USB_READ_RANGE = IBinder.FIRST_CALL_TRANSACTION + 2
    const val TX_USB_CLOSE = IBinder.FIRST_CALL_TRANSACTION + 3

    const val ERR_OK = 0
    const val ERR_EOF = -1
    const val ERR_USB_DETACHED = -2
    const val ERR_APP_LOCKED = -3
    const val ERR_INVALID_HANDLE = -4
    const val ERR_IO_TIMEOUT = -5
    const val ERR_IO_GENERIC = -6

    /** Per-handle 512 KiB SharedMemory buffer (bypasses Binder's 1 MiB transaction limit). */
    const val IPC_WINDOW_BYTES = 512 * 1024
    const val READ_TIMEOUT_MS = UsbMassStorageTransport.IO_TIMEOUT_MS.toLong()
}

/**
 * Main-process scoped [Binder] handed out by `XrPlayerSessionService` (`TX_GET_USB_READER_BINDER`)
 * for a registered `:xrplayer` `clientToken`.
 *
 * Enforces `Binder.getCallingUid() == Process.myUid()` and unlocked [AppLockObserver] on every call.
 * Closing or death-recipient cleanup zeroes all 512 KiB [SharedMemory] mappings and releases readers.
 */
class UsbReaderBinderSession(
    private val usbVolumeManager: UsbVolumeManager,
    private val appLockObserver: AppLockObserver,
    private val isClientTokenActive: () -> Boolean,
) : Binder() {

    private data class OpenHandle(
        val handleId: Int,
        val volumeId: UUID,
        val objectId: UUID,
        val logicalSizeBytes: Long,
        val sharedMemory: SharedMemory,
        val mapped: ByteBuffer,
        val lock: Any = Any(),
        @Volatile var closed: Boolean = false,
    )

    private val nextHandleId = AtomicInteger(1)
    private val handles = ConcurrentHashMap<Int, OpenHandle>()

    /** Immediately zeroes all SharedMemory mappings, closes handles, and decrements active readers. */
    fun closeAllHandles() {
        val snapshot = handles.values.toList()
        handles.clear()
        for (handle in snapshot) {
            closeSingleHandle(handle)
        }
    }

    private fun closeSingleHandle(handle: OpenHandle) {
        synchronized(handle.lock) {
            if (handle.closed) return
            handle.closed = true
            runCatching {
                val dup = handle.mapped.duplicate()
                dup.clear()
                val zeros = ByteArray(4096)
                while (dup.hasRemaining()) {
                    val n = minOf(zeros.size, dup.remaining())
                    dup.put(zeros, 0, n)
                }
            }
            runCatching { SharedMemory.unmap(handle.mapped) }
            runCatching { handle.sharedMemory.close() }
            usbVolumeManager.releaseReader()
        }
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == INTERFACE_TRANSACTION) {
            reply?.writeString(UsbVolumeIpcContract.DESCRIPTOR_USB_READER)
            return true
        }
        if (Binder.getCallingUid() != Process.myUid()) {
            throw SecurityException("UsbReaderBinderSession rejects cross-UID caller")
        }
        return when (code) {
            UsbVolumeIpcContract.TX_USB_IS_MOUNTED -> {
                data.enforceInterface(UsbVolumeIpcContract.DESCRIPTOR_USB_READER)
                val volStr = data.readString().orEmpty()
                val volId = runCatching { UUID.fromString(volStr) }.getOrNull()
                val mounted = isClientTokenActive() &&
                    appLockObserver.lockState.value != AppLockManager.LockState.LOCKED &&
                    volId != null &&
                    usbVolumeManager.isVolumeMounted(volId)
                reply?.writeNoException()
                reply?.writeInt(if (mounted) 1 else 0)
                true
            }
            UsbVolumeIpcContract.TX_USB_OPEN -> {
                data.enforceInterface(UsbVolumeIpcContract.DESCRIPTOR_USB_READER)
                val volStr = data.readString().orEmpty()
                val objStr = data.readString().orEmpty()
                reply?.writeNoException()
                if (!isClientTokenActive() || appLockObserver.lockState.value == AppLockManager.LockState.LOCKED) {
                    reply?.writeInt(UsbVolumeIpcContract.ERR_APP_LOCKED)
                    return true
                }
                val volId = runCatching { UUID.fromString(volStr) }.getOrNull()
                val objId = runCatching { UUID.fromString(objStr) }.getOrNull()
                if (volId == null || objId == null || !usbVolumeManager.isVolumeMounted(volId)) {
                    reply?.writeInt(UsbVolumeIpcContract.ERR_USB_DETACHED)
                    return true
                }
                val size = try {
                    usbVolumeManager.stat(volId, objId)
                } catch (_: UsbVolumeLockedIOException) {
                    reply?.writeInt(UsbVolumeIpcContract.ERR_APP_LOCKED)
                    return true
                } catch (_: UsbDetachedIOException) {
                    reply?.writeInt(UsbVolumeIpcContract.ERR_USB_DETACHED)
                    return true
                } catch (_: Throwable) {
                    reply?.writeInt(UsbVolumeIpcContract.ERR_IO_GENERIC)
                    return true
                }

                if (!usbVolumeManager.acquireReader()) {
                    reply?.writeInt(UsbVolumeIpcContract.ERR_APP_LOCKED)
                    return true
                }
                val handleId = nextHandleId.getAndIncrement()
                val shm = SharedMemory.create("sf_usb_$handleId", UsbVolumeIpcContract.IPC_WINDOW_BYTES)
                val mapped = shm.mapReadWrite()
                handles[handleId] = OpenHandle(handleId, volId, objId, size, shm, mapped)

                reply?.writeInt(UsbVolumeIpcContract.ERR_OK)
                reply?.writeInt(handleId)
                reply?.writeLong(size)
                reply?.writeParcelable(shm, 0)
                true
            }
            UsbVolumeIpcContract.TX_USB_READ_RANGE -> {
                data.enforceInterface(UsbVolumeIpcContract.DESCRIPTOR_USB_READER)
                val handleId = data.readInt()
                val fileOffset = data.readLong()
                val requestedLen = data.readInt().coerceIn(0, UsbVolumeIpcContract.IPC_WINDOW_BYTES)
                reply?.writeNoException()
                if (!isClientTokenActive() || appLockObserver.lockState.value == AppLockManager.LockState.LOCKED) {
                    reply?.writeInt(UsbVolumeIpcContract.ERR_APP_LOCKED)
                    return true
                }
                val handle = handles[handleId]
                if (handle == null) {
                    reply?.writeInt(UsbVolumeIpcContract.ERR_INVALID_HANDLE)
                    return true
                }
                synchronized(handle.lock) {
                    if (handle.closed) {
                        reply?.writeInt(UsbVolumeIpcContract.ERR_USB_DETACHED)
                        return true
                    }
                    val scratch = ByteArray(requestedLen)
                    val resultCodeAndBytes: Pair<Int, Int> = try {
                        val read = runBlocking {
                            withTimeoutOrNull(UsbVolumeIpcContract.READ_TIMEOUT_MS) {
                                // Direct volume read without double-counting acquireReader (already held by handle).
                                val entry = usbVolumeManager.getObjectEntry(handle.volumeId, handle.objectId)
                                if (entry == null) -2
                                else usbVolumeManager.readRange(
                                    handle.volumeId,
                                    handle.objectId,
                                    fileOffset,
                                    scratch,
                                    0,
                                    requestedLen,
                                )
                            }
                        }
                        when {
                            read == null -> UsbVolumeIpcContract.ERR_IO_TIMEOUT to 0
                            read == -2 -> UsbVolumeIpcContract.ERR_USB_DETACHED to 0
                            read < 0 -> UsbVolumeIpcContract.ERR_EOF to 0
                            else -> {
                                val dup = handle.mapped.duplicate()
                                dup.clear()
                                dup.put(scratch, 0, read)
                                UsbVolumeIpcContract.ERR_OK to read
                            }
                        }
                    } catch (_: UsbVolumeLockedIOException) {
                        UsbVolumeIpcContract.ERR_APP_LOCKED to 0
                    } catch (_: UsbDetachedIOException) {
                        UsbVolumeIpcContract.ERR_USB_DETACHED to 0
                    } catch (t: Throwable) {
                        Timber.w(t, "UsbReaderBinderSession: readRange failed")
                        UsbVolumeIpcContract.ERR_IO_GENERIC to 0
                    } finally {
                        scratch.fill(0)
                    }
                    reply?.writeInt(resultCodeAndBytes.first)
                    if (resultCodeAndBytes.first == UsbVolumeIpcContract.ERR_OK) {
                        reply?.writeInt(resultCodeAndBytes.second)
                    }
                }
                true
            }
            UsbVolumeIpcContract.TX_USB_CLOSE -> {
                data.enforceInterface(UsbVolumeIpcContract.DESCRIPTOR_USB_READER)
                val handleId = data.readInt()
                handles.remove(handleId)?.let(::closeSingleHandle)
                reply?.writeNoException()
                reply?.writeInt(UsbVolumeIpcContract.ERR_OK)
                true
            }
            else -> super.onTransact(code, data, reply, flags)
        }
    }
}

/**
 * `:xrplayer`-process implementation of [UsbObjectReader] communicating with the main process
 * through `XrPlayerSessionService`'s scoped [UsbReaderBinderSession] and 512 KiB [SharedMemory].
 */
class IpcUsbObjectReader : UsbObjectReader {

    private data class ClientHandle(
        val handleId: Int,
        val volumeId: UUID,
        val objectId: UUID,
        val logicalSizeBytes: Long,
        val sharedMemory: SharedMemory,
        val mapped: ByteBuffer,
    )

    private val lock = Any()
    @Volatile private var remoteBinder: IBinder? = null
    private val openHandles = LinkedHashMap<Pair<UUID, UUID>, ClientHandle>()
    private val _detachEvents = MutableSharedFlow<UUID>(extraBufferCapacity = 8)

    fun attachRemoteBinder(binder: IBinder?) = synchronized(lock) {
        if (remoteBinder !== binder) {
            closeAllLocalHandlesLocked()
            remoteBinder = binder
        }
    }

    fun notifyDetachedFromMain(volumeId: UUID) {
        synchronized(lock) {
            closeAllLocalHandlesLocked()
        }
        _detachEvents.tryEmit(volumeId)
    }

    fun closeAllLocalHandles() = synchronized(lock) {
        closeAllLocalHandlesLocked()
    }

    private fun closeAllLocalHandlesLocked() {
        val binder = remoteBinder
        for (h in openHandles.values) {
            if (binder != null) {
                runCatching { sendClose(binder, h.handleId) }
            }
            runCatching { SharedMemory.unmap(h.mapped) }
            runCatching { h.sharedMemory.close() }
        }
        openHandles.clear()
    }

    override fun isVolumeMounted(volumeId: UUID): Boolean {
        val binder = remoteBinder ?: return false
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(UsbVolumeIpcContract.DESCRIPTOR_USB_READER)
            data.writeString(volumeId.toString())
            binder.transact(UsbVolumeIpcContract.TX_USB_IS_MOUNTED, data, reply, 0)
            reply.readException()
            reply.readInt() != 0
        } catch (_: Throwable) {
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    override fun stat(volumeId: UUID, objectId: UUID): Long = synchronized(lock) {
        val handle = getOrOpenHandleLocked(volumeId, objectId)
        handle.logicalSizeBytes
    }

    override fun readRange(
        volumeId: UUID,
        objectId: UUID,
        offset: Long,
        dest: ByteArray,
        destOffset: Int,
        length: Int,
    ): Int = synchronized(lock) {
        if (length == 0) return 0
        val binder = remoteBinder ?: throw UsbDetachedIOException("USB bridge not connected")
        val handle = getOrOpenHandleLocked(volumeId, objectId)
        val want = minOf(length, UsbVolumeIpcContract.IPC_WINDOW_BYTES)
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(UsbVolumeIpcContract.DESCRIPTOR_USB_READER)
            data.writeInt(handle.handleId)
            data.writeLong(offset)
            data.writeInt(want)
            binder.transact(UsbVolumeIpcContract.TX_USB_READ_RANGE, data, reply, 0)
            reply.readException()
            val status = reply.readInt()
            when (status) {
                UsbVolumeIpcContract.ERR_OK -> {
                    val bytesRead = reply.readInt()
                    val dup = handle.mapped.duplicate()
                    dup.clear()
                    dup.get(dest, destOffset, bytesRead)
                    bytesRead
                }
                UsbVolumeIpcContract.ERR_EOF -> -1
                UsbVolumeIpcContract.ERR_APP_LOCKED -> throw UsbVolumeLockedIOException()
                UsbVolumeIpcContract.ERR_USB_DETACHED, UsbVolumeIpcContract.ERR_INVALID_HANDLE -> {
                    closeAllLocalHandlesLocked()
                    throw UsbDetachedIOException()
                }
                UsbVolumeIpcContract.ERR_IO_TIMEOUT -> throw IOException("USB read timed out")
                else -> throw IOException("USB IPC read error ($status)")
            }
        } catch (e: RemoteException) {
            closeAllLocalHandlesLocked()
            throw UsbDetachedIOException("USB bridge disconnected", e)
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    override fun observeDetachEvents(): Flow<UUID> = _detachEvents.asSharedFlow()

    private fun getOrOpenHandleLocked(volumeId: UUID, objectId: UUID): ClientHandle {
        val key = volumeId to objectId
        openHandles[key]?.let { return it }
        val binder = remoteBinder ?: throw UsbDetachedIOException("USB bridge not connected")
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(UsbVolumeIpcContract.DESCRIPTOR_USB_READER)
            data.writeString(volumeId.toString())
            data.writeString(objectId.toString())
            binder.transact(UsbVolumeIpcContract.TX_USB_OPEN, data, reply, 0)
            reply.readException()
            val status = reply.readInt()
            when (status) {
                UsbVolumeIpcContract.ERR_OK -> {
                    val handleId = reply.readInt()
                    val size = reply.readLong()
                    @Suppress("DEPRECATION")
                    val shm = reply.readParcelable<SharedMemory>(SharedMemory::class.java.classLoader)
                        ?: throw IOException("Missing SharedMemory in TX_USB_OPEN reply")
                    val mapped = shm.mapReadOnly()
                    return ClientHandle(handleId, volumeId, objectId, size, shm, mapped).also {
                        openHandles[key] = it
                    }
                }
                UsbVolumeIpcContract.ERR_APP_LOCKED -> throw UsbVolumeLockedIOException()
                UsbVolumeIpcContract.ERR_USB_DETACHED -> throw UsbDetachedIOException()
                else -> throw IOException("USB IPC open failed ($status)")
            }
        } catch (e: RemoteException) {
            throw UsbDetachedIOException("USB bridge disconnected", e)
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun sendClose(binder: IBinder, handleId: Int) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(UsbVolumeIpcContract.DESCRIPTOR_USB_READER)
            data.writeInt(handleId)
            binder.transact(UsbVolumeIpcContract.TX_USB_CLOSE, data, reply, 0)
            reply.readException()
        } finally {
            data.recycle()
            reply.recycle()
        }
    }
}
