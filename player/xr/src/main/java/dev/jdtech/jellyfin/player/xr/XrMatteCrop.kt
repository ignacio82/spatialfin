package dev.jdtech.jellyfin.player.xr

import androidx.compose.runtime.Immutable
import androidx.xr.runtime.math.FloatSize2d
import kotlin.math.abs

/**
 * Normalized edge insets `[0.0, 1.0)` trimming baked-in ("hard-matted") black bars from a video
 * frame before mapping it onto a floating XR cinema surface.
 *
 * Unlike zoom-to-fill, matte cropping trims only the dead black-pixel margins from the mesh UVs
 * and shrinks the physical 3D screen's width/height to match the active picture region — keeping
 * 100% of the active image visible at its exact original pixel aspect ratio.
 */
@Immutable
data class NormalizedCropRect(
    val left: Float = 0f,
    val top: Float = 0f,
    val right: Float = 0f,
    val bottom: Float = 0f,
) {
    /** Sanitized copy enforcing finite bounds, epsilon dead-zone, and minimum 40% active area. */
    fun sanitized(): NormalizedCropRect {
        val l = if (left.isFinite() && left >= EPSILON) left.coerceAtMost(MAX_SINGLE_EDGE_CROP) else 0f
        val t = if (top.isFinite() && top >= EPSILON) top.coerceAtMost(MAX_SINGLE_EDGE_CROP) else 0f
        val r = if (right.isFinite() && right >= EPSILON) right.coerceAtMost(MAX_SINGLE_EDGE_CROP) else 0f
        val b = if (bottom.isFinite() && bottom >= EPSILON) bottom.coerceAtMost(MAX_SINGLE_EDGE_CROP) else 0f
        if (l + r > MAX_AXIS_CROP || t + b > MAX_AXIS_CROP) {
            return NONE
        }
        return if (l == 0f && t == 0f && r == 0f && b == 0f) {
            NONE
        } else {
            NormalizedCropRect(left = l, top = t, right = r, bottom = b)
        }
    }

    val isActive: Boolean
        get() = left >= EPSILON || top >= EPSILON || right >= EPSILON || bottom >= EPSILON

    val activeWidthFraction: Float
        get() = (1f - left - right).coerceIn(MIN_ACTIVE_FRACTION, 1f)

    val activeHeightFraction: Float
        get() = (1f - top - bottom).coerceIn(MIN_ACTIVE_FRACTION, 1f)

    /** Left UV coordinate (Impress `StereoSurface` maps `-x` to `u = 0.0f`). */
    val uMin: Float get() = left.coerceIn(0f, MAX_SINGLE_EDGE_CROP)

    /** Right UV coordinate (Impress `StereoSurface` maps `+x` to `u = 1.0f`). */
    val uMax: Float get() = (1f - right).coerceIn(MIN_ACTIVE_FRACTION, 1f)

    /** Bottom UV coordinate (Impress `StereoSurface` maps `-y` to `v = 0.0f`). */
    val vBottom: Float get() = bottom.coerceIn(0f, MAX_SINGLE_EDGE_CROP)

    /** Top UV coordinate (Impress `StereoSurface` maps `+y` to `v = 1.0f`). */
    val vTop: Float get() = (1f - top).coerceIn(MIN_ACTIVE_FRACTION, 1f)

    /** Resulting display aspect ratio (`width / height`) after trimming these matte bars. */
    fun effectiveAspectRatio(rawDisplayAspectRatio: Float): Float {
        val safeRaw = if (rawDisplayAspectRatio.isFinite() && rawDisplayAspectRatio > 0.1f) {
            rawDisplayAspectRatio
        } else {
            16f / 9f
        }
        val clean = sanitized()
        if (!clean.isActive) return safeRaw
        return safeRaw * (clean.activeWidthFraction / clean.activeHeightFraction)
    }

    companion object {
        val NONE = NormalizedCropRect()

        /** Insets smaller than 0.4% (~4 px on 1080p) are treated as zero to stay on native Quad. */
        const val EPSILON: Float = 0.004f

        /** Maximum fraction removable from any single edge. */
        const val MAX_SINGLE_EDGE_CROP: Float = 0.45f

        /** Maximum combined crop along either axis (keeps at least 40% of the frame). */
        const val MAX_AXIS_CROP: Float = 0.60f

        const val MIN_ACTIVE_FRACTION: Float = 1f - MAX_AXIS_CROP
    }
}

/**
 * User-selectable matte black-bar removal modes for flat and curved XR cinema screens.
 *
 * - [AUTO]: automatically detects and trims baked-in letterbox/pillarbox bars without zooming.
 * - [OFF]: renders the full encoded frame unmodified.
 * - Manual aspect presets ([SCOPE_239] .. [CLASSIC_4_3]): session-ephemeral overrides for streams
 *   where auto-detection is unavailable (e.g., DRM or unseekable live/HLS without Trickplay).
 */
