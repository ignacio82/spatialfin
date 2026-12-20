package dev.jdtech.jellyfin.player.beam.video

import android.content.Context
import android.opengl.GLES20
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import dev.jdtech.jellyfin.player.core.StereoModeDetector
import kotlin.math.roundToInt

/**
 * Tier 1 Media3 [GlEffect] producing passive `3840x1080` Full-SBS output for:
 * 1. Top-Bottom / Over-Under (`HALF_OU` / `FULL_OU`) -> Full-SBS repacking with per-eye aspect preservation.
 * 2. `< 16:9` per-eye `HALF_SBS` / `FULL_SBS` centered per-eye pillarboxing inside `[0..1919]` and
 *    `[1920..3839]` (preventing vertical overflow and crossed stereo disparity on 4:3 3D titles).
 */
@UnstableApi
class StereoRepackGlEffect(
    val layout: StereoModeDetector.StereoLayout,
    val perEyeAspect: Float = 16f / 9f,
    val outputWidth: Int = 3840,
    val outputHeight: Int = 1080,
) : GlEffect {

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        StereoRepackShaderProgram(
            useHdr = useHdr,
            layout = layout,
            perEyeAspect = perEyeAspect,
            outputWidth = outputWidth,
            outputHeight = outputHeight,
        )

    override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = false

    companion object {
        private const val EYE_ASPECT_16_9 = 16f / 9f

        /**
         * Computes the effective per-eye display aspect ratio for [layout] given coded dimensions
         * and pixel aspect ratio.
         */
        fun computePerEyeAspect(
            layout: StereoModeDetector.StereoLayout,
            videoWidth: Int,
            videoHeight: Int,
            pixelWidthHeightRatio: Float = 1f,
        ): Float {
            if (videoWidth <= 0 || videoHeight <= 0) return EYE_ASPECT_16_9
            val codedAspect = (videoWidth.toFloat() * pixelWidthHeightRatio.coerceAtLeast(0.1f)) /
                videoHeight.toFloat()
            return when (layout) {
                StereoModeDetector.StereoLayout.FULL_SBS -> codedAspect * 0.5f
                StereoModeDetector.StereoLayout.HALF_SBS -> codedAspect
                StereoModeDetector.StereoLayout.FULL_OU -> codedAspect * 2.0f
                StereoModeDetector.StereoLayout.HALF_OU -> codedAspect
                else -> codedAspect
            }
        }

        /**
         * Returns `true` when [layout] requires Tier 1 [StereoRepackGlEffect] on a `3840x1080`
         * Full-SBS glasses panel (any OU layout, or SBS whose per-eye aspect is `< 16:9`).
         */
        fun requiresTier1Repack(
            layout: StereoModeDetector.StereoLayout,
            videoWidth: Int,
            videoHeight: Int,
            pixelWidthHeightRatio: Float = 1f,
        ): Boolean {
            if (layout.isOu) return true
            if (!layout.isSbs) return false
            val eyeAspect = computePerEyeAspect(layout, videoWidth, videoHeight, pixelWidthHeightRatio)
            return eyeAspect < (EYE_ASPECT_16_9 - 0.03f)
        }

        /**
         * Computes the centered `PlayerView` box height (at full 3840 width) for `>= 16:9`
         * Half-SBS titles rendered zero-copy on Tier 0 with `RESIZE_MODE_FILL` so CinemaScope
         * `2.39:1` HSBS letterboxes symmetrically without vertical stretch.
         */
        fun computeTier0HalfSbsBoxHeightPx(
            fullDisplayWidth: Int,
            fullDisplayHeight: Int,
            videoWidth: Int,
            videoHeight: Int,
            pixelWidthHeightRatio: Float = 1f,
        ): Int {
            if (videoWidth <= 0 || videoHeight <= 0 || fullDisplayWidth <= 0 || fullDisplayHeight <= 0) {
                return fullDisplayHeight
            }
            val fullSbsAspect = (2f * videoWidth.toFloat() * pixelWidthHeightRatio.coerceAtLeast(0.1f)) /
                videoHeight.toFloat()
            if (fullSbsAspect <= 0f) return fullDisplayHeight
            return (fullDisplayWidth.toFloat() / fullSbsAspect)
                .roundToInt()
                .coerceIn(1, fullDisplayHeight)
        }
    }
}

