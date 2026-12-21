package dev.spatialfin.localsync.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ThreeBandDriftControllerTest {

    @Test
    fun `Zone 1 holds exact hostSpeed inside 120ms deadband and Zone 2 applies 2_5 percent hysteresis`() {
        val controller = ThreeBandDriftController()
        // Zero clock offset
        controller.recordClockSample(t1 = 1_000L, t2 = 1_002L, t3 = 1_002L, t4 = 1_004L)

        // 80 ms behind -> Zone 1 Hold at exact hostSpeed (1.0f)
        val z1 = controller.evaluate(
            hostMediaPosMs = 10_000L,
            hostMonoMs = 2_000L,
            hostSpeed = 1.0f,
            guestMonoMs = 2_000L,
            actualPosMs = 9_920L,
        )
        assertTrue(z1 is ThreeBandDriftController.DriftDecision.Hold)
        assertEquals(1.0f, (z1 as ThreeBandDriftController.DriftDecision.Hold).speed, 0.0001f)

        // Persistent 250 ms behind -> enters Zone 2 speed-up (1.025x)
        var lastDecision: ThreeBandDriftController.DriftDecision? = null
        repeat(4) { i ->
            lastDecision = controller.evaluate(
                hostMediaPosMs = 10_000L + i * 1_000L,
                hostMonoMs = 3_000L + i * 1_000L,
                hostSpeed = 1.0f,
                guestMonoMs = 3_000L + i * 1_000L,
                actualPosMs = 9_750L + i * 1_000L,
            )
        }
        assertTrue(lastDecision is ThreeBandDriftController.DriftDecision.SpeedNudge)
        assertEquals(1.025f, (lastDecision as ThreeBandDriftController.DriftDecision.SpeedNudge).speed, 0.0001f)

        // Hysteresis stays nudging at 80 ms until smoothed drift <= 40 ms, then locks back to hostSpeed
        repeat(6) { i ->
            lastDecision = controller.evaluate(
                hostMediaPosMs = 20_000L + i * 1_000L,
                hostMonoMs = 10_000L + i * 1_000L,
                hostSpeed = 1.0f,
                guestMonoMs = 10_000L + i * 1_000L,
                actualPosMs = 19_990L + i * 1_000L,
            )
        }
        assertTrue(lastDecision is ThreeBandDriftController.DriftDecision.Hold)
    }

    @Test
    fun `HDMI passthrough disables Zone 2 speed nudges and holds until Zone 3 hard seek with 3s cooldown`() {
        val controller = ThreeBandDriftController()
        controller.recordClockSample(t1 = 1_000L, t2 = 1_000L, t3 = 1_000L, t4 = 1_000L)

        // 500 ms drift on HDMI passthrough -> MUST Hold (no PCM time-stretching)
        val passthrough = controller.evaluate(
            hostMediaPosMs = 10_000L,
            hostMonoMs = 2_000L,
            hostSpeed = 1.0f,
            guestMonoMs = 2_000L,
            actualPosMs = 9_500L,
            isPassthroughAudio = true,
        )
        assertTrue(passthrough is ThreeBandDriftController.DriftDecision.Hold)

        // 2_000 ms drift -> Zone 3 HardSeek
        val seek1 = controller.evaluate(
            hostMediaPosMs = 20_000L,
            hostMonoMs = 3_000L,
            hostSpeed = 1.0f,
            guestMonoMs = 3_000L,
            actualPosMs = 18_000L,
            isPassthroughAudio = true,
        )
        assertTrue(seek1 is ThreeBandDriftController.DriftDecision.HardSeek)
        assertEquals(1, controller.recentHardSeekCount(3_000L))

        // 1 s later, another 2_000 ms drift is blocked by the 3 s cooldown
        val blocked = controller.evaluate(
            hostMediaPosMs = 21_000L,
            hostMonoMs = 4_000L,
            hostSpeed = 1.0f,
            guestMonoMs = 4_000L,
            actualPosMs = 19_000L,
            isPassthroughAudio = true,
        )
        assertTrue(blocked is ThreeBandDriftController.DriftDecision.Hold)

        // After 3 s cooldown (t=6_500), HardSeek fires again
        val seek2 = controller.evaluate(
            hostMediaPosMs = 23_500L,
            hostMonoMs = 6_500L,
            hostSpeed = 1.0f,
            guestMonoMs = 6_500L,
            actualPosMs = 21_500L,
            isPassthroughAudio = true,
        )
        assertTrue(seek2 is ThreeBandDriftController.DriftDecision.HardSeek)
        assertEquals(2, controller.recentHardSeekCount(6_500L))
    }

    @Test
    fun `guestBtNudgeMs clamps to plus minus 500ms and shifts expected timeline`() {
        val controller = ThreeBandDriftController()
        controller.guestBtNudgeMs = 750L
        assertEquals(500L, controller.guestBtNudgeMs)

        controller.guestBtNudgeMs = 50L
        val decision = controller.evaluate(
            hostMediaPosMs = 10_000L,
            hostMonoMs = 2_000L,
            hostSpeed = 1.0f,
            guestMonoMs = 2_000L,
            actualPosMs = 10_050L,
        )
        assertTrue(decision is ThreeBandDriftController.DriftDecision.Hold)
        assertEquals(0L, (decision as ThreeBandDriftController.DriftDecision.Hold).rawDriftMs)
    }
}
