package dev.jdtech.jellyfin.player.xr

import androidx.xr.runtime.math.Pose
import androidx.xr.runtime.math.Quaternion
import androidx.xr.runtime.math.Vector3
import kotlin.math.atan2
import kotlin.math.sin
import kotlin.math.cos
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ImmersiveLazyFollowControllerTest {

    private fun poseAtYawDeg(yawDeg: Float, origin: Vector3 = Vector3(0f, 1.6f, 0f)): Pose {
        val halfRad = Math.toRadians(yawDeg.toDouble()) * 0.5
        val q = Quaternion(0f, sin(halfRad).toFloat(), 0f, cos(halfRad).toFloat())
        return Pose(origin, q)
    }

    private fun yawDegFromPose(origin: Vector3, hudPose: Pose): Float {
        val dx = hudPose.translation.x - origin.x
        val dz = hudPose.translation.z - origin.z
        return Math.toDegrees(atan2(-dx.toDouble(), -dz.toDouble())).toFloat()
    }

    @Test
    fun `dead zone ignores turns within 24 deg and silence debounce delays small recenter`() {
        val controller = ImmersiveLazyFollowController()
        val origin = Vector3(0f, 1.6f, 0f)

        // Initial lock at 0 deg
        val initial = controller.update(poseAtYawDeg(0f, origin), nowMs = 1000L, isVr180 = false, hasActiveSubtitleContent = true, mode = VrSubtitleFollowMode.FOLLOW_VIEW)
        assertNotNull(initial)
        assertEquals(0f, yawDegFromPose(origin, initial!!), 0.5f)

        // Turn 20 deg (< 24 deg dead zone) -> must stay at 0 deg even during silence
        val insideDeadZone = controller.update(poseAtYawDeg(20f, origin), nowMs = 2000L, isVr180 = false, hasActiveSubtitleContent = false, mode = VrSubtitleFollowMode.FOLLOW_VIEW)
        assertEquals(0f, yawDegFromPose(origin, insideDeadZone!!), 0.5f)

        // Turn 30 deg (> 24 deg, < 45 deg override) while subtitle is active -> must hold steady
        val whileReading = controller.update(poseAtYawDeg(30f, origin), nowMs = 2500L, isVr180 = false, hasActiveSubtitleContent = true, mode = VrSubtitleFollowMode.FOLLOW_VIEW)
        assertEquals(0f, yawDegFromPose(origin, whileReading!!), 0.5f)

        // Silence starts at 2600ms, only 100ms elapsed at 2700ms (< 300ms debounce) -> still holds steady
        val earlySilence = controller.update(poseAtYawDeg(30f, origin), nowMs = 2600L, isVr180 = false, hasActiveSubtitleContent = false, mode = VrSubtitleFollowMode.FOLLOW_VIEW)
        assertEquals(0f, yawDegFromPose(origin, earlySilence!!), 0.5f)
        val midSilence = controller.update(poseAtYawDeg(30f, origin), nowMs = 2700L, isVr180 = false, hasActiveSubtitleContent = false, mode = VrSubtitleFollowMode.FOLLOW_VIEW)
        assertEquals(0f, yawDegFromPose(origin, midSilence!!), 0.5f)

        // At 2950ms (>= 300ms silence), begins easing toward 30 deg and settles within < 4 deg
        var latest = midSilence
        for (step in 0..30) {
            latest = controller.update(poseAtYawDeg(30f, origin), nowMs = 2950L + step * 33L, isVr180 = false, hasActiveSubtitleContent = false, mode = VrSubtitleFollowMode.FOLLOW_VIEW)!!
        }
        assertEquals(30f, yawDegFromPose(origin, latest), 1.0f)
    }

    @Test
    fun `VR180 clamps yaw to plus or minus 55 deg and Pose Identity freezes tracking`() {
        val controller = ImmersiveLazyFollowController()
        val origin = Vector3(0f, 1.6f, 0f)

        controller.update(poseAtYawDeg(0f, origin), nowMs = 0L, isVr180 = true, hasActiveSubtitleContent = false, mode = VrSubtitleFollowMode.FOLLOW_VIEW)

        // Turn 120 deg in VR180 -> must clamp at +55 deg
        var latest: Pose? = null
        for (step in 0..40) {
            latest = controller.update(poseAtYawDeg(120f, origin), nowMs = 500L + step * 33L, isVr180 = true, hasActiveSubtitleContent = false, mode = VrSubtitleFollowMode.FOLLOW_VIEW)
        }
        assertNotNull(latest)
        assertEquals(55f, yawDegFromPose(origin, latest!!), 1.0f)

        // Pose.Identity (untracked/doffed headset) must freeze at last valid pose
        val frozen = controller.update(Pose.Identity, nowMs = 3000L, isVr180 = true, hasActiveSubtitleContent = false, mode = VrSubtitleFollowMode.FOLLOW_VIEW)
        assertEquals(latest, frozen)
    }

    @Test
    fun `FIXED_FORWARD locks to reference forward yaw and recenterNow updates anchor`() {
        val controller = ImmersiveLazyFollowController()
        val origin = Vector3(0f, 1.6f, 0f)

        controller.update(poseAtYawDeg(10f, origin), nowMs = 0L, isVr180 = false, hasActiveSubtitleContent = false, mode = VrSubtitleFollowMode.FIXED_FORWARD)
        val turned = controller.update(poseAtYawDeg(90f, origin), nowMs = 1000L, isVr180 = false, hasActiveSubtitleContent = false, mode = VrSubtitleFollowMode.FIXED_FORWARD)
        assertEquals(10f, yawDegFromPose(origin, turned!!), 0.5f)

        val recentered = controller.recenterNow(poseAtYawDeg(90f, origin), isVr180 = false)
        assertNotNull(recentered)
        assertEquals(90f, yawDegFromPose(origin, recentered!!), 0.5f)
        assertTrue(recentered.translation.y < origin.y) // pitched below eye level (-12 deg)
    }
}
