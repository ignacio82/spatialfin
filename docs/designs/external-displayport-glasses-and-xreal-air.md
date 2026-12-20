# External DisplayPort Glasses & XREAL Air Integration for SpatialFin

*   **Author:** ignacio
*   **Status:** Proposed
*   **Date:** 2026-12-19

--------------------------------------------------------------------------------

## Overview

SpatialFin plays Jellyfin, local, network, and plugin media on phones, tablets, Android TV, and Android XR headsets. On non-XREAL Android phones connected to USB-C DisplayPort AR glasses (such as Pixel 11 Pro Fold paired with XREAL Air 2 Pro, or generic DisplayPort glasses like Rokid, Viture, and XREAL One), `BeamPlayerActivity` (`:player:beam`) currently projects raw video and `libass` subtitles onto the glasses via `android.app.Presentation` while holding playback controls on the phone screen.

This design updates phone-to-glasses playback across four incremental phases without altering existing behavior on XREAL Beam Pro (`context.deviceCapabilities().isNativeGlassesDevice == true`), Android XR (`:player:xr`), or Android TV (`:player:tv`), while upgrading generic USB-C DisplayPort glasses and monitors with zero USB permissions:

1.  **Phase 1 — Universal DisplayPort Glasses Foundation (no new Gradle modules, no USB permissions, no custom OpenGL):** Decouple `:player:tv` from `:player:beam`, decompose `BeamPlayerActivity`, fix foldable external-display selection and `Presentation` lifecycle bugs, replace the lit phone placeholder with an OLED-blackout touchpad and Pocket Lock, project non-interactive HUD overlays onto the glasses, enable portrait browsing and `"Video: Glasses / Phone"` switching, add zero-copy `75%–100%` 2D virtual screen scaling, and retain per-route local lip-sync offsets independently from Split-A/V Theater Audio.
2.  **Phase 2 — Opt-In XREAL Air USB HID Control Plane (`:glasses`):** Add a zero-UI USB HID driver module gated by an Air-family PID allowlist and an opt-in runtime USB permission flow (protected from App Lock), delivering automatic Air 2 Pro electrochromic cinema dimming, OLED brightness and lens tint controls (UI and voice), and opt-in wear-sensor pause-only.
3.  **Phase 3 — 3D Stereo Pipeline & Gated Hot-Plug Detect (HPD) Mode Switching:** Plumb 3D metadata into `:player:beam`, render passive `3840x1080` Full Side-by-Side (Full-SBS) video, dual-eye negative-parallax subtitles, and duplicated HUDs with explicit 2D fallbacks where hardware decode or 3D display modes are unavailable, and gate DisplayPort mode switching (`72 Hz`, `120 Hz`, `3840x1080`) behind out-of-band Settings probing with automatic rollback.
4.  **Phase 4 — Experimental 1000 Hz IMU 3DoF Virtual Cinema (`:glasses:render`):** Add an isolated OpenGL ES 3.0 compositor activated only for curved screens or 1000 Hz 6-axis IMU 3DoF (`Smooth Follow`, `Body Anchor`, yaw recenter), paced directly by the external `Presentation` `SurfaceView` swapchain so internal Pixel LTPO idle drops cannot stall glasses frame pacing.

### Key Terms & System Context

*   **`:player:beam` vs. XREAL Beam Pro:** SpatialFin's phone and external-glasses player module is named `:player:beam` (`BeamPlayerActivity`). XREAL Beam Pro is an Android handset whose built-in OS renders directly onto attached glasses as the primary display (`context.deviceCapabilities().isNativeGlassesDevice == true`), so Beam Pro bypasses `Presentation`, OLED blackout, and USB HID paths.
*   **`:app:unified` Flavors (`libre`, `tv`, `staging`):** SpatialFin ships a single multi-form-factor application module (`:app:unified`) branching at runtime on `DeviceClass`. Its `libre` and `tv` flavors both compile `:player:beam` and `:shell:beam` (`tv` overrides `leanbackRequired` and version suffixes), while `staging` is the R8-minified release-like build type used to verify obfuscation.
*   **`:xrplayer` & `XR_PLAYER_PREF_KEYS`:** Android XR playback runs in a separate `:xrplayer` Android process that replicates an exact 15-key preference allowlist (`AppPreferences.XR_PLAYER_PREF_KEYS`). `ArchitectureGuardsTest` enforces that `:player:local` never writes non-allowlisted preferences without main-process guards.
*   **`SessionActivationCoordinator`:** SpatialFin's main-process account and server-session owner in `:core`. `ArchitectureGuardsTest` scans listed modules to ensure non-auth code never mutates session state directly; Jellyfin logout clears only server and account keys, leaving device-local keys in `sharedPreferences` intact.
*   **`PlayerLaunchBreadcrumbs`:** A `:core` crash-breadcrumb file (`markPending(context, phase)` / `clear(context)`) inspected by `UnifiedApplication` on relaunch to log warnings if an immersive player launch terminated abnormally within 10 minutes.
*   **`Universal` vertical swipe:** An existing `BeamPlayerActivity` playlist gesture that swipes vertically to jump between items in a universal media queue.
*   **`nyan` / `xreal-pixel-patches`:** Community-patched XREAL Air 2 / Air 2 Pro MCU firmware (`09.1.00.180_20240507`) that disables HDCP 2.2 stalls on Pixel Synopsys `dwc_dptx` hosts; it advertises a non-native `1280x720@60` mode alongside `1920x1080@60` that wraps vertically if selected.
*   **Split-A/V Theater Audio (`SplitAvTheaterBridge`, `T_play` launch barrier, `32 ms` ready fallback):** SpatialFin's networked home-theater feature (`spatialfin-avr` / `SendspinAvrSplitAvEngine`) that disables ExoPlayer's local audio track and streams synchronized audio to a room AVR calibrated via `AppPreferences.theaterClientDisplayOffsetMs`. `SplitAvTheaterBridge` exposes live `TheaterSessionSnapshot` state (`IDLE`, `CONNECTING`, `PLAYING`, `RECOVERING`, `RECOVERY_PROMPT`, `FOLDED_BACK_LOCAL`). During playback startup, `PlayerSplitAvAdapter` holds the `T_play` synchronized launch barrier until video reaches first-frame ready (with a `32 ms` fallback timer if the first-frame callback is missed) so AVR audio does not start ahead of a display mode switch.
*   **SyncPlay & Companion Hub:** SyncPlay is Jellyfin's synchronized multi-user group playback mode; Companion Hub (`CompanionLogUploader`, `CompanionPreferenceSync`) syncs allowlisted preferences and aggregates `Timber` logs to an optional self-hosted companion service.

--------------------------------------------------------------------------------

## The Problem

Using SpatialFin on a modern phone such as Pixel 11 Pro Fold (`yogi`, Android 17, Synopsys `dwc_dptx`) with USB-C DisplayPort glasses exposes both software usability gaps and verified hardware/OS failure modes:

