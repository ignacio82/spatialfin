package dev.jdtech.jellyfin.player.xr

import android.os.Build
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.xr.runtime.math.FloatSize2d
import androidx.xr.scenecore.SurfaceEntity
import dev.jdtech.jellyfin.models.SpatialFinMediaStream
import dev.jdtech.jellyfin.player.core.ProjectionModeDetector
import dev.jdtech.jellyfin.player.local.domain.pairedStreams
import dev.jdtech.jellyfin.player.local.presentation.PlayerViewModel
import java.util.Locale
import timber.log.Timber

/**
 * Pure helpers for reading track state from a Media3 Player, formatting playback
 * time, and mapping stereo-mode / projection strings. Extracted from
 * SpatialPlayerScreen.kt.
 */

internal fun mapStereoMode(mode: String): SurfaceEntity.StereoMode? = when (mode) {
    "sbs" -> SurfaceEntity.StereoMode.SIDE_BY_SIDE
    "top_bottom" -> SurfaceEntity.StereoMode.TOP_BOTTOM
    "multiview" -> SurfaceEntity.StereoMode.MULTIVIEW_LEFT_PRIMARY
    else -> null
}

/** True for the immersive projections that render onto a hemisphere/sphere. */
internal fun isImmersiveProjection(projection: String): Boolean =
    projection == ProjectionModeDetector.PROJECTION_180 ||
        projection == ProjectionModeDetector.PROJECTION_360

/** Outcome of applying a target [SurfaceEntity.Shape] via [applySurfaceShapeWithFallback]. */
internal enum class ShapeApplyResult {
    APPLIED,
    DEGRADED_TO_FLAT,
    FAILED,
}

/**
 * Maps the player's `"projection"` string to the SceneCore canvas shape. 180° →
 * front hemisphere, 360° → full sphere (both radius [radiusMeters], head at
 * centre), anything else → curved cylindrical mesh when [curvedScreenEnabled] is
 * true and [wallPinActive] is false, flat UV-cropped [SurfaceEntity.Shape.CustomMesh]
 * when [uvCrop] is active, or the native flat [quad].
 */
internal fun mapProjectionShape(
    projection: String,
    radiusMeters: Float,
    quad: FloatSize2d,
    curvedScreenEnabled: Boolean = false,
    wallPinActive: Boolean = false,
    curveRadiusMeters: Float = CurvedSurfaceMeshBuilder.DEFAULT_CURVE_RADIUS_METERS,
    normalInsetMeters: Float = 0f,
    uvCrop: NormalizedCropRect = NormalizedCropRect.NONE,
): SurfaceEntity.Shape {
    val cleanCrop = uvCrop.sanitized()
    return when (projection) {
        ProjectionModeDetector.PROJECTION_180 -> SurfaceEntity.Shape.Hemisphere(radiusMeters)
        ProjectionModeDetector.PROJECTION_360 -> SurfaceEntity.Shape.Sphere(radiusMeters)
        else -> when {
            curvedScreenEnabled && !wallPinActive && curveRadiusMeters > 0f -> {
                CurvedSurfaceMeshBuilder.buildCylindricalQuad(
                    width = quad.width,
                    height = quad.height,
                    radius = curveRadiusMeters,
                    normalInsetMeters = normalInsetMeters,
                    uvCrop = cleanCrop,
                )
            }
            cleanCrop.isActive -> {
                CurvedSurfaceMeshBuilder.buildFlatQuad(
                    width = quad.width,
                    height = quad.height,
                    uvCrop = cleanCrop,
                )
            }
            else -> SurfaceEntity.Shape.Quad(quad)
        }
    }
}

