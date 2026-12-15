package dev.jdtech.jellyfin.player.xr

import org.junit.Assert.assertEquals
import org.junit.Test

class XrSurfaceCueRendererTest {

    @Test
    fun `computeFractionalTextSize scales xrSubtitleSize relative to 1080p without display density and clamps bounds`() {
        // Default SpatialFin xrSubtitleSize = 72 -> 72 / 1080 = 0.06667 (matching LibassTextRenderer)
        assertEquals(72f / 1080f, XrSurfaceCueRenderer.computeFractionalTextSize(72), 1e-5f)
        // Lower bound clamp
        assertEquals(
            XrSurfaceCueRenderer.MIN_FRACTIONAL_TEXT_SIZE,
            XrSurfaceCueRenderer.computeFractionalTextSize(10),
            1e-5f,
        )
        // Upper bound clamp
        assertEquals(
            XrSurfaceCueRenderer.MAX_FRACTIONAL_TEXT_SIZE,
            XrSurfaceCueRenderer.computeFractionalTextSize(200),
            1e-5f,
        )
    }
}
