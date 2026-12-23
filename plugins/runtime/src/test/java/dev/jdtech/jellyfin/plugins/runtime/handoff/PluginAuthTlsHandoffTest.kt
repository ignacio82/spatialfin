package dev.jdtech.jellyfin.plugins.runtime.handoff

import dev.jdtech.jellyfin.plugins.contract.AuthCaptureRequest
import dev.jdtech.jellyfin.plugins.contract.AuthHandoffQrData
import dev.jdtech.jellyfin.plugins.contract.CapturedAuthBundle
import dev.jdtech.jellyfin.plugins.contract.CapturedCookie
import dev.jdtech.jellyfin.plugins.contract.InteractionMode
import java.net.InetAddress
import java.net.URLDecoder
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginAuthTlsHandoffTest {

    private fun parseQr(qr: String): AuthHandoffQrData {
        val params = qr.substringAfter('?').split('&').associate {
            val k = URLDecoder.decode(it.substringBefore('='), "UTF-8")
            val v = URLDecoder.decode(it.substringAfter('='), "UTF-8")
            k to v
        }
        return AuthHandoffQrData(
            ip = params.getValue("ip"),
            port = params.getValue("port").toInt(),
            spkiPinSha256B64Url = params.getValue("pin"),
            tokenHex = params.getValue("token"),
            pluginId = params.getValue("plugin"),
            mode = InteractionMode.valueOf(params.getValue("mode")),
        )
    }

    @Test
    fun `completes SPKI-pinned TLS auth handoff, enforces single-claim spec, and rejects wrong pin`() = runBlocking {
        val server = PluginAuthTlsHandoffServerImpl(
            addressSupplier = { InetAddress.getByName("127.0.0.1") },
            scanTtlMs = 30_000L,
            completionLeaseMs = 30_000L,
        )
        val client = PluginAuthTlsHandoffClientImpl(allowLoopbackForTests = true)

        val request = AuthCaptureRequest(
            requestId = "req-1",
            pluginId = "demo.plugin",
            pluginName = "Demo Plugin",
            mode = InteractionMode.LOGIN,
            url = "https://auth.example.com/login",
            allowUrls = listOf("auth.example.com"),
        )

        val (info, awaiter) = server.startSession(request, "Living Room TV").getOrThrow()
        val qr = parseQr(info.qrPayload)
        val serverDeferred = async { awaiter() }

        // 1. Wrong SPKI pin is rejected before HTTP exchange
        val wrongPinQr = qr.copy(spkiPinSha256B64Url = "A".repeat(43))
        val wrongPinRes = client.fetchSpec(wrongPinQr)
        assertTrue("Expected wrong SPKI pin to fail", wrongPinRes.isFailure)

        // 2. Valid pin & token claims /handoff/spec once
        val spec = client.fetchSpec(qr).getOrThrow()
        assertEquals("demo.plugin", spec.pluginId)
        assertEquals("Living Room TV", spec.deviceName)
        assertEquals("https://auth.example.com/login", spec.url)

        // 3. Second /handoff/spec claim is rejected (409 Conflict)
        val secondClaim = client.fetchSpec(qr)
        assertTrue("Expected second GET /handoff/spec to fail with 409", secondClaim.isFailure)

        // 4. Submit captured bundle
        val bundle = CapturedAuthBundle(
            cookies = listOf(CapturedCookie("SID", "tok-xyz", "auth.example.com")),
            headers = mapOf("X-Session" to "abc"),
            userAgent = "SpatialFinTest/1.0",
        )
        client.submitBundle(qr, bundle).getOrThrow()

        val received = serverDeferred.await().getOrThrow()
        assertEquals(1, received.cookies.size)
        assertEquals("tok-xyz", received.cookies.first().value)
        assertEquals("abc", received.headers["X-Session"])
    }

    @Test
    fun `locks out after 5 invalid tokens`() = runBlocking {
        val server = PluginAuthTlsHandoffServerImpl(
            addressSupplier = { InetAddress.getByName("127.0.0.1") },
            scanTtlMs = 30_000L,
            completionLeaseMs = 30_000L,
        )
        val client = PluginAuthTlsHandoffClientImpl(allowLoopbackForTests = true)
        val request = AuthCaptureRequest(
            requestId = "req-2",
            pluginId = "demo.plugin",
            pluginName = "Demo Plugin",
            mode = InteractionMode.CAPTCHA,
            url = "https://auth.example.com/captcha",
        )

        val (info, awaiter) = server.startSession(request, "TV").getOrThrow()
        val qr = parseQr(info.qrPayload)
        val serverDeferred = async { awaiter() }

        val badQr = qr.copy(tokenHex = "0".repeat(48))
        repeat(PluginAuthTlsHandoffServerImpl.MAX_FAILED_ATTEMPTS) {
            val res = client.fetchSpec(badQr)
            assertTrue(res.isFailure)
        }
        val lockedOut = serverDeferred.await()
        assertTrue("Expected server to fail closed after 5 bad token attempts", lockedOut.isFailure)
    }
}