@UnstableApi
private class StereoRepackShaderProgram(
    useHdr: Boolean,
    private val layout: StereoModeDetector.StereoLayout,
    private val perEyeAspect: Float,
    private val outputWidth: Int,
    private val outputHeight: Int,
) : BaseGlShaderProgram(useHdr, /* texturePoolCapacity= */ 1) {

    private val glProgram: GlProgram
    private val isOuInt: Int = if (layout.isOu) 1 else 0
    private val activeScaleX: Float
    private val activeScaleY: Float

    init {
        val eyeTargetAspect = (outputWidth * 0.5f) / outputHeight.toFloat()
        val safePerEye = perEyeAspect.coerceIn(0.5f, 4.0f)
        if (safePerEye < eyeTargetAspect) {
            // Pillarbox inside each 1920x1080 eye slot
            activeScaleX = (safePerEye / eyeTargetAspect).coerceIn(0.2f, 1.0f)
            activeScaleY = 1.0f
        } else {
            // Letterbox inside each 1920x1080 eye slot
            activeScaleX = 1.0f
            activeScaleY = (eyeTargetAspect / safePerEye).coerceIn(0.2f, 1.0f)
        }

        try {
            glProgram = GlProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        } catch (e: Exception) {
            throw VideoFrameProcessingException(e)
        }
        glProgram.setBufferAttribute(
            "aFramePosition",
            GlUtil.getNormalizedCoordinateBounds(),
            GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
        )
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size =
        Size(outputWidth, outputHeight)

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            glProgram.use()
            glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            glProgram.setIntUniform("uIsOu", isOuInt)
            glProgram.setFloatsUniform("uEyeActiveScale", floatArrayOf(activeScaleX, activeScaleY))
            glProgram.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GlUtil.checkGlError()
        } catch (e: Exception) {
            throw VideoFrameProcessingException(e, presentationTimeUs)
        }
    }

    override fun release() {
        super.release()
        runCatching { glProgram.delete() }
    }

    private companion object {
        private const val VERTEX_SHADER = """
            #version 100
            attribute vec4 aFramePosition;
            varying vec2 vTexCoords;
            void main() {
                gl_Position = aFramePosition;
                vTexCoords = vec2(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5);
            }
        """

        private const val FRAGMENT_SHADER = """
            #version 100
            precision highp float;
            uniform sampler2D uTexSampler;
            uniform int uIsOu;
            uniform vec2 uEyeActiveScale;
            varying vec2 vTexCoords;
            void main() {
                bool isRightEye = vTexCoords.x >= 0.5;
                float eyeU = isRightEye ? (vTexCoords.x - 0.5) * 2.0 : vTexCoords.x * 2.0;
                float eyeV = vTexCoords.y;

                // Map eye-slot coordinates into the centered active aspect rectangle.
                float normU = (eyeU - 0.5) / uEyeActiveScale.x + 0.5;
                float normV = (eyeV - 0.5) / uEyeActiveScale.y + 0.5;
                if (normU < 0.0 || normU > 1.0 || normV < 0.0 || normV > 1.0) {
                    gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);
                    return;
                }

                vec2 srcUv;
                if (uIsOu == 1) {
                    // GL texture v=1 is top of video frame (left eye); v=0 is bottom (right eye).
                    float v = isRightEye ? (normV * 0.5) : (0.5 + normV * 0.5);
                    srcUv = vec2(normU, v);
                } else {
                    float u = isRightEye ? (0.5 + normU * 0.5) : (normU * 0.5);
                    srcUv = vec2(u, normV);
                }
                gl_FragColor = texture2D(uTexSampler, srcUv);
            }
        """
    }
}
