# Android XR Subtitle Surface Co-Location and Rendering Pipeline

* **Status:** Verified (Superseded / Extended by [Unified Subtitle Engine & XR Spatial Subtitles](./unified-subtitle-engine-and-xr-spatial-subtitles.md))
* **Author:** SpatialFin Team
* **Target Modules:** `:player:core`, `:player:xr`
* **Key Dependencies:** `androidx.xr.scenecore:1.0.0`, `androidx.xr.compose:1.0.0-rc01`, `androidx.media3:1.11.1`, `player/core/src/main/jniLibs/*/libass_jni.so` (ABI v2, 16 KB aligned)

> **Galaxy XR Gate 0 Verification Summary (2026-12-15):** Confirmed on Samsung Galaxy XR (`SM_I610`) that transparent curved `SurfaceEntity` (`1920×1080`, `curved=true`) runs with zero `SpatialPanel` fallback and zero `BufferQueue` stalls across hide/show transitions, and confirmed via `libass` 0.17.4 source (`ass_fontselect.c:1025-1030`) that `ass_set_fonts_dir` loads every `/system/fonts/*` file into `lib->fontdata` (replaced by NDK `AFontMatcher` in the unified `:player:core` rebuild). See [unified-subtitle-engine-and-xr-spatial-subtitles.md](./unified-subtitle-engine-and-xr-spatial-subtitles.md).

---

## Overview

In SpatialFin's Android XR Full Space players (`player/xr/.../SpatialPlayerScreen.kt` and `player/xr/.../XrFCastInboundPlayerScreen.kt` for inbound FCast network casting), ExoPlayer/MediaCodec decodes video directly onto an opaque Jetpack XR SceneCore `SurfaceEntity` (`8.0 m × 4.5 m` baseline quad at `6.0 m` depth, multiplied by the default user scale `videoPanelScale = 1.39f`, flat or cylindrically curved). Subtitles currently render on a separate flat Jetpack Compose for XR `SpatialPanel` projected `2.0 m` in front of the viewer inside a default `Subspace`.

When playing anime with styled ASS/SSA typesetting (signs, `\pos` overlays, top-corner translations, karaoke) on Samsung Galaxy XR, the subtitle container is noticeably smaller and narrower than the video surface, distorts aspect ratio, clips at rounded corners, sits `4 m` closer to the viewer than the video, and intercepts pointer raycasts that block dragging the video screen.

This design replaces the primary `SpatialPanel` subtitle container with a dedicated transparent SceneCore `SurfaceEntity` (`SurfaceEntity.MediaBlendingMode.TRANSPARENT`, `StereoMode.MONO`) managed as a co-located sibling of the opaque video `SurfaceEntity` through a single `VideoStageRig` transform facade. All `Surface` writes (`libass` text tracks and Media3 fallback cues such as PGS/VobSub) flow through one single-writer `SubtitleSurfacePresenter` on the `"libass-renderer"` thread, using a stereo- and pixel-aspect-aware buffer capped at `2560×1440` (`storage` kept at full display resolution) while leaving ExoPlayer's zero-copy HDR video pipeline untouched. Placement policy (`CoLocatedFlat`, `ConcentricCurved`, `FloatingHud` for 180°/360°) is decoupled from presentation backend so Jetpack Compose `SpatialPanel` becomes an exception-only emergency fallback (with corrected unbounded sizing, `virtualPixelDensity` conversion, and `0.dp` corners).

## The Problem

Bytecode inspection of `androidx.xr.compose:1.0.0-rc01` and codebase analysis of `SpatialPlayerScreen.kt`, `XrFCastInboundPlayerScreen.kt`, `XrPlayerActivity.kt`, and `LibassRenderer.kt` expose five defects in the existing `SpatialPanel` subtitle pipeline:

1. **Default `Subspace` clamps panel width to `1.73 m` (~65% of unscaled 16:9 width):**
   `SpatialPlayerScreen.kt` invokes `Subspace {}` with its default `SubspaceModifier.recommendedSizeIfUnbounded()`, which constrains `maxWidth`/`maxHeight` to `ActivitySpace.recommendedContentBoxInFullSpace` (`1.73 m × 1.61 m × 0.5 m`). The subtitle `SpatialPanel` uses `.width()/.height()` (`enforceIncoming = true`), so an unscaled `8.0 m × 4.5 m` video projected from `6.0 m` to `2.0 m` (`2.667 m × 1.500 m`) is clamped horizontally to `1.73 m × 1.50 m` (~65% width, distorting a `16:9` container into `1.15:1`). Because the `libass` `Image` uses `ContentScale.FillBounds`, ASS text and `\pos` signs are horizontally compressed and misaligned with video artwork. `XrFCastInboundPlayerScreen.kt` has the same `Subspace` clamp.
2. **Wrong meter-to-dp conversion (`* 1000f` vs. `virtualPixelDensity`):**
   Both XR screens convert world meters to dp via `meters * 1000f`. `androidx.xr.compose` (`CoreBasePanelEntity`) computes world meters from `(dp * density) / defaultPixelsPerMeter`. On Android XR's baseline `0.868 dmm/dp` (distance-independent millimeters per dp, ~`1152 dp/m`), `* 1000f` renders every `SpatialPanel` ~13% smaller than intended.
3. **Geometry, curvature, anchoring, and corner mismatches:**
   * **Curved presets (`Subtle`, `Cinema`, `Deep`):** Video renders on a 48-segment cylindrical `CustomMesh` (`CurvedSurfaceMeshBuilder`), while subtitles stay on a flat `SpatialPanel` that cannot match the curved edges.
   * **Wall-pinned mode (`WallAnchor`):** `WallAnchor` scales the `8.0 m` video quad by `WallAnchor.panelScale` (`~0.325f`, ~`2.6 m` wide) and projects overlays `WallAnchor.OVERLAY_FORWARD_METERS` (`1.2 m`) forward from the wall, whereas subtitle sizing still uses the fixed `UI_DEPTH_METERS / VIDEO_DEPTH_METERS` (`2.0 / 6.0 = 0.333`) ratio.
   * **Close-depth clamp & `+50.dp` Z shift:** `projectOverlayPoseTowardViewer` (`player/xr/.../PlayerGeometry.kt`) projects overlays along the head-to-video ray to `min(UI_DEPTH_METERS, dist * 0.85f)` without updating the `1/3` panel-size ratio, and the subtitle `SpatialPanel` adds a hardcoded `+50.dp` Z offset originally intended to clear HUD panels.
   * **Rounded corners:** `SpatialPanel` inherits `SpatialPanelDefaults.shape` (`32.dp` rounded corners), clipping ASS corner signs and top-edge captions.
   * **Anamorphic PAR/SAR:** Video container sizing uses raw `VideoSize.width / height`, ignoring `VideoSize.pixelWidthHeightRatio` (Sample/Pixel Aspect Ratio, hereafter PAR).
4. **4-meter stereo vergence gap and raycast drag blocking:**
   Projecting subtitles at `2.0 m` while cinema video sits at `6.0 m` forces eye vergence jumps between depth planes. When enabled, the subtitle `SpatialPanel` also intercepts pointer raycasts and blocks grabbing the video surface's `MovableComponent`.
