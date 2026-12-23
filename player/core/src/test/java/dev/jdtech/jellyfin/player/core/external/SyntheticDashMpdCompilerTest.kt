package dev.jdtech.jellyfin.player.core.external

import dev.jdtech.jellyfin.plugins.contract.PluginAudioSource
import dev.jdtech.jellyfin.plugins.contract.PluginVideoSource
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyntheticDashMpdCompilerTest {

    @Test
    fun `groups distinct video codec families into separate AdaptationSets`() {
        val videos = listOf(
            PluginVideoSource.UrlRange(
                name = "1080p AVC",
                url = "https://cdn.example/v_avc.mp4",
                initStart = 0, initEnd = 700, indexStart = 701, indexEnd = 1400,
                width = 1920, height = 1080, bitrate = 3_000_000,
                container = "video/mp4", codec = "avc1.640028",
            ),
            PluginVideoSource.UrlRange(
                name = "720p AVC",
                url = "https://cdn.example/v_avc_720.mp4",
                initStart = 0, initEnd = 600, indexStart = 601, indexEnd = 1200,
                width = 1280, height = 720, bitrate = 1_500_000,
                container = "video/mp4", codec = "avc1.4d401f",
            ),
            PluginVideoSource.UrlRange(
                name = "2160p VP9",
                url = "https://cdn.example/v_vp9.webm",
                initStart = 0, initEnd = 500, indexStart = 501, indexEnd = 1100,
                width = 3840, height = 2160, bitrate = 12_000_000,
                container = "video/webm", codec = "vp09.00.51.08",
            ),
        )
        val audios = listOf(
            PluginAudioSource.UrlRange(
                name = "English Opus",
                url = "https://cdn.example/a_en.webm",
                initStart = 0, initEnd = 300, indexStart = 301, indexEnd = 600,
                bitrate = 128_000, container = "audio/webm", codec = "opus", language = "en",
            ),
        )

        val mpd = SyntheticDashMpdCompiler.compileOrNull(
            durationSeconds = 120L,
            isLive = false,
            videoSources = videos,
            audioSources = audios,
        )
        assertNotNull(mpd)
        val xml = mpd!!
        // Should have 2 video AdaptationSets (mp4/avc1 + webm/vp09) + 1 audio AdaptationSet = 3 total
        val adaptationSetCount = Regex("<AdaptationSet\\b").findAll(xml).count()
        assertTrue("Expected 3 AdaptationSets, got $adaptationSetCount\n$xml", adaptationSetCount == 3)
        assertTrue(xml.contains("range=\"0-700\""))
        assertTrue(xml.contains("indexRange=\"701-1400\""))
        assertTrue(xml.contains("lang=\"en\""))
    }

    @Test
    fun `returns null when range metadata is invalid or empty`() {
        val bad = listOf(
            PluginVideoSource.UrlRange(
                url = "https://cdn.example/bad.mp4",
                initStart = 0, initEnd = 0, indexStart = 0, indexEnd = 0,
            ),
        )
        assertNull(SyntheticDashMpdCompiler.compileOrNull(60, false, bad, emptyList()))
        assertNull(SyntheticDashMpdCompiler.compileOrNull(60, false, emptyList(), emptyList()))
    }
}
