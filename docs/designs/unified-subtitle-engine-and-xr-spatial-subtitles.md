# SpatialFin Unified Subtitle Engine, Font Pipeline, Native Rendering & XR Spatial Subtitles

- **Author:** ignacio
- **Status:** Implemented
- **Date:** 2026-12-15

---

## Overview

SpatialFin renders ASS/SSA, SRT, VTT, and bitmap (PGS/VobSub) subtitles across five player activities: Android XR Full Space (`XrPlayerActivity`), XR FCast (`XrFCastInboundPlayerActivity`), Phone/Beam (`BeamPlayerActivity`), flat FCast (`FCastInboundPlayerActivity`), and Android TV (`TvPlayerActivity`). FCast is SpatialFin's external stream receiver (`XrFCastInboundPlayerActivity` for Full Space XR, and `FCastInboundPlayerActivity` in `:app:unified` for Phone and Android TV).

This design relocates the shared `libass` subtitle engine and native library into `:player:core` (`dev.jdtech.jellyfin.player.core.subtitles`). In one 16 KB-aligned NDK rebuild (`arm64-v8a` and `armeabi-v7a`), it fixes a red/blue color-channel swap, removes an intermediate native pixel buffer via `AndroidBitmap_lockPixels`, and replaces a full `/system/fonts/*` scan with dynamic Android NDK `AFontMatcher` resolution. It fixes broken Android TV ASS playback and duplicated `:player:beam` subtitle classes, replaces four duplicated blocking font loaders with a zero-blocking per-episode Jellyfin font pipeline and flat atomic disk cache, and keeps `libass` enabled across XR 2D, 3D stereo, and 180°/360° VR modes. Following Gate 0 Galaxy XR hardware verification, it adds session-ephemeral Stereo 3D subtitle depth control, imperative 180°/360° VR lazy-follow placement, and Media3 `DefaultEbmlReader`-backed local/offline/USB/SMB MKV font extraction. It also forwards allowlisted `:xrplayer` diagnostics over existing IPC and enforces lint, JNI symbol parity, and 16 KB ELF alignment in CI.

## The Problem

Code inspection and prior device testing exposed four linked user-visible and operational failures (items requiring Galaxy XR confirmation are tracked in Gate 0):

1. **Inverted ASS subtitle colors and double pixel-buffer copies:** `player/xr/src/main/cpp/libass_jni.c` unpacks and packs pixels in little-endian `[B, G, R, A]` order while Android `Bitmap.copyPixelsFromBuffer` (`ARGB_8888`) reads `[R, G, B, A]`. White and gray dialogue hides this defect, but colored anime signs and styled dialogue swap red and blue across XR, Beam, TV, and FCast. Native `ctx->pixel_buffer` also holds an extra 8.3–14.7 MB buffer (`1080p`–`1440p`) and forces an extra full-frame copy on every changed frame.
2. **Broken Android TV ASS playback, duplicated subtitle classes, and blocking one-shot font pipelines:**
   - Android TV (`TvPlayerActivity`) constructs `SideloadedSubtitleMediaSourceFactory` with `parseSubtitlesDuringExtraction = true` (forcing Media3 to transcode embedded ASS into plain `application/x-media3-cues` before `libass` sees them), imports a legacy forked `player/beam/LibassTextRenderer.kt` with no embedded font loading and un-inverted ASS alpha in `toAssColor`, and fails to update `useLibass` in `onTracksChanged` across both normal and Split-A/V listener branches.
   - `:player:beam` also carries forked `LibassRenderer.kt` and `LibassSubtitleHelper.kt` wrappers whose track-selection logic ignores `isTrackSelected` (keeping `useLibass = true` when the user switches to a PGS track alongside an unselected ASS track), and `BeamPlayerActivity.applyIntent` overwrites `libassRenderer` on `onNewIntent` without calling `destroy()`.
   - Across XR, Beam, and both FCast hosts, font loading is duplicated four times, downloads every media version sequentially, repeats Jellyfin `PlaybackInfo` RPCs, fails on Series/Season launches, blocks `ExoPlayer:Playback` with `runBlocking` (unbounded on Beam and FCast), latches `fontsLoaded = true` permanently (dropping Episode 2+ and second-cast fonts), and skips local/offline/USB/SMB MKV font attachments.
   - Loading all `/system/fonts/*` files into `ASS_Library` consumes 150–300 MB of native memory, and there is no way to clear episode fonts without wiping system fallbacks.
3. **Broken 2D-to-3D transitions and static XR 3D / VR subtitle placement:**
   - Launching XR directly into 3D stereo or 180°/360° disables `libass` and enables Media3 subtitle transcoding, whereas toggling 2D to 3D mid-session disables `libass` while transcoding stays off (`FallbackTextRenderer` rejects raw ASS/SRT/VTT), leaving no subtitles on screen.
   - Stereo 3D subtitles remain fixed at `+2 cm` on the screen plane, conflicting with 3D foreground pop-out effects.
   - 180°/360° VR subtitles sit on a fixed-forward flat quad at `2.0 m` (the same depth as the control panel `uiRoot`) and disappear behind the viewer when looking around; passing `2:1` equirectangular VR video sizes through `resolveSubtitleBufferSize()` stretches `libass` text on the `16:9` VR HUD.
4. **Unverified Galaxy XR hardware assumptions, `:xrplayer` release logging gap, and unenforced CI gates:**
   - Open hardware checks in [xr-subtitle-surface-colocation.md](./xr-subtitle-surface-colocation.md) remain unverified on Galaxy XR.
   - `:xrplayer` exits early in `UnifiedApplication.onCreate()`, so release/staging builds export no `:xrplayer` subtitle or JNI diagnostics, while `PlaybackStatsCollector` infers `"libass JNI"` from MIME type instead of reading runtime renderer state.
   - `:player:xr:lintDebug` and `:player:core:lintDebug` do not run in `.github/workflows/ci.yml`, and checked-in `libass_jni.so` binaries have no SHA-256-pinned build script or CI checks for JNI symbol parity and Play Store 16 KB ELF page alignment.

## Goals

- **Gate 0 Hardware Verification:** Close all Galaxy XR hardware checks (pre-fix R/B reproduction, `SuperSampling.PENTAGON` vs. `NONE`, `setEnabled(false)` `BufferQueue` drain, `lockCanvas` `p50`/`p95` blit timing, curved origin sort, transparent `SurfaceEntity` inside `Sphere`/`Hemisphere`, and `ass_set_fonts_dir` vs. `AFontMatcher`) before locking Phase 5 XR geometry or revisiting `ANativeWindow_lock`.
- **Accurate ASS Colors & Lower Native Heap:** Fix `[B, G, R, A]` to premultiplied `[R, G, B, A]` unpack and pack (verified by a host-compiled C test executing the real C blender), remove `ctx->pixel_buffer` via `AndroidBitmap_lockPixels` (saving 8.3–14.7 MB native RAM per player at `1080p`–`1440p`), and replace full `/system/fonts/*` loading with NDK `AFontMatcher` (`default_font` path + lightweight `< 3 MB` Latin variants).
- **Single `:player:core` Subtitle Stack & Cross-Platform Parity:** Relocate the subtitle engine into `:player:core` (`dev.jdtech.jellyfin.player.core.subtitles`), delete all three `player/beam/Libass*.kt` duplicates and old `player/xr/Libass*` + `jniLibs`, restore TV ASS/SRT rendering with inverted-alpha colors and embedded fonts, fix `BeamPlayerActivity.onNewIntent` leaks, unify both FCast hosts (with case-insensitive Jellyfin URL matching), and enforce a synchronous `libassEnabled` gate governing extraction transcoding, `LibassTextRenderer`, and `FallbackTextRenderer`.
- **Zero-Blocking Per-Episode Font Pipeline & Local MKV Extraction:**
  - Reuse `@Parcelize` `SpatialFinMediaAttachment` on `PlayerItem` from `PlaylistManager` (eliminating duplicate `PlaybackInfo` RPCs and fixing Series/Season launches).
  - Reload episode fonts on active item transitions (`onMediaItemTransition`) with `0 ms` blocking on both `ExoPlayer:Playback` and `"libass-renderer"`, prefetch `nextEpisode`, cache unencrypted remote Jellyfin HTTP fonts in a flat, journal-free atomic disk cache (`32 MB` Android TV / `128 MB` XR & Phone), and keep encrypted/local/USB/SMB MKV fonts strictly in memory.
  - Extract embedded `.ttf`/`.otf`/`.ttc`/`.otc` attachments from local, AES-CTR encrypted offline, post-quantum (PQ) encrypted USB vault (`usbvault://`), SMB/NFS proxy, and seekable `content://` MKVs using Media3 `DefaultEbmlReader` / `EbmlProcessor` over `EncryptedLocalDataSourceFactory` (Phase 5C).
- **Consistent XR 3D & 180°/360° VR Subtitles:**
  - Keep `libass` active across XR 2D, 3D stereo, and 180°/360° modes (with `1920×1080` `16:9` equirectangular buffer sizing), eliminating mid-session 2D → 3D subtitle loss.
  - Provide session-ephemeral, sagitta-aware, perspective-compensated Stereo 3D subtitle depth (`0.0°`–`1.0°` crossed disparity, default screen plane) when `currentStereoMode != "mono" && !immersiveProjection` with a 3 s sample preview cue rendered through `XrSurfaceCueRenderer` when no subtitle cue is active (Phase 5A).
  - Provide horizon-locked, dead-zone lazy-follow 180°/360° VR subtitles (`±24°` dead zone, `< 4°` settle, `-11°` pitch, `2.5 m` depth behind `uiRoot`, `±55°` VR180 clamp, `>= 300 ms` silence debounce for cue-gap snap, `Follow View / Fixed Forward` toggle, separate `Recenter Subtitles`) without per-frame Compose recompositions (Phase 5B).
- **Runtime Telemetry, `:xrplayer` IPC Diagnostics, & Enforced CI:** Pass runtime-reported subtitle summaries into `PlaybackStatsCollector.buildSnapshot(..., subtitleEngineSummaryOverride = ...)`, forward allowlisted `:xrplayer` `WARN`/`ERROR` and font-summary lines over `XrPlayerSessionClient` IPC into `:main`'s single `Timber` pipeline (feeding both `LogFileTree` and `CompanionLogUploader`), and enforce `:player:core:lintDebug`, `:player:xr:lintDebug`, flavored stability checks, and `.github/scripts/verify-libass-jni.sh` in CI.

## Non-Goals

- **Removing `projects.player.xr` from `:player:beam` and `:player:tv` in v1:** `:player:beam` and `:player:tv` still import shared voice, stats, and progress UI (`ProgressSection`, `PlaybackStatsOverlay`, `SyncOffsetDialogContent`, `TvPlayerVoice`) from `:player:xr`; decoupling those widgets is tracked separately under Future Improvements.
- **Creating a new `:player:subtitles` Gradle module:** `:player:core` already provides the zero-XR, zero-LLM, non-Wear boundary and is already depended on by every consumer (`:core`, `:player:local`, `:player:xr`, `:player:beam`, `:player:tv`, `:app:unified`).
- **Direct `ANativeWindow_lock` (`nativeRenderToSurface`) in v1:** Deferred unless Gate 0 Galaxy XR profiling shows `Surface.lockCanvas(null)` exceeds the `p95 <= 8 ms` target (`nativeRenderToBitmap` already removes `ctx->pixel_buffer` without triple-buffer, GPU stride, or `dequeueBuffer` deadlock risks).
- **XR Home Space 2D (`MultitaskPlayerActivity`) `libass` support:** `MultitaskPlayerActivity` remains Media3-only in v1 to avoid loading native `libass` in Home Space windows.
- **Remote FCast HTTP Range MKV scraping or transcoded MP4 font sidecars:** FCast Jellyfin URLs use Jellyfin attachment APIs; arbitrary remote HTTP MKVs are not range-scraped, and transcoded `_transcoded.mp4` downloads carry no MKV font attachments.
- **Hardware EGL subtitle compositing, `StereoMode.SIDE_BY_SIDE` dual-eye subtitle buffers, `McpBridgeCompat` stub expansion, `CrashContextSnapshot` subtitle fields, or 3D/VR voice intents in v1.**
- **Plaintext disk caching of fonts from local, encrypted download, or encrypted USB MKVs:** Only unencrypted remote Jellyfin HTTP attachments are written to `cacheDir/ass_fonts`.

## Open Questions

- **Gate 0.1 — Impress `TRANSPARENT` Blending & `SuperSampling`:** Does AndroidX XR's Impress compositor render premultiplied `[R, G, B, A]` subtitles without alpha-edge fringing under `SuperSampling.PENTAGON`, or must subtitles use `SuperSampling.NONE`?
- **Gate 0.2 — `SurfaceEntity.setEnabled(false)` Drain & Blit Timing:** When hidden via `setEnabled(false)`, does Impress drain submitted frames without stalling `BufferQueue`, and does `nativeRenderToBitmap` + `Surface.lockCanvas(null)` stay within `p95 <= 8 ms` on 60 fps anime typesetting?
- **Gate 0.3 — Curved Origin Sort & Transparent Surface Inside `Sphere`/`Hemisphere`:** Do identical-origin curved video and subtitle `SurfaceEntity` objects sort in front on all curve presets, and does a transparent curved `CustomMesh` arc (entity origin at arc midpoint) sort in front of the `50 m` inward-facing VR sphere without depth inversion (vs. flat `Quad` or `SpatialPanel` fallback)?
- **Gate 0.4 — `ass_set_fonts_dir` Under `ASS_FONTPROVIDER_NONE`:** Does libass 0.17.4 resolve `/system/fonts` via `ass_set_fonts_dir` under `ASS_FONTPROVIDER_NONE` without heap duplication, or should Phase 1 use NDK `AFontMatcher` (`default_font` path + lightweight Latin `ass_add_font`)?

