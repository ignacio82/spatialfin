package dev.jdtech.jellyfin.player.core.extractor.mkv

import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import timber.log.Timber

/**
 * Explicit container-level crop bounds declared in a Matroska `Video` track element
 * (`PixelCropLeft`, `PixelCropTop`, `PixelCropRight`, `PixelCropBottom`).
 */
data class MatroskaPixelCrop(
    val pixelWidth: Int,
    val pixelHeight: Int,
    val cropLeftPx: Int,
    val cropTopPx: Int,
    val cropRightPx: Int,
    val cropBottomPx: Int,
) {
    val hasCrop: Boolean
        get() = pixelWidth > 0 && pixelHeight > 0 &&
            (cropLeftPx > 0 || cropTopPx > 0 || cropRightPx > 0 || cropBottomPx > 0) &&
            (cropLeftPx + cropRightPx < pixelWidth) &&
            (cropTopPx + cropBottomPx < pixelHeight)

    val leftFraction: Float get() = if (pixelWidth > 0) cropLeftPx.toFloat() / pixelWidth else 0f
    val topFraction: Float get() = if (pixelHeight > 0) cropTopPx.toFloat() / pixelHeight else 0f
    val rightFraction: Float get() = if (pixelWidth > 0) cropRightPx.toFloat() / pixelWidth else 0f
    val bottomFraction: Float get() = if (pixelHeight > 0) cropBottomPx.toFloat() / pixelHeight else 0f
}

/**
 * Lightweight EBML header reader that extracts Matroska `PixelCropTop/Bottom/Left/Right` metadata
 * from the primary video track via any Media3 [DataSource.Factory] (handling local files,
 * `content://`, AES-CTR encrypted downloads, USB OTG vault, LAN proxy, and HTTP direct streams).
 *
 * Media3's built-in `MatroskaExtractor` ignores `PixelCrop*` elements; reading them here lets XR
 * honor explicit MKV matte-crop flags immediately without decoding video frames.
 */
