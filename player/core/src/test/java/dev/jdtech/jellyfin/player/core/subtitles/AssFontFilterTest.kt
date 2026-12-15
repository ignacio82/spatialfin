package dev.jdtech.jellyfin.player.core.subtitles

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssFontFilterTest {

    @Test
    fun `isFontAttachment matches font extensions, MIME types, and codecs`() {
        assertTrue(AssFontFilter.isFontAttachment("Roboto-Bold.ttf", "", ""))
        assertTrue(AssFontFilter.isFontAttachment("AnimeAce.OTF", "", ""))
        assertTrue(AssFontFilter.isFontAttachment("NotoSansCJK.ttc", "", ""))
        assertTrue(AssFontFilter.isFontAttachment("unknown.bin", "application/x-truetype-font", ""))
        assertTrue(AssFontFilter.isFontAttachment("unknown.bin", "font/otf", ""))
        assertTrue(AssFontFilter.isFontAttachment("unknown.bin", "", "ttf"))

        assertFalse(AssFontFilter.isFontAttachment("cover.jpg", "image/jpeg", "mjpeg"))
        assertFalse(AssFontFilter.isFontAttachment("chapters.xml", "application/xml", ""))
        assertFalse(AssFontFilter.isFontAttachment("notes.txt", "text/plain", ""))
    }

    @Test
    fun `isValidFontMagic accepts TTF, OTF, TTC, Apple TrueType, Type1 and rejects HTML or truncated bytes`() {
        // TTF: 00 01 00 00
        assertTrue(AssFontFilter.isValidFontMagic(byteArrayOf(0x00, 0x01, 0x00, 0x00, 0x00)))
        // OTF: OTTO
        assertTrue(AssFontFilter.isValidFontMagic("OTTO\u0000\u0000".toByteArray(Charsets.US_ASCII)))
        // TTC: ttcf
        assertTrue(AssFontFilter.isValidFontMagic("ttcf\u0000\u0001".toByteArray(Charsets.US_ASCII)))
        // Apple TrueType: true
        assertTrue(AssFontFilter.isValidFontMagic("true\u0000\u0000".toByteArray(Charsets.US_ASCII)))
        // Type1: typ1 / %!PS
        assertTrue(AssFontFilter.isValidFontMagic("typ1\u0000\u0000".toByteArray(Charsets.US_ASCII)))
        assertTrue(AssFontFilter.isValidFontMagic("%!PS-AdobeFont".toByteArray(Charsets.US_ASCII)))

        // Reject HTML / JSON / short buffers
        assertFalse(AssFontFilter.isValidFontMagic("<html>404</html>".toByteArray(Charsets.US_ASCII)))
        assertFalse(AssFontFilter.isValidFontMagic("{\"error\":401}".toByteArray(Charsets.US_ASCII)))
        assertFalse(AssFontFilter.isValidFontMagic(byteArrayOf(0x00, 0x01, 0x00)))
        assertFalse(AssFontFilter.isValidFontMagic(byteArrayOf()))
    }
}