5. **Competing `libass` resizers, cross-thread `Bitmap` mutation, and per-frame Compose teardown:**
   `XrPlayerActivity.kt` resizes `libassRenderer` on `onVideoSizeChanged`, while `SpatialPlayerScreen.kt` independently resizes it to panel-scaled pixel dimensions (up to `5333×3000`, `~64 MB` RGBA). `LibassRenderer.kt` mutates a single `cachedBitmap` in place on the `"libass-renderer"` thread while Compose reads it, and `SpatialPlayerScreen.kt` wraps the `Image` in `key(overlayAttachmentVersion, frameVersion)` (where `overlayAttachmentVersion` tracked old `SpatialPanel` re-attachment), tearing down and recreating the Compose node on every subtitle tick. Meanwhile, `XrFCastInboundPlayerActivity.kt` runs a separate `subtitleTicker` that polls `libass` even for non-libass tracks, and `XrFCastInboundPlayerScreen.kt` restricts `libass` to `TEXT_SSA || TEXT_VTT`.

## Goals

* **1:1 video-to-subtitle alignment:** Match subtitle surface width, height, and aspect ratio (including anamorphic PAR and 3D stereo modes) to the video surface across flat free-move, curved presets (`Subtle`/`Cinema`/`Deep`), wall-pinned (`WallAnchor`), and Theater Audio LCR Screen Lock (where SpatialFin locks the video plane onto `theaterAnchorSpace`, the acoustic Left-Center-Right speaker plane of an external AVR).
* **Parallel / concentric depth alignment:** Position flat subtitles at a constant `0.02 m` (`2 cm`) in front of the video surface and curved subtitles on a concentrically inset cylinder (`radius - 0.025 m`), eliminating the 4-meter stereo vergence gap.
* **Zero raycast interference:** Ensure active subtitles never intercept hand/controller raycasts targeting the video surface's `MovableComponent`.
* **Eliminate `SpatialPanel` and Compose overhead on the primary path:** Render both `libass` and Media3 fallback cues directly onto the transparent `SurfaceEntity` through a single-writer presenter, keeping `SpatialPanel` uncomposed when the surface backend is active.
* **Single unified pipeline across both XR players:** Share `LibassRendererState` (`rememberLibassRenderer`) and `VideoStageRig` across `SpatialPlayerScreen` and `XrFCastInboundPlayerScreen`, eliminating duplicate FCast ticker and wiring code.
* **Preserve the direct video pipeline:** Keep ExoPlayer's zero-copy MediaCodec output attached directly to the opaque video `SurfaceEntity` with `ContentColorMetadata` (HDR10/HLG/Dolby Vision) and `SuperSampling.PENTAGON` unchanged.

## Non-Goals

