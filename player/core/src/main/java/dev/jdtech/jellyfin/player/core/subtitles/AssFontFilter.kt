package dev.jdtech.jellyfin.player.core.subtitles

/**
 * Shared filter and magic-byte validator for embedded ASS/SSA font attachments.
 */
object AssFontFilter {

    /**
     * Returns true if the attachment's filename, MIME type, or codec indicates a font file
     * supported by libass/FreeType (TTF, OTF, TTC, OTC, or generic font MIME).
     */
    fun isFontAttachment(fileName: String, mimeType: String, codec: String): Boolean {
        val nameL = fileName.lowercase()
        val mimeL = mimeType.lowercase()
        val codecL = codec.lowercase()
        return mimeL.contains("font") ||
            mimeL.contains("truetype") ||
            mimeL.contains("opentype") ||
            nameL.endsWith(".ttf") ||
            nameL.endsWith(".otf") ||
            nameL.endsWith(".ttc") ||
            nameL.endsWith(".otc") ||
            codecL.contains("ttf") ||
            codecL.contains("otf")
    }

    /**
     * Validates that [bytes] begins with a known TrueType/OpenType/TTC/Type1 header signature
     * so HTML error pages, 404 JSON payloads, or truncated blobs are never fed to libass or
     * persisted to disk.
     */
    fun isValidFontMagic(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        val b3 = bytes[3].toInt() and 0xFF
        // TrueType (0x00010000)
        if (b0 == 0x00 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00) return true
        // OpenType CFF ('OTTO')
        if (b0 == 'O'.code && b1 == 'T'.code && b2 == 'T'.code && b3 == 'O'.code) return true
        // TrueType Collection ('ttcf')
        if (b0 == 't'.code && b1 == 't'.code && b2 == 'c'.code && b3 == 'f'.code) return true
        // Apple TrueType ('true')
        if (b0 == 't'.code && b1 == 'r'.code && b2 == 'u'.code && b3 == 'e'.code) return true
        // PostScript Type 1 ('typ1' or '%!PS' or PFB 0x80 0x01)
        if (b0 == 't'.code && b1 == 'y'.code && b2 == 'p'.code && b3 == '1'.code) return true
        if (b0 == '%'.code && b1 == '!'.code && b2 == 'P'.code && b3 == 'S'.code) return true
        if (b0 == 0x80 && b1 == 0x01) return true
        return false
    }
}
