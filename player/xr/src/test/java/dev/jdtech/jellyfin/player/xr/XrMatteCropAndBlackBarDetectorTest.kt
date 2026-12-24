package dev.jdtech.jellyfin.player.xr

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.xr.runtime.math.FloatSize2d
import androidx.xr.scenecore.SurfaceEntity
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class XrMatteCropAndBlackBarDetectorTest {

    @Test
    fun `NormalizedCropRect sanitizes invalid, sub-epsilon, and over-cropped values`() {
        assertEquals(NormalizedCropRect.NONE, NormalizedCropRect(Float.NaN, -0.1f, 0.001f, 0.002f).sanitized())
        assertEquals(NormalizedCropRect.NONE, NormalizedCropRect(left = 0.35f, right = 0.35f).sanitized())
        assertEquals(NormalizedCropRect.NONE, NormalizedCropRect(top = 0.40f, bottom = 0.30f).sanitized())

        val scope = NormalizedCropRect(top = 0.128f, bottom = 0.128f).sanitized()
        assertTrue(scope.isActive)
        assertEquals(0f, scope.uMin, 1e-5f)
        assertEquals(1f, scope.uMax, 1e-5f)
        assertEquals(0.128f, scope.vBottom, 1e-5f)
        assertEquals(0.872f, scope.vTop, 1e-5f)
        assertEquals(2.39f, scope.effectiveAspectRatio(16f / 9f), 0.02f)
    }

    @Test
    fun `computeCropForTargetAspectRatio and computeCroppedVideoWorldSize preserve exact original aspect ratio`() {
        // 2.39:1 Scope inside 16:9 -> trims top/bottom, keeps width 8.0m, shrinks height cleanly
        val scopeCrop = computeCropForTargetAspectRatio(16f / 9f, 2.39f)
        assertTrue(scopeCrop.isActive)
        assertEquals(0f, scopeCrop.left, 1e-5f)
        assertEquals(0f, scopeCrop.right, 1e-5f)
        assertEquals(scopeCrop.top, scopeCrop.bottom, 1e-5f)
        val scopeQuad = computeCroppedVideoWorldSize(16f / 9f, scopeCrop, baseWidthMeters = 8.0f)
        assertEquals(8.0f, scopeQuad.width, 1e-4f)
        assertEquals(2.39f, scopeQuad.width / scopeQuad.height, 1e-3f)

        // 4:3 Classic inside 16:9 -> trims left/right, keeps height 4.5m, shrinks width to 6.0m
        val pillarCrop = computeCropForTargetAspectRatio(16f / 9f, 4f / 3f)
        assertTrue(pillarCrop.isActive)
        assertEquals(0.125f, pillarCrop.left, 1e-4f)
        assertEquals(0.125f, pillarCrop.right, 1e-4f)
        assertEquals(0f, pillarCrop.top, 1e-5f)
        val pillarQuad = computeCroppedVideoWorldSize(16f / 9f, pillarCrop, baseWidthMeters = 8.0f)
        assertEquals(6.0f, pillarQuad.width, 1e-3f)
        assertEquals(4.5f, pillarQuad.height, 1e-3f)
        assertEquals(4f / 3f, pillarQuad.width / pillarQuad.height, 1e-3f)

        // 4-sided windowboxed 2.39:1 inside 4:3 inside 16:9 -> normalizes back to cinema width with exact aspect
        val windowCrop = NormalizedCropRect(left = 0.125f, right = 0.125f, top = 0.221f, bottom = 0.221f)
        val windowQuad = computeCroppedVideoWorldSize(16f / 9f, windowCrop, baseWidthMeters = 8.0f)
        assertEquals(8.0f, windowQuad.width, 1e-3f)
        val expectedWindowAspect = (16f / 9f) * (windowCrop.activeWidthFraction / windowCrop.activeHeightFraction)
        assertEquals(expectedWindowAspect, windowQuad.width / windowQuad.height, 1e-3f)
    }

    @Test
    fun `CurvedSurfaceMeshBuilder applies uvCrop to both flat and cylindrical meshes`() {
        val crop = NormalizedCropRect(left = 0.1f, top = 0.125f, right = 0.05f, bottom = 0.125f)

        val flat = CurvedSurfaceMeshBuilder.generateFlatMeshData(width = 7.0f, height = 3.5f, uvCrop = crop)
        assertEquals(4, flat.vertexCount)
        assertEquals(2, flat.triangleCount)
        // Top-left (0)
        assertEquals(0.1f, flat.texCoords[0], 1e-5f)
        assertEquals(0.875f, flat.texCoords[1], 1e-5f)
        // Bottom-left (1)
        assertEquals(0.1f, flat.texCoords[2], 1e-5f)
        assertEquals(0.125f, flat.texCoords[3], 1e-5f)
        // Top-right (2)
        assertEquals(0.95f, flat.texCoords[4], 1e-5f)
        assertEquals(0.875f, flat.texCoords[5], 1e-5f)
        // Bottom-right (3)
        assertEquals(0.95f, flat.texCoords[6], 1e-5f)
        assertEquals(0.125f, flat.texCoords[7], 1e-5f)

        val curved = CurvedSurfaceMeshBuilder.generateCylindricalMeshData(
            width = 7.0f,
            height = 3.5f,
            radius = 6.5f,
            segments = 16,
            uvCrop = crop,
        )
        // First column (left)
        assertEquals(0.1f, curved.texCoords[0], 1e-5f)
        assertEquals(0.875f, curved.texCoords[1], 1e-5f)
        assertEquals(0.1f, curved.texCoords[2], 1e-5f)
        assertEquals(0.125f, curved.texCoords[3], 1e-5f)
        // Last column (right)
        val lastColTopUv = (16 * 2) * 2
        val lastColBottomUv = (16 * 2 + 1) * 2
        assertEquals(0.95f, curved.texCoords[lastColTopUv], 1e-5f)
        assertEquals(0.875f, curved.texCoords[lastColTopUv + 1], 1e-5f)
        assertEquals(0.95f, curved.texCoords[lastColBottomUv], 1e-5f)
        assertEquals(0.125f, curved.texCoords[lastColBottomUv + 1], 1e-5f)
    }

    @Test
    fun `applySurfaceShapeWithFallback uses CustomMesh for active flat crop and restores uncropped fallbackQuad on rejection`() {
        val crop = NormalizedCropRect(top = 0.128f, bottom = 0.128f)
        val croppedQuad = FloatSize2d(8.0f, 3.35f)
        val uncroppedQuad = FloatSize2d(8.0f, 4.5f)

        // 1. Accepted flat CustomMesh
        val acceptedShapes = mutableListOf<SurfaceEntity.Shape>()
        val okEntity = mockk<SurfaceEntity>(relaxed = true)
        every { okEntity.shape = capture(acceptedShapes) } returns Unit
        val okResult = applySurfaceShapeWithFallback(
            entity = okEntity,
            projection = "flat",
            radiusMeters = 50f,
            quad = croppedQuad,
            curvedScreenEnabled = false,
            uvCrop = crop,
            fallbackQuad = uncroppedQuad,
        )
        assertEquals(ShapeApplyResult.APPLIED, okResult)
        assertTrue(acceptedShapes.last() is SurfaceEntity.Shape.CustomMesh)

        // 2. Rejected CustomMesh degrades to uncropped fallbackQuad (never squishes uncropped video)
        val fallbackShapes = mutableListOf<SurfaceEntity.Shape>()
        val rejectEntity = mockk<SurfaceEntity>(relaxed = true)
        val shapeSlot = slot<SurfaceEntity.Shape>()
        every { rejectEntity.shape = capture(shapeSlot) } answers {
            val s = shapeSlot.captured
            if (s is SurfaceEntity.Shape.CustomMesh) {
                throw IllegalStateException("CustomMesh rejected")
            }
            fallbackShapes.add(s)
        }
        val degradedResult = applySurfaceShapeWithFallback(
            entity = rejectEntity,
            projection = "flat",
            radiusMeters = 50f,
            quad = croppedQuad,
            curvedScreenEnabled = false,
            uvCrop = crop,
            fallbackQuad = uncroppedQuad,
        )
        assertEquals(ShapeApplyResult.DEGRADED_TO_FLAT, degradedResult)
        val finalQuad = fallbackShapes.last() as SurfaceEntity.Shape.Quad
        assertEquals(uncroppedQuad.width, finalQuad.extents.width, 1e-4f)
        assertEquals(uncroppedQuad.height, finalQuad.extents.height, 1e-4f)
    }

    @Test
    fun `black bar detector identifies 2_39 letterbox, 4_3 pillarbox, windowbox, and 3D SBS bars`() {
        val w = 320
        val h = 180

        // 1. Clean bright 16:9 frame -> no bars
        val fullBright = buildSyntheticFrame(w, h, leftBar = 0, topBar = 0, rightBar = 0, bottomBar = 0)
        val cleanM = XrBlackBarDetector.analyzeArgbFrame(fullBright, w, h)
        assertNotNull(cleanM)
        val cleanCrop = XrBlackBarDetector.aggregateMeasurements(listOf(cleanM!!, cleanM, cleanM))
        assertFalse(cleanCrop.isActive)

        // 2. 2.39:1 letterboxed in 16:9 (23px top & bottom black bars with realistic YUV black = RGB(12,12,12))
        val scopeFrame = buildSyntheticFrame(w, h, leftBar = 0, topBar = 23, rightBar = 0, bottomBar = 23, barRgb = 0xFF0C0C0C.toInt())
        val scopeM = XrBlackBarDetector.analyzeArgbFrame(scopeFrame, w, h)
        assertNotNull(scopeM)
        val scopeCrop = XrBlackBarDetector.aggregateMeasurements(listOf(scopeM!!, scopeM, scopeM))
        assertTrue(scopeCrop.isActive)
        assertEquals(23f / 180f, scopeCrop.top, 0.01f)
        assertEquals(23f / 180f, scopeCrop.bottom, 0.01f)
        assertEquals(0f, scopeCrop.left, 1e-4f)
        assertEquals(0f, scopeCrop.right, 1e-4f)

        // 3. 4:3 pillarboxed in 16:9 (40px left & right black bars)
        val pillarFrame = buildSyntheticFrame(w, h, leftBar = 40, topBar = 0, rightBar = 40, bottomBar = 0)
        val pillarM = XrBlackBarDetector.analyzeArgbFrame(pillarFrame, w, h)
        assertNotNull(pillarM)
        val pillarCrop = XrBlackBarDetector.aggregateMeasurements(listOf(pillarM!!, pillarM, pillarM))
        assertTrue(pillarCrop.isActive)
        assertEquals(40f / 320f, pillarCrop.left, 0.01f)
        assertEquals(40f / 320f, pillarCrop.right, 0.01f)
        assertEquals(0f, pillarCrop.top, 1e-4f)
        assertEquals(0f, pillarCrop.bottom, 1e-4f)

        // 4. 4-sided windowbox
        val winFrame = buildSyntheticFrame(w, h, leftBar = 40, topBar = 24, rightBar = 40, bottomBar = 24)
        val winM = XrBlackBarDetector.analyzeArgbFrame(winFrame, w, h)
        assertNotNull(winM)
        val winCrop = XrBlackBarDetector.aggregateMeasurements(listOf(winM!!, winM, winM))
        assertTrue(winCrop.isActive)
        assertEquals(40f / 320f, winCrop.left, 0.01f)
        assertEquals(24f / 180f, winCrop.top, 0.01f)

        // 5. 3D Side-by-Side (each half is 160x180 with 23px top/bottom bars)
        val sbsFrame = buildSyntheticSbsFrame(w, h, topBar = 23, bottomBar = 23, eyeSideBar = 16)
        val sbsM = XrBlackBarDetector.analyzeArgbFrame(sbsFrame, w, h, stereoMode = "sbs")
        assertNotNull(sbsM)
        assertEquals(23f / 180f, sbsM!!.top, 0.01f)
        assertEquals(23f / 180f, sbsM.bottom, 0.01f)
        assertEquals(16f / 160f, sbsM.left, 0.01f)
        assertEquals(16f / 160f, sbsM.right, 0.01f)
    }

    @Test
    fun `black bar detector skips pitch-black frames and never crops shifting IMAX aspect ratios`() {
        val w = 320
        val h = 180

        // Pitch-black frame returns null
        val darkFrame = IntArray(w * h) { 0xFF050505.toInt() }
        assertNull(XrBlackBarDetector.analyzeArgbFrame(darkFrame, w, h))

        // Shifting IMAX movie: 4 scope scenes + 1 full-frame 16:9 IMAX scene -> conservative min keeps full frame
        val scopeM = XrBlackBarDetector.analyzeArgbFrame(
            buildSyntheticFrame(w, h, 0, 23, 0, 23),
            w,
            h,
        )!!
        val imaxM = XrBlackBarDetector.analyzeArgbFrame(
            buildSyntheticFrame(w, h, 0, 0, 0, 0),
            w,
            h,
        )!!
        val imaxResult = XrBlackBarDetector.aggregateMeasurements(listOf(scopeM, scopeM, imaxM, scopeM, scopeM))
        assertFalse("IMAX full-frame scenes must never be cropped", imaxResult.isActive)
    }

    @Test
    fun `resolveSubtitleBufferSize and computeDisplayAspectRatio honor matte crop and 3D Full-SBS Full-OU`() {
        // 4K 16:9 cropped to 2.39:1 -> subtitle render buffer matches 2.39:1 aspect 1:1
        val scopeCrop = computeCropForTargetAspectRatio(16f / 9f, 2.39f)
        val subSize = resolveSubtitleBufferSize(3840, 2160, crop = scopeCrop)
        assertEquals(2.39f, subSize.renderWidth.toFloat() / subSize.renderHeight.toFloat(), 0.02f)
        assertEquals(2.39f, subSize.storageWidth.toFloat() / subSize.storageHeight.toFloat(), 0.02f)

        // 4:3 Full-SBS (2880x1080) -> 4:3 per eye
        assertEquals(4f / 3f, computeDisplayAspectRatio(2880, 1080, stereoMode = "sbs"), 1e-3f)
        // 2.39:1 Full-OU (1920x1608) -> 2.39:1 per eye
        assertEquals(2.39f, computeDisplayAspectRatio(1920, 1608, stereoMode = "top_bottom"), 0.02f)
        // 4:3 Half-OU (1440x1080) -> stays 4:3
        assertEquals(4f / 3f, computeDisplayAspectRatio(1440, 1080, stereoMode = "top_bottom"), 1e-3f)

        // Manifest detection & Jellyfin HLS -> static direct stream derivation
        assertTrue(XrBlackBarDetector.isStreamingManifestUri(Uri.parse("https://jf.local/videos/1/master.m3u8?api_key=x")))
        assertTrue(XrBlackBarDetector.isStreamingManifestUri(Uri.parse("https://jf.local/videos/1/stream.mpd")))
        assertFalse(XrBlackBarDetector.isStreamingManifestUri(Uri.parse("https://jf.local/Videos/1/stream?static=true")))

        val derived = XrBlackBarDetector.deriveJellyfinStaticStreamUri(
            Uri.parse("http://192.168.1.90:8096/jellyfin/videos/34f3f06f-7c6e-23ae-5b62-f2b6049c9120/master.m3u8?MediaSourceId=ms123&ApiKey=tok999&PlaySessionId=ps1"),
        )
        assertNotNull(derived)
        assertEquals("/jellyfin/Videos/34f3f06f-7c6e-23ae-5b62-f2b6049c9120/stream", derived!!.path)
        assertEquals("true", derived.getQueryParameter("static"))
        assertEquals("ms123", derived.getQueryParameter("MediaSourceId"))
        assertEquals("tok999", derived.getQueryParameter("api_key"))
        assertNull(derived.getQueryParameter("PlaySessionId"))

        // Dolby Vision Profile 5 raw IPTPQc2 uniform non-black matte bars (e.g. solid green bars)
        val dv5BarRgb = 0xFF008600.toInt()
        val dv5Frame = buildSyntheticFrame(320, 180, 0, 10, 0, 10, barRgb = dv5BarRgb)
        val dv5M = XrBlackBarDetector.analyzeArgbFrame(dv5Frame, 320, 180)
        assertNotNull(dv5M)
        assertEquals(dv5BarRgb, dv5M!!.uniformBorderRgb)
        val dv5Crop = XrBlackBarDetector.aggregateMeasurements(listOf(dv5M, dv5M, dv5M))
        assertTrue(dv5Crop.isActive)
        assertEquals(10f / 180f, dv5Crop.top, 0.01f)
        assertEquals(10f / 180f, dv5Crop.bottom, 0.01f)
        // Mixed border colors across scenes must NOT trigger uniform-color crop
        val mismatchM = dv5M.copy(uniformBorderRgb = 0xFF800080.toInt())
        assertFalse(XrBlackBarDetector.aggregateMeasurements(listOf(dv5M, mismatchM, dv5M)).isActive)
    }

    private fun buildSyntheticFrame(
        w: Int,
        h: Int,
        leftBar: Int,
        topBar: Int,
        rightBar: Int,
        bottomBar: Int,
        barRgb: Int = 0xFF000000.toInt(),
    ): IntArray {
        val pixels = IntArray(w * h) { barRgb }
        for (y in topBar until (h - bottomBar)) {
            for (x in leftBar until (w - rightBar)) {
                val r = 100 + ((x * 120) / w)
                val g = 90 + ((y * 120) / h)
                val b = 140
                pixels[y * w + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return pixels
    }

    private fun buildSyntheticSbsFrame(
        w: Int,
        h: Int,
        topBar: Int,
        bottomBar: Int,
        eyeSideBar: Int,
    ): IntArray {
        val pixels = IntArray(w * h) { 0xFF080808.toInt() }
        val halfW = w / 2
        for (eye in 0..1) {
            val xOffset = eye * halfW
            for (y in topBar until (h - bottomBar)) {
                for (x in eyeSideBar until (halfW - eyeSideBar)) {
                    pixels[y * w + xOffset + x] = 0xFF88AACC.toInt()
                }
            }
        }
        return pixels
    }
}