* **No NDK / `libass_jni.so` rebuild:** Do not modify or recompile `player/xr/src/main/cpp/libass_jni.c` or the checked-in `libass_jni.so` binaries; all rendering and re-blit fixes stay in Kotlin.
* **No non-XR player changes:** Do not change Beam (phone), Android TV, or Home Space `MultitaskPlayerActivity` subtitle pipelines.
* **No permanent user-facing pipeline toggle in `:settings`:** Do not expose an end-user `SurfaceEntity` vs. `SpatialPanel` switch in Settings; validate hardware behavior in a Phase 0 Galaxy XR spike and keep any bring-up override debug/MCP-only.
* **No `Stats for Nerds` HUD changes:** Keep subtitle-backend diagnostics in `Timber` logs and `McpBridge` (`player/xr/.../McpBridge.kt`, SpatialFin's internal XR diagnostic/automation bridge) rather than adding cross-module HUD fields in `:player:local`.
* **No subtitle format re-architecture:** Do not change ASS/SRT/VTT/PGS track selection rules (`libassSubtitleUsage` preference: `"auto"`, `"always"`, `"never"`), preserving the existing Media3 `FallbackTextRenderer` path (used for PGS/VobSub bitmap tracks, `libassSubtitleUsage = "never"`, and 3D stereo playback where `LibassTextRenderer` is disabled).

## Open Questions (Phase 0 Galaxy XR Hardware Spike Gate)

Implementation of Phases 1–5 is gated on a focused on-device Galaxy XR hardware spike closing these runtime questions in **Impress** (Android XR SceneCore's underlying native rendering engine):

1. **Transparent `SurfaceEntity` blending, color range, and `SuperSampling`:** Verify `SurfaceEntity.create(..., mediaBlendingMode = SurfaceEntity.MediaBlendingMode.TRANSPARENT)` with `XrSurfaceColorMetadata.SDR_SRGB_FULL` renders premultiplied RGBA buffers from `libass` and `SubtitleView` without dark alpha halos, color-range crushing, SDR-over-HDR10 bloom, z-fighting, or transparency sort inversions—comparing `SuperSampling.PENTAGON` vs. `SuperSampling.NONE`. *(Mitigation: [Risks & Mitigations](#risks--mitigations) #1–#2.)*
2. **Canvas locking mode & `setSurfacePixelDimensions` behavior:** Verify CPU `Surface.lockCanvas(null)` vs. `Surface.lockHardwareCanvas()` on the single `"libass-renderer"` thread, confirm whether `SurfaceEntity.setSurfacePixelDimensions(IntSize2d)` retains the same `Surface` instance or requires re-fetching `entity.getSurface()`, and confirm whether `SurfaceEntity.setEnabled(false)` stops `BufferQueue` draining in Impress. *(Mitigation: [Risks & Mitigations](#risks--mitigations) #3–#4.)*
3. **Curved origin sorting & 180°/360° `FloatingHud` sorting:** Verify (a) whether curved `subtitleSurfaceEntity` at identical world origin (`videoPose`) sorts deterministically in front of curved `videoEntity` or needs a `3 mm` forward origin tie-breaker, and (b) whether a `TRANSPARENT` `Quad` `SurfaceEntity` (`1.8 m × 1.0125 m @ 2.0 m`) renders without depth or alpha inversion inside an inward-facing `Sphere`/`Hemisphere` video `SurfaceEntity`. *(Mitigation: [Risks & Mitigations](#risks--mitigations) #5–#6.)*

## Critical User Journeys (CUJs)

### CUJ 1: Styled ASS Anime Playback (Flat and Curved Cinema)
* **Given:** A user plays a 16:9 or 4:3 anime episode with ASS typesetting (`\pos` signs, top-corner notes, karaoke) in Android XR Full Space on a flat or curved (`Subtle`/`Cinema`/`Deep`) screen.
* **When:** Styled lines and signs appear on screen while the user moves their head, adjusts screen scale/depth, or switches curvature presets.
* **Then:** Subtitles occupy the exact video bounds, stay aligned over the underlying video artwork across head movement and stereoscopic viewing, curve concentrically with the screen, and exhibit no corner clipping or 4-meter vergence jump.

### CUJ 2: Interactive Screen Dragging and Anchoring During Active Dialogue
* **Given:** Dialogue subtitles are visible during playback.
* **When:** The user points at the video screen and drags it via `MovableComponent`, pins it to a wall (`WallAnchor`), or locks it to Theater Audio LCR Screen Lock.
* **Then:** Pointer raycasts pass through the subtitle surface directly to `videoEntity`, dragging starts without obstruction, and the subtitle surface tracks `videoEntity`'s pose, scale, and parent (`activitySpace`, `wallAnchorSpace`, or `theaterAnchorSpace`).

### CUJ 3: Image-Based (PGS / VobSub), 3D Stereo, and Non-`libass` Subtitles
* **Given:** A user plays a Blu-ray rip with PGS/VobSub bitmap cues, a 3D Full-SBS/Top-Bottom movie, or an SRT track with `libassSubtitleUsage = "never"`.
* **When:** ExoPlayer emits Media3 `Cue` frames.
* **Then:** Detached `SubtitleView` (`VIEW_TYPE_CANVAS`) draws cues at proportional text size and stereo-corrected aspect ratio into the single-writer presenter onto the same co-located transparent `SurfaceEntity`.

### CUJ 4: 180°/360° Immersive Playback & Inbound FCast Theater
* **Given:** A user plays a 180°/360° spherical video, or casts subtitled anime via FCast (`XrFCastInboundPlayerActivity`) to Galaxy XR.
* **When:** Subtitles appear or the user switches between 180°/360° and flat projection mid-session.
* **Then:** 180°/360° renders subtitles on a fixed `1.8 m × 1.0125 m` HUD at `2.0 m` (using `FloatingHud` placement on `SurfaceEntity`, or emergency `SpatialPanel` if the Phase 0 spike requires), mid-session projection switches allocate and reposition the surface without blank frames, and FCast playback matches `SpatialPlayerScreen` behavior via shared `rememberLibassRenderer` and `VideoStageRig`.

## Technical Plan (Architecture)

### High-Level Architecture & Data Flow

Placement policy (`CoLocatedFlat`, `ConcentricCurved`, `FloatingHud`) is separated from presentation backend (`TransparentSurfaceEntity` primary vs. exception-only `SpatialPanel` emergency fallback):

```mermaid
flowchart TD
    subgraph SceneGraph["SceneCore Scene Graph (VideoStageRig Facade)"]
        Parent["Active Space\n(activitySpace / wallAnchorSpace / theaterAnchorSpace)"]
        VideoEnt["videoEntity (SurfaceEntity)\nOPAQUE, PENTAGON, MovableComponent\nExoPlayer/MediaCodec Direct HDR"]
        SubEnt["subtitleSurfaceEntity (SurfaceEntity)\nTRANSPARENT, MONO, SDR_SRGB_FULL\nNo MovableComponent (Zero Raycast)"]
        FallbackPanel["Emergency SpatialPanel\nComposed ONLY when !useSurfaceBackend\nUnbounded requiredWidth/Height, 0.dp corners"]

        Parent --> VideoEnt
        Parent --> SubEnt
        Parent -. "only if !useSurfaceBackend" .-> FallbackPanel
    end

    subgraph Geometry["PlayerGeometry.kt & CurvedSurfaceMeshBuilder.kt"]
        GeoCalc["computeDisplayAspectRatio (PAR + stereoMode)\ncomputeVideoWorldSize\nresolveSubtitleBufferSize (720p..1440p raster, full storage)\ncomputeFlatSubtitlePose / buildCylindricalQuad"]
    end

    subgraph Pipeline["Unified Subtitle Pipeline (SpatialPlayerScreen & XrFCastInboundPlayerScreen)"]
        TrackRouter["LibassRendererState (rememberLibassRenderer)\nLibassSubtitleHelper.shouldUseLibass(tracks, pref, stereo)"]
        Libass["LibassRenderer (JNI, unchanged)\nRetains last rendered buffer for re-blit"]
        CueView["XrSurfaceCueRenderer (Main Thread, 0.2-2 Hz)\nDetached SubtitleView (VIEW_TYPE_CANVAS)\nsetFractionalTextSize -> reusable software Bitmap"]
        Presenter["SubtitleSurfacePresenter (Single Writer)\nSole owner of Surface on 'libass-renderer' thread\nFIFO queue, single canvas mode, explicit dest Rect"]
        Ctrl["XrSubtitleSurfaceController (@Stable)\nLazy lifecycle, shape parity, 3-failure circuit breaker"]
    end

    GeoCalc --> VideoEnt
    GeoCalc --> Ctrl
    GeoCalc --> TrackRouter
    Ctrl --> SubEnt
    Ctrl --> Presenter

    TrackRouter -- "useLibass == true\n(ASS/SRT/VTT)" --> Libass
    TrackRouter -- "useLibass == false\n(PGS/VobSub/3D/'never')" --> CueView
    Libass -- "Direct blit on worker thread" --> Presenter
    CueView -- "Async PresentBitmap / Clear" --> Presenter
    Presenter -- "Single-thread lockCanvas / unlockCanvasAndPost" --> SubEnt
    Libass -. "3-slot Bitmap ring\nonly if !useSurfaceBackend" .-> FallbackPanel
    TrackRouter -. "Cues only if !useSurfaceBackend" .-> FallbackPanel
```

**Topology Note:** `subtitleSurfaceEntity` is created as a **sibling** of `videoEntity` under the same parent space (not a child of `videoEntity` or `videoRootEntity`) so Impress's `Quad` `localScale` mechanics and Compose `Subspace` layout passes never corrupt subtitle transforms (see [Alternative D](#alternative-d-parent-subtitlesurfaceentity-as-a-child-of-videoentity-or-videorootentity)). Both entities are mutated strictly through one `VideoStageRig` facade so no code path can move, scale, or reparent `videoEntity` without synchronizing `subtitleSurfaceEntity`.

### Component Breakdown

#### 1. `PlayerGeometry.kt` & `CurvedSurfaceMeshBuilder.kt` (Shared Video/Subtitle Geometry & `VideoStageRig`)
* **Video & Buffer Geometry (`player/xr/.../PlayerGeometry.kt`):**
  * `computeDisplayAspectRatio(videoWidthPx, videoHeightPx, pixelWidthHeightRatio, stereoMode)` — validates positive dimensions (`<= 0` falls back to `16f / 9f`), applies `safePar = pixelWidthHeightRatio` (clamped positive finite, default `1f`), and applies existing `sbs` (halves display width when ratio `> 3.0f`) and `top_bottom` (doubles display width when `height > width`) adjustments.
  * `computeVideoWorldSize(displayAspectRatio, baseWidthMeters = 8.0f)` — returns `FloatSize2d` used for both `videoEntity` and `subtitleSurfaceEntity` quads (`8.0 m × 4.5 m` at 16:9).
  * `resolveSubtitleBufferSize(videoWidthPx, videoHeightPx, pixelWidthHeightRatio, stereoMode, minHeightPx = 720, maxWidthPx = 2560, maxHeightPx = 1440)` — computes `storageWidth × storageHeight` at full PAR- and stereo-adjusted display resolution (for exact `libass` `\pos`/`\an` coordinates) and `renderWidth × renderHeight` preserving aspect ratio, upscaling heights below `minHeightPx` (`640×480 → 960×720`) and capping within `maxWidthPx × maxHeightPx` (`3840×2160 → 2560×1440`; ceiling takes precedence over `minHeightPx` on ultra-wide sources).
  * `computeFlatSubtitlePose(videoPose, standoffMeters = 0.02f)` — shifts along the video plane's local `+Z` normal (`videoPose.rotation * Vector3(0f, 0f, standoffMeters)`) in **world meters independent of `videoScale`**. At `0.02 m` from `6.0 m`, perspective enlargement is `0.33%` (imperceptible), eliminating scale-multiplied ballooning (`10 cm` at `5×` scale).
  * `computeFallbackPanelMetrics(videoWidthMeters, videoHeightMeters, videoScale, videoDepthMeters, uiDepthMeters, pixelsPerMeter, density, immersiveProjection)` — used strictly for emergency `SpatialPanel` fallback (and 180°/360° if Phase 0 requires): returns `1.8 m × 1.0125 m` when `immersiveProjection == true`, or scales `(videoWidthMeters * videoScale, videoHeightMeters * videoScale)` by `overlayProjectionRatio(videoDepthMeters, uiDepthMeters)` (`min(uiDepthMeters, videoDepthMeters * 0.85f) / videoDepthMeters`, clamped `>= 0.15f`), converting meters to dp via `(meters * safePixelsPerMeter) / density` with fallback `DEFAULT_XR_PIXELS_PER_METER = 1152f * density` when `session.scene.virtualPixelDensity.pixelsPerMeter <= 0f`.
* **Concentric Curved Mesh (`player/xr/.../CurvedSurfaceMeshBuilder.kt`):**
  * Extend `generateCylindricalMeshData(...)` and `buildCylindricalQuad(...)` with `normalInsetMeters: Float = 0f`, sanitized as `val safeInset = if (normalInsetMeters.isFinite()) normalInsetMeters.coerceAtLeast(0f) else 0f`.
  * Compute `effectiveRadius = (curveRadiusMeters - safeInset).coerceAtLeast(0.5f)` while keeping the exact half-angle `halfAngle = (width / 2f) / curveRadiusMeters` of the video cylinder so subtitle edges terminate at the same radial rays. Use a **fixed** `CURVED_SUBTITLE_INSET_METERS = 0.025f` independent of `videoScale` so zooming/scaling never rebuilds 48-segment NIO vertex buffers or triggers Impress `Quad(1, 1)` flashes.
* **Transform Facade (`VideoStageRig` in `PlayerGeometry.kt`):**
  * Owns synchronized pose, scale, parent, and placement mutations for `(videoEntity, subtitleSurfaceController)` with explicit `space: Int = Space.PARENT` (`Space.ACTIVITY` when parented to ARCore `wallAnchorSpace` or `theaterAnchorSpace`, whose local axes may be tilted) and nullable `videoPose: Pose?` for detach-to-`activitySpace` transitions. Replaces all scattered manual `syncPose`/`syncParent` call sites across both XR player screens, including voice `onAdjustScale`, `MovableComponent` suspension rollback, standalone wall-anchor suppression, LCR Frame-0 gravity spawn, LCR exit detach, and dark-room `"Lock Here"`.
  * Verify `VoiceControlOverlay` (`player/xr/.../voice/VoiceControlOverlay.kt`, `OrbiterDefaults.Elevation` ~`1.4 cm`) and `CharacterScanOverlay` (AI frame-analysis overlay on `videoRootEntity`) Z-clearance against the `2 cm` flat standoff and curved edge protrusion, raising overlay elevation if needed.

#### 2. `XrSubtitleSurfaceController` & `PlayerTrackUtils.kt` (Entity Lifecycle, Shape Parity & Circuit Breaker)
* **Compose-Reactive Controller (`player/xr/.../XrSubtitleSurfaceController.kt`, `@Stable`):**
  * Exposes Compose snapshot-state `activeSurface: Surface?` and `fallbackActive: Boolean` (backed by `mutableStateOf`) so `LaunchedEffect` keys and `useSurfaceBackend` derivations recompose automatically.
  * **Lazy Allocation & Mid-Session Switching:** Created inside `DisposableEffect(session, shouldAllocateSubtitleSurface)` where `shouldAllocateSubtitleSurface = surfaceBackendRequested && hasSelectedSubtitleTrack`. This avoids idle GPU/VRAM allocation during unsubtitled playback and supports mid-session `180°/360° ↔ Flat` switches without orphaned state. `useSurfaceBackend` requires `activeSurface != null && !fallbackActive`.
  * **Entity Creation:** Calls `SurfaceEntity.create(session, pose, shape, StereoMode.MONO, MediaBlendingMode.TRANSPARENT, superSampling, SurfaceProtection.NONE, parent)` with **no** `MovableComponent` or raycast collider, applies `XrSurfaceColorMetadata.SDR_SRGB_FULL` (`BT709`, `SRGB`, `FULL` added to `player/xr/.../XrSurfaceColorMetadata.kt`), and sets buffer dimensions via `SurfaceEntity.setSurfacePixelDimensions(IntSize2d(renderW, renderH))`.
  * **Shape Parity (`player/xr/.../PlayerTrackUtils.kt`):** Change `applySurfaceShapeWithFallback` to return a `ShapeApplyResult` (`APPLIED`, `DEGRADED_TO_FLAT`, `FAILED`) while keeping the Impress `Quad(1.0f, 1.0f)` pre-reset (required because Impress `1.0.0-beta03` `CustomMesh` omits `SetLocalScale`, leaving stale `(w, h, 1)` scale from a prior `Quad`). If video is curved and subtitle `CustomMesh` returns `DEGRADED_TO_FLAT` or `FAILED`, `XrSubtitleSurfaceController` triggers `markFallback(...)` rather than rendering a flat subtitle quad slicing through a curved video screen.
  * **Scoped Error Handling:** Permanent capability failure (`SurfaceEntity.create(..., TRANSPARENT)` unsupported) trips `fallbackActive = true` immediately. Transient `Surface` draw errors (e.g., Activity pause/resume) check `surface.isValid` and trip `fallbackActive = true` only after 3 consecutive failures.
  * **Safe Teardown (Filament SIGABRT Guard):** `release()` executes `entity.setEnabled(false); entity.parent = null` and **never** calls `SurfaceEntity.dispose()` (which leaks 2 per-eye Filament `MaterialInstance`s and triggers `FMaterial::terminate` SIGABRT on `Session.destroy()`, documented at `XrPlayerActivity.kt:1094–1102`, Google IssueTracker `503521336`).

#### 3. `SubtitleSurfacePresenter` & `LibassRenderer` (Single-Writer Surface Pipeline)
* **Single-Writer Presenter (`player/xr/.../SubtitleSurfacePresenter.kt`):**
  * Runs exclusively on the `"libass-renderer"` `HandlerThread` as the **sole owner** of `subtitleSurfaceEntity.getSurface()` and all `lockCanvas`/`unlockCanvasAndPost`/clear calls. Eliminates dual-thread `Surface` locking, the 100 ms `CountDownLatch`, and illegal in-place `lockHardwareCanvas() → lockCanvas(null)` producer switching on the same `Surface`.
  * Uses **one** consistent canvas mode per `SurfaceEntity` (CPU `lockCanvas(null)` tested first in Phase 0; if switching modes, recreate the `SurfaceEntity`).
  * Blits bitmaps with explicit destination `Rect(0, 0, canvas.width, canvas.height)` and `PorterDuff.Mode.CLEAR` before drawing so transient resize mismatches still fill the surface without ghosting.
  * Exposes async `presentBitmap(bitmap)` and `clear()` methods for `XrSurfaceCueRenderer` (posted onto the presenter thread) and dispatches `onSurfaceError` onto the main thread (`Handler(Looper.getMainLooper()).post`) after clearing `outputSurface = null` on the worker thread.
* **`LibassRenderer` (`player/xr/.../LibassRenderer.kt`) & `LibassRendererState` (`player/xr/.../LibassRendererState.kt`):**
  * Replace `handler.postAtFrontOfQueue` in `renderFrame()` with FIFO `handler.post` (preserving `renderInFlight` single-slot dedup) so lifecycle commands (`attachSurface`, `detachSurface`, `resize`, `destroy`) are never overtaken by render ticks.
  * **Static-Frame Re-Blit Fix:** Because untouched `libass_jni.c:232–235` returns `NULL` when `changed == 0 && ctx->has_cached_frame == 1` (and `clearCache()` flushes active tracks via `ass_flush_events`), `LibassRenderer` retains the last rendered buffer (or reads `nativeGetBuffer(nativeCtx)` when `hasContent == true`) and immediately re-blits on surface attach/resize or re-publishes into the emergency fallback pool on detach. Never call `clearCache()` for redraws.
  * **Emergency Fallback Pool & `frameVersion` Guard:** Replace the single mutated `cachedBitmap` with a 3-slot `Bitmap` ring (`bitmapPool[0..2]`) used only when `!surfaceOutputActive`. In `LibassRendererState.applyRenderResult`, clear `bitmap = null` when `surfaceOutputActive` becomes `true`, and increment `frameVersion++` only when a newly rendered frame actually changes (`newBitmap !== bitmap`). Gate the render loop on `uiState.visualSubtitlesEnabled` (`visualSubtitlesEnabled` reflects whether the user has subtitles enabled and not suppressed by playback mode).
  * Expose `@Volatile val renderWidth: Int` / `val renderHeight: Int` for main-thread `McpBridge.updateLibass(...)` reporting (adding `surfaceOutputActive` and render dimensions to `McpBridge` effect keys), and ensure `destroy()` clears `outputSurface = null` and pool slots without calling `Bitmap.recycle()`.
  * **Strict Teardown Sequence:** Stop render loop → detach `outputSurface` synchronously on presenter queue → `XrSubtitleSurfaceController.release()` (`setEnabled(false); parent = null`) → `LibassRenderer.destroy()`.

#### 4. `XrSurfaceCueRenderer` (Detached `SubtitleView` for Non-`libass` Cues)
* **Role (`player/xr/.../XrSurfaceCueRenderer.kt`):** Renders Media3 `Cue` lists (PGS/VobSub bitmap tracks, 3D stereo, `libassSubtitleUsage = "never"`) on the main thread into a reusable software `Bitmap` sized to `(renderWidth, renderHeight)` at cue cadence (~0.2–2 Hz), then posts `presenter.presentBitmap(bitmap)` (or `presenter.clear()` when `cues.isEmpty() || !visualSubtitlesEnabled`).
* **Styling & Sizing:** Configures detached `SubtitleView` (`setViewType(SubtitleView.VIEW_TYPE_CANVAS)`), applies `CaptionStyleCompat` (`subtitleTextColor`, `subtitleBackgroundColor`, `EDGE_TYPE_OUTLINE` / `EDGE_TYPE_DROP_SHADOW`), sets proportional text size via Media3's built-in `setFractionalTextSize((xrSubtitleSize / 1080f).coerceIn(0.025f, 0.12f))` (where `xrSubtitleSize` defaults to `72` in `AppPreferences`, matching `LibassTextRenderer`'s `72 px` at `PlayResY = 1080` without multiplying by Android display `density`), calls `subtitleView.setCues(cues)`, and runs `measure(EXACTLY)` → `layout(0, 0, w, h)` → `draw(bitmapCanvas)`.
* **FCast Styling:** `XrFCastInboundPlayerScreen` reads the same `appPreferences` (`xrSubtitleSize`, `subtitleTextColor`, `subtitleBackgroundColor`, with default `72` / white / transparent-outline fallback) so FCast and Jellyfin XR playback share identical styling.

#### 5. Unified XR Player Integration & Emergency `SpatialPanel` Fallback
* **Mutually Exclusive Composition (`SpatialPlayerScreen.kt` & `XrFCastInboundPlayerScreen.kt`):**
  * Wrap the entire `SceneCoreEntity(subtitleRoot) { SpatialPanel { ... } }` subtree in `if (!useSurfaceBackend)` so primary playback allocates zero `SurfaceControlViewHost` windows, skips `subtitleRoot` pose updates, and stops updating the hidden `AndroidView(SubtitleView)`.
  * When `!useSurfaceBackend` (emergency runtime fallback or 180°/360° if Phase 0 requires), size `SpatialPanel` with `SubspaceModifier.requiredWidth(metrics.widthDp.dp).requiredHeight(metrics.heightDp.dp)`, `shape = SpatialRoundedCornerShape(CornerSize(0.dp))`, remove `key(overlayAttachmentVersion, frameVersion)` (confining `overlayAttachmentVersion` to fallback logging only), and draw the `libass` `Bitmap` via Compose `Canvas` `drawImage(image, dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()), filterQuality = FilterQuality.High)`.
  * Preserve `scaledVideoWidthDp`/`scaledVideoHeightDp` in `SpatialPlayerScreen.kt` for sibling HUD panels (Pause Logo, Pause Clock, Stats for Nerds, Dark-Room Banner), and fix `recenterImmersiveSurface` (`SpatialPlayerScreen.kt:820`) from `setScale(videoPanelScale)` to `setScale(1.0f)`.
* **FCast Pipeline Unification (`XrFCastInboundPlayerActivity.kt` & `XrFCastInboundPlayerScreen.kt`):**
  * Delete `subtitleTicker`, `cuesState`, `libassBitmapState`, `libassFrameVersionState`, and `onSubtitleResize` from `XrFCastInboundPlayerActivity.kt`; pass `libassRenderer: LibassRenderer?` directly into `XrFCastInboundPlayerScreen`.
  * Reuse `rememberLibassRenderer(...)` (adding `reportToMcp: Boolean = false` for FCast) with `LibassSubtitleHelper.shouldUseLibass(tracks, libassUsagePref, stereoMode)` keyed on `tracksRevision` + `libassUsagePref` (checking whether the active text track is ASS/SRT/VTT, not 3D stereo, and allowed by `libassSubtitleUsage`), and share `VideoStageRig` (with `if (moveInProgress)` guard in the mirror loop).

## Risks & Mitigations

| # | Risk / Limit | Impact | Mitigation |
| :---: | :--- | :--- | :--- |
| 1 | **Premultiplied alpha fringing or SDR-over-HDR10 bloom on `SurfaceEntity`** | Dark edges around anti-aliased ASS glyphs or overly bright SDR white text over `ST2084` HDR10 video. | Set `XrSurfaceColorMetadata.SDR_SRGB_FULL` (`BT709`, `SRGB`, `FULL`) on `subtitleSurfaceEntity`; validate `SuperSampling.PENTAGON` vs. `SuperSampling.NONE` in Phase 0 and switch subtitle entity to `SuperSampling.NONE` if fringing appears. |
| 2 | **Non-throwing Impress blending or sorting regression on future firmware** | Visual artifacts without throwing an exception to trip automatic fallback. | Validate in Phase 0 on Galaxy XR; keep a debug/`McpBridge` backend override for rapid diagnosis; automatic 3-failure circuit breaker covers throwing runtimes. |
| 3 | **`BufferQueue` deadlock when `subtitleSurfaceEntity.setEnabled(false)`** | If Impress stops calling `updateTexImage()` while disabled, posting 2–3 frames deadlocks `"libass-renderer"` in `dequeueBuffer()`. | Gate render loop on `visualSubtitlesEnabled`; either keep `subtitleSurfaceEntity` enabled with a cleared transparent buffer while a subtitle track is active, or verify disabled-entity drain in Phase 0 before toggling `setEnabled(false)`. |
| 4 | **`setSurfacePixelDimensions` invalidates `Surface` or mismatches buffer size** | Drawing to a stale `Surface` or clipped corners during mid-stream resolution changes. | Verify in Phase 0 whether `entity.getSurface()` changes after `setSurfacePixelDimensions(IntSize2d)` (re-attach presenter if so), and always blit with explicit `Rect(0, 0, canvas.width, canvas.height)`. |
| 5 | **Curved `CustomMesh` identical-origin sort flips** | Nondeterministic transparency flickering if Impress sorts by entity origin distance. | Test identical origin (`videoPose`) in Phase 0; if flicker occurs, apply a fixed `3 mm` forward `+Z` origin tie-breaker (and subtract `3 mm` from `CURVED_SUBTITLE_INSET_METERS`). |
| 6 | **Transparent `Quad` inside 180°/360° `Sphere`/`Hemisphere`** | Depth or alpha inversion inside inward-facing spherical video meshes. | Test in Phase 0; because placement and backend are decoupled, routing `immersiveProjection == true` to emergency `SpatialPanel` is a one-line predicate guard if Impress rejects it. |
| 7 | **Memory & CPU bandwidth on 4K karaoke streams** | Full 4K (`3840×2160`) RGBA buffers across native + Kotlin + triple-buffered swapchain would reach `~133–166 MB` and `~2 GB/s` at 60 fps. | Cap raster `renderWidth × renderHeight` at `2560×1440` (`14.7 MB` per buffer, ~60–75 MB total — 56% less than 4K) while keeping `storageW × storageH` at full 4K display size; lazily allocate `subtitleSurfaceEntity` only when a subtitle track is selected. |
| 8 | **3D stereoscopic pop-out occlusion** | A `StereoMode.MONO` subtitle plane `+2 cm` in front of 3D SBS/TB video can conflict with 3D objects emerging in front of the screen plane. | Known limitation of mono-depth subtitles over stereo video; matches standard 3D theater behavior without per-frame disparity maps. Documented for future stereo-depth work. |
| 9 | **1-frame sibling pose lag during fast drags** | Updating two sibling entities (`videoEntity` and `subtitleSurfaceEntity`) in `onMoveUpdate` is non-atomic and can show 1-frame offset during rapid hand movement. | Acceptable trade-off vs. broken Impress child scaling (`Alternative D`); can be eliminated if Phase 0 validates a Compose-free SceneCore `GroupEntity` parent. |
| 10 | **Security & Input Boundary** | Untrusted ASS/SRT/PGS streams from remote Jellyfin or FCast peers. | No new network permissions, file access, or native parsers are introduced; existing `libass_jni.so` and Media3 `SubtitleView` boundaries remain unchanged. |

## Alternatives Considered

### Alternative A: Fix `SpatialPanel` In-Place Only (Keep Subtitles on Compose `SpatialPanel`)
* **Pros:** Zero risk of Impress `MediaBlendingMode.TRANSPARENT` blending or sorting defects; smallest diff.
* **Cons:** Cannot curve concentrically with `Subtle`/`Cinema`/`Deep` curved screens (`SpatialPanel` is strictly planar); keeps `SurfaceControlViewHost` composition overhead and raycast interception blocking `MovableComponent` grabs whenever subtitles are visible; moving `SpatialPanel` from `2.0 m` out to `6.0 m` would require scaling the Compose window to `8.0 m × 4.5 m` (~9,200 dp wide) and still collides with curved video meshes.
* **Reason for Rejection:** Does not solve curved-screen alignment, raycast blocking, or `SurfaceControlViewHost` overhead. Kept strictly as the emergency exception fallback.

### Alternative B: Render Subtitles Directly Into the Video Surface via ExoPlayer `OverlayEffect` / GL Shader
* **Pros:** Single `SurfaceEntity` (guaranteed zero depth/pose drift and single compositor pass).
* **Cons:** Forces ExoPlayer off zero-copy `MediaCodec → Surface` direct output into an OpenGL `Effect` pipeline, breaking Dolby Vision / HDR10 hardware passthrough (`ContentColorMetadata`) and increasing GPU/battery load on Galaxy XR.
* **Reason for Rejection:** Violates the requirement to preserve ExoPlayer's zero-copy HDR video pipeline.

### Alternative C: Rewrite `libass_jni.c` to Blit Directly to `ANativeWindow_Buffer`
* **Pros:** Eliminates the intermediate Kotlin `Bitmap` copy in `LibassRenderer`.
* **Cons:** Requires NDK toolchain rebuilds of checked-in `arm64-v8a`/`armeabi-v7a` `.so` libraries and still does not handle Media3 PGS/VobSub/`libassSubtitleUsage = "never"` cues.
* **Reason for Rejection:** Out of scope for this change; can be pursued independently as a follow-up optimization without changing the `SurfaceEntity` architecture.

### Alternative D: Parent `subtitleSurfaceEntity` as a Child of `videoEntity` or `videoRootEntity`
* **Pros:** Automatic scene-graph transform inheritance without a software rig.
* **Cons:**
  * Parenting under `videoEntity`: In Impress `1.0.0-beta03`, `SurfaceEntity.Shape.Quad(w, h)` applies `SetLocalScale(w, h, 1)` on the entity's internal node while `CustomMesh` omits `SetLocalScale` (retaining any prior `(w, h, 1)` scale unless pre-reset with `Quad(1, 1)`), causing a child `SurfaceEntity` to inherit non-uniform `Quad` scale and distort its own mesh or local Z offset.
  * Parenting under `videoRootEntity`: `videoRootEntity` is owned by Jetpack Compose's `SceneCoreEntity` inside `Subspace`, whose layout passes can overwrite child poses and scales.
* **Reason for Rejection:** Causes non-uniform scaling defects and `Subspace` pose overrides. A sibling `SurfaceEntity` driven by `VideoStageRig` avoids both issues (a Compose-free SceneCore `GroupEntity` may still be validated in Phase 0 as a drop-in upgrade behind `VideoStageRig`).

## Non-Functional Requirements

* **Memory & CPU Performance:** Using video-derived buffer dimensions (`minHeightPx = 720`, capped within `2560×1440`, preserving aspect ratio — e.g., `960×720` for 4:3 SD, `1920×1080` for 1080p, `2560×1440` for 4K) reduces 1080p anime RGBA buffer memory by up to ~87% (from the peak `5333×3000` panel-scaled buffer of `~64 MB` to `~8.3 MB` at `1920×1080`) and cuts 4K subtitle memory/CPU bandwidth by 56% (`14.7 MB` vs. `33.2 MB` per buffer). Direct `Surface` presentation avoids per-frame Compose recompositions on subtitle render ticks.
* **Thread Safety:** All `Surface` writes (`libass` blits and Media3 cue `PresentBitmap`/`Clear`) serialize through the single-writer `SubtitleSurfacePresenter` on `"libass-renderer"`. Emergency fallback writes into a 3-slot `Bitmap` ring so each frame writes to a distinct slot rather than mutating the previous frame's `Bitmap` in place.
* **Observability & Diagnostics:** Emit structured `Timber` logs for subtitle backend selection, buffer dimensions (`render` vs. `storage`), shape-parity results, and circuit-breaker fallback reasons, and update `McpBridge.updateLibass(...)` with `surfaceOutputActive` and `@Volatile` `renderWidth`/`renderHeight`.
* **Fallback Reliability:** Capability failure in `SurfaceEntity.create(..., TRANSPARENT)`, `ShapeApplyResult` degradation/failure during curved playback, or 3 consecutive `Surface` lock/post failures transition to the emergency `SpatialPanel` fallback without interrupting playback.

## Future Improvements

* **Direct JNI `ANativeWindow` Blit (Zero Kotlin `Bitmap` Copy):** Pass `subtitleSurfaceEntity.getSurface()` into `libass_jni.c` via `ANativeWindow_fromSurface` + `ANativeWindow_lock` with dirty-rect blitting (`dirty_x1..dirty_y2` already computed in `libass_jni.c`), removing the Kotlin `Bitmap` copy and per-frame full-surface `memset`.
* **Stereo-Depth Subtitle Parallax for 3D Movies:** Support configurable negative stereo disparity (`StereoMode.SIDE_BY_SIDE` or per-eye offset) for 3D movies so subtitles can sit comfortably in front of pop-out 3D objects.

---

## Detailed Implementation Plan

Work is partitioned into **six incremental phases (Phase 0–Phase 5)** across ~11 files. Each phase leaves the repository buildable and verifiable before proceeding to the next.

### Phase 0: Galaxy XR Hardware Spike (Prerequisite Gate)
* **Goal:** Close Open Questions 1–3 on a physical Samsung Galaxy XR before writing production code.
* **Verify on device:**
  1. `SurfaceEntity.create(..., MediaBlendingMode.TRANSPARENT)` with `XrSurfaceColorMetadata.SDR_SRGB_FULL`: confirm premultiplied RGBA blending over SDR and HDR10 video with `SuperSampling.PENTAGON` vs. `SuperSampling.NONE`.
  2. Single-thread CPU `Surface.lockCanvas(null)` vs. `lockHardwareCanvas()` throughput and visual output; confirm whether `SurfaceEntity.setSurfacePixelDimensions(IntSize2d)` preserves `getSurface()`.
  3. Confirm whether `SurfaceEntity.setEnabled(false)` continues draining `BufferQueue` without blocking or requires keeping the entity enabled with a cleared transparent buffer.
  4. Confirm curved `CustomMesh` identical-origin sorting (vs. `3 mm` tie-breaker) and transparent `Quad` sorting inside 180°/360° `Sphere`/`Hemisphere` (plus optional test of a Compose-free SceneCore `GroupEntity` parent).
* **Checkpoint:** Record observed answers in Open Questions and lock constants (`superSampling`, canvas mode, curved origin tie-breaker, 180°/360° backend predicate).

### Phase 1: Geometry, Concentric Curved Mesh, Color Metadata & Shape Parity
* **Files Modified:**
  1. `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/PlayerGeometry.kt`
     * Add `computeDisplayAspectRatio` (PAR + `sbs`/`top_bottom` adjustments, `<= 0` → `16f / 9f`), `computeVideoWorldSize`, `resolveSubtitleBufferSize` (PAR + `stereoMode`, `storage` at full display size, `render` aspect-preserving with `minHeightPx = 720` and `maxWidthPx = 2560` / `maxHeightPx = 1440` where cap wins over `minHeightPx`), `computeFlatSubtitlePose` (constant `0.02 m` world standoff independent of `videoScale`), shared `overlayProjectionRatio`, and `computeFallbackPanelMetrics` (180°/360° fixed `1.8 m × 1.0125 m` HUD + clamped overlay projection ratio multiplied by scaled video world meters, using `session.scene.virtualPixelDensity.convertMetersToPixels(meters) / density` with fallback `~1152 dp/m`).
  2. `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/CurvedSurfaceMeshBuilder.kt`
     * Add `normalInsetMeters: Float = 0f` to `generateCylindricalMeshData` and `buildCylindricalQuad`, with `safeInset = if (normalInsetMeters.isFinite()) normalInsetMeters.coerceAtLeast(0f) else 0f` and `effectiveRadius = (curveRadiusMeters - safeInset).coerceAtLeast(0.5f)` preserving the video cylinder's `halfAngle`.
  3. `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/PlayerTrackUtils.kt`
     * Add `normalInsetMeters: Float = 0f` to `applySurfaceShapeWithFallback` and return `ShapeApplyResult` (`APPLIED`, `DEGRADED_TO_FLAT`, `FAILED`) while keeping the Impress `Quad(1.0f, 1.0f)` pre-reset before `CustomMesh`.
  4. `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/XrSurfaceColorMetadata.kt`
     * Add `SDR_SRGB_FULL` (`ColorSpace.BT709`, `ColorTransfer.SRGB`, `ColorRange.FULL`) and helper `applySdrFullRangeToSurfaceEntity(surfaceEntity)`.
  5. `player/xr/src/test/java/dev/jdtech/jellyfin/player/xr/PlayerGeometryTest.kt` & `CurvedSurfaceMeshBuilderTest.kt`
     * Add unit tests covering PAR + 3D `sbs`/`top_bottom` buffer sizing, `640×480 → 960×720`, `1920×1080 → 1920×1080`, `3840×2160 → 2560×1440` (with `storage = 3840×2160`), ultra-wide cap precedence, constant flat standoff across scales `0.325f..5.0f`, fallback depth clamps and `virtualPixelDensity <= 0` fallback, and concentric curved mesh vertex inset / half-angle parity / negative & `NaN` `safeInset`.
* **Checkpoint:**
  ```bash
  ./gradlew :player:xr:testDebugUnitTest
  ```

### Phase 2: Single-Writer `SubtitleSurfacePresenter`, `LibassRenderer` & `LibassRendererState`
* **Files Added / Modified:**
  1. `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/SubtitleSurfacePresenter.kt` *(new)*
     * Single-writer owner of `Surface` on `"libass-renderer"` `HandlerThread`: `attachSurface`, `detachSurface`, `presentBitmap` (explicit `Rect(0, 0, canvas.width, canvas.height)`, `PorterDuff.Mode.CLEAR`), `clear`, 3-consecutive-failure circuit breaker with main-thread `onSurfaceError` dispatch, and `surface.isValid` guard.
  2. `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/LibassRenderer.kt`
     * Wire `SubtitleSurfacePresenter` as the direct-surface sink; replace `handler.postAtFrontOfQueue` with FIFO `handler.post` (preserving `renderInFlight` dedup); re-blit/re-publish retained buffer (`nativeGetBuffer(nativeCtx)`) on surface attach/detach/resize when `hasContent == true` (never call `clearCache()`); replace single `cachedBitmap` with a 3-slot `Bitmap` ring for emergency fallback; expose `@Volatile val renderWidth: Int` / `val renderHeight: Int`; clear `outputSurface` and pool references in `destroy()` without calling `Bitmap.recycle()`.
  3. `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/LibassRendererState.kt`
     * Add `surfaceOutputActive: Boolean`, `reportToMcp: Boolean = true`, and `visualSubtitlesEnabled: Boolean` gating to `rememberLibassRenderer`; clear `bitmap = null` when `surfaceOutputActive` becomes `true`; increment `frameVersion++` in fallback mode only when `newBitmap !== bitmap`; add `surfaceOutputActive`, `renderWidth`, and `renderHeight` to `McpBridge.updateLibass(...)` effect keys.
  4. `player/xr/src/test/java/dev/jdtech/jellyfin/player/xr/LibassRendererStateTest.kt` *(new)* & `SubtitleSurfacePresenterTest.kt` *(new)*
     * Use `mockk<Bitmap>()` / `RobolectricTestRunner` to test direct-surface `hasContent` gating with `bitmap == null`, `surfaceOutputActive` `true ↔ false` toggling, unchanged-bitmap `frameVersion` stability, single-writer FIFO ordering, and 3-failure circuit-breaker escalation.
* **Checkpoint:**
  ```bash
  ./gradlew :player:xr:testDebugUnitTest
  ```

### Phase 3: `XrSubtitleSurfaceController`, `VideoStageRig` & `XrSurfaceCueRenderer`
* **Files Added / Modified:**
  1. `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/XrSubtitleSurfaceController.kt` *(new)*
     * `@Stable` controller with snapshot-state `activeSurface` and `fallbackActive`; creates transparent `SurfaceEntity` (no `MovableComponent`, `SDR_SRGB_FULL`, verified `SuperSampling`), applies `setSurfacePixelDimensions(IntSize2d)`, enforces shape parity via `ShapeApplyResult`, supports `FloatingHud` (`1.8 m × 1.0125 m @ 2.0 m`) alongside flat/curved placement, and detaches via `setEnabled(false); parent = null` in `release()` (never `SurfaceEntity.dispose()`).
  2. `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/PlayerGeometry.kt`
     * Add `VideoStageRig` facade coordinating `videoEntity` and `subtitleSurfaceController` for pose, scale, parent (`space: Int = Space.PARENT`, nullable `videoPose: Pose?`), and shape updates.
  3. `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/XrSurfaceCueRenderer.kt` *(new)*
     * Detached `SubtitleView` (`VIEW_TYPE_CANVAS`) using `setFractionalTextSize((xrSubtitleSize / 1080f).coerceIn(0.025f, 0.12f))`, `setStyle(captionStyle)`, and `setCues(cues)`, drawing onto a reusable software `Bitmap` on the main thread and posting `presenter.presentBitmap(bitmap)` / `presenter.clear()`.
  4. `player/xr/src/test/java/dev/jdtech/jellyfin/player/xr/XrSubtitleSurfaceControllerTest.kt` *(new)* & `XrSurfaceCueRendererTest.kt` *(new)*
     * Verify `ShapeApplyResult.DEGRADED_TO_FLAT` triggers fallback on curved playback, `release()` detaches via `parent = null` without calling `dispose()`, and `XrSurfaceCueRenderer` computes density-independent fractional text size across 720p, 1080p, and 1440p buffers.
* **Checkpoint:**
  ```bash
  ./gradlew :player:xr:compileDebugKotlin :player:xr:testDebugUnitTest
  ```

### Phase 4: `XrPlayerActivity` & `SpatialPlayerScreen` Wiring
* **Files Modified:**
  1. `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/XrPlayerActivity.kt`
     * Remove the competing `libassRenderer?.resize(...)` block in `onVideoSizeChanged` and update the stale comment above it (`XrPlayerActivity.kt:495–498`).
  2. `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/SpatialPlayerScreen.kt`
     * Route video aspect ratio/world size and single-owner buffer sizing (keyed on video size, PAR, and `currentStereoMode`) through `PlayerGeometry.kt`.
     * Lazily allocate `XrSubtitleSurfaceController` via `DisposableEffect(session, shouldAllocateSubtitleSurface)` with strict teardown order (`detachSurface → release()`) and coordinate `libass` vs. `XrSurfaceCueRenderer` handoff inside one `LaunchedEffect`.
     * Route **all** `videoEntity` pose/scale/parent/shape mutations (including `onAdjustScale`, `MovableComponent` suspension rollback, standalone wall-anchor suppression, LCR Frame-0 gravity spawn, LCR exit detach, and dark-room `"Lock Here"`) through `VideoStageRig` with explicit `Space.ACTIVITY` for anchored spaces.
     * Gate the entire `SceneCoreEntity(subtitleRoot) { SpatialPanel { ... } }` subtree and `subtitleRoot` pose/cue updates on `if (!useSurfaceBackend)`; fix fallback `SpatialPanel` (`requiredWidth`/`requiredHeight`, `SpatialRoundedCornerShape(CornerSize(0.dp))`, `Canvas` `drawImage` with `dstSize` + `FilterQuality.High`, remove `key(overlayAttachmentVersion, frameVersion)`); preserve `scaledVideoWidthDp`/`scaledVideoHeightDp` for sibling HUD overlays; fix `recenterImmersiveSurface` to `setScale(1.0f)`; verify `VoiceControlOverlay` Z-clearance.
* **Checkpoint:**
  ```bash
  ./gradlew :player:xr:compileDebugKotlin :app:unified:assembleLibreDebug
  ```

### Phase 5: `XrFCastInboundPlayer*` Unification & Documentation
* **Files Modified:**
  1. `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/XrFCastInboundPlayerActivity.kt`
     * Remove `subtitleTicker`, `cuesState`, `libassBitmapState`, `libassFrameVersionState`, and `onSubtitleResize`; pass `libassRenderer: LibassRenderer?` directly into `XrFCastInboundPlayerScreen`.
  2. `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/XrFCastInboundPlayerScreen.kt`
     * Reuse `rememberLibassRenderer(..., reportToMcp = false)` with `LibassSubtitleHelper.shouldUseLibass` keyed on `tracksRevision` + `libassUsagePref`, share `VideoStageRig` (adding the `if (moveInProgress)` guard in the mirror loop), wire `XrSubtitleSurfaceController` + `XrSurfaceCueRenderer` (with `appPreferences` styling), and gate emergency `SpatialPanel` on `if (!useSurfaceBackend)`.
  3. `GEMINI.md`
     * Document `SubtitleSurfacePresenter`, `XrSubtitleSurfaceController`, `VideoStageRig`, `XrSurfaceCueRenderer`, the `MediaBlendingMode.TRANSPARENT` sibling `SurfaceEntity` architecture, the `Subspace` `recommendedSizeIfUnbounded()` (`1.73 m × 1.61 m`) / `virtualPixelDensity` pitfalls on `SpatialPanel`, and the `SurfaceEntity.dispose()` SIGABRT guard.
* **Checkpoint:** Full verification suite below.

### Verification Plan

* **Compilation / Build (`Libre` open-source flavor):**
  ```bash
  ./gradlew :player:xr:compileDebugKotlin :app:unified:assembleLibreDebug
  ```
* **Unit Tests:**
  ```bash
  ./gradlew :player:xr:testDebugUnitTest
  ```
  Must pass all new and existing XR unit tests (`PlayerGeometryTest`, `CurvedSurfaceMeshBuilderTest`, `LibassRendererStateTest`, `SubtitleSurfacePresenterTest`, `XrSubtitleSurfaceControllerTest`, `XrSurfaceCueRendererTest`, `LibassTextRendererTest`, `XrSurfaceColorMetadataTest`).
* **Static Analysis & Linting:**
  ```bash
  ./gradlew :player:xr:lintDebug
  ```
* **On-Device Galaxy XR Verification:**
  1. **Anime ASS typesetting (Flat + Curved):** Play 16:9 and 4:3 anime with styled `\pos` signs, top-corner graphics, and karaoke across `Flat`, `Subtle`, `Cinema`, and `Deep` presets; confirm subtitle bounds match video edges 1:1 with zero rounded-corner clipping, no dark alpha halos around anti-aliased outlines, no z-fighting, and no blank frames when pausing or toggling curvature.
  2. **PGS / VobSub / 3D Stereo / SRT (`libassSubtitleUsage = "never"`):** Play a Blu-ray anime with PGS and VobSub bitmap tracks, a 3D Full-SBS clip, and an SRT track with `libassSubtitleUsage = "never"`; confirm detached `SubtitleView` renders at proportional text size and undistorted aspect ratio onto the co-located `SurfaceEntity` in both flat and curved modes.
  3. **Interaction & anchoring during active dialogue:** Grab and drag the video screen while dialogue is displayed, resize scale (`54%–180%` displayed / `0.75f–2.5f` raw) and depth (`2 m–15 m`), pin to a wall (`WallAnchor`), and enable Theater Audio LCR Screen Lock; confirm zero blocked grabs, synchronized pose/scale tracking without visible drift, unobstructed `VoiceControlOverlay`, and zero `libass` resize reallocations during scale/depth changes (verified via `Timber` logs).
  4. **180°/360° & mid-session projection switch:** Play a 180°/360° video and switch mid-session between `180°/360°` and `Flat`; confirm `1.8 m × 1.0125 m` HUD placement at `2.0 m`, automatic surface allocation/repositioning with no blank subtitle gap, and no scale inflation after recentering.
  5. **Emergency `SpatialPanel` fallback:** Force fallback via debug/`McpBridge` override in flat mode; confirm `SpatialPanel` renders at full unclamped projected video width matching the video's display aspect ratio with `0.dp` corners and `FilterQuality.High` scaling.
  6. **XR FCast inbound theater:** Cast a subtitled anime stream via FCast to Galaxy XR and confirm `XrFCastInboundPlayerScreen` matches the frame alignment, PGS/ASS switching, and grab/drag behavior verified in Steps 1–3.

---

<!-- Provenance: Initial draft via EGM; revised to resolve consolidated Stages 5-9 review findings. -->

*Drafted and revised with EGM*
