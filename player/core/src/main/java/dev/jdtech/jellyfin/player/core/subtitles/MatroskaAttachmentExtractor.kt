package dev.jdtech.jellyfin.player.core.subtitles

import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.EOFException
import timber.log.Timber

/**
 * Memory-only Matroska/EBML font attachment extractor built directly on Media3's [DataSource]
 * (so it transparently handles local files, `content://` URIs, USB OTG readers, LAN/SMB proxies,
 * and AES-256-CTR encrypted offline downloads via `EncryptedLocalDataSourceFactory`).
 *
 * Security & performance invariants:
 * - Never writes extracted bytes to disk.
 * - Skips remote `http://` / `https://` URLs (remote Jellyfin streams use `RemoteJellyfin` +
 *   `AssFontDiskCache`; third-party HTTP streams skip EBML seeking).
 * - Handles unknown-size `Segment`, pre-`Cluster` `Attachments`, and up to 2 chained `SeekHead`
 *   hops relative to the Segment data start with a visited-offset cycle guard.
 * - Handles `FileData` appearing before or after `FileName`/`FileMimeType` inside `AttachedFile`.
 * - Enforces strict budgets: `64 KB` per `SeekHead` scan, `16 MB` per font, `64 MB` total,
 *   `64` files max, and `2,500 ms` total wall-clock timeout.
 */