1.  **Phone-side ergonomic friction and battery waste during playback:** While projecting to glasses, `BeamPlayerActivity` holds the phone screen awake at normal brightness showing `"Playing on External Display"`, enables automatic Picture-in-Picture (`setAutoEnterEnabled(true)`), and leaves Predictive Back active. The lit screen causes glare in dark rooms, accidental pocket touches trigger playback changes or PiP, and the controls auto-hide timer neither resets on interaction (its `LaunchedEffect` key does not change when `resetAutoHide` runs) nor pauses while dialogs are open.
2.  **Blind spots inside the glasses:** Buffering spinners, seek timestamps, pause metadata (`PlayerPauseOverlay`), voice transcripts (`VoiceOrbOverlay`), Stats for Nerds (`PlaybackStatsOverlay`), and playback error states appear only on the phone. Wearing darkened glasses forces users to peek under the lenses to see buffering, scrub timestamps, or voice feedback.
3.  **Foldable and multi-display bugs:** `UnifiedMainActivity.applyPhoneOrientation()` locks the phone to landscape whenever any non-default display exists. Live ADB inspection on `yogi` proved that dual-display postures (`state(4)` / `state(5)`) expose an internal secondary screen with `displayId != DEFAULT_DISPLAY` (`dispId: 5`/`6`), which triggers the fallback in `pickExternalPresentationDisplay()`. In addition, `BeamPlayerActivity` omits `density` from `android:configChanges`, keys `Presentation`'s `DisposableEffect` on the mutable `Display` reference (tearing down `Presentation` on `onDisplayChanged`), never clears `externalPlayerView?.player = null` in `onDispose`, and duplicates `isNativeGlassesDevice()` locally instead of reading `:core`.
4.  **Lip-sync regressions across audio routes and Split-A/V:** Plugging in XREAL Air 2 Pro exposes wired `USB-Audio` (`~0 ms` delay), whereas Bluetooth earbuds and Split-A/V Theater rooms introduce distinct audio latencies. `PlayerViewModel` calls `AudioSubtitleSyncController.reset()` on every item load and episode transition, erasing manual audio offsets, while Split-A/V disables local `C.TRACK_TYPE_AUDIO` and manages timing separately via `theaterClientDisplayOffsetMs` and `SendspinAvrSplitAvEngine`.
5.  **Unused XREAL Air hardware and host DisplayPort constraints:** SpatialFin does not access the Air 2 Pro's USB HID interfaces (`MI_04` control, `MI_03` 1000 Hz IMU), leaving electrochromic dimming, OLED brightness, wear detection, `72 Hz`/`120 Hz` modes, and 3DoF unused. Live testing on `yogi` with patched Air 2 Pro (`nyan Air 2 + xreal-pixel-patches`) identified four host/firmware constraints:
    *   HWC3 reports synthetic HDR capabilities (`supportedHdrTypes=[2, 3, 4]`, `1000 nits`, `isForceSdr false`) on the SDR Air 2 Pro panel, so `Display.getHdrCapabilities()` cannot identify SDR glasses.
    *   Patched `nyan` firmware exposes a non-native `1280x720@60` mode alongside `1920x1080@60` (detailed in Key Terms above).
    *   `yogi` rejects `3840x1080` Full-SBS (`3.76 s` HPD reconnect) as well as `72 Hz`, `90 Hz`, and `120 Hz` (`2.1–2.2 s` HPD reconnects) from the patched Air 2 Pro EDID, falling back to `1280x720@60` while changing both `displayId` and `uniqueId` (`3.76 s` exceeds `PlayerSplitAvAdapter`'s `2,500 ms` wait cap).
    *   `yogi` has no hardware multiview MV-HEVC or Dolby Vision video decoder (`c2.google.hevc.decoder` decodes single-layer HEVC only; `MultiviewDecoderProbe` confirmed `false`).
    *   On `yogi`, `c2.google.hevc.decoder` honors `KEY_COLOR_TRANSFER_REQUEST = COLOR_TRANSFER_SDR_VIDEO` in hardware for HLG (`→ SDR/BT.709`) but ignores it for HDR10 PQ (`→ PQ/BT.2020`).
6.  **Monolith and library-coupling hazard:** `BeamPlayerActivity.kt` is 3,779 lines, and `player/tv/build.gradle.kts:38` depends on `:player:beam` solely to transitively inherit `api(projects.player.xr)` (importing zero `player.beam` symbols). Leaving that edge intact would make the `:player:tv` library module transitively depend on `:glasses` and `:glasses:render` even though Android TV never invokes external-glasses paths.

--------------------------------------------------------------------------------

## Goals

### Phase 1 — Universal DisplayPort Glasses Baseline & Refactor

*   Replace `implementation(projects.player.beam)` with `implementation(projects.player.xr)` in `player/tv/build.gradle.kts`, decompose `BeamPlayerActivity.kt` into six sibling components, and fix the identified foldable/`Presentation` defects (`density` in `configChanges`, `externalPlayerView?.player = null`, `displayId`-stable effect keying, public-API `ExternalDisplaySelector` in `:core`, centralized `context.deviceCapabilities().isNativeGlassesDevice`, working `resetAutoHide` + unified modal guard).
*   Deliver an OLED-blackout gesture touchpad (`#000000`, `0.01f` brightness, guaranteed `BRIGHTNESS_OVERRIDE_NONE` restore, auto-PiP disabled while projecting, edge gesture exclusion, non-colliding gestures with Split-A/V volume routing) plus a burn-in-safe Pocket Lock (`BackHandler` interception, localized hold-target unlock).
*   Project non-interactive glasses-side HUD overlays wrapped in `StereoAwareHudContainer` (`6%` horizontal / `5%` vertical optical safe-zone padding, `showCloseButton = false` on `PlaybackStatsOverlay`).
*   Allow portrait phone browsing in Extended mode (with an optional `"Lock landscape when mirroring"` preference) and add an in-player `"Video: Glasses / Phone"` toggle distinct from Split-A/V's `"Play on Phone"` audio fold-back label.
*   Support zero-copy `75%–100%` 2D virtual screen scaling inside `Presentation` (zero EGL overhead) and pin `preferredDisplayModeId` `>= 1920x1080` on Air 2 (`0x0428`) and Air 2 Pro (`0x0432`).
*   Preserve local audio lip-sync offsets across episode transitions (`resetForNewItem()` gated to attached route-profile sessions so XR/TV keep existing reset semantics) keyed by four coarse local audio route classes (`USB_AUDIO`, `BLUETOOTH`, `WIRED_HEADSET`, `SPEAKER`) within existing `±5,000 ms` bounds, while leaving Split-A/V timing exclusively on `theaterClientDisplayOffsetMs`.

### Phase 2 — Opt-In XREAL Air USB HID Control Plane (`:glasses`)

*   Introduce `:glasses` (zero Compose, Media3, Jellyfin, `:core`, `:settings`, Hilt, or XR SDK dependencies; `android.hardware.usb.host` `required="false"`) providing `GlassesHardwareBridge` (`GlassesBridgeManager` delegating between `GenericDisplayPortBridge` and `XrealAirHidBridge`).
*   Gate XREAL Air HID on `appPreferences.isMainProcess && caps.isPhone && !caps.isNativeGlassesDevice`, `(VID 0x3318, PID 0x0424 | 0x0428 | 0x0432)`, and a bounded firmware handshake; request USB permission only via an opt-in runtime flow using `:settings`'s existing `SystemModalGraceHook` (zero manifest `USB_DEVICE_ATTACHED` filter, `AppLockObserver` teardown in `:player:beam`).
*   Add automatic Air 2 Pro electrochromic cinema dimming (`800 ms` pause clear debounce, suppressed on seeks/buffering/`TheaterSessionPhase.RECOVERING`, yielding to session manual overrides, clearing temporarily when any phone modal opens with a `"Check phone for options"` HUD notice, and always clearing on exit/stop/Phone-output toggle).
*   Expose glasses OLED brightness and electrochromic tint controls in `BeamGlassesControlSheet` and via `XrPlayerAction` voice commands (distinct brightness vs. tint phrasing and inverted-polarity passthrough voice routing).
*   Add opt-in wear-sensor auto-pause (OFF by default, pause-only, `>= 1,500 ms` debounce, disabled during SyncPlay, Split-A/V, and Phone output, latched under `PauseOwner` across `onResume()`).

### Phase 3 — 3D Stereo Pipeline & Gated HPD Display Mode Switching

*   Plumb 3D metadata (`PlayerItem.video3DFormat`, `BeamPlayerActivity.EXTRA_VIDEO_3D_FORMAT`, `UnifiedMainActivity` `ACTION_VIEW` propagation) and upgrade `StereoModeDetector` to classify `HALF_SBS`, `FULL_SBS`, `HALF_OU`, `FULL_OU`, and `MULTIVIEW` plus manual override.
*   Deliver passive `3840x1080` Full-SBS playback: aspect-preserving zero-copy HSBS/FSBS (`>= 16:9` per eye), `media3-effect` `StereoRepackGlEffect` (handling both OU→SBS and `< 16:9` HSBS/FSBS per-eye pillarboxing), unified single-eye `<= 1920x1080` dual-eye ASS/PGS/VobSub stereo subtitles via `SubtitleSurfacePresenter` + `StereoDualEyeCanvasWriter` with negative-parallax convergence depth (`StereoSubtitleDepthPolicy`), and stereo-duplicated HUDs (hiding `PlayerView.subtitleView` during Full-SBS).
*   Provide explicit 2D fallback with a HUD badge for MV-HEVC when hardware multiview decode is absent (required on `yogi`, which lacks hardware multiview decode) and for SBS/OU media when the display runs at `1920x1080`.
*   Deliver opt-in HPD-resilient HID `msgid 0x08` mode switching (`72 Hz`, `120 Hz`, `3840x1080` Full-SBS) gated by out-of-band Settings probing (`10 s` visual confirmation with explicit `"Keep Mode"` button), a per-host verified-modes allowlist, pre-barrier-only Split-A/V coordination (`PlayerSplitAvAdapter` `6,000 ms` window with deferred `32 ms` ready fallback), and stateless attach-time recovery from `1280x720@60`.
*   Apply consolidated HDR→SDR tone-mapping (`SdrTargetMediaCodecVideoRenderer` keyed on `(decoderName, inputColorTransfer)`, keeping HLG zero-copy on Tier 0 while routing HDR10 PQ to Tier 1 `DefaultVideoFrameProcessor` SDR tone-mapping as confirmed by Gate 3a on `yogi`).

### Phase 4 — Experimental 1000 Hz IMU 3DoF Virtual Cinema (`:glasses:render`)

*   Introduce `:glasses:render` (wired into Gradle in Phase 4, depending only on `:glasses` and `timber`) activated only when `pref_glasses_3dof_mode != "off"` or `pref_glasses_curve_preset != "flat"` — plain 2D 0DoF and `75%–100%` 2D scaling never allocate EGL.
*   Pace the GLES3 thread on the external `Presentation` `SurfaceView` `eglSwapBuffers` swapchain (decoupled from internal Pixel LTPO `Choreographer`), with condition-variable sleep when 3DoF is off, bounded `surfaceDestroyed` teardown, and `THERMAL_STATUS_SEVERE` fallback to Tier 0.
*   Run a lazily claimed `1000 Hz` `MI_03` reader on a `THREAD_PRIORITY_URGENT_AUDIO` thread with zero per-packet allocation (`50 ms` transfer timeout), 6-axis Mahony Attitude and Heading Reference System (AHRS) fusion, factory calibration load, online stationary Zero-Velocity Update (ZUPT) gyro bias estimation, lock-free `HeadPoseSource` handoff, and pure-Kotlin `CinemaSmoothFollowFilter` (`Smooth Follow` / `Body Anchor` / `ResetScreenPlacement` recenter).
*   Composite subtitles via a second `SurfaceTexture`-backed `Surface` fed by `:player:xr`'s `SubtitleSurfacePresenter` + `XrSurfaceCueRenderer` (zero `media3-ui` in `:player:core`) and keep `BeamGlassesHud` as a native head-locked Compose sibling overlay inside `Presentation`.
*   Emit structured SRE telemetry (`GLASSES_HPD`, 30-second aggregated `GLASSES_HID`, `GLASSES_DISPLAY`, `GLASSES_RENDER`, `AV_SYNC_ROUTE`, allowlisted `CrashContextSnapshot` tokens, and compact `GlassesPlaybackTelemetry` in `PlaybackStatsOverlay`).

--------------------------------------------------------------------------------

## Non-Goals

*   **Temple-button HID remapping:** Excluded because Air 2 Pro MCU firmware executes native brightness, tint, and 3D actions on temple presses; remapping risks double-firing actions or desynchronizing MCU state.
*   **Wear-sensor auto-resume:** Excluded because optical proximity sensors misfire when glasses shift or rest in a case, causing phantom resumes and unintended lens darkening.
*   **Software FFmpeg MV-HEVC stereo decoding on non-XR phones:** Excluded from v1; live `yogi` MediaCodec inspection confirmed no hardware multiview HEVC decoder, and dual-layer software HEVC decode would thermally overload a phone powering USB-C glasses.
*   **Guaranteed `72 Hz` / `120 Hz` or Full-SBS `3840x1080` 3D on Pixel 11 Pro Fold (`yogi`):** Live Gate 3a testing proved `yogi`'s current DisplayPort stack rejects `72 Hz` (mode 5), `90 Hz` (mode 10), `120 Hz` (mode 11), and `3840x1080`, falling back to `1280x720@60`. SpatialFin verifies, rolls back to `1920x1080@60`, and excludes unverified modes on `yogi` while supporting higher refresh rates and `3840x1080` on host devices whose DP stack accepts them.
*   **Changing XREAL Beam Pro, Android XR (`:player:xr`), or Android TV (`:player:tv`) playback behavior:** Beam Pro (`isNativeGlassesDevice == true`) keeps its native single-display behavior unchanged; `:player:tv`, `:shell:tv`, and `:player:xr` library modules never depend on `:glasses` or `:glasses:render` (the only edits in `:player:xr` are non-behavioral visibility widening on `StereoSubtitleDepthPolicy`/`StereoDepthPlacement`, `SubtitleSurfaceCanvasWriter`/`CpuSubtitleSurfaceCanvasWriter`/`SubtitleSurfacePresenter`/`XrSurfaceCueRenderer`, an optional defaulted `canvasWriter` parameter on `SubtitleSurfacePresenter.create(...)`, a pure helper `computeFullSbsConvergenceOffsetPx`, and optional `showCloseButton`/`glassesTelemetry` slots on shared `PlaybackStatsOverlay`; `CurvedSurfaceMeshBuilder` is already `public` and remains unmodified).
*   **Vendor USB HID drivers for Rokid, Viture, or XREAL One:** Non-Air-family glasses use `GenericDisplayPortBridge` with zero USB permission prompts (XREAL One runs onboard 3DoF on its X1 chip).
*   **Surviving physical power-button, fold-closed sleep, or bottom-edge Home swipes via `SYSTEM_ALERT_WINDOW` / overlay services:** Android selective sleep on fold-close (`mDeviceStatesOnWhichSelectiveSleep={0=true}`), power-button press, and unblockable bottom-edge Home swipes stop `BeamPlayerActivity` and dismiss `Presentation`; bypassing OS sleep via overlay permissions is out of scope.
*   **Flashing or distributing glasses firmware inside SpatialFin:** Excluded because firmware flashing carries hardware-bricking risk and belongs in dedicated host flashing tools outside the media player.

--------------------------------------------------------------------------------

## Open Questions

All pre-implementation hardware verification gates are **resolved** (verified live on 2026-12-20 against Pixel 11 Pro Fold `yogi` running Android 17 + patched XREAL Air 2 Pro `VID 0x3318`, `PID 0x0432`, MCU `09.1.00.180_20240507`, DP `1140`):

*   **Question 1 — Resolved (Gate 3a: `yogi` `dwc_dptx` `72/90/120 Hz`, MV-HEVC, and Tier 0 HDR10/HLG):**
    *   **Display modes:** Live HID `0x08` probes for `72 Hz` (mode `5`), `90 Hz` (mode `10`), and `120 Hz` (mode `11`) each completed HPD drop (`370–391 ms`) and reconnect (`2,125–2,227 ms`) with `usbAlive = true` and `0x07` echoing `5` / `10` / `11`, **but `yogi` rejected all three to `1280x720@60.00`** (`supported=[1280x720@60.00]`). Restoring mode `1` via HID `0x08` recovered `1920x1080@60.00` cleanly without unplugging. On `yogi` (`dwc_dptx` + `air2-dp-pixel.bin`), only `1920x1080@60` works; `72/90/120 Hz` and `3840x1080` stay out of `pref_glasses_verified_modes_json` on `yogi` while remaining supported on compatible hosts. This validates never trusting `0x07` alone and enforcing `Display.mode` verification + automatic HID rollback.
    *   **MV-HEVC:** `MultiviewDecoderProbe` (`!isEncoder && !isSoftwareOnly && supportedTypes.contains("video/mv-hevc")`) confirmed `false` on `yogi`.
    *   **HDR10 PQ & HLG on `Air 2 Pro` `Presentation` `SurfaceView`:** `SurfaceFlinger` composed the `SurfaceView` directly (`Comp Type = DEVICE`, `ColorMode::SRGB`, synthetic `supportedHdrTypes=[2, 3, 4]`). On `c2.google.hevc.decoder`: **HLG** (`COLOR_TRANSFER_HLG = 7`) **honored** `KEY_COLOR_TRANSFER_REQUEST = COLOR_TRANSFER_SDR_VIDEO` in hardware (`outTransfer = 3 SDR_VIDEO`, `outStd = 1 BT.709`), whereas **HDR10 PQ** (`COLOR_TRANSFER_ST2084 = 6`) **ignored** it (`outTransfer = 6 PQ`, `outStd = 6 BT.2020`). Therefore Phase 3 installs `SdrTargetMediaCodecVideoRenderer` and keys its in-memory rejection cache on **`(decoderName, inputColorTransfer)`** so HLG stays zero-copy on Tier 0 while HDR10 PQ routes to Tier 1 `DefaultVideoFrameProcessor` SDR tone-mapping.
*   **Question 2 — Resolved (Gates 2a & 4a: Air 2 Pro `MI_04` and `MI_03` Wire Protocols on `nyan` MCU `09.1.00.180_20240507`):**
    *   **`MI_04` Control (Interface `4`, `EP 0x86` IN / `EP 0x07` OUT, 64 B):** Frame layout `[0] = 0xFD`, `[1..4] = IEEE CRC32-LE` over `[5..5+len)`, `[5..6] = len-u16-LE` (`17 + payloadLen`), `[7..10] = seq-u32-LE`, `[11..14] = ts-u32-LE`, `[15..16] = msgId-u16-LE`, `[17..21] = 5 zero pad bytes`, `[22..] = payload`; RX status at `[22]` (`0x00` = OK), data at `[23..5+len)`. Live verified (`crcOk = true`, `status = 0x00`): `0x26` MCU FW (`"09.1.00.180_20240507"`), `0x16` DP FW (`"1140"`), `0x21` DSP FW (`"07.1.00.001_1.0.1.7_1.1"`), `0x03`/`0x04` OLED brightness (`0..8`, 9 discrete steps), `0xB0` EC gear count (`4`), `0xB1`/`0xB2` EC tint read/write (`0..3` mapping directly to `CLEAR`/`LOW`/`MEDIUM`/`DARK`), `0xB3` EC auto/save flag (`3`), `0x07`/`0x08` display mode (`u32-LE`: `1`=60Hz, `5`=72Hz, `10`=90Hz, `11`=120Hz, `3`=3D 60Hz, `4`=3D 72Hz), plus async events `0x6C04` (display/proximity toggle), `0x6C05` (button), `0x6C02` (heartbeat), and `0x6C18` (DP link down `0x00` / up `0x01`).
    *   **`MI_03` IMU (Interface `3`, `EP 0x84` IN / `EP 0x05` OUT, 64 B):** Command layout `[0] = 0xAA`, `[1..4] = IEEE CRC32-LE` over `[5..5+len)`, `[5..6] = len-u16-LE` (`3 + dataLen`), `[7] = cmdId`, `[8..] = data`. Live verified: `0x19 [0x00/0x01]` stop/start IMU (`ack = true`), `0x14` calibration JSON length (`38,885 B`) + `0x15` 56-byte chunks (`IMU.device_1` `accel_bias`, `gyro_bias`, `scale_accel`, `scale_gyro`, `imu_noises` appear in the first ~600 bytes, permitting early-stop reads without transferring the 38.8 KB optical LUT). Live 64-byte IMU report (`500` packets): `[0..1] = 0x01, 0x02`, `[2..3] = temp-i16-LE` (`raw / 132.48f + 25.0f`), `[4..11] = ts-u64-LE` (ns, `1.0 ms` step = `1000 Hz`), `[12..13] = gyroMul-u16-LE` (`4000`), `[14..17] = gyroDiv-i32-LE` (`16777216`), `[18..26] = gyro XYZ` (`3 × i24-LE`, dps), `[27..28] = accMul-u16-LE` (`32`), `[29..32] = accDiv-i32-LE` (`16777216`), `[33..41] = accel XYZ` (`3 × i24-LE`, g). Blocking Java `bulkTransfer` polled at `529–827 Hz` (~20–40% drop), so `XrealImuReader` uses a multi-buffered async `UsbRequest` queue (`UsbRequest.queue` / `requestWait`) to sustain zero-drop `1000 Hz`.

--------------------------------------------------------------------------------

## Critical User Journeys (CUJs)

### CUJ 1: Universal DisplayPort Playback, 2D Scaling, OLED Blackout Touchpad & Pocket Lock (All DP Glasses)

*   **Given:** A non-XREAL Android phone (e.g., Pixel 11 Pro Fold) is connected over USB-C DisplayPort to any external glasses (XREAL Air 2 Pro without HID permission, Rokid, Viture, XREAL One) or monitor in Extended mode, and the user starts a 1080p movie in SpatialFin.
*   **When:** Playback begins on the external `Presentation` display, the user adjusts virtual screen scale to `85%`, controls auto-hide after idle timeout (with no modals open), the user scrubs horizontally on the darkened phone screen, and then activates Pocket Lock.
*   **Then:**
    *   The glasses display `85%`-scaled `1920x1080` video over `#000000` (zero EGL allocation), native `1920x1080` `libass` subtitles, and a seek-position toast inside the `6%`/`5%` optical safe zone while scrubbing.
    *   The phone screen drops to `#000000` at `0.01f` brightness with auto-PiP disabled and edge-back gestures excluded.
    *   Accidental touches in Pocket Lock show only a dim localized unlock target or slider without pausing, seeking, or exiting; holding the unlock target, waking from blackout, or exiting playback restores `BRIGHTNESS_OVERRIDE_NONE`.

### CUJ 2: Portrait Browsing, Fold/Unfold Continuity, and `"Video: Glasses / Phone"` Output Toggle

*   **Given:** Pixel 11 Pro Fold is connected to external DisplayPort glasses in Extended mode; the user browses their Jellyfin library on the outer screen, launches a movie, unfolds the phone mid-playback, and later toggles video back to the phone without unplugging USB-C.
*   **When:** The user browses in portrait, starts playback, unfolds from `1080x2342` to `2076x2152` (or activates dual-display mode), and taps `"Video: Phone"` in `BeamGlassesControlSheet`.
*   **Then:**
    *   `UnifiedMainActivity` stays in portrait during Extended-mode browsing; unfolding mid-playback does not recreate `BeamPlayerActivity` or interrupt `Presentation` on the glasses; dual-display internal panels (`dispId 5/6`) are never mistaken for external glasses.
    *   Tapping `"Video: Phone"` detaches `externalPlayerView.player` via synchronous `exoPlayer.setVideoSurface(null)`, dismisses `Presentation`, clears any active electrochromic tint, restores phone brightness, and resumes video on the phone screen.

### CUJ 3: Per-Audio-Route Lip-Sync Profiles Without Breaking Split-A/V Theater Audio

*   **Given:** The user switches between XREAL `USB_AUDIO` (`0 ms`), `BLUETOOTH` earbuds (`-180 ms`), and a calibrated Split-A/V Theater Room across multiple episodes of a TV show.
*   **When:** The user sets `-180 ms` audio offset while on Bluetooth, advances to the next episode, disconnects Bluetooth so audio falls back to XREAL USB-Audio, routes playback to their Split-A/V Theater Room, and later folds back to phone audio (`FOLDED_BACK_LOCAL`).
*   **Then:**
    *   Advancing to the next episode calls `resetForNewItem()`, clearing subtitle offset while preserving the `-180 ms` Bluetooth audio offset (only while route profiles are attached on Beam, leaving XR/TV reset semantics unchanged).
    *   Switching to XREAL USB-Audio loads the `USB_AUDIO` profile (`0 ms`) with a brief HUD/UI notice.
    *   Entering Split-A/V Theater Room suspends local route sync and leaves timing exclusively on `theaterClientDisplayOffsetMs` / `SendspinAvrSplitAvEngine` with zero double-compensation; folding back to local audio (`FOLDED_BACK_LOCAL`) resumes local route sync immediately.

### CUJ 4: Opt-In XREAL Air 2 Pro USB HID Controls, Cinema Auto-Dimming, Voice & Dialog Visibility

*   **Given:** An XREAL Air 2 Pro (`PID 0x0432`) is connected to a Pixel phone with SpatialFin App Lock enabled, and the user opens Settings → External Display & Glasses to enable XREAL Hardware Controls.
*   **When:** The user enables XREAL Hardware Controls, grants Android's runtime USB permission dialog, starts a movie, speaks `"glasses brightness 80 percent"` and `"lens tint medium"`, pauses playback, opens the Audio Track dialog while playing, and later takes the glasses off for 2 seconds (with opt-in wear-sensor auto-pause enabled).
*   **Then:**
    *   App Lock does not lock the app during the USB permission modal (`SystemModalGraceHook`).
    *   Playback automatically darkens electrochromic lenses until overridden by `"lens tint medium"` (persisting for the Activity lifetime until `"Auto"` is selected), while `"glasses brightness 80 percent"` adjusts OLED brightness without altering lens tint.
    *   Pausing clears auto-dimmed lenses after an `800 ms` debounce (not on brief seeks or buffering); opening any phone modal temporarily clears lenses, restores phone brightness, and shows `"Check phone for options"` on the glasses HUD.
    *   Taking the glasses off for `>= 1,500 ms` pauses playback (`PauseOwner.WEAR_SENSOR`), putting them back on does **not** auto-resume (including across `onResume()`), and exiting playback restores clear lenses.

### CUJ 5: 3D Stereo Playback, MV-HEVC Fallback, and Out-of-Band HPD Mode Verification/Rollback

*   **Given:** The user (a) runs Settings → `"Test 72 Hz / 120 Hz / 3D modes"` on Pixel 11 Pro Fold (`yogi`), (b) plays an HSBS/FSBS/OU 3D movie on both a `3840x1080`-capable host and `yogi`, and (c) plays an MV-HEVC clip on `yogi`.
*   **When:** Probing executes or playback starts.
*   **Then:**
    *   In Settings probing on `yogi`, requesting `3840x1080` waits through the multi-second HPD reconnect (`3.76 s` measured on `yogi`) without mounting local `PlayerView`; when `yogi` returns `1280x720@60`, mode verification detects the mismatch, rolls back via HID to `1920x1080@60` (reusing the surviving `UsbDeviceConnection`), notifies the user, and leaves `3840x1080` unverified so playback never auto-switches to it.
    *   On a `3840x1080`-capable host, 3D video renders Full-SBS (aspect-preserving Tier 0 `SurfaceView` for `>= 16:9` FSBS/HSBS, Tier 1 `media3-effect` `StereoRepackGlEffect` for OU→SBS and `< 16:9` HSBS/FSBS) with single-eye `1920x1080` dual-eye `libass`/PGS subtitles at negative-parallax convergence depth (`PlayerView.subtitleView` hidden) and duplicated dual-eye HUD overlays.
    *   On `yogi` (`1920x1080`), SpatialFin skips any 3D HPD switch for MV-HEVC (displaying `"MV-HEVC · 2D Fallback"`) and plays SBS/OU content unexpanded in 2D with a `"3D display mode unavailable — playing 2D"` notice.

### CUJ 6: Experimental 1000 Hz IMU 3DoF Virtual Cinema (`Smooth Follow` / `Body Anchor`)

*   **Given:** XREAL Air 2 Pro HID permission is granted and the user selects `Smooth Follow` or `Body Anchor` (or a curved screen preset) during playback on Pixel 11 Pro Fold with the phone screen blacked out (`#000000`, LTPO idle).
*   **When:** The user turns their head, switches to `Body Anchor`, triggers yaw recenter (two-finger touchpad tap or voice `"recenter screen"` via `ResetScreenPlacement`), and later sets 3DoF back to `Off` and curve to `Flat` at `85%` scale.
*   **Then:**
    *   `:glasses:render` activates GLES3 paced directly by the external `Presentation` `SurfaceView` swapchain (independent of internal Pixel LTPO idle drops), composites ASS/PGS subtitles from its second `SurfaceTexture`, and keeps `BeamGlassesHud` visible as a native head-locked Compose overlay even when looking away in `Body Anchor`.
    *   The `1000 Hz` `MI_03` reader runs without reader-thread heap allocations with online ZUPT bias estimation; two-finger tap recenters yaw without waking `ACTIVE_CONTROLS`.
    *   `THERMAL_STATUS_SEVERE` steps down to Tier 0 with a HUD notice, and returning to Tier 0 2D 0DoF `85%` scale releases `MI_03` and tears down the EGL context cleanly within `<= 500 ms`.

### CUJ 7: Zero-Regression Isolation on XREAL Beam Pro, XREAL One, Generic Monitors & Denied USB

*   **Given:** SpatialFin runs on (a) XREAL Beam Pro (`isNativeGlassesDevice == true`), (b) Android TV (`:player:tv`) or Android XR (`:player:xr`), (c) a Pixel phone with XREAL One (`VID 0x3318`, non-Air PID) or Rokid glasses, or (d) a Pixel phone where the user declines Air 2 Pro USB HID permission.
*   **When:** The user plugs in glasses, browses libraries, and plays video.
*   **Then:**
    *   Beam Pro, TV, and XR show zero UI changes, zero USB prompts, and unchanged playback behavior (with `:player:tv` detached from `:player:beam` and `GlassesBridgeManager` gated off outside non-native phones).
    *   XREAL One and Rokid trigger zero XREAL USB permission prompts and run the Phase 1 universal DP baseline via `GenericDisplayPortBridge` with HID controls hidden.
    *   Denied Air 2 Pro permission falls back to `GenericDisplayPortBridge` with an explicit `"Grant / Retry XREAL Permission"` button in Settings and `BeamGlassesControlSheet`.

--------------------------------------------------------------------------------

## Technical Plan (Architecture)

The architecture separates universal DisplayPort projection, opt-in XREAL USB HID control, 3D/HPD display mode transitions, and experimental GLES3 3DoF rendering into bounded modules and runtime tiers. Every layer degrades to a zero-permission, zero-EGL baseline when optional capabilities are absent, denied, unverified, or disabled.

### 1. Module Dependency DAG & Build Hygiene

*   **TV Library Isolation & Unified APK Hygiene (`player/tv/build.gradle.kts`):** Phase 1 replaces `implementation(projects.player.beam)` with `implementation(projects.player.xr)` (codebase inspection confirmed `:player:tv` imports zero `player.beam` symbols and only uses `ProgressSection` from `:player:xr`). This isolates the `:player:tv` and `:shell:tv` library dependency graph from `:glasses` and `:glasses:render`. Because `:app:unified` ships a single multi-form-factor APK whose `libre` and `tv` flavors both compile `:player:beam` and `:shell:beam` (branching at runtime on `DeviceClass`), Play TV compatibility is maintained by keeping `usb.host` and `glEsVersion 3.0` as `required="false"`, shipping zero `VID 0x3318` `USB_DEVICE_ATTACHED` filters, and gating `GlassesBridgeManager` off on `DeviceClass.TV`, `DeviceClass.XR`, `:xrplayer`, and XREAL Beam Pro.
*   **Phase 1 Display Policy in `:core`:** `ExternalDisplaySelector` resides in `:core` (`core/src/main/java/dev/spatialfin/unified/ExternalDisplaySelector.kt`) alongside `DeviceClassCapabilities`, avoiding a premature Phase 1 Gradle module or `:app:unified -> :glasses` dependency.
*   **`:glasses` (introduced in Phase 2, namespace `dev.spatialfin.glasses`):** Pure hardware-driver Android library applying `alias(libs.plugins.android.library)` and `id("spatialfin.android.library")` with **zero** dependencies on `:core`, `:settings`, `androidx.core`, Compose, Media3, Jellyfin, Hilt, or AndroidX XR SDK. Houses `GlassesHardwareBridge`, `GlassesBridgeManager`, `GenericDisplayPortBridge`, `GlassesUsbPermissionCoordinator`, `XrealAirProtocol`, `XrealAirHidBridge`, and (in Phase 4) `XrealImuReader`, `ImuPoseFusion`, `HeadPoseSource`, and `CinemaSmoothFollowFilter`. Declares `<uses-feature android:name="android.hardware.usb.host" android:required="false" />` and defines **no** `USB_DEVICE_ATTACHED` manifest intent-filter.
*   **Display State Orchestration in `:player:beam`:** `GlassesDisplayStateMachine` resides in `:player:beam` alongside `BeamPresentationHost` (shipping `PhoneOnly ↔ ExternalActive` in Phase 1 and adding HPD/probe/rollback states in Phase 3). Because `:player:beam` already depends on `:core`, `:settings`, `:player:core`, and (Phase 2+) `:glasses`, `GlassesDisplayStateMachine` calls `ExternalDisplaySelector`, `AppPreferences`, and `PlayerLaunchBreadcrumbs` directly without breaking `:glasses`'s zero-`:core`/zero-`:settings` boundary or inventing an artificial persistence adapter.
*   **`:glasses:render` (introduced in Phase 4, namespace `dev.spatialfin.glasses.render`):** Isolated GLES3 compositor applying `alias(libs.plugins.android.library)` and `id("spatialfin.android.library")` depending **only** on `:glasses` and `timber` (zero `:player:core`, `media3-exoplayer`, `media3-ui`, Compose, or XR SDK dependencies). Exposes `videoSurface: Surface` and `subtitleSurface: Surface` and accepts raw primitive mesh arrays (`positions`, `texCoords`, `indices`) from `BeamPresentationHost`. Declares `<uses-feature android:glEsVersion="0x00030000" android:required="false" />`.
*   **`:player:core` (UI-free) & `:player:xr` Reuse:** `:player:core` hosts `StereoModeDetector`, `AudioSubtitleSyncController`, `AudioRouteSyncProfileCoordinator`, and `MultiviewDecoderProbe` with zero `media3-ui` or `media3-effect` dependencies. Because `:player:beam` already declares `api(projects.player.xr)`, `:player:beam` calls `:player:xr`'s existing `public` `CurvedSurfaceMeshBuilder.generateCylindricalMeshData(...)` directly and reuses widened `public` `StereoSubtitleDepthPolicy`, `SubtitleSurfaceCanvasWriter`, `SubtitleSurfacePresenter`, and `XrSurfaceCueRenderer` with zero cross-module math promotion or delegating facades.

```mermaid
flowchart TD
    settings[":settings (AppPreferences, SystemModalGraceHook)"]
    core[":core (DeviceClassCapabilities, ExternalDisplaySelector, CrashContextSnapshot)"]
    pcore[":player:core (AudioSync, StereoModeDetector, MultiviewDecoderProbe, SubtitleSurfaceSink)"]
    plocal[":player:local (PlayerViewModel, PlaylistManager)"]
    psession[":player:session (XrPlayerAction, PlayerSessionController)"]
    pxr[":player:xr (CurvedSurfaceMeshBuilder, StereoSubtitleDepthPolicy, SubtitleSurfacePresenter, XrSurfaceCueRenderer)"]
    glasses[":glasses (Phase 2+: USB HID, Phase 4 IMU Fusion - zero :core/:settings/UI/XR)"]
    grender[":glasses:render (Phase 4: Surface-only GLES3 Compositor - zero Media3/UI/XR)"]
    pbeam[":player:beam (Decomposed Player, GlassesDisplayStateMachine, Tier 1 media3-effect, Hilt DI)"]
    sbeam[":shell:beam (BeamSettingsScreen, GlassesModeProbePresentation)"]
    ptv[":player:tv (No :player:beam dep)"]
    app[":app:unified (UnifiedMainActivity)"]

    core --> settings
    pcore --> settings
    plocal --> pcore
    psession --> plocal
    pxr --> pcore
    pxr --> plocal
    pxr --> psession
    grender --> glasses
    pbeam --> core
    pbeam --> pcore
    pbeam --> plocal
    pbeam --> psession
    pbeam --> pxr
    pbeam --> glasses
    pbeam --> grender
    sbeam --> pbeam
    sbeam --> glasses
    ptv --> core
    ptv --> pcore
    ptv --> plocal
    ptv --> psession
    ptv --> pxr
    app --> core
    app --> sbeam
    app --> pbeam
    app --> ptv
    app --> pxr
```

*(Arrows point from dependent module to dependency; `:glasses` edges are wired in Phase 2 and `:glasses:render` edges in Phase 4.)*

`ArchitectureGuardsTest` (`:core`) enforces three static invariants: (1) `:player:tv`, `:shell:tv`, and `:player:xr` contain zero imports of `dev.spatialfin.glasses.*`; (2) none of the new device-local glasses/route preference keys appear in `AppPreferences.XR_PLAYER_PREF_KEYS` (exact 15-key allowlist) or return `true` from `isSyncableCompanionPreferenceKey(key)`; and (3) `:glasses` and `:glasses:render` are included in the `SessionActivationCoordinator` module scan list so they can never mutate session state directly.

### 2. `BeamPlayerActivity` Decomposition & Foldable Display Policy

`BeamPlayerActivity.kt` (3,779 LOC) is decomposed into six components inside `:player:beam`:

| Component | Responsibility |
| :--- | :--- |
| `BeamPlayerActivity` | Activity lifecycle, Intent/extra parsing (`EXTRA_VIDEO_3D_FORMAT`), `WindowInsets`/brightness ownership, PiP gating (`setAutoEnterEnabled(!isProjectingExternal && isPlaying)`), `DefaultRenderersFactory` hook, and Hilt injection. |
| `BeamPresentationHost` | Owns `ExternalDisplaySelector` registration, `GlassesDisplayStateMachine`, `android.app.Presentation` lifecycle, `preferredDisplayModeId` resolution floor (Air 2 / Air 2 Pro `>= 1920x1080`), single-owner video surface handoff across Render Tiers 0/1/2, `Player.Listener.onCues` subscription, and `LibassRenderer` single-eye sizing. |
| `BeamTouchpadOverlay` | Renders the 3-tier phone control surface (`ACTIVE_CONTROLS`, `OLED_BLACKOUT_TOUCHPAD`, `POCKET_LOCK`), edge gesture exclusions, `BackHandler` lock absorption, and multi-pointer gesture arbitration (including Split-A/V volume routing and Phase 4 two-finger recenter tap). |
| `BeamGlassesHud` | Non-interactive glasses overlay stack (`StereoAwareHudContainer`) rendered natively inside `Presentation` across all tiers (including above Tier 2's GLES3 `SurfaceView`). |
| `BeamGlassesControlSheet` | Phone-side control sheet (triggered via `BeamPlayerDialog.GlassesControl`) hosting `"Video: Glasses / Phone"`, `75%–100%` 2D scale slider, Pocket Lock, route lip-sync, 3D layout & stereo depth, XREAL brightness/tint, verified HPD mode picker, and Experimental 3DoF/curve controls. |
| `BeamGlassesSessionBinder` | Coordinates `PauseOwner` arbitration (including `onResume()` and `onStop()`), electrochromic tint precedence, opt-in wear-sensor pause-only, `AudioRouteSyncProfileCoordinator` lifecycle, `PlayerSessionController.onGlassesAction`, `CrashContextSnapshot`, and `GlassesPlaybackTelemetry`. |

#### Foldable & Multi-Display Hardening

*   **Public-API `ExternalDisplaySelector` (`:core`):** Replaces `BeamPlayerActivity.pickExternalPresentationDisplay()`. Queries `DisplayManager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)` and rejects every display where:
    *   `display.displayId == Display.DEFAULT_DISPLAY`,
    *   `display.state == Display.STATE_OFF`,
    *   `(display.flags and Display.FLAG_PRESENTATION) == 0` or `(display.flags and Display.FLAG_PRIVATE) != 0`, or
    *   `display.deviceProductInfo?.connectionToSinkType == DeviceProductInfo.CONNECTION_TO_SINK_INTERNAL` (public API 31+ check; allows `deviceProductInfo == null` so generic USB-C monitors/adapters without EDID product metadata still work, while rejecting `yogi` internal dual-display panels `dispId 5/6`).
    *   Removes the unsafe `displayId != DEFAULT_DISPLAY` fallback.
*   **Latent `Presentation` Lifecycle Fixes:**
    *   Add `density` to `BeamPlayerActivity`'s `android:configChanges` in `player/beam/src/main/AndroidManifest.xml`.
    *   Key `Presentation`'s Compose `DisposableEffect` on stable `(activeDisplayId: Int, renderTier: GlassesRenderTier, player: Player, hostActivity: ComponentActivity)` rather than the mutable `Display` reference.
    *   Execute synchronous `exoPlayer.setVideoSurface(null)` and `externalPlayerView?.player = null` in `Presentation`'s `onDispose` before `presentation.dismiss()`.
    *   Delete `BeamPlayerActivity`'s private `isNativeGlassesDevice()` (`:1071`) and read `context.deviceCapabilities().isNativeGlassesDevice` (`:core`). When `true` (Beam Pro), `BeamPresentationHost` stays in `PhoneOnly` and bypasses OLED blackout and USB HID paths.
    *   Fix `resetAutoHide` (`BeamPlayerActivity.kt:1479–1484, 2996`) with an incrementing `autoHideTrigger` counter guarded on `!hasPhoneModalOpen && !isScrubbing && isPlaying` (where `hasPhoneModalOpen` covers all phone modals defined in §5 and `isScrubbing` tracks `BeamTouchpadOverlay` drags).
*   **Portrait Browsing in Extended Mode (`UnifiedMainActivity.applyPhoneOrientation`):** Uses `ExternalDisplaySelector.selectExternalPresentationDisplay(displayManager)`, defaults to `ActivityInfo.SCREEN_ORIENTATION_USER` in Extended mode unless `pref_glasses_lock_landscape_mirroring == true`, and re-invokes `applyPhoneOrientation()` from `onDisplayChanged` and an observer on `pref_glasses_lock_landscape_mirroring`.

### 3. Three-Tier External Rendering Pipeline & Single-Owner Surface Handoff

```mermaid
flowchart TD
    exo["ExoPlayer / Media3 (Hardware MediaCodec)"]
    t0["Tier 0 (Default / DRM): PlayerView SurfaceView (HWC zero-copy, 2D 0DoF, 75-100% scale, >=16:9 HSBS/FSBS)"]
    t1["Tier 1 (0DoF GlEffect): StereoRepackGlEffect (OU->SBS, <16:9 SBS pillarboxing) or Media3 SDR tone-map -> SurfaceView"]
    t2["Tier 2 (Phase 4 Experimental): :glasses:render GLES3 Compositor (videoSurface + subtitleSurface) paced by external eglSwapBuffers"]
    pres["android.app.Presentation + Native Head-Locked Compose BeamGlassesHud"]

    exo --> t0
    exo --> t1
    exo --> t2
    t0 --> pres
    t1 --> pres
    t2 --> pres
```

#### Tier Selection, Surface Handoff, DRM & Color Rules

*   **Tier 0 — Zero-Copy HWC `SurfaceView`:** Default for 2D 0DoF, `75%–100%` 2D virtual scaling (centered `PlayerView` at `Modifier.fillMaxSize(scale)` over `#000000`; Compose scaling is disabled during Tier 0/1 `3840x1080` Full-SBS so stereo eye centers remain pinned), and `>= 16:9` per-eye stereo titles on `3840x1080` (`fullSbsAspect >= 32f / 9f`, where `fullSbsAspect = (2f * videoWidth * pixelWidthHeightRatio) / videoHeight` for HSBS or `(videoWidth * pixelWidthHeightRatio) / videoHeight` for FSBS):
    *   Native `>= 16:9` Full-SBS uses `RESIZE_MODE_FIT`.
    *   `>= 16:9` Half-SBS uses an aspect-matched centered `PlayerView` box (`width = 3840`, `height = round(3840 / fullSbsAspect).coerceAtMost(1080)`) with `RESIZE_MODE_FILL` so `2.39:1` CinemaScope titles letterbox symmetrically without vertical stretch.
*   **Tier 1 — Media3 `GlEffect` (`androidx.media3:media3-effect` in `:player:beam`):** Handles both 0DoF Top-Bottom (`HALF_OU` / `FULL_OU`) → `3840x1080` Full-SBS repacking and `< 16:9` per-eye `HALF_SBS` / `FULL_SBS` per-eye centered pillarboxing (preventing the vertical overflow and `480 px` crossed stereo disparity that single-surface `RESIZE_MODE_FIT` produces on `4:3` 3D titles) via one generalized `StereoRepackGlEffect`, plus Media3's built-in `DefaultVideoFrameProcessor` SDR tone-mapping when hardware SDR transfer is rejected.
*   **Tier 2 — Dedicated GLES3 Cinema Compositor (`:glasses:render`, Phase 4):** Activated **only** when `pref_glasses_3dof_mode != "off"` or `pref_glasses_curve_preset != "flat"` (both default to `"off"` / `"flat"`). Entering Tier 2 clears `exoPlayer.setVideoEffects(emptyList())` and handles OU/SBS UV sampling directly in Tier 2's fragment shader to avoid stacking two EGL pipelines. Returning to `"off"` + `"flat"` tears down EGL and releases `MI_03` immediately.
*   **DRM Protected-Surface Guard:** Whenever `Format.drmInitData != null` (secure playback active), `BeamPresentationHost` forces Tier 0 (`SurfaceView`) and displays a non-blocking HUD notice (`"3DoF/curved modes unavailable for DRM video"`).
*   **Single-Owner Video Surface & `setVideoEffects` Handoff:**
    1.  Detach outgoing owner (`outgoingPlayerView.player = null` or `presenter.detachSurface()` + `libassRenderer.setSurfaceSink(null)`).
    2.  Execute synchronous `exoPlayer.setVideoSurface(null)` before calling `presentation.dismiss()` or stopping the Tier 2 GL consumer thread.
    3.  When crossing the `GlEffect` boundary (Tier 0 ↔ Tier 1) on a seekable stream (`player.isCurrentMediaItemSeekable`), run a bounded `stop() → setVideoEffects(...) → prepare() → seekTo(savedPosMs)` transition while preserving `firstFrameRendered`, suppressing spurious stop-reporting, and fencing Split-A/V (`PauseOwner` + `PlayerSplitAvAdapter`). Skip mid-stream `stop() → prepare()` on non-seekable live streams.
    4.  Attach incoming owner (`incomingPlayerView.player = exoPlayer` or `exoPlayer.setVideoSurface(compositor.videoSurface)`).
*   **Resolution Floor Guard on Air 2 & Air 2 Pro (`BeamPresentationHost`):** When attaching `Presentation` to an Air 2 (`0x0428`) or Air 2 Pro (`0x0432`), `BeamPresentationHost` filters `display.supportedModes` to `physicalWidth >= 1920 && physicalHeight >= 1080` and pins `presentation.window.attributes.preferredDisplayModeId` — excluding patched `nyan` firmware's non-native `1280x720@60` mode (`SurfaceFrameRateController` already leaves `preferredDisplayModeId` untouched, verified by unit test).
*   **Consolidated HDR10/HLG → SDR Strategy (Verified by Gate 3a on `yogi`):** Live `dumpsys display` and Gate 3a verified that HWC3 reports synthetic `supportedHdrTypes=[2, 3, 4]` on the SDR Air 2 Pro panel (`SelectedExternalDisplay.isKnownSdrPanel == true`, ignoring `Display.getHdrCapabilities()`), and on `c2.google.hevc.decoder`, HLG (`COLOR_TRANSFER_HLG = 7`) honors `KEY_COLOR_TRANSFER_REQUEST = COLOR_TRANSFER_SDR_VIDEO` in hardware (`outTransfer = 3 SDR_VIDEO`, `outStd = 1 BT.709`) while HDR10 PQ (`COLOR_TRANSFER_ST2084 = 6`) ignores it (`outTransfer = 6 PQ`, `outStd = 6 BT.2020`). Accordingly, when `pref_glasses_force_sdr_tonemap == "on"` unconditionally, or `== "auto"` on `isKnownSdrPanel`, Phase 3 standardizes on **one** path:
    *   `BeamPlayerActivity` overrides `DefaultRenderersFactory.buildVideoRenderers(...)` to install `SdrTargetMediaCodecVideoRenderer`, setting `MediaFormat.KEY_COLOR_TRANSFER_REQUEST = MediaFormat.COLOR_TRANSFER_SDR_VIDEO` (API 31+) inside `getMediaFormat(...)`.
    *   `SdrTargetMediaCodecVideoRenderer.onOutputFormatChanged` verifies actual `KEY_COLOR_TRANSFER`. Rejected pairs are memoized in a process-scoped in-memory `Set<String>` keyed on **`(decoderName, inputColorTransfer)`** (zero persisted JSON) so HLG stays zero-copy on Tier 0 hardware tone-mapping while subsequent HDR10 PQ launches pre-arm Media3's built-in `DefaultVideoFrameProcessor` SDR tone-mapping **before** `prepare()`. First-observation rejection (or mid-playback Phone HDR → Glasses SDR switches on seekable streams) falls back to Tier 1 `DefaultVideoFrameProcessor` (or Tier 2's single `ACES-filmic` PQ/HLG→sRGB shader stage if Tier 2 is active), fenced with `PauseOwner` and `PlayerSplitAvAdapter`. No custom `HdrToSdrGlEffect` is written.

### 4. Subtitle & Non-Interactive Glasses HUD Parity

*   **Single-Eye `LibassRenderer` Resolution Cap:** `BeamPresentationHost` clamps `LibassRenderer.resize(eyeW, eyeH)` to single-eye dimensions (`eyeW = if (isFullSbs) displayWidth / 2 else displayWidth`, max `1920x1080`). This eliminates horizontal stretching and halves subtitle bitmap memory (`~8 MB` vs. `~16 MB` per RGBA8888 bitmap).
*   **Unified Surface-Backed Stereo Subtitles (Tier 0/1 Full-SBS & Tier 2):**
    *   In 2D Tier 0/1: single-eye `LibassRenderer` Canvas overlay and `PlayerView`'s `SubtitleView` render inside the scaled video box.
    *   In `3840x1080` Full-SBS (Tier 0/1) and all Tier 2 modes: `BeamPresentationHost` hides `externalPlayerView.subtitleView` (`View.GONE`), subscribes `Player.Listener.onCues(CueGroup)` (clearing stale cues on track change, `useLibass == true`, or `!visualSubtitlesEnabled`), and routes both `LibassRenderer.setSurfaceSink(presenter)` (`~8 MB` single `directBitmap`, avoiding the `~24 MB` 3-slot Compose fallback ring) and unmodified `:player:xr` `XrSurfaceCueRenderer` through `:player:xr`'s `SubtitleSurfacePresenter`:
        *   **Tier 0/1 Full-SBS:** `SubtitleSurfacePresenter` uses `:player:beam`'s `StereoDualEyeCanvasWriter : SubtitleSurfaceCanvasWriter` targeting a single transparent overlay `Surface` inside `Presentation`, drawing the single-eye bitmap into clipped left (`[0..1920]`, `+offsetPx`) and right (`[1920..3840]`, `-offsetPx`) eye rects in one `lockCanvas` pass using `StereoSubtitleDepthPolicy.computeFullSbsConvergenceOffsetPx(...)` (negative-parallax disparity capped to `0..32 px` at `1920 px`, left shifted right / right shifted left).
        *   **Tier 2 (`:glasses:render`):** `SubtitleSurfacePresenter` writes via default `CpuSubtitleSurfaceCanvasWriter` onto `:glasses:render`'s second `SurfaceTexture`-backed `Surface` (`subtitleSurface`, explicitly sized via `setDefaultBufferSize(eyeW, eyeH)` on attach and resize), sampled on the EGL thread with `SurfaceTexture.getTransformMatrix(...)` and premultiplied blending (`GL_ONE, GL_ONE_MINUS_SRC_ALPHA`) on a concentric plane/cylinder from `:player:xr`'s `CurvedSurfaceMeshBuilder.generateCylindricalMeshData(...)` positioned forward using `StereoSubtitleDepthPolicy`.
*   **Native Head-Locked Glasses HUD Across All Tiers (`StereoAwareHudContainer`):**
    *   `BeamGlassesHud` renders natively as a Compose sibling overlay inside the `android.app.Presentation` window across **Tiers 0, 1, and 2** (with the Tier 2 GLES3 `SurfaceView` keeping default Z-order underneath it). This avoids detached `ComposeView` capture, eliminates offscreen HUD texture allocation, keeps identical HUD behavior across tiers, and ensures urgent alerts (`"Check phone for options"`, `VoiceOrbOverlay`, error banners) remain visible even when looking away from a `Body Anchor` virtual screen.
    *   In 2D: applies `6%` horizontal / `5%` vertical optical safe-zone padding. In `3840x1080` Full-SBS: duplicates the padded composable into two equal `Modifier.weight(1f)` slots in a `Row` at `0 px` disparity.
    *   Hosts buffering spinner, seek toast, `PlayerPauseOverlay` (shown when `firstFrameRendered && !isPlaying && !hasPhoneModalOpen`, independent of phone `controlsVisible`), `VoiceOrbOverlay`, `PlaybackStatsOverlay(showCloseButton = false)` (using a compact 3–4 line or 2-column layout when both Theater Audio and Glasses telemetry are active to prevent `1920x1080` vertical clipping), Split-A/V recovery pill, MV-HEVC / 2D fallback badges, and `"Check phone for options"` notice.

### 5. Phone 3-Tier Touchpad, Pocket Lock, Dialog Visibility & Precedence Arbiter

#### Phone Surface State Machine (`PhoneSurfaceMode`)

| State | Visuals & Brightness | Touch / Back / PiP Behavior | Entry / Exit Triggers |
| :--- | :--- | :--- | :--- |
| **`ACTIVE_CONTROLS`** | Full Beam controller + `BeamGlassesControlSheet`; `BRIGHTNESS_OVERRIDE_NONE`. | Standard Compose controls, dialogs, system Back enabled; auto-PiP disabled (`setAutoEnterEnabled(false)`) while projecting externally. | Entry: playback start, single tap from blackout, any phone modal open, voice `"show controls"`. Exit: idle auto-hide (`!hasPhoneModalOpen && !isScrubbing && isPlaying`) or explicit `"Touchpad"` button. |
| **`OLED_BLACKOUT_TOUCHPAD`** | `#000000` background (transient gesture hint fades after `2 s`); `screenBrightness = 0.01f` (never `0f`). | Unified multi-pointer gesture arbiter: (1) single-finger horizontal drag = seek (updates glasses scrub toast); (2) single-finger right-half vertical drag = volume (routed through Split-A/V volume arbiter when Theater Room is active — step-throttled for `"cec"` mode to avoid flooding `/dev/cec0`, or showing a glasses HUD toast when `"hardware_fixed"` Bitstream mode is active; left-half vertical drag is a no-op); (3) single-finger double-tap left/right = skip by configured seek increment; (4) single-finger tap = wake `ACTIVE_CONTROLS`; (5) Phase 4 two-finger tap = yaw/pitch recenter (`ResetScreenPlacement`) without waking `ACTIVE_CONTROLS`. Excludes side-edge back gestures and disables `Universal` vertical item-skip while active. | Entry: idle timeout or manual blackout toggle. Exit: single-finger tap, any phone modal open, `"Pocket Lock"`, `onPause`/`onStop` (restores `BRIGHTNESS_OVERRIDE_NONE`). |
| **`POCKET_LOCK`** | `#000000` (zero persistent pixels); `screenBrightness = 0.01f`. | `BeamTouchpadOverlay` intercepts and discards single taps, drags, and system Back events (`BackHandler`). Stray touches briefly display a dim, jittered localized `1.2 s` hold target or slider for `1.5 s` (resisting full-palm/thigh pocket pressure). Hardware volume keys always remain active for eyes-free volume. Note: Android's bottom-edge Home swipe cannot be excluded by apps and backgrounds the Activity like fold-close sleep. | Entry: `"Pocket Lock"` button. Exit: completing the localized `1.2 s` hold target or slider, or `onPause`/`onStop`/fold-close (restores `BRIGHTNESS_OVERRIDE_NONE`). |

**Brightness Restoration Invariant:** `BeamPlayerActivity` centralizes brightness control in `applyTouchpadBrightness(dim: Boolean)` and unconditionally restores `WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE` on `ACTIVE_CONTROLS` entry, `hasPhoneModalOpen`, `"Video: Phone"` switch, `onPause()`, `onStop()`, and `onDestroy()`.

#### Dialog Visibility Contract (`hasPhoneModalOpen`)

Define a single unified predicate `hasPhoneModalOpen = (activeDialog != null || uiState.playbackError != null || transcodeState is OnDeviceTranscodeState.InProgress || showBeamAutoSyncRationale || voiceSearchDialogActive)` covering `BeamPlayerDialog.*` and all four additional Beam phone modals. Whenever `hasPhoneModalOpen == true` while projecting to glasses:

1.  Phone transitions to `ACTIVE_CONTROLS` and restores `BRIGHTNESS_OVERRIDE_NONE`.
2.  Auto-hide timer pauses until `!hasPhoneModalOpen`.
3.  If Air 2 Pro electrochromic tint is active, `BeamGlassesSessionBinder` temporarily sets lenses to `GlassesTintLevel.CLEAR` (restoring prior dim/auto state on dismiss).
4.  `BeamGlassesHud` shows `"Check phone for options"`.

#### `PauseOwner` & Electrochromic Tint Precedence

`BeamGlassesSessionBinder` tracks active pause reasons in `Set<PauseOwner>` (`USER`, `WEAR_SENSOR`, `HPD_SWITCH`, `LIFECYCLE_STOP`). `BeamPlayerActivity.onResume()` (`BeamPlayerActivity.kt:709`) routes through `BeamGlassesSessionBinder` so lifecycle resume never overrides `PauseOwner.WEAR_SENSOR` or `PauseOwner.HPD_SWITCH`.

*   **Wear-sensor auto-pause (opt-in, OFF by default):** When `pref_glasses_wear_auto_pause == true`, `wearState == REMOVED` continuously for `>= 1,500 ms`, playback is active, output is `GLASSES`, and neither SyncPlay nor Split-A/V is active, `BeamGlassesSessionBinder` sets `viewModel.playWhenReady = false`, pauses ExoPlayer, and latches `PauseOwner.WEAR_SENSOR`. Putting the glasses back on does **not** resume playback; `PauseOwner.WEAR_SENSOR` stays latched until an explicit user `play()` action clears it (preventing phantom auto-resume on subsequent `onResume()`).
*   **HPD mode switch:** Adds `PauseOwner.HPD_SWITCH` and records `wasPlayingBeforeHpd`. While `PauseOwner.HPD_SWITCH` is active, `BeamPlayerActivity.onStop()` does not overwrite `viewModel.playWhenReady` from `player.playWhenReady`; playback auto-resumes only if `wasPlayingBeforeHpd == true` and neither `USER` nor `LIFECYCLE_STOP` intervened.
*   **Electrochromic Tint Precedence (highest to lowest):**
    1.  **Exit / Phone Output / `onStop` / App Lock `LOCKED`:** Always `GlassesTintLevel.CLEAR`.
    2.  **Phone Modal Open (`hasPhoneModalOpen == true`):** Temporarily `GlassesTintLevel.CLEAR`.
    3.  **Manual Session Tint Override (UI or voice `"lens tint"`):** Persists for the `BeamPlayerActivity` lifetime (across episode transitions) until the user selects `"Auto"` in `BeamGlassesControlSheet` or exits playback.
    4.  **Auto Cinema Dimming (`pref_glasses_auto_dim == true`, Air 2 Pro only):** Tracks `exoPlayer.playWhenReady` — sets `DARK` when `playWhenReady == true` (ignoring `STATE_BUFFERING`, seeks, and `TheaterSessionPhase.RECOVERING`) and transitions to `CLEAR` after `playWhenReady == false` remains stable for `800 ms`.

### 6. Per-Audio-Route Lip-Sync Profiles & Split-A/V Separation

*   **Preserve Existing `AudioSubtitleSyncController` (`:player:core`):** Keep its single `audioOffsetMs` model and existing `MIN_AUDIO_OFFSET_MS = -5_000L..MAX_AUDIO_OFFSET_MS = 5_000L` bounds (preserving full compatibility with XR, TV, `SyncOffsetDialogContent`, and `PlayerSessionController` voice sync actions). Add `var retainAudioOffsetAcrossItems: Boolean = false` (default `false` so XR and Android TV retain exact `reset()` behavior on item transitions; enabled only while `AudioRouteSyncProfileCoordinator` is attached in `:player:beam`) and `fun resetForNewItem()` (clearing `subtitleOffsetMs` to `0L` while retaining `audioOffsetMs` iff `retainAudioOffsetAcrossItems == true`).
*   **Coarse Local Audio Route Profiles (`AudioRouteSyncProfileCoordinator` in `:player:core`):**
    *   Classifies local audio output into four PII-free coarse route classes (`USB_AUDIO`, `BLUETOOTH`, `WIRED_HEADSET`, `SPEAKER`) using `AudioManager.AudioDeviceCallback` + `AudioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)` prioritized `USB > BLE/A2DP > WIRED > SPEAKER` on API 31–32, and `AudioManager.getAudioDevicesForAttributes(USAGE_MEDIA)` on API 33+ (falling back to `getDevices` if empty), avoiding collecting or hashing device names and Bluetooth MAC addresses.
    *   Scoped to `BeamPlayerActivity` via explicit `attach(scope, syncController, loadJson, saveJson)` / `detach()` lifecycle methods with programmatic-write loop suppression (`isApplyingRouteOffset`) and coroutine cancellation on `detach()`, keeping `org.json.JSONObject` serialization (`{"v":1,"routes":{"USB_AUDIO":0,"BLUETOOTH":-180}}`) inside the coordinator while writing the raw string through `BeamGlassesSessionBinder`'s main-process callback (satisfying `ArchitectureGuardsTest` in `:player:local`).
    *   **Canonical Split-A/V Ownership Guard:** Suspends local route updates only when Split-A/V actively owns audio (`val phase = SplitAvTheaterBridge.snapshot.value?.phase; phase != null && phase != TheaterSessionPhase.IDLE && phase != TheaterSessionPhase.FOLDED_BACK_LOCAL`, matching `CONNECTING`, `PLAYING`, `RECOVERING`, `RECOVERY_PROMPT` and `viewModel.splitAvAudioDisabled == true`). Normal non-Split-A/V playback (`snapshot == null`) and local fold-back (`FOLDED_BACK_LOCAL`) immediately use local route sync. While Split-A/V owns audio, `PlayerSessionController` (`AdjustAudioOffset` / `ResetSyncOffsets`) and `BeamGlassesSessionBinder` never overwrite persisted local route profiles; sync edits write exclusively to `theaterClientDisplayOffsetMs` → `SendspinAvrSplitAvEngine.SetClientDisplayOffset`.

### 7. Opt-In XREAL Air USB HID Control Plane (`:glasses`)

#### Capability-Gated Bridge Contract

```kotlin
// Module :glasses (package dev.spatialfin.glasses)
interface GlassesHardwareBridge {
    val state: StateFlow<GlassesHardwareState>
    val capabilities: StateFlow<GlassesCapabilities>
    val wearState: StateFlow<WearState> // UNKNOWN, WORN, REMOVED

    // Phase 2 core controls (level = 0 maps to lowest visible OLED step, never panel power-off)
    suspend fun setBrightness(level: Int): GlassesCommandResult
    suspend fun setTint(level: GlassesTintLevel): GlassesCommandResult // CLEAR, LOW, MEDIUM, DARK
    fun isConnectionHealthy(): Boolean
    fun detach()

    // Added in Phase 3:
    // suspend fun requestDisplayMode(mode: GlassesDisplayMode, switchTxId: String): GlassesCommandResult

    // Added in Phase 4:
    // fun acquireImuStream(): HeadPoseSource?
}

data class GlassesCapabilities(
    val vendorId: Int = 0,
    val productId: Int = 0,
    val modelName: String = "Generic DisplayPort",
    val firmwareVersion: String? = null,
    val supportsBrightness: Boolean = false,
    val maxBrightnessSteps: Int = 0,
    val supportsElectrochromicTint: Boolean = false,
    val supportsWearSensor: Boolean = false,
    val supportsDisplayModeSwitch: Boolean = false,
    val supportedDisplayModes: Set<GlassesDisplayMode> = emptySet(),
    val supportsImu3Dof: Boolean = false,
    val isKnownSdrPanel: Boolean = false,
)
```

#### Dynamic Delegation (`GlassesBridgeManager`)

`GlassesBridgeManager` implements `GlassesHardwareBridge` as a Hilt singleton in `BeamGlassesDiModule` (`@EntryPoint interface BeamGlassesEntryPoint` exposes it to `BeamSettingsScreen`), performing zero eager USB work outside non-native phones. It delegates to `XrealAirHidBridge` only when all four gates pass — switching mid-session without app restart when opt-in or USB permission changes:

1.  `appPreferences.isMainProcess && caps.isPhone && !caps.isNativeGlassesDevice` (never active on Android TV, Android XR, `:xrplayer`, or XREAL Beam Pro).
2.  `pref_glasses_hid_enabled == true`.
3.  Attached `UsbDevice` satisfies `XrealAirProtocol.isAllowedAirDevice(device)` (`vendorId == 0x3318` AND `productId in setOf(0x0424, 0x0428, 0x0432)` — rejecting XREAL One and unknown PIDs).
4.  `usbManager.hasPermission(device) == true` AND the bounded `1,000 ms` `MI_04` firmware handshake succeeds with valid CRC/framing.

Otherwise `GlassesBridgeManager` delegates to `GenericDisplayPortBridge` (zero-USB, no-op commands). `GlassesBridgeManager` also enumerates `usbManager.deviceList.values` on `acquireReceiver()`, when `pref_glasses_hid_enabled` flips to `true`, and on `AppLock` `LOCKED → UNLOCKED` so glasses plugged in before opening Settings or `BeamPlayerActivity` are discovered immediately.

#### Opt-In Runtime USB Permission & App Lock Hygiene (`GlassesUsbPermissionCoordinator`)

*   Uses an explicit-package `FLAG_MUTABLE` `PendingIntent` with a dedicated request code disjoint from `UsbVolumeLifecycleCoordinator` (SpatialFin's USB Mass Storage volume coordinator), registers its permission receiver as not-exported on API 33+ (with a 2-arg fallback on API 31–32 so `:glasses` needs no `androidx.core` dependency), and re-validates `XrealAirProtocol.isAllowedAirDevice(extraDevice)` inside `onReceive`.
*   Brackets `usbManager.requestPermission(...)` with an injected grace hook wired by `BeamGlassesDiModule` to `:settings`'s existing `AtomicInteger`-ref-counted `SystemModalGraceHook`, guarded per request so watchdog timeout, broadcast receipt, or coordinator/Activity disposal each release the token at most once.
*   Uses ref-counted `acquireReceiver()` / `releaseReceiver()` for `ACTION_USB_DEVICE_ATTACHED` while Settings or `BeamPlayerActivity` is open (no manifest `USB_DEVICE_ATTACHED` filter), and keeps `ACTION_USB_DEVICE_DETACHED` registered on `applicationContext` whenever a USB connection is open so unplugging while browsing Home detaches immediately.
*   `BeamGlassesDiModule` (`:player:beam`) subscribes to `:settings`'s `AppLockObserver` and invokes `:settings`-free `GlassesBridgeManager.onAppLocked()` (clearing tint, releasing `MI_03`, and detaching USB) and `onAppUnlocked()` (re-scanning attached Air devices).
*   On permission denial, emits `GlassesHardwareState.PermissionDenied` (no retry loop) and surfaces `"Grant / Retry XREAL Permission"` in Settings and `BeamGlassesControlSheet`.

#### `MI_04` Serial Command Transport

A single serialized dispatcher (`Dispatchers.IO.limitedParallelism(1)`) owns `MI_04` (Interface `4`, `EP 0x86` IN / `EP 0x07` OUT, 64-byte interrupt reports; leaving `MI_03` unclaimed until Phase 4). Packets follow the Gate 2a-verified `0xFD` framing with IEEE 802.3 CRC32-LE over `[5..5+len)` (`len = 17 + payloadLen`), sequence matching, and a `500 ms` timeout; verified opcodes cover firmware reads (`0x26` MCU, `0x16` DP, `0x21` DSP), OLED brightness (`0x03`/`0x04`, `0..8`), 4-gear electrochromic tint (`0xB0`/`0xB1`/`0xB2`, `0..3`), display mode (`0x07`/`0x08`, `u32-LE`), and async events (`0x6C04` proximity/display toggle, `0x6C18` DP link state). Three consecutive failures trip a circuit breaker falling back to `GenericDisplayPortBridge`.

#### Voice Routing (`PlayerSessionController` & `BeamVoiceAi`)

*   Adds optional `onGlassesAction: (suspend (XrPlayerAction) -> String?)? = null` to `PlayerSessionController` (`:player:session`) and four new `XrPlayerAction` subtypes (`SetGlassesBrightness`, `AdjustGlassesBrightness`, `SetGlassesTint`, `SetGlasses3DofMode`), reusing existing `XrPlayerAction.ResetScreenPlacement` for yaw recenter.
*   Routes the full passthrough voice family (`ReportPassthroughStatus`, `SetPassthrough`, `TogglePassthrough`, `SetPassthroughOpacity`) through `onGlassesAction?.invoke(action)` first when non-null before falling back to existing XR defaults. `BeamGlassesSessionBinder` maps inverted opacity (`tint = 1.0f - opacity`) into `CLEAR` / `LOW` / `MEDIUM` / `DARK`.
*   `BeamVoiceAi` accepts bare integers or optional `"percent"` after `"brightness"` (accounting for `BeamCommandCoordinator.parse()` stripping `%` before keyword matching) and adds matching Gemini JSON actions.

### 8. 3D Stereo Metadata, MV-HEVC Fallback & HPD-Resilient Mode Switching

#### 3D Metadata & Layout Detection

*   **Plumbing:** Add `val video3DFormat: String? = null` to `PlayerItem` (`:player:core`), populate it in `PlaylistManager.kt` from `SpatialFinMovie.video3DFormat` (offline downloaded 3D items fall back to filename/title heuristics with no Room schema migration), declare `BeamPlayerActivity.EXTRA_VIDEO_3D_FORMAT = "video3DFormat"` on all six `BeamPlayerActivity.createIntent*` factories, and pass `ViewVideoPolicy.resolveStereoLayout(displayName)` from `UnifiedMainActivity.launchViewVideoIntent`.
*   **Upgraded `StereoModeDetector` (`:player:core`):** Keeps `StereoMode` (`MONO`, `SIDE_BY_SIDE`, `TOP_BOTTOM`, `MULTIVIEW`) unchanged for `:player:xr`. Adds `StereoLayout` (`MONO`, `HALF_SBS`, `FULL_SBS`, `HALF_OU`, `FULL_OU`, `MULTIVIEW`) and `detectLayout(...)`, defaulting generic SBS/OU to `HALF_SBS`/`HALF_OU` pre-decode and re-evaluating once `VideoSize` arrives (`>= 2.6f` for `FULL_SBS`, `<= 1.35f` for `FULL_OU`). Manual override in `BeamGlassesControlSheet` always wins for the session.
*   **2D Fallbacks on `1920x1080` & Missing Multiview Decode:**
    *   `MultiviewDecoderProbe` (`:player:core`) inspects `MediaCodecList(MediaCodecList.REGULAR_CODECS)` once per process for a hardware (`!isEncoder && !isSoftwareOnly`) decoder advertising MIME type `"video/mv-hevc"` (`false` on `yogi`). When `false`, SpatialFin skips any 3D HPD switch for MV-HEVC, plays the 2D base layer via Tier 0, and shows `"MV-HEVC · 2D Fallback"`.
    *   When an HSBS/FSBS/OU title plays on a `1920x1080` display (the default when HPD switching is off, or on hosts such as `yogi` whose current DisplayPort stack rejects `3840x1080`), SpatialFin renders 2D-unexpanded with a non-blocking `"3D display mode unavailable — playing 2D"` HUD notice (with manual override available).

#### Out-of-Band Probing & HPD-Resilient Display State Machine (`GlassesDisplayStateMachine` in `:player:beam`)

Live ADB and Gate 3a testing on `yogi` showed that 3D DisplayPort switches (`3.76 s` HPD reconnect) and `72 Hz` / `90 Hz` / `120 Hz` HID `msgid 0x08` switches (`2.1–2.2 s` HPD reconnects) all change `displayId` and `uniqueId` while keeping USB attached (`usbAlive = true`), and `yogi` rejects all four to `1280x720@60` even though `0x07` echoes the requested mode — whereas restoring mode `1` via `0x08` recovers `1920x1080@60` cleanly without unplugging. Pure DP switches keep USB attached, while audio-mode switches re-enumerate USB.

```mermaid
stateDiagram-v2
    [*] --> PhoneOnly
    PhoneOnly --> ExternalActive: Presentation display attached (valid mode)
    PhoneOnly --> RollbackPending: Attach-time stuck 1280x720@60 or unexpected 3840x1080
    ExternalActive --> PhoneOnly: Toggle "Video: Phone" or detach > 1,000 ms
    ExternalActive --> RollbackPending: Unexpected onDisplayChanged 1280x720@60
    ExternalActive --> ModeSwitchPending: Verified HID 0x08 (pre-playback) or Settings probe
    ModeSwitchPending --> VerifyingMode: onDisplayAdded matched (≤ 6,000 ms)
    ModeSwitchPending --> RollbackPending: Timeout > 6,000 ms (USB still attached)
    ModeSwitchPending --> PhoneOnly: Timeout > 6,000 ms (USB detached)
    VerifyingMode --> ExternalActive: Exact WxH@Hz (and Settings "Keep Mode" confirmed)
    VerifyingMode --> RollbackPending: Mode mismatch (e.g. 1280x720@60) or 10 s unconfirmed
    RollbackPending --> ExternalActive: 1920x1080@60 restored
    RollbackPending --> ExternalUnusable: USB lost or 2nd rollback attempt fails
    ExternalUnusable --> PhoneOnly: Stay on phone + recovery notice
```

*   **Out-of-Band Capability Probing & Verified-Modes Allowlist:**
    *   Interactive first-time capability probes run **exclusively out-of-band** via Settings → `"Test 72 Hz / 120 Hz / 3D modes"`, which mounts a static `GlassesModeProbePresentation` test card on the external `Display` paired with a phone `AlertDialog` 10-second countdown requiring an explicit `"Keep Mode"` button tap (no blind double-tap confirmation that could accidentally accept a black OLED).
    *   Confirmed modes are stored in `pref_glasses_verified_modes_json` keyed by `(Build.FINGERPRINT, pid, firmwareVersion)`. Playback-time switching only targets modes already present in the verified allowlist (eliminating inline `10 s` prompts and double-HPD rollbacks during movies).
*   **Split-A/V & Pre-Playback HPD Sequence Contract:**
    1.  Mid-playback HPD switches are **disabled** while a Split-A/V Theater Room session is active. If a verified mode switch is needed at playback start, execute it **before** entering Split-A/V's `T_play` launch barrier: raise `PlayerSplitAvAdapter.beginDisplayModeSwitch(maxWaitMs)` clamp from `2_500L` to `6_000L`, defer `scheduleReadyFallback()` into `deferredFirstFrameReady` while `displayModeSwitchPending == true`, invoke `completeDisplayModeSwitch()` unconditionally on reattach/rollback/abort, and cancel `displayModeTimeoutRunnable` in `PlayerSplitAvAdapter.release()`.
    2.  Pause under `PauseOwner.HPD_SWITCH`, execute synchronous `exoPlayer.setVideoSurface(null)`, dispatch `PlayerLaunchBreadcrumbs.markPending(context, "glasses-hpd:$targetMode")` off the main thread (`Dispatchers.IO`), and hold phone UI on a static `"Switching glasses display mode…"` banner without mounting local `PlayerView`.
    3.  Send HID `msgid 0x08` (`targetMode`) and wait up to `6,000 ms` for `onDisplayAdded` matching `ExternalDisplaySelector.matchesSamePhysicalPanel(...)` (`DeviceProductInfo` `manufacturerPnpId` + `productId`, falling back to the sole attached `DISPLAY_CATEGORY_PRESENTATION` external display if `DeviceProductInfo` is null).
    4.  Verify `physicalWidth == expectedW && physicalHeight == expectedH && abs(refreshRate - expectedHz) <= 1.5f`. On mismatch (e.g., `yogi` returning `1280x720@60`) or `> 6,000 ms` timeout while USB remains attached, enter `RollbackPending`: verify `GlassesHardwareBridge.isConnectionHealthy()`, send `msgid 0x08 → 1920x1080@60`, and remove the failed mode from `pref_glasses_verified_modes_json`. If USB re-enumerated or rollback fails twice, enter `ExternalUnusable` and surface a recovery notice on the phone. Dispatch `PlayerLaunchBreadcrumbs.clear(context)` on `Dispatchers.IO` whenever the state machine reaches `ExternalActive`, `PhoneOnly`, `ExternalUnusable`, or Activity destroy so relaunches never emit false crash warnings.
    5.  **Stateless Attach-Time Recovery & Exit Reset:** Restore `1920x1080@60` on `finish()` / playback exit / `"Video: Phone"` toggle (never during transient `onStop()`). Instead of a persisted dirty flag, `BeamPresentationHost` inspects live `Display.mode` on attach and unexpected `onDisplayChanged` (including native temple-button 3D presses on `yogi`): if Air 2 or Air 2 Pro attaches stuck in `1280x720@60` or an unexpected `3840x1080` mode while expecting 2D `1920x1080@60`, SpatialFin issues (when HID-connected) or offers a `1920x1080@60` reset directly.

### 9. 1000 Hz IMU Fusion & External-Display-Paced GLES3 Compositor (`:glasses:render`)

*   **Lazy `MI_03` Zero-Allocation IMU Reader (`:glasses`):**
    *   `XrealAirHidBridge` claims `MI_03` only while Tier 2 3DoF is active (`acquireImuStream(): HeadPoseSource?`) and releases it immediately when `HeadPoseSource.close()` is called, playback ends, or App Lock transitions to `LOCKED`.
    *   Runs on a dedicated `THREAD_PRIORITY_URGENT_AUDIO` thread using a multi-buffered async `UsbRequest` queue (`UsbRequest.queue` / `requestWait` over pre-allocated direct `ByteBuffer`s, cancelled via `UsbRequest.cancel()` on shutdown) — required because Gate 4a benchmarking showed blocking Java `bulkTransfer` polled at `529–827 Hz` (~20–40% drop) — with zero per-packet heap allocations on the reader thread and zero `Timber` logging on the hot path.
    *   Loads device factory IMU calibration (`IMU.device_1` `accel_bias`, `gyro_bias`, `scale_accel`, `scale_gyro`, `imu_noises`) via `MI_03` `0xAA`-framed commands (`0x19 [0x00]` stop, `0x14` length, `0x15` 56-byte chunks, early-stopping once the `IMU.device_1` JSON object closes within the first ~600 bytes rather than reading the full 38.8 KB optical LUT, then `0x19 [0x01]` start); parses live 64-byte `0x01 0x02` `1000 Hz` IMU packets in-place into a 6-axis **Mahony** AHRS filter with online stationary ZUPT gyro bias estimation; exposes latest pose and bounded scanout prediction (`<= 25 ms`) to `:glasses:render` through a single lock-free `interface HeadPoseSource : AutoCloseable { fun readLatestPose(out: MutableHeadPose): Boolean }` backed internally by a double-counter seqlock.
*   **Pure-Kotlin `CinemaSmoothFollowFilter` (`:glasses`):**
    *   **`SMOOTH_FOLLOW`:** Angular dead-zone (`±8°`) with frame-rate-independent exponential smoothing (`1 - exp(-dt / tau)`) toward head orientation, preventing unbounded yaw offset over time including in moving vehicles.
    *   **`BODY_ANCHOR`:** Locks screen heading with reclining pitch clamp (`[-45°, +45°]`) and instant yaw/pitch recenter via two-finger touchpad tap or `XrPlayerAction.ResetScreenPlacement` (`"recenter screen"`).
*   **External-Display-Paced GLES3 Render Thread (`:glasses:render`):**
    *   Binds `EGLDisplay`/`EGLContext` (GLES 3.0) to the external `Presentation` `SurfaceView` `Surface` with `eglSwapInterval(1)`. Never uses `Choreographer.getInstance()`; blocks on external `eglSwapBuffers` to pace to the glasses' `60` / `72` / `120 Hz` scanout while the phone LTPO panel idles at `#000000`.
    *   Sleeps on a condition variable when `3DoF == OFF` (curved-screen-only mode) and wakes on `SurfaceTexture.OnFrameAvailableListener` callbacks registered on a dedicated non-main `Handler` (never the main looper).
    *   **Deterministic Teardown & Thermal Safety:** Before stopping the GL consumer thread on `surfaceDestroyed()`, `BeamPresentationHost` detaches all producers (`libassRenderer.setSurfaceSink(null)`, `presenter.detachSurface()`, `exoPlayer.setVideoSurface(null)`), and `GlassesCinemaCompositor` releases its `SurfaceTexture`s to unblock any in-flight `dequeueBuffer` prior to the bounded `<= 500 ms` thread join, recovering from `EGL_BAD_SURFACE` without triggering an ANR on the main thread. Subscribes to `PowerManager.OnThermalStatusChangedListener`: on `THERMAL_STATUS_SEVERE`, steps down from Tier 2 to Tier 0 with a non-blocking HUD notice (`"3DoF paused: device warm"`).
    *   Draws (1) planar or curved OES video mesh (primitive `positions`/`texCoords`/`indices` supplied by `BeamPresentationHost` from `:player:xr`'s `CurvedSurfaceMeshBuilder.generateCylindricalMeshData(...)`, applying `SurfaceTexture.getTransformMatrix(...)`, stereo `glViewport`/`glScissor`, and `ACES-filmic` PQ/HLG→sRGB only if decoder emits HDR into `SurfaceTexture`), and (2) concentric subtitle quad sampled from `:glasses:render`'s `subtitleSurface` (sized via `setDefaultBufferSize(eyeW, eyeH)`, applying `getTransformMatrix(...)`, blended with `GL_ONE, GL_ONE_MINUS_SRC_ALPHA`, and placed forward via `StereoSubtitleDepthPolicy`). Emits periodic `GLASSES_RENDER` frame-pacing and EGL-drop counters.

### 10. Preference Storage, Schema Versioning & SRE Telemetry Contract

#### Device-Local Preferences (`AppPreferences` in `:settings`)

All 12 keys are introduced incrementally by phase (3 in Phase 1, 3 in Phase 2, 4 in Phase 3, 2 in Phase 4) and declared in `AppPreferences.kt` strictly as raw `Preference` entries (matching existing `homeRowLayout` and Companion JSON keys; `org.json.JSONObject` parsing/versioning lives in `AudioRouteSyncProfileCoordinator` and `GlassesDisplayStateMachine`). All 12 keys reside exclusively in main-process `sharedPreferences` — absent from `AppPreferences.XR_PLAYER_PREF_KEYS` (exact 15-key `:xrplayer` allowlist), excluded from Companion Hub sync (`!isSyncableCompanionPreferenceKey(key)`), and retained across Jellyfin logout wipes (since `SessionActivationCoordinator` logout clears only server/account keys). Stereo subtitle depth (`0..5`, default `2`) remains session-ephemeral.

| Phase | Preference Key | Type / Default | Purpose & Versioning |
| :--- | :--- | :--- | :--- |
| Phase 1 | `pref_glasses_lock_landscape_mirroring` | `Boolean` (`false`) | Opt-in landscape lock on phone while external display is active (OS mirroring). |
| Phase 1 | `pref_glasses_virtual_scale` | `Float` (`1.0f`) | 2D virtual screen scale clamped to `[0.75f, 1.0f]` (disabled in Tier 0/1 3D Full-SBS). |
| Phase 1 | `pref_audio_route_sync_profiles_json` | `String?` (`null`) | Versioned `org.json.JSONObject`: `{"v":1,"routes":{"USB_AUDIO":0,"BLUETOOTH":-180}}`. |
| Phase 2 | `pref_glasses_hid_enabled` | `Boolean` (`false`) | Opt-in gate for XREAL Air USB HID permission and driver binding. |
| Phase 2 | `pref_glasses_auto_dim` | `Boolean` (`true`) | Auto electrochromic cinema dimming (Air 2 Pro, effective when HID active). |
| Phase 2 | `pref_glasses_wear_auto_pause` | `Boolean` (`false`) | Opt-in wear-sensor pause-only trigger (OFF by default). |
| Phase 3 | `pref_glasses_force_sdr_tonemap` | `String` (`"auto"`) | `"auto"` (known-SDR panel profile), `"on"` (unconditional), `"off"` (confirmed required by Gate 3a for HDR10 PQ). |
| Phase 3 | `pref_glasses_hpd_mode_switch_enabled` | `Boolean` (`false`) | Opt-in kill switch for HID `msgid 0x08` display mode switching. |
| Phase 3 | `pref_glasses_preferred_refresh_hz` | `Int` (`60`) | Preferred glasses refresh rate (`60`, `72`, `120`) restricted to verified modes. |
| Phase 3 | `pref_glasses_verified_modes_json` | `String?` (`null`) | Versioned `org.json.JSONObject`: `{"v":1,"verified":[{"host":"...","pid":1074,"fw":"...","mode":"1920x1080@120","ts":...}]}`. |
| Phase 4 | `pref_glasses_3dof_mode` | `String` (`"off"`) | `"off"`, `"smooth_follow"`, `"body_anchor"` (Phase 4 master 3DoF toggle). |
| Phase 4 | `pref_glasses_curve_preset` | `String` (`"flat"`) | `"flat"`, `"subtle"`, `"cinema"`, `"deep"` (Phase 4 curve toggle). |

All JSON preference values use `org.json.JSONObject` so R8 `9.5.33` requires zero reflection keep rules.

#### Structured Telemetry & Diagnostics

*   **Zero Per-Packet Logging:** `Timber` is forbidden inside the `1000 Hz` IMU loop and per-packet HID framing. `GlassesTelemetryCounters` aggregates lock-free `AtomicLong` counters and logs one `GLASSES_HID` summary every `30 s` while connected (plus on detach): `txOk`, `txErr`, `crcErr`, `imuPackets`, `imuDrops`, `zuptUpdates`.
*   **Transition Logs:** `GLASSES_DISPLAY` (attach/detach, selector rejections, `WxH@Hz`, `isKnownSdrPanel`), `GLASSES_HPD` (`switchTxId`, `fromMode`, `toMode`, `hpdDropMs`, `actualMode`, `outcome`, mirrored to `PlayerLaunchBreadcrumbs`), `GLASSES_RENDER` (`GlassesRenderTier`, tone-map path, EGL swap/drop counts), and `AV_SYNC_ROUTE` (coarse route class, `audioOffsetMs`, `syncOwner`).
*   **`CrashContextSnapshot` (`:core`):** Adds allowlisted enum tokens `glassesState`, `glassesRenderTier`, and `glassesPidHex` (`[0-9a-fA-F]{4}` or `"none"` — zero USB serials, device paths, or Bluetooth names) and clears all three in `resetForTesting()`.
*   **Stats for Nerds (`PlaybackStatsSnapshot` + `PlaybackStatsOverlay`):** Adds nullable `val glassesTelemetry: GlassesPlaybackTelemetry? = null` (`displaySummary`, `renderTier`, `colorPipeline`, `hidStatus`, `tintAndBrightness`, `imuSummary`, `audioRouteSync`) rendered in a compact 3–4 line (or 2-column alongside Theater Audio) `"Glasses"` section only while external glasses playback is active.

--------------------------------------------------------------------------------

## Alternatives Considered

### Alternative A: Always-On OpenGL ES 3.0 Compositor for All External-Display Playback

*   **Pros:** Single rendering path for 2D, scaling, 3D, HDR, curved screens, and 3DoF; eliminates mid-session surface swaps.
*   **Cons:** Forces a GPU shader copy on every frame of plain 2D video while the phone supplies 1.5–2.5 W over USB-C VBUS to the glasses, and subjects 2D HDR10/HLG and DRM titles to `SurfaceTexture` restrictions.
*   **Reason for Rejection:** The 3-tier pipeline keeps hardware-composited zero-copy `SurfaceView` for 2D, `75%–100%` 2D scaling, DRM video, and `>= 16:9` HSBS/FSBS while isolating GLES3 to curved screens and 3DoF.

### Alternative B: Temple-Button USB HID Remapping

*   **Pros:** Provides eyes-free playback shortcuts directly from the glasses arm.
*   **Cons:** XREAL Air 2 Pro MCU firmware acts on temple buttons natively (brightness, tint, 3D toggle). Intercepting reports without confirmed firmware suppression risks double-firing native and app actions or desynchronizing MCU state.
*   **Reason for Rejection:** Double-firing and MCU state-desynchronization risks outweigh temple-button shortcut convenience when the OLED touchpad, hardware volume keys, Voice Orb, and Wear OS companion cover eyes-free controls.

### Alternative C: Automatic Wear-Sensor Resume Paired with Auto-Pause

*   **Pros:** Resumes playback automatically when putting glasses back on.
*   **Cons:** Optical nose-bridge proximity sensors false-trigger when glasses shift while reclining, rest on dark fabric, or sit in a case — causing phantom resumes, lost playback position, and unintended lens darkening.
*   **Reason for Rejection:** False-positive resumes degrade reliability and waste battery; wear-sensor automation is restricted to opt-in pause-only (OFF by default, `>= 1,500 ms` debounce, suppressed during SyncPlay and Split-A/V).

### Alternative D: Software FFmpeg MV-HEVC Dual-Layer Stereo Decoding on Non-XR Phones

*   **Pros:** Would render stereoscopic MV-HEVC on phones lacking hardware multiview HEVC decode.
*   **Cons:** Live `/vendor/etc/media_codecs_c2.xml` inspection on `yogi` confirmed `c2.google.hevc.decoder` lacks multiview output, bundled `media3-ffmpeg-decoder` is audio-only, and dual-layer CPU HEVC decode while sourcing USB-C VBUS power causes thermal throttling and frame drops.
*   **Reason for Rejection:** High native-build and thermal cost for a codec without hardware decode on target phones; `MultiviewDecoderProbe` provides an explicit 2D base-layer fallback with a HUD badge instead of failing or triggering an unnecessary HPD switch.

### Alternative E: Cut 1000 Hz IMU 3DoF and HID `msgid 0x08` Mode Switching Outright

*   **Pros:** Removes `:glasses:render`, `1000 Hz` IMU fusion, and HPD display-mode state management, shrinking total scope to Phases 1–2 plus passive 3D.
*   **Cons:** Forfeits `72 Hz` (exact 3× 24p pulldown) and `120 Hz` on compatible DP hosts, automated `3840x1080` Full-SBS on capable hosts, and 3DoF / curved cinema.
*   **Reason for Rejection:** Because Phases 1–2 deliver universal DP usability, scaling, lip-sync, and electrochromic dimming without `:glasses:render`, gating Phase 3 HPD switching (out-of-band probing + verified-modes allowlist) and Phase 4 `:glasses:render` behind opt-in defaults (`"off"` / `"flat"`) and pre-implementation hardware gates retains access to higher refresh rates, passive 3D on capable hosts, and experimental 3DoF without affecting the core 2D path.

### Alternative F: Manifest `USB_DEVICE_ATTACHED` Intent-Filter for `VID 0x3318`

*   **Pros:** Prompts USB permission immediately upon plugging in XREAL glasses.
*   **Cons:** Intercepts glasses USB-attach events system-wide across apps, collides with XREAL One (`VID 0x3318`, non-Air PID) and SpatialFin's `UsbAttachTrampolineActivity` (USB Mass Storage), and prompts users who never enabled hardware controls.
*   **Reason for Rejection:** Violates opt-in consent and causes cross-device attach collisions; runtime `UsbManager.requestPermission()` guarded by `SystemModalGraceHook` is triggered only on explicit user opt-in.

### Alternative G: Routing Split-A/V Theater Room Lip-Sync Through `AudioSubtitleSyncController`

*   **Pros:** Single lip-sync code path in player UI.
*   **Cons:** `BeamPlayerActivity` disables ExoPlayer's local `C.TRACK_TYPE_AUDIO` during Split-A/V, bypassing `AudioSyncOffsetSink` and `PcmAudioDelayProcessor` (SpatialFin's local PCM audio delay pipeline), while `SendspinAvrSplitAvEngine` owns timing via `theaterClientDisplayOffsetMs` and `learned_hw_delays`.
*   **Reason for Rejection:** Local Android audio and Split-A/V Theater Rooms have separate timing owners and must not overlap.

### Alternative H: Driving Phase 4 3DoF GLES3 Rendering from Android `Choreographer.getInstance()`

*   **Pros:** Standard Android callback API.
*   **Cons:** `Choreographer.getInstance()` tracks `DEFAULT_DISPLAY`, which drops to 1–10 Hz on Pixel LTPO panels when `OLED_BLACKOUT_TOUCHPAD` displays static `#000000`, stalling 3DoF on the glasses.
*   **Reason for Rejection:** Blocking directly on external `Presentation` `SurfaceView` `eglSwapBuffers` (`eglSwapInterval(1)`) paces frames directly to the glasses' `60` / `72` / `120 Hz` scanout.

--------------------------------------------------------------------------------

## Non-Functional Requirements

### Security & Privacy

*   **Opt-In Hardware Access & App Lock Integrity:** USB HID defaults to OFF (`pref_glasses_hid_enabled = false`), uses runtime `UsbManager.requestPermission()` with `SystemModalGraceHook` (per-request `AtomicBoolean` release guard + `15 s` watchdog + Activity-disposal cleanup), registers permission receivers with `Context.RECEIVER_NOT_EXPORTED` on API 33+, re-validates `(VID, PID)` on `EXTRA_DEVICE`, clears tint/detaches on `AppLockObserver` `LOCKED`, and never registers a manifest `USB_DEVICE_ATTACHED` filter or `SYSTEM_ALERT_WINDOW`.
*   **Zero PII / Hardware Serial Leakage:** No log, crash snapshot, or preference persists USB serial numbers, device paths, or Bluetooth MAC addresses/names. Local audio sync keys use four fixed coarse route enums (`USB_AUDIO`, `BLUETOOTH`, `WIRED_HEADSET`, `SPEAKER`); `CrashContextSnapshot` stores allowlisted enum tokens and 4-hex-digit PID (`0432`).
*   **Process & Sync Isolation:** All 12 preferences stay in main-process `sharedPreferences`, excluded from `AppPreferences.XR_PLAYER_PREF_KEYS` (exact 15-key `:xrplayer` allowlist), excluded from Companion Hub sync (`!isSyncableCompanionPreferenceKey`), and retained across Jellyfin logout wipes.

### Performance & Latency

*   **Zero-Copy Fast Path:** 2D 0DoF, `75%–100%` 2D scaling, DRM playback, and `>= 16:9` HSBS/FSBS stay on Tier 0 `SurfaceView` with zero EGL allocation.
*   **1000 Hz IMU Budget:** Phase 4 `MI_03` runs on `THREAD_PRIORITY_URGENT_AUDIO` using a multi-buffered async `UsbRequest` queue over pre-allocated direct `ByteBuffer`s (cancelled via `UsbRequest.cancel()` on shutdown), zero reader-thread heap allocations per packet, zero `Flow`/Compose bridging, and zero per-packet `Timber` logs, exposed via lock-free `HeadPoseSource`.
*   **Subtitle & HUD Memory Bounds:** `LibassRenderer` caps at single-eye `<= 1920x1080` and writes to a single thread-private `directBitmap` (`~8 MB`) via `SubtitleSurfacePresenter` across both Tier 0/1 Full-SBS and Tier 2 (vs. `~24 MB` for the 3-slot Compose ring or `~48 MB` at `3840x1080`). Native Compose HUD compositing inside `Presentation` adds zero GL HUD texture overhead.
*   **Scanout & Thermal Bounds:** Tier 2 paces on external `eglSwapBuffers`, sleeps on a condition variable when 3DoF is `"off"`, bounds `surfaceDestroyed` join to `<= 500 ms`, and steps down to Tier 0 on `THERMAL_STATUS_SEVERE`.
*   **Log Bandwidth Cap:** `GLASSES_HID` emits at most one aggregated counter summary every `30 s` while connected.

### Rollout & Rollback

*   **Independent Kill Switches (Safe Defaults):** `pref_glasses_hid_enabled = false`, `pref_glasses_wear_auto_pause = false`, `pref_glasses_hpd_mode_switch_enabled = false`, `pref_glasses_3dof_mode = "off"`, `pref_glasses_curve_preset = "flat"`.
*   **Out-of-Band Verification & Automatic Rollback:** Only modes explicitly verified in Settings (`10 s` visual check + `"Keep Mode"` button) enter `pref_glasses_verified_modes_json`; mismatches, unconfirmed probes, or `> 6,000 ms` HPD timeouts with USB attached roll back to `1920x1080@60` and remove the mode from the allowlist. Attach-time `Display.mode` reconciliation recovers from unexpected `1280x720@60` without a persisted dirty flag.
*   **TV Isolation & R8 Safety:** `:player:tv` no longer depends on `:player:beam`; `:app:unified` keeps `usb.host` and `glEsVersion 3.0` as `required="false"` with runtime `DeviceClass.PHONE && !isNativeGlassesDevice` gating; all JSON uses `org.json.JSONObject` (zero R8 `9.5.33` reflection rules).

--------------------------------------------------------------------------------

## Risks & Mitigations

| Risk / Limit | Impact | Mitigation |
| :--- | :--- | :--- |
| Host `dwc_dptx` rejects `3840x1080` or `72/90/120 Hz` (all four confirmed rejected to `1280x720@60` on `yogi`), or trains a black OLED panel | Distorted `1280x720@60` fallback or dark glasses screen during playback | Out-of-band Settings capability probe with `10 s` visual confirmation + explicit `"Keep Mode"` button; verified-modes allowlist; `Display.mode` check (never trusting `0x07`); automatic HID rollback to `1920x1080@60`; stateless attach-time `1280x720@60` recovery |
| USB re-enumeration on audio-mode toggle revokes ephemeral `UsbManager` permission | HID rollback or tint commands fail after USB path changes (`/dev/bus/usb/...`) | Validate `GlassesHardwareBridge.isConnectionHealthy()` before rollback; enter `ExternalUnusable` with recovery prompt; surface `"Grant / Retry XREAL Permission"` button |
| Firmware variance across Air-family MCU revisions (`MI_04` / `MI_03` opcodes now verified on `nyan` MCU `09.1.00.180_20240507`) | Unexpected framing or status responses on untested MCU revisions fail commands or misparse IMU axes | Gate 2a/4a golden byte captures frozen into JVM fixture tests; bounded `1,000 ms` handshake + `500 ms` per-command CRC validation; 3-failure circuit breaker falling back to `GenericDisplayPortBridge` |
| HWC3 advertises synthetic HDR capabilities on SDR glasses; `c2.google.hevc.decoder` honors `KEY_COLOR_TRANSFER_REQUEST` for HLG but ignores it for HDR10 PQ; DRM fails on `SurfaceTexture` | Washed-out or clipped HDR10 PQ video, or black frames on DRM content | Memoize rejected `(decoderName, inputColorTransfer)` pairs in memory so HLG stays zero-copy on Tier 0 while HDR10 PQ pre-arms Media3 `DefaultVideoFrameProcessor` before `prepare()`; force Tier 0 (`SurfaceView`) whenever `Format.drmInitData != null` |
| 6-axis IMU yaw drift (`0.5°–3°/min`), `60 Hz` `Body Anchor` latency without Asynchronous Timewarp (ATW), and phone thermal load under 1.5–2.5 W VBUS + GLES3 | Visible drift, higher motion-to-photon latency (`~33–50 ms` at `60 Hz` without ATW), or thermal throttling | Default active 3DoF to `Smooth Follow` + online stationary ZUPT bias estimation; offer `ResetScreenPlacement` yaw recenter; step down to Tier 0 on `THERMAL_STATUS_SEVERE` |
| Android selective sleep on fold-close (`mDeviceStatesOnWhichSelectiveSleep={0=true}`), power button, or unblockable bottom-edge Home swipe | Stops `BeamPlayerActivity` and dismisses `Presentation` | Document `POCKET_LOCK` as an awake-screen touch lock (non-goal to bypass OS sleep via `SYSTEM_ALERT_WINDOW`); localize unlock target to prevent pocket holds; exclude 200 dp side edges from Predictive Back |
| Tier 0/1 ↔ Tier 2 or `setVideoEffects` transition mid-playback | Keyframe re-decode hitch (duration depends on stream GOP interval) | Execute synchronous `exoPlayer.setVideoSurface(null)` before teardown; run `stop() → setVideoEffects() → prepare() → seekTo()` only on seekable `GlEffect` boundary crossings; keep plain 2D and scaling on Tier 0 |

--------------------------------------------------------------------------------

## Additional Resources

*   Predecessor brainstorm and live `yogi` hardware verification brief: [concepts_brief.md](../../concepts_brief.md)
*   SpatialFin architecture and visual guidelines: [GEMINI.md](../../GEMINI.md) and [DESIGN.md](../../DESIGN.md)
*   Related SpatialFin design documents:
    *   [spatialfin-avr-reliability-and-auto-sync.md](./spatialfin-avr-reliability-and-auto-sync.md) (Split-A/V Theater Audio sync ownership and `PlayerSplitAvAdapter`)
    *   [unified-subtitle-engine-and-xr-spatial-subtitles.md](./unified-subtitle-engine-and-xr-spatial-subtitles.md) (`LibassRenderer`, `SubtitleSurfaceSink`, and `StereoSubtitleDepthPolicy`)
    *   [xr-subtitle-surface-colocation.md](./xr-subtitle-surface-colocation.md) (`XrSurfaceCueRenderer`, `SubtitleSurfacePresenter`, and `CurvedSurfaceMeshBuilder`)
    *   [xr-embedded-host-mode.md](./xr-embedded-host-mode.md) (`UnifiedMainActivity` launch/display boundaries)

--------------------------------------------------------------------------------

## Future Improvements

*   **Hardware MV-HEVC Stereo Decoding on Future Phone SoCs:** `MultiviewDecoderProbe` queries `MediaCodecList` dynamically, so future phones with hardware `"video/mv-hevc"` decoders can route into stereoscopic output on `3840x1080`-capable hosts without redesigning metadata plumbing.
*   **Additional Vendor Bridges Behind `GlassesHardwareBridge`:** Non-Air glasses (e.g., Viture or Rokid electrochromic/brightness HID protocols) can plug behind `GlassesHardwareBridge` in `:glasses` under separate PID allowlists without changing `:player:beam` or `:glasses:render`.
*   **Wear OS Companion Glasses Quick Controls:** Expose glasses OLED brightness, electrochromic tint presets, and `ResetScreenPlacement` over existing Wear OS player action (`WearPlayerAction` / `ActivePlayerSessionHolder`) routing.
*   **Host OS External-Display VRR / Spatial Surface APIs:** If future Android releases expose public per-display `Choreographer` or DisplayPort VRR/HDR-override APIs, Tier 2 pacing and SDR profile handling can adopt them directly.

--------------------------------------------------------------------------------

## Detailed Implementation Plan

### Phased Checkpoints & Hardware Gates

| Phase | Pre-Implementation Gate | Build / Test Checkpoint | Modules Added |
| :--- | :--- | :--- | :--- |
| **Phase 1 — Universal DP Baseline** | None — ready for immediate implementation | `:settings:testDebugUnitTest :core:testLibreDebugUnitTest :player:core:testDebugUnitTest :player:local:testDebugUnitTest :player:beam:testDebugUnitTest :player:xr:testDebugUnitTest :shell:beam:testDebugUnitTest :app:unified:assembleLibreDebug :app:unified:assembleTvRelease` | None (`ExternalDisplaySelector` in `:core`; `:player:tv` detached from `:player:beam`) |
| **Phase 2 — Opt-In XREAL Air HID** | **Gate 2a — Verified (Closed 2026-12-20):** Live `MI_04` `0xFD` + IEEE CRC32-LE captures verified on `nyan` MCU `09.1.00.180_20240507` (`0x26`/`0x16`/`0x21`, `0x03`/`0x04` `0..8`, `0xB0`/`0xB1`/`0xB2` 4-gear `0..3`, `0x07`/`0x08`, `0x6C04`/`0x6C18`) | `:glasses:testDebugUnitTest :settings:testDebugUnitTest :player:beam:testDebugUnitTest :core:testLibreDebugUnitTest :app:unified:assembleLibreStaging` | `:glasses` (added to `settings.gradle.kts`, `:player:beam`, `:shell:beam`) |
| **Phase 3 — 3D Stereo & HPD Mode Switching** | **Gate 3a — Verified (Closed 2026-12-20):** Live `yogi` check confirmed `72/90/120 Hz` & `3840x1080` reject to `1280x720@60` with clean `0x08` rollback to `1920x1080@60`; `MultiviewDecoderProbe = false`; `c2.google.hevc.decoder` honors `KEY_COLOR_TRANSFER_REQUEST` for HLG (`→ SDR/BT.709`) but ignores it for HDR10 PQ (`→ PQ/BT.2020`), confirming `SdrTargetMediaCodecVideoRenderer` keyed on `(decoderName, inputColorTransfer)` | `:glasses:testDebugUnitTest :settings:testDebugUnitTest :player:core:testDebugUnitTest :player:beam:testDebugUnitTest :player:xr:testDebugUnitTest :shell:beam:testDebugUnitTest` | None (`media3-effect` added to `:player:beam` only) |
| **Phase 4 — Experimental 3DoF Virtual Cinema** | **Gate 4a — Verified (Closed 2026-12-20):** Live `MI_03` `0xAA` (`0x19`/`0x14`/`0x15` early-stop `IMU.device_1` JSON) and 64-byte `0x01 0x02` `1000 Hz` IMU packet format verified; async `UsbRequest` queue mandated over blocking `bulkTransfer` | `:glasses:testDebugUnitTest :glasses:render:assembleDebug :glasses:render:connectedDebugAndroidTest :app:unified:assembleLibreStaging` | `:glasses:render` (added to `settings.gradle.kts` and `:player:beam` only in Phase 4) |

### Target Files to Create/Modify

**Build & Module Wiring**

#### 1. `player/tv/build.gradle.kts` (Modify — Phase 1)
*   **Type / Scope:** Gradle Module Build Configuration
*   **Proposed Changes:** Replace `implementation(projects.player.beam)` (line 38) with `implementation(projects.player.xr)`.
*   **Rationale:** `:player:tv` imports zero `player.beam` symbols (verified against `player/tv/src/main/`); removing this dependency ensures `:player:tv` and `:shell:tv` library modules never transitively depend on `:glasses` or `:glasses:render`.

#### 2. `settings.gradle.kts` (Modify — Phase 2: `:glasses`; Phase 4: `:glasses:render`)
*   **Type / Scope:** Gradle Root Settings
*   **Proposed Changes:** Add `include(":glasses")` in Phase 2 and `include(":glasses:render")` only in Phase 4.
*   **Rationale:** Keeps Phase 1 free of new Gradle modules and Phases 1–3 free of GLES3 module coupling.

#### 3. `glasses/build.gradle.kts` (Create — Phase 2)
*   **Type / Scope:** Gradle Module Build Configuration
*   **Proposed Changes:** Apply `alias(libs.plugins.android.library)` and `id("spatialfin.android.library")` (configuring `compileSdk`, `compileSdkMinor`, `buildToolsVersion`, `minSdk`, `release` + `staging` buildTypes, and `JavaVersion.VERSION_21`), set `namespace = "dev.spatialfin.glasses"` and `testOptions { unitTests.isIncludeAndroidResources = true }`. Depend only on `libs.kotlinx.coroutines.core`, `libs.timber`, and test deps `testImplementation(libs.junit4)`, `testImplementation(libs.robolectric)`, `testImplementation(libs.kotlinx.coroutines.test)`. Zero dependencies on `:core`, `:settings`, `androidx.core`, Compose, Media3, Jellyfin, Hilt, or AndroidX XR SDK.
*   **Rationale:** Satisfies `:app:unified:assembleLibreStaging` variant resolution and isolates Android USB/HID/IMU code with zero UI, `:core`, `:settings`, or XR transitive dependencies.

#### 4. `glasses/src/main/AndroidManifest.xml` (Create — Phase 2)
*   **Type / Scope:** Android Manifest
*   **Proposed Changes:** Declare `<uses-feature android:name="android.hardware.usb.host" android:required="false" />`. Register **zero** `USB_DEVICE_ATTACHED` activities or intent-filters.
*   **Rationale:** Preserves Play Store non-USB compatibility and enforces opt-in runtime USB permission without colliding with `UsbAttachTrampolineActivity`.

#### 5. `glasses/render/build.gradle.kts` (Create — Phase 4)
*   **Type / Scope:** Gradle Module Build Configuration
*   **Proposed Changes:** Apply `alias(libs.plugins.android.library)` and `id("spatialfin.android.library")`, set `namespace = "dev.spatialfin.glasses.render"` and `defaultConfig { testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner" }`. Production dependencies: only `implementation(projects.glasses)` and `implementation(libs.timber)`. Test dependencies: `testImplementation(libs.junit4)`, `androidTestImplementation(libs.androidx.test.ext.junit)`, and `androidTestImplementation(libs.androidx.test.runner)`. Zero `:player:core`, `media3-exoplayer`, `media3-ui`, Compose, or XR SDK dependencies.
*   **Rationale:** Keeps `:glasses:render` isolated from `:player:core`'s transitive `:data`/networking/FFmpeg/Hilt dependency graph while providing `staging` buildType parity and instrumented GPU test runner support.

#### 6. `glasses/render/src/main/AndroidManifest.xml` (Create — Phase 4)
*   **Type / Scope:** Android Manifest
*   **Proposed Changes:** Declare `<uses-feature android:glEsVersion="0x00030000" android:required="false" />`.
*   **Rationale:** Avoids tightening Play Store OpenGL filtering rules while allowing runtime GLES 3.0 detection.

#### 7. `player/beam/build.gradle.kts` (Modify — Phase 1: test deps; Phase 2: `:glasses`; Phase 3: `media3-effect`; Phase 4: `:glasses:render`)
*   **Type / Scope:** Gradle Module Build Configuration
*   **Proposed Changes:** Add `testImplementation(libs.kotlinx.coroutines.test)` and `testImplementation(libs.mockk)` (Phase 1), `implementation(projects.glasses)` (Phase 2), `implementation(libs.androidx.media3.effect)` (Phase 3), and `implementation(projects.glasses.render)` (Phase 4). Note: `player/core/build.gradle.kts` is **not** modified (`:player:core` remains UI-free with zero `media3-ui` or `media3-effect` dependencies).
*   **Rationale:** Keeps each phase's Gradle dependencies minimal while giving `:player:beam` unit tests coroutine/mock support.

#### 8. `shell/beam/build.gradle.kts` (Modify — Phase 2)
*   **Type / Scope:** Gradle Module Build Configuration
*   **Proposed Changes:** Add `implementation(projects.glasses)` in Phase 2 (`app/unified/build.gradle.kts` does **not** need `:glasses` because `ExternalDisplaySelector` resides in `:core`).
*   **Rationale:** Lets `BeamSettingsScreen` (`:shell:beam`) read live HID capabilities and trigger opt-in USB permission.

---

**Phase 1 — Universal DisplayPort Baseline, `BeamPlayerActivity` Decomposition & Lip-Sync**

#### 9. `settings/src/main/java/dev/jdtech/jellyfin/settings/domain/AppPreferences.kt` (Modify — Staged Across Phases 1–4)
*   **Type / Scope:** Device-Local Preferences Declarations (Raw Keys Only)
*   **Proposed Changes:** Declare raw `Preference` properties incrementally per phase (matching `homeRowLayout` / Companion JSON pattern; JSON parsing lives in domain coordinators, not `AppPreferences`):
    *   Phase 1: `glassesLockLandscapeMirroring` (`pref_glasses_lock_landscape_mirroring`), `glassesVirtualScale` (`pref_glasses_virtual_scale`), `audioRouteSyncProfilesJson` (`pref_audio_route_sync_profiles_json`).
    *   Phase 2: `glassesHidEnabled` (`pref_glasses_hid_enabled`), `glassesAutoDim` (`pref_glasses_auto_dim`), `glassesWearAutoPause` (`pref_glasses_wear_auto_pause`).
    *   Phase 3: `glassesForceSdrTonemap` (`pref_glasses_force_sdr_tonemap`), `glassesHpdModeSwitchEnabled` (`pref_glasses_hpd_mode_switch_enabled`), `glassesPreferredRefreshHz` (`pref_glasses_preferred_refresh_hz`), `glassesVerifiedModesJson` (`pref_glasses_verified_modes_json`).
    *   Phase 4: `glasses3DofMode` (`pref_glasses_3dof_mode`), `glassesCurvePreset` (`pref_glasses_curve_preset`).
    *   Exclude all 12 keys from `XR_PLAYER_PREF_KEYS` and `CompanionPreferenceSync`.
*   **Rationale:** Preserves `:xrplayer`'s 15-key allowlist, prevents cross-device Companion sync leakage, retains glasses preferences across Jellyfin logout wipes, avoids unused future-phase preferences, and keeps `AppPreferences.kt` free of JSON parsing and R8 `9.5.33` reflection keep rules.

#### 10. `core/src/main/java/dev/jdtech/jellyfin/core/diagnostics/CrashContextSnapshot.kt` (Modify — Phase 1)
*   **Type / Scope:** Crash Diagnostics Snapshot
*   **Proposed Changes:** Extend `updateContext(...)` and `format()` with nullable sanitized tokens `glassesState: String? = null`, `glassesRenderTier: String? = null`, and `glassesPidHex: String? = null` (`[0-9a-fA-F]{4}` or `"none"`), and clear all three inside `resetForTesting()`.
*   **Rationale:** Captures glasses runtime state in crash reports with zero USB serials or PII.

#### 11. `core/src/main/java/dev/spatialfin/unified/ExternalDisplaySelector.kt` (Create — Phase 1)
*   **Type / Scope:** Public-API External Display Selection & Panel Profile Helper
*   **Proposed Changes:**
    ```kotlin
    data class SelectedExternalDisplay(
        val displayId: Int,
        val width: Int,
        val height: Int,
        val refreshRateHz: Float,
        val pnpId: String?,
        val productId: String?,
        val isKnownSdrPanel: Boolean,
        val minAllowedWidth: Int,
        val minAllowedHeight: Int,
    )

    object ExternalDisplaySelector {
        fun selectExternalPresentationDisplay(displayManager: DisplayManager): Display?
        fun describe(display: Display, connectedUsbPid: Int? = null): SelectedExternalDisplay
        fun matchesSamePhysicalPanel(prev: SelectedExternalDisplay, candidate: Display, solePresentationDisplay: Boolean): Boolean
        fun shouldForceSdrToneMap(profile: SelectedExternalDisplay, prefMode: String): Boolean // "auto" -> isKnownSdrPanel; "on" -> true; "off" -> false
    }
    ```
    *   Query `getDisplays(DISPLAY_CATEGORY_PRESENTATION)` only; reject `DEFAULT_DISPLAY`, displays in `STATE_OFF`, displays lacking `FLAG_PRESENTATION` or setting `FLAG_PRIVATE`, and internal secondary displays (`display.deviceProductInfo?.connectionToSinkType == DeviceProductInfo.CONNECTION_TO_SINK_INTERNAL`, allowing `deviceProductInfo == null` for generic DP monitors/adapters).
    *   `isKnownSdrPanel` matches known Air-family `DeviceProductInfo` or connected USB PID (`0x0424`/`0x0428`/`0x0432`), ignoring `Display.getHdrCapabilities().supportedHdrTypes`. Sets `minAllowedWidth = 1920, minAllowedHeight = 1080` on Air 2 (`0x0428`) and Air 2 Pro (`0x0432`).
*   **Rationale:** Places fold-safe external display policy alongside `DeviceClassCapabilities` in `:core` using public API 31+ checks.

#### 12. `player/core/src/main/java/dev/jdtech/jellyfin/player/core/sync/AudioSubtitleSyncController.kt` (Modify — Phase 1)
*   **Type / Scope:** Local A/V Sync State Holder
*   **Proposed Changes:** Preserve existing single `audioOffsetMs` model, `MIN_AUDIO_OFFSET_MS = -5_000L..MAX_AUDIO_OFFSET_MS = 5_000L` bounds, and `setAudioOffsetMs` / `adjustAudioOffsetMs` semantics. Add `var retainAudioOffsetAcrossItems: Boolean = false` and `fun resetForNewItem()`, which clears `subtitleOffsetMs` to `0L` and retains `audioOffsetMs` only when `retainAudioOffsetAcrossItems == true` (otherwise clearing `audioOffsetMs` to `0L`, identical to `reset()`).
*   **Rationale:** Fixes Beam episode-transition lip-sync loss without altering XR/TV `reset()` semantics or `±5,000 ms` test contracts.

#### 13. `player/local/src/main/java/dev/jdtech/jellyfin/player/local/presentation/PlayerViewModel.kt` (Modify — Phase 1)
*   **Type / Scope:** Shared Player ViewModel Item-Transition Reset Sites
*   **Proposed Changes:** Update the seven item-load / episode-transition `syncController.reset()` call sites in `PlayerViewModel` to call `syncController.resetForNewItem()` (leaving explicit user `"Reset"` actions calling `reset()`).
*   **Rationale:** Preserves local audio-route offsets across episode transitions when `AudioRouteSyncProfileCoordinator` is attached on Beam while keeping XR and Android TV behavior unchanged (`retainAudioOffsetAcrossItems == false`).

#### 14. `player/core/src/main/java/dev/jdtech/jellyfin/player/core/sync/AudioRouteSyncProfileCoordinator.kt` (Create — Phase 1)
*   **Type / Scope:** Activity-Scoped Coarse Audio Route Observer, JSON Codec & Sync Binder
*   **Proposed Changes:**
    *   Define `enum class LocalAudioRouteClass { USB_AUDIO, BLUETOOTH, WIRED_HEADSET, SPEAKER }` and versioned `org.json.JSONObject` codec (`{"v":1,"routes":{...}}`, recovering cleanly from corrupt JSON).
    *   Resolve the active local route across API 31+ via `AudioManager.AudioDeviceCallback` + `AudioManager.getDevices(GET_DEVICES_OUTPUTS)` prioritized `USB > BLE/A2DP > WIRED > SPEAKER` on API 31–32, and `AudioManager.getAudioDevicesForAttributes(USAGE_MEDIA)` on API 33+ (falling back to `getDevices` if empty).
    *   Expose explicit lifecycle methods:
        `fun attach(scope: CoroutineScope, syncController: AudioSubtitleSyncController, loadJson: () -> String?, saveJson: (String) -> Unit)`
        and `fun detach()` (cancelling collector `Job`s, unregistering `AudioDeviceCallback`, and resetting `syncController.retainAudioOffsetAcrossItems = false`), plus `activeRouteState: StateFlow<AudioRouteSyncState>` (`routeClass`, `isSplitAvOwner`).
    *   On `attach(...)`, set `syncController.retainAudioOffsetAcrossItems = true`, collect `syncController.audioOffsetMs` with an `isApplyingRouteOffset` guard (persisting user edits while ignoring coordinator-driven route switches), and collect `SplitAvTheaterBridge.snapshot`.
    *   Suspend local route updates only when `val phase = SplitAvTheaterBridge.snapshot.value?.phase; phase != null && phase != TheaterSessionPhase.IDLE && phase != TheaterSessionPhase.FOLDED_BACK_LOCAL` (active Split-A/V sessions) and emit `AV_SYNC_ROUTE` transition logs.
*   **Rationale:** Avoids collecting or hashing device names and Bluetooth MAC addresses, supports API 31+, prevents lifecycle leaks between `@Singleton` observers and per-`PlayerViewModel` sync controllers, restores local sync on `FOLDED_BACK_LOCAL`, and satisfies `ArchitectureGuardsTest`.

#### 15. `player/beam/src/main/AndroidManifest.xml` (Modify — Phase 1)
*   **Type / Scope:** Activity Manifest Configuration
*   **Proposed Changes:** Append `|density` to `BeamPlayerActivity`'s `android:configChanges` attribute.
*   **Rationale:** Prevents fold/unfold DPI shifts on foldables from recreating `BeamPlayerActivity` and tearing down `Presentation`.

#### 16. `player/beam/src/main/java/dev/jdtech/jellyfin/player/beam/BeamPlayerActivity.kt` (Modify — Phase 1; Phase 3 extras & Gate-3a hook)
*   **Type / Scope:** Phone/Glasses Player Activity (Monolith Decomposition)
*   **Proposed Changes:**
    *   Phase 1: Extract presentation, touchpad, HUD, control sheet, display state machine, and session binding into sibling files `#17–#22`; make `BeamPlayerDialog` `internal` and add `BeamPlayerDialog.GlassesControl`.
    *   Phase 1: Delete private `isNativeGlassesDevice()` (`:1071`) and read `context.deviceCapabilities().isNativeGlassesDevice`.
    *   Phase 1: Gate PiP auto-enter (`setAutoEnterEnabled(!isProjectingExternal && isPlaying)`), centralize brightness ownership (`applyTouchpadBrightness(dim: Boolean)`) with unconditional `BRIGHTNESS_OVERRIDE_NONE` restoration on `PhoneSurfaceMode.ACTIVE_CONTROLS`, `hasPhoneModalOpen`, `"Video: Phone"`, `onPause`, `onStop`, and `onDestroy`, and fix `resetAutoHide` (`autoHideTrigger++`) guarded on `!hasPhoneModalOpen && !isScrubbing && isPlaying`.
    *   Phase 1: Route `onResume()` (`:709`) and `onStop()` (`:756`) through `BeamGlassesSessionBinder`'s `PauseOwner` arbiter so lifecycle resume never overrides `PauseOwner.WEAR_SENSOR` or `PauseOwner.HPD_SWITCH` and `onStop()` does not overwrite `viewModel.playWhenReady` while `PauseOwner.HPD_SWITCH` is active.
    *   Phase 3: Declare `const val EXTRA_VIDEO_3D_FORMAT = "video3DFormat"` and optional `video3DFormat: String? = null` on `createIntent`, `createIntentForUri`, `createIntentForLocalMedia`, `createIntentForNetworkMedia`, `createIntentForUniversalMedia`, and `createIntentForSpatialItem` (defaulting `video3DFormat = video3DFormat ?: (item as? SpatialFinMovie)?.video3DFormat`); extract `EXTRA_VIDEO_3D_FORMAT` in `applyIntent()` to seed `BeamPresentationHost` / `StereoModeDetector.detectLayout(...)` as fallback to `currentPlayerItem?.video3DFormat`.
    *   Phase 3 (confirmed required by Gate 3a for HDR10 PQ on `yogi`): Inside `replacePlayerForBeamSubtitles()` (Beam's custom `ExoPlayer` / `DefaultRenderersFactory` builder), override `DefaultRenderersFactory.buildVideoRenderers(...)` to install `SdrTargetMediaCodecVideoRenderer`.
*   **Rationale:** Decomposes the 3,779-LOC Activity into unit-testable components and fixes verified Phase 1 lifecycle, PiP, brightness, `PauseOwner`, and Phase 3 metadata/HDR hooks.

#### 17. `player/beam/src/main/java/dev/jdtech/jellyfin/player/beam/BeamPresentationHost.kt` (Create — Phase 1; Extended in Phases 2–4)
*   **Type / Scope:** External `Presentation` & Render-Tier Surface Host
*   **Proposed Changes:**
    *   **Phase 1:**
        *   Observe `ExternalDisplaySelector` + Phase 1 `GlassesDisplayStateMachine` (`PhoneOnly ↔ ExternalActive`); bind `android.app.Presentation` in `DisposableEffect(activeDisplayId, renderTier, player, hostActivity)`.
        *   Pin `presentation.window.attributes.preferredDisplayModeId` to a `display.supportedModes` entry with `physicalWidth >= 1920 && physicalHeight >= 1080` on Air 2 (`0x0428`) and Air 2 Pro (`0x0432`).
        *   In `onDispose`, detach `externalPlayerView?.player = null`, execute synchronous `exoPlayer.setVideoSurface(null)`, and call `presentation.dismiss()`.
        *   Render Tier 0 (`PlayerView` backed by `SurfaceView`, `Modifier.fillMaxSize(scale)` in `[0.75f, 1.0f]` for 2D over `#000000`), clamp `LibassRenderer.resize(eyeW, eyeH)` to single-eye `<= 1920x1080`, and host `BeamGlassesHud` natively inside `Presentation`.
    *   **Phase 3:**
        *   Enforce DRM Tier 0 guard (`Format.drmInitData != null` forces Tier 0 with HUD notice).
        *   Route `>= 16:9` per-eye HSBS (`width = 3840`, `height = round(3840 / fullSbsAspect).coerceAtMost(1080)`, `RESIZE_MODE_FILL`) and FSBS (`RESIZE_MODE_FIT`) on Tier 0; route OU→SBS, `< 16:9` HSBS/FSBS, and Gate-3a SDR tone-mapping fallback to Tier 1 (`stop() → setVideoEffects(...) → prepare() → seekTo(savedPosMs)` on seekable streams while preserving `firstFrameRendered` and fencing Split-A/V).
        *   In `3840x1080` Full-SBS, set `externalPlayerView.subtitleView?.visibility = View.GONE`, subscribe `Player.Listener.onCues(CueGroup)` (clearing cues on track change, `useLibass == true`, or `!visualSubtitlesEnabled`), and drive `LibassRenderer.setSurfaceSink(presenter)` + `:player:xr`'s `XrSurfaceCueRenderer` into `SubtitleSurfacePresenter.create(canvasWriter = StereoDualEyeCanvasWriter(...))` on one transparent overlay `Surface` inside `Presentation`.
        *   On attach or unexpected `onDisplayChanged` showing `1280x720@60` on Air 2 / Air 2 Pro, trigger (when HID-connected) or offer a stateless `1920x1080@60` reset.
    *   **Phase 4:**
        *   Activate Tier 2 (`:glasses:render` `GlassesCinemaCompositor`) when `pref_glasses_3dof_mode != "off" || pref_glasses_curve_preset != "flat"`, clearing `setVideoEffects(emptyList())`, passing raw geometry arrays from `:player:xr`'s `CurvedSurfaceMeshBuilder.generateCylindricalMeshData(...)`, binding `exoPlayer.setVideoSurface(compositor.videoSurface)`, and attaching `SubtitleSurfacePresenter` (`CpuSubtitleSurfaceCanvasWriter`) + `XrSurfaceCueRenderer` + `LibassRenderer.setSurfaceSink(presenter)` to `compositor.subtitleSurface`.
        *   On Tier 2 teardown (`surfaceDestroyed`, tier change, or `THERMAL_STATUS_SEVERE`), detach producers (`libassRenderer.setSurfaceSink(null)`, `presenter.detachSurface()`, `exoPlayer.setVideoSurface(null)`) **before** stopping the compositor thread.
*   **Rationale:** Eliminates `onDisplayChanged` churn, `MediaCodec` surface leaks, CinemaScope HSBS vertical stretch, `< 16:9` stereo diplopia, DRM `SurfaceTexture` failures, Tier 2 teardown deadlocks, and oversized `3840x1080` `libass` bitmap allocations.

#### 18. `player/beam/src/main/java/dev/jdtech/jellyfin/player/beam/BeamTouchpadOverlay.kt` (Create — Phase 1; Phase 4 Two-Finger Recenter Hook)
*   **Type / Scope:** Phone 3-Tier Touchpad & Pocket Lock UI
*   **Proposed Changes:** Implement `PhoneSurfaceMode` (`ACTIVE_CONTROLS`, `OLED_BLACKOUT_TOUCHPAD`, `POCKET_LOCK`):
    *   `#000000` background with `0.01f` brightness in `OLED_BLACKOUT_TOUCHPAD` and `POCKET_LOCK`.
    *   `Modifier.systemGestureExclusion` over a 200 dp mid-edge vertical strip + 32 dp software edge dead zones.
    *   Single unified `awaitEachGesture` recognizer tracking peak `maxPointerCount` per gesture sequence in `OLED_BLACKOUT_TOUCHPAD`:
        *   `maxPointerCount == 1`: horizontal drag → seek (feeding glasses scrub toast and `isScrubbing`); right-half vertical drag → volume (routed through Split-A/V volume arbiter with step-throttling for `"cec"` mode and a HUD toast for `"hardware_fixed"`, left-half vertical drag no-op); double-tap left/right → seek by configured increment; single tap → wake `ACTIVE_CONTROLS`. Disable `Universal` vertical swipe while active.
        *   `maxPointerCount == 2` (Phase 4): short two-finger tap → `ResetScreenPlacement` yaw/pitch recenter without waking `ACTIVE_CONTROLS` even on staggered finger lift.
    *   In `POCKET_LOCK`: intercept and discard single taps, drags, and system Back events (`BackHandler`); stray touches briefly display a dim, jittered (`±12 dp`) localized `1.2 s` hold target or slider for `1.5 s`. Hardware volume keys remain active.
*   **Rationale:** Prevents OLED glare, burn-in, Predictive Back exits, Split-A/V volume mismatches, single/double/two-finger gesture collisions, and accidental pocket inputs.

#### 19. `player/beam/src/main/java/dev/jdtech/jellyfin/player/beam/BeamGlassesHud.kt` (Create — Phase 1)
*   **Type / Scope:** Non-Interactive Glasses Overlay Composables
*   **Proposed Changes:** Implement `StereoAwareHudContainer(isFullSbs: Boolean, safeInsetHorizontal: Float = 0.06f, safeInsetVertical: Float = 0.05f, content: @Composable () -> Unit)` rendering once in 2D and duplicating side-by-side (`Row` of two equal `Modifier.weight(1f)` clipped slots) in `3840x1080` Full-SBS. Host buffering spinner, seek toast, `PlayerPauseOverlay` (visible when `firstFrameRendered && !isPlaying && !hasPhoneModalOpen`), `VoiceOrbOverlay`, `PlaybackStatsOverlay(showCloseButton = false)`, Split-A/V external HUD status snapshot (`extTheaterSnapshot`) recovery pill, error card, `"MV-HEVC · 2D Fallback"` / `"3D display mode unavailable — playing 2D"` / `"3DoF paused: device warm"` / DRM notices, and `"Check phone for options"`.
*   **Rationale:** Keeps playback status legible inside darkened lenses across all tiers and duplicates HUD slots per eye in Full-SBS 3D to prevent eye-splitting.

#### 20. `player/beam/src/main/java/dev/jdtech/jellyfin/player/beam/BeamGlassesControlSheet.kt` (Create — Phase 1; Extended in Phases 2–4)
*   **Type / Scope:** Phone-Side Glasses Control Sheet (`BeamPlayerDialog.GlassesControl`)
*   **Proposed Changes:** Expose capability-gated controls in a single phone-side sheet:
    *   Phase 1: `"Video: Glasses / Phone"` toggle, `75%–100%` 2D scale slider (disabled during Tier 0/1 Full-SBS), Pocket Lock trigger, and coarse audio-route lip-sync status (or Split-A/V Theater Room timing badge).
    *   Phase 2: OLED brightness slider, electrochromic tint presets (`Auto` / `Clear` / `Low` / `Medium` / `Dark`), wear-sensor pause-only toggle, or `"Grant / Retry XREAL Permission"` button.
    *   Phase 3: 3D layout override (`Auto`, `2D`, `Half-SBS`, `Full-SBS`, `Half-OU`, `Full-OU`), session-ephemeral stereo subtitle depth slider (`0..5`), and verified HPD refresh/3D mode selector.
    *   Phase 4: 3DoF mode (`Off` / `Smooth Follow` / `Body Anchor`), yaw recenter button (`ResetScreenPlacement`), and curve preset (`Flat` / `Subtle` / `Cinema` / `Deep`).
*   **Rationale:** Centralizes glasses controls in a single sheet instead of expanding the core player HUD.

#### 21. `player/beam/src/main/java/dev/jdtech/jellyfin/player/beam/BeamGlassesSessionBinder.kt` (Create — Phase 1; Extended in Phases 2–4)
*   **Type / Scope:** Session Arbitration, `PauseOwner` & Tint Precedence Coordinator
*   **Proposed Changes:**
    *   Phase 1: Manage `pauseOwners: MutableSet<PauseOwner>` (`USER`, `WEAR_SENSOR`, `HPD_SWITCH`, `LIFECYCLE_STOP`) gating `BeamPlayerActivity.onResume()` and preserving `wasPlayingBeforeHpd` across `onStop()`; attach/detach `AudioRouteSyncProfileCoordinator` to main-process `AppPreferences` (suppressing local-route persistence while Split-A/V owns audio); update `CrashContextSnapshot` + `GlassesPlaybackTelemetry`.
    *   Phase 2: Enforce the electrochromic tint precedence order in Technical Plan §5 (using unified `hasPhoneModalOpen`); execute opt-in wear-sensor pause-only (`>= 1,500 ms` off-face debounce, setting `viewModel.playWhenReady = false` and latching `PauseOwner.WEAR_SENSOR` until explicit user `play()`, suppressed in SyncPlay, Split-A/V, or Phone output); dispatch `PlayerSessionController.onGlassesAction` (including inverted-polarity passthrough voice mapping `tint = 1.0f - opacity` with quantization cutoffs `< 0.125f` → `CLEAR`, `< 0.5f` → `LOW`, `< 0.85f` → `MEDIUM`, else `DARK`).
*   **Rationale:** Keeps cross-cutting arbitration outside Compose UI for deterministic JVM unit testing.

#### 22. `player/beam/src/main/java/dev/jdtech/jellyfin/player/beam/glasses/GlassesDisplayStateMachine.kt` (Create — Phase 1; HPD States Added in Phase 3)
*   **Type / Scope:** External Display & HPD-Resilient Mode State Machine (`:player:beam`)
*   **Proposed Changes:**
    *   Phase 1: Implement `PhoneOnly ↔ ExternalActive` transitions backed directly by `ExternalDisplaySelector` (`:core`), `AppPreferences` (`:settings`), and `"Video: Glasses / Phone"` output toggling.
    *   Phase 3: Add `ModeSwitchPending`, `VerifyingMode`, `RollbackPending`, and `ExternalUnusable` states; direct `org.json.JSONObject` codec for `pref_glasses_verified_modes_json` exposing `verifiedModesForCurrentHost(): Set<String>`, `removeVerifiedMode(modeKey: String)`, and `clearVerifiedModesForCurrentHost()`; off-main-thread (`Dispatchers.IO`) `PlayerLaunchBreadcrumbs.markPending(context, phase)` and unconditional `PlayerLaunchBreadcrumbs.clear(context)` on `ExternalActive`, `PhoneOnly`, `ExternalUnusable`, or destroy; `6,000 ms` reconnect timeout; exact `WxH@Hz` (`±1.5 Hz`) verification; out-of-band `10 s` probe countdown (explicit `"Keep Mode"` confirmation); automatic rollback to `1920x1080@60` (max 2 attempts → `ExternalUnusable`); and `GLASSES_HPD` logging with `switchTxId`.
*   **Rationale:** Places display orchestration in `:player:beam` where `:core`, `:settings`, `:player:core`, and `:glasses` are direct dependencies, eliminating the broken `:glasses -> :core` edge and artificial persistence adapters while ensuring Phase 1 compiles cleanly.

#### 23. `player/local/src/main/java/dev/jdtech/jellyfin/player/local/presentation/PlaybackStatsCollector.kt` (Modify — Phase 1)
*   **Type / Scope:** Playback Diagnostics Snapshot Model
*   **Proposed Changes:** Add `data class GlassesPlaybackTelemetry(val displaySummary: String, val renderTier: String, val colorPipeline: String, val hidStatus: String, val tintAndBrightness: String?, val imuSummary: String?, val audioRouteSync: String)` and nullable `val glassesTelemetry: GlassesPlaybackTelemetry? = null` to `PlaybackStatsSnapshot`, populated via optional `glassesTelemetryOverride` on `buildSnapshot(...)` / `buildSnapshotFromInputs(...)`.
*   **Rationale:** Surfaces live display, render-tier, HID, IMU, and route-sync diagnostics with zero overhead when hidden or when glasses are absent.

#### 24. `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/PlaybackStatsOverlay.kt` (Modify — Phase 1)
*   **Type / Scope:** Shared Diagnostics Overlay Composable
*   **Proposed Changes:** Add `showCloseButton: Boolean = true` (hiding the interactive `"Close"` `TextButton` on glasses HUDs), forward `glassesTelemetryOverride` in `rememberPlaybackStatsSnapshot(...)`, and render a compact 3–4 line `"Glasses"` section (using a side-by-side 2-column layout when both Theater Audio and Glasses sections are active) when `snapshot.glassesTelemetry != null`.
*   **Rationale:** Reuses SpatialFin's shared diagnostics card across phone, glasses, XR, and TV without dead buttons or `1920x1080` vertical clipping.

#### 25. `app/unified/src/main/java/dev/spatialfin/unified/UnifiedMainActivity.kt` (Modify — Phase 1; Phase 3 Intent Extra)
*   **Type / Scope:** Main App Activity Orientation & Intent Dispatch
*   **Proposed Changes:**
    *   Phase 1: Update `applyPhoneOrientation()` to call `ExternalDisplaySelector.selectExternalPresentationDisplay(displayManager)` (`:core`), default to `ActivityInfo.SCREEN_ORIENTATION_USER` in Extended mode unless `pref_glasses_lock_landscape_mirroring == true`, and re-run `applyPhoneOrientation()` from `onDisplayChanged` and an observer on `pref_glasses_lock_landscape_mirroring`.
    *   Phase 3: Pass `video3DFormat = ViewVideoPolicy.resolveStereoLayout(displayName)` into `BeamPlayerActivity.createIntentForUri(...)` (`UnifiedMainActivity.kt:504`).
*   **Rationale:** Enables portrait library browsing in Extended mode, fixes foldable dual-display orientation glitches, and propagates `ACTION_VIEW` 3D layout metadata without creating a Phase 1 → Phase 3 compile dependency.

#### 26. `shell/beam/src/main/java/dev/spatialfin/beam/BeamSettingsScreen.kt` (Modify — Phase 1; Extended in Phases 2–4)
*   **Type / Scope:** Phone/Beam Settings UI
*   **Proposed Changes:** Add `"external_glasses"` (`"External display & glasses"`) to `BEAM_SETTINGS_CATEGORIES` and filter it out when `context.deviceCapabilities().isNativeGlassesDevice == true` in **both** `showHubGrid` and `matchingCategories`. Stage settings controls and DI access incrementally by phase:
    *   Phase 1 (`AppPreferences` only): Mirroring landscape lock, default 2D scale, coarse audio-route lip-sync viewer/reset.
    *   Phase 2 (adds `BeamGlassesEntryPoint` for `GlassesBridgeManager` + `GlassesUsbPermissionCoordinator`): Opt-in `pref_glasses_hid_enabled`, live connection/firmware status, `"Grant / Retry XREAL Permission"`, auto electrochromic dimming, opt-in wear-sensor pause-only.
    *   Phase 3 (adds `GlassesDisplayStateMachine` via `BeamGlassesEntryPoint`): HDR→SDR mode (`"auto" | "on" | "off"`), opt-in `pref_glasses_hpd_mode_switch_enabled`, `"Test 72 Hz / 120 Hz / 3D modes"` out-of-band probe button (launching `GlassesModeProbePresentation` `#40` + phone `AlertDialog` `10 s` countdown with explicit `"Keep Mode"` button), and verified-modes list (`verifiedModesForCurrentHost()`) + `"Clear verified modes"` reset (`clearVerifiedModesForCurrentHost()`).
    *   Phase 4: 3DoF mode (`Off` / `Smooth Follow` / `Body Anchor`) and screen curve preset (`Flat` / `Subtle` / `Cinema` / `Deep`).
*   **Rationale:** Centralizes opt-in consent, permission retry, and out-of-band mode verification per phase without affecting Beam Pro or TV settings.

---

**Phase 2 — Opt-In XREAL Air USB HID Control Plane & Voice Actions *(Gate 2a Verified)***

#### 27. `glasses/src/main/java/dev/spatialfin/glasses/GlassesHardwareBridge.kt` (Create — Phase 2; Extended in Phases 3 & 4)
*   **Type / Scope:** Hardware Abstraction, `GlassesBridgeManager` & Generic Fallback
*   **Proposed Changes:**
    *   Phase 2: Define `GlassesHardwareBridge` (`state`, `capabilities`, `wearState`, `setBrightness`, `setTint`, `isConnectionHealthy`, `detach`), `GlassesCapabilities`, `GlassesHardwareState`, `GlassesTintLevel`, `WearState`, `GlassesCommandResult`, `GlassesTelemetryCounters`, `GenericDisplayPortBridge`, and `GlassesBridgeManager : GlassesHardwareBridge` (gating delegation on injected `isEligibleHost: () -> Boolean`, `pref_glasses_hid_enabled`, PID allowlist, USB permission, and firmware handshake; scanning `usbManager.deviceList.values` on `acquireReceiver()`, opt-in enable, and `onAppUnlocked()`).
    *   Phase 3: Add `GlassesDisplayMode` and `suspend fun requestDisplayMode(mode: GlassesDisplayMode, switchTxId: String): GlassesCommandResult`.
    *   Phase 4: Add `interface HeadPoseSource : AutoCloseable`, `MutableHeadPose`, and `fun acquireImuStream(): HeadPoseSource?`.
*   **Rationale:** Provides one capability-driven bridge contract with zero unused future-phase signatures in Phase 2.

#### 28. `glasses/src/main/java/dev/spatialfin/glasses/xreal/XrealAirProtocol.kt` (Create — Phase 2)
*   **Type / Scope:** XREAL Air `MI_04` HID Wire Codec
*   **Proposed Changes:** Define `XREAL_VENDOR_ID = 0x3318`, `ALLOWED_AIR_PRODUCT_IDS = setOf(0x0424, 0x0428, 0x0432)`, and `fun isAllowedAirDevice(device: UsbDevice): Boolean`. Implement the Gate 2a-verified `MI_04` `0xFD` packet framing and IEEE 802.3 CRC32-LE codec (`len = 17 + payloadLen`, RX status `[22]`, data `[23..5+len)`) covering firmware reads (`0x26` MCU, `0x16` DP, `0x21` DSP), OLED brightness (`0x03`/`0x04`, steps `0..8`, `0` = lowest visible luminance), 4-gear electrochromic tint (`0xB0`/`0xB1`/`0xB2`, gears `0..3` for `CLEAR`/`LOW`/`MEDIUM`/`DARK` on `0x0432`), async proximity/link events (`0x6C04`, `0x6C18`), and (Phase 3) `0x07`/`0x08` `u32-LE` display mode switching (`1`/`5`/`10`/`11`/`3`/`4`).
*   **Rationale:** Keeps binary wire framing deterministic and unit-testable against Gate 2a captured byte fixtures.

#### 29. `glasses/src/main/java/dev/spatialfin/glasses/xreal/XrealAirHidBridge.kt` (Create — Phase 2; Extended in Phases 3 & 4)
*   **Type / Scope:** XREAL USB HID `GlassesHardwareBridge` Implementation
*   **Proposed Changes:** Serialized `MI_04` dispatcher (`Dispatchers.IO.limitedParallelism(1)`), `1,000 ms` connect handshake, `500 ms` command timeout, 3-failure circuit breaker falling back to `GenericDisplayPortBridge`, `isConnectionHealthy(): Boolean`, `onAppLocked()` teardown (clear tint + close active IMU stream + detach), and `30 s` aggregated `GLASSES_HID` counter logging. In Phase 4, implement lazy `MI_03` handoff via `acquireImuStream(): HeadPoseSource?`.
*   **Rationale:** Serializes MCU I/O without concurrent transfers, bounds handshake and command timeouts, and replaces per-packet logs with `30 s` counter summaries.

#### 30. `glasses/src/main/java/dev/spatialfin/glasses/usb/GlassesUsbPermissionCoordinator.kt` (Create — Phase 2)
*   **Type / Scope:** Opt-In Runtime USB Permission & Lifecycle Coordinator
*   **Proposed Changes:**
    *   Declare `ACTION_GLASSES_USB_PERMISSION = "dev.spatialfin.action.GLASSES_USB_PERMISSION"` and `PERMISSION_REQUEST_CODE = 0x5347` (disjoint from `UsbVolumeLifecycleCoordinator`'s `0x5346`).
    *   Build explicit-package `FLAG_MUTABLE` `PendingIntent` and bracket `usbManager.requestPermission(...)` with a `(Boolean) -> Unit` grace hook (wired in `#31` to `:settings`'s `SystemModalGraceHook`) guarded per request by an `AtomicBoolean` release token + `15 s` watchdog + immediate token release on coordinator/Activity disposal.
    *   Register the permission receiver using framework `Context.RECEIVER_NOT_EXPORTED` when `Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU` (2-arg `registerReceiver` on API 31–32, avoiding an `androidx.core` dependency) and re-validate `XrealAirProtocol.isAllowedAirDevice(extraDevice)` in `onReceive`.
    *   Provide ref-counted `acquireReceiver()` / `releaseReceiver()` for `ACTION_USB_DEVICE_ATTACHED` (scanning `usbManager.deviceList.values` on acquire), keep `ACTION_USB_DEVICE_DETACHED` registered on `applicationContext` while connected, and expose `retryPermissionRequest()`.
*   **Rationale:** Prevents App Lock self-lockout, satisfies API 34+ broadcast/PendingIntent security rules without adding `androidx.core` to `:glasses`, prevents leaked USB handles after detach, and avoids colliding with USB Mass Storage or XREAL One.

#### 31. `player/beam/src/main/java/dev/jdtech/jellyfin/player/beam/BeamGlassesDiModule.kt` (Create — Phase 2; Extended in Phase 3)
*   **Type / Scope:** Hilt DI Bindings & Settings EntryPoint
*   **Proposed Changes:**
    *   Phase 2: `@Module @InstallIn(SingletonComponent::class)` binding `GlassesHardwareBridge` to singleton `GlassesBridgeManager` (injecting `isEligibleHost = { appPreferences.isMainProcess && caps.isPhone && !caps.isNativeGlassesDevice }`, performing zero eager USB I/O when ineligible), bridging `:settings`'s `SystemModalGraceHook` (`SystemModalGraceState`) into `GlassesUsbPermissionCoordinator`, subscribing to `:settings`'s `AppLockObserver` to invoke `GlassesBridgeManager.onAppLocked()` / `onAppUnlocked()`, and exposing `@EntryPoint @InstallIn(SingletonComponent::class) interface BeamGlassesEntryPoint` for `BeamSettingsScreen` (`:shell:beam`). Note: `AudioRouteSyncProfileCoordinator` is Activity-scoped (not `@Singleton`), created and attached/detached by `BeamGlassesSessionBinder`.
    *   Phase 3: Expose `GlassesDisplayStateMachine` on `BeamGlassesEntryPoint` for `BeamSettingsScreen`'s out-of-band mode probe and verified-modes management.
*   **Rationale:** Connects `:glasses` to Hilt and `:settings` hooks without adding Hilt, `:core`, or `:settings` dependencies to `:glasses`.

#### 32. `player/session/src/main/java/dev/jdtech/jellyfin/player/session/voice/XrPlayerAction.kt` (Modify — Phase 2)
*   **Type / Scope:** Voice Action Sealed Hierarchy
*   **Proposed Changes:** Add four sealed subtypes: `SetGlassesBrightness(val levelFraction: Float)`, `AdjustGlassesBrightness(val delta: Float)`, `SetGlassesTint(val level: String)`, and `SetGlasses3DofMode(val mode: String)` (reusing existing `ResetScreenPlacement` for yaw recenter).
*   **Rationale:** Separates glasses brightness, tint, and 3DoF voice actions without duplicating `ResetScreenPlacement`.

#### 33. `player/session/src/main/java/dev/jdtech/jellyfin/player/session/voice/PlayerSessionController.kt` (Modify — Phase 2)
*   **Type / Scope:** Shared Voice Action Dispatcher
*   **Proposed Changes:** Add optional `private val onGlassesAction: (suspend (XrPlayerAction) -> String?)? = null`. Route the 4 new glasses `XrPlayerAction` variants through `onGlassesAction?.invoke(action) ?: "Glasses controls are not active"`. Route all four passthrough actions (`ReportPassthroughStatus`, `SetPassthrough`, `TogglePassthrough`, `SetPassthroughOpacity`) through `onGlassesAction?.invoke(action)` first when non-null before falling back to existing XR defaults. Guard `AdjustAudioOffset` and `ResetSyncOffsets` when Split-A/V owns audio (`viewModel.splitAvAudioDisabled == true`) so voice sync commands do not overwrite local route profiles.
*   **Rationale:** Keeps `:player:session` glasses-agnostic, handles the passthrough voice family consistently, and prevents voice sync commands from corrupting local route profiles during Split-A/V.

#### 34. `player/beam/src/main/java/dev/jdtech/jellyfin/player/beam/voice/BeamVoiceAi.kt` (Modify — Phase 2)
*   **Type / Scope:** Beam Keyword & LLM Voice Parser
*   **Proposed Changes:** Add keyword matchers accepting bare integers or optional `"percent"` after `"brightness"` (accounting for `BeamCommandCoordinator.parse()` stripping `%`), plus Gemini JSON action mappings for `set_glasses_brightness`, `adjust_glasses_brightness`, `set_glasses_tint` (`clear|low|medium|dark`), `set_glasses_3dof_mode` (`off|smooth_follow|body_anchor`), and `"recenter screen"` → `ResetScreenPlacement`.
*   **Rationale:** Disambiguates OLED brightness vs. electrochromic tint commands and avoids the `%`-stripping bug.

---

**Phase 3 — 3D Stereo Pipeline, Unified Stereo Subtitles & Gated HPD Mode Switching *(Gate 3a Verified)***

#### 35. `player/core/src/main/java/dev/jdtech/jellyfin/player/core/domain/models/PlayerItem.kt` (Modify — Phase 3)
*   **Type / Scope:** Core Playback Domain Model
*   **Proposed Changes:** Add `val video3DFormat: String? = null` to `@Parcelize data class PlayerItem`.
*   **Rationale:** Carries Jellyfin/local/external 3D metadata into `BeamPlayerActivity` and `StereoModeDetector`.

#### 36. `player/local/src/main/java/dev/jdtech/jellyfin/player/local/domain/PlaylistManager.kt` (Modify — Phase 3)
*   **Type / Scope:** Playlist Item Builder
*   **Proposed Changes:** Populate `video3DFormat = (this as? SpatialFinMovie)?.video3DFormat` inside `SpatialFinItem.toPlayerItem(...)` (offline downloaded 3D items fall back to filename heuristics without a Room migration).
*   **Rationale:** Propagates Jellyfin 3D movie metadata across launches and playlist navigation.

#### 37. `app/unified/src/main/java/dev/spatialfin/unified/ViewVideoPolicy.kt` (Modify — Phase 3)
*   **Type / Scope:** `ACTION_VIEW` Stereo Layout Policy
*   **Proposed Changes:** Add `fun resolveStereoLayout(displayName: String): String` returning `"mono" | "hsbs" | "fsbs" | "hou" | "fou" | "multiview"` (called by `UnifiedMainActivity.launchViewVideoIntent`; `PlaybackLauncher.kt` is XR-only and remains unmodified).
*   **Rationale:** Propagates filename-inferred stereo layout hints from external `"Open with"` intents into `BeamPlayerActivity.createIntentForUri`.

#### 38. `player/core/src/main/java/dev/jdtech/jellyfin/player/core/StereoModeDetector.kt` (Modify — Phase 3)
*   **Type / Scope:** Stereo Format Classifier
*   **Proposed Changes:** Keep `StereoMode` and `detect(...)` unchanged for `:player:xr`. Add `enum class StereoLayout { MONO, HALF_SBS, FULL_SBS, HALF_OU, FULL_OU, MULTIVIEW }` and `detectLayout(title, video3DFormat, sourceNames, videoCodecs, frameWidth = 0, frameHeight = 0, pixelWidthHeightRatio = 1f)` defaulting generic SBS/OU to `HALF_SBS`/`HALF_OU` pre-decode and using `>= 2.6f` (FSBS) and `<= 1.35f` (FOU) once `VideoSize` arrives.
*   **Rationale:** Classifies `4:3` FSBS and `2.39:1` FOU alongside `16:9` titles without changing `:player:xr` behavior.

#### 39. `player/core/src/main/java/dev/jdtech/jellyfin/player/core/video/MultiviewDecoderProbe.kt` (Create — Phase 3)
*   **Type / Scope:** Hardware Codec Capability Probe
*   **Proposed Changes:** Lazily inspect `MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos` (via an injectable provider for JVM unit tests) once per process and return `true` in `supportsHardwareMultiviewHevc(): Boolean` iff any `MediaCodecInfo` satisfies `!info.isEncoder && !info.isSoftwareOnly && info.supportedTypes.any { it.equals("video/mv-hevc", ignoreCase = true) }` (guarded on API 29+, always satisfied at `minSdk 31`).
*   **Rationale:** Uses verified Android SDK codec metadata (`"video/mv-hevc"` MIME type, since `CodecProfileLevel` has no multiview HEVC constant) to avoid silent MV-HEVC failures and unnecessary HPD switches on phones like `yogi`.

#### 40. `shell/beam/src/main/java/dev/spatialfin/beam/GlassesModeProbePresentation.kt` (Create — Phase 3)
*   **Type / Scope:** Out-of-Band Settings Mode Verification Presentation (`:shell:beam`)
*   **Proposed Changes:** Static `android.app.Presentation` test card displaying target `WxH@Hz` and stereo alignment crosshairs on the external `Display` during Settings → `"Test 72 Hz / 120 Hz / 3D modes"`, paired with a phone `AlertDialog` `10 s` countdown requiring an explicit `"Keep Mode"` tap.
*   **Rationale:** Isolates out-of-band display probing from `BeamPlayerActivity` and ensures an unviewable black panel cannot be confirmed accidentally.

#### 41. `player/beam/src/main/java/dev/jdtech/jellyfin/player/beam/video/StereoRepackGlEffect.kt` (Create — Phase 3)
*   **Type / Scope:** Tier 1 Media3 `GlEffect` (`:player:beam`)
*   **Proposed Changes:** Implement `StereoRepackGlEffect(layout: StereoLayout, videoAspect: Float) : GlEffect` (`SingleFrameGlShaderProgram`) handling both `HALF_OU`/`FULL_OU` → `3840x1080` Full-SBS repacking and `< 16:9` per-eye `HALF_SBS`/`FULL_SBS` centered pillarboxing inside `[0..1919]` and `[1920..3839]`.
*   **Rationale:** Keeps `media3-effect` out of `:player:core` and handles both OU repacking and `< 16:9` stereo pillarboxing in one shader program.

#### 42. `player/beam/src/main/java/dev/jdtech/jellyfin/player/beam/video/SdrTargetMediaCodecVideoRenderer.kt` (Create — Phase 3, Confirmed Required by Gate 3a)
*   **Type / Scope:** HDR→SDR MediaCodec Video Renderer (`:player:beam`)
*   **Proposed Changes:** Confirmed required by Gate 3a (`c2.google.hevc.decoder` honors `KEY_COLOR_TRANSFER_REQUEST` for HLG `→ SDR/BT.709` in hardware but ignores it for HDR10 PQ `→ PQ/BT.2020`). Override `MediaCodecVideoRenderer.getMediaFormat(...)` to set `MediaFormat.KEY_COLOR_TRANSFER_REQUEST = MediaFormat.COLOR_TRANSFER_SDR_VIDEO` when `shouldRequestSdrTransfer()` is `true`; inspect `KEY_COLOR_TRANSFER` in `onOutputFormatChanged`, memoizing rejected **`(decoderName, inputColorTransfer)`** pairs in a process-scoped in-memory `Set<String>` (so HLG stays zero-copy on Tier 0 while HDR10 PQ pre-arms Media3 `1.11.1`'s `DefaultVideoFrameProcessor` SDR tone-mapping before `prepare()` on subsequent launches, or falls back via fenced `stop() → prepare()` on seekable first-observation streams).
*   **Rationale:** Consolidates HDR→SDR onto one verified pipeline while keeping hardware HLG→SDR zero-copy and avoiding a custom `HdrToSdrGlEffect` or persisted rejection schema.

#### 43. `player/beam/src/main/java/dev/jdtech/jellyfin/player/beam/subtitles/StereoDualEyeCanvasWriter.kt` (Create — Phase 3)
*   **Type / Scope:** Dual-Eye Full-SBS `SubtitleSurfaceCanvasWriter` (`:player:beam`)
*   **Proposed Changes:** Implement `StereoDualEyeCanvasWriter(convergenceOffsetPxProvider: () -> Int) : SubtitleSurfaceCanvasWriter` blitting a single-eye `<= 1920x1080` subtitle `Bitmap` into clipped left (`[0..1920]`, `+offsetPx`) and right (`[1920..3840]`, `-offsetPx`) eye rectangles in one `surface.lockCanvas(null)` pass.
*   **Rationale:** Unifies Tier 0/1 Full-SBS and Tier 2 onto `:player:xr`'s `SubtitleSurfacePresenter` (`~8 MB` single `directBitmap`) and unmodified `XrSurfaceCueRenderer`, removing Compose Full-SBS subtitle recompositions.

#### 44. `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/StereoSubtitleDepthPolicy.kt`, `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/SubtitleSurfacePresenter.kt`, and `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/XrSurfaceCueRenderer.kt` (Modify — Phase 3)
*   **Type / Scope:** Non-Behavioral Visibility Widening & Pure Helper (`:player:xr`)
*   **Proposed Changes:**
    *   In `StereoSubtitleDepthPolicy.kt`: widen `StereoDepthPlacement` and `StereoSubtitleDepthPolicy` from `internal` to `public` and add pure helper `computeFullSbsConvergenceOffsetPx(step: Int, eyeWidthPx: Int): Int = ((step.coerceIn(0, 5) * 6f) * (eyeWidthPx / 1920f)).roundToInt().coerceIn(0, 32)` (left eye shifted `+offsetPx`, right eye shifted `-offsetPx`).
    *   In `SubtitleSurfacePresenter.kt`: widen `SubtitleSurfaceCanvasWriter`, `CpuSubtitleSurfaceCanvasWriter`, and `SubtitleSurfacePresenter` from `internal` to `public`, and add optional defaulted parameter `canvasWriter: SubtitleSurfaceCanvasWriter = CpuSubtitleSurfaceCanvasWriter` to `SubtitleSurfacePresenter.create(...)` (preserving exact binary/source compatibility for XR callers).
    *   In `XrSurfaceCueRenderer.kt`: widen `XrSurfaceCueRenderer` from `internal` to `public`.
    *   Note: `CurvedSurfaceMeshBuilder.kt` (`XrScreenCurvePreset`, `CurvedSurfaceMeshBuilder`, `CylindricalMeshData`, `generateCylindricalMeshData`) is already `public` and requires zero edits.
*   **Rationale:** Reuses existing subtitle surface presentation and cylindrical mesh math directly via `:player:beam`'s existing `api(projects.player.xr)` with zero XR behavior changes, zero `PlayerGeometry` constant relocation, and without adding `media3-ui` to `:player:core`.

#### 45. `player/core/src/main/java/dev/jdtech/jellyfin/player/core/splitav/PlayerSplitAvAdapter.kt` (Modify — Phase 3)
*   **Type / Scope:** Split-A/V Pre-Barrier Display Mode Switch Window
*   **Proposed Changes:** Raise `beginDisplayModeSwitch(maxWaitMs: Long = 2_500L)` clamp ceiling (`:117`) from `2_500L` to `6_000L`, update `scheduleReadyFallback()` (`:372–385`) to defer into `deferredFirstFrameReady` while `displayModeSwitchPending == true`, ensure `completeDisplayModeSwitch()` is always invoked on reattach/rollback/abort, and remove `displayModeTimeoutRunnable` from `mainHandler` inside `release()`.
*   **Rationale:** Prevents the `32 ms` ready fallback from starting AVR audio prematurely during pre-barrier HPD transitions (`3.76 s` measured on `yogi`) and prevents stale timeout runnables after Activity destruction.

---

**Phase 4 — Experimental 1000 Hz IMU 3DoF Virtual Cinema *(Gate 4a Verified)***

#### 46. `glasses/src/main/java/dev/spatialfin/glasses/imu/XrealImuReader.kt` (Create — Phase 4)
*   **Type / Scope:** `1000 Hz` Zero-Allocation USB IMU Reader
*   **Proposed Changes:** Lazily claim `MI_03` (`EP 0x84` IN / `EP 0x05` OUT) via `XrealAirHidBridge.acquireImuStream(): HeadPoseSource?`; send Gate 4a-verified `0xAA`-framed `0x19 [0x00]` stop, read `IMU.device_1` biases/scales via `0x14` + `0x15` 56-byte chunks (early-stopping once `IMU.device_1` closes within the first ~600 bytes), and send `0x19 [0x01]` start. Run a `THREAD_PRIORITY_URGENT_AUDIO` reader backed by a multi-buffered async `UsbRequest` queue (`UsbRequest.queue` / `requestWait` over pre-allocated direct `ByteBuffer`s, cancelled via `UsbRequest.cancel()` on shutdown — avoiding blocking `bulkTransfer`'s `529–827 Hz` polling cap), parse live 64-byte `0x01 0x02` IMU reports (`temp-i16`, `ts-u64`, `gyroMul`/`gyroDiv`/`3×i24`, `accMul`/`accDiv`/`3×i24`) in-place into `ImuPoseFusion`, and update atomic `GlassesTelemetryCounters` with zero reader-thread heap allocations and zero hot-path `Timber` logs.
*   **Rationale:** Sustains zero-drop `1000 Hz` sensor ingestion without reader-thread allocations, detach hangs, or log flooding.

#### 47. `glasses/src/main/java/dev/spatialfin/glasses/imu/ImuPoseFusion.kt` (Create — Phase 4)
*   **Type / Scope:** 6-Axis Mahony AHRS + Online Stationary ZUPT + `HeadPoseSource` Seqlock
*   **Proposed Changes:** Implement 6-axis Mahony AHRS fusion, online stationary ZUPT gyro bias estimation (provisional thresholds `|gyro| < 0.025 rad/s`, `||accel| - g| < 0.15 m/s²`, `>= 500 ms`, tuned against Gate 4a captures), lock-free double-counter seqlock backing `HeadPoseSource.readLatestPose(out: MutableHeadPose): Boolean`, and bounded scanout forward prediction (`<= 25 ms`).
*   **Rationale:** Reduces 6-axis yaw drift without a magnetometer and delivers lock-free poses to the EGL thread through a single `AutoCloseable` contract.

#### 48. `glasses/src/main/java/dev/spatialfin/glasses/imu/CinemaSmoothFollowFilter.kt` (Create — Phase 4)
*   **Type / Scope:** Pure-Kotlin 3DoF Screen Placement Filter
*   **Proposed Changes:** Implement `OFF`, `SMOOTH_FOLLOW` (`±8°` dead-zone + dt-invariant exponential smoothing `1 - exp(-dt / tau)`), and `BODY_ANCHOR` (`[-45°, +45°]` pitch clamp + `recenter()`). Zero `androidx.xr` imports.
*   **Rationale:** Reduces visible yaw-drift artifacts by recentering toward head orientation in `Smooth Follow` while keeping `:glasses` independent of AndroidX XR SDK.

#### 49. `glasses/render/src/main/java/dev/spatialfin/glasses/render/GlassesCinemaCompositor.kt` (Create — Phase 4)
*   **Type / Scope:** External-Display-Paced OpenGL ES 3.0 Render Engine
*   **Proposed Changes:**
    *   Manage EGL/GLES 3.0 context on external `Presentation` `SurfaceView` (`eglSwapInterval(1)`), pacing 3DoF on external `eglSwapBuffers` (decoupled from internal LTPO display throttling) and reading poses from `HeadPoseSource`.
    *   Expose `videoSurface: Surface` and `subtitleSurface: Surface` (explicitly sizing `subtitleSurfaceTexture.setDefaultBufferSize(eyeW, eyeH)` on attach and subtitle resize), accept primitive mesh arrays (`positions: FloatArray`, `texCoords: FloatArray`, `indices: IntArray`) from `BeamPresentationHost`, and sleep on a condition variable when 3DoF is `OFF` (waking via `setOnFrameAvailableListener(listener, bgHandler)` on a dedicated non-main `Handler`).
    *   Implement bounded teardown: release `SurfaceTexture`s to unblock any in-flight `dequeueBuffer`, wake the condition variable, join within `<= 500 ms`, and recover from `EGL_BAD_SURFACE`.
    *   Subscribe to `PowerManager.OnThermalStatusChangedListener` (`THERMAL_STATUS_SEVERE` → Tier 0 callback) and emit `GLASSES_RENDER` frame-pacing and drop counters.
*   **Rationale:** Paces glasses rendering to external `60` / `72` / `120 Hz` VSync, prevents main-thread teardown ANRs, steps down to Tier 0 on severe thermal throttling, and provides thread-safe native `BufferQueue` subtitle compositing with zero Media3/`:player:core` coupling.

#### 50. `glasses/render/src/main/java/dev/spatialfin/glasses/render/GlassesCinemaShaders.kt` (Create — Phase 4)
*   **Type / Scope:** GLSL 300 es Shaders & Mesh VBO Manager
*   **Proposed Changes:** Compile GLSL 300 es programs for: (1) planar or curved OES video mesh applying `SurfaceTexture.getTransformMatrix(stMatrix)` → `uTexTransform`, stereo `glViewport`/`glScissor`, OU/SBS UV sampling, and `ACES-filmic` PQ/HLG→sRGB stage (active only when decoder emits HDR into `SurfaceTexture`); (2) premultiplied alpha external-OES subtitle quad applying `SurfaceTexture.getTransformMatrix(stMatrix)` → `uTexTransform` and `glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA)` on a concentric plane/cylinder positioned forward using `StereoSubtitleDepthPolicy`.
*   **Rationale:** Ensures accurate MediaCodec crop/stride and top-down Android `Canvas` UV alignment and halo-free premultiplied subtitle rendering in Tier 2 GLES3.

---

**Tests & Documentation**

#### 51. `core/src/test/java/dev/jdtech/jellyfin/session/ArchitectureGuardsTest.kt` (Modify — Phases 1, 2, 4)
*   **Type / Scope:** Static Architecture Guard Tests (`:core`)
*   **Proposed Changes:** Add assertions verifying: (1) `:player:tv`, `:shell:tv`, and `:player:xr` contain zero imports of `dev.spatialfin.glasses` (Phase 1); (2) all new `pref_glasses_*` / `pref_audio_route_sync_profiles_json` keys are absent from `AppPreferences.XR_PLAYER_PREF_KEYS` (still size 15) and return `false` from `isSyncableCompanionPreferenceKey(key)` (Phases 1–4); (3) append `"glasses"` (Phase 2) and `"glasses/render"` (Phase 4) to the `SessionActivationCoordinator` module scan list.
*   **Rationale:** Enforces module boundaries, preference isolation, and session-mutation invariants in CI.

#### 52. `settings/src/test/java/dev/jdtech/jellyfin/settings/domain/AppPreferencesGlassesTest.kt` (Create — Phases 1–4)
*   **Type / Scope:** Preference Key & Default Unit Tests (`:settings`)
*   **Proposed Changes:** Verify default values, read/write round-trip, and exclusion from `XR_PLAYER_PREF_KEYS` for all phase-staged glasses and route-sync preference keys.
*   **Rationale:** Covers `:settings` changes under `:settings:testDebugUnitTest`.

#### 53. `core/src/test/java/dev/spatialfin/unified/ExternalDisplaySelectorTest.kt` (Create — Phase 1), `glasses/src/test/java/dev/spatialfin/glasses/xreal/XrealAirProtocolAndBridgeTest.kt` (Create — Phase 2), and `glasses/src/test/java/dev/spatialfin/glasses/imu/ImuPoseFusionAndFollowTest.kt` (Create — Phase 4)
*   **Type / Scope:** JVM & Robolectric Unit Test Suites (`:core` & `:glasses`)
*   **Proposed Changes:**
    *   `ExternalDisplaySelectorTest` (Phase 1): verifies `FLAG_PRESENTATION`, `FLAG_PRIVATE`, `CONNECTION_TO_SINK_INTERNAL` (`yogi` dual-display rejection), null `DeviceProductInfo` allowance, Air 2 / Air 2 Pro `>= 1920x1080` floor, `isKnownSdrPanel`, and `shouldForceSdrToneMap("auto" | "on" | "off")`.
    *   `XrealAirProtocolAndBridgeTest` (Phase 2): verifies PID allowlist (rejecting XREAL One), Gate 2a golden byte fixtures, 3-failure circuit breaker, pre-attached `usbManager.deviceList` enumeration, `onAppLocked()`/`onAppUnlocked()` teardown & rescan, and `30 s` aggregated `GLASSES_HID` counters.
    *   `ImuPoseFusionAndFollowTest` (Phase 4): verifies Mahony + ZUPT bias convergence, `HeadPoseSource` seqlock concurrency with zero torn reads, `Smooth Follow` dead-zone + dt-invariance, `Body Anchor` pitch clamp & recenter, and `<= 25 ms` prediction clamp.
*   **Rationale:** Verifies core display, binary framing, USB permission/lifecycle, and IMU math invariants on the JVM without physical glasses.

#### 54. `player/core/src/test/java/dev/jdtech/jellyfin/player/core/AudioRouteSyncProfileTest.kt` (Create — Phase 1), `player/core/src/test/java/dev/jdtech/jellyfin/player/core/StereoModeDetectorTest.kt` (Modify — Phase 3), `player/core/src/test/java/dev/jdtech/jellyfin/player/core/video/MultiviewDecoderProbeTest.kt` (Create — Phase 3), and `player/core/src/test/java/dev/jdtech/jellyfin/player/core/video/SurfaceFrameRateControllerTest.kt` (Create/Modify — Phase 1)
*   **Type / Scope:** Core Playback Unit Tests (`:player:core`)
*   **Proposed Changes:** Verify `AudioSubtitleSyncController.resetForNewItem()` (`retainAudioOffsetAcrossItems = false` resets for XR/TV; `true` preserves `audioOffsetMs` within `±5,000 ms` for Beam), coarse route class switching across API 31–32 and API 33+, versioned JSON round-trip and corrupt-JSON recovery, Split-A/V suspension (`null` / `IDLE` / `FOLDED_BACK_LOCAL` active vs. `CONNECTING`/`PLAYING`/`RECOVERING`/`RECOVERY_PROMPT` suspended), `SurfaceFrameRateController` preservation of non-zero `preferredDisplayModeId`, `HALF_SBS`/`FULL_SBS`/`HALF_OU`/`FULL_OU` (including `4:3` FSBS and `2.39:1` FOU) detection, and `MultiviewDecoderProbe` (`"video/mv-hevc"` hardware vs. software-only vs. HEVC-only).
*   **Rationale:** Verifies lip-sync retention, Split-A/V fold-back, mode-ID preservation, 3D layout classification, and MV-HEVC probing.

#### 55. `player/beam/src/test/java/dev/jdtech/jellyfin/player/beam/BeamGlassesSessionAndVoiceTest.kt` (Create — Phases 1–2), `player/beam/src/test/java/dev/jdtech/jellyfin/player/beam/glasses/GlassesDisplayStateMachineTest.kt` (Create — Phases 1 & 3), `player/beam/src/test/java/dev/jdtech/jellyfin/player/beam/BeamPlayerActivityIntentTest.kt` (Modify — Phase 3), and `player/xr/src/test/java/dev/jdtech/jellyfin/player/xr/voice/PlayerSessionControllerTest.kt` (Modify — Phases 2–3)
*   **Type / Scope:** Beam Session, Display State Machine, Voice, Stereo Subtitle & Intent Unit Tests
*   **Proposed Changes:** Verify `PauseOwner` precedence (`onResume()` gating, wear-sensor latch until explicit `play()`, `onStop()` `wasPlayingBeforeHpd` preservation, SyncPlay/Split-A/V suppression), `hasPhoneModalOpen` coverage across all 5 modal sources, electrochromic tint precedence, `GlassesDisplayStateMachine` (`PhoneOnly ↔ ExternalActive`, HPD wait without `PhoneOnly` bounce, `1280x720@60` mismatch rollback, `10 s` unconfirmed Settings probe rollback, `> 6,000 ms` timeout, `PlayerLaunchBreadcrumbs.clear` on every exit, verified-modes JSON round-trip & removal, 2-failure `ExternalUnusable`), `StereoSubtitleDepthPolicy.computeFullSbsConvergenceOffsetPx` sign/bounds, `BeamVoiceAi` bare-integer/`percent` brightness vs. tint parsing, full passthrough voice-family routing via `onGlassesAction`, Split-A/V voice sync guard, `EXTRA_VIDEO_3D_FORMAT` round-trip across all six intent factories, and Beam Pro bypass.
*   **Rationale:** Verifies pause/tint precedence, HPD state machine, stereo disparity sign, voice parsing, and intent wiring.

#### 56. `glasses/render/src/androidTest/java/dev/spatialfin/glasses/render/GlassesCinemaCompositorInstrumentedTest.kt` (Create — Phase 4)
*   **Type / Scope:** Instrumented GLES 3.0 Smoke Test (`:glasses:render`)
*   **Proposed Changes:** Create headless `EGL_PBUFFER_SURFACE` + dual `SurfaceTexture` context on device/emulator; compile all `GlassesCinemaShaders` GLSL 300 es programs, render planar + curved mesh frames + premultiplied subtitle `SurfaceTexture` quad (verifying `setDefaultBufferSize` and `uTexTransform`), verify `glGetError() == GL_NO_ERROR`, and verify bounded `<= 500 ms` teardown.
*   **Rationale:** Catches GLSL driver compilation issues and EGL teardown/leak bugs on real Android GPUs.

#### 57. `GEMINI.md`, `DESIGN.md`, `README.md`, `site/pages/guides/getting-started.html`, `site/pages/guides/xr-cinema-voice.html`, and `site/pages/guides/index.html` (Modify — Phases 1–4)
*   **Type / Scope:** Project Architecture, Visual System & User Documentation
*   **Proposed Changes:**
    *   `GEMINI.md`: Document `:glasses`, `:glasses:render`, `:player:tv` decoupling, 3-tier external pipeline, opt-in XREAL Air HID architecture, `BeamPlayerActivity` decomposition, and the 12 device-local preference keys.
    *   `DESIGN.md`: Update frontmatter `components:` registry and Phone/Beam layout section with `PhoneSurfaceMode.OLED_BLACKOUT_TOUCHPAD`, `PhoneSurfaceMode.POCKET_LOCK`, `StereoAwareHudContainer` safe-zone inset, and `BeamGlassesControlSheet` conventions.
    *   `README.md`, `site/pages/guides/getting-started.html`, `site/pages/guides/xr-cinema-voice.html`, and `site/pages/guides/index.html`: Document user-facing DisplayPort glasses, Pocket Lock, voice controls, and opt-in XREAL Air settings per repository doc-sync rules (`GEMINI.md:19, 27`).
*   **Rationale:** Keeps repository architecture, design-system, and user documentation synchronized.

---

### Verification Plan

*   **Compilation / Build:**
    *   Phase 1: `./gradlew :core:assembleLibreDebug :player:core:assembleDebug :player:beam:assembleDebug :shell:beam:assembleDebug :player:tv:assembleDebug :app:unified:assembleLibreDebug :app:unified:assembleTvRelease`
    *   Phase 2+: `./gradlew :glasses:assembleDebug :app:unified:assembleLibreStaging :app:unified:assembleTvRelease`
    *   Phase 4: `./gradlew :glasses:render:assembleDebug :app:unified:assembleLibreStaging`
*   **Unit & Architecture Guard Tests:**
    *   `./gradlew :settings:testDebugUnitTest :core:testLibreDebugUnitTest :player:core:testDebugUnitTest :player:local:testDebugUnitTest :player:beam:testDebugUnitTest :player:xr:testDebugUnitTest :shell:beam:testDebugUnitTest :app:unified:testLibreDebugUnitTest` (plus `:glasses:testDebugUnitTest` from Phase 2 onward).
    *   Must pass `ArchitectureGuardsTest` (15-key `XR_PLAYER_PREF_KEYS` invariant, `!isSyncableCompanionPreferenceKey`, zero `:glasses` imports in `:player:tv`/`:shell:tv`/`:player:xr`, `SessionActivationCoordinator` module scan) and all Phase 1–4 test suites (`#51–#55`).
*   **Static Analysis, Linting & Bundle Hygiene:**
    *   `./gradlew :app:unified:lintLibreDebug :player:core:lintDebug` (zero new lint errors against `lint-baseline.xml`).
    *   Verify `:player:tv` library isolation via `./gradlew :player:tv:dependencies` (zero `:player:beam`, `:glasses`, or `:glasses:render` edges).
    *   Inspect merged manifests and `aapt2 dump badging` on `:app:unified` `tvRelease` and `libreStaging`: verify both variants keep `android.hardware.usb.host` and `glEsVersion 3.0` as `required="false"` (never `required="true"`) with zero `USB_DEVICE_ATTACHED` intent-filters for `VID 0x3318`.
    *   Build `assembleLibreStaging` (R8 `9.5.33`), then install and run the `libreStaging` APK during HIL to verify `org.json.JSONObject` route-sync and verified-modes preferences read/write without obfuscation errors.
*   **Test Coverage Requirement:**
    *   `>= 85%` branch coverage on `ExternalDisplaySelector`, `GlassesDisplayStateMachine`, `:glasses` pure-Kotlin/Robolectric logic (`XrealAirProtocol`, `ImuPoseFusion`, `CinemaSmoothFollowFilter`), `:player:core` sync/3D classes (`AudioSubtitleSyncController`, `AudioRouteSyncProfileCoordinator`, `StereoModeDetector`, `MultiviewDecoderProbe`), and `StereoSubtitleDepthPolicy.computeFullSbsConvergenceOffsetPx`.
*   **Instrumented & Hardware-in-the-Loop (HIL) Verification Matrix (Pixel 11 Pro Fold `yogi` + Patched XREAL Air 2 Pro `PID 0x0432`):**
    1.  **Phase 1 HIL:**
        *   Extended-mode portrait browsing in `UnifiedMainActivity` (including live toggle of `pref_glasses_lock_landscape_mirroring`).
        *   Fold/unfold mid-playback (zero `BeamPlayerActivity` recreation or `Presentation` drop) and dual-display posture `state(4)`/`state(5)` (`dispId 5/6` rejected).
        *   `OLED_BLACKOUT_TOUCHPAD` (`#000000`, `0.01f`, auto-PiP off, edge-back safe, Split-A/V volume routing) + `POCKET_LOCK` localized unlock + `BRIGHTNESS_OVERRIDE_NONE` restore on wake/modal/exit.
        *   `75%–100%` 2D scaling with zero EGL allocation; `1920x1080` `preferredDisplayModeId` floor (`1280x720@60` excluded).
        *   BT vs. USB-Audio lip-sync retention across episodes, Split-A/V zero double-compensation, `FOLDED_BACK_LOCAL` recovery, and `"Video: Glasses / Phone"` toggle.
    2.  **Phase 2 HIL (Gate 2a verified):**
        *   Opt-in USB permission prompt with App Lock enabled (`SystemModalGraceHook` prevents lockout), pre-attached glasses discovery, and `LOCKED` transition clearing tint + detaching USB.
        *   Auto electrochromic dimming (`800 ms` pause debounce, temporary clear + `"Check phone for options"` on any of the 5 phone modals, `CLEAR` on exit).
        *   `"glasses brightness 80%"` vs. `"lens tint medium"` vs. passthrough voice commands; opt-in wear-sensor pause-only (`>= 1,500 ms` debounce, zero auto-resume across `onResume()`); denied permission fallback + retry button.
    3.  **Phase 3 HIL (Gate 3a verified):**
        *   Verify HLG stays zero-copy on Tier 0 (`c2.google.hevc.decoder` hardware SDR output) while HDR10 PQ trips `(decoderName, COLOR_TRANSFER_ST2084)` memoization and routes to Tier 1 `DefaultVideoFrameProcessor` SDR tone-mapping; verify MV-HEVC clip on `yogi` (`"MV-HEVC · 2D Fallback"`, zero HPD switch).
        *   Verify out-of-band Settings `72 Hz` / `120 Hz` / `3840x1080` probe on `yogi` detects `1280x720@60` mismatch, rolls back via HID `0x08` to `1920x1080@60`, keeps rejected modes out of `pref_glasses_verified_modes_json`, and clears `PlayerLaunchBreadcrumbs`.
        *   Passive `3840x1080` Full-SBS (`2.39:1` HSBS aspect preservation, `< 16:9` HSBS/FSBS per-eye pillarboxing via `StereoRepackGlEffect`, `PlayerView.subtitleView` hidden, negative-parallax dual-eye ASS/PGS subtitles via `StereoDualEyeCanvasWriter`, `StereoAwareHudContainer`) on a `3840x1080`-capable host; pre-barrier Split-A/V `beginDisplayModeSwitch(6_000L)` continuity.
    4.  **Phase 4 HIL (Gate 4a verified):**
        *   Run `GlassesCinemaCompositorInstrumentedTest` on device; verify `:glasses:render` activates only on curve/3DoF and external `60` / `72` / `120 Hz` pacing continues while phone LTPO idles at `#000000` (via `SurfaceFlinger` frame timestamps / `GLASSES_RENDER` counters).
        *   Verify DRM stream forces Tier 0; verify `1000 Hz` `MI_03` + Mahony/ZUPT drift (`Smooth Follow` and `Body Anchor`, two-finger tap recenter without waking `ACTIVE_CONTROLS`, and `ResetScreenPlacement`).
        *   Verify second-`SurfaceTexture` ASS/PGS subtitles (`setDefaultBufferSize`, `uTexTransform`, premultiplied alpha) + native head-locked `BeamGlassesHud`, `THERMAL_STATUS_SEVERE` Tier 0 fallback, and bounded `<= 500 ms` `MI_03` and EGL teardown back to Tier 0.
    5.  **Zero-Regression & R8 Staging HIL:**
        *   Install and run `libreStaging` (R8 `9.5.33`) to verify `org.json.JSONObject` route-sync and verified-modes preference round-trip without obfuscation errors.
        *   Verify XREAL Beam Pro (`isNativeGlassesDevice == true`), Android XR (`:player:xr`), and Android TV (`:player:tv`) show zero USB permission prompts, zero UI changes, and unchanged playback behavior; verify generic USB-C monitors/glasses (e.g., XREAL One / Rokid) on a phone trigger zero XREAL USB permission prompts and run the Phase 1 universal DP baseline via `GenericDisplayPortBridge` with HID controls hidden.

--------------------------------------------------------------------------------

*Drafted with EGM*
