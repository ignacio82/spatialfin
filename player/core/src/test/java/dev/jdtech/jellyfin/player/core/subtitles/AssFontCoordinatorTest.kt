package dev.jdtech.jellyfin.player.core.subtitles

import dev.jdtech.jellyfin.models.SpatialFinMediaAttachment
import dev.jdtech.jellyfin.player.core.domain.models.PlayerContentSource
import dev.jdtech.jellyfin.player.core.domain.models.PlayerItem
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AssFontCoordinatorTest {

    private lateinit var tempRoot: File

    @Before
    fun setUp() {
        tempRoot = createTempDirectory("ass-font-coord-test").toFile()
    }

    @After
    fun tearDown() {
        tempRoot.deleteRecursively()
    }

    private fun fakeTtf(size: Int, tag: Byte): ByteArray {
        val bytes = ByteArray(size) { tag }
        bytes[0] = 0x00
        bytes[1] = 0x01
        bytes[2] = 0x00
        bytes[3] = 0x00
        return bytes
    }

    @Test
    fun `remote Jellyfin fonts fetch in parallel, cache to disk, and deduplicate repeated activation`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val renderer = mockk<LibassRenderer>(relaxed = true)
        val cache = AssFontDiskCache(tempRoot, maxBytes = 1024 * 1024L)
        val coordinator = AssFontCoordinator(
            scope = this,
            libassRenderer = renderer,
            diskCache = cache,
            ioDispatcher = dispatcher,
        )
        val itemId = UUID.randomUUID()
        val fetchCount = AtomicInteger(0)
        val attachments = listOf(
            SpatialFinMediaAttachment(index = 1, fileName = "FontA.ttf", mimeType = "application/x-truetype-font", codec = "ttf"),
            SpatialFinMediaAttachment(index = 2, fileName = "cover.jpg", mimeType = "image/jpeg", codec = "mjpeg"),
            SpatialFinMediaAttachment(index = 3, fileName = "FontB.otf", mimeType = "font/otf", codec = "otf"),
        )
        val spec = AssFontSourceSpec.RemoteJellyfin(
            serverId = "srv1",
            itemId = itemId,
            mediaSourceId = "src1",
            attachments = attachments,
            fetchAttachment = { _, _, idx ->
                fetchCount.incrementAndGet()
                fakeTtf(64, idx.toByte())
            },
        )

        coordinator.activate(spec)
        // Duplicate activate with same sourceKey must be a no-op
        coordinator.activate(spec)
        advanceUntilIdle()

        assertEquals(2, fetchCount.get())
        verify(exactly = 1) {
            renderer.replaceEpisodeFonts(
                fontEpoch = 1L,
                fonts = match { it.size == 2 },
                origin = "jellyfin",
                defaultFamily = any(),
                languageTag = any(),
            )
        }

        // Second coordinator instance hits disk cache with 0 network fetches
        val coordinator2 = AssFontCoordinator(
            scope = this,
            libassRenderer = renderer,
            diskCache = cache,
            ioDispatcher = dispatcher,
        )
        coordinator2.activate(spec)
        advanceUntilIdle()
        assertEquals(2, fetchCount.get())
        verify(exactly = 1) {
            renderer.replaceEpisodeFonts(
                fontEpoch = 1L,
                fonts = match { it.size == 2 },
                origin = "disk-cache",
                defaultFamily = any(),
                languageTag = any(),
            )
        }
    }

    @Test
    fun `rapid episode switch cancels stale fetch and applies only latest epoch`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val renderer = mockk<LibassRenderer>(relaxed = true)
        val coordinator = AssFontCoordinator(
            scope = this,
            libassRenderer = renderer,
            diskCache = null,
            ioDispatcher = dispatcher,
        )
        val ep1 = AssFontSourceSpec.RemoteJellyfin(
            serverId = "srv",
            itemId = UUID.randomUUID(),
            mediaSourceId = "ep1",
            attachments = listOf(SpatialFinMediaAttachment(0, "Slow.ttf", "font/ttf", "ttf")),
            fetchAttachment = { _, _, _ ->
                delay(500L)
                fakeTtf(64, 1)
            },
        )
        val ep2 = AssFontSourceSpec.RemoteJellyfin(
            serverId = "srv",
            itemId = UUID.randomUUID(),
            mediaSourceId = "ep2",
            attachments = listOf(SpatialFinMediaAttachment(0, "Fast.ttf", "font/ttf", "ttf")),
            fetchAttachment = { _, _, _ ->
                delay(10L)
                fakeTtf(64, 2)
            },
        )

        coordinator.activate(ep1)
        coordinator.activate(ep2)
        advanceUntilIdle()

        verify(exactly = 0) {
            renderer.replaceEpisodeFonts(fontEpoch = 1L, fonts = any(), origin = any(), defaultFamily = any(), languageTag = any())
        }
        verify(exactly = 1) {
            renderer.replaceEpisodeFonts(
                fontEpoch = 2L,
                fonts = match { it.size == 1 && it[0].first == "Fast.ttf" },
                origin = "jellyfin",
                defaultFamily = any(),
                languageTag = any(),
            )
        }
    }

    @Test
    fun `local Matroska fonts never touch AssFontDiskCache`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val renderer = mockk<LibassRenderer>(relaxed = true)
        val cache = AssFontDiskCache(tempRoot, maxBytes = 1024 * 1024L)
        val coordinator = AssFontCoordinator(
            scope = this,
            libassRenderer = renderer,
            diskCache = cache,
            ioDispatcher = dispatcher,
        )
        val spec = AssFontSourceSpec.LocalMatroska(
            uriString = "file:///storage/emulated/0/anime.mkv.enc",
            isEncryptedOrProtected = true,
            extractFonts = { listOf("PrivateFont.ttf" to fakeTtf(80, 9)) },
        )

        coordinator.activate(spec)
        advanceUntilIdle()

        assertEquals(0L, cache.currentSizeBytes())
        verify(exactly = 1) {
            renderer.replaceEpisodeFonts(
                fontEpoch = 1L,
                fonts = match { it.size == 1 && it[0].first == "PrivateFont.ttf" },
                origin = "local-mkv",
                defaultFamily = any(),
                languageTag = any(),
            )
        }
    }

    @Test
    fun `specForPlayerItem routes remote HTTP Jellyfin vs local MKV vs None`() {
        val att = listOf(SpatialFinMediaAttachment(0, "F.ttf", "font/ttf", "ttf"))
        val remote = PlayerItem(
            name = "Ep1",
            itemId = UUID.randomUUID(),
            mediaSourceId = "src",
            playbackPosition = 0L,
            mediaSourceUri = "https://jf.example/Videos/1/stream.mkv",
            contentSource = PlayerContentSource.JELLYFIN,
            mediaAttachments = att,
        )
        val remoteSpec = AssFontCoordinator.specForPlayerItem(remote, "srv1", { _, _, _ -> null })
        assertTrue(remoteSpec is AssFontSourceSpec.RemoteJellyfin)

        val offlineEncrypted = remote.copy(mediaSourceUri = "file:///data/app/dl.mkv.enc")
        val localSpec = AssFontCoordinator.specForPlayerItem(
            item = offlineEncrypted,
            serverId = "srv1",
            fetchAttachment = { _, _, _ -> null },
            localExtractor = { emptyList() },
        )
        assertTrue(localSpec is AssFontSourceSpec.LocalMatroska)
    }
}
