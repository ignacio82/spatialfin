package dev.jdtech.jellyfin.plugins.runtime

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.jdtech.jellyfin.plugins.contract.PluginNetworkPolicy
import dev.jdtech.jellyfin.plugins.runtime.bridge.RealHttpBridge
import dev.jdtech.jellyfin.security.ContentKeyManager
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RealHttpBridgeTest {
    private lateinit var server: MockWebServer
    private lateinit var factory: PluginNetworkClientFactory

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val keyManager = mockk<ContentKeyManager>(relaxed = true)
        val prefs = mockk<AppPreferences>(relaxed = true)
        every { prefs.isMainProcess } returns true
        val vault = PluginAuthVault(ctx, keyManager, prefs)
        factory = PluginNetworkClientFactory(OkHttpClient(), vault).apply {
            allowLoopbackForTests = true
        }
    }

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun `allowUrls enforces dot-boundary suffix matching and strips schemes or ports`() {
        val allow = listOf("https://api.example.com:8443/v1", "*.cdn.org", "tube.local.")
        assertTrue(PluginNetworkClientFactory.matchesAllowUrls("api.example.com", allow))
        assertTrue(PluginNetworkClientFactory.matchesAllowUrls("sub.api.example.com", allow))
        assertTrue(PluginNetworkClientFactory.matchesAllowUrls("edge.cdn.org", allow))
        assertTrue(PluginNetworkClientFactory.matchesAllowUrls("tube.local", allow))
        assertFalse(PluginNetworkClientFactory.matchesAllowUrls("evil-example.com", allow))
        assertFalse(PluginNetworkClientFactory.matchesAllowUrls("notcdn.org", allow))
    }

    @Test
    fun `blocks loopback by default when allowLanAccess is false`() {
        server.enqueue(MockResponse.Builder().code(200).body("ok").build())
        val bridge = RealHttpBridge(
            policy = PluginNetworkPolicy(
                pluginId = "pub",
                allowUrls = listOf(server.hostName, "localhost", "127.0.0.1"),
                allowLanAccess = false,
            ),
            clientFactory = factory,
            activeCallTracker = ActiveCallTracker(),
        )
        val respJson = bridge.request("GET", server.url("/test").toString(), "{}", null, false)
        val obj = Json.parseToJsonElement(respJson).jsonObject
        assertEquals("SSRF_BLOCKED", obj["errorCode"]?.jsonPrimitive?.content)
    }

    @Test
    fun `treats m3u8 and js as UTF-8 text scrubs Set-Cookie and executes parallel batch`() {
        server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse =
                when (request.target) {
                    "/playlist.m3u8" -> MockResponse.Builder()
                        .code(200)
                        .body("#EXTM3U\n#EXT-X-VERSION:3\n")
                        .addHeader("Content-Type", "application/vnd.apple.mpegurl")
                        .addHeader("Set-Cookie", "secret=1; HttpOnly")
                        .addHeader("X-Custom", "v1")
                        .build()
                    "/app.js" -> MockResponse.Builder()
                        .code(200)
                        .body("console.log('hi');")
                        .addHeader("Content-Type", "application/javascript")
                        .build()
                    else -> MockResponse.Builder().code(404).build()
                }
        }
        val bridge = RealHttpBridge(
            policy = PluginNetworkPolicy(
                pluginId = "lan",
                allowUrls = listOf("*"),
                allowLanAccess = true,
            ),
            clientFactory = factory,
            activeCallTracker = ActiveCallTracker(),
        )
        val reqs = """[
            {"method":"GET","url":"${server.url("/playlist.m3u8")}"},
            {"method":"GET","url":"${server.url("/app.js")}"},
            {"method":"DUMMY"}
        ]"""
        val arr = Json.parseToJsonElement(bridge.batchExecute(reqs)).jsonArray
        assertEquals(3, arr.size)
        val first = arr[0].jsonObject
        assertFalse(first["base64"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(first["body"]!!.jsonPrimitive.content.contains("#EXTM3U"))
        assertNull(first["headers"]!!.jsonObject["set-cookie"])
        assertEquals("v1", first["headers"]!!.jsonObject["x-custom"]!!.jsonPrimitive.content)
        val second = arr[1].jsonObject
        assertFalse(second["base64"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(second["body"]!!.jsonPrimitive.content.contains("console.log"))
    }
}
