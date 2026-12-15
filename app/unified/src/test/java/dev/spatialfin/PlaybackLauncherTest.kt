package dev.spatialfin

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.jdtech.jellyfin.models.SpatialFinBoxSet
import dev.jdtech.jellyfin.models.SpatialFinMovie
import dev.jdtech.jellyfin.player.xr.MultitaskPlayerActivity
import dev.jdtech.jellyfin.player.xr.XrPlayerActivity
import dev.jdtech.jellyfin.presentation.player.PlayRequest
import dev.spatialfin.fcast.session.CastSessionManager
import dev.spatialfin.test.SpatialFinTestApplication
import dev.spatialfin.unified.EmbeddedHostMode
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = SpatialFinTestApplication::class)
class PlaybackLauncherTest {

    private fun testContext(events: MutableList<String>, started: MutableList<Intent>): Context =
        mockk(relaxed = true) {
            every { packageName } returns "dev.spatialfin.debug"
            every { startActivity(any()) } answers {
                events += "startActivity"
                started += firstArg<Intent>()
            }
        }

    @Test
    fun `non-immersive library item prepares multitask before starting MultitaskPlayerActivity`() = runTest {
        val events = mutableListOf<String>()
        val started = mutableListOf<Intent>()
        val context = testContext(events, started)
        val itemId = UUID.randomUUID()
        val movie = mockk<SpatialFinMovie>(relaxed = true) { every { id } returns itemId }
        val fcastSession = mockk<CastSessionManager>(relaxed = true) {
            every { hasCastIntent() } returns false
        }

        launchPlayRequest(
            context = context,
            fcastSession = fcastSession,
            scope = this,
            request = PlayRequest.LibraryItem(
                itemId = itemId,
                itemKind = "Movie",
                item = movie,
                immersive = false,
            ),
            onPrepareMultitaskLaunch = { events += "prepareMultitask" },
        )

        assertEquals(listOf("prepareMultitask", "startActivity"), events)
        assertEquals(1, started.size)
        assertEquals(MultitaskPlayerActivity::class.java.name, started.single().component?.className)
    }

    @Test
    fun `immersive library item targets XrPlayerActivity without preparing multitask`() = runTest {
        val events = mutableListOf<String>()
        val started = mutableListOf<Intent>()
        val context = testContext(events, started)
        val itemId = UUID.randomUUID()
        val fcastSession = mockk<CastSessionManager>(relaxed = true) {
            every { hasCastIntent() } returns false
        }

        launchPlayRequest(
            context = context,
            fcastSession = fcastSession,
            scope = this,
            request = PlayRequest.LibraryItem(
                itemId = itemId,
                itemKind = "Movie",
                immersive = true,
            ),
            onPrepareMultitaskLaunch = { events += "prepareMultitask" },
        )

        assertEquals(listOf("startActivity"), events)
        assertEquals(XrPlayerActivity::class.java.name, started.single().component?.className)
    }

    @Test
    fun `openSyncPlayDialogOnStart library item targets XrPlayerActivity without preparing multitask`() = runTest {
        val events = mutableListOf<String>()
        val started = mutableListOf<Intent>()
        val context = testContext(events, started)
        val itemId = UUID.randomUUID()

        launchPlayRequest(
            context = context,
            fcastSession = null,
            scope = this,
            request = PlayRequest.LibraryItem(
                itemId = itemId,
                itemKind = "Movie",
                immersive = false,
                openSyncPlayDialogOnStart = true,
            ),
            onPrepareMultitaskLaunch = { events += "prepareMultitask" },
        )

        assertEquals(listOf("startActivity"), events)
        assertEquals(XrPlayerActivity::class.java.name, started.single().component?.className)
        assertTrue(started.single().getBooleanExtra("openSyncPlayDialogOnStart", false))
    }

