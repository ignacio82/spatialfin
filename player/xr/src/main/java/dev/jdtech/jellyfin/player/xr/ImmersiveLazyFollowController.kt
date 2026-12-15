package dev.jdtech.jellyfin.player.xr

import androidx.xr.runtime.math.Pose
import androidx.xr.runtime.math.Quaternion
import androidx.xr.runtime.math.Vector3
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

internal enum class VrSubtitleFollowMode {
    FOLLOW_VIEW,
    FIXED_FORWARD,
}

/**
 * Sole VR subtitle pose controller for 180° and 360° immersive playback.
 *
 * Design invariants:
 * - Places subtitles on a comfortable `2.5 m` curved arc (`2.09 m × 1.18 m`, `R = 2.5 m`) pitched
 *   slightly below eye level (`-12°`).
 * - Dead-zone lazy follow: ignores head turns within `±24°`, waits for `>= 300 ms` of subtitle
 *   silence (or a large `> 45°` turn) before re-anchoring so text never drifts while reading,
 *   and eases smoothly until `< 4°` from the target yaw.
 * - In `VR180` mode, clamps horizontal yaw within `±55°` of the reference forward direction so
 *   subtitles never drift behind the hemisphere edge into black void.
 * - Freezes on `null` or exact `Pose.Identity` (uninitialized/doffed HMD tracking).
 */
internal class ImmersiveLazyFollowController {

    companion object {
        const val VR_SUBTITLE_DEPTH_METERS = 2.5f
        const val VR_SUBTITLE_ARC_WIDTH_METERS = 2.09f
        const val VR_SUBTITLE_ARC_HEIGHT_METERS = 1.18f
        const val VR_SUBTITLE_ARC_RADIUS_METERS = 2.5f

        const val DEAD_ZONE_DEG = 24f
        const val LARGE_TURN_OVERRIDE_DEG = 45f
        const val SETTLE_EPSILON_DEG = 4f
        const val VR180_CLAMP_YAW_DEG = 55f
        const val SILENCE_DEBOUNCE_MS = 300L
        const val LOWER_FIELD_PITCH_DEG = -12f
        const val FOLLOW_LERP_ALPHA = 0.14f
    }

    private var anchorOrigin: Vector3 = Vector3.Zero
    private var referenceForwardYawRad: Float? = null
    private var currentYawRad: Float? = null
    private var isRecentering: Boolean = false
    private var silenceStartMs: Long? = null
    private var lastValidPose: Pose? = null

    fun reset() {
        anchorOrigin = Vector3.Zero
        referenceForwardYawRad = null
        currentYawRad = null
        isRecentering = false
        silenceStartMs = null
        lastValidPose = null
    }

    /** Immediately snaps the subtitle HUD to the viewer's current gaze yaw (clamped for VR180). */
    fun recenterNow(headPose: Pose?, isVr180: Boolean): Pose? {
        if (headPose == null || isExactIdentityPose(headPose)) return lastValidPose
        val headYaw = extractHorizontalYawRad(headPose.rotation)
        anchorOrigin = headPose.translation
        referenceForwardYawRad = headYaw
        currentYawRad = headYaw
        isRecentering = false
        silenceStartMs = null
        val pose = buildArcPose(anchorOrigin, headYaw)
        lastValidPose = pose
        return pose
    }

