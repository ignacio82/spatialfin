package dev.jdtech.jellyfin.player.core.subtitles

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Json3SubtitleConverterTest {

    private val sampleJson3 = """
        {
          "events": [
            { "tStartMs": 1500, "dDurationMs": 2500, "segs": [ { "utf8": "Hello " }, { "utf8": "World!" } ] },
            { "tStartMs": 5000, "dDurationMs": 2000, "segs": [ { "utf8": "Line 1\nLine 2" } ] }
          ]
        }
    """.trimIndent()

    @Test
    fun `converts json3 to valid WebVTT and ASS`() {
        val vttResult = Json3SubtitleConverter.convert(sampleJson3.toByteArray(Charsets.UTF_8), activeLibass = false)
        assertEquals(2, vttResult.cueCount)
        assertTrue(vttResult.text.startsWith("WEBVTT"))
        assertTrue(vttResult.text.contains("00:00:01.500 --> 00:00:04.000"))
        assertTrue(vttResult.text.contains("Hello World!"))
        assertTrue(vttResult.text.contains("00:00:05.000 --> 00:00:07.000"))

        val assResult = Json3SubtitleConverter.convert(sampleJson3.toByteArray(Charsets.UTF_8), activeLibass = true)
        assertEquals(2, assResult.cueCount)
        assertTrue(assResult.text.contains("[Script Info]"))
        assertTrue(assResult.text.contains("Dialogue: 0,0:00:01.50,0:00:04.00,Default,,0,0,0,,Hello World!"))
        assertTrue(assResult.text.contains("Line 1\\NLine 2"))
    }

    @Test
    fun `lazy data source converts only when opened`() {
        var openCount = 0
        val upstream = DataSource.Factory {
            openCount++
            ByteArrayDataSource(sampleJson3.toByteArray(Charsets.UTF_8))
        }
        val lazyFactory = Json3SubtitleConverter.LazyJson3DataSource.Factory(upstream, activeLibass = false)
        assertEquals(0, openCount)

        val ds = lazyFactory.createDataSource()
        assertEquals(1, openCount) // Factory creates upstream DataSource lazily per track open

        ds.open(DataSpec(Uri.parse("https://cdn.example/sub.json3")))
        val buf = ByteArray(4096)
        val n = ds.read(buf, 0, buf.size)
        ds.close()
        val text = String(buf, 0, n, Charsets.UTF_8)
        assertTrue(text.startsWith("WEBVTT"))
        assertTrue(text.contains("Hello World!"))
    }
}