/**
 * Applies the target [SurfaceEntity.Shape] to [entity] and falls back to a flat
 * [SurfaceEntity.Shape.Quad] of size [fallbackQuad] if the runtime firmware rejects
 * [SurfaceEntity.Shape.CustomMesh].
 *
 * Callers passing an active [uvCrop] MUST supply the uncropped world quad as [fallbackQuad] so
 * degrading to a full-UV `Quad` never squishes the uncropped video frame into cropped dimensions.
 *
 * Returns [ShapeApplyResult.APPLIED] if the requested shape succeeded,
 * [ShapeApplyResult.DEGRADED_TO_FLAT] if building or applying the requested shape failed and the
 * flat fallback [fallbackQuad] succeeded, or [ShapeApplyResult.FAILED] if even the fallback failed.
 */
internal fun applySurfaceShapeWithFallback(
    entity: SurfaceEntity,
    projection: String,
    radiusMeters: Float,
    quad: FloatSize2d,
    curvedScreenEnabled: Boolean = false,
    wallPinActive: Boolean = false,
    curveRadiusMeters: Float = CurvedSurfaceMeshBuilder.DEFAULT_CURVE_RADIUS_METERS,
    normalInsetMeters: Float = 0f,
    uvCrop: NormalizedCropRect = NormalizedCropRect.NONE,
    fallbackQuad: FloatSize2d = quad,
): ShapeApplyResult {
    var buildDegraded = false
    val targetShape = runCatching {
        mapProjectionShape(
            projection = projection,
            radiusMeters = radiusMeters,
            quad = quad,
            curvedScreenEnabled = curvedScreenEnabled,
            wallPinActive = wallPinActive,
            curveRadiusMeters = curveRadiusMeters,
            normalInsetMeters = normalInsetMeters,
            uvCrop = uvCrop,
        )
    }.getOrElse { e ->
        Timber.w(e, "Failed to build target surface shape; falling back to flat Quad")
        buildDegraded = true
        SurfaceEntity.Shape.Quad(fallbackQuad)
    }

    // SceneCore Shape.CustomMesh is LIBRARY_GROUP-annotated in alpha XR SDK.
    @android.annotation.SuppressLint("RestrictedApi")
    val applied = runCatching {
        if (targetShape is SurfaceEntity.Shape.CustomMesh) {
            // Impress 1.0.0-beta03 StereoSurface::SetCanvasShape sets internal entity_
            // localScale to (width, height, 1.0f) for Quad and (r, r, r) for Sphere/Hemisphere,
            // but omits SetLocalScale when switching to CustomMesh. Reset localScale to
            // (1.0f, 1.0f, 1.0f) via a unit Quad before applying CustomMesh so vertex
            // positions in meters are not multiplied by the previous shape's dimensions.
            entity.shape = SurfaceEntity.Shape.Quad(FloatSize2d(1.0f, 1.0f))
        }
        entity.shape = targetShape
    }
    if (applied.isSuccess) {
        return if (buildDegraded) ShapeApplyResult.DEGRADED_TO_FLAT else ShapeApplyResult.APPLIED
    }

    Timber.w(
        applied.exceptionOrNull(),
        "SceneCore rejected surface shape %s; falling back to flat Quad",
        targetShape::class.simpleName,
    )
    val fallbackApplied = runCatching {
        entity.shape = SurfaceEntity.Shape.Quad(fallbackQuad)
    }
    return if (fallbackApplied.isSuccess) ShapeApplyResult.DEGRADED_TO_FLAT else ShapeApplyResult.FAILED
}

/**
 * Authoritative container-metadata tier: derives a projection from a decoded
 * video [Format]. media3 exposes only the raw `projectionData` bytes (no parsed
 * 180-vs-360 enum), so we treat any spherical metadata as 360° unless the
 * stereo layout is the mesh kind that VR180 rigs emit. Returns null when the
 * container declares no spherical projection, leaving the filename/manual tiers
 * in charge.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun projectionFromFormat(format: Format): String? {
    if (format.projectionData == null) return null
    return if (format.stereoMode == C.STEREO_MODE_STEREO_MESH) {
        ProjectionModeDetector.PROJECTION_180
    } else {
        ProjectionModeDetector.PROJECTION_360
    }
}

internal fun formatTime(ms: Long): String {
    val totalSeconds = ms / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) String.format("%d:%02d:%02d", hours, minutes, seconds)
    else String.format("%d:%02d", minutes, seconds)
}

internal fun currentChapterName(
    uiState: PlayerViewModel.UiState,
    currentPositionMs: Long,
): String? {
    return uiState.currentChapters
        .sortedBy { it.startPosition }
        .lastOrNull { chapter -> currentPositionMs >= chapter.startPosition }
        ?.name
}

private fun visibleGroups(player: Player, trackType: @C.TrackType Int): List<Tracks.Group> =
    player.currentTracks.groups
        .filter { it.type == trackType && (trackType == C.TRACK_TYPE_TEXT || it.isSupported) }

/**
 * Human-readable name for a track, preferring what the container says and
 * falling back to Jellyfin's metadata for the same track when the container
 * carries no label and no usable language tag.
 */
