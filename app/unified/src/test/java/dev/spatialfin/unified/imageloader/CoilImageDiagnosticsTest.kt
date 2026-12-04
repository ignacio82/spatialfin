package dev.spatialfin.unified.imageloader

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CoilImageDiagnosticsTest {
    @Test
    fun `sanitizeArtworkDataForLog strips query parameters and URI userinfo`() {
        val raw = "https://alice:s3cr3t@media.example.com:8096/Items/abc/Images/Primary?tag=123&api_key=xyz"
        val sanitized = CoilImageDiagnosticsListener.sanitizeArtworkDataForLog(Uri.parse(raw))

        assertEquals("https://media.example.com:8096/Items/abc/Images/Primary", sanitized)
        assertFalse(sanitized.contains("alice"))
        assertFalse(sanitized.contains("s3cr3t"))
        assertFalse(sanitized.contains("api_key"))
        assertFalse(sanitized.contains("xyz"))
    }

    @Test
    fun `sanitizeArtworkDataForLog redacts file and content paths`() {
        assertEquals(
            "file://<local>",
            CoilImageDiagnosticsListener.sanitizeArtworkDataForLog(
                Uri.parse("file:///data/user/0/dev.spatialfin/files/images/1/primary")
            ),
        )
        assertEquals(
            "content://<local>",
            CoilImageDiagnosticsListener.sanitizeArtworkDataForLog(
                Uri.parse("content://media/external/images/42")
            ),
        )
    }
}
