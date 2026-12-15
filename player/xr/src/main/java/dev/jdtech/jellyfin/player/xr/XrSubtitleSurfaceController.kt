package dev.jdtech.jellyfin.player.xr

import android.view.Surface
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.xr.runtime.Session
import androidx.xr.runtime.math.FloatSize2d
import androidx.xr.runtime.math.IntSize2d
import androidx.xr.runtime.math.Pose
import androidx.xr.scenecore.Entity
import androidx.xr.scenecore.ExperimentalSurfaceEntityPixelDimensionsApi
import androidx.xr.scenecore.Space
import androidx.xr.scenecore.SurfaceEntity
import androidx.xr.scenecore.scene
import timber.log.Timber

/**
 * Debug / diagnostic override hook (not exposed in user `:settings`). Allows forcing the
 * emergency `SpatialPanel` fallback during on-device Galaxy XR verification or `McpBridge` sessions.
 */
internal object XrSubtitleDebugOverrides {
    var forceSpatialPanelFallback by mutableStateOf(false)
}

/**
 * Owns the lifecycle, placement, shape parity, and fallback state of the transparent SceneCore
 * subtitle [SurfaceEntity].
 *
 * - Exposed as `@Stable` with Compose snapshot-state [activeSurface] and [fallbackActive] so
 *   `LaunchedEffect` keys and `useSurfaceBackend` derivations recompose automatically.
 * - Attaches **no** `MovableComponent` or raycast collider so pointer grabs pass straight through
 *   to `videoEntity`.
 * - Detaches via `setEnabled(false); parent = null` in [release] and **never** calls
 *   `SurfaceEntity.dispose()` (avoiding the Filament `MaterialInstance` leak / SIGABRT documented
 *   at Google IssueTracker 503521336).
 */
