package dev.jdtech.jellyfin.player.core.external

import org.junit.Assert.assertTrue
import org.junit.Test

class HlsManifestUriRewriterTest {

    @Test
    fun `rewrites relative playlist lines and quoted tag URIs against base URL`() {
        val raw = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English",URI="audio/en.m3u8"
            #EXT-X-KEY:METHOD=AES-128,URI="../keys/k1.key"
            #EXT-X-MAP:URI="init.mp4"
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,AUDIO="aud"
            720p/index.m3u8?token=abc
            https://other.cdn.example/already-absolute.m3u8
        """.trimIndent()

        val rewritten = HlsManifestUriRewriter.rewrite(
            manifestText = raw,
            baseUrl = "https://stream.example.com/live/v1/master.m3u8",
        )

        assertTrue(rewritten.contains("""URI="https://stream.example.com/live/v1/audio/en.m3u8""""))
        assertTrue(rewritten.contains("""URI="https://stream.example.com/live/keys/k1.key""""))
        assertTrue(rewritten.contains("""URI="https://stream.example.com/live/v1/init.mp4""""))
        assertTrue(rewritten.contains("https://stream.example.com/live/v1/720p/index.m3u8?token=abc"))
        assertTrue(rewritten.contains("https://other.cdn.example/already-absolute.m3u8"))
    }
}
