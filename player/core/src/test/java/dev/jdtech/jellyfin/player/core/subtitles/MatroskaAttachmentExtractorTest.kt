package dev.jdtech.jellyfin.player.core.subtitles

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@UnstableApi
@RunWith(RobolectricTestRunner::class)
class MatroskaAttachmentExtractorTest {

    private class InMemoryDataSource(private val bytes: ByteArray) : BaseDataSource(/* isNetwork = */ false) {
        private var uri: Uri? = null
        private var pos = 0

        override fun open(dataSpec: DataSpec): Long {
            uri = dataSpec.uri
            pos = dataSpec.position.toInt().coerceIn(0, bytes.size)
            return (bytes.size - pos).toLong()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (pos >= bytes.size) return C.RESULT_END_OF_INPUT
            val toRead = minOf(length, bytes.size - pos)
            System.arraycopy(bytes, pos, buffer, offset, toRead)
            pos += toRead
            return toRead
        }

        override fun getUri(): Uri? = uri
        override fun close() { uri = null }
    }

    private fun ebmlElement(id: Long, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        // Write raw EBML ID bytes (big-endian, stripped leading 0s)
        val idBytes = mutableListOf<Byte>()
        var v = id
        while (v > 0L) {
            idBytes.add(0, (v and 0xFFL).toByte())
            v = v ushr 8
        }
        idBytes.forEach { out.write(it.toInt()) }
        // Encode VINT size (1-byte if < 127, 2-byte if < 16383, 4-byte otherwise)
        val len = payload.size.toLong()
        when {
            len < 0x7FL -> out.write((0x80L or len).toInt())
            len < 0x3FFFL -> {
                out.write((0x40L or (len ushr 8)).toInt())
                out.write((len and 0xFFL).toInt())
            }
            else -> {
                out.write((0x10L or (len ushr 24)).toInt())
                out.write(((len ushr 16) and 0xFFL).toInt())
                out.write(((len ushr 8) and 0xFFL).toInt())
                out.write((len and 0xFFL).toInt())
            }
        }
        out.write(payload)
        return out.toByteArray()
    }

    private fun uintBytes(value: Long): ByteArray {
        val list = mutableListOf<Byte>()
        var v = value
        do {
            list.add(0, (v and 0xFFL).toByte())
            v = v ushr 8
        } while (v > 0L)
        return list.toByteArray()
    }

    private fun fakeTtf(tag: Byte): ByteArray =
        byteArrayOf(0x00, 0x01, 0x00, 0x00, tag, tag, tag, tag)

    @Test
    fun `extracts fonts when FileData precedes FileName and handles unknown-size Segment plus SeekHead hop`() {
        val fontBytes = fakeTtf(0x55)
        val coverJpg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x01)

        // AttachedFile #1: FileData BEFORE FileName and FileMimeType
        val attachedFont = ebmlElement(
            0x61A7L,
            ebmlElement(0x465CL, fontBytes) +
                ebmlElement(0x466EL, "AnimeFont.ttf".toByteArray(Charsets.UTF_8)) +
                ebmlElement(0x4660L, "application/x-truetype-font".toByteArray(Charsets.UTF_8)),
        )
        // AttachedFile #2: non-font cover art (must be skipped)
        val attachedCover = ebmlElement(
            0x61A7L,
            ebmlElement(0x466EL, "cover.jpg".toByteArray(Charsets.UTF_8)) +
                ebmlElement(0x4660L, "image/jpeg".toByteArray(Charsets.UTF_8)) +
                ebmlElement(0x465CL, coverJpg),
        )
        val attachmentsElem = ebmlElement(0x1941A469L, attachedFont + attachedCover)
        val clusterElem = ebmlElement(0x1F43B675L, ByteArray(16))

        // Build SeekHead pointing past the Cluster to Attachments
        val seekEntryPlaceholder = ebmlElement(
            0x4DBBL,
            ebmlElement(0x53ABL, uintBytes(0x1941A469L)) +
                ebmlElement(0x53ACL, byteArrayOf(0x00, 0x00)), // 2-byte offset placeholder
        )
        val seekHeadSize = ebmlElement(0x114D9B74L, seekEntryPlaceholder).size
        val attachmentsRelPos = seekHeadSize + clusterElem.size
        val seekEntry = ebmlElement(
            0x4DBBL,
            ebmlElement(0x53ABL, uintBytes(0x1941A469L)) +
                ebmlElement(0x53ACL, byteArrayOf((attachmentsRelPos ushr 8).toByte(), (attachmentsRelPos and 0xFF).toByte())),
        )
        val seekHeadElem = ebmlElement(0x114D9B74L, seekEntry)

        // EBML header + unknown-size Segment (0x18538067 + 0x01FFFFFFFFFFFFFF)
        val ebmlHeader = ebmlElement(0x1A45DFA3L, byteArrayOf(0x42, 0x86.toByte(), 0x81.toByte(), 0x01))
        val segmentHeaderUnknownSize = byteArrayOf(
            0x18, 0x53, 0x80.toByte(), 0x67,
            0x01, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
        )
        val mkv = ebmlHeader + segmentHeaderUnknownSize + seekHeadElem + clusterElem + attachmentsElem

        val extractor = MatroskaAttachmentExtractor(
            dataSourceFactory = DataSource.Factory { InMemoryDataSource(mkv) },
            clockMs = { 1_000L },
        )
        val fonts = extractor.extractFonts("file:///storage/emulated/0/test.mkv")
        assertEquals(1, fonts.size)
        assertEquals("AnimeFont.ttf", fonts[0].first)
        assertArrayEquals(fontBytes, fonts[0].second)
    }

    @Test
    fun `skips remote HTTP URLs immediately without opening DataSource`() {
        var opened = false
        val extractor = MatroskaAttachmentExtractor(
            dataSourceFactory = DataSource.Factory {
                opened = true
                InMemoryDataSource(ByteArray(0))
            },
            clockMs = { 1_000L },
        )
        assertTrue(extractor.extractFonts("https://example.com/stream.mkv").isEmpty())
        assertTrue(!opened)
    }
}
