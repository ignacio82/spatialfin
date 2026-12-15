package dev.jdtech.jellyfin.player.xr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StereoSubtitleDepthPolicyTest {

    @Test
    fun `flat stereo placement increases forward offset monotonically and preserves apparent angular size`() {
        val placements = (StereoSubtitleDepthPolicy.MIN_STEP..StereoSubtitleDepthPolicy.MAX_STEP).map { step ->
            StereoSubtitleDepthPolicy.computePlacement(
                step = step,
                videoDepthMeters = 6.0f,
                videoScale = 1.39f,
                videoWidthMeters = 8.0f,
                isCurved = false,
                curveRadiusMeters = 0f,
            )
        }
        assertEquals(FLAT_SUBTITLE_STANDOFF_METERS, placements[0].forwardMeters, 1e-4f)
        for (i in 1 until placements.size) {
            assertTrue(placements[i].forwardMeters > placements[i - 1].forwardMeters)
            assertTrue(placements[i].scaleMultiplier < placements[i - 1].scaleMultiplier)
        }
        // Perspective scale check: scale = (depth - forward) / depth
        val p2 = placements[2]
        assertEquals((6.0f - p2.forwardMeters) / 6.0f, p2.scaleMultiplier, 1e-4f)
    }

    @Test
    fun `curved stereo placement accounts for chord sagitta so step 0 clears curved screen edges`() {
        val sagitta = StereoSubtitleDepthPolicy.computeCurveSagittaMeters(
            screenWidthMeters = 8.0f * 1.0f,
            curveRadiusMeters = 6.5f * 1.0f,
        )
        assertTrue("Expected positive sagitta > 1.0m, got $sagitta", sagitta > 1.0f)

        val curvedStep0 = StereoSubtitleDepthPolicy.computePlacement(
            step = 0,
            videoDepthMeters = 6.0f,
            videoScale = 1.0f,
            videoWidthMeters = 8.0f,
            isCurved = true,
            curveRadiusMeters = 6.5f,
        )
        val flatStep0 = StereoSubtitleDepthPolicy.computePlacement(
            step = 0,
            videoDepthMeters = 6.0f,
            videoScale = 1.0f,
            videoWidthMeters = 8.0f,
            isCurved = false,
            curveRadiusMeters = 0f,
        )
        assertTrue(curvedStep0.forwardMeters > flatStep0.forwardMeters + 1.0f)
        // Always capped at 35% of video depth
        assertTrue(curvedStep0.forwardMeters <= 6.0f * 0.35f + 1e-4f)
    }
}
