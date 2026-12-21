package dev.jdtech.jellyfin.network

import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SafeUrlPolicyNetworkBindingTest {

    @Test
    fun `strict private LAN validator accepts RFC 1918 and ULA but rejects CGNAT, link-local, loopback, and public`() {
        assertTrue(SafeUrlPolicy.isStrictPrivateLanOrUlaAddress(InetAddress.getByName("192.168.43.1")))
        assertTrue(SafeUrlPolicy.isStrictPrivateLanOrUlaAddress(InetAddress.getByName("10.0.0.5")))
        assertTrue(SafeUrlPolicy.isStrictPrivateLanOrUlaAddress(InetAddress.getByName("172.16.0.1")))
        assertTrue(SafeUrlPolicy.isStrictPrivateLanOrUlaAddress(InetAddress.getByName("fd12:3456:789a::1")))

        // CGNAT 100.64.0.0/10 must be rejected for Local Watch Together
        assertFalse(SafeUrlPolicy.isStrictPrivateLanOrUlaAddress(InetAddress.getByName("100.64.0.1")))
        assertFalse(SafeUrlPolicy.isStrictPrivateLanOrUlaAddress(InetAddress.getByName("100.127.255.254")))
        // Link-local, loopback, public rejected
        assertFalse(SafeUrlPolicy.isStrictPrivateLanOrUlaAddress(InetAddress.getByName("169.254.169.254")))
        assertFalse(SafeUrlPolicy.isStrictPrivateLanOrUlaAddress(InetAddress.getByName("127.0.0.1")))
        assertFalse(SafeUrlPolicy.isStrictPrivateLanOrUlaAddress(InetAddress.getByName("8.8.8.8")))
    }

    @Test
    fun `validateStrictPrivateLanHostIp throws on CGNAT and hostname`() {
        try {
            SafeUrlPolicy.validateStrictPrivateLanHostIp("100.64.1.2")
            fail("Expected SafeUrlBlockedException for CGNAT")
        } catch (_: SafeUrlBlockedException) {
            // expected
        }
        try {
            SafeUrlPolicy.validateStrictPrivateLanHostIp("example.com")
            fail("Expected SafeUrlBlockedException for non-literal hostname")
        } catch (_: SafeUrlBlockedException) {
            // expected
        }
    }

    @Test
    fun `GuardedSocketFactory invokes networkBinder before connect and includes binder in equals and hashCode`() {
        val bindCalls = AtomicInteger(0)
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse(code = 200, body = "ok"))
            val binderA: (Socket) -> Unit = { bindCalls.incrementAndGet() }
            val binderB: (Socket) -> Unit = { bindCalls.incrementAndGet() }

            val clientA = OkHttpClient.Builder()
                .withSsrfGuard(
                    policy = UrlTargetPolicy.PRIVATE_LAN_ONLY,
                    allowLoopbackForTests = true,
                    maxRedirects = 0,
                    networkBinder = binderA,
                )
                .build()
            val clientB = clientA
                .newBuilderWithSsrfGuard(
                    policy = UrlTargetPolicy.PRIVATE_LAN_ONLY,
                    allowLoopbackForTests = true,
                    maxRedirects = 0,
                    networkBinder = binderB,
                )
                .build()

            assertNotEquals(clientA.socketFactory, clientB.socketFactory)

            val resp = clientA.newCall(
                Request.Builder().url("http://127.0.0.1:${server.port}/ping").build(),
            ).execute()
            resp.use {
                assertEquals(200, it.code)
                assertEquals("ok", it.body.string())
            }
            assertTrue("Expected networkBinder to be called before connect", bindCalls.get() >= 1)
        } finally {
            server.close()
        }
    }

    @Test
    fun `maxRedirects zero does not follow HTTP redirects`() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse(
                    code = 302,
                    headers = okhttp3.Headers.headersOf("Location", "http://127.0.0.1:${server.port}/next"),
                ),
            )
            server.enqueue(MockResponse(code = 200, body = "should-not-follow"))
            val client = OkHttpClient.Builder()
                .withSsrfGuard(
                    policy = UrlTargetPolicy.PRIVATE_LAN_ONLY,
                    allowLoopbackForTests = true,
                    maxRedirects = 0,
                )
                .build()
            client.newCall(Request.Builder().url("http://127.0.0.1:${server.port}/start").build()).execute().use { resp ->
                assertEquals(302, resp.code)
            }
            assertEquals(1, server.requestCount)
        } finally {
            server.close()
        }
    }
}
