package dev.spatialfin.unified

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import dev.jdtech.jellyfin.models.SpatialFinBoxSet
import dev.jdtech.jellyfin.models.SpatialFinEpisode
import dev.jdtech.jellyfin.models.SpatialFinMovie
import dev.jdtech.jellyfin.models.SpatialFinSeason
import dev.jdtech.jellyfin.models.SpatialFinShow
import dev.jdtech.jellyfin.player.xr.MultitaskPlayerActivity
import dev.jdtech.jellyfin.presentation.player.PlayRequest
import dev.spatialfin.asNonImmersive
import dev.spatialfin.test.SpatialFinTestApplication
import io.mockk.every
import io.mockk.mockk
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = SpatialFinTestApplication::class)
class EmbeddedHostModeTest {

    private class StateActivity(private val embedded: Boolean) :
        Activity(), EmbeddedHostMode.EmbeddedHostState {
        override val isEmbeddedHost: Boolean
            get() = embedded
    }

    private class CyclicContextWrapper(base: Context?) : ContextWrapper(base) {
        var nextBase: Context? = base
        override fun getBaseContext(): Context? = nextBase
    }

    @Test
    fun `isActive returns false for non-activity context`() {
        val appContext = RuntimeEnvironment.getApplication()
        assertFalse(EmbeddedHostMode.isActive(appContext))
    }

    @Test
    fun `hasExtra handles null, missing, false, and true intents`() {
        assertFalse(EmbeddedHostMode.hasExtra(null))
        assertFalse(EmbeddedHostMode.hasExtra(Intent()))
        assertFalse(
            EmbeddedHostMode.hasExtra(
                Intent().putExtra(EmbeddedHostMode.EXTRA_EMBEDDED_HOST, false),
            ),
        )
        assertTrue(
            EmbeddedHostMode.hasExtra(
                Intent().putExtra(EmbeddedHostMode.EXTRA_EMBEDDED_HOST, true),
            ),
        )
    }

    @Test
    fun `isActive unwraps ContextWrapper chain to read Activity intent extra`() {
        val intent = Intent().putExtra(EmbeddedHostMode.EXTRA_EMBEDDED_HOST, true)
        val activity = Robolectric.buildActivity(Activity::class.java, intent).get()
        val wrapped = ContextWrapper(ContextWrapper(activity))

        assertTrue(EmbeddedHostMode.isActive(wrapped))
    }

    @Test
    fun `isActive returns false when Activity intent lacks extra or sets false`() {
        val missingActivity = Robolectric.buildActivity(Activity::class.java, Intent()).get()
        assertFalse(EmbeddedHostMode.isActive(ContextWrapper(missingActivity)))

        val falseIntent = Intent().putExtra(EmbeddedHostMode.EXTRA_EMBEDDED_HOST, false)
        val falseActivity = Robolectric.buildActivity(Activity::class.java, falseIntent).get()
        assertFalse(EmbeddedHostMode.isActive(ContextWrapper(falseActivity)))
    }

    @Test
    fun `isActive detects direct non-ContextWrapper EmbeddedHostState mock`() {
        val ctx = mockk<Context>(
            relaxed = true,
            moreInterfaces = arrayOf(EmbeddedHostMode.EmbeddedHostState::class),
        )
        every { (ctx as EmbeddedHostMode.EmbeddedHostState).isEmbeddedHost } returns true

        assertTrue(EmbeddedHostMode.isActive(ctx))
    }

    @Test
    fun `isActive prefers EmbeddedHostState over Activity intent in both directions`() {
        val trueActivity = StateActivity(embedded = true)
        trueActivity.intent = Intent()
        assertTrue(EmbeddedHostMode.isActive(ContextWrapper(ContextWrapper(trueActivity))))

        val falseActivity = StateActivity(embedded = false)
        falseActivity.intent = Intent().putExtra(EmbeddedHostMode.EXTRA_EMBEDDED_HOST, true)
        assertFalse(EmbeddedHostMode.isActive(ContextWrapper(falseActivity)))
    }

