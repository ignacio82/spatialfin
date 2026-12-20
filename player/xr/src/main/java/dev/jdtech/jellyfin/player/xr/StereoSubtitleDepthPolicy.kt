package dev.jdtech.jellyfin.player.xr

import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Computed world-space placement offset and perspective-matched scale factor for mono subtitles
 * rendered in front of a stereoscopic 3D video surface.
 *
 * @param forwardMeters distance along the video surface's local `+Z` normal (toward the viewer).
 * @param scaleMultiplier perspective scale ratio `(videoDepth - delta) / videoDepth` so subtitles
 *   keep constant apparent angular size as they move forward in stereo depth.
 * @param step clamped slider step in `[MIN_STEP, MAX_STEP]`.
 */
data class StereoDepthPlacement(
    val forwardMeters: Float,
    val scaleMultiplier: Float,
    val step: Int,
)

/**
 * Sagitta-aware 3D stereo subtitle depth policy (session-ephemeral stepped slider `0..5`).
 *
 * Step `0` places subtitles immediately in front of the video screen (respecting the curved
 * screen's chord sagitta so edges never slice through the video surface). Higher steps float
 * subtitles progressively closer to the viewer to prevent binocular depth rivalry against
 * negative-parallax 3D pop-out scenes, while preserving apparent angular size.
 */
object StereoSubtitleDepthPolicy {
    const val MIN_STEP = 0
    const val MAX_STEP = 5
    const val DEFAULT_STEP = 2

    private const val STEP_FORWARD_METERS_AT_REFERENCE_DEPTH = 0.14f
    private const val MAX_FORWARD_FRACTION_OF_DEPTH = 0.35f
    private const val MIN_SCALE_MULTIPLIER = 0.55f

    fun stepLabel(step: Int): String = when (step.coerceIn(MIN_STEP, MAX_STEP)) {
        0 -> "Screen"
        1 -> "Near"
        2 -> "Comfort"
        3 -> "Mid Pop-Out"
        4 -> "Deep Pop-Out"
        else -> "Max Pop-Out"
    }

    /**
     * Computes chord sagitta `R - sqrt(max(0, R^2 - (W/2)^2))` for a cylindrical screen of width
     * [screenWidthMeters] and radius [curveRadiusMeters], returning `0f` for flat screens.
     */
    fun computeCurveSagittaMeters(
        screenWidthMeters: Float,
        curveRadiusMeters: Float,
    ): Float {
        if (!screenWidthMeters.isFinite() || !curveRadiusMeters.isFinite()) return 0f
        if (screenWidthMeters <= 0f || curveRadiusMeters <= 0f) return 0f
        val halfWidth = (screenWidthMeters * 0.5f).coerceAtMost(curveRadiusMeters)
        val underRoot = max(0.0, (curveRadiusMeters.toDouble() * curveRadiusMeters) - (halfWidth.toDouble() * halfWidth))
        return (curveRadiusMeters - sqrt(underRoot).toFloat()).coerceAtLeast(0f)
    }

    fun computePlacement(
        step: Int,
        videoDepthMeters: Float,
        videoScale: Float,
        videoWidthMeters: Float,
        isCurved: Boolean,
        curveRadiusMeters: Float,
    ): StereoDepthPlacement {
        val clampedStep = step.coerceIn(MIN_STEP, MAX_STEP)
        val safeDepth = if (videoDepthMeters.isFinite() && videoDepthMeters > 0.5f) {
            videoDepthMeters
        } else {
            VIDEO_DEPTH_METERS
        }
        val safeScale = if (videoScale.isFinite() && videoScale > 0.05f) {
            videoScale
        } else {
            DEFAULT_VIDEO_PANEL_SCALE
        }

        val sagitta = if (isCurved && curveRadiusMeters > 0f) {
            computeCurveSagittaMeters(
                screenWidthMeters = videoWidthMeters * safeScale,
                curveRadiusMeters = curveRadiusMeters * safeScale,
            )
        } else {
            0f
        }

        val baseStandoff = FLAT_SUBTITLE_STANDOFF_METERS + sagitta
        val depthRatio = safeDepth / VIDEO_DEPTH_METERS
        val stepAdvance = clampedStep * STEP_FORWARD_METERS_AT_REFERENCE_DEPTH * depthRatio
        val maxAdvance = safeDepth * MAX_FORWARD_FRACTION_OF_DEPTH
        val forwardMeters = (baseStandoff + stepAdvance).coerceAtMost(maxAdvance).coerceAtLeast(FLAT_SUBTITLE_STANDOFF_METERS)

        // Maintain constant angular size as the subtitle plane moves closer to the viewer.
        val scaleMultiplier = ((safeDepth - forwardMeters) / safeDepth)
            .coerceIn(MIN_SCALE_MULTIPLIER, 1.0f)

        return StereoDepthPlacement(
            forwardMeters = forwardMeters,
            scaleMultiplier = scaleMultiplier,
            step = clampedStep,
        )
    }

    /**
     * Computes per-eye horizontal convergence pixel shift for passive Full-SBS (`3840x1080`)
     * negative-parallax subtitles (left eye shifted `+offsetPx`, right eye shifted `-offsetPx`),
     * capped to `0..32 px` at `1920 px` eye width.
     */
    fun computeFullSbsConvergenceOffsetPx(step: Int, eyeWidthPx: Int): Int {
        if (eyeWidthPx <= 0) return 0
        return ((step.coerceIn(MIN_STEP, MAX_STEP) * 6f) * (eyeWidthPx / 1920f))
            .roundToInt()
            .coerceIn(0, 32)
    }
}
