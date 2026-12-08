package dev.spatialfin.companion.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WearCredentialsCompatTest {

    @Test
    fun `legacy credentials JSON without allowOtherUsersRemoteControl decodes as false`() {
        val legacyJson =
            """{"serverUrl":"http://jf.local","accessToken":"tok","userId":"u1","deviceId":"d1","serverId":"s1"}"""
        val decoded = WearProtocolCodec.decodeCredentials(legacyJson.encodeToByteArray())
        assertEquals("http://jf.local", decoded.serverUrl)
        assertEquals("u1", decoded.userId)
        assertFalse(decoded.allowOtherUsersRemoteControl)
    }

    @Test
    fun `credentials round-trip preserves allowOtherUsersRemoteControl true`() {
        val creds = WearCredentials(
            serverUrl = "http://jf.local",
            accessToken = "tok",
            userId = "u1",
            deviceId = "d1",
            serverId = "s1",
            allowOtherUsersRemoteControl = true,
        )
        val encoded = WearProtocolCodec.encodeCredentials(creds)
        val decoded = WearProtocolCodec.decodeCredentials(encoded)
        assertTrue(decoded.allowOtherUsersRemoteControl)
    }
}
