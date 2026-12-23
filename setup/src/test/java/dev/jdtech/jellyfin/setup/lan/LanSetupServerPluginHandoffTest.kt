package dev.jdtech.jellyfin.setup.lan

import dev.jdtech.jellyfin.plugins.contract.LanPluginHandoffHandler
import dev.jdtech.jellyfin.plugins.contract.PluginUrlHandoffResult
import dev.spatialfin.unified.applock.AppLockManager
import dev.spatialfin.unified.applock.AppLockObserver
import io.mockk.mockk
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LanSetupServerPluginHandoffTest {

    private lateinit var controller: LanSetupController
    private var nextResult: PluginUrlHandoffResult = PluginUrlHandoffResult.Accepted("https://plugins.example/m.json")

    private val fakeHandler = object : LanPluginHandoffHandler {
        private val flow = MutableSharedFlow<String>(extraBufferCapacity = 4)
        override val incomingManifestUrls: SharedFlow<String> = flow
        override fun setReviewInProgress(active: Boolean) = Unit
        override suspend fun submitManifestUrl(rawUrl: String): PluginUrlHandoffResult = nextResult
    }

    private val unlockedObserver = object : AppLockObserver {
        override val lockState: StateFlow<AppLockManager.LockState> = MutableStateFlow(AppLockManager.LockState.UNLOCKED)
        override val enrollmentVersion: StateFlow<Long> = MutableStateFlow(0L)
    }

    @Before
    fun setUp() {
        controller = LanSetupController(
            context = RuntimeEnvironment.getApplication(),
            companionConfigImporter = mockk(relaxed = true),
            setupRepository = mockk(relaxed = true),
            quickConnectClient = mockk(relaxed = true),
            quickConnectControllerFactory = mockk(relaxed = true),
            sessionActivationCoordinator = mockk(relaxed = true),
            appLockObserver = unlockedObserver,
            addressSupplier = { listOf(InetAddress.getByName("127.0.0.1")) },
            preferredPort = 0,
            enableNsdAndOffers = false,
            lanPluginHandoffHandler = fakeHandler,
        )
    }

    @After
    fun tearDown() {
        controller.server.stop()
    }

    private fun postPluginInstall(token: String, body: String): Int {
        val port = controller.server.state.value.boundPort
        val conn = (URL("http://127.0.0.1:$port${LanSetupServer.PATH_PLUGIN_INSTALL}").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("X-Pairing-Token", token)
        }
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        return conn.responseCode
    }

    @Test
    fun `POST plugin-install maps results to 200, 400, 409, 422, 429 and never enters completed drain`() {
        val lease = controller.acquire(LanSetupMode.PLUGIN_URL_INSTALL)
        try {
            val token = controller.server.currentSecretsForTests().pairingToken

            nextResult = PluginUrlHandoffResult.Accepted("https://plugins.example/m.json")
            assertEquals(200, postPluginInstall(token, """{"manifest_url":"https://plugins.example/m.json"}"""))
            // Crucial invariant: plugin install handoff must NEVER enter completedDrainState!
            assertFalse(controller.server.isCompletedDrainActiveLocked())

            nextResult = PluginUrlHandoffResult.InvalidUrl("bad")
            assertEquals(400, postPluginInstall(token, """{"manifest_url":"not-a-url"}"""))

            nextResult = PluginUrlHandoffResult.ReviewInProgress
            assertEquals(409, postPluginInstall(token, """{"manifest_url":"https://plugins.example/m2.json"}"""))

            nextResult = PluginUrlHandoffResult.UnsupportedScheme("http")
            assertEquals(422, postPluginInstall(token, """{"manifest_url":"http://insecure.example/m.json"}"""))

            nextResult = PluginUrlHandoffResult.RateLimited
            assertEquals(429, postPluginInstall(token, """{"manifest_url":"https://plugins.example/m3.json"}"""))
        } finally {
            controller.release(lease, graceMs = 0L)
        }
    }
}