    @Test
    fun `non-immersive library item with active FCast intent does not prepare multitask or launch locally`() = runTest {
        val events = mutableListOf<String>()
        val started = mutableListOf<Intent>()
        val context = testContext(events, started)
        val itemId = UUID.randomUUID()
        val movie = mockk<SpatialFinMovie>(relaxed = true) { every { id } returns itemId }
        val fcastSession = mockk<CastSessionManager>(relaxed = true) {
            every { hasCastIntent() } returns true
            every { splitAvMode } returns MutableStateFlow(false)
            coEvery { castSpatialItem(any(), any()) } returns true
        }

        launchPlayRequest(
            context = context,
            fcastSession = fcastSession,
            scope = this,
            request = PlayRequest.LibraryItem(
                itemId = itemId,
                itemKind = "Movie",
                item = movie,
                immersive = false,
                allowFcastRouting = true,
            ),
            onPrepareMultitaskLaunch = { events += "prepareMultitask" },
        )

        assertTrue(events.isEmpty())
        assertTrue(started.isEmpty())
        verify(exactly = 0) { context.startActivity(any()) }
    }

    @Test
    fun `non-immersive local network and uri media prepare multitask before starting MultitaskPlayerActivity`() = runTest {
        val requests = listOf(
            PlayRequest.LocalMedia(
                mediaStoreId = 42L,
                startFromBeginning = false,
                immersive = false,
            ),
            PlayRequest.NetworkMedia(
                networkVideoId = "smb://nas/video.mkv",
                startFromBeginning = true,
                immersive = false,
            ),
            PlayRequest.UriMedia(
                uri = Uri.parse("content://example.provider/video.mp4"),
                title = "Sample",
                startFromBeginning = false,
                immersive = false,
            ),
        )

        for (request in requests) {
            val events = mutableListOf<String>()
            val started = mutableListOf<Intent>()
            val context = testContext(events, started)

            launchPlayRequest(
                context = context,
                fcastSession = null,
                scope = this,
                request = request,
                onPrepareMultitaskLaunch = { events += "prepareMultitask" },
            )

            assertEquals(listOf("prepareMultitask", "startActivity"), events)
            assertEquals(MultitaskPlayerActivity::class.java.name, started.single().component?.className)
        }
    }

    @Test
    fun `immersive local network and uri media target XrPlayerActivity without preparing multitask`() = runTest {
        val requests = listOf(
            PlayRequest.LocalMedia(
                mediaStoreId = 42L,
                startFromBeginning = false,
                immersive = true,
            ),
            PlayRequest.NetworkMedia(
                networkVideoId = "smb://nas/video.mkv",
                startFromBeginning = true,
                immersive = true,
            ),
            PlayRequest.UriMedia(
                uri = Uri.parse("content://example.provider/video.mp4"),
                title = "Sample",
                startFromBeginning = false,
                immersive = true,
            ),
        )

        for (request in requests) {
            val events = mutableListOf<String>()
            val started = mutableListOf<Intent>()
            val context = testContext(events, started)

            launchPlayRequest(
                context = context,
                fcastSession = null,
                scope = this,
                request = request,
                onPrepareMultitaskLaunch = { events += "prepareMultitask" },
            )

            assertEquals(listOf("startActivity"), events)
            assertEquals(XrPlayerActivity::class.java.name, started.single().component?.className)
        }
    }

    private class EmbeddedTestContext(
        base: Context,
        val events: MutableList<String>,
        val started: MutableList<Intent>,
        override val isEmbeddedHost: Boolean = true,
    ) : ContextWrapper(base), EmbeddedHostMode.EmbeddedHostState {
        override fun startActivity(intent: Intent?) {
            events += "startActivity"
            if (intent != null) started += intent
        }
    }

    @Test
    fun `embedded standard play requests route to MultitaskPlayerActivity without preparing multitask`() = runTest {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val id = UUID.randomUUID()
        val requests = listOf(
            PlayRequest.LibraryItem(itemId = id, itemKind = "Movie", immersive = true),
            PlayRequest.LocalMedia(mediaStoreId = 42L, startFromBeginning = false, immersive = true),
            PlayRequest.NetworkMedia(networkVideoId = "smb://nas/video.mkv", startFromBeginning = true, immersive = true),
            PlayRequest.UriMedia(
                uri = Uri.parse("content://example.provider/video.mp4"),
                title = "Sample",
                startFromBeginning = false,
                immersive = true,
            ),
        )

        for (request in requests) {
            val events = mutableListOf<String>()
            val started = mutableListOf<Intent>()
            val context = EmbeddedTestContext(base, events, started, isEmbeddedHost = true)

            launchPlayRequest(
                context = context,
                fcastSession = null,
                scope = this,
                request = request,
                onPrepareMultitaskLaunch = { events += "prepareMultitask" },
            )

            assertEquals(listOf("startActivity"), events)
            assertEquals(MultitaskPlayerActivity::class.java.name, started.single().component?.className)
        }
    }