    fun update(
        headPose: Pose?,
        nowMs: Long,
        isVr180: Boolean,
        hasActiveSubtitleContent: Boolean,
        mode: VrSubtitleFollowMode,
    ): Pose? {
        if (headPose == null || isExactIdentityPose(headPose)) {
            return lastValidPose
        }
        val headYaw = extractHorizontalYawRad(headPose.rotation)
        anchorOrigin = headPose.translation

        if (referenceForwardYawRad == null || currentYawRad == null) {
            referenceForwardYawRad = headYaw
            currentYawRad = headYaw
            isRecentering = false
            silenceStartMs = if (hasActiveSubtitleContent) null else nowMs
            val pose = buildArcPose(anchorOrigin, headYaw)
            lastValidPose = pose
            return pose
        }

        if (mode == VrSubtitleFollowMode.FIXED_FORWARD) {
            isRecentering = false
            val fixedYaw = referenceForwardYawRad!!
            currentYawRad = fixedYaw
            val pose = buildArcPose(anchorOrigin, fixedYaw)
            lastValidPose = pose
            return pose
        }

        // Track continuous silence duration for reading stability.
        if (hasActiveSubtitleContent) {
            silenceStartMs = null
        } else if (silenceStartMs == null) {
            silenceStartMs = nowMs
        }
        val silenceMs = silenceStartMs?.let { (nowMs - it).coerceAtLeast(0L) } ?: 0L

        val desiredYaw = if (isVr180) {
            val refYaw = referenceForwardYawRad!!
            val deltaFromRef = normalizeAngleRad(headYaw - refYaw)
            val clampRad = Math.toRadians(VR180_CLAMP_YAW_DEG.toDouble()).toFloat()
            normalizeAngleRad(refYaw + deltaFromRef.coerceIn(-clampRad, clampRad))
        } else {
            headYaw
        }

        val current = currentYawRad!!
        val errorRad = normalizeAngleRad(desiredYaw - current)
        val errorDeg = Math.toDegrees(abs(errorRad).toDouble()).toFloat()

        if (!isRecentering) {
            if (errorDeg > DEAD_ZONE_DEG &&
                (silenceMs >= SILENCE_DEBOUNCE_MS || errorDeg >= LARGE_TURN_OVERRIDE_DEG)
            ) {
                isRecentering = true
            }
        }

        val nextYaw = if (isRecentering) {
            if (errorDeg < SETTLE_EPSILON_DEG) {
                isRecentering = false
                desiredYaw
            } else {
                normalizeAngleRad(current + errorRad * FOLLOW_LERP_ALPHA)
            }
        } else {
            current
        }

        currentYawRad = nextYaw
        val pose = buildArcPose(anchorOrigin, nextYaw)
        lastValidPose = pose
        return pose
    }

    internal fun buildArcPose(origin: Vector3, yawRad: Float): Pose {
        val pitchRad = Math.toRadians(LOWER_FIELD_PITCH_DEG.toDouble()).toFloat()
        val cosP = cos(pitchRad)
        val sinP = sin(pitchRad)
        // Standard OpenXR forward for yaw = 0 is (0, 0, -1); +yaw rotates counter-clockwise around +Y.
        val forwardX = -sin(yawRad) * cosP
        val forwardY = sinP
        val forwardZ = -cos(yawRad) * cosP
        val pos = Vector3(
            origin.x + forwardX * VR_SUBTITLE_DEPTH_METERS,
            origin.y + forwardY * VR_SUBTITLE_DEPTH_METERS,
            origin.z + forwardZ * VR_SUBTITLE_DEPTH_METERS,
        )
        val rot = viewerFacingRotation(panelPos = pos, viewerPos = origin, allowPitch = true)
        return Pose(pos, rot)
    }

    private fun extractHorizontalYawRad(rotation: Quaternion): Float {
        val forward = rotation * Vector3(0f, 0f, -1f)
        val horizLen = sqrt(forward.x * forward.x + forward.z * forward.z)
        if (horizLen < 1e-4f) return currentYawRad ?: 0f
        return atan2(-forward.x, -forward.z)
    }

    private fun normalizeAngleRad(rad: Float): Float {
        var angle = rad
        val twoPi = (2.0 * PI).toFloat()
        while (angle > PI.toFloat()) angle -= twoPi
        while (angle < -PI.toFloat()) angle += twoPi
        return angle
    }

    private fun isExactIdentityPose(pose: Pose): Boolean {
        val t = pose.translation
        val r = pose.rotation
        if (!t.x.isFinite() || !t.y.isFinite() || !t.z.isFinite()) return true
        if (!r.x.isFinite() || !r.y.isFinite() || !r.z.isFinite() || !r.w.isFinite()) return true
        return t.x == 0f && t.y == 0f && t.z == 0f &&
            r.x == 0f && r.y == 0f && r.z == 0f && (r.w == 1f || r.w == -1f)
    }
}
