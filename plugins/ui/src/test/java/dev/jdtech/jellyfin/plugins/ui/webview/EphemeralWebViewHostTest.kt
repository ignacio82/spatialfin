package dev.jdtech.jellyfin.plugins.ui.webview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EphemeralWebViewHostTest {

    @Test
    fun `blocks dangerous schemes and RFC1918 unless allowLanAccess is enabled`() {
        assertFalse(EphemeralWebViewPolicy.isTopLevelNavigationAllowed("file:///etc/passwd", allowLanAccess = true))
        assertFalse(EphemeralWebViewPolicy.isTopLevelNavigationAllowed("content://media/1", allowLanAccess = true))
        assertFalse(EphemeralWebViewPolicy.isTopLevelNavigationAllowed("javascript:alert(1)", allowLanAccess = true))
        assertFalse(EphemeralWebViewPolicy.isTopLevelNavigationAllowed("data:text/html,hi", allowLanAccess = true))
        assertFalse(EphemeralWebViewPolicy.isTopLevelNavigationAllowed("http://192.168.1.5/login", allowLanAccess = false))
        assertFalse(EphemeralWebViewPolicy.isTopLevelNavigationAllowed("https://127.0.0.1/login", allowLanAccess = false))
        assertTrue(EphemeralWebViewPolicy.isTopLevelNavigationAllowed("https://93.184.216.34/login", allowLanAccess = false))
        assertTrue(EphemeralWebViewPolicy.isTopLevelNavigationAllowed("http://192.168.1.5/login", allowLanAccess = true))
    }

    @Test
    fun `restricts cookie capture to declared allowUrls domains and supports cookiesExclHttpOnly filter`() {
        assertTrue(EphemeralWebViewPolicy.isDomainAllowedForCapture("sub.example.com", listOf(".example.com"), "https://example.com"))
        assertFalse(EphemeralWebViewPolicy.isDomainAllowedForCapture("evil.com", listOf(".example.com"), "https://example.com"))

        val parsed = EphemeralWebViewPolicy.parseCookieHeader(
            rawCookieHeader = "SID=secret1; PREF=dark; CSRF=tok2",
            domain = "example.com",
            cookiesToFind = listOf("SID", "CSRF"),
            excludedNames = setOf("sid"),
        )
        assertEquals(1, parsed.size)
        assertEquals("CSRF", parsed.first().name)
        assertEquals("tok2", parsed.first().value)
    }
}
