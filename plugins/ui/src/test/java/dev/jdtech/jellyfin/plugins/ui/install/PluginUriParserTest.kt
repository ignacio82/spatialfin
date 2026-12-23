package dev.jdtech.jellyfin.plugins.ui.install

import dev.jdtech.jellyfin.plugins.contract.InteractionMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginUriParserTest {

    @Test
    fun `parses https, grayjay paste, and spatialfin deep links`() {
        val https = PluginUriParser.parse("https://plugins.example.com/demo/manifest.json")
        assertTrue(https is ParsedPluginUri.ManifestInstall)
        assertEquals("https://plugins.example.com/demo/manifest.json", (https as ParsedPluginUri.ManifestInstall).manifestUrl)

        val grayjay = PluginUriParser.parse("grayjay://plugin/https://plugins.example.com/demo/manifest.json")
        assertTrue(grayjay is ParsedPluginUri.ManifestInstall)
        assertEquals("grayjay", (grayjay as ParsedPluginUri.ManifestInstall).sourceScheme)
        assertEquals("https://plugins.example.com/demo/manifest.json", grayjay.manifestUrl)

        val grayjayQuery = PluginUriParser.parse("grayjay://plugin?url=https%3A%2F%2Fplugins.example.com%2Fdemo%2Fmanifest.json")
        assertTrue(grayjayQuery is ParsedPluginUri.ManifestInstall)
        assertEquals("grayjay", (grayjayQuery as ParsedPluginUri.ManifestInstall).sourceScheme)
        assertEquals("https://plugins.example.com/demo/manifest.json", grayjayQuery.manifestUrl)

        val spatialfin = PluginUriParser.parse("spatialfin://plugin?url=https%3A%2F%2Fplugins.example.com%2Fmanifest.json")
        assertTrue(spatialfin is ParsedPluginUri.ManifestInstall)
        assertEquals("https://plugins.example.com/manifest.json", (spatialfin as ParsedPluginUri.ManifestInstall).manifestUrl)
    }

    @Test
    fun `parseOsDeepLink accepts only spatialfin plugin links and never grayjay`() {
        assertEquals(
            "https://plugins.example.com/m.json",
            PluginUriParser.parseOsDeepLink("spatialfin://plugin?url=https%3A%2F%2Fplugins.example.com%2Fm.json"),
        )
        assertNull(PluginUriParser.parseOsDeepLink("grayjay://plugin/https://plugins.example.com/m.json"))
        assertNull(PluginUriParser.parseOsDeepLink("spatialfin://plugin?url=http://insecure.example/m.json"))
    }

    @Test
    fun `rejects insecure and dangerous schemes`() {
        for (bad in listOf(
            "http://example.com/manifest.json",
            "file:///data/local/tmp/manifest.json",
            "javascript:alert(1)",
            "content://provider/manifest.json",
            "grayjay://plugin/http://insecure.example/m.json",
        )) {
            assertTrue("Expected Invalid for $bad", PluginUriParser.parse(bad) is ParsedPluginUri.Invalid)
        }
    }

    @Test
    fun `parses valid sfauth v1 QR payload`() {
        val pin = "A".repeat(43)
        val token = "0123456789abcdef0123456789abcdef"
        val parsed = PluginUriParser.parse(
            "sfauth://v1?ip=192.168.1.42&port=44321&pin=$pin&token=$token&plugin=demo.plugin&mode=CAPTCHA",
        )
        assertTrue(parsed is ParsedPluginUri.AuthHandoff)
        val data = (parsed as ParsedPluginUri.AuthHandoff).data
        assertEquals("192.168.1.42", data.ip)
        assertEquals(44321, data.port)
        assertEquals(pin, data.spkiPinSha256B64Url)
        assertEquals(token, data.tokenHex)
        assertEquals("demo.plugin", data.pluginId)
        assertEquals(InteractionMode.CAPTCHA, data.mode)
    }
}