@UnstableApi
class MatroskaAttachmentExtractor(
    private val dataSourceFactory: DataSource.Factory,
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
) {
    companion object {
        private const val ID_EBML = 0x1A45DFA3L
        private const val ID_SEGMENT = 0x18538067L
        private const val ID_SEEK_HEAD = 0x114D9B74L
        private const val ID_SEEK = 0x4DBBL
        private const val ID_SEEK_ID = 0x53ABL
        private const val ID_SEEK_POSITION = 0x53ACL
        private const val ID_CLUSTER = 0x1F43B675L
        private const val ID_ATTACHMENTS = 0x1941A469L
        private const val ID_ATTACHED_FILE = 0x61A7L
        private const val ID_FILE_NAME = 0x466EL
        private const val ID_FILE_MIME_TYPE = 0x4660L
        private const val ID_FILE_DATA = 0x465CL

        const val MAX_SEEK_HEAD_SCAN_BYTES = 64 * 1024L
        const val MAX_TOP_LEVEL_SCAN_BYTES = 256 * 1024L
        const val MAX_SEEK_HEAD_HOPS = 2
        const val MAX_BYTES_PER_FONT = AssFontCoordinator.MAX_BYTES_PER_FONT
        const val MAX_TOTAL_BYTES = AssFontCoordinator.MAX_TOTAL_BYTES_PER_ITEM
        const val MAX_FONTS = AssFontCoordinator.MAX_FONTS_PER_ITEM
        const val TIMEOUT_MS = 2_500L
    }

    /**
     * Extracts validated font `(fileName, bytes)` pairs from a Matroska stream at [uriString].
     * Returns an empty list on non-Matroska inputs, remote HTTP(S) URLs, timeout, or I/O error.
     */
    fun extractFonts(uriString: String): List<Pair<String, ByteArray>> {
        if (uriString.isBlank()) return emptyList()
        if (uriString.startsWith("http://", ignoreCase = true) ||
            uriString.startsWith("https://", ignoreCase = true)
        ) {
            return emptyList()
        }
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return emptyList()
        val deadlineMs = clockMs() + TIMEOUT_MS
        val reader = SeekableSourceReader(dataSourceFactory, uri, deadlineMs, clockMs)

        return try {
            // 1. Validate EBML header and locate Segment data start.
            val ebmlHeader = reader.readElementHeader(0L) ?: return emptyList()
            if (ebmlHeader.id != ID_EBML || ebmlHeader.size < 0L) return emptyList()
            val segmentOffset = ebmlHeader.dataOffset + ebmlHeader.size
            val segmentHeader = reader.readElementHeader(segmentOffset) ?: return emptyList()
            if (segmentHeader.id != ID_SEGMENT) return emptyList()

            val segmentDataStart = segmentHeader.dataOffset
            val segmentEnd = if (segmentHeader.size >= 0L) {
                segmentDataStart + segmentHeader.size
            } else {
                Long.MAX_VALUE
            }

            // 2. Scan top-level elements before the first Cluster, collecting SeekHead and Attachments offsets.
            val attachmentOffsets = LinkedHashSet<Long>()
            val pendingSeekHeads = ArrayDeque<Pair<Long, Int>>() // (absoluteOffset, hopDepth)
            val visitedSeekHeads = HashSet<Long>()

            var cursor = segmentDataStart
            val scanLimit = minOf(segmentEnd, segmentDataStart + MAX_TOP_LEVEL_SCAN_BYTES)
            while (cursor < scanLimit && clockMs() < deadlineMs) {
                val elem = reader.readElementHeader(cursor) ?: break
                when (elem.id) {
                    ID_ATTACHMENTS -> {
                        attachmentOffsets.add(elem.elementOffset)
                    }
                    ID_SEEK_HEAD -> {
                        if (visitedSeekHeads.add(elem.elementOffset)) {
                            pendingSeekHeads.addLast(elem.elementOffset to 0)
                        }
                    }
                    ID_CLUSTER -> break // Never scan past first Cluster
                }
                if (elem.size < 0L) break
                cursor = elem.dataOffset + elem.size
            }

            // 3. Follow up to MAX_SEEK_HEAD_HOPS chained SeekHeads (cycle-guarded).
            while (pendingSeekHeads.isNotEmpty() && clockMs() < deadlineMs) {
                val (seekHeadOffset, depth) = pendingSeekHeads.removeFirst()
                val shElem = reader.readElementHeader(seekHeadOffset) ?: continue
                if (shElem.id != ID_SEEK_HEAD || shElem.size <= 0L) continue
                val shEnd = shElem.dataOffset + minOf(shElem.size, MAX_SEEK_HEAD_SCAN_BYTES)
                var pos = shElem.dataOffset
                while (pos < shEnd && clockMs() < deadlineMs) {
                    val child = reader.readElementHeader(pos) ?: break
                    if (child.size < 0L) break
                    if (child.id == ID_SEEK) {
                        val (targetId, targetRelPos) = parseSeekEntry(reader, child.dataOffset, child.dataOffset + child.size)
                        if (targetId != null && targetRelPos != null && targetRelPos >= 0L) {
                            val targetAbs = segmentDataStart + targetRelPos
                            when (targetId) {
                                ID_ATTACHMENTS -> attachmentOffsets.add(targetAbs)
                                ID_SEEK_HEAD -> {
                                    if (depth + 1 <= MAX_SEEK_HEAD_HOPS && visitedSeekHeads.add(targetAbs)) {
                                        pendingSeekHeads.addLast(targetAbs to (depth + 1))
                                    }
                                }
                            }
                        }
                    }
                    pos = child.dataOffset + child.size
                }
            }

            if (attachmentOffsets.isEmpty()) return emptyList()

            // 4. Parse all discovered Attachments elements into validated memory-only fonts.
            val results = mutableListOf<Pair<String, ByteArray>>()
            var totalBytes = 0L
            for (attOffset in attachmentOffsets) {
                if (results.size >= MAX_FONTS || totalBytes >= MAX_TOTAL_BYTES || clockMs() >= deadlineMs) break
                val attElem = reader.readElementHeader(attOffset) ?: continue
                if (attElem.id != ID_ATTACHMENTS || attElem.size <= 0L) continue
                val attEnd = attElem.dataOffset + attElem.size
                var pos = attElem.dataOffset
                while (pos < attEnd && results.size < MAX_FONTS && totalBytes < MAX_TOTAL_BYTES && clockMs() < deadlineMs) {
                    val child = reader.readElementHeader(pos) ?: break
                    if (child.size < 0L) break
                    if (child.id == ID_ATTACHED_FILE) {
                        val extracted = parseAttachedFile(
                            reader = reader,
                            start = child.dataOffset,
                            end = child.dataOffset + child.size,
                            remainingTotalBudget = (MAX_TOTAL_BYTES - totalBytes).toInt(),
                        )
                        if (extracted != null) {
                            totalBytes += extracted.second.size
                            results.add(extracted)
                        }
                    }
                    pos = child.dataOffset + child.size
                }
            }
            results
        } catch (t: Throwable) {
            Timber.d(t, "subtitle: MatroskaAttachmentExtractor failed cleanly")
            emptyList()
        } finally {
            reader.close()
        }
    }

    private fun parseSeekEntry(
        reader: SeekableSourceReader,
        start: Long,
        end: Long,
    ): Pair<Long?, Long?> {
        var seekId: Long? = null
        var seekPos: Long? = null
        var pos = start
        while (pos < end) {
            val elem = reader.readElementHeader(pos) ?: break
            if (elem.size < 0L) break
            when (elem.id) {
                ID_SEEK_ID -> if (elem.size in 1L..4L) {
                    seekId = reader.readUnsignedInt(elem.dataOffset, elem.size.toInt())
                }
                ID_SEEK_POSITION -> if (elem.size in 1L..8L) {
                    seekPos = reader.readUnsignedInt(elem.dataOffset, elem.size.toInt())
                }
            }
            pos = elem.dataOffset + elem.size
        }
        return seekId to seekPos
    }

    /**
     * Parses one `AttachedFile` (`0x61A7`) in two passes over its child headers so `FileData`
     * appearing BEFORE `FileName`/`FileMimeType` is still inspected cleanly without reading
     * non-font payloads (such as cover art JPEGs) into memory!
     */
    private fun parseAttachedFile(
        reader: SeekableSourceReader,
        start: Long,
        end: Long,
        remainingTotalBudget: Int,
    ): Pair<String, ByteArray>? {
        var fileName = ""
        var mimeType = ""
        var fileDataOffset = -1L
        var fileDataSize = -1L

        var pos = start
        while (pos < end) {
            val elem = reader.readElementHeader(pos) ?: break
            if (elem.size < 0L) break
            when (elem.id) {
                ID_FILE_NAME -> if (elem.size in 1L..512L) {
                    fileName = reader.readUtf8(elem.dataOffset, elem.size.toInt())
                }
                ID_FILE_MIME_TYPE -> if (elem.size in 1L..256L) {
                    mimeType = reader.readUtf8(elem.dataOffset, elem.size.toInt())
                }
                ID_FILE_DATA -> {
                    fileDataOffset = elem.dataOffset
                    fileDataSize = elem.size
                }
            }
            pos = elem.dataOffset + elem.size
        }

        if (fileDataOffset < 0L || fileDataSize <= 0L) return null
        if (fileDataSize > MAX_BYTES_PER_FONT || fileDataSize > remainingTotalBudget) return null
        if (!AssFontFilter.isFontAttachment(fileName, mimeType, "")) return null

        val bytes = reader.readBytes(fileDataOffset, fileDataSize.toInt()) ?: return null
        if (!AssFontFilter.isValidFontMagic(bytes)) return null
        val safeName = fileName.ifBlank { "mkv-attachment-$fileDataOffset.ttf" }
        return safeName to bytes
    }

    private data class EbmlHeader(
        val id: Long,
        val size: Long, // -1L indicates EBML unknown size (all 1-bits)
        val elementOffset: Long,
        val dataOffset: Long,
    )

    private class SeekableSourceReader(
        private val factory: DataSource.Factory,
        private val uri: Uri,
        private val deadlineMs: Long,
        private val clockMs: () -> Long,
    ) {
        private var dataSource: DataSource? = null
        private var currentPosition: Long = -1L
        private val smallBuf = ByteArray(16)

        fun readElementHeader(offset: Long): EbmlHeader? {
            if (clockMs() >= deadlineMs) return null
            if (!seekTo(offset)) return null
            val firstIdByte = readSingleByte() ?: return null
            val idLen = vintLength(firstIdByte) ?: return null
            if (idLen > 4) return null
            var id = firstIdByte.toLong() and 0xFFL
            for (i in 1 until idLen) {
                val next = readSingleByte() ?: return null
                id = (id shl 8) or (next.toLong() and 0xFFL)
            }

            val firstSizeByte = readSingleByte() ?: return null
            val sizeLen = vintLength(firstSizeByte) ?: return null
            if (sizeLen > 8) return null
            val dataMask = (0xFF ushr sizeLen)
            var size = (firstSizeByte and dataMask).toLong()
            var allOnes = (firstSizeByte and dataMask) == dataMask
            for (i in 1 until sizeLen) {
                val next = readSingleByte() ?: return null
                val u = next and 0xFF
                if (u != 0xFF) allOnes = false
                size = (size shl 8) or u.toLong()
            }
            val resolvedSize = if (allOnes) -1L else size
            val dataOffset = offset + idLen + sizeLen
            return EbmlHeader(
                id = id,
                size = resolvedSize,
                elementOffset = offset,
                dataOffset = dataOffset,
            )
        }

        fun readUnsignedInt(offset: Long, length: Int): Long? {
            if (length <= 0 || length > 8) return null
            val bytes = readBytes(offset, length) ?: return null
            var value = 0L
            for (b in bytes) {
                value = (value shl 8) or (b.toLong() and 0xFFL)
            }
            return value
        }

        fun readUtf8(offset: Long, length: Int): String {
            val bytes = readBytes(offset, length) ?: return ""
            // Trim trailing NUL padding occasionally written in MKV strings
            var end = bytes.size
            while (end > 0 && bytes[end - 1].toInt() == 0) end--
            return String(bytes, 0, end, Charsets.UTF_8)
        }

        fun readBytes(offset: Long, length: Int): ByteArray? {
            if (length < 0 || clockMs() >= deadlineMs) return null
            if (!seekTo(offset)) return null
            val out = ByteArray(length)
            var filled = 0
            while (filled < length) {
                if (clockMs() >= deadlineMs) return null
                val ds = dataSource ?: return null
                val n = ds.read(out, filled, length - filled)
                if (n == C.RESULT_END_OF_INPUT || n <= 0) return null
                filled += n
                currentPosition += n
            }
            return out
        }

        private fun readSingleByte(): Int? {
            val ds = dataSource ?: return null
            val n = ds.read(smallBuf, 0, 1)
            if (n != 1) return null
            currentPosition += 1
            return smallBuf[0].toInt() and 0xFF
        }

        private fun seekTo(offset: Long): Boolean {
            if (offset < 0L) return false
            if (dataSource != null && currentPosition == offset) return true
            // Fast-forward tiny gaps (<= 4 KB) without reopening DataSource
            if (dataSource != null && currentPosition in 0L until offset && (offset - currentPosition) <= 4096L) {
                val skipBytes = (offset - currentPosition).toInt()
                val scratch = ByteArray(minOf(skipBytes, 1024))
                var remaining = skipBytes
                while (remaining > 0) {
                    val n = dataSource!!.read(scratch, 0, minOf(remaining, scratch.size))
                    if (n == C.RESULT_END_OF_INPUT || n <= 0) break
                    remaining -= n
                    currentPosition += n
                }
                if (remaining == 0) return true
            }
            close()
            val ds = factory.createDataSource()
            val opened = runCatching {
                ds.open(DataSpec.Builder().setUri(uri).setPosition(offset).build())
            }.getOrElse {
                runCatching { ds.close() }
                return false
            }
            if (opened == 0L) {
                runCatching { ds.close() }
                return false
            }
            dataSource = ds
            currentPosition = offset
            return true
        }

        private fun vintLength(firstByte: Int): Int? {
            if (firstByte == 0) return null
            var mask = 0x80
            for (len in 1..8) {
                if ((firstByte and mask) != 0) return len
                mask = mask ushr 1
            }
            return null
        }

        fun close() {
            dataSource?.let { runCatching { it.close() } }
            dataSource = null
            currentPosition = -1L
        }
    }
}
