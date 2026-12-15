package dev.jdtech.jellyfin.player.core.subtitles

import androidx.media3.common.MimeTypes
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LibassSubtitleHelperTest {

    @Test
    fun `isLibassCompatibleMime accepts SSA, ASS, SRT, VTT, TX3G, TTML and rejects PGS and Media3 cues`() {
        assertTrue(LibassSubtitleHelper.isLibassCompatibleMime(MimeTypes.TEXT_SSA))
        assertTrue(LibassSubtitleHelper.isLibassCompatibleMime("text/x-ssa"))
        assertTrue(LibassSubtitleHelper.isLibassCompatibleMime(MimeTypes.APPLICATION_SUBRIP))
        assertTrue(LibassSubtitleHelper.isLibassCompatibleMime(MimeTypes.TEXT_VTT))
        assertTrue(LibassSubtitleHelper.isLibassCompatibleMime(MimeTypes.APPLICATION_TX3G))
        assertTrue(LibassSubtitleHelper.isLibassCompatibleMime("application/x-quicktime-tx3g"))
        assertTrue(LibassSubtitleHelper.isLibassCompatibleMime(MimeTypes.APPLICATION_TTML))

        assertFalse(LibassSubtitleHelper.isLibassCompatibleMime(MimeTypes.APPLICATION_PGS))
        assertFalse(LibassSubtitleHelper.isLibassCompatibleMime(MimeTypes.APPLICATION_VOBSUB))
        assertFalse(LibassSubtitleHelper.isLibassCompatibleMime("application/x-media3-cues"))
        assertFalse(LibassSubtitleHelper.isLibassCompatibleMime(null))
    }
}