    @Test
    fun `universal media routes to XrPlayerActivity standalone and MultitaskPlayerActivity embedded`() = runTest {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val request = PlayRequest.UniversalMedia(
            pluginId = "stremio",
            id = "tt123",
            videoUrl = "https://cdn.example.com/v.mp4",
            name = "Clip",
        )

        val standaloneEvents = mutableListOf<String>()
        val standaloneStarted = mutableListOf<Intent>()
        launchPlayRequest(
            context = EmbeddedTestContext(base, standaloneEvents, standaloneStarted, isEmbeddedHost = false),
            fcastSession = null,
            scope = this,
            request = request,
            onPrepareMultitaskLaunch = { standaloneEvents += "prepareMultitask" },
        )
        assertEquals(listOf("startActivity"), standaloneEvents)
        assertEquals(XrPlayerActivity::class.java.name, standaloneStarted.single().component?.className)

        val embeddedEvents = mutableListOf<String>()
        val embeddedStarted = mutableListOf<Intent>()
        launchPlayRequest(
            context = EmbeddedTestContext(base, embeddedEvents, embeddedStarted, isEmbeddedHost = true),
            fcastSession = null,
            scope = this,
            request = request,
            onPrepareMultitaskLaunch = { embeddedEvents += "prepareMultitask" },
        )
        assertEquals(listOf("startActivity"), embeddedEvents)
        assertEquals(MultitaskPlayerActivity::class.java.name, embeddedStarted.single().component?.className)
        assertEquals("stremio", embeddedStarted.single().getStringExtra("universalPluginId"))
    }

    @Test
    fun `embedded SyncPlay request shows toast and does not launch any player`() = runTest {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val events = mutableListOf<String>()
        val started = mutableListOf<Intent>()
        val context = EmbeddedTestContext(base, events, started, isEmbeddedHost = true)
        ShadowToast.reset()

        launchPlayRequest(
            context = context,
            fcastSession = null,
            scope = this,
            request = PlayRequest.LibraryItem(
                itemId = UUID.randomUUID(),
                itemKind = "Movie",
                immersive = true,
                openSyncPlayDialogOnStart = true,
            ),
            onPrepareMultitaskLaunch = { events += "prepareMultitask" },
        )

        assertTrue(events.isEmpty())
        assertTrue(started.isEmpty())
        assertEquals(
            base.getString(R.string.embedded_syncplay_unavailable),
            ShadowToast.getTextOfLatestToast(),
        )
    }