private fun trackLabel(
    group: Tracks.Group,
    stream: SpatialFinMediaStream?,
    trackType: @C.TrackType Int,
): String {
    val format = group.getTrackFormat(0)
    val label = format.label?.takeIf { it.isNotBlank() }
        ?: stream?.title?.takeIf { it.isNotBlank() }
        ?: displayLanguageOf(group, stream)
        ?: stream?.displayTitle?.takeIf { it.isNotBlank() }
        ?: "Unknown"

    if (trackType != C.TRACK_TYPE_TEXT) return label

    val mime = format.sampleMimeType ?: stream?.codec ?: ""
    val suffix = when {
        mime.contains("subrip", ignoreCase = true) -> " (SRT)"
        mime.contains("vtt", ignoreCase = true) -> " (VTT)"
        mime.contains("ssa", ignoreCase = true) || mime.contains("ass", ignoreCase = true) -> " (ASS)"
        else -> ""
    }
    return label + suffix
}

private fun languageCodeOf(group: Tracks.Group, stream: SpatialFinMediaStream?): String? {
    val format = group.getTrackFormat(0)
    return format.language?.takeUnless { it.isBlank() || it.equals("und", ignoreCase = true) }
        ?: stream?.language?.takeUnless { it.isBlank() || it.equals("und", ignoreCase = true) }
}

private fun displayLanguageOf(group: Tracks.Group, stream: SpatialFinMediaStream?): String? =
    languageCodeOf(group, stream)?.let { code ->
        val base = code.split("-").last()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            Locale.of(base).displayLanguage
        } else {
            @Suppress("DEPRECATION") Locale(base).displayLanguage
        }.takeIf { it.isNotBlank() && !it.equals("und", ignoreCase = true) }
    }

internal fun trackNames(
    player: Player,
    trackType: @C.TrackType Int,
    mediaStreams: List<SpatialFinMediaStream> = emptyList(),
): List<String> {
    val groups = visibleGroups(player, trackType)
    val streams = groups.pairedStreams(mediaStreams)
    return groups.mapIndexed { index, group ->
        trackLabel(group, streams.getOrNull(index), trackType)
    }
}

internal fun selectedTrackName(
    player: Player,
    trackType: @C.TrackType Int,
    mediaStreams: List<SpatialFinMediaStream> = emptyList(),
): String? {
    val groups = visibleGroups(player, trackType)
    val selected = groups.indexOfFirst { groupIsSelected(it) }
    if (selected < 0) return null
    return trackLabel(groups[selected], groups.pairedStreams(mediaStreams).getOrNull(selected), trackType)
}

internal fun selectedTrackLanguage(
    player: Player,
    trackType: @C.TrackType Int,
    mediaStreams: List<SpatialFinMediaStream> = emptyList(),
): String? {
    val groups = visibleGroups(player, trackType)
    val selected = groups.indexOfFirst { groupIsSelected(it) }
    if (selected < 0) return null
    return languageCodeOf(groups[selected], groups.pairedStreams(mediaStreams).getOrNull(selected))
}

internal fun groupIsSelected(group: Tracks.Group): Boolean {
    return (0 until group.length).any { group.isTrackSelected(it) }
}
