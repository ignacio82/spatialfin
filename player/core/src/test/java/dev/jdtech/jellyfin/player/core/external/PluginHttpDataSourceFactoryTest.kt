package dev.jdtech.jellyfin.player.core.external

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import dev.jdtech.jellyfin.network.SafeUrlBlockedException
import dev.jdtech.jellyfin.plugins.contract.PluginNetworkPolicy
import dev.jdtech.jellyfin.plugins.contract.PluginRequestModifier
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PluginHttpDataSourceFactoryTest {

    private lateinit var originServer: MockWebServer
    private lateinit var otherServer: MockWebServer

    @Before
    fun setUp() {
        PluginHttpDataSourceFactory.resetForTests()
        originServer = MockWebServer().apply { start() }
        otherServer = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        originServer.close()
        otherServer.close()
        PluginHttpDataSourceFactory.resetForTests()
    }

    @Test
    fun `blocks loopback and RFC1918 when allowLanAccess is false`() {
        val factory = PluginHttpDataSourceFactory.createForPlugin(
            policy = PluginNetworkPolicy(pluginId = "p1", allowLanAccess = false),
            allowLoopbackForTests = true, // Ignored under PUBLIC_INTERNET_ONLY!
        )
        val ds = factory.createDataSource()
        try {
            ds.open(DataSpec(Uri.parse(originServer.url("/video.mp4").toString())))
            fail("Expected SafeUrlBlockedException for loopback under PUBLIC_INTERNET_ONLY")
        } catch (t: Throwable) {
            val causes = generateSequence<Throwable>(t) { it.cause }.toList()
            assertTrue("Expected SafeUrlBlockedException in chain: $causes", causes.any { it is SafeUrlBlockedException })
        } finally {
            runCatching { ds.close() }
        }
    }

    @Test
    fun `attaches URI-keyed modifier and host-scoped auth headers and strips auth on cross-origin redirect`() {
        otherServer.enqueue(MockResponse(code = 200, body = "payload"))
        val redirectTarget = otherServer.url("/cdn/chunk.ts").toString()
        originServer.enqueue(
            MockResponse.Builder()
                .code(302)
                .addHeader("Location", redirectTarget)
                .build(),
        )

        val originUrl = originServer.url("/stream/video.mp4").toString()
        val originHost = originServer.hostName.lowercase()
        val factory = PluginHttpDataSourceFactory.createForPlugin(
            policy = PluginNetworkPolicy(pluginId = "p1", allowLanAccess = true, useAuth = true),
            requestModifiersByUriPrefix = mapOf(
                originServer.url("/stream/").toString() to PluginRequestModifier(
                    headers = mapOf("Referer" to "https://player.example/", "X-Custom" to "ok"),
                ),
            ),
            scopedAuthHeadersByHost = mapOf(
                originHost to mapOf("Authorization" to "Bearer top-secret", "Cookie" to "sid=123"),
            ),
            allowLoopbackForTests = true,
        )

        val ds = factory.createDataSource()
        try {
            ds.open(DataSpec(Uri.parse(originUrl)))
        } finally {
            ds.close()
        }

        val req1 = originServer.takeRequest()
        assertEquals("https://player.example/", req1.headers["Referer"])
        assertEquals("ok", req1.headers["X-Custom"])
        assertEquals("Bearer top-secret", req1.headers["Authorization"])
        assertEquals("sid=123", req1.headers["Cookie"])

        // Cross-origin redirect target must NOT receive Authorization or Cookie
        val req2 = otherServer.takeRequest()
        assertNull("Authorization must be stripped on cross-origin redirect", req2.headers["Authorization"])
        assertNull("Cookie must be stripped on cross-origin redirect", req2.headers["Cookie"])
    }
}
