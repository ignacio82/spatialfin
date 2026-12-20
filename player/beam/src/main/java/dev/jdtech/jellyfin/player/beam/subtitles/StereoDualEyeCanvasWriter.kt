package dev.jdtech.jellyfin.player.beam.subtitles

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Rect
import android.view.Surface
import dev.jdtech.jellyfin.player.xr.SubtitleSurfaceCanvasWriter

/**
 * Dual-eye Full-SBS (`3840x1080`) [SubtitleSurfaceCanvasWriter] targeting a single transparent
 * overlay [Surface] inside `android.app.Presentation`.
 *
 * Blits one single-eye (`<= 1920x1080`) subtitle [Bitmap] into clipped left (`[0..halfW]`,
 * shifted `+offsetPx` right) and right (`[halfW..fullW]`, shifted `-offsetPx` left) eye slots
 * in a single `lockCanvas(null)` pass for negative-parallax 3D pop-out convergence without
 * overflowing across the center eye seam.
 */
class StereoDualEyeCanvasWriter(
    private val convergenceOffsetPxProvider: () -> Int,
) : SubtitleSurfaceCanvasWriter {

    private val blitPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    override fun isSurfaceValid(surface: Surface): Boolean = surface.isValid

    override fun blitBitmap(surface: Surface, bitmap: Bitmap) {
        val canvas = surface.lockCanvas(null)
        try {
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            val fullW = canvas.width
            val fullH = canvas.height
            val halfW = fullW / 2
            val offsetPx = convergenceOffsetPxProvider().coerceIn(0, 32)

            // Left eye slot [0..halfW], shifted +offsetPx toward nose (negative parallax pop-out)
            canvas.save()
            canvas.clipRect(0, 0, halfW, fullH)
            canvas.drawBitmap(bitmap, null, Rect(offsetPx, 0, halfW + offsetPx, fullH), blitPaint)
            canvas.restore()

            // Right eye slot [halfW..fullW], shifted -offsetPx toward nose (negative parallax pop-out)
            canvas.save()
            canvas.clipRect(halfW, 0, fullW, fullH)
            canvas.drawBitmap(bitmap, null, Rect(halfW - offsetPx, 0, fullW - offsetPx, fullH), blitPaint)
            canvas.restore()
        } finally {
            surface.unlockCanvasAndPost(canvas)
        }
    }

    override fun clear(surface: Surface) {
        val canvas = surface.lockCanvas(null)
        try {
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        } finally {
            surface.unlockCanvasAndPost(canvas)
        }
    }
}
