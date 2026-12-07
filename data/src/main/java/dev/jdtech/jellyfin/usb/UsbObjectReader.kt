package dev.jdtech.jellyfin.usb

import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.flow.Flow

/** Thrown by [UsbObjectReader] / Media3 DataSource when the USB drive detaches mid-read. */
class UsbDetachedIOException(
    message: String = "USB drive disconnected",
    cause: Throwable? = null,
) : IOException(message, cause)

/** Thrown by [UsbObjectReader] / Media3 DataSource when SpatialFin App Lock is active. */
class UsbVolumeLockedIOException(
    message: String = "Unlock SpatialFin to continue playback",
    cause: Throwable? = null,
) : IOException(message, cause)

/**
 * Cross-module abstraction for reading decrypted objects from a mounted SpatialFin USB volume.
 *
 * Lives in `:data` so `:player:core` and `:player:local` can consume it without depending on `:core`.
 * - In the main process (`Beam`, `TV`, `Multitask`), bound to `DirectUsbObjectReader`.
 * - In `:xrplayer`, bound to `IpcUsbObjectReader` over `XrPlayerSessionService`.
 */
interface UsbObjectReader {
    /** Returns true if [volumeId] is currently mounted, unlocked, and readable. */
    fun isVolumeMounted(volumeId: UUID): Boolean

    /** Returns the logical plaintext byte size of [objectId] on [volumeId], or throws if absent/detached/locked. */
    @Throws(IOException::class)
    fun stat(volumeId: UUID, objectId: UUID): Long

    /**
     * Reads up to [length] decrypted bytes from [objectId] starting at [offset] into [dest] at [destOffset].
     * Returns the number of bytes read, or `-1` on EOF.
     */
    @Throws(IOException::class)
    fun readRange(
        volumeId: UUID,
        objectId: UUID,
        offset: Long,
        dest: ByteArray,
        destOffset: Int,
        length: Int,
    ): Int

    /** Emits the detached or locked [UUID] whenever an active USB volume becomes unavailable. */
    fun observeDetachEvents(): Flow<UUID>
}
