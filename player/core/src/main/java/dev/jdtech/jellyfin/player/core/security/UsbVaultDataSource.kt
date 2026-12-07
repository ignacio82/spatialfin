package dev.jdtech.jellyfin.player.core.security

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import dev.jdtech.jellyfin.usb.UsbDetachedIOException
import dev.jdtech.jellyfin.usb.UsbObjectReader
import dev.jdtech.jellyfin.usb.UsbVolumeLockedIOException
import dev.jdtech.jellyfin.usb.UsbVolumeUri
import java.io.IOException
import java.util.UUID

/**
 * Media3 [BaseDataSource] reading decrypted media ranges from an active post-quantum encrypted
 * USB slab volume via [UsbObjectReader] (in-process on main-process players, or via
 * `XrPlayerSessionService` SharedMemory IPC on `:xrplayer`).
 *
 * Maintains a 512 KiB local sequential read-ahead buffer to amortize JNI/IPC and USB BOT
 * round-trips while keeping plaintext strictly in RAM and zeroed on [close].
 */
class UsbVaultDataSource(
    private val reader: UsbObjectReader,
    transferListener: TransferListener? = null,
) : BaseDataSource(/* isNetwork = */ false) {

    init {
        transferListener?.let { addTransferListener(it) }
    }

    private var uri: Uri? = null
    private var volumeId: UUID? = null
    private var objectId: UUID? = null
    private var logicalPosition: Long = 0L
    private var bytesRemaining: Long = 0L
    private var opened: Boolean = false

    private var localBuf: ByteArray? = null
    private var bufStartPos: Long = -1L
    private var bufValidLen: Int = 0

    override fun open(dataSpec: DataSpec): Long {
        val rawUri = dataSpec.uri.toString()
        val ref = UsbVolumeUri.parse(rawUri)
            ?: throw IOException("Invalid spatialfin-usb URI: $rawUri")
        if (ref.isInProgress) {
            throw IOException("Cannot play incomplete USB download: $rawUri")
        }
        if (!reader.isVolumeMounted(ref.volumeId)) {
            throw UsbDetachedIOException("USB volume ${ref.volumeId} is not mounted")
        }

        transferInitializing(dataSpec)
        val totalSize = reader.stat(ref.volumeId, ref.objectId)
        val start = dataSpec.position
        if (start < 0L || start > totalSize) {
            throw IOException("Seek position $start out of bounds for USB object size $totalSize")
        }

        val remaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
            totalSize - start
        } else {
            minOf(dataSpec.length, totalSize - start)
        }

        uri = dataSpec.uri
        volumeId = ref.volumeId
        objectId = ref.objectId
        logicalPosition = start
        bytesRemaining = remaining
        bufStartPos = -1L
        bufValidLen = 0
        if (localBuf == null) {
            localBuf = ByteArray(LOCAL_BUFFER_BYTES)
        }
        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, readLength: Int): Int {
        if (readLength == 0) return 0
        if (bytesRemaining <= 0L) return C.RESULT_END_OF_INPUT
        val volId = volumeId ?: return C.RESULT_END_OF_INPUT
        val objId = objectId ?: return C.RESULT_END_OF_INPUT
        val cache = localBuf ?: return C.RESULT_END_OF_INPUT

        val want = minOf(readLength.toLong(), bytesRemaining).toInt()
        if (bufStartPos < 0L ||
            logicalPosition < bufStartPos ||
            logicalPosition >= bufStartPos + bufValidLen
        ) {
            val fetchLen = minOf(cache.size.toLong(), bytesRemaining).toInt()
            val fetched = try {
                reader.readRange(
                    volumeId = volId,
                    objectId = objId,
                    offset = logicalPosition,
                    dest = cache,
                    destOffset = 0,
                    length = fetchLen,
                )
            } catch (e: UsbDetachedIOException) {
                throw e
            } catch (e: UsbVolumeLockedIOException) {
                throw e
            }
            if (fetched <= 0) return C.RESULT_END_OF_INPUT
            bufStartPos = logicalPosition
            bufValidLen = fetched
        }

        val offsetInBuf = (logicalPosition - bufStartPos).toInt()
        val availableInBuf = bufValidLen - offsetInBuf
        val toCopy = minOf(want, availableInBuf)
        System.arraycopy(cache, offsetInBuf, buffer, offset, toCopy)
        logicalPosition += toCopy
        bytesRemaining -= toCopy
        bytesTransferred(toCopy)
        return toCopy
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        val wasOpened = opened
        opened = false
        uri = null
        volumeId = null
        objectId = null
        logicalPosition = 0L
        bytesRemaining = 0L
        bufStartPos = -1L
        bufValidLen = 0
        localBuf?.fill(0)
        localBuf = null
        if (wasOpened) {
            transferEnded()
        }
    }

    companion object {
        /** 512 KiB sequential read-ahead buffer (matches IPC SharedMemory window). */
        const val LOCAL_BUFFER_BYTES = 512 * 1024
    }
}
