package dev.jdtech.jellyfin.player.xr

import android.view.Surface
import androidx.xr.runtime.Session
import androidx.xr.runtime.math.FloatSize2d
import androidx.xr.runtime.math.IntSize2d
import androidx.xr.runtime.math.Pose
import androidx.xr.runtime.math.Quaternion
import androidx.xr.runtime.math.Vector3
import androidx.xr.scenecore.Entity
import androidx.xr.scenecore.ExperimentalSurfaceEntityPixelDimensionsApi
import androidx.xr.scenecore.Space
import androidx.xr.scenecore.SurfaceEntity
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalSurfaceEntityPixelDimensionsApi::class)
class XrSubtitleSurfaceControllerTest {

    @Test
    fun `create configures SDR_SRGB_FULL, sets buffer dimensions, and release detaches via parent = null without dispose`() {
        val session = mockk<Session>(relaxed = true)
        val parent = mockk<Entity>(relaxed = true)
        val surface = mockk<Surface>(relaxed = true)
        val entity = mockk<SurfaceEntity>(relaxed = true)
        every { entity.getSurface() } returns surface

        var colorApplied = false
        val controller = XrSubtitleSurfaceController(
            entityFactory = { _, _, _, _ -> entity },
            colorMetadataApplier = { colorApplied = true },
        )

        val created = controller.create(
            session = session,
            initialVideoPose = Pose(Vector3(0f, 0f, -6f), Quaternion.Identity),
            initialScale = 1.39f,
            initialQuad = FloatSize2d(8.0f, 4.5f),
            isCurved = false,
            curveRadiusMeters = 0f,
            immersiveProjection = false,
            bufferWidth = 1920,
            bufferHeight = 1080,
            parent = parent,
        )

        assertTrue(created)
        assertTrue(colorApplied)
        assertSame(surface, controller.activeSurface)
        assertFalse(controller.fallbackActive)
        verify { entity.setScale(1.39f) }
        verify { entity.setSurfacePixelDimensions(IntSize2d(1920, 1080)) }

        controller.release()
        assertNull(controller.activeSurface)
        assertNull(controller.entity)
        verify { entity.setEnabled(false) }
        verify { entity.parent = null }
        verify(exactly = 0) { entity.dispose() }
    }

    @Test
    fun `updateShape activates fallback when curved CustomMesh degrades to flat Quad for shape parity`() {
        val session = mockk<Session>(relaxed = true)
        val parent = mockk<Entity>(relaxed = true)
        val surface = mockk<Surface>(relaxed = true)
        val entity = mockk<SurfaceEntity>(relaxed = true)
        every { entity.getSurface() } returns surface

        val controller = XrSubtitleSurfaceController(
            entityFactory = { _, _, _, _ -> entity },
            shapeApplier = { _, _, _, _, _, _, _, _ -> ShapeApplyResult.DEGRADED_TO_FLAT },
            colorMetadataApplier = {},
        )

        assertTrue(
            controller.create(
                session = session,
                initialVideoPose = Pose(Vector3(0f, 0f, -6f), Quaternion.Identity),
                initialScale = 1.39f,
                initialQuad = FloatSize2d(8.0f, 4.5f),
                isCurved = false,
                curveRadiusMeters = 0f,
                immersiveProjection = false,
                parent = parent,
            ),
        )

        controller.updateShape(
            quad = FloatSize2d(8.0f, 4.5f),
            curvedScreenEnabled = true,
            wallPinActive = false,
            curveRadiusMeters = 6.5f,
            immersiveProjection = false,
        )

        assertTrue(controller.fallbackActive)
        assertNotNull(controller.fallbackReason)
        assertNull(controller.activeSurface)
        verify { entity.parent = null }
    }

