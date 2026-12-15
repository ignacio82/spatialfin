package dev.jdtech.jellyfin.player.xr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PorterDuff
import android.view.View
import androidx.annotation.OptIn
import androidx.core.graphics.createBitmap
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import timber.log.Timber

/**
 * Renders Media3 fallback [Cue] lists (PGS/VobSub bitmap subtitles, 3D stereoscopic subtitles, or
 * text tracks when `libassSubtitleUsage = "never"`) on the main thread into a 2-slot software
 * [Bitmap] pair, then posts the finished frame asynchronously to the single-writer
 * [SubtitleSurfacePresenter].
 *
 * Uses Media3's built-in [SubtitleView.setFractionalTextSize] scaled strictly relative to 1080p
 * virtual height (never multiplied by Android display `density`), matching `LibassTextRenderer`'s
 * `xrSubtitleSize` baseline (`72 px` at `1080p`).
 */
@OptIn(UnstableApi::class)
internal class XrSurfaceCueRenderer(
    private val context: Context,
    private val presenter: SubtitleSurfacePresenter,
) {
    companion object {
        const val MIN_FRACTIONAL_TEXT_SIZE = 0.025f
        const val MAX_FRACTIONAL_TEXT_SIZE = 0.12f
        const val REFERENCE_HEIGHT_PX = 1080f

        /**
         * Converts SpatialFin's `xrSubtitleSize` preference (default 72, authored in 1080p virtual
         * pixels matching `LibassTextRenderer`) into a density-independent fractional text height
         * for `SubtitleView.setFractionalTextSize`.
         */
        fun computeFractionalTextSize(xrSubtitleSize: Int): Float =
            (xrSubtitleSize.toFloat() / REFERENCE_HEIGHT_PX).coerceIn(
                MIN_FRACTIONAL_TEXT_SIZE,
                MAX_FRACTIONAL_TEXT_SIZE,
            )
    }

    private var subtitleView: SubtitleView? = null
    // 2-slot software Bitmap swap pair so the main thread never draws into the slot currently
    // being blitted by SubtitleSurfacePresenter on the worker thread.
    private val cueBitmapSlots = arrayOfNulls<Bitmap>(2)
    private var nextSlotIndex = 0
    private var lastHadCues = false

    val hasActiveCues: Boolean
        get() = lastHadCues

    /**
     * Renders a temporary preview cue (e.g. while adjusting the 3D Subtitle Depth slider during
     * a silent scene) onto the subtitle surface without mutating ExoPlayer's active track cues.
     */
    fun presentSamplePreviewCue(
        text: String,
        bufferWidth: Int,
        bufferHeight: Int,
        xrSubtitleSize: Int,
        captionStyle: CaptionStyleCompat,
    ) {
        val sampleCue = Cue.Builder().setText(text).build()
        renderCues(
            cues = listOf(sampleCue),
            bufferWidth = bufferWidth,
            bufferHeight = bufferHeight,
            xrSubtitleSize = xrSubtitleSize,
            captionStyle = captionStyle,
            visualSubtitlesEnabled = true,
        )
    }

    private fun ensureSubtitleView(): SubtitleView {
        val existing = subtitleView
        if (existing != null) return existing
        return SubtitleView(context).apply {
            setViewType(SubtitleView.VIEW_TYPE_CANVAS)
            setBackgroundColor(Color.TRANSPARENT)
            setBottomPaddingFraction(0.04f)
            setApplyEmbeddedStyles(true)
            setApplyEmbeddedFontSizes(true)
        }.also { subtitleView = it }
    }

    private fun acquireSwapBitmap(width: Int, height: Int): Bitmap {
        val slot = nextSlotIndex
        nextSlotIndex = (nextSlotIndex + 1) % cueBitmapSlots.size
        val existing = cueBitmapSlots[slot]
        if (existing != null && existing.width == width && existing.height == height) {
            return existing
        }
        return createBitmap(width, height).also {
            it.setHasAlpha(true)
            cueBitmapSlots[slot] = it
        }
    }

    /**
     * Renders [cues] at `(bufferWidth × bufferHeight)` into a software [Bitmap] and posts it to
     * [presenter], or clears the surface when [visualSubtitlesEnabled] is false or [cues] is empty.
     */
    fun renderCues(
        cues: List<Cue>,
        bufferWidth: Int,
        bufferHeight: Int,
        xrSubtitleSize: Int,
        captionStyle: CaptionStyleCompat,
        visualSubtitlesEnabled: Boolean,
    ) {
        if (!presenter.hasAttachedSurface) return
        if (!visualSubtitlesEnabled || cues.isEmpty()) {
            if (lastHadCues) {
                presenter.clearAsync(force = true)
                lastHadCues = false
            }
            return
        }

        val safeW = bufferWidth.coerceAtLeast(1)
        val safeH = bufferHeight.coerceAtLeast(1)
        runCatching {
            val view = ensureSubtitleView()
            view.setStyle(captionStyle)
            view.setFractionalTextSize(computeFractionalTextSize(xrSubtitleSize))
            view.setCues(cues)

            val widthSpec = View.MeasureSpec.makeMeasureSpec(safeW, View.MeasureSpec.EXACTLY)
            val heightSpec = View.MeasureSpec.makeMeasureSpec(safeH, View.MeasureSpec.EXACTLY)
            view.measure(widthSpec, heightSpec)
            view.layout(0, 0, safeW, safeH)

            val bitmap = acquireSwapBitmap(safeW, safeH)
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            view.draw(canvas)

            lastHadCues = true
            presenter.presentBitmapAsync(bitmap)
        }.onFailure { error ->
            Timber.w(error, "XR_SUBTITLE: detached SubtitleView render failed (%dx%d)", safeW, safeH)
        }
    }

    /** Clears the surface via [presenter] without mutating [subtitleView]. */
    fun clear(force: Boolean = true) {
        lastHadCues = false
        presenter.clearAsync(force = force)
    }

    /** Drops view and bitmap references without calling `Bitmap.recycle()`. */
    fun release() {
        subtitleView = null
        cueBitmapSlots.fill(null)
        nextSlotIndex = 0
        lastHadCues = false
    }
}
