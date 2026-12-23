package dev.spatialfin.unified.images

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.request.Options
import dev.jdtech.jellyfin.network.SafeUrlBlockedException
import dev.jdtech.jellyfin.plugins.contract.PluginImageModel
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PluginImageFetcherTest {
    private lateinit var server: MockWebServer
    private lateinit var context: Context

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun `default PluginImageModel blocks private LAN and loopback URLs`() = runTest {
        server.enqueue(MockResponse.Builder().code(200).body("PNG").addHeader("Content-Type", "image/png").build())
        val factory = PluginImageFetcher.Factory(OkHttpClient(), allowLoopbackForTests = true)
        val imageLoader = ImageLoader.Builder(context).build()
        val fetcher = factory.create(
            data = PluginImageModel(
                pluginId = "test-plugin",
                url = server.url("/thumb.png").toString(),
                allowLanAccess = false,
            ),
            options = Options(context),
            imageLoader = imageLoader,
        )

        var blocked = false
        try {
            fetcher.fetch()
        } catch (_: SafeUrlBlockedException) {
            blocked = true
        }
        assertTrue("Expected SafeUrlBlockedException when allowLanAccess=false", blocked)
    }

    @Test
    fun `opted-in LAN PluginImageModel fetches thumbnail successfully`() = runTest {
        server.enqueue(MockResponse.Builder().code(200).body("PNGDATA").addHeader("Content-Type", "image/png").build())
        val factory = PluginImageFetcher.Factory(OkHttpClient(), allowLoopbackForTests = true)
        val imageLoader = ImageLoader.Builder(context).build()
        val fetcher = factory.create(
            data = PluginImageModel(
                pluginId = "lan-plugin",
                url = server.url("/thumb.png").toString(),
                allowLanAccess = true,
            ),
            options = Options(context),
            imageLoader = imageLoader,
        )

        val result = fetcher.fetch()
        assertNotNull("Expected successful FetchResult when allowLanAccess=true", result)
    }
}