    @Test
    fun `embedded Theater Audio AVR falls back to MultitaskPlayerActivity while standard TV cast ignores stale splitAvMode`() = runTest {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val itemId = UUID.randomUUID()
        val movie = mockk<SpatialFinMovie>(relaxed = true) { every { id } returns itemId }

        // Case 1: Theater Audio AVR picked -> falls back locally to MultitaskPlayerActivity
        val avrEvents = mutableListOf<String>()
        val avrStarted = mutableListOf<Intent>()
        val avrSession = mockk<CastSessionManager>(relaxed = true) {
            every { hasCastIntent() } returns true
            every { splitAvMode } returns MutableStateFlow(false)
            every { isTheaterAvrPicked() } returns true
        }
        launchPlayRequest(
            context = EmbeddedTestContext(base, avrEvents, avrStarted, isEmbeddedHost = true),
            fcastSession = avrSession,
            scope = this,
            request = PlayRequest.LibraryItem(
                itemId = itemId,
                itemKind = "Movie",
                item = movie,
                immersive = true,
                allowFcastRouting = true,
            ),
            onPrepareMultitaskLaunch = { avrEvents += "prepareMultitask" },
        )
        advanceUntilIdle()
        assertEquals(listOf("startActivity"), avrEvents)
        assertEquals(MultitaskPlayerActivity::class.java.name, avrStarted.single().component?.className)
        coVerify(exactly = 0) { avrSession.castSpatialItemSplitAv(any(), any(), any(), any(), any(), any(), any(), any()) }

        // Case 2: Standard TV picked with stale splitAvMode = true -> casts normally via castSpatialItem
        val tvEvents = mutableListOf<String>()
        val tvStarted = mutableListOf<Intent>()
        val tvSession = mockk<CastSessionManager>(relaxed = true) {
            every { hasCastIntent() } returns true
            every { splitAvMode } returns MutableStateFlow(true)
            every { isTheaterAvrPicked() } returns false
            coEvery { castSpatialItem(any(), any()) } returns true
        }
        launchPlayRequest(
            context = EmbeddedTestContext(base, tvEvents, tvStarted, isEmbeddedHost = true),
            fcastSession = tvSession,
            scope = this,
            request = PlayRequest.LibraryItem(
                itemId = itemId,
                itemKind = "Movie",
                item = movie,
                immersive = true,
                allowFcastRouting = true,
            ),
            onPrepareMultitaskLaunch = { tvEvents += "prepareMultitask" },
        )
        advanceUntilIdle()
        assertTrue(tvEvents.isEmpty())
        assertTrue(tvStarted.isEmpty())
        coVerify(exactly = 0) { tvSession.castSpatialItemSplitAv(any(), any(), any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { tvSession.castSpatialItem(movie, any()) }
    }

    @Test
    fun `launchVoiceItem routes embedded items to MultitaskPlayerActivity, casts standard TVs, and returns false for non-playable`() = runTest {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val itemId = UUID.randomUUID()
        val movie = mockk<SpatialFinMovie>(relaxed = true) { every { id } returns itemId }
        val boxSet = mockk<SpatialFinBoxSet>(relaxed = true)

        val noCastEvents = mutableListOf<String>()
        val noCastStarted = mutableListOf<Intent>()
        val noCastSession = mockk<CastSessionManager>(relaxed = true) {
            every { hasCastIntent() } returns false
        }
        assertTrue(
            launchVoiceItem(
                context = EmbeddedTestContext(base, noCastEvents, noCastStarted, isEmbeddedHost = true),
                fcastSession = noCastSession,
                scope = this,
                item = movie,
            ),
        )
        assertEquals(MultitaskPlayerActivity::class.java.name, noCastStarted.single().component?.className)
        assertFalse(
            launchVoiceItem(
                context = EmbeddedTestContext(base, mutableListOf(), mutableListOf(), isEmbeddedHost = true),
                fcastSession = noCastSession,
                scope = this,
                item = boxSet,
            ),
        )

        val avrEvents = mutableListOf<String>()
        val avrStarted = mutableListOf<Intent>()
        val avrSession = mockk<CastSessionManager>(relaxed = true) {
            every { hasCastIntent() } returns true
            every { isTheaterAvrPicked() } returns true
        }
        assertTrue(
            launchVoiceItem(
                context = EmbeddedTestContext(base, avrEvents, avrStarted, isEmbeddedHost = true),
                fcastSession = avrSession,
                scope = this,
                item = movie,
            ),
        )
        assertEquals(MultitaskPlayerActivity::class.java.name, avrStarted.single().component?.className)

        val tvEvents = mutableListOf<String>()
        val tvStarted = mutableListOf<Intent>()
        val tvSession = mockk<CastSessionManager>(relaxed = true) {
            every { hasCastIntent() } returns true
            every { splitAvMode } returns MutableStateFlow(true)
            every { isTheaterAvrPicked() } returns false
            coEvery { castSpatialItem(any(), any()) } returns true
        }
        assertTrue(
            launchVoiceItem(
                context = EmbeddedTestContext(base, tvEvents, tvStarted, isEmbeddedHost = true),
                fcastSession = tvSession,
                scope = this,
                item = movie,
            ),
        )
        advanceUntilIdle()
        assertTrue(tvStarted.isEmpty())
        coVerify(exactly = 1) { tvSession.castSpatialItem(movie, any()) }
        coVerify(exactly = 0) { tvSession.castSpatialItemSplitAv(any(), any(), any(), any(), any(), any(), any(), any()) }
    }
}