## Critical User Journeys (CUJs)

### CUJ 1: Colored Anime ASS Playback Across XR, Phone, and Android TV

- **Given:** A Jellyfin anime episode with styled ASS subtitles containing pure red signs (`&H0000FF&`), pure blue signs (`&HFF0000&`), yellow dialogue, and 15 embedded `.ttf`/`.otf` fonts, played on Galaxy XR, Beam (Phone), or Android TV.
- **When:** The user starts playback from an episode, Series, or Season detail screen.
- **Then:** `libass` claims the raw ASS track (including on Android TV), downloads only the active `mediaSourceId`'s fonts in parallel (up to 4 concurrent) with `0 ms` playback-thread stall, renders red signs red and blue signs blue in the embedded fonts, and `PlaybackStatsOverlay` reports `libass` with the runtime loaded font count.

### CUJ 2: Auto-Play Episode 1 → Episode 2 With Different Subsetted Fonts

- **Given:** Episode 1 is playing with its own subsetted embedded fonts, and Episode 2 is queued for auto-play with a different embedded font set (including subsetted fonts sharing filenames with Episode 1).
- **When:** Episode 1 reaches its ending credits while ExoPlayer pre-buffers Episode 2, and playback transitions to Episode 2.
- **Then:** Episode 1's ending retains Episode 1's fonts and active `ASS_Track` (no premature overwrite during pre-buffering); Episode 2's fonts are prefetched into the flat disk cache before transition; on `onMediaItemTransition`, Episode 1's embedded fonts are cleared while system fallbacks remain active, and Episode 2 renders in Episode 2's fonts on the next rendered subtitle frame (target `< 15 ms` on cache hit) without stalling playback.

### CUJ 3: Offline Encrypted Download, Encrypted USB Vault, SMB, or "Open With" MKV Playback (Phase 5C)

- **Given:** An anime MKV with embedded fonts stored as an AES-CTR encrypted offline download, on a post-quantum (PQ) encrypted USB-C vault (`usbvault://`), on an SMB share (`NetworkStreamProxy`), or opened from another app via a seekable `content://` URI.
- **When:** The user plays the MKV with an ASS track selected.
- **Then:** The Media3 `DefaultEbmlReader`-backed extractor reads via `EncryptedLocalDataSourceFactory`, locates `Attachments` (pre-Cluster or via up to 2 `SeekHead` hops), skips cover art without reading `FileData` payloads, loads fonts within the `2.5 s` / `64 MB` budget strictly in memory (never written to `cacheDir/ass_fonts`), and starts playback without blocking if a non-seekable `content://` stream cannot be extracted.

### CUJ 4: Stereo 3D Movie Playback & Mid-Session 2D → 3D Toggle on Galaxy XR (Phase 5A)

- **Given:** A user plays a half side-by-side / half top-and-bottom (HSBS/HTAB) 3D cinema movie (`!immersiveProjection`) with ASS or PGS subtitles on Galaxy XR, either launched in 3D or toggled from 2D to 3D mid-session.
- **When:** Subtitles are active and the user opens the Subtitle track dialog to adjust Stereo 3D Subtitle Depth.
- **Then:** Subtitles remain active across the 2D → 3D toggle (no blank-subtitle dropout); dragging the stepped depth slider (`0..5`, `0.0°–1.0°` crossed disparity) renders a transient 3 s sample cue via `XrSurfaceCueRenderer` when no subtitle cue is active, pulls the `StereoMode.MONO` subtitle surface forward with perspective scale compensation and sagitta-aware clamping (staying `>= 1.5 m` from the viewer, `>= 0.15 m` behind `effectiveUiDepth`, and never behind the video plane), persists across the 100 ms `VideoStageRig` mirror loop, and resets to Screen Plane (`0.0°`) on the next movie.

### CUJ 5: 180° / 360° VR Video Viewing With Lazy-Follow Subtitles (Phase 5B)

- **Given:** A user watches a 180° or 360° VR video with subtitles on Galaxy XR.
- **When:** The user turns their head within the `±24°` dead zone while reading, turns `60°` to follow action, or pauses between lines (`>= 300 ms` with no active subtitle cue) and looks elsewhere.
- **Then:** `libass` renders at `1920×1080` (`16:9`, zero `2:1` equirectangular stretch); head motion inside `±24°` keeps subtitles world-locked with zero SceneCore pose writes; turns past `±24°` apply exponential yaw interpolation (`-11°` below horizon, `2.5 m` depth behind `uiRoot` at `2.0 m`, clamped to `±55°` in VR180) without Compose recomposition; continuous silence `>= 300 ms` snaps target yaw to gaze (suppressed in `Fixed Forward`); and `Recenter Subtitles` aligns captions without rotating the VR sphere.

### CUJ 6: Release Diagnostics & CI Regression Catch (Phase 4)

- **Given:** A developer edits `:player:core`, `:player:xr`, or `libass_jni.c`, or a user enables logging on a release Galaxy XR build.
- **When:** CI runs on the pull request, or the user exports logs / views Companion logs.
- **Then:** CI runs `:player:core:testDebugUnitTest`, `:player:core:lintDebug`, `:player:xr:lintDebug`, flavored Compose stability checks, and `.github/scripts/verify-libass-jni.sh` (JNI symbol parity, 16 KB ELF alignment, old `.so` deletion check, and host-C RGBA blend test); `:xrplayer` forwards allowlisted `WARN`/`ERROR` and per-item font-summary events over `XrPlayerSessionClient` IPC into `:main`'s `Timber` pipeline (feeding both `LogFileTree` and `CompanionLogUploader`).

---

## Technical Plan (Architecture)

The architecture executes in **six incremental, independently buildable phases**: **Phase 0** (Galaxy XR hardware probe), **Phase 1** (native C rebuild in `:player:core`), **Phase 2** (unified `:player:core` subtitle stack & 5-host migration), **Phase 3** (zero-blocking per-episode Jellyfin font pipeline & flat atomic cache), **Phase 4** (runtime stats, `:xrplayer` IPC log forwarding, & CI gates), and **Phase 5** (post-Gate-0 XR Stereo 3D depth, 180°/360° VR lazy-follow, & Media3 EBML local MKV extraction).

```text
                       +-------------------------------------------+
                       |              :player:core                 |
                       |   (Zero XR / Zero LLM / Non-Wear / Media3)|
                       |                                           |
                       |  dev.jdtech.jellyfin.player.core.subtitles|
                       |  - LibassRenderer <-> libass_jni.c (.so)  |
                       |  - LibassTextRenderer  SubtitleStyleConfig|
                       |  - LibassSubtitleHelper  AssFontFilter    |
                       |  - AssFontCoordinator   AssFontDiskCache  |
                       |  - SubtitleRendererFactory                |
                       |  - MatroskaAttachmentExtractor (Phase 5C) |
                       |  Existing: FallbackTextRenderer,          |
                       |  SideloadedSubtitleMediaSourceFactory,    |
                       |  ExternalStreamMediaPreparer,             |
                       |  EncryptedLocalDataSourceFactory          |
                       +--+----------+----------+----------+-------+
                          |          |          |          |
           +--------------+          |          |          +---------------+
           v                         v          v                          v
  +-----------------+     +---------------+   +------------------+   +------------+
  |     :core       |     | :player:local |   |    :player:xr    |   | :app:unified
  | SessionActCoord |     | PlayerViewMod |   | XrPlayerActivity |   | FCastInbnd |
  | SessionModule   |     | PlaybackStats |   | XrFCastInbound   |   | SubPreview |
  | (cache wipe)    |     +---------------+   | SubtitlePresenter|   +------------+
  +-----------------+                         | StereoDepthPolicy|         ^
                                              | VrLazyFollowCtrl |         |
                                              +--------+---------+         |
                                                       | (voice/stats UI)  |
                                                       v                   |
                                              +------------------+         |
                                              |   :player:beam   +---------+
                                              | (deletes 3 Libass|         |
                                              |  duplicates)     |         |
                                              +--------+---------+         |
                                                       v                   |
                                              +------------------+         |
                                              |    :player:tv    +---------+
                                              | (fixes extraction|
                                              |  & track sync)   |
                                              +------------------+
```

### Glossary of SpatialFin Components Referenced Below

- **Impress:** The underlying 3D rendering engine inside AndroidX XR / SceneCore that composites `SurfaceEntity` quads, `CustomMesh` surfaces, and `Sphere`/`Hemisphere` video.
- **`SubtitleSurfacePresenter` / `XrSurfaceCueRenderer` / `SpatialPanel` fallback / `VideoStageRig`:** Existing XR subtitle presentation stack documented in [xr-subtitle-surface-colocation.md](./xr-subtitle-surface-colocation.md). `SubtitleSurfacePresenter` is a single-writer bitmap-to-`Surface` blitter (`CpuSubtitleSurfaceCanvasWriter` via `Surface.lockCanvas(null)`) with a 3-failure circuit breaker to a 2D Compose `SpatialPanel` (`XrSubtitleDebugOverrides.forceSpatialPanelFallback`); `XrSurfaceCueRenderer` rasterizes Media3 PGS/VobSub/text cues into bitmaps for `SubtitleSurfacePresenter`; `VideoStageRig` synchronizes video and subtitle entity poses/scales.
- **`libassSubtitleUsage` (`usagePref`):** User preference with three values: `"auto"` (use `libass` for ASS/SSA/SRT/VTT/TX3G/TTML when available), `"always"` (same renderer registration, preferring `libass`), and `"never"` (disable `libass` and force Media3 extraction transcoding).
- **`SideloadedSubtitleMediaSourceFactory` & `FallbackTextRenderer`:** `:player:core` helpers that configure Media3 extraction transcoding (`parseSubtitlesDuringExtraction`), optionally strip embedded subtitles when external sidecars are selected (`stripEmbeddedSubtitlesWhenSideloaded`), and delegate non-`libass` formats (PGS/VobSub) to Media3's `TextRenderer`.
- **`EncryptedLocalDataSourceFactory` / `ephemeralDekReady` / `PreWipeHook`:** `:player:core` Media3 `DataSource.Factory` supporting plain files, AES-256-CTR encrypted offline downloads, and PQ-encrypted USB vaults (`usbvault://` via `IpcUsbObjectReader`). In `:xrplayer`, encrypted reads wait until `ephemeralDekReady` is signaled after `XrPlayerSessionClient` receives the data encryption key (DEK) from `:main`. `PreWipeHook` runs during App Lock emergency wipe and sign-out to clear cached artifacts (such as `subtitle_ai` and `ass_fonts`).
- **`Companion` / `CompanionLogUploader` / `XrPlayerSessionClient`:** SpatialFin's companion web dashboard log receiver and the `:xrplayer` ↔ `:main` Binder IPC channel.
- **`AppPreferences.XR_PLAYER_PREF_KEYS` & `ArchitectureGuardsTest`:** Multi-process preference allowlist (`spatialfin_xr_player_prefs`) enforced by CI so `:xrplayer` cannot corrupt `:main` default `SharedPreferences`.

---

### 1. Phase 0 — Galaxy XR Hardware Probe (Gate 0)

Execute six targeted on-device checks on Galaxy XR (`SM_I610`) and record results into [xr-subtitle-surface-colocation.md](./xr-subtitle-surface-colocation.md):

1. **Pre-fix R/B channel reproduction:** Play a pure-red (`&H0000FF&`) and pure-blue (`&HFF0000&`) ASS test track to record the baseline swap (post-fix verification runs in Phase 1/2).
2. **`SuperSampling` alpha blending:** Compare `SuperSampling.PENTAGON` vs. `SuperSampling.NONE` on thin bright strokes over dark frames; keep `PENTAGON` only if zero alpha-edge fringing appears.
3. **`setEnabled(false)` drain & blit timing:** Toggle subtitle visibility during active dialogue to verify `BufferQueue` does not stall, and measure `p50`/`p95` `Surface.lockCanvas(null)` blit durations on 60 fps anime typesetting (target `p95 <= 8 ms`; reopen `ANativeWindow_lock` only if `p95 > 16.6 ms`).
4. **Curved identical-origin sorting:** Confirm co-located curved video and subtitle entities sort in front across `SUBTLE`, `CINEMA`, and `DEEP` presets.
5. **Transparent surface inside `Sphere`/`Hemisphere`:** Test a transparent curved `CustomMesh` arc (entity origin at arc midpoint) vs. flat `Quad` inside a `50 m` VR sphere; select `CustomMesh` arc only if it sorts in front without depth inversion, otherwise cascade to flat `Quad` or `SpatialPanel`.
6. **`ass_set_fonts_dir` check (prerequisite for Phase 1):** Verify whether libass 0.17.4 resolves `/system/fonts` via `ass_set_fonts_dir` under `ASS_FONTPROVIDER_NONE` without heap duplication; if not (expected when fontconfig is disabled), Phase 1 uses Android NDK `AFontMatcher`.

