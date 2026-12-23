package dev.jdtech.jellyfin.player.core.external

import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.drm.ExoMediaDrm
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import dev.jdtech.jellyfin.plugins.contract.DrmHttpResponse
import dev.jdtech.jellyfin.plugins.contract.PluginAudioSource
import dev.jdtech.jellyfin.plugins.contract.PluginErrorCode
import dev.jdtech.jellyfin.plugins.contract.PluginPlaybackPlan
import dev.jdtech.jellyfin.plugins.contract.PluginPlaybackSessionGateway
import dev.jdtech.jellyfin.plugins.contract.PluginRequestModifier
import dev.jdtech.jellyfin.plugins.contract.PluginRuntimeException
import dev.jdtech.jellyfin.plugins.contract.PluginSubtitle
import dev.jdtech.jellyfin.plugins.contract.PluginVideoSource
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PluginMediaSourceFactoryTest {

    private val gateway = mockk<PluginPlaybackSessionGateway>(relaxed = true)

    @Test
    fun `rejects RequestModifier byteSkip greater than 0 with SOURCE_UNSUPPORTED`() {
        val factory = PluginMediaSourceFactory(gateway)
        val plan = PluginPlaybackPlan(
            playbackSessionId = "s1",
            pluginId = "p1",
            title = "ByteSkip Video",
            videoUrl = "https://example.com/v",
            videoSources = listOf(
                PluginVideoSource.Url(
                    url = "https://cdn.example/v.mp4",
                    requestModifier = PluginRequestModifier(allowByteSkip = true, byteSkip = 128),
                ),
            ),
        )
        try {
            factory.build(plan, activeLibass = false)
            fail("Expected SOURCE_UNSUPPORTED")
        } catch (e: PluginRuntimeException) {
            assertEquals(PluginErrorCode.SOURCE_UNSUPPORTED, e.code)
        }
    }

    @Test
    fun `compiles range UnMux into DashMediaSource and non-range UnMux into MergingMediaSource`() {
        val factory = PluginMediaSourceFactory(gateway)
        val rangePlan = PluginPlaybackPlan(
            playbackSessionId = "s-range",
            pluginId = "p1",
            title = "Range UnMux",
            videoUrl = "https://example.com/v",
            durationSeconds = 60,
            videoSources = listOf(
                PluginVideoSource.UrlRange(
                    url = "https://cdn.example/v.mp4",
                    initStart = 0, initEnd = 500, indexStart = 501, indexEnd = 1000,
                    container = "video/mp4", codec = "avc1.640028",
                ),
            ),
            audioSources = listOf(
                PluginAudioSource.UrlRange(
                    url = "https://cdn.example/a.m4a",
                    initStart = 0, initEnd = 300, indexStart = 301, indexEnd = 600,
                    container = "audio/mp4", codec = "mp4a.40.2",
                ),
            ),
        )
        val rangeBuilt = factory.build(rangePlan, activeLibass = true)
        assertTrue(rangeBuilt.mediaSource is DashMediaSource)
        assertFalse(rangeBuilt.isUnMuxVariantSwitchable)

        val nonRangePlan = PluginPlaybackPlan(
            playbackSessionId = "s-merge",
            pluginId = "p1",
            title = "Non-range UnMux",
            videoUrl = "https://example.com/v",
            videoSources = listOf(
                PluginVideoSource.Url(name = "1080p", url = "https://cdn.example/1080.mp4"),
                PluginVideoSource.Url(name = "720p", url = "https://cdn.example/720.mp4"),
            ),
            audioSources = listOf(
                PluginAudioSource.Url(name = "Audio", url = "https://cdn.example/a.m4a"),
            ),
            subtitles = listOf(
                PluginSubtitle(name = "English", url = "https://cdn.example/en.json3", format = "application/json3", language = "en"),
            ),
        )
        val mergeBuilt = factory.build(nonRangePlan, activeLibass = false, selectedVideoIndex = 1)
        assertTrue(mergeBuilt.mediaSource is MergingMediaSource)
        assertTrue(mergeBuilt.isUnMuxVariantSwitchable)
        assertEquals(1, mergeBuilt.selectedVideoIndex)
    }

    @Test
    fun `builds raw HLS and Widevine DRM with L3 retry provider flag`() {
        val mockDrm = mockk<ExoMediaDrm>(relaxed = true)
        var capturedForceL3: Boolean? = null
        val factory = PluginMediaSourceFactory(
            gateway = gateway,
            drmProviderFactory = { forceL3 ->
                capturedForceL3 = forceL3
                ExoMediaDrm.Provider {
                    if (forceL3) mockDrm.setPropertyString("securityLevel", "L3")
                    mockDrm
                }
            },
        )

        val rawHlsPlan = PluginPlaybackPlan(
            playbackSessionId = "s-hls",
            pluginId = "p1",
            title = "Raw HLS",
            videoUrl = "https://example.com/hls",
            videoSources = listOf(
                PluginVideoSource.HlsManifestRaw(
                    url = "https://cdn.example/master.m3u8",
                    manifestText = "#EXTM3U\n#EXT-X-VERSION:3\nchunk0.ts\n",
                    baseUrl = "https://cdn.example/live/master.m3u8",
                ),
            ),
        )
        val hlsBuilt = factory.build(rawHlsPlan, activeLibass = false)
        assertTrue(hlsBuilt.mediaSource is HlsMediaSource)

        val widevinePlan = PluginPlaybackPlan(
            playbackSessionId = "s-wv",
            pluginId = "p1",
            title = "DRM Stream",
            videoUrl = "https://example.com/drm",
            isDrmProtected = true,
            videoSources = listOf(
                PluginVideoSource.Widevine(
                    url = "https://cdn.example/drm.mpd",
                    licenseUrl = "https://license.example/wv",
                    isDash = true,
                ),
            ),
        )
        val wvL1 = factory.build(widevinePlan, activeLibass = false, forceWidevineL3 = false)
        assertNotNull(wvL1.mediaSource)
        assertEquals(false, capturedForceL3)

        val wvL3 = factory.build(widevinePlan, activeLibass = false, forceWidevineL3 = true)
        assertNotNull(wvL3.mediaSource)
        assertEquals(true, capturedForceL3)
    }
}
