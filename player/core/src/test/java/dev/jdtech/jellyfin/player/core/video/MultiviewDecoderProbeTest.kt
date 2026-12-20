package dev.jdtech.jellyfin.player.core.video

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiviewDecoderProbeTest {

    @Test
    fun `evaluateCodecs returns true only for hardware non-encoder video mv-hevc decoders`() {
        // Software-only MV-HEVC decoder -> false
        assertFalse(
            MultiviewDecoderProbe.evaluateCodecs(
                listOf(
                    MultiviewDecoderProbe.CodecDescriptor(
                        name = "c2.android.mvhevc.decoder",
                        isEncoder = false,
                        isSoftwareOnly = true,
                        supportedTypes = listOf("video/mv-hevc"),
                    ),
                ),
            ),
        )
        // Encoder only -> false
        assertFalse(
            MultiviewDecoderProbe.evaluateCodecs(
                listOf(
                    MultiviewDecoderProbe.CodecDescriptor(
                        name = "c2.vendor.mvhevc.encoder",
                        isEncoder = true,
                        isSoftwareOnly = false,
                        supportedTypes = listOf("video/mv-hevc"),
                    ),
                ),
            ),
        )
        // Pixel 11 Pro Fold (yogi) single-layer HEVC only -> false
        assertFalse(
            MultiviewDecoderProbe.evaluateCodecs(
                listOf(
                    MultiviewDecoderProbe.CodecDescriptor(
                        name = "c2.google.hevc.decoder",
                        isEncoder = false,
                        isSoftwareOnly = false,
                        supportedTypes = listOf("video/hevc"),
                    ),
                ),
            ),
        )
        // Hardware MV-HEVC decoder -> true
        assertTrue(
            MultiviewDecoderProbe.evaluateCodecs(
                listOf(
                    MultiviewDecoderProbe.CodecDescriptor(
                        name = "c2.vendor.mvhevc.decoder",
                        isEncoder = false,
                        isSoftwareOnly = false,
                        supportedTypes = listOf("video/hevc", "video/mv-hevc"),
                    ),
                ),
            ),
        )
    }
}
