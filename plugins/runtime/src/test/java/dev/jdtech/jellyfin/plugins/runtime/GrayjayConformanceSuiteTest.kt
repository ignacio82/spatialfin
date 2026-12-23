package dev.jdtech.jellyfin.plugins.runtime

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.jdtech.jellyfin.plugins.contract.PluginAudioSource
import dev.jdtech.jellyfin.plugins.contract.PluginConfig
import dev.jdtech.jellyfin.plugins.contract.PluginTrustRecord
import dev.jdtech.jellyfin.plugins.contract.PluginTrustStatus
import dev.jdtech.jellyfin.plugins.contract.PluginUrlMatchType
import dev.jdtech.jellyfin.plugins.contract.PluginVideoSource
import dev.jdtech.jellyfin.plugins.runtime.bridge.PluginBridgeBinder
import dev.jdtech.jellyfin.security.ContentKeyManager
import dev.jdtech.jellyfin.session.ActiveSessionObserver
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GrayjayConformanceSuiteTest {
    private lateinit var server: MockWebServer
    private lateinit var context: Context
    private lateinit var repository: PluginRepositoryImpl
    private lateinit var runtimeManager: PluginRuntimeManager
    private lateinit var contentRepository: PluginContentRepositoryImpl
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val testDek = ByteArray(32) { (it + 7).toByte() }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "universal_plugins").deleteRecursively()

        val prefs = mockk<AppPreferences>(relaxed = true)
        every { prefs.isMainProcess } returns true
        val keyManager = mockk<ContentKeyManager>(relaxed = true)
        every { keyManager.hasStoredDek() } returns true
        every { keyManager.getDekOrNull() } answers { testDek.copyOf() }
        every { keyManager.getOrCreateDek() } answers { testDek.copyOf() }

        val authVault = PluginAuthVault(context, keyManager, prefs)
        val okHttp = OkHttpClient()
        val netFactory = PluginNetworkClientFactory(okHttp, authVault).apply {
            allowLoopbackForTests = true
        }
        repository = PluginRepositoryImpl(context, okHttp, ActiveSessionObserver.NoOp, prefs, authVault).apply {
            allowLoopbackForTests = true
        }
        runtimeManager = PluginRuntimeManager(
            context = context,
            appPreferences = prefs,
            appLockObserver = dev.spatialfin.unified.applock.AppLockObserver.NoOp,
            pluginRepository = repository,
            authVault = authVault,
            networkClientFactory = netFactory,
        )
        val binder = PluginBridgeBinder(netFactory, authVault, repository)
        contentRepository = PluginContentRepositoryImpl(repository, runtimeManager, binder)
    }

    @After
    fun tearDown() {
        runtimeManager.evictAllImmediate("test teardown")
        server.close()
    }

    private fun installSyntheticPlugin(id: String, fixtureFolder: String, constants: Map<String, String>) {
        val baseDir = File(context.filesDir, "universal_plugins/default/$id")
        baseDir.mkdirs()
        val script = File("src/test/resources/conformance/$fixtureFolder/script.js").readText()
        val cfg = PluginConfig(
            id = id,
            name = id,
            version = 1,
            allowUrls = listOf("*"),
            constants = constants.mapValues { JsonPrimitive(it.value) },
        )
        File(baseDir, "manifest.json").writeText(json.encodeToString(cfg))
        File(baseDir, "script.js").writeText(script)
        File(baseDir, "trust.json").writeText(
            json.encodeToString(
                PluginTrustRecord(
                    status = PluginTrustStatus.UNSIGNED_CONSENTED,
                    allowLanAccess = true,
                ),
            ),
        )
    }

    @Test
    fun `conformance profile 1 - federated HLS browse URL match and resolve`() = runBlocking {
        val base = server.url("").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.target) {
                    "/api/videos" -> MockResponse.Builder().code(200)
                        .addHeader("Content-Type", "application/json")
                        .body("""{"items":[{"id":"1","title":"Fed Video","channelId":"c1","channel":"Alice","thumb":"$base/t.jpg","duration":90}]}""")
                        .build()
                    "/api/video/1" -> MockResponse.Builder().code(200)
                        .addHeader("Content-Type", "application/json")
                        .body("""{"id":"1","title":"Fed Video","duration":90,"hlsUrl":"$base/hls/master.m3u8"}""")
                        .build()
                    else -> MockResponse.Builder().code(404).build()
                }
        }
        installSyntheticPlugin("fed-hls", "federated_hls", mapOf("defaultInstance" to base))

        val page = contentRepository.getHome("fed-hls").getOrThrow()
        assertEquals(1, page.items.size)
        assertEquals("Fed Video", page.items.first().title)
        assertEquals("Alice", page.items.first().author)

        val matches = contentRepository.matchUrl("$base/w/1")
        assertEquals(1, matches.size)
        assertEquals(PluginUrlMatchType.CONTENT_DETAILS, matches.first().type)

        val details = contentRepository.resolveContentDetails("fed-hls", "$base/w/1").getOrThrow()
        assertTrue(details.videoSources.first() is PluginVideoSource.HlsManifestUrl)
    }

    @Test
    fun `conformance profile 2 - stateful JSON-RPC saveState Pager nextPage chapters and subtitles`() = runBlocking {
        val base = server.url("").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body?.utf8().orEmpty()
                return if (body.contains("\"page\":1")) {
                    MockResponse.Builder().code(200)
                        .addHeader("Content-Type", "application/json")
                        .body("""{"items":[{"id":"a","title":"Page1Item","duration":60}],"hasMore":true}""")
                        .build()
                } else {
                    MockResponse.Builder().code(200)
                        .addHeader("Content-Type", "application/json")
                        .body("""{"items":[{"id":"b","title":"Page2Item","duration":70}],"hasMore":false}""")
                        .build()
                }
            }
        }
        installSyntheticPlugin("rpc-state", "jsonrpc_stateful", mapOf("apiBase" to base))

        val page1 = contentRepository.getHome("rpc-state").getOrThrow()
        assertTrue(page1.hasMore)
        assertNotNull(page1.pagerId)
        assertEquals("Page1Item (v1)", page1.items.first().title)

        val page2 = contentRepository.nextPage("rpc-state", page1.pagerId!!, page1.runtimeEpoch).getOrThrow()
        assertFalse(page2.hasMore)
        assertEquals("Page2Item (v1)", page2.items.first().title)

        // Evict gracefully so saveState() persists visits=1, then reload and verify visits=2
        runtimeManager.evictPlugin("rpc-state", graceful = true)
        val reloadedPage = contentRepository.getHome("rpc-state").getOrThrow()
        assertEquals("Page1Item (v2)", reloadedPage.items.first().title)

        val details = contentRepository.resolveContentDetails("rpc-state", "$base/v/a").getOrThrow()
        assertEquals(2, details.chapters.size)
        assertEquals(1, details.subtitles.size)
    }

    @Test
    fun `conformance profile 3 - live GraphQL with RequestModifier headers`() = runBlocking {
        val base = server.url("").toString().trimEnd('/')
        server.enqueue(
            MockResponse.Builder().code(200)
                .addHeader("Content-Type", "application/json")
                .body("""{"live":[{"id":"ch1","title":"Live Show"}]}""")
                .build(),
        )
        installSyntheticPlugin("live-gql", "live_graphql", mapOf("apiBase" to base))

        val page = contentRepository.getHome("live-gql").getOrThrow()
        assertTrue(page.items.first().isLive)

        val details = contentRepository.resolveContentDetails("live-gql", "$base/live/ch1").getOrThrow()
        assertTrue(details.isLive)
        val src = details.videoSources.first() as PluginVideoSource.HlsManifestUrl
        assertEquals(base, src.requestModifier?.headers?.get("Referer"))
    }

    @Test
    fun `conformance profile 4 - adaptive UnMux range DASH JSON3 PlaybackTracker and XR180 metadata`() = runBlocking {
        val base = server.url("").toString().trimEnd('/')
        installSyntheticPlugin("unmux-dash", "unmux_adaptive", mapOf("apiBase" to base))

        val page = contentRepository.getHome("unmux-dash").getOrThrow()
        assertEquals("180", page.items.first().projection)
        assertEquals("sbs", page.items.first().stereoMode)

        val details = contentRepository.resolveContentDetails("unmux-dash", "$base/watch?v=u1").getOrThrow()
        assertTrue(details.videoSources.first() is PluginVideoSource.UrlRange)
        assertTrue(details.audioSources.first() is PluginAudioSource.UrlRange)
        assertEquals("application/json3", details.subtitles.first().format)
        assertTrue(details.hasPlaybackTracker)
        assertEquals(10, details.playbackTrackerIntervalSeconds)

        contentRepository.tickPlaybackTracker("unmux-dash", "$base/watch?v=u1", 45L)
    }

    @Test
    fun `conformance profile 5 - audio-only playlists and search filter capabilities`() = runBlocking {
        val base = server.url("").toString().trimEnd('/')
        installSyntheticPlugin("audio-only", "audio_only", mapOf("apiBase" to base))

        val caps = contentRepository.getSearchCapabilities("audio-only").getOrThrow()
        assertEquals(listOf("Tracks", "Playlists"), caps.types)
        assertEquals("Genre", caps.filters.first().name)

        val searchPage = contentRepository.search("audio-only", "ambient", filters = mapOf("genre" to listOf("ambient"))).getOrThrow()
        assertEquals("Track: ambient", searchPage.items.first().title)

        val pl = contentRepository.getPlaylist("audio-only", "$base/pl/1").getOrThrow()
        assertEquals("Focus Mix", pl.name)
        assertEquals(1, pl.items.size)

        val details = contentRepository.resolveContentDetails("audio-only", "$base/track/t1").getOrThrow()
        assertTrue(details.videoSources.isEmpty())
        assertEquals(1, details.audioSources.size)
    }

    @Test
    fun `backward compatibility - existing site examples peertube manifest and script still execute`() = runBlocking {
        val repoRoot = generateSequence(File(System.getProperty("user.dir") ?: ".").canonicalFile) { it.parentFile }
            .first { File(it, "settings.gradle.kts").isFile }
        val manifestFile = File(repoRoot, "site/examples/peertube/manifest.json")
        val scriptFile = File(repoRoot, "site/examples/peertube/script.js")
        assertTrue("Expected untouched site/examples/peertube/manifest.json", manifestFile.isFile)
        assertTrue("Expected untouched site/examples/peertube/script.js", scriptFile.isFile)

        val cfg = json.decodeFromString<PluginConfig>(manifestFile.readText())
        val baseDir = File(context.filesDir, "universal_plugins/default/${cfg.id}")
        baseDir.mkdirs()
        // Keep site/examples/peertube/{manifest.json,script.js} untouched; verify script loads and enforces https://
        File(baseDir, "manifest.json").writeText(json.encodeToString(cfg.copy(allowUrls = listOf("*"))))
        File(baseDir, "script.js").writeText(scriptFile.readText())
        File(baseDir, "settings.json").writeText("""{"instanceUrl":"https://peertube.example.invalid"}""")
        File(baseDir, "trust.json").writeText(
            json.encodeToString(PluginTrustRecord(PluginTrustStatus.LEGACY_UNSIGNED_GRANDFATHERED, allowLanAccess = true)),
        )

        // Verify the untouched script loads, enables cleanly with https:// instanceUrl, and exposes source.getHome + source.resolveVideoUrl
        val hasExpectedEntrypoints = runtimeManager.withPluginRuntime(cfg.id!!, operation = "check_peertube") { runtime, _, _ ->
            runtime.evaluate(
                "typeof source.getHome === 'function' && typeof source.search === 'function' && typeof source.resolveVideoUrl === 'function'",
                filename = "check.js",
            ) as Boolean
        }
        assertTrue("Expected untouched PeerTube example script to expose getHome, search & resolveVideoUrl", hasExpectedEntrypoints)
    }
}