---

### 2. Phase 1 — Native C Engine & Single 16 KB-Aligned NDK Rebuild (`:player:core`)

All native work lands in `:player:core` (`player/core/src/main/cpp/`) in **one** coordinated NDK rebuild for `arm64-v8a` and `armeabi-v7a`:

- **Unified premultiplied RGBA blender (`ass_rgba_blend.h`):** Extract a JNI-free C header implementing premultiplied Src-Over compositing in little-endian `[R, G, B, A]` byte order for **both** destination pixel unpack and pack, clamping `out_r, out_g, out_b <= out_a` to preserve Skia/Impress premultiplied invariants. Include it from `libass_jni.c` and from a host-compiled C unit test (`ass_rgba_blend_test.c`) executed in CI by `.github/scripts/verify-libass-jni.sh`. (Note: libass's `ASS_Image.color` uses `0xRRGGBBAA` with inverted alpha where `0x00` is opaque and `0xFF` is transparent.)
- **Direct `AndroidBitmap_lockPixels` rendering (`nativeRenderToBitmap`):** Replace `nativeRenderFrame`, `nativeGetBuffer`, and `ctx->pixel_buffer` with `nativeRenderToBitmap(ctx, timeMs, bitmap, forceRedraw)`. Call `ass_render_frame()` and return `NULL` on unchanged frames (`changed == 0 && ctx->has_cached_frame && !forceRedraw`) **before** calling `AndroidBitmap_lockPixels` so Kotlin does not advance its 3-slot `fallbackBitmapPool` during idle frames. Validate `ANDROID_BITMAP_FORMAT_RGBA_8888`, `info.width`/`info.height` bounds, and byte-addressed `info.stride`, zero-clear `info.height * info.stride`, composite via `ass_rgba_blend.h`, and unlock. Track `lastRenderedTimeMs` and `hasRenderedOnce` on the `"libass-renderer"` thread so surface attach, resize, and font reloads trigger `forceRedraw = true` without calling `ass_flush_events()`.
- **System-font fallback via NDK `AFontMatcher` (`<android/font_matcher.h>`):** Replace Kotlin's full `/system/fonts/*` loop (which copied 150–300 MB into `ASS_Library->fontdata`) with Android NDK `AFontMatcher` (API 29+, already linked via `-landroid`, `minSdk 31`). Pass the `AFontMatcher`-resolved primary script font path for the active track's BCP-47 language tag directly as `default_font` to `ass_set_fonts()` so FreeType opens heavy ~20–25 MB CJK/script `.ttc` collections directly from disk without `ass_add_font()` heap duplication. Register only lightweight Latin `Roboto` variants (`< 3 MB`) via `ass_add_font()`, so `nativeClearEpisodeFonts()` clears episode fonts and re-registers Latin weights in `< 2 ms` while preserving full Android multi-script support across OEMs.
- **Native hygiene, ABI versioning, & build verification:** Add `nativeGetAbiVersion()` (checked synchronously before ExoPlayer construction), `nativeConsumeErrorCount()` (`libass_msg_cb` `level <= 2`), `nativeClearEpisodeFonts()`, `nativeReloadFonts(family, languageTag)`, overflow-safe `nativeResize()`, and remove raw `file_path`/`text=%.120s` PII logs from `libass_jni.c`. Relocate `build_native.sh` to `player/core/build_native.sh` with `BASH_SOURCE[0]` `REPO_ROOT`, `MIN_SDK=31`, `-ljnigraphics`, 16 KB page-size linker flags, SHA-256 verification for all four upstream tarballs, and `--jni-only`. Add `player/core/consumer-rules.pro` and `.github/scripts/verify-libass-jni.sh` (checking `nm -D` camelCase JNI symbol parity, `readelf -l` `0x4000` 16 KB alignment on both ABIs, deletion of old `player/xr/src/main/jniLibs/**/libass_jni.so`, and running `ass_rgba_blend_test.c`).

---

### 3. Phase 2 — Unified `:player:core` Subtitle Stack & 5-Host Migration

- **Relocated engine (`dev.jdtech.jellyfin.player.core.subtitles`):**
  - `LibassRenderer` (making `workerHandler` and `setSurfaceSink(sink: SubtitleSurfaceSink?)` `public`, checking `nativeGetAbiVersion()` synchronously inside `isAvailable()`, peeking `fallbackBitmapPool` and advancing the ring index only on non-null `hasContent == true`).
  - `LibassTextRenderer` (adding `SubtitleStyleConfig(srtFontSize, textColor, backgroundColor)` with inverted-alpha `toAssColor`, `sawMedia3Cues`, and `setActiveDefaultFamily`; zero blocking in `onStreamChanged`).
  - `LibassSubtitleHelper` (`shouldUseLibass(player, genres: List<String> = emptyList(), preference: String)` inspecting `selectedTextGroups.any`).
  - `FallbackTextRenderer(delegate, subtitleOffsetMsProvider, excludeLibassFormats: Boolean)` gating raw `TEXT_SSA`/`SUBRIP`/`VTT` rejection on `excludeLibassFormats` so `usagePref == "never"` or ABI failure unconditionally falls back to Media3 decoding.
  - `SubtitleRendererFactory`: composable helper deriving one synchronous `libassEnabled = (usagePref != "never") && LibassRenderer.isAvailable()` boolean that aligns `parseSubtitlesDuringExtraction = !libassEnabled`, `LibassTextRenderer`, and `FallbackTextRenderer(excludeLibassFormats = libassEnabled)` across both Jellyfin (`SideloadedSubtitleMediaSourceFactory`) and FCast (`ExternalStreamMediaPreparer`).
- **Host migrations & bugfixes:**
  - Delete `player/beam/LibassTextRenderer.kt`, `player/beam/LibassRenderer.kt`, `player/beam/LibassSubtitleHelper.kt`, and the relocated `player/xr/Libass*` + `player/xr/src/main/jniLibs/**` files.
  - Fix `TvPlayerActivity`: wire `SubtitleRendererFactory` + `AssFontCoordinator` (using `viewModel.repository` and `32 MB` TV cache cap), set `parseSubtitlesDuringExtraction = !libassEnabled`, pass `SubtitleStyleConfig`, and update `useLibass` in a dedicated `DisposableEffect(player, libassUsagePref)` `Player.Listener` covering both Split-A/V and normal playback.
  - Fix `BeamPlayerActivity`: destroy any previous `LibassRenderer` in `applyIntent` on `onNewIntent` before recreating.
  - Fix `FCastInboundPlayerActivity` and `XrFCastInboundPlayerActivity` (+ `XrFCastInboundPlayerScreen`): pass `parseSubtitlesDuringExtraction = !libassEnabled` into `ExternalStreamMediaPreparer`, honor `libassSubtitleUsage` and subtitle size in flat FCast, call `libassRenderer.resize()` on `onVideoSizeChanged`, and share one case-insensitive Jellyfin URL parser.
  - Unify XR 2D/3D/VR `libass`: remove the `stereoPlayback` and `immersiveProjection` exclusions in `XrPlayerActivity` and `LibassRendererState` (fixing mid-session 2D → 3D subtitle loss), and return fixed `1920×1080` (`16:9`) from `resolveSubtitleBufferSize()` when `immersiveProjection == true` (preventing `2:1` equirectangular text stretch).
  - Update `SubtitlePreviewCard.kt` (import `:player:core` `LibassRenderer` and apply `SubtitleStyleConfig.toAssColor` in `buildSampleAss`) and KDoc in `SettingsPreviewSeams.kt`.

---

### 4. Phase 3 — Zero-Blocking Per-Episode Jellyfin Font Pipeline & Flat Atomic Cache

```text
PlaylistManager.toPlayerItem()            PlayerViewModel (:player:local)
  (copies SpatialFinMediaAttachment         |
   onto PlayerItem.mediaAttachments)        +-- currentPlayerItemFlow ---> AssFontCoordinator.activate(spec)
                                            +-- uiState.nextEpisode -----> AssFontCoordinator.prefetch(nextSpec)
                                                                                  |
                                            +-------------------------------------+
                                            |                                     |
                                            v (Remote Jellyfin HTTP)              v (Local/Encrypted/USB/SMB MKV, Phase 5C)
                                  AssFontHttpFetcher                    MatroskaAttachmentExtractor
                                  - Active mediaSourceId only           - Media3 DefaultEbmlReader / DataSource
                                  - Semaphore(4) parallel fetch         - Memory-only (never disk-cached)
                                  - 16 MB/font, 64 MB/item, 6 s/font    - Gated on ephemeralDekReady in :xrplayer
                                            |                                     |
                                            v                                     |
                                  AssFontDiskCache (flat, atomic)                 |
                                  - ass_fonts/<sha256(srv|src|idx)>.font          |
                                  - tmp.<pid>.<tid> -> magic check -> rename      |
                                  - 32 MB TV / 128 MB XR & Phone (mtime LRU)      |
                                            |                                     |
                                            +------------------+------------------+
                                                               v
                                         LibassRenderer (FIFO "libass-renderer" thread, 0 ms block)
                                           1. Drop if fontEpoch != latestEpoch
                                           2. nativeClearEpisodeFonts() (keeps AFontMatcher + <3 MB Latin)
                                           3. nativeAddFont() for each loaded font
                                           4. nativeReloadFonts(defaultFamily, languageTag) -> forceRedraw
```

- **Reuse existing `:data` attachment model:** Annotate `SpatialFinMediaAttachment` with `@Parcelize : Parcelable` and add `val mediaAttachments: List<SpatialFinMediaAttachment> = emptyList()` to `PlayerItem`. Populate it in `PlaylistManager.toPlayerItem()` from the active `SpatialFinSource` (zero extra `PlaybackInfo` RPCs, fixing Series/Season launches). Expose `currentPlayerItemFlow: StateFlow<PlayerItem?>` on `PlayerViewModel` updated across all five init methods (`initializePlayer`, `initializeLocalPlayer`, `initializeUriPlayer`, `initializeNetworkPlayer`, `initializePlayerForUniversal`) and `onMediaItemTransition()`, alongside existing `uiState.nextEpisode`.
- **Zero-blocking gapless auto-play contract:**
  - Neither `ExoPlayer:Playback` nor `"libass-renderer"` ever blocks on font I/O (`0 ms` wait).
  - `AssFontCoordinator.activate(spec)` starts as soon as `currentPlayerItemFlow` emits (in parallel with ExoPlayer buffering) and skips redundant reloads when `sourceKey` matches the active item (preserving intra-item track switches and `XrFCastInboundPlayerActivity.sideloadJellyfinSubtitlesAsync` re-prepares).
  - `LibassTextRenderer.onStreamChanged(..., mediaPeriodId)` resolves `mediaItem.mediaId` via `getTimeline().getPeriodByUid(mediaPeriodId.periodUid, period)`. When a future pre-buffered period arrives while Episode N is still playing, `LibassTextRenderer` queues its header (`pendingPeriodTrackData`) and applies `setTrackData()` only when that period becomes active (or on `onPositionReset`), preventing Episode N+1 from clobbering Episode N's outro `ASS_Track`. `LibassTextRenderer` reports `defaultFamily` and `languageTag` via `setActiveTrackLocale(defaultFamily, languageTag)` independently of `activate(spec)`.
  - When fonts finish downloading on `Dispatchers.IO`, `AssFontCoordinator` posts `replaceEpisodeFonts(fontEpoch, fonts)` onto `"libass-renderer"`, hot-swapping fonts via `nativeReloadFonts()` + `forceRedraw = true`.
- **Flat, journal-free `AssFontDiskCache` (`cacheDir/ass_fonts`):**
  - Restricted strictly to **unencrypted remote Jellyfin HTTP attachments**. Uses a single flat directory `ass_fonts/<sha256(serverId|mediaSourceId|index)>.font` (distinct `mediaSourceId` per episode prevents subset-font collisions with zero `.ref` indirection or dangling-reference GC).
  - Writes to `<hash>.<pid>.<tid>.tmp`, validates font headers (`AssFontFilter.isValidFontMagic`), atomically `renameTo()`s into place, touches `setLastModified(now)` on hit, and sweeps stale `.tmp` files (>5 min) plus oldest-`mtime` files above injected `maxBytes` (`32 MB` when `PackageManager.FEATURE_LEANBACK`, `128 MB` otherwise).
  - `AssFontDiskCache.clearAll(context.cacheDir)` is called from `SessionActivationCoordinator` and `PreWipeHook` (both in `:core`, which already depends on `:player:core`), sequenced **after** `XrPlayerSessionCoordinator` force-closes `:xrplayer` so in-flight `.tmp` renames cannot survive wipe.

---

### 5. Phase 4 — Runtime Stats, `:xrplayer` IPC Diagnostics, & CI Enforcement

- **Reuse `PlaybackStatsCollector`:** Pass a concise runtime summary (`"libass JNI (12 fonts, XR Surface)"` / `"Media3 Fallback"`) through the existing `PlaybackStatsCollector.buildSnapshot(..., subtitleEngineSummaryOverride = ...)` parameter from each player host, reporting live renderer state and `sawMedia3Cues` warnings without adding dead `McpBridgeCompat` fields or bloating `CrashContextSnapshot`.
- **Single-sink `:xrplayer` IPC log forwarding:** Deliver `:main`'s `loggingEnabled` boolean inside `RegisterSessionResult.Registered` on `XrPlayerSessionClient` bind. When enabled, plant a lightweight IPC `Timber.Tree` in `:xrplayer` (with a bounded 64-entry pre-bind ring flushed on `onRegistered`) that forwards allowlisted `WARN`/`ERROR` and per-item subtitle/font lifecycle lines over `XrPlayerSessionClient` directly into `:main`'s `Timber` (automatically feeding both `LogFileTree` and `CompanionLogUploader` with zero MediaStore `IS_PENDING` files and zero `DiagnosticsExport` conflicts).
- **CI Lint, Stability, & ABI Enforcement:**
  - Fix Media3 `@OptIn` (`import androidx.annotation.OptIn`) and add commented `@SuppressLint("RestrictedApi")` on AndroidX XR 1.0.0 experimental calls across the 11 audited `:player:xr` files so `:player:xr:lintDebug` passes without a baseline file; add `lint { abortOnError = true; warningsAsErrors = false }` to `player/core/build.gradle.kts` and `player/xr/build.gradle.kts`.
  - Wire `:player:core:testDebugUnitTest`, `:player:core:lintDebug`, `:player:xr:lintDebug`, flavored stability checks (`:player:xr:debugStabilityCheck`, `:player:beam:debugStabilityCheck`, `:player:tv:debugStabilityCheck`, `:app:unified:libreDebugStabilityCheck`, `:app:unified:tvDebugStabilityCheck`), and `bash .github/scripts/verify-libass-jni.sh` into `.github/workflows/ci.yml` via `bash .github/scripts/run-gradle-with-retry.sh`.

---

### 6. Phase 5 — Post-Gate-0 XR Stereo 3D Depth, 180°/360° VR Lazy-Follow, & Local MKV Extraction

- **Phase 5A — Session-Ephemeral Stereo 3D Subtitle Depth (`StereoSubtitleDepthPolicy`):**
  - Pure JVM-testable policy in `:player:xr` mapping discrete levels `0..5` (`0.00°`, `0.20°`, `0.40°`, `0.60°`, `0.80°`, `1.00°` crossed disparity; default `0` = Screen Plane) plus `(videoDepthMeters, videoScale, quadWidthMeters, isCurved, curveRadiusMeters, wallPinActive)` to `StereoDepthPlacement(standoffMeters, compensatedScale, clamped)`.
  - Solves physical `+Z` standoff from interpupillary distance (`IPD = 0.063 m`), computes `effectiveUiDepth = min(UI_DEPTH_METERS, videoDepth * 0.85f)`, accounts for curved forward sagitta protrusion (`edgeProtrusion = sagitta * compensatedScale`), and clamps `maxStandoff = (videoDepth - max(1.5f, effectiveUiDepth + 0.15f) - edgeProtrusion).coerceAtLeast(baseStandoff)` so neither center nor curved edges breach `uiRoot` or the `1.5 m` vergence-accommodation conflict (VAC) floor, and subtitles never push behind the video plane (`standoff >= baseStandoff`). On curved screens, subtracts baked `CURVED_SUBTITLE_INSET_METERS (0.025f)` from the pose shift so level `0` shifts `0f` with no 48-segment mesh rebuilds.
  - Stored inside `XrSubtitleSurfaceController` and applied inside `syncPose`/`syncScale`/`syncParent` so `SpatialPlayerScreen`'s 100 ms `VideoStageRig.applyPoseAndScale` mirror loop and voice zoom preserve the active depth.
  - Shown in `TrackSelectionDialogContent` (`PlayerDialogs.kt`, `trackType == C.TRACK_TYPE_TEXT`, wrapped in scrollable container so `400.dp` track list is not clipped) **only** when `currentStereoMode != "mono" && !immersiveProjection`. When no subtitle cue is active, dragging renders a 3 s sample cue through `XrSurfaceCueRenderer` (keeping `SubtitleSurfacePresenter` bitmap-only; auto-cleared on dismiss or active dialogue). Session-ephemeral (resets to `0` on each session; no `XR_PLAYER_PREF_KEYS` edits).
- **Phase 5B — Imperative 180°/360° VR Lazy-Follow (`ImmersiveLazyFollowController`):**
  - Pure state machine (`LOCKED(anchorYawRad)` ↔ `FOLLOWING(currentYawRad, targetYawRad)`) + isolated coroutine reusing `PlayerGeometry.kt`'s `ensureHeadTrackingConfigured`, `isValidTrackedDevicePose`, `perceptionSpace.transformPoseTo(..., activitySpace)`, and `viewerFacingRotation` (anchoring live 6DoF `headPos` with zero Compose state writes per frame).
  - Sole subtitle pose writer while `immersiveProjection == true` (removing subtitle pose writes from `VideoStageRig.applyImmersivePoses` and `XrSubtitleHost.kt:166`; `VideoStageRig` only updates `sphereForwardYaw`).
  - Comfort parameters: `VR_SUBTITLE_DEPTH_METERS = 2.5f` (`0.5 m` behind `uiRoot` at `2.0 m`), `-11°` pitch (`Recenter Subtitles` captures clamped reclined pitch `±35°` offset by `-11°`, resetting to `-11°` on new session), `±24°` dead-zone engage / `< 4°` settle, exponential yaw interpolation (`dt` clamped `[0f, 0.1f]`, capped `120°/s`), `±55°` VR180 center clamp (clearing the `RectangleFeather(0.1f, 0.1f)` dark rim), `>= 300 ms` continuous `!hasActiveSubtitles` debounce before cue-gap silent snap (suppressed in `Fixed Forward`), and invalid `Pose.Identity` headset-removal freeze (pausing animation in place and latching `LOCKED` at the last valid yaw).
  - Gate 0 presentation cascade at `2.5 m`: if Gate 0 confirms spherical depth-sorting, use a curved `CustomMesh` arc (`2.09 m × 1.18 m`, `48°` horizontal span, origin at arc midpoint); if `CustomMesh` fails sorting, use a flat `Quad` (`2.09 m × 1.18 m`); if transparent `SurfaceEntity` fails inside `Sphere`/`Hemisphere`, drive `SpatialPanel` (`subtitleRoot`) through the same controller.
  - Controls in `TrackSelectionDialogContent` (`immersiveProjection == true`): `Follow View / Fixed Forward` toggle and `Recenter Subtitles` button (separate from `Recenter View`, which rotates the VR sphere).
- **Phase 5C — Local / Offline / USB / SMB MKV Font Extraction (`MatroskaAttachmentExtractor`):**
  - Built in `:player:core` using Media3's `androidx.media3.extractor.mkv.DefaultEbmlReader` / `EbmlProcessor` over `EncryptedLocalDataSourceFactory` (gated on `ephemeralDekReady` in `:xrplayer`, memory-only, never disk-cached, never invoked on remote FCast HTTP URLs).
  - Handles unknown-size `Segment`, pre-Cluster `Attachments`, up to 2 chained `SeekHead` hops (`SeekPosition` resolved relative to Segment data payload start, visited-offset cycle guard), and `FileData` appearing before `FileName`/`FileMimeType` inside `AttachedFile` (recording `(offset, size)` and skipping payload until `AssFontFilter.isFontAttachment` approves). Aborts and returns empty list with `abortReason` on `C.LENGTH_UNSET` / non-seekable `content://` streams, enforcing caps (`64 KB` SeekHead, `16 MB`/font, `64 MB`/item, `64` files, `2,500 ms` deadline, max 1 extractor stream).

---

## Alternatives Considered

### Alternative 1: Create a New `:player:subtitles` Gradle Module Instead of Using `:player:core`

- **Pros:** Separates subtitle source files into a dedicated Gradle subproject.
- **Cons:** Duplicates `:player:core`'s existing zero-XR/zero-LLM/non-Wear boundary (where `FallbackTextRenderer`, `SideloadedSubtitleMediaSourceFactory`, `ExternalStreamMediaPreparer`, and `media3.ffmpeg.decoder` already live), adds Gradle/CI configuration and `staging` buildType maintenance, and breaks `:core` (`PreWipeHook`) and `:player:local` (`PlayerViewModel`/`PlaybackStatsCollector`) unless `:player:subtitles` is wired into every module that already depends on `:player:core`.
- **Reason for Rejection:** Placing the engine in `dev.jdtech.jellyfin.player.core.subtitles` inside `:player:core` achieves identical isolation from XR/LLM/Wear with zero new Gradle modules and zero dependency inversions.

### Alternative 2: Keep `player/beam/LibassTextRenderer.kt` and Patch Font Loading Into It

- **Pros:** Avoids migrating `TvPlayerActivity` to the shared renderer.
- **Cons:** Leaves Android TV vulnerable to 200 MB ASS heap OOM (no `BUFFER_REPLACEMENT_MODE_DIRECT` or streaming full-file load), missing-glyph boxes for CJK/Arabic, stuck `inputFormatReceived` across track changes, un-inverted alpha in `toAssColor`, and permanent double maintenance.
- **Reason for Rejection:** Consolidating onto one renderer in `:player:core` fixes all live TV defects and eliminates three duplicated `:player:beam` files.

### Alternative 3: Retain `/system/fonts/*` in JVM Heap or a Custom C `mmap()` Registry

- **Pros:** Avoids NDK `AFontMatcher` lookup code.
- **Cons:** JVM heap retention consumes 150–300 MB (OOM risk on 256 MB Android TV heaps); a custom C `mmap()` registry fed into `ass_add_font()` still triggers `libass`'s internal `malloc`/`memcpy` into private heap per context, and hardcoded `/system/fonts/` filenames regress Hebrew/Thai/Devanagari and break across OEMs.
- **Reason for Rejection:** Passing an `AFontMatcher`-resolved script font path directly as `default_font` to `ass_set_fonts()` avoids heap duplication for ~25 MB CJK collections and preserves OEM multi-script coverage.

### Alternative 4: Drop the Font Disk Cache or Use a Two-Tier `blobs/` + `index/*.ref` Cache or `DiskLruCache`

- **Pros:** Dropping disk caching eliminates cache code; two-tier deduplication saves space across episodes sharing identical fonts; `DiskLruCache` reuses an external library.
- **Cons:** Dropping disk caching forces remote/WAN Jellyfin viewers to re-download 25–40 MB anime font packs repeatedly; `DiskLruCache` single-process journals corrupt across `:main` and `:xrplayer` (`Process.killProcess`); two-tier `blobs/` + `.ref` adds dangling-reference GC and two-file eviction races.
- **Reason for Rejection:** A single flat `ass_fonts/<sha256(serverId|mediaSourceId|index)>.font` directory (unencrypted remote Jellyfin HTTP only, atomic `tmp -> rename`, `mtime` LRU, `32 MB` TV / `128 MB` XR & Phone) avoids journal corruption, subset-font collisions, and dangling `.ref` state while cutting repeat WAN downloads for packs fitting within the device cache cap.

### Alternative 5: Keep a `1,000 ms` Playback-Thread Wait or a `250–500 ms` Render-Thread Font Wait

- **Pros:** Slightly increases first-frame embedded font hit rate on cold WAN links.
- **Cons:** Blocking `ExoPlayer:Playback` stalls A/V decode and skews Split-A/V Theater Audio sync; blocking `"libass-renderer"` stalls `SubtitleSurfacePresenter` clears and PGS/VobSub writes sharing that thread.
- **Reason for Rejection:** Zero blocking on both threads with early activation on `PlayerItem` resolution, `nextEpisode` prefetch, and asynchronous `nativeReloadFonts()` hot-swap keeps A/V and surface updates responsive.

### Alternative 6: Hand-Roll a Binary EBML Parser or Intercept ExoPlayer's Demuxer Inline

- **Pros:** Hand-rolled parsing has no Media3 extractor coupling; inline demux interception reads pre-Cluster attachments in one pass.
- **Cons:** Hand-rolled VINT/EBML parsing duplicates `androidx.media3.extractor.mkv.DefaultEbmlReader` (already on `:player:core`'s classpath) and enlarges untrusted-input parser surface; inline demux interception couples tightly to `@UnstableApi` `MatroskaExtractor` internals.
- **Reason for Rejection:** Phase 5C reuses Media3's `DefaultEbmlReader` / `EbmlProcessor` over `EncryptedLocalDataSourceFactory`, strictly memory-only and scoped to local/offline/USB/SMB/`content://` MKVs.

### Alternative 7: Ship Direct `ANativeWindow_lock` (`nativeRenderToSurface`) or Hardware EGL / Partial Dirty-Rect Blitting in v1

- **Pros:** Could eliminate the remaining `Surface.lockCanvas(null)` full-frame copy on Galaxy XR.
- **Cons:** Blit cost is unmeasured ahead of Gate 0 (dialogue updates at ~0.5–2 Hz, and heavy typesetting is expected to be bounded by `libass` CPU rasterization rather than a single `8.3–14.7 MB` buffer copy—to be confirmed in Gate 0); `ANativeWindow_lock` adds GPU row-stride padding, triple-buffer stale-frame ghosting on partial dirty rects, resize races against `SurfaceEntity.setSurfacePixelDimensions`, and `dequeueBuffer` deadlocks if Impress stops draining; mixing EGL (`libass`) and CPU (`XrSurfaceCueRenderer`) on one `Surface` is illegal in Android `BufferQueue`.
- **Reason for Rejection:** `nativeRenderToBitmap` (`AndroidBitmap_lockPixels`) removes `ctx->pixel_buffer` across every form factor without disturbing `SubtitleSurfacePresenter`'s single-writer `Surface` boundary. `ANativeWindow_lock` stays deferred unless Gate 0 measures `lockCanvas` `p95 > 16.6 ms`.

### Alternative 8: `StereoMode.SIDE_BY_SIDE` Subtitle Buffers, Global 3D Depth Persistence, or Rigid Head-Locked VR Subtitles

- **Pros:** `SIDE_BY_SIDE` keeps subtitles on the video plane; persisted 3D depth remembers last movie's setting; rigid head-lock needs no yaw state machine.
- **Cons:** `SIDE_BY_SIDE` halves horizontal resolution (or doubles VRAM) and breaks under head roll; persisting 3D depth carries one film's pop-out offset onto the next film (risking eye strain) and expands `XR_PLAYER_PREF_KEYS`/`ArchitectureGuardsTest`; rigid head-lock induces eye fatigue during micro head motion.
- **Reason for Rejection:** Session-ephemeral perspective-compensated `MONO` Z-standoff (matching `subtitleOffsetMs`) and dead-zone lazy-follow with `>= 300 ms` cue-gap debounce preserve full resolution and viewer comfort.

### Alternative 9: Plant `LogFileTree` in `:xrplayer` or Commit a Broad `:player:xr/lint-baseline.xml`

- **Pros:** Reuses `LogFileTree` directly; auto-generated baseline passes lint without file edits.
- **Cons:** `DiagnosticsExport.openLogTarget()` opens MediaStore rows with `IS_PENDING = 1` that are never finalized when `:xrplayer` exits via `Process.killProcess(myPid())`; a broad lint baseline hides real `NewApi` and permission regressions.
- **Reason for Rejection:** Forwarding allowlisted `:xrplayer` events over `XrPlayerSessionClient` IPC feeds `:main`'s single `LogFileTree` + `CompanionLogUploader` pipeline with zero stuck MediaStore files, and narrow call-site `@OptIn`/`@SuppressLint` keeps `:player:xr:lintDebug` fail-fast in CI.

---

## Risks & Mitigations

| # | Risk / Limit | Impact | Mitigation |
| :---: | :--- | :--- | :--- |
| 1 | **Gate 0 Impress checks fail (`SuperSampling.PENTAGON` fringing, `CustomMesh` spherical depth inversion, or `setEnabled(false)` stall)** | Visual halos, depth-inverted VR subtitles, or stalled subtitle frames on Galaxy XR. | Gate 0 runs before Phase 5; select `SuperSampling.NONE` if fringing appears; cascade VR subtitle backend `CustomMesh` arc → flat `Quad` → `SpatialPanel` (`subtitleRoot`) driven by the same `ImmersiveLazyFollowController`. |
| 2 | **Native ABI scope limit (`arm64-v8a` and `armeabi-v7a` only; no `x86_64` `.so`)** | Emulators / ChromeOS `x86_64` have no native `libass_jni.so`. | Synchronous `LibassRenderer.isAvailable()` (including `nativeGetAbiVersion()`) sets `libassEnabled = false`, forcing `parseSubtitlesDuringExtraction = true` and `FallbackTextRenderer(excludeLibassFormats = false)` so Media3 subtitles render with zero blank-subtitle dropout. |
| 3 | **Mid-dialogue font swap on slow WAN links** | Brief typeface shift on Frame 1 when cold remote font downloads finish after playback starts. | Start `AssFontCoordinator.activate()` on `PlayerItem` resolution (in parallel with video buffering), prefetch `nextEpisode`, and cache unencrypted Jellyfin fonts in `AssFontDiskCache`. |
| 4 | **Non-Latin script / OEM font filename differences** | Missing-glyph boxes on scripts outside Latin/CJK or OEMs with non-standard font filenames. | Resolve script fallback paths dynamically via Android NDK `AFontMatcher` (`<android/font_matcher.h>`) using track BCP-47 language tags rather than hardcoded `/system/fonts/*` paths. |
| 5 | **Untrusted MKV input in Phase 5C (`MatroskaAttachmentExtractor`)** | OOM, infinite `SeekHead` loops, or SMB/USB startup stalls on malformed or non-seekable MKVs. | Reuse Media3 `DefaultEbmlReader`; enforce visited-offset cycle detection (max 2 `SeekHead` hops), `64 KB` SeekHead cap, `16 MB`/font, `64 MB`/item, `64` files, `2,500 ms` deadline, single extractor stream, magic-header checks, and immediate empty return on `C.LENGTH_UNSET`. |
| 6 | **Encrypted download / USB metadata leak or wipe race** | Plaintext cached fonts surviving App Lock or sign-out while `:xrplayer` is active. | Keep all `MatroskaAttachmentExtractor` outputs memory-only (never disk-cached; cleared on `onStop` / App Lock); sequence `AssFontDiskCache.clearAll()` after `XrPlayerSessionCoordinator` force-closes `:xrplayer`. |
| 7 | **`:xrplayer` IPC log saturation or `:main` process death** | Binder congestion or lost pre-crash logs if `:main` is killed. | Forward only allowlisted `WARN`/`ERROR` and per-item subtitle lifecycle summaries with a 64-entry bounded pre-bind ring and rate cap; hard crashes still write directly via `:xrplayer`'s `installCrashLogger()`. |
| 8 | **R8 minification strips JNI native methods in release AABs** | Runtime `UnsatisfiedLinkError` in release builds despite passing debug tests. | Ship `player/core/consumer-rules.pro` keeping `dev.jdtech.jellyfin.player.core.subtitles.LibassRenderer` and its `native` methods, and verify unobfuscated retention in release R8 `mapping.txt` / `apkanalyzer`. |

---

## Non-Functional Requirements

- **Security & Privacy:**
  - Fonts extracted from local, AES-256-CTR encrypted offline, PQ-encrypted USB (`usbvault://`), SMB, or `content://` MKVs MUST remain memory-only, MUST NEVER be written to `cacheDir/ass_fonts`, and MUST be cleared on `onStop` and App Lock lock transitions.
  - `AssFontDiskCache` filenames MUST use SHA-256 hashes (no raw titles or URLs) and MUST be purged on sign-out and `PreWipeHook` after `:xrplayer` force-close.
  - `libass_jni.c` MUST NOT log raw `file_path` or subtitle dialogue strings to logcat.
  - Font bytes from both Jellyfin HTTP and MKV attachments MUST pass magic-header validation (`00010000`, `OTTO`, `ttcf`, `true`) and size caps (`16 MB`/font, `64 MB`/item, `64` files) before reaching FreeType/libass.
- **Performance & Latency (Targets & Budgets):**
  - Removing `ctx->pixel_buffer` via `AndroidBitmap_lockPixels` MUST reduce native heap by `8.3 MB` (`1920×1080`) to `14.7 MB` (`2560×1440`) per active player and eliminate one full-frame copy per changed frame.
  - Target: `< 3 MB` private native Latin fallback fonts via `ass_add_font()` (with heavy CJK/script fallback opened via `default_font` path from `AFontMatcher`) and `< 5 ms` for `nativeClearEpisodeFonts()`.
  - Playback thread (`ExoPlayer:Playback`) and render thread (`"libass-renderer"`) MUST spend `0 ms` blocked on font network or disk I/O; target `< 15 ms` for `AssFontDiskCache` hit font swaps on episode transitions.
  - `ImmersiveLazyFollowController` MUST perform `0` Compose recompositions per head-tracking frame and `0` SceneCore pose writes while `LOCKED`.
- **Rollout & Rollback:**
  - Gate 0 hardware measurements complete before Phase 5; Gate 0.4 (`ass_set_fonts_dir`) completes before Phase 1's single NDK rebuild.
  - Both `arm64-v8a` and `armeabi-v7a` `.so` binaries MUST pass `16 KB` (`0x4000`) ELF `LOAD` alignment and `nm -D` JNI symbol parity in CI.
  - Setting `libassSubtitleUsage = "never"` (or failing `LibassRenderer.isAvailable()`) sets `libassEnabled = false`, forcing `parseSubtitlesDuringExtraction = true` and `FallbackTextRenderer(excludeLibassFormats = false)` as a setting-controlled rollback to Media3 subtitles across XR, Beam, and TV; `XrSubtitleDebugOverrides.forceSpatialPanelFallback` remains available as an XR surface kill-switch.

---

## Additional Resources

- [xr-subtitle-surface-colocation.md](./xr-subtitle-surface-colocation.md) — Existing XR transparent `SurfaceEntity` subtitle design and Phase 0 open verification items.
- [player/xr/build_native.sh](../../player/xr/build_native.sh) — Current native `libass` / FreeType / HarfBuzz / FriBidi build script.
- [EncryptedLocalDataSource.kt](../../player/core/src/main/java/dev/jdtech/jellyfin/player/core/security/EncryptedLocalDataSource.kt) — Media3 `DataSource` for AES-CTR offline downloads and PQ-encrypted USB vaults.
- [GEMINI.md](../../GEMINI.md) — Multi-process `:xrplayer` constraints, `XR_PLAYER_PREF_KEYS`, and Media3 `@UnstableApi` opt-in rules.

## Future Improvements

- **Direct `ANativeWindow_lock` (`nativeRenderToSurface`):** Revisit only if Gate 0 or future 4K 60 fps karaoke profiling on Galaxy XR measures `Surface.lockCanvas(null)` `p95 > 16.6 ms`.
- **Decouple `:player:beam` and `:player:tv` from `:player:xr`:** Relocate shared voice (`SmartChatEngine`, `SpatialCommandCoordinator`), `ProgressSection`, `PlaybackStatsOverlay`, and `SyncOffsetDialogContent` out of `:player:xr` into a shared UI/voice module.
- **XR Home Space 2D (`MultitaskPlayerActivity`) `libass` support:** Wire `SubtitleRendererFactory` into `MultitaskPlayerActivity` if styled ASS rendering is requested in Home Space windows.
- **Voice intents for 3D subtitle depth and VR subtitle recenter:** Extend `XrPlayerAction` once HUD ergonomics are verified on Galaxy XR.

---

## Detailed Implementation Plan

### Execution Sequence (6 Incremental, Buildable Phases)

1. **Phase 0 (Gate 0 — Galaxy XR Hardware Probe):** Run all six pre-implementation checks on Galaxy XR (`SM_I610`) and record results and branch decisions in `docs/designs/xr-subtitle-surface-colocation.md`: (a) confirm pre-fix R/B swap on pure-red/blue ASS track, (b) compare `SuperSampling.PENTAGON` vs. `NONE`, (c) verify `setEnabled(false)` drain and measure `p50`/`p95` `lockCanvas` blit duration (target `p95 <= 8 ms`; reopen `ANativeWindow_lock` only if `> 16.6 ms`), (d) verify curved identical-origin sorting, (e) test transparent `CustomMesh` arc vs. flat `Quad` inside `Sphere`/`Hemisphere`, and (f) test `ass_set_fonts_dir` under `ASS_FONTPROVIDER_NONE`.
2. **Phase 1 (Native C Engine & Single 16 KB-Aligned NDK Rebuild in `:player:core`):** Create `ass_rgba_blend.h`, `ass_rgba_blend_test.c`, `player/core/src/main/cpp/libass_jni.c`, `player/core/build_native.sh`, `player/core/consumer-rules.pro`, and `.github/scripts/verify-libass-jni.sh`; rebuild `player/core/src/main/jniLibs/{arm64-v8a,armeabi-v7a}/libass_jni.so` once; delete old `player/xr/src/main/cpp/libass_jni.c`, `player/xr/build_native.sh`, and `player/xr/src/main/jniLibs/**`. Checkpoint: `bash .github/scripts/verify-libass-jni.sh`.
3. **Phase 2 (Unified `:player:core` Subtitle Stack & 5-Host Migration):** Relocate `LibassRenderer`, `LibassTextRenderer`, and `LibassSubtitleHelper` into `dev.jdtech.jellyfin.player.core.subtitles`; add `SubtitleStyleConfig`, `SubtitleSurfaceSink`, `SubtitleRendererFactory`, and `FallbackTextRenderer(excludeLibassFormats)`; delete all three `player/beam/Libass*.kt` duplicates and old `player/xr/Libass*` files; migrate `XrPlayerActivity`, `XrFCastInboundPlayerActivity`, `XrFCastInboundPlayerScreen`, `BeamPlayerActivity`, `TvPlayerActivity`, `FCastInboundPlayerActivity`, `ExternalStreamMediaPreparer`, `SubtitlePreviewCard`, `SettingsPreviewSeams`, and XR `LibassRendererState`/`PlayerGeometry` (`1920×1080` equirectangular sizing + XR 2D/3D/VR `libass` unification). Checkpoint: `:player:core:testDebugUnitTest :player:xr:testDebugUnitTest :player:beam:testDebugUnitTest :player:tv:testDebugUnitTest :app:unified:assembleLibreDebug :app:unified:assembleTvDebug`.
4. **Phase 3 (Zero-Blocking Per-Episode Jellyfin Font Pipeline & Flat Atomic Cache):** Annotate `SpatialFinMediaAttachment` with `@Parcelize`, add `mediaAttachments` to `PlayerItem` (`PlaylistManager.toPlayerItem`), expose `currentPlayerItemFlow: StateFlow<PlayerItem?>` across all 5 `PlayerViewModel` init paths + `onMediaItemTransition`, implement `AssFontFilter`, flat `AssFontDiskCache`, and zero-blocking `AssFontCoordinator`, wire `AssFontDiskCache.clearAll` in `SessionActivationCoordinator` and `SessionModule` (`PreWipeHook`) sequenced after `:xrplayer` force-close. Checkpoint: `:player:core:testDebugUnitTest :player:local:testDebugUnitTest :core:testLibreDebugUnitTest`.
5. **Phase 4 (Runtime Stats, `:xrplayer` IPC Log Forwarding, & CI Gates):** Wire `PlaybackStatsCollector`'s `subtitleEngineSummaryOverride` across hosts; add `loggingEnabled` to `RegisterSessionResult.Registered` and allowlisted `:xrplayer` IPC log forwarding through `XrPlayerSessionClient` into `:main`'s `Timber`; fix lint across the 11 audited `:player:xr` files; refresh all five Compose stability baselines; wire `:player:core:lintDebug`, `:player:xr:lintDebug`, flavored stability checks, and `verify-libass-jni.sh` into `.github/workflows/ci.yml`. Checkpoint: `:player:core:lintDebug :player:xr:lintDebug :app:unified:lintLibreDebug` + flavored stability checks + `release-bundles.sh` + R8 `mapping.txt` check.
6. **Phase 5 (Post-Gate-0 XR 3D Depth, 180°/360° Lazy-Follow, Local MKV Extraction, & Docs):** Implement `StereoSubtitleDepthPolicy`, `ImmersiveLazyFollowController`, `XrSurfaceCueRenderer` 3 s sample preview, `TrackSelectionDialogContent` scrollable HUD controls, `MatroskaAttachmentExtractor` (Media3 `DefaultEbmlReader`, memory-only), and unit tests; run Galaxy XR/Beam/TV verification matrix; update `docs/designs/xr-subtitle-surface-colocation.md` (`Verified`), `GEMINI.md`, and `site/pages/guides/xr-cinema-voice.html`.

---

### Target Files to Create, Modify, or Delete

#### Phase 1 — Native C Engine & Build Verification (`:player:core`)

##### 1. `player/core/build.gradle.kts` & `player/core/consumer-rules.pro` (Modify / Create)
- **Type / Scope:** Gradle Build & R8 Configuration
- **Proposed Changes:**
  - In `player/core/build.gradle.kts`, add `defaultConfig { consumerProguardFiles("consumer-rules.pro") }` and `lint { abortOnError = true; warningsAsErrors = false }`.
  - Create `player/core/consumer-rules.pro` containing `-keep class dev.jdtech.jellyfin.player.core.subtitles.LibassRenderer { native <methods>; }`.

##### 2. `player/core/src/main/cpp/ass_rgba_blend.h` & `player/core/src/test/cpp/ass_rgba_blend_test.c` (Create)
- **Type / Scope:** JNI-Free C Pixel Blender & Host C Contract Test
- **Proposed Changes:**
  - `ass_rgba_blend.h`: Expose `void rasterize_ass_rgba8888(const ASS_Image *img, uint8_t *dst_bytes, int dst_w, int dst_h, size_t stride_bytes)` (with minimal mockable `AssImageRect` struct for host compilation) that unpacks destination pixels in `[R, G, B, A]` (`r = px & 0xFF`, `g = (px >> 8) & 0xFF`, `b = (px >> 16) & 0xFF`, `a = (px >> 24) & 0xFF`), performs premultiplied Src-Over clamping `out_r, out_g, out_b <= out_a`, and writes little-endian `((uint32_t)out_a << 24) | ((uint32_t)out_b << 16) | ((uint32_t)out_g << 8) | (uint32_t)out_r`.
  - `ass_rgba_blend_test.c`: Host-compiled C test asserting pure red `0xFF000000` (libass `0xRRGGBBAA`, `0x00` = opaque) → `[0xFF, 0x00, 0x00, 0xFF]`, pure blue `0x0000FF00` → `[0x00, 0x00, 0xFF, 0xFF]`, multi-layer semi-transparent blend unpack/pack parity, non-contiguous `stride_bytes > dst_w * 4`, and `out_c <= out_a` clamping.

##### 3. `player/core/src/main/cpp/libass_jni.c` (Create; delete `player/xr/src/main/cpp/libass_jni.c`)
- **Type / Scope:** Native C JNI Bridge
- **Proposed Changes:**
  - Export camelCase JNI methods under `Java_dev_jdtech_jellyfin_player_core_subtitles_LibassRenderer_*` (no underscores in method names):
    - `nativeGetAbiVersion(): jint` (returns `2`).
    - `nativeInit(width, height): jlong` (no `ctx->pixel_buffer`).
    - `nativeRenderToBitmap(ctx, timeMs, bitmap, forceRedraw): jintArray?`: calls `ass_render_frame()`; returns `NULL` on `changed == 0 && ctx->has_cached_frame && !forceRedraw` **before** calling `AndroidBitmap_lockPixels`; returns `[0,0,0,0,0]` on `img == NULL` without locking; otherwise calls `AndroidBitmap_getInfo` (verifying `ANDROID_BITMAP_FORMAT_RGBA_8888`, `info.width > 0`, `info.height > 0`, `info.stride >= info.width * 4`), `AndroidBitmap_lockPixels`, `memset(pixels, 0, (size_t)info.height * info.stride)`, `rasterize_ass_rgba8888`, `AndroidBitmap_unlockPixels`, and returns `[1, dirtyX, dirtyY, dirtyW, dirtyH]`.
    - System-font resolution via Android NDK `AFontMatcher` (`<android/font_matcher.h>`): resolves primary script `default_font` path for the active BCP-47 language tag passed straight to `ass_set_fonts()` (avoiding `ass_add_font()` heap copy on ~20–25 MB CJK collections), plus `pthread_once` discovery of lightweight `< 3 MB` Latin `Roboto` font paths re-registered inside `nativeClearEpisodeFonts(ctx)`. (If Gate 0.4 confirms `ass_set_fonts_dir` resolves `/system/fonts` without heap duplication, delegate directly to `ass_set_fonts_dir`.)
    - `nativeClearEpisodeFonts(ctx)`: calls `ass_clear_fonts(ctx->library)`, re-registers lightweight Latin weights, sets `ctx->has_cached_frame = 0`.
    - `nativeReloadFonts(ctx, family, languageTag)`: resolves `default_font` via `AFontMatcher` for `languageTag`, calls `ass_set_fonts(ctx->renderer, default_font, family, ASS_FONTPROVIDER_NONE, NULL, 1)`, sets `ctx->has_cached_frame = 0`.
    - `nativeConsumeErrorCount(ctx): jint`: atomically reads and resets `libass_msg_cb` error counter (`level <= 2`).
    - `nativeResize(ctx, width, height, storageW, storageH)`: guards positive bounds without allocating `pixel_buffer`; remove duplicate Roboto/NotoNaskhArabic adds in `nativeAddFont`; remove raw `file_path` and `text=%.120s` PII `LOGI`/`LOGD` calls.

##### 4. `player/core/build_native.sh` (Create; delete `player/xr/build_native.sh`)
- **Type / Scope:** Native Build Script
- **Proposed Changes:** Derive `REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"`, set `MIN_SDK=31`, compile `player/core/src/main/cpp/libass_jni.c` into `player/core/src/main/jniLibs/{arm64-v8a,armeabi-v7a}/libass_jni.so`, link `-ljnigraphics -landroid -llog -lm -lz` with `-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384`, verify pinned SHA-256 digests for `freetype 2.14.3`, `fribidi 1.0.16`, `harfbuzz 14.1.0`, and `libass 0.17.4`, and support `--jni-only` when static prefixes exist.

##### 5. `player/core/src/main/jniLibs/{arm64-v8a,armeabi-v7a}/libass_jni.so` (Create; delete `player/xr/src/main/jniLibs/{arm64-v8a,armeabi-v7a}/libass_jni.so`)
- **Type / Scope:** Checked-In Native Binaries
- **Proposed Changes:** Single coordinated rebuild for both ABIs from `player/core/build_native.sh`.

##### 6. `.github/scripts/verify-libass-jni.sh` (Create)
- **Type / Scope:** CI Native Verification Script
- **Proposed Changes:** Assert `player/xr/src/main/jniLibs/**/libass_jni.so` does not exist; extract every `external fun` in `player/core/.../LibassRenderer.kt` and assert matching `Java_dev_jdtech_jellyfin_player_core_subtitles_LibassRenderer_*` symbols via `nm -D` on both `arm64-v8a` and `armeabi-v7a`; assert `readelf -l` `LOAD` alignment `>= 0x4000` (16 KB) on both ABIs; compile and execute `player/core/src/test/cpp/ass_rgba_blend_test.c` with host `cc`.

---

#### Phase 2 — Unified `:player:core` Subtitle Stack & 5-Host Migration

##### 7. `player/core/src/main/java/dev/jdtech/jellyfin/player/core/subtitles/LibassRenderer.kt` (Create; delete `player/xr/.../LibassRenderer.kt` & `player/beam/.../LibassRenderer.kt`)
- **Type / Scope:** Kotlin JNI Wrapper & Render Worker
- **Proposed Changes:**
  - Define `interface SubtitleSurfaceSink { fun presentBitmapOnWorker(bitmap: Bitmap); fun clearOnWorker() }`.
  - Expose `public val workerHandler: Handler` and `public fun setSurfaceSink(sink: SubtitleSurfaceSink?)`.
  - Check `nativeGetAbiVersion() == EXPECTED_ABI_VERSION` synchronously inside `Companion.isAvailable()` (catching `UnsatisfiedLinkError`, caching boolean).
  - Remove Kotlin's `/system/fonts/*` loop; track worker-owned `lastRenderedTimeMs` + `hasRenderedOnce`; switch `renderFrame` and static re-blit (`setSurfaceSink`, `resize`, `replaceEpisodeFonts`) to `nativeRenderToBitmap(..., forceRedraw = ...)`; peek `fallbackBitmapPool` and advance `fallbackPoolIndex` only when `nativeRenderToBitmap` returns non-null with `hasContent == true`.
  - Add `replaceEpisodeFonts(fontEpoch: Long, fonts: List<Pair<String, ByteArray>>, defaultFamily: String, languageTag: String)` executing on `"libass-renderer"`, plus `loadedFontCount: Int` and `runtimeSummary(): String`.

##### 8. `player/core/src/main/java/dev/jdtech/jellyfin/player/core/subtitles/LibassTextRenderer.kt` (Create; delete `player/xr/.../LibassTextRenderer.kt` & `player/beam/.../LibassTextRenderer.kt`)
- **Type / Scope:** Media3 Custom Text Renderer
- **Proposed Changes:**
  - Relocate `:player:xr`'s `LibassTextRenderer` (`BUFFER_REPLACEMENT_MODE_DIRECT`, streaming full-file ASS loading, karaoke/ASS normalization).
  - Add `data class SubtitleStyleConfig(val srtFontSize: Int = 52, val textColor: Int = Color.WHITE, val backgroundColor: Int = 0x80000000.toInt())` and `toAssColor(androidColor: Int)` with inverted alpha (`assAlpha = 255 - ((color ushr 24) and 0xFF)` formatted `&H%02X%02X%02X%02X`).
  - Remove sticky `fontsLoaded` and blocking `fontLoader`; add `onTrackLocaleChanged: (defaultFamily: String, languageTag: String) -> Unit` and `sawMedia3Cues: Boolean`.
  - Correlate `mediaPeriodId` to `window.mediaItem.mediaId` via `getTimeline().getPeriodByUid(...)` so pre-buffered Episode N+1 defers `setTrackData()` until active (preventing overwrite of Episode N's outro `ASS_Track`).

##### 9. `player/core/src/main/java/dev/jdtech/jellyfin/player/core/subtitles/LibassSubtitleHelper.kt` & `SubtitleRendererFactory.kt` (Create; delete `player/xr/.../LibassSubtitleHelper.kt` & `player/beam/.../LibassSubtitleHelper.kt`)
- **Type / Scope:** Track Helper & Composable Renderer Factory
- **Proposed Changes:**
  - `LibassSubtitleHelper.shouldUseLibass(player: Player, genres: List<String> = emptyList(), preference: String = "auto"): Boolean` inspecting `selectedTextGroups.any` and returning `false` when `preference == "never"`.
  - `SubtitleRendererFactory`: computes synchronous `libassEnabled = (usagePref != "never") && LibassRenderer.isAvailable()`, exposes `parseSubtitlesDuringExtraction = !libassEnabled`, and provides `installTextRenderers(context, output, outputLooper, extensionRendererMode, out, libassRenderer, usagePref, styleConfig, subtitleOffsetMsProvider, onTrackLocaleChanged, onSubtitleText)` plus a case-insensitive `parseJellyfinVideoUrl(url: String): JellyfinVideoUrlRef?` helper shared by both FCast hosts.

##### 10. `player/core/src/main/java/dev/jdtech/jellyfin/player/core/FallbackTextRenderer.kt` & `player/core/src/main/java/dev/jdtech/jellyfin/player/core/external/ExternalStreamMediaPreparer.kt` (Modify)
- **Type / Scope:** Core Fallback Renderer & FCast Media Preparer
- **Proposed Changes:**
  - `FallbackTextRenderer`: add `excludeLibassFormats: Boolean = true`; when `false`, delegate raw `TEXT_SSA`, `APPLICATION_SUBRIP`, and `TEXT_VTT` to Media3's `TextRenderer`.
  - `ExternalStreamMediaPreparer`: accept `parseSubtitlesDuringExtraction: Boolean` from `SubtitleRendererFactory` instead of hardcoding `false` in FCast callers.

##### 11. `player/beam/src/main/java/dev/jdtech/jellyfin/player/beam/BeamPlayerActivity.kt` & `player/beam/build.gradle.kts` (Modify)
- **Type / Scope:** Phone/Beam Player & Stale Comment Cleanup
- **Proposed Changes:** Migrate onto `SubtitleRendererFactory` + `AssFontCoordinator` (deleting duplicated `loadLibassFonts`/`fontsDeferred`); call `libassRenderer?.destroy()` in `applyIntent` before recreating on `onNewIntent`; pass `SubtitleStyleConfig` and `subtitleEngineSummaryOverride`; update stale `:player:xr` `jniLibs` comments in `player/beam/build.gradle.kts`.

##### 12. `player/tv/src/main/java/dev/jdtech/jellyfin/player/tv/TvPlayerActivity.kt` (Modify)
- **Type / Scope:** Android TV Player Activity
- **Proposed Changes:** Switch imports to `dev.jdtech.jellyfin.player.core.subtitles.*`; wire `SubtitleRendererFactory` + `AssFontCoordinator` (using `viewModel.repository` and `32 MB` TV cache cap); pass `parseSubtitlesDuringExtraction = !libassEnabled` and `SubtitleStyleConfig`; replace one-shot `LaunchedEffect(player.currentTracks)` with a dedicated `DisposableEffect(player, libassUsagePref)` `Player.Listener` seeding from `player.currentTracks` and updating `useLibass` on `onTracksChanged` across both Split-A/V and normal playback; pass `subtitleEngineSummaryOverride`.

##### 13. `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/XrFCastInboundPlayerActivity.kt`, `XrFCastInboundPlayerScreen.kt`, & `app/unified/src/main/java/dev/spatialfin/fcast/FCastInboundPlayerActivity.kt` (Modify)
- **Type / Scope:** XR & Flat FCast Receiver Players
- **Proposed Changes:** Update `LibassRenderer` imports (including `XrFCastInboundPlayerScreen.kt`); replace duplicated font preloaders and regexes with `SubtitleRendererFactory.parseJellyfinVideoUrl` + `AssFontCoordinator` (clearing/replacing episode fonts on `onNewIntent` and deduping `sideloadJellyfinSubtitlesAsync` re-prepares); pass `parseSubtitlesDuringExtraction = !libassEnabled` into `ExternalStreamMediaPreparer`; honor `libassSubtitleUsage`, subtitle size, and `libassRenderer.resize()` on `onVideoSizeChanged` in flat `FCastInboundPlayerActivity`.

##### 14. `app/unified/src/main/java/dev/spatialfin/presentation/settings/components/SubtitlePreviewCard.kt`, `core/ui/src/main/java/dev/jdtech/jellyfin/presentation/settings/SettingsPreviewSeams.kt`, & `app/unified/build.gradle.kts` (Modify)
- **Type / Scope:** Settings Preview UI & Stale Comment Cleanup
- **Proposed Changes:** Update `SubtitlePreviewCard.kt` to import `dev.jdtech.jellyfin.player.core.subtitles.LibassRenderer` and format `buildSampleAss` colors via `SubtitleStyleConfig.toAssColor`; update KDoc comment in `SettingsPreviewSeams.kt`; update stale `:player:xr` `jniLibs` comment in `app/unified/build.gradle.kts`.

##### 15. `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/XrPlayerActivity.kt`, `LibassRendererState.kt`, & `PlayerGeometry.kt` (Modify)
- **Type / Scope:** XR Player Unification & Equirectangular Buffer Sizing
- **Proposed Changes:** Migrate `XrPlayerActivity` onto `SubtitleRendererFactory` + `AssFontCoordinator` (removing `fontsDeferred`, `startFontsPreloadIfEligible`, `loadLibassFonts`, `isFontAttachment`); remove `stereoPlayback` and `immersiveProjection` exclusions in `XrPlayerActivity` and `LibassRendererState` so `libass` stays active across 2D ↔ 3D ↔ 180°/360°; update `resolveSubtitleBufferSize()` in `PlayerGeometry.kt` to return fixed `1920×1080` (`16:9`) when `immersiveProjection == true`.

---

#### Phase 3 — Zero-Blocking Per-Episode Jellyfin Font Pipeline & Flat Atomic Cache

##### 16. `data/src/main/java/dev/jdtech/jellyfin/models/SpatialFinMediaAttachment.kt`, `player/core/src/main/java/dev/jdtech/jellyfin/player/core/domain/models/PlayerItem.kt`, & `player/local/src/main/java/dev/jdtech/jellyfin/player/local/domain/PlaylistManager.kt` (Modify)
- **Type / Scope:** Shared Attachment Model & Playlist Propagation
- **Proposed Changes:** Add `@Parcelize : Parcelable` to `SpatialFinMediaAttachment` in `:data`; add `val mediaAttachments: List<SpatialFinMediaAttachment> = emptyList()` to `PlayerItem`; copy winning `SpatialFinSource.mediaAttachments` onto `PlayerItem` inside `PlaylistManager.toPlayerItem()`.

##### 17. `player/local/src/main/java/dev/jdtech/jellyfin/player/local/presentation/PlayerViewModel.kt` (Modify)
- **Type / Scope:** Active & Next-Episode Font Trigger State
- **Proposed Changes:** Expose `val currentPlayerItemFlow: StateFlow<PlayerItem?>` updated across all five init methods (`initializePlayer`, `initializeLocalPlayer`, `initializeUriPlayer`, `initializeNetworkPlayer`, `initializePlayerForUniversal`) and `onMediaItemTransition()` (alongside existing `uiState.nextEpisode: PlayerItem?`), and reuse `item.mediaStreams` where already populated to avoid redundant `getMediaSources` RPCs on transition.

##### 18. `player/core/src/main/java/dev/jdtech/jellyfin/player/core/subtitles/AssFontFilter.kt`, `AssFontDiskCache.kt`, & `AssFontCoordinator.kt` (Create)
- **Type / Scope:** Font Validation, Flat Crash-Safe Disk Cache, & Zero-Blocking Coordinator
- **Proposed Changes:**
  - `AssFontFilter`: canonical `isFontAttachment(fileName, mimeType, codec)` (`.ttf`, `.otf`, `.ttc`, `.otc` + font MIME/codecs) and `isValidFontMagic(bytes)` (`00010000`, `OTTO`, `ttcf`, `true`).
  - `AssFontDiskCache(cacheDir: File, maxBytes: Long)`: flat directory `cacheDir/ass_fonts/<sha256(serverId|mediaSourceId|index)>.font` for unencrypted remote Jellyfin HTTP attachments only (`32 MB` TV via `FEATURE_LEANBACK`, `128 MB` otherwise); atomic `<hash>.<pid>.<tid>.tmp` → `renameTo()`, `setLastModified(now)` on hit, oldest-`mtime` + stale `.tmp` (>5 min) eviction, `Companion.clearAll(cacheDir: File)`.
  - `AssFontCoordinator`: sealed `AssFontSourceSpec` (`JellyfinAttachments(serverId, itemId, mediaSourceId, attachments)`, `DataSourceMkv(uri, isEncryptedOrUsb)`, `None`); `prefetch(spec)` warms `nextEpisode` on `Dispatchers.IO`; `activate(spec)` increments monotonic `fontEpoch`, skips reload if `sourceKey` matches active item, fetches up to 4 Jellyfin fonts concurrently (`Semaphore(4)`, `6 s`/font timeout, `16 MB`/font, `64 MB`/item, `64` files, magic check), and posts `replaceEpisodeFonts(fontEpoch, fonts, defaultFamily, languageTag)` onto `LibassRenderer` with `0 ms` playback/render blocking. Exposes `setActiveTrackLocale(defaultFamily, languageTag)` and `clearSensitiveMemory()` (invoked on `onStop` and App Lock lock transitions). Emits one structured per-item summary log.

##### 19. `core/src/main/java/dev/jdtech/jellyfin/session/SessionActivationCoordinator.kt` & `core/src/main/java/dev/jdtech/jellyfin/di/SessionModule.kt` (Modify)
- **Type / Scope:** Sign-Out & App Lock Cache Wipe
- **Proposed Changes:** Call `AssFontDiskCache.clearAll(context.cacheDir)` inside `SessionActivationCoordinator.clearLocalSessionCaches(...)` and `SessionModule.providePreWipeHook(...)`, sequenced after `XrPlayerSessionCoordinator` force-closes `:xrplayer`.

---

#### Phase 4 — Runtime Stats, `:xrplayer` IPC Log Forwarding, & CI Enforcement

##### 20. `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/SpatialPlayerScreen.kt` (Modify) & `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/PlaybackStatsOverlay.kt` (Modify)
- **Type / Scope:** Authoritative Runtime Subtitle Stats
- **Proposed Changes:** Pass runtime `subtitleEngineSummaryOverride` (combining `LibassRenderer.runtimeSummary()`, active XR surface/fallback sink, and `sawMedia3Cues` warning) into `rememberPlaybackStatsSnapshot` / `PlaybackStatsCollector.buildSnapshot` across XR, Beam, and TV.

##### 21. `:xrplayer` IPC Log Forwarding (`XrPlayerSessionClient` / `XrPlayerSessionCoordinator` / `XrPlayerActivity.kt` / `XrFCastInboundPlayerActivity.kt`) (Modify)
- **Type / Scope:** Single-Sink Multi-Process Diagnostics
- **Proposed Changes:** Add `loggingEnabled: Boolean` to `RegisterSessionResult.Registered` and an allowlisted `forwardDiagnosticsLine(priority: Int, tag: String, message: String)` IPC message on `XrPlayerSessionClient` / `XrPlayerSessionCoordinator`. Plant a bounded 64-entry pre-bind `Timber.Tree` in `:xrplayer` forwarding `WARN`/`ERROR` and subtitle/font summary lines into `:main`'s `Timber` (feeding `LogFileTree` and `CompanionLogUploader` with zero MediaStore `IS_PENDING` files).

##### 22. `:player:xr` Lint Cleanup (11 Audited Files) & `player/xr/build.gradle.kts` (Modify)
- **Type / Scope:** Static Analysis Hygiene
- **Proposed Changes:** Add `lint { abortOnError = true; warningsAsErrors = false }` to `player/xr/build.gradle.kts`. Replace bare `@OptIn` with `import androidx.annotation.OptIn` and add commented `@SuppressLint("RestrictedApi")` on intentional AndroidX XR 1.0.0 APIs across the exact 11 files currently reporting lint errors:
  - `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/XrSurfaceColorMetadata.kt`
  - `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/XrFCastInboundPlayerActivity.kt`
  - `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/SpatialPlayerScreen.kt`
  - `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/CurvedSurfaceMeshBuilder.kt`
  - `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/XrSubtitleSurfaceController.kt`
  - `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/XrFCastInboundPlayerScreen.kt`
  - `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/PlayerTrackUtils.kt`
  - `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/LibassRendererState.kt`
  - `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/XrPlayerActivity.kt`
  - `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/PlaybackStatsOverlay.kt`
  - `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/MultitaskPlayerActivity.kt`

##### 23. `.github/workflows/ci.yml`, `.github/scripts/check-deprecations.sh`, & Stability Baselines (Modify)
- **Type / Scope:** CI Gates & Compose Stability
- **Proposed Changes:**
  - In `.github/workflows/ci.yml`, run `:player:core:lintDebug` and `:player:xr:lintDebug` alongside `:app:unified:lintLibreDebug` via `bash .github/scripts/run-gradle-with-retry.sh`, and add a step running `bash .github/scripts/verify-libass-jni.sh`.
  - Add `:player:core:compileDebugKotlin` to `.github/scripts/check-deprecations.sh`.
  - Refresh Compose stability baselines across `player/xr/stability/*.stability`, `player/beam/stability/*.stability`, `player/tv/stability/*.stability`, `app/unified/stability/unified-libreDebug.stability`, and `app/unified/stability/unified-tvDebug.stability`.

---

#### Phase 5 — Post-Gate-0 XR Stereo 3D Depth, 180°/360° VR Lazy-Follow, Local MKV Extraction, Tests & Docs

##### 24. `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/StereoSubtitleDepthPolicy.kt` (Create)
- **Type / Scope:** Pure XR Stereo Depth Math Policy
- **Proposed Changes:** Pure policy mapping level `0..5` (`0.00°..1.00°`) + `(videoDepthMeters, videoScale, quadWidthMeters, isCurved, curveRadiusMeters, wallPinActive)` to `StereoDepthPlacement(standoffMeters, compensatedScale, clamped)` with `effectiveUiDepth = min(UI_DEPTH_METERS, videoDepth * 0.85f)`, sagitta-aware edge clearance, `maxStandoff = (...).coerceAtLeast(baseStandoff)`, and curved inset subtraction (`(standoff - 0.025f).coerceAtLeast(0f)`).

##### 25. `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/ImmersiveLazyFollowController.kt` (Create)
- **Type / Scope:** XR 180°/360° Subtitle Follow State Machine & Runner
- **Proposed Changes:** Pure state machine (`LOCKED` ↔ `FOLLOWING`) implementing `±24°` dead zone, `< 4°` settle, exponential yaw interpolation (`dt` clamped `[0f, 0.1f]`, capped `120°/s`), `-11°` pitch (`±35°` reclined capture on manual recenter), `VR_SUBTITLE_DEPTH_METERS = 2.5f`, `±55°` VR180 clamp, `>= 300 ms` continuous silence debounce for cue-gap snap (suppressed in `Fixed Forward`), invalid `Pose.Identity` headset-removal freeze, and `Follow View / Fixed Forward` toggle. Reuses `PlayerGeometry.kt` head-tracking helpers with live `headPos` 6DoF translation and zero Compose recompositions.

##### 26. `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/SubtitleSurfacePresenter.kt`, `XrSurfaceCueRenderer.kt`, `XrSubtitleSurfaceController.kt`, `XrSubtitleHost.kt`, `PlayerTrackUtils.kt`, `CurvedSurfaceMeshBuilder.kt`, `PlayerDialogs.kt`, & `SpatialPlayerScreen.kt` (Modify)
- **Type / Scope:** XR Subtitle Surface Pipeline & HUD Controls
- **Proposed Changes:**
  - Implement `SubtitleSurfaceSink` on `SubtitleSurfacePresenter` (bitmap-only).
  - Add `presentSamplePreviewCue(text: String)` (3 s auto-clear, cancelled on active cue or dismiss) and `hasActiveCues: Boolean` on `XrSurfaceCueRenderer`.
  - Retain `StereoDepthPlacement` inside `XrSubtitleSurfaceController` so `VideoStageRig.applyPoseAndScale` / `applyScaleOnly` preserve 3D depth across the 100 ms mirror loop.
  - Remove subtitle pose writes from `VideoStageRig.applyImmersivePoses` and `XrSubtitleHost.kt:166` while `immersiveProjection == true`, making `ImmersiveLazyFollowController` sole subtitle pose writer (`2.09 m × 1.18 m` curved `CustomMesh` arc → flat `Quad` → `SpatialPanel` cascade per Gate 0.3).
  - In `PlayerDialogs.kt` (`TrackSelectionDialogContent`, `trackType == C.TRACK_TYPE_TEXT`, scrollable container), render Stereo 3D Depth slider + `Reset` only when `currentStereoMode != "mono" && !immersiveProjection` and `Follow View / Fixed Forward` + `Recenter Subtitles` only when `immersiveProjection == true`; wire session-ephemeral state in `SpatialPlayerScreen.kt`.

##### 27. `player/core/src/main/java/dev/jdtech/jellyfin/player/core/subtitles/MatroskaAttachmentExtractor.kt` (Create)
- **Type / Scope:** Media3 `DefaultEbmlReader`-Backed Local MKV Font Extractor
- **Proposed Changes:** Uses `androidx.media3.extractor.mkv.DefaultEbmlReader` / `EbmlProcessor` over `EncryptedLocalDataSourceFactory` (gated on `ephemeralDekReady` in `:xrplayer`, memory-only, never disk-cached, skipped on remote FCast HTTP URLs). Supports unknown-size `Segment`, pre-Cluster `Attachments`, up to 2 chained `SeekHead` hops (`SeekPosition` relative to Segment data start, cycle detection), and `FileData`-before-`FileName` ordering. Returns empty `ExtractionResult` with `abortReason` on `C.LENGTH_UNSET` / non-seekable streams and enforces caps (`64 KB` SeekHead, `16 MB`/font, `64 MB`/item, `64` files, `2,500 ms` deadline, max 1 connection).

##### 28. Unit Tests (Create / Modify / Delete)
- **Type / Scope:** JVM & Host-C Regression Tests
- **Proposed Changes:**
  - `player/core/src/test/java/dev/jdtech/jellyfin/player/core/subtitles/LibassTextRendererTest.kt` (Move/extend; delete `player/xr/src/test/java/dev/jdtech/jellyfin/player/xr/LibassTextRendererTest.kt`): test `toAssColor` alpha inversion, `SubtitleStyleConfig`, `sawMedia3Cues`, deferred pre-buffered period `setTrackData`.
  - `player/core/src/test/java/dev/jdtech/jellyfin/player/core/subtitles/LibassSubtitleHelperTest.kt` (Create): test `selectedTextGroups.any` (unselected ASS + selected PGS → `false`) and `preference == "never"` → `false`.
  - `player/core/src/test/java/dev/jdtech/jellyfin/player/core/subtitles/AssFontFilterTest.kt` (Create): `.ttf/.otf/.ttc/.otc`, MIME/codec rules, magic-header checks.
  - `player/core/src/test/java/dev/jdtech/jellyfin/player/core/subtitles/AssFontDiskCacheTest.kt` (Create): flat key isolation for subsetted fonts, atomic rename, `mtime` LRU eviction at `32 MB` TV vs. `128 MB` XR cap, stale `.tmp` sweep, `clearAll`.
  - `player/core/src/test/java/dev/jdtech/jellyfin/player/core/subtitles/AssFontCoordinatorTest.kt` (Create): `0 ms` non-blocking contract, `fontEpoch` stale drop, `nextEpisode` prefetch hit, `Semaphore(4)` concurrency cap, `sourceKey` dedup, memory-only clear on App Lock / `onStop`.
  - `player/core/src/test/java/dev/jdtech/jellyfin/player/core/subtitles/MatroskaAttachmentExtractorTest.kt` (Create): synthetic MKV fixtures via fake Media3 `DataSource` (pre-Cluster `Attachments`, 2-hop chained `SeekHead` relative to Segment start, unknown-size `Segment`, cyclic `SeekHead`, `FileData`-before-`FileName` cover-art skip, byte/count caps, `C.LENGTH_UNSET` bailout).
  - `player/xr/src/test/java/dev/jdtech/jellyfin/player/xr/StereoSubtitleDepthPolicyTest.kt` (Create): disparity formula, perspective scale compensation, `DEEP` curved sagitta clearance, wall-pin `videoDepth <= 2.15 m` clamp precedence (`standoff >= baseStandoff`), curved inset subtraction.
  - `player/xr/src/test/java/dev/jdtech/jellyfin/player/xr/ImmersiveLazyFollowControllerTest.kt` (Create): `±24°` dead zone, `< 4°` settle, exponential damping + `120°/s` cap, `±55°` VR180 clamp, `>= 300 ms` silence debounce (suppressed in `Fixed Forward`), `Pose.Identity` headset-removal freeze, separate subtitle recenter.
  - Update existing tests: `LibassRendererStateTest.kt` (2D ↔ 3D ↔ 180°/360° `libass` parity), `PlayerGeometryTest.kt` (`1920×1080` equirectangular buffer sizing), `SubtitleSurfacePresenterTest.kt` (`SubtitleSurfaceSink`), `XrSubtitleSurfaceControllerTest.kt` (`StereoDepthPlacement` retention across mirror loop), `XrSurfaceCueRendererTest.kt` (3 s sample cue auto-clear), and `PlaybackStatsCollectorTest.kt` (`subtitleEngineSummaryOverride`).

##### 29. Documentation Updates (Modify)
- **Type / Scope:** Engineering & User Documentation
- **Proposed Changes:**
  - `docs/designs/xr-subtitle-surface-colocation.md`: Record Gate 0 & final Galaxy XR verification results, link this design, and update status to `Verified`.
  - `GEMINI.md`: Update subtitle module location (`:player:core`), `player/core/build_native.sh`, `verify-libass-jni.sh`, and `:xrplayer` IPC log forwarding.
  - `site/pages/guides/xr-cinema-voice.html`: Document Stereo 3D subtitle depth, 180°/360° lazy-follow / fixed subtitles, and cross-device embedded ASS font support (XR, Beam, TV, local MKVs); verify via `node site/build.mjs && node site/verify.mjs`.

---

### Verification Plan

- **Phase 0 (Gate 0) Galaxy XR Hardware Probe (`SM_I610`):**
  - Pre-fix red/blue ASS track: confirm live R/B inversion before Phase 1 rebuild; post-fix confirm pure red (`#FF0000`) renders red and pure blue (`#0000FF`) renders blue.
  - `SuperSampling`: select `PENTAGON` if text edges show zero alpha fringing; otherwise set `NONE`.
  - `setEnabled(false)` drain & blit timing: hiding/showing subtitles produces zero stale frames and zero `BufferQueue` stalls; record `p50`/`p95` `lockCanvas` duration (target `p95 <= 8 ms`; reopen `ANativeWindow_lock` only if `> 16.6 ms`).
  - Curved & spherical sorting: verify curved identical-origin sort across all presets; select `CustomMesh` VR arc if it sorts in front of `Sphere`/`Hemisphere`, else flat `Quad`, else `SpatialPanel`.
  - `ass_set_fonts_dir`: verify under `ASS_FONTPROVIDER_NONE`; if unsupported without heap copy, lock `AFontMatcher`.
- **Native ABI, Alignment, & Host-C Color Verification:**
  - `bash player/core/build_native.sh "$ANDROID_NDK_HOME"`
  - `bash .github/scripts/verify-libass-jni.sh` (verifies old `player/xr/.../libass_jni.so` deletion, `nm -D` symbol parity, `readelf -l` `0x4000` 16 KB alignment on `arm64-v8a` and `armeabi-v7a`, and executes `ass_rgba_blend_test.c`).
- **Compilation, Release Bundles, & R8 Symbol Retention:**
  - `./gradlew :player:core:assembleDebug :player:xr:assembleDebug :player:beam:assembleDebug :player:tv:assembleDebug :app:unified:assembleLibreDebug :app:unified:assembleTvDebug`
  - `bash .github/scripts/release-bundles.sh` (exits `0`, passes website build/verify, and builds signed AABs).
  - Verify R8 symbol retention: inspect `app/unified/build/outputs/mapping/libreRelease/mapping.txt` (or `apkanalyzer dex packages`) to confirm `dev.jdtech.jellyfin.player.core.subtitles.LibassRenderer` and every `native*` method retain unobfuscated names.
- **Unit Tests:**
  - `./gradlew :player:core:testDebugUnitTest :player:local:testDebugUnitTest :core:testLibreDebugUnitTest :player:xr:testDebugUnitTest :player:beam:testDebugUnitTest :player:tv:testDebugUnitTest :app:unified:testLibreDebugUnitTest`
- **Lint, Stability, & Deprecations:**
  - `./gradlew :player:core:lintDebug :player:xr:lintDebug :app:unified:lintLibreDebug`
  - `./gradlew :player:xr:debugStabilityCheck :player:beam:debugStabilityCheck :player:tv:debugStabilityCheck :app:unified:libreDebugStabilityCheck :app:unified:tvDebugStabilityCheck`
  - `bash .github/scripts/check-deprecations.sh`
- **On-Device E2E Verification Matrix (Observable Pass Conditions):**
  - **Galaxy XR (`SM_I610`) — Colored ASS & Curved/Wall Cinema:** Pure-red/blue ASS signs render true colors; `SUBTLE`/`CINEMA`/`DEEP` presets curve subtitles without clipping; wall-pinned screen keeps subtitles in front without z-fighting or wall occlusion.
  - **Galaxy XR — Episode 1 → Episode 2 Auto-Play (Subsetted Fonts):** Episode 1 credits keep Episode 1 fonts until transition; Episode 2 renders in Episode 2's subsetted fonts within `< 15 ms` on cache hit with `0` playback stall.
  - **Galaxy XR — Encrypted Download / USB / SMB / "Open With" MKV (Phase 5C):** Embedded fonts load from each transport; `cacheDir/ass_fonts` contains `0` files from local/encrypted/USB sources; non-seekable `content://` starts playback without blocking.
  - **Galaxy XR — Stereo 3D HSBS/HTAB & 2D ↔ 3D Toggle (Phase 5A):** Subtitles stay visible across 2D ↔ 3D switches; depth shifts monotonically across levels `0..5` and holds across 100 ms mirror ticks without crossing `uiRoot` on `DEEP` curve; dragging with no active cue shows a 3 s sample cue; next movie resets to `0`.
  - **Galaxy XR — 180°/360° VR Lazy-Follow (Phase 5B):** Text renders `16:9` (no `2:1` stretch), stays locked within `±24°`, settles `< 4°`, snaps only after `>= 300 ms` silence (suppressed in `Fixed Forward`), clamps at `±55°` in VR180, and `Recenter Subtitles` moves only captions.
  - **Galaxy XR — Release Diagnostics (Phase 4):** With logging enabled, Companion logs and exported `:main` logs include forwarded `[xrplayer]` subtitle/font summary lines with zero stuck MediaStore `IS_PENDING` files.
  - **Phone/Beam & Android TV:** Colored ASS renders true colors with embedded fonts on TV (`parseSubtitlesDuringExtraction = false` active), switching to PGS drops `useLibass`, SRT text/background colors render with inverted alpha, and `BeamPlayerActivity` `onNewIntent` logs prior `LibassRenderer.destroy()` with at most one `libass-renderer` thread active.

---

<!-- Provenance: Indicates structural drafting & Goldfish review remediation via EGM. -->

*Drafted with EGM*