    @Test
    fun `isActive terminates and returns false for 1-node and 2-node ContextWrapper cycles`() {
        val selfCycle = CyclicContextWrapper(null)
        selfCycle.nextBase = selfCycle
        assertFalse(EmbeddedHostMode.isActive(selfCycle))

        val nodeA = CyclicContextWrapper(null)
        val nodeB = CyclicContextWrapper(nodeA)
        nodeA.nextBase = nodeB
        assertFalse(EmbeddedHostMode.isActive(nodeA))
    }

    @Test
    fun `asNonImmersive clears immersive on standard play requests and preserves UniversalMedia`() {
        val id = UUID.randomUUID()
        val library = PlayRequest.LibraryItem(itemId = id, itemKind = "Movie", immersive = true)
        assertFalse((library.asNonImmersive() as PlayRequest.LibraryItem).immersive)

        val syncPlay = PlayRequest.LibraryItem(
            itemId = id,
            itemKind = "Movie",
            immersive = true,
            openSyncPlayDialogOnStart = true,
        )
        assertFalse((syncPlay.asNonImmersive() as PlayRequest.LibraryItem).immersive)

        val local = PlayRequest.LocalMedia(mediaStoreId = 42L, startFromBeginning = false, immersive = true)
        assertFalse((local.asNonImmersive() as PlayRequest.LocalMedia).immersive)

        val network = PlayRequest.NetworkMedia(networkVideoId = "smb://1", startFromBeginning = false, immersive = true)
        assertFalse((network.asNonImmersive() as PlayRequest.NetworkMedia).immersive)

        val uri = PlayRequest.UriMedia(uri = Uri.parse("https://example.com/v.mp4"), immersive = true)
        assertFalse((uri.asNonImmersive() as PlayRequest.UriMedia).immersive)

        val universal = PlayRequest.UniversalMedia(
            pluginId = "p",
            id = "1",
            videoUrl = "https://example.com/u.mp4",
            name = "U",
        )
        assertEquals(universal, universal.asNonImmersive())
    }

    @Test
    fun `MultitaskPlayerActivity createIntentForUniversalMedia populates all universal extras`() {
        val appContext = RuntimeEnvironment.getApplication()
        val intent = MultitaskPlayerActivity.createIntentForUniversalMedia(
            context = appContext,
            pluginId = "stremio",
            itemId = "tt1234567",
            videoUrl = "https://cdn.example.com/stream.m3u8",
            title = "Sample Universal Stream",
        )

        assertEquals(MultitaskPlayerActivity::class.java.name, intent.component?.className)
        assertEquals("stremio", intent.getStringExtra("universalPluginId"))
        assertEquals("tt1234567", intent.getStringExtra("universalItemId"))
        assertEquals("https://cdn.example.com/stream.m3u8", intent.getStringExtra("universalVideoUrl"))
        assertEquals("Sample Universal Stream", intent.getStringExtra("universalTitle"))
    }

    @Test
    fun `MultitaskPlayerActivity createIntentForItem maps playable items and returns null for non-playable`() {
        val appContext = RuntimeEnvironment.getApplication()
        val cases = listOf(
            mockk<SpatialFinMovie>(relaxed = true) { every { id } returns UUID.randomUUID() } to "Movie",
            mockk<SpatialFinEpisode>(relaxed = true) { every { id } returns UUID.randomUUID() } to "Episode",
            mockk<SpatialFinSeason>(relaxed = true) { every { id } returns UUID.randomUUID() } to "Season",
            mockk<SpatialFinShow>(relaxed = true) { every { id } returns UUID.randomUUID() } to "Series",
        )

        for ((item, expectedKind) in cases) {
            val intent = MultitaskPlayerActivity.createIntentForItem(
                context = appContext,
                item = item,
                startFromBeginning = true,
            )
            assertNotNull(intent)
            assertEquals(MultitaskPlayerActivity::class.java.name, intent!!.component?.className)
            assertEquals(item.id.toString(), intent.getStringExtra("itemId"))
            assertEquals(expectedKind, intent.getStringExtra("itemKind"))
            assertTrue(intent.getBooleanExtra("startFromBeginning", false))
        }

        val boxSet = mockk<SpatialFinBoxSet>(relaxed = true)
        assertNull(MultitaskPlayerActivity.createIntentForItem(appContext, boxSet))
    }
}
