package dev.jdtech.jellyfin.work

import dev.jdtech.jellyfin.usb.store.SlabFormatModels
import dev.jdtech.jellyfin.usb.store.UsbSlabVolume
import java.io.InputStream
import java.util.UUID

/**
 * Direct-to-USB streaming writer that encrypts incoming HTTP bytes in 65,456-byte chunks
 * straight into 4 MiB slabs on [UsbSlabVolume] with zero onboard flash staging.
 *
 * Commits an authenticated rotating metadata snapshot every 4 slabs
 * (`256 * 65,456 = 16,756,736` plaintext bytes) so interrupted direct-play downloads resume
 * cleanly via HTTP `Range` from the exact checkpointed byte offset.
 */
object UsbResumableDownloadWriter {
    /** Exact 4-slab plaintext checkpoint stride (`256 * 65,456 = 16,756,736` bytes). */
    const val CHECKPOINT_BLOCKS = 4 * SlabFormatModels.SLAB_BLOCKS // 256 blocks
    const val CHECKPOINT_STRIDE_BYTES: Long =
        CHECKPOINT_BLOCKS.toLong() * SlabFormatModels.DATA_PAYLOAD_SIZE.toLong()

    sealed interface StreamOutcome {
        data class Completed(val totalBytesWritten: Long) : StreamOutcome
        data class PausedForPlayback(val checkpointedBytes: Long) : StreamOutcome
        data class Cancelled(val checkpointedBytes: Long) : StreamOutcome
    }

    suspend fun streamToVolume(
        volume: UsbSlabVolume,
        objectId: UUID,
        startOffsetBytes: Long,
        inputStream: InputStream,
        shouldStop: () -> Boolean,
        shouldPauseForPlayback: () -> Boolean,
        onCheckpointCommitted: suspend (committedBytes: Long) -> Unit,
        onProgress: suspend (writtenBytes: Long) -> Unit = {},
    ): StreamOutcome {
        require(startOffsetBytes % SlabFormatModels.DATA_PAYLOAD_SIZE.toLong() == 0L) {
            "Resume offset $startOffsetBytes must align to ${SlabFormatModels.DATA_PAYLOAD_SIZE}-byte chunk boundary"
        }

        volume.ensureDirtyWriteEpoch()
        var nextChunkIndex = startOffsetBytes / SlabFormatModels.DATA_PAYLOAD_SIZE.toLong()
        var totalBytesWritten = startOffsetBytes
        var lastCommittedBytes = startOffsetBytes
        var blocksSinceCheckpoint = 0

        val chunkBuf = ByteArray(SlabFormatModels.DATA_PAYLOAD_SIZE)
        var chunkFill = 0
        var lastProgressEmit = startOffsetBytes

        try {
            while (true) {
                if (shouldStop()) {
                    if (blocksSinceCheckpoint > 0) {
                        volume.commitMetadata()
                        lastCommittedBytes = totalBytesWritten - chunkFill
                        onCheckpointCommitted(lastCommittedBytes)
                    }
                    return StreamOutcome.Cancelled(lastCommittedBytes)
                }
                if (shouldPauseForPlayback()) {
                    if (blocksSinceCheckpoint > 0) {
                        volume.commitMetadata()
                        lastCommittedBytes = totalBytesWritten - chunkFill
                        onCheckpointCommitted(lastCommittedBytes)
                    }
                    return StreamOutcome.PausedForPlayback(lastCommittedBytes)
                }

                val read = inputStream.read(chunkBuf, chunkFill, chunkBuf.size - chunkFill)
                if (read < 0) {
                    // EOF: flush any final partial chunk and finalize object
                    if (chunkFill > 0) {
                        volume.appendBlock(
                            objectId = objectId,
                            logicalChunkIndex = nextChunkIndex++,
                            plaintext = chunkBuf,
                            plaintextOffset = 0,
                            payloadLength = chunkFill,
                        )
                        totalBytesWritten += chunkFill
                        chunkFill = 0
                    }
                    volume.finalizeObject(objectId, totalBytesWritten)
                    onCheckpointCommitted(totalBytesWritten)
                    return StreamOutcome.Completed(totalBytesWritten)
                }
                if (read == 0) continue

                chunkFill += read
                if (chunkFill == chunkBuf.size) {
                    volume.appendBlock(
                        objectId = objectId,
                        logicalChunkIndex = nextChunkIndex++,
                        plaintext = chunkBuf,
                        plaintextOffset = 0,
                        payloadLength = chunkBuf.size,
                    )
                    totalBytesWritten += chunkBuf.size
                    chunkFill = 0
                    blocksSinceCheckpoint++

                    if (blocksSinceCheckpoint >= CHECKPOINT_BLOCKS) {
                        volume.commitMetadata()
                        lastCommittedBytes = totalBytesWritten
                        blocksSinceCheckpoint = 0
                        onCheckpointCommitted(lastCommittedBytes)
                    } else if (totalBytesWritten - lastProgressEmit >= 1_048_576L) {
                        lastProgressEmit = totalBytesWritten
                        onProgress(totalBytesWritten)
                    }
                }
            }
        } finally {
            chunkBuf.fill(0)
        }
    }
}
