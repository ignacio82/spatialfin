package dev.jdtech.jellyfin.player.core.extractor.mkv

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class MatroskaPixelCropReaderTest {

    @Test
    fun `reads Matroska PixelCropTop and PixelCropBottom from video track`() {
        val mkvBytes = buildMinimalMkv(
            pixelWidth = 1920,
            pixelHeight = 1080,
            cropTop = 138,
            cropBottom = 138,
            cropLeft = 0,
            cropRight = 0,
        )
        val factory = DataSource.Factory { ByteArrayDataSource(mkvBytes) }
        val crop = MatroskaPixelCropReader(factory).readPixelCrop(Uri.parse("file:///movie.mkv"))

        assertNotNull(crop)
        assertTrue(crop!!.hasCrop)
        assertEquals(1920, crop.pixelWidth)
        assertEquals(1080, crop.pixelHeight)
        assertEquals(138, crop.cropTopPx)
        assertEquals(138, crop.cropBottomPx)
        assertEquals(138f / 1080f, crop.topFraction, 1e-5f)
        assertEquals(138f / 1080f, crop.bottomFraction, 1e-5f)
    }

    @Test
    fun `returns null when MKV declares zero crop or input is non-Matroska`() {
        val zeroCropMkv = buildMinimalMkv(1920, 1080, 0, 0, 0, 0)
        val zeroFactory = DataSource.Factory { ByteArrayDataSource(zeroCropMkv) }
        assertNull(MatroskaPixelCropReader(zeroFactory).readPixelCrop(Uri.parse("file:///clean.mkv")))

        val mp4Factory = DataSource.Factory { ByteArrayDataSource("ftypisom0000".toByteArray()) }
        assertNull(MatroskaPixelCropReader(mp4Factory).readPixelCrop(Uri.parse("file:///video.mp4")))
    }

    private fun buildMinimalMkv(
        pixelWidth: Int,
        pixelHeight: Int,
        cropTop: Int,
        cropBottom: Int,
        cropLeft: Int,
        cropRight: Int,
    ): ByteArray {
        val videoPayload = ByteArrayOutputStream().apply {
            writeElement(0xB0, encodeUint(pixelWidth))
            writeElement(0xBA, encodeUint(pixelHeight))
            if (cropBottom > 0) writeElement(0x54AA, encodeUint(cropBottom))
            if (cropTop > 0) writeElement(0x54BB, encodeUint(cropTop))
            if (cropLeft > 0) writeElement(0x54CC, encodeUint(cropLeft))
            if (cropRight > 0) writeElement(0x54DD, encodeUint(cropRight))
        }.toByteArray()

        val trackEntryPayload = ByteArrayOutputStream().apply {
            writeElement(0x83, byteArrayOf(1)) // TrackType = 1 (Video)
            writeElement(0xE0, videoPayload)
        }.toByteArray()

        val tracksPayload = ByteArrayOutputStream().apply {
            writeElement(0xAE, trackEntryPayload)
        }.toByteArray()

        val segmentPayload = ByteArrayOutputStream().apply {
            writeElement(0x1654AE6B, tracksPayload)
        }.toByteArray()

        return ByteArrayOutputStream().apply {
            writeElement(0x1A45DFA3, byteArrayOf(0x42, 0x86.toByte(), 0x81.toByte(), 0x01))
            writeElement(0x18538067, segmentPayload)
        }.toByteArray()
    }

    private fun ByteArrayOutputStream.writeElement(id: Int, payload: ByteArray) {
        when {
            id > 0xFFFFFF -> {
                write((id ushr 24) and 0xFF)
                write((id ushr 16) and 0xFF)
                write((id ushr 8) and 0xFF)
                write(id and 0xFF)
            }
            id > 0xFFFF -> {
                write((id ushr 16) and 0xFF)
                write((id ushr 8) and 0xFF)
                write(id and 0xFF)
            }
            id > 0xFF -> {
                write((id ushr 8) and 0xFF)
                write(id and 0xFF)
            }
            else -> write(id and 0xFF)
        }
        val size = payload.size
        require(size < 126) { "Test helper supports payload < 126 bytes" }
        write(0x80 or size)
        write(payload)
    }

    private fun encodeUint(value: Int): ByteArray =
        if (value <= 0xFF) byteArrayOf(value.toByte())
        else byteArrayOf(((value ushr 8) and 0xFF).toByte(), (value and 0xFF).toByte())
}