@OptIn(ExperimentalSurfaceEntityPixelDimensionsApi::class)
@Stable
internal class XrSubtitleSurfaceController(
    private val entityFactory: (
        session: Session,
        pose: Pose,
        shape: SurfaceEntity.Shape,
        parent: Entity,
    ) -> SurfaceEntity = { session, pose, shape, parent ->
        SurfaceEntity.create(
            session,
            pose,
            shape,
            SurfaceEntity.StereoMode.MONO,
            SurfaceEntity.MediaBlendingMode.TRANSPARENT,
            SurfaceEntity.SuperSampling.PENTAGON,
            SurfaceEntity.SurfaceProtection.NONE,
            parent,
        )
    },
    private val shapeApplier: (
        entity: SurfaceEntity,
        projection: String,
        radiusMeters: Float,
        quad: FloatSize2d,
        curvedScreenEnabled: Boolean,
        wallPinActive: Boolean,
        curveRadiusMeters: Float,
        normalInsetMeters: Float,
    ) -> ShapeApplyResult = ::applySurfaceShapeWithFallback,
    private val colorMetadataApplier: (SurfaceEntity) -> Unit = { entity ->
        XrSurfaceColorMetadata.applySdrFullRangeToSurfaceEntity(entity)
    },
) {
    var activeSurface by mutableStateOf<Surface?>(null)
        private set

    var fallbackActive by mutableStateOf(false)
        private set

    var fallbackReason by mutableStateOf<String?>(null)
        private set

    var entity: SurfaceEntity? = null
        private set

    private var currentBufferWidth: Int = 0
    private var currentBufferHeight: Int = 0
    private var lastQuad: FloatSize2d? = null
    private var lastCurved: Boolean = false
    private var lastCurveRadius: Float = 0f
    private var lastImmersiveHud: Boolean = false

    /**
     * Creates the transparent sibling [SurfaceEntity] under [parent] (defaulting to
     * `session.scene.activitySpace`). Any creation failure latches [fallbackActive] = true so the
     * caller immediately drops to the emergency `SpatialPanel`.
     */
    fun create(
        session: Session,
        initialVideoPose: Pose,
        initialScale: Float,
        initialQuad: FloatSize2d,
        isCurved: Boolean,
        curveRadiusMeters: Float,
        immersiveProjection: Boolean,
        immersiveOverlayPose: Pose? = null,
        bufferWidth: Int = 1920,
        bufferHeight: Int = 1080,
        parent: Entity? = null,
    ): Boolean {
        if (fallbackActive) return false
        if (entity != null && activeSurface != null) return true

        val targetParent = parent ?: runCatching { session.scene.activitySpace }.getOrNull()
        if (targetParent == null) {
            markFallback("activitySpace unavailable")
            return false
        }

        val initialShape = if (immersiveProjection) {
            SurfaceEntity.Shape.Quad(
                FloatSize2d(IMMERSIVE_SUBTITLE_HUD_WIDTH_METERS, IMMERSIVE_SUBTITLE_HUD_HEIGHT_METERS),
            )
        } else if (isCurved && curveRadiusMeters > 0f) {
            runCatching {
                CurvedSurfaceMeshBuilder.buildCylindricalQuad(
                    width = initialQuad.width,
                    height = initialQuad.height,
                    radius = curveRadiusMeters,
                    normalInsetMeters = CURVED_SUBTITLE_INSET_METERS,
                )
            }.getOrElse { error ->
                markFallback("curved mesh build failed: ${error.message}")
                return false
            }
        } else {
            SurfaceEntity.Shape.Quad(initialQuad)
        }

        val initialPose = when {
            immersiveProjection -> immersiveOverlayPose ?: initialVideoPose
            isCurved -> initialVideoPose
            else -> computeFlatSubtitlePose(initialVideoPose)
        }
        val effectiveScale = if (immersiveProjection) 1.0f else initialScale

        return runCatching {
            val created = entityFactory(session, initialPose, initialShape, targetParent)
            created.setScale(effectiveScale)
            colorMetadataApplier(created)
            val safeW = bufferWidth.coerceAtLeast(1)
            val safeH = bufferHeight.coerceAtLeast(1)
            created.setSurfacePixelDimensions(IntSize2d(safeW, safeH))
            val surface = created.getSurface()

            entity = created
            activeSurface = surface
            currentBufferWidth = safeW
            currentBufferHeight = safeH
            lastQuad = initialQuad
            lastCurved = isCurved && !immersiveProjection
            lastCurveRadius = curveRadiusMeters
            lastImmersiveHud = immersiveProjection

            Timber.i(
                "XR_SUBTITLE: created transparent SurfaceEntity buffer=%dx%d curved=%b immersiveHud=%b",
                safeW,
                safeH,
                lastCurved,
                immersiveProjection,
            )
            true
        }.getOrElse { error ->
            Timber.w(error, "XR_SUBTITLE: transparent SurfaceEntity.create failed; enabling SpatialPanel fallback")
            markFallback("SurfaceEntity.create failed: ${error.message}")
            false
        }
    }

    /**
     * Updates the backing `Surface` pixel dimensions via `SurfaceEntity.setSurfacePixelDimensions`.
     * Re-reads `entity.getSurface()` in case the runtime recreates the surface on resize.
     */
    fun updateBufferDimensions(width: Int, height: Int) {
        val target = entity ?: return
        if (fallbackActive) return
        val safeW = width.coerceAtLeast(1)
        val safeH = height.coerceAtLeast(1)
        if (safeW == currentBufferWidth && safeH == currentBufferHeight) return

        runCatching {
            target.setSurfacePixelDimensions(IntSize2d(safeW, safeH))
            currentBufferWidth = safeW
            currentBufferHeight = safeH
            val refreshed = target.getSurface()
            if (refreshed !== activeSurface) {
                activeSurface = refreshed
            }
            Timber.d("XR_SUBTITLE: updated SurfaceEntity pixel dimensions to %dx%d", safeW, safeH)
        }.onFailure { error ->
            Timber.w(error, "XR_SUBTITLE: setSurfacePixelDimensions(%dx%d) failed", safeW, safeH)
            markFallback("setSurfacePixelDimensions failed: ${error.message}")
        }
    }

    /**
     * Updates shape for flat, concentric curved, or 180°/360° `FloatingHud` placement.
     * Enforces shape parity: if curved video is active and the subtitle `CustomMesh` degrades to a
     * flat `Quad` or fails, triggers [markFallback] rather than rendering a flat quad slicing
     * through a curved video screen.
     */
    fun updateShape(
        quad: FloatSize2d,
        curvedScreenEnabled: Boolean,
        wallPinActive: Boolean,
        curveRadiusMeters: Float,
        immersiveProjection: Boolean,
    ) {
        val target = entity ?: return
        if (fallbackActive) return

        val effectiveCurved = !immersiveProjection && curvedScreenEnabled && !wallPinActive && curveRadiusMeters > 0f
        if (
            lastImmersiveHud == immersiveProjection &&
            lastCurved == effectiveCurved &&
            lastQuad == quad &&
            (!effectiveCurved || lastCurveRadius == curveRadiusMeters)
        ) {
            return
        }

        val targetQuad = if (immersiveProjection) {
            FloatSize2d(IMMERSIVE_SUBTITLE_HUD_WIDTH_METERS, IMMERSIVE_SUBTITLE_HUD_HEIGHT_METERS)
        } else {
            quad
        }

        val result = shapeApplier(
            target,
            "flat",
            0f,
            targetQuad,
            effectiveCurved,
            wallPinActive,
            curveRadiusMeters,
            if (effectiveCurved) CURVED_SUBTITLE_INSET_METERS else 0f,
        )

        when (result) {
            ShapeApplyResult.APPLIED -> {
                lastQuad = quad
                lastCurved = effectiveCurved
                lastCurveRadius = curveRadiusMeters
                lastImmersiveHud = immersiveProjection
            }
            ShapeApplyResult.DEGRADED_TO_FLAT -> {
                if (effectiveCurved) {
                    Timber.w("XR_SUBTITLE: curved subtitle mesh degraded to flat Quad; activating SpatialPanel fallback for shape parity")
                    markFallback("curved subtitle CustomMesh rejected")
                } else {
                    lastQuad = quad
                    lastCurved = false
                    lastImmersiveHud = immersiveProjection
                }
            }
            ShapeApplyResult.FAILED -> {
                Timber.w("XR_SUBTITLE: failed to apply subtitle SurfaceEntity shape; activating fallback")
                markFallback("subtitle shape apply failed")
            }
        }
    }

    /** Synchronizes pose and scale for co-located flat or concentric curved placement. */
    fun syncPose(
        videoPose: Pose,
        videoScale: Float,
        isCurved: Boolean,
        space: Space = Space.PARENT,
    ) {
        val target = entity ?: return
        if (fallbackActive || lastImmersiveHud) return
        val subtitlePose = if (isCurved) videoPose else computeFlatSubtitlePose(videoPose)
        runCatching {
            target.setPose(subtitlePose, space)
            target.setScale(videoScale)
        }.onFailure { error ->
            Timber.d(error, "XR_SUBTITLE: syncPose failed")
        }
    }

    /** Synchronizes scale only without modifying entity pose. */
    fun syncScale(videoScale: Float) {
        val target = entity ?: return
        if (fallbackActive || lastImmersiveHud) return
        runCatching {
            target.setScale(videoScale)
        }.onFailure { error ->
            Timber.d(error, "XR_SUBTITLE: syncScale failed")
        }
    }

    /** Synchronizes parent space and optional pose/scale (supports nullable [videoPose] on detach). */
    fun syncParent(
        parent: Entity,
        videoPose: Pose? = null,
        videoScale: Float? = null,
        isCurved: Boolean = false,
        space: Space = Space.ACTIVITY,
    ) {
        val target = entity ?: return
        if (fallbackActive) return
        runCatching {
            target.parent = parent
            if (videoPose != null) {
                val subtitlePose = if (isCurved) videoPose else computeFlatSubtitlePose(videoPose)
                target.setPose(subtitlePose, space)
            }
            if (videoScale != null) {
                target.setScale(videoScale)
            }
        }.onFailure { error ->
            Timber.w(error, "XR_SUBTITLE: syncParent failed")
        }
    }

    /** Positions the subtitle entity as a `1.8 m × 1.0125 m` floating HUD for 180°/360° playback. */
    fun syncImmersiveHudPose(overlayPose: Pose) {
        val target = entity ?: return
        if (fallbackActive) return
        runCatching {
            target.setPose(overlayPose, Space.PARENT)
            target.setScale(1.0f)
        }.onFailure { error ->
            Timber.d(error, "XR_SUBTITLE: syncImmersiveHudPose failed")
        }
    }

    /** Toggles entity visibility when subtitles are disabled or fallback activates. */
    fun setEnabled(enabled: Boolean) {
        val target = entity ?: return
        runCatching { target.setEnabled(enabled && !fallbackActive) }
            .onFailure { Timber.d(it, "XR_SUBTITLE: setEnabled(%b) failed", enabled) }
    }

    /** Latches one-way emergency fallback to `SpatialPanel` for the remainder of this session. */
    fun markFallback(reason: String) {
        if (fallbackActive) return
        fallbackReason = reason
        fallbackActive = true
        Timber.w("XR_SUBTITLE: activating emergency SpatialPanel fallback (reason=%s)", reason)
        release()
    }

    /**
     * Detaches the subtitle entity safely without calling `SurfaceEntity.dispose()` (avoiding
     * Filament `MaterialInstance` leaks / SIGABRT on Galaxy XR, Google IssueTracker 503521336).
     */
    fun release() {
        val target = entity
        entity = null
        activeSurface = null
        currentBufferWidth = 0
        currentBufferHeight = 0
        lastQuad = null
        lastCurved = false
        lastCurveRadius = 0f
        lastImmersiveHud = false
        if (target != null) {
            runCatching {
                target.setEnabled(false)
                target.parent = null
            }.onFailure { error ->
                Timber.d(error, "XR_SUBTITLE: failed to detach subtitle SurfaceEntity")
            }
        }
    }
}