@Immutable
enum class XrMatteCropMode(
    val key: String,
    val title: String,
    val subtitle: String,
    val targetAspectRatio: Float? = null,
) {
    AUTO(
        key = "auto",
        title = "Auto",
        subtitle = "Automatically remove baked-in black bars",
    ),
    OFF(
        key = "off",
        title = "Off (Original)",
        subtitle = "Show full encoded frame without trimming",
    ),
    SCOPE_239(
        key = "239",
        title = "2.39:1 Scope",
        subtitle = "Remove top & bottom bars from 2.39:1 widescreen",
        targetAspectRatio = 2.39f,
    ),
    SCOPE_235(
        key = "235",
        title = "2.35:1 CinemaScope",
        subtitle = "Remove top & bottom bars from 2.35:1 widescreen",
        targetAspectRatio = 2.35f,
    ),
    PANAVISION_220(
        key = "220",
        title = "2.20:1 · 70mm",
        subtitle = "Remove top & bottom bars from 70mm presentation",
        targetAspectRatio = 2.20f,
    ),
    UNIVISIUM_200(
        key = "200",
        title = "2.00:1 Univisium",
        subtitle = "Remove top & bottom bars from 2:1 originals",
        targetAspectRatio = 2.00f,
    ),
    FLAT_185(
        key = "185",
        title = "1.85:1 Flat",
        subtitle = "Remove slim top & bottom theatrical matte",
        targetAspectRatio = 1.85f,
    ),
    CLASSIC_4_3(
        key = "4_3",
        title = "4:3 Classic",
        subtitle = "Remove left & right side bars from 4:3 in 16:9",
        targetAspectRatio = 4f / 3f,
    ),
    ;

    fun resolveCrop(
        rawDisplayAspectRatio: Float,
        detectedCrop: NormalizedCropRect,
    ): NormalizedCropRect = when (this) {
        AUTO -> detectedCrop.sanitized()
        OFF -> NormalizedCropRect.NONE
        else -> computeCropForTargetAspectRatio(
            rawDisplayAspectRatio = rawDisplayAspectRatio,
            targetAspectRatio = targetAspectRatio ?: return NormalizedCropRect.NONE,
        )
    }
}

/**
 * Computes symmetric matte-bar insets to reveal a [targetAspectRatio] active image encoded inside
 * a frame of [rawDisplayAspectRatio] without stretching or changing pixel aspect ratio.
 */
internal fun computeCropForTargetAspectRatio(
    rawDisplayAspectRatio: Float,
    targetAspectRatio: Float,
): NormalizedCropRect {
    if (!rawDisplayAspectRatio.isFinite() || rawDisplayAspectRatio <= 0.1f) return NormalizedCropRect.NONE
    if (!targetAspectRatio.isFinite() || targetAspectRatio <= 0.1f) return NormalizedCropRect.NONE
    if (abs(targetAspectRatio - rawDisplayAspectRatio) < 0.02f) return NormalizedCropRect.NONE

    return if (targetAspectRatio > rawDisplayAspectRatio) {
        // Active picture is wider than the encoded frame -> trim symmetric top/bottom letterbox bars.
        val activeH = (rawDisplayAspectRatio / targetAspectRatio).coerceIn(
            NormalizedCropRect.MIN_ACTIVE_FRACTION,
            1f,
        )
        val inset = ((1f - activeH) * 0.5f).coerceAtLeast(0f)
        NormalizedCropRect(top = inset, bottom = inset).sanitized()
    } else {
        // Active picture is narrower than the encoded frame -> trim symmetric left/right pillarbox bars.
        val activeW = (targetAspectRatio / rawDisplayAspectRatio).coerceIn(
            NormalizedCropRect.MIN_ACTIVE_FRACTION,
            1f,
        )
        val inset = ((1f - activeW) * 0.5f).coerceAtLeast(0f)
        NormalizedCropRect(left = inset, right = inset).sanitized()
    }
}

/**
 * Computes the physical world-meter dimensions of the floating XR cinema screen after removing
 * [crop] matte bars.
 *
 * - For pure letterbox (top/bottom bars): width stays at `uncropped.width` and height shrinks so
 *   active pixels remain at the exact same physical size in space while the bars disappear.
 * - For pure pillarbox (left/right bars): height stays at `uncropped.height` and width shrinks so
 *   active pixels remain at the exact same physical size in space while the side bars disappear.
 * - For 4-sided windowboxing: scales the active picture uniformly so the larger active axis fills
 *   the standard cinema baseline without zooming into or distorting the image.
 */
internal fun computeCroppedVideoWorldSize(
    rawDisplayAspectRatio: Float,
    crop: NormalizedCropRect,
    baseWidthMeters: Float = BASE_VIDEO_WIDTH_METERS,
): FloatSize2d {
    val uncropped = computeVideoWorldSize(
        displayAspectRatio = rawDisplayAspectRatio,
        baseWidthMeters = baseWidthMeters,
    )
    val clean = crop.sanitized()
    if (!clean.isActive) return uncropped

    val activeW = clean.activeWidthFraction
    val activeH = clean.activeHeightFraction
    val normalize = 1f / maxOf(activeW, activeH)
    return FloatSize2d(
        width = uncropped.width * activeW * normalize,
        height = uncropped.height * activeH * normalize,
    )
}

/** Formats a human-readable aspect ratio label (e.g. `"2.39:1"` or `"4:3"`) for UI status copy. */
internal fun formatAspectRatioLabel(aspectRatio: Float): String {
    if (!aspectRatio.isFinite() || aspectRatio <= 0.1f) return "16:9"
    return when {
        abs(aspectRatio - 16f / 9f) < 0.03f -> "16:9"
        abs(aspectRatio - 4f / 3f) < 0.03f -> "4:3"
        abs(aspectRatio - 2.39f) < 0.03f -> "2.39:1"
        abs(aspectRatio - 2.35f) < 0.025f -> "2.35:1"
        abs(aspectRatio - 2.20f) < 0.03f -> "2.20:1"
        abs(aspectRatio - 2.00f) < 0.03f -> "2.00:1"
        abs(aspectRatio - 1.85f) < 0.025f -> "1.85:1"
        else -> String.format(java.util.Locale.US, "%.2f:1", aspectRatio)
    }
}
