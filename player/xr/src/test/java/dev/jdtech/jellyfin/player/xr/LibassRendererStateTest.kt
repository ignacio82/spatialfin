package dev.jdtech.jellyfin.player.xr

import android.graphics.Bitmap
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LibassRendererStateTest {

    @Test
    fun `direct surface mode reports hasSubtitleContent without bitmap and avoids frameVersion churn`() {
        val state = LibassRendererState()
        state.setUseLibass(true)
        state.setSurfaceOutputActive(true)

        assertFalse(state.hasSubtitleContent)

        val changed = state.applyRenderResult(newBitmap = null, newHasContent = true)
        assertFalse(changed)
        assertTrue(state.hasContent)
        assertNull(state.bitmap)
        assertTrue(state.hasSubtitleContent)
        assertEquals(0, state.frameVersion)

        // Switching off content clears hasSubtitleContent
        state.applyRenderResult(newBitmap = null, newHasContent = false)
        assertFalse(state.hasSubtitleContent)
        assertEquals(0, state.frameVersion)
    }

    @Test
    fun `emergency fallback mode bumps frameVersion only when bitmap reference changes and clears on surface attach`() {
        val state = LibassRendererState()
        val bmp1 = mockk<Bitmap>(relaxed = true)
        val bmp2 = mockk<Bitmap>(relaxed = true)
        state.setUseLibass(true)
        state.setSurfaceOutputActive(false)

        // First frame publishes bmp1 and bumps frameVersion
        assertTrue(state.applyRenderResult(newBitmap = bmp1, newHasContent = true))
        assertSame(bmp1, state.bitmap)
        assertTrue(state.hasSubtitleContent)
        assertEquals(1, state.frameVersion)

        // Repeating the identical bitmap reference on 16 ms ticks must NOT bump frameVersion
        assertFalse(state.applyRenderResult(newBitmap = bmp1, newHasContent = true))
        assertEquals(1, state.frameVersion)

        // New bitmap reference bumps frameVersion
        assertTrue(state.applyRenderResult(newBitmap = bmp2, newHasContent = true))
        assertSame(bmp2, state.bitmap)
        assertEquals(2, state.frameVersion)

        // Transitioning back to direct-surface mode clears stale Compose bitmap
        state.setSurfaceOutputActive(true)
        assertNull(state.bitmap)
        assertTrue(state.hasSubtitleContent)
    }
}