    @Test
    fun `VideoStageRig synchronizes pose, scale, and Space_ACTIVITY parent across video and subtitle controller`() {
        val session = mockk<Session>(relaxed = true)
        val parent = mockk<Entity>(relaxed = true)
        val newParent = mockk<Entity>(relaxed = true)
        val videoEntity = mockk<Entity>(relaxed = true)
        val videoRoot = mockk<Entity>(relaxed = true)
        val subEntity = mockk<SurfaceEntity>(relaxed = true)
        val surface = mockk<Surface>(relaxed = true)
        every { subEntity.getSurface() } returns surface

        val controller = XrSubtitleSurfaceController(
            entityFactory = { _, _, _, _ -> subEntity },
            colorMetadataApplier = {},
        )
        assertTrue(
            controller.create(
                session = session,
                initialVideoPose = Pose(Vector3(0f, 0f, -6f), Quaternion.Identity),
                initialScale = 1.39f,
                initialQuad = FloatSize2d(8.0f, 4.5f),
                isCurved = false,
                curveRadiusMeters = 0f,
                immersiveProjection = false,
                parent = parent,
            ),
        )

        val anchorPose = Pose(Vector3(1f, 1.5f, -3f), Quaternion.Identity)
        VideoStageRig.applyParentAndPose(
            videoEntity = videoEntity,
            videoRoot = videoRoot,
            subtitleController = controller,
            parent = newParent,
            videoPose = anchorPose,
            videoScale = 0.325f,
            isCurved = false,
            space = Space.ACTIVITY,
        )

        verify { videoEntity.parent = newParent }
        verify { videoEntity.setPose(anchorPose, Space.ACTIVITY) }
        verify { videoEntity.setScale(0.325f) }
        verify { subEntity.parent = newParent }
        verify {
            subEntity.setPose(
                Pose(Vector3(1f, 1.5f, -3f + FLAT_SUBTITLE_STANDOFF_METERS), Quaternion.Identity),
                Space.ACTIVITY,
            )
        }
        verify { subEntity.setScale(0.325f) }

        // Detach with nullable videoPose reparents without throwing
        VideoStageRig.applyParentAndPose(
            videoEntity = videoEntity,
            videoRoot = videoRoot,
            subtitleController = controller,
            parent = parent,
            videoPose = null,
            videoScale = null,
            isCurved = false,
        )
        verify { subEntity.parent = parent }
        assertEquals(false, controller.fallbackActive)
    }

    @Test
    fun `stereoDepthPlacement persists across VideoStageRig syncPose and syncScale calls`() {
        val session = mockk<Session>(relaxed = true)
        val parent = mockk<Entity>(relaxed = true)
        val videoEntity = mockk<Entity>(relaxed = true)
        val subEntity = mockk<SurfaceEntity>(relaxed = true)
        val surface = mockk<Surface>(relaxed = true)
        every { subEntity.getSurface() } returns surface

        val controller = XrSubtitleSurfaceController(
            entityFactory = { _, _, _, _ -> subEntity },
            colorMetadataApplier = {},
        )
        assertTrue(
            controller.create(
                session = session,
                initialVideoPose = Pose(Vector3(0f, 0f, -6f), Quaternion.Identity),
                initialScale = 1.0f,
                initialQuad = FloatSize2d(8.0f, 4.5f),
                isCurved = false,
                curveRadiusMeters = 0f,
                immersiveProjection = false,
                parent = parent,
            ),
        )

        val placement = StereoDepthPlacement(forwardMeters = 0.6f, scaleMultiplier = 0.9f, step = 4)
        controller.setStereoDepthPlacement(placement)

        val newVideoPose = Pose(Vector3(0f, 0.5f, -6f), Quaternion.Identity)
        VideoStageRig.applyPoseAndScale(
            videoEntity = videoEntity,
            videoRoot = null,
            subtitleController = controller,
            videoPose = newVideoPose,
            videoScale = 1.5f,
            isCurved = false,
        )

        verify {
            subEntity.setPose(
                match { pose ->
                    kotlin.math.abs(pose.translation.x) < 1e-4f &&
                        kotlin.math.abs(pose.translation.y - 0.5f) < 1e-4f &&
                        kotlin.math.abs(pose.translation.z - (-5.4f)) < 1e-4f
                },
                Space.PARENT,
            )
        }
        verify { subEntity.setScale(match<Float> { scale -> kotlin.math.abs(scale - 1.35f) < 1e-4f }) }
    }

    @Test
    fun `immersive VR curved arc degrades gracefully to flat Quad without activating SpatialPanel fallback`() {
        val session = mockk<Session>(relaxed = true)
        val parent = mockk<Entity>(relaxed = true)
        val subEntity = mockk<SurfaceEntity>(relaxed = true)
        val surface = mockk<Surface>(relaxed = true)
        every { subEntity.getSurface() } returns surface

        val controller = XrSubtitleSurfaceController(
            entityFactory = { _, _, _, _ -> subEntity },
            shapeApplier = { _, _, _, _, _, _, _, _ -> ShapeApplyResult.DEGRADED_TO_FLAT },
            colorMetadataApplier = {},
        )
        assertTrue(
            controller.create(
                session = session,
                initialVideoPose = Pose(Vector3(0f, 0f, -6f), Quaternion.Identity),
                initialScale = 1.0f,
                initialQuad = FloatSize2d(8.0f, 4.5f),
                isCurved = false,
                curveRadiusMeters = 0f,
                immersiveProjection = false,
                parent = parent,
            ),
        )

        controller.updateShape(
            quad = FloatSize2d(8.0f, 4.5f),
            curvedScreenEnabled = false,
            wallPinActive = false,
            curveRadiusMeters = 0f,
            immersiveProjection = true,
        )

        assertFalse(controller.fallbackActive)
        assertSame(surface, controller.activeSurface)
    }
}