@UnstableApi
class MatroskaPixelCropReader(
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
        private const val ID_TRACKS = 0x1654AE6BL
        private const val ID_TRACK_ENTRY = 0xAEL
        private const val ID_TRACK_TYPE = 0x83L
        private const val ID_VIDEO = 0xE0L
        private const val ID_PIXEL_WIDTH = 0xB0L
        private const val ID_PIXEL_HEIGHT = 0xBAL
        private const val ID_PIXEL_CROP_BOTTOM = 0x54AAL
        private const val ID_PIXEL_CROP_TOP = 0x54BBL
        private const val ID_PIXEL_CROP_LEFT = 0x54CCL
        private const val ID_PIXEL_CROP_RIGHT = 0x54DDL

        private const val TRACK_TYPE_VIDEO = 1L
        const val MAX_TOP_LEVEL_SCAN_BYTES = 256 * 1024L
        const val MAX_TRACKS_SCAN_BYTES = 128 * 1024L
        const val MAX_SEEK_HEAD_SCAN_BYTES = 32 * 1024L
        const val TIMEOUT_MS = 1_500L
    }

    /**
     * Reads [MatroskaPixelCrop] from the first video track in [uri], or returns `null` when the
     * input is not Matroska, declares zero crop, times out, or fails to open.
     */
    fun readPixelCrop(uri: Uri): MatroskaPixelCrop? {
        val deadlineMs = clockMs() + TIMEOUT_MS
        val reader = HeaderReader(dataSourceFactory, uri, deadlineMs, clockMs)
        return try {
            val ebml = reader.readElementHeader(0L) ?: return null
            if (ebml.id != ID_EBML || ebml.size < 0L) return null

            val segOffset = ebml.dataOffset + ebml.size
            val segment = reader.readElementHeader(segOffset) ?: return null
            if (segment.id != ID_SEGMENT) return null

            val segmentDataStart = segment.dataOffset
            val segmentEnd = if (segment.size >= 0L) segmentDataStart + segment.size else Long.MAX_VALUE

            var tracksOffset: Long? = null
            var seekHeadOffset: Long? = null
            var cursor = segmentDataStart
            val scanLimit = minOf(segmentEnd, segmentDataStart + MAX_TOP_LEVEL_SCAN_BYTES)
            while (cursor < scanLimit && clockMs() < deadlineMs) {
                val elem = reader.readElementHeader(cursor) ?: break
                when (elem.id) {
                    ID_TRACKS -> {
                        tracksOffset = elem.elementOffset
                        break
                    }
                    ID_SEEK_HEAD -> {
                        if (seekHeadOffset == null) seekHeadOffset = elem.elementOffset
                    }
                    ID_CLUSTER -> break
                }
                if (elem.size < 0L) break
                cursor = elem.dataOffset + elem.size
            }

            if (tracksOffset == null && seekHeadOffset != null && clockMs() < deadlineMs) {
                tracksOffset = findTracksViaSeekHead(reader, seekHeadOffset, segmentDataStart, deadlineMs)
            }

            val resolvedTracksOffset = tracksOffset ?: return null
            parseTracksForVideoCrop(reader, resolvedTracksOffset, deadlineMs)
                ?.takeIf { it.hasCrop }
        } catch (t: Throwable) {
            Timber.d(t, "MatroskaPixelCropReader: skipped cleanly")
            null
        } finally {
            reader.close()
        }
    }

    private fun findTracksViaSeekHead(
        reader: HeaderReader,
        seekHeadOffset: Long,
        segmentDataStart: Long,
        deadlineMs: Long,
    ): Long? {
        val sh = reader.readElementHeader(seekHeadOffset) ?: return null
        if (sh.id != ID_SEEK_HEAD || sh.size <= 0L) return null
        val end = sh.dataOffset + minOf(sh.size, MAX_SEEK_HEAD_SCAN_BYTES)
        var pos = sh.dataOffset
        while (pos < end && clockMs() < deadlineMs) {
            val child = reader.readElementHeader(pos) ?: break
            if (child.size < 0L) break
            if (child.id == ID_SEEK) {
                val seekEnd = child.dataOffset + child.size
                var seekPos = child.dataOffset
                var targetId: Long? = null
                var relPos: Long? = null
                while (seekPos < seekEnd && clockMs() < deadlineMs) {
                    val f = reader.readElementHeader(seekPos) ?: break
                    if (f.size < 0L) break
                    when (f.id) {
                        ID_SEEK_ID -> targetId = reader.readUnsignedInt(f.dataOffset, f.size.toInt())
                        ID_SEEK_POSITION -> relPos = reader.readUnsignedInt(f.dataOffset, f.size.toInt())
                    }
                    seekPos = f.dataOffset + f.size
                }
                if (targetId == ID_TRACKS && relPos != null && relPos >= 0L) {
                    return segmentDataStart + relPos
                }
            }
            pos = child.dataOffset + child.size
        }
        return null
    }

    private fun parseTracksForVideoCrop(
        reader: HeaderReader,
        tracksOffset: Long,
        deadlineMs: Long,
    ): MatroskaPixelCrop? {
        val tracks = reader.readElementHeader(tracksOffset) ?: return null
        if (tracks.id != ID_TRACKS || tracks.size <= 0L) return null
        val tracksEnd = tracks.dataOffset + minOf(tracks.size, MAX_TRACKS_SCAN_BYTES)
        var pos = tracks.dataOffset
        while (pos < tracksEnd && clockMs() < deadlineMs) {
            val child = reader.readElementHeader(pos) ?: break
            if (child.size < 0L) break
            if (child.id == ID_TRACK_ENTRY) {
                val crop = parseTrackEntry(reader, child.dataOffset, child.dataOffset + child.size, deadlineMs)
                if (crop != null) return crop
            }
            pos = child.dataOffset + child.size
        }
        return null
    }

    private fun parseTrackEntry(
        reader: HeaderReader,
        start: Long,
        end: Long,
        deadlineMs: Long,
    ): MatroskaPixelCrop? {
        var trackType: Long? = null
        var videoStart = -1L
        var videoEnd = -1L
        var pos = start
        while (pos < end && clockMs() < deadlineMs) {
            val child = reader.readElementHeader(pos) ?: break
            if (child.size < 0L) break
            when (child.id) {
                ID_TRACK_TYPE -> trackType = reader.readUnsignedInt(child.dataOffset, child.size.toInt())
                ID_VIDEO -> {
                    videoStart = child.dataOffset
                    videoEnd = child.dataOffset + child.size
                }
            }
            pos = child.dataOffset + child.size
        }
        if (trackType != TRACK_TYPE_VIDEO || videoStart < 0L || videoEnd <= videoStart) return null

        var pixelWidth = 0
        var pixelHeight = 0
        var cropLeft = 0
        var cropTop = 0
        var cropRight = 0
        var cropBottom = 0
        var vPos = videoStart
        while (vPos < videoEnd && clockMs() < deadlineMs) {
            val field = reader.readElementHeader(vPos) ?: break
            if (field.size < 0L) break
            when (field.id) {
                ID_PIXEL_WIDTH -> pixelWidth = reader.readUnsignedInt(field.dataOffset, field.size.toInt())?.toInt() ?: 0
                ID_PIXEL_HEIGHT -> pixelHeight = reader.readUnsignedInt(field.dataOffset, field.size.toInt())?.toInt() ?: 0
                ID_PIXEL_CROP_LEFT -> cropLeft = reader.readUnsignedInt(field.dataOffset, field.size.toInt())?.toInt() ?: 0
                ID_PIXEL_CROP_TOP -> cropTop = reader.readUnsignedInt(field.dataOffset, field.size.toInt())?.toInt() ?: 0
                ID_PIXEL_CROP_RIGHT -> cropRight = reader.readUnsignedInt(field.dataOffset, field.size.toInt())?.toInt() ?: 0
                ID_PIXEL_CROP_BOTTOM -> cropBottom = reader.readUnsignedInt(field.dataOffset, field.size.toInt())?.toInt() ?: 0
            }
            vPos = field.dataOffset + field.size
        }
        return MatroskaPixelCrop(
            pixelWidth = pixelWidth,
            pixelHeight = pixelHeight,
            cropLeftPx = cropLeft.coerceAtLeast(0),
            cropTopPx = cropTop.coerceAtLeast(0),
            cropRightPx = cropRight.coerceAtLeast(0),
            cropBottomPx = cropBottom.coerceAtLeast(0),
        )
    }

    private data class EbmlHeader(
        val id: Long,
        val size: Long,
        val elementOffset: Long,
        val dataOffset: Long,
    )

    private class HeaderReader(
        private val factory: DataSource.Factory,
        private val uri: Uri,
        private val deadlineMs: Long,
        private val clockMs: () -> Long,
    ) {
        private var dataSource: DataSource? = null
        private var currentPosition: Long = -1L
        private val smallBuf = ByteArray(16)

        fun readElementHeader(offset: Long): EbmlHeader? {
            if (clockMs() >= deadlineMs || !seekTo(offset)) return null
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
            val dataMask = 0xFF ushr sizeLen
            var size = (firstSizeByte and dataMask).toLong()
            var allOnes = (firstSizeByte and dataMask) == dataMask
            for (i in 1 until sizeLen) {
                val next = readSingleByte() ?: return null
                val u = next and 0xFF
                if (u != 0xFF) allOnes = false
                size = (size shl 8) or u.toLong()
            }
            val resolvedSize = if (allOnes) -1L else size
            return EbmlHeader(
                id = id,
                size = resolvedSize,
                elementOffset = offset,
                dataOffset = offset + idLen + sizeLen,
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

        private fun readBytes(offset: Long, length: Int): ByteArray? {
            if (length < 0 || clockMs() >= deadlineMs || !seekTo(offset)) return null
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
