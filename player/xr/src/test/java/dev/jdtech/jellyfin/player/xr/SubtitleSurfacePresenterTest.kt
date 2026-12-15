package dev.jdtech.jellyfin.player.xr

import android.graphics.Bitmap
import android.view.Surface
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleSurfacePresenterTest {

    private class FakeCanvasWriter : SubtitleSurfaceCanvasWriter {
        var valid: Boolean = true
        var failNextBlits: Int = 0
        val events = mutableListOf<String>()

        override fun isSurfaceValid(surface: Surface): Boolean = valid

        override fun blitBitmap(surface: Surface, bitmap: Bitmap) {
            if (failNextBlits > 0) {
                failNextBlits--
                throw IllegalStateException("Simulated lockCanvas failure")
            }
            events += "blit"
        }

        override fun clear(surface: Surface) {
            events += "clear"
        }
    }

    @Test
    fun `attachSurface clears surface, serializes FIFO async presents, and skips redundant clears`() {
        val queue = ArrayDeque<() -> Unit>()
        val writer = FakeCanvasWriter()
        val presenter = SubtitleSurfacePresenter(
            postToWorker = { block ->
                queue.addLast(block)
                true
            },
            canvasWriter = writer,
            dispatchErrorToMain = { it() },
        )
        val surface = mockk<Surface>(relaxed = true)
        val bitmap = mockk<Bitmap>(relaxed = true)

        presenter.attachSurface(surface) {}
        assertTrue(presenter.hasAttachedSurface)
        // Drain attach initial clear
        while (queue.isNotEmpty()) queue.removeFirst().invoke()
        assertEquals(listOf("clear"), writer.events)

        // Redundant non-forced clear when already clear is a no-op
        presenter.clearOnWorker(force = false)
        assertEquals(listOf("clear"), writer.events)

        // Present bitmap then clear
        presenter.presentBitmapAsync(bitmap)
        presenter.clearAsync()
        while (queue.isNotEmpty()) queue.removeFirst().invoke()
        assertEquals(listOf("clear", "blit", "clear"), writer.events)
    }

    @Test
    fun `transient failures trip circuit breaker only after 3 consecutive failures and reset on success`() {
        val writer = FakeCanvasWriter()
        var reportedErrors = 0
        val presenter = SubtitleSurfacePresenter(
            postToWorker = { it(); true },
            canvasWriter = writer,
            dispatchErrorToMain = { it() },
            maxConsecutiveFailures = 3,
        )
        val surface = mockk<Surface>(relaxed = true)
        val bitmap = mockk<Bitmap>(relaxed = true)

        presenter.attachSurface(surface) { reportedErrors++ }

        // 2 transient failures followed by 1 success must NOT trip circuit breaker
        writer.failNextBlits = 2
        presenter.presentBitmapOnWorker(bitmap)
        presenter.presentBitmapOnWorker(bitmap)
        assertEquals(0, reportedErrors)
        assertTrue(presenter.hasAttachedSurface)

        presenter.presentBitmapOnWorker(bitmap) // succeeds, resets counter
        assertEquals(0, reportedErrors)

        // 3 consecutive failures trip fallback and detach surface
        writer.failNextBlits = 3
        presenter.presentBitmapOnWorker(bitmap)
        presenter.presentBitmapOnWorker(bitmap)
        assertEquals(0, reportedErrors)
        presenter.presentBitmapOnWorker(bitmap)
        assertEquals(1, reportedErrors)
        assertFalse(presenter.hasAttachedSurface)
    }

    @Test
    fun `invalid surface skips blit without tripping circuit breaker and detachSurface blocks subsequent writes`() {
        val writer = FakeCanvasWriter()
        var reportedErrors = 0
        val presenter = SubtitleSurfacePresenter(
            postToWorker = { it(); true },
            canvasWriter = writer,
            dispatchErrorToMain = { it() },
        )
        val surface = mockk<Surface>(relaxed = true)
        val bitmap = mockk<Bitmap>(relaxed = true)

        presenter.attachSurface(surface) { reportedErrors++ }
        writer.events.clear()

        writer.valid = false
        presenter.presentBitmapOnWorker(bitmap)
        presenter.presentBitmapOnWorker(bitmap)
        presenter.presentBitmapOnWorker(bitmap)
        assertEquals(0, reportedErrors)
        assertTrue(writer.events.isEmpty())

        writer.valid = true
        presenter.detachSurface()
        assertFalse(presenter.hasAttachedSurface)
        presenter.presentBitmapOnWorker(bitmap)
        assertTrue(writer.events.isEmpty())
    }
}
