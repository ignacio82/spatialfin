package dev.jdtech.jellyfin.repository

import android.content.Context
import dev.jdtech.jellyfin.api.JellyfinApi
import dev.jdtech.jellyfin.database.ServerDatabaseDao
import dev.jdtech.jellyfin.downloads.DownloadStorageManager
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import io.mockk.mockk
import io.mockk.verify
import java.util.UUID
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Headers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class JellyfinRepositoryPlaybackStopTest {

    private lateinit var context: Context
    private lateinit var server: MockWebServer
    private lateinit var database: ServerDatabaseDao
    private lateinit var repo: JellyfinRepositoryImpl
    private val userId: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
    private val itemId: UUID = UUID.fromString("22222222-2222-2222-2222-222222222222")

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        android.provider.Settings.Secure.putString(
            context.contentResolver,
            android.provider.Settings.Secure.ANDROID_ID,
            "test-android-id",
        )
        server = MockWebServer().apply { start() }
        val sp = context.getSharedPreferences("stop_repo_test_${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val prefs = AppPreferences(sp)
        val jellyfinApi = JellyfinApi(androidContext = context, allowLoopbackForTests = true)
        val scopedApi = jellyfinApi.createApi(
            baseUrl = server.url("/").toString().trimEnd('/'),
            accessToken = "test-token",
        )
        database = mockk(relaxed = true)
        val downloadStorageManager = DownloadStorageManager(context, database)
        repo = JellyfinRepositoryImpl(
            context = context,
            jellyfinApi = jellyfinApi,
            database = database,
            appPreferences = prefs,
            downloadStorageManager = downloadStorageManager,
            scopedApi = scopedApi,
            scopedUserId = userId,
        )
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun playedOkResponse(): MockResponse =
        MockResponse(
            code = 200,
            headers = Headers.headersOf("Content-Type", "application/json"),
            body = """{"ItemId":"$itemId","Played":true,"PlaybackPositionTicks":0,"IsFavorite":false,"PlayCount":1,"Key":"k"}""",
        )

    @Test
    fun `postPlaybackStop at 90 percent stops playback and authoritatively marks item played`() = runTest {
        server.enqueue(MockResponse(code = 204))
        server.enqueue(playedOkResponse())

        repo.postPlaybackStop(
            itemId = itemId,
            positionTicks = 900_000_000L,
            playedPercentage = 90,
            markedPlayed = false,
        )

        verify { database.setPlaybackPositionTicks(itemId, userId, 0) }
        verify { database.setPlayed(userId, itemId, true) }
        verify(exactly = 0) { database.setUserDataToBeSynced(any(), any(), true) }

        assertEquals(2, server.requestCount)
        val stopReq = server.takeRequest()
        assertEquals("POST", stopReq.method)
        assertTrue(stopReq.target.contains("/Sessions/Playing/Stopped"))

        val playedReq = server.takeRequest()
        assertEquals("POST", playedReq.method)
        assertTrue(
            "Expected UserPlayedItems POST, got ${playedReq.target}",
            playedReq.target.contains("PlayedItems", ignoreCase = true),
        )
    }

    @Test
    fun `postPlaybackStop with markedPlayed from outro below 90 percent still marks played on server`() = runTest {
        server.enqueue(MockResponse(code = 204))
        server.enqueue(playedOkResponse())

        repo.postPlaybackStop(
            itemId = itemId,
            positionTicks = 820_000_000L,
            playedPercentage = 82,
            markedPlayed = true,
        )

        verify { database.setPlaybackPositionTicks(itemId, userId, 0) }
        verify { database.setPlayed(userId, itemId, true) }
        verify(exactly = 0) { database.setUserDataToBeSynced(any(), any(), true) }
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `postPlaybackStop mid-video does not mark played`() = runTest {
        server.enqueue(MockResponse(code = 204))

        repo.postPlaybackStop(
            itemId = itemId,
            positionTicks = 450_000_000L,
            playedPercentage = 45,
            markedPlayed = false,
        )

        verify { database.setPlaybackPositionTicks(itemId, userId, 450_000_000L) }
        verify { database.setPlayed(userId, itemId, false) }
        assertEquals(1, server.requestCount)
        assertTrue(server.takeRequest().target.contains("/Sessions/Playing/Stopped"))
    }

    @Test
    fun `postPlaybackStop queues sync when markPlayedItem fails transiently`() = runTest {
        server.enqueue(MockResponse(code = 204))
        server.enqueue(MockResponse(code = 500))

        repo.postPlaybackStop(
            itemId = itemId,
            positionTicks = 950_000_000L,
            playedPercentage = 95,
            markedPlayed = true,
        )

        verify { database.setPlayed(userId, itemId, true) }
        verify { database.setUserDataToBeSynced(userId, itemId, true) }
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `markAsPlayed resets local playbackPositionTicks to zero`() = runTest {
        server.enqueue(playedOkResponse())

        repo.markAsPlayed(itemId)

        verify { database.setPlayed(userId, itemId, true) }
        verify { database.setPlaybackPositionTicks(itemId, userId, 0) }
        verify(exactly = 0) { database.setUserDataToBeSynced(any(), any(), true) }
    }
}
