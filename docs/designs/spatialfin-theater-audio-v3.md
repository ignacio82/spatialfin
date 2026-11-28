# SpatialFin Theater Audio v3: E-AC-3 JOC Atmos, Auto Speaker Level-Matching, XR Voice Control, Live Web UI Telemetry & Theme Toggle

*   **Author:** Ignacio Martinez <ignacio@martinez.fyi>
*   **Status:** Draft
*   **Date:** 2026-11-28

--------------------------------------------------------------------------------

## Overview

SpatialFin Theater Audio (`spatialfin-avr` plus SpatialFin Android and WebXR clients) renders lossless TrueHD Atmos Object Audio Metadata (`OAMD`) objects via 3D Vector Base Amplitude Panning (`VBAP`), persists multi-room controls, auto-calibrates lip-sync hardware delay, and serves a zero-CDN embedded Web UI (`/`). Five functional gaps remain in daily viewing and room calibration:

1.  **Streaming Dolby Atmos (E-AC-3 Joint Object Coding / `JOC`, Dolby Digital Plus / `DD+` Atmos)** falls back to a flat 5.1/7.1 bed because FFmpeg strips Extensible Metadata Delivery Format (`EMDF`) spatial extension payloads (`OAMD` + `JOC`), leaving height speakers unengaged for streaming-sourced library media.
2.  **Auto Speaker Level-Matching (`trim_db` calibration)** still requires manual adjustment by ear or a USB-C OTG `UMIK-1` Tier 2 workflow (calibrated USB measurement microphone sweep), even though `spatialfin-avr` already synthesizes per-role pink noise and SpatialFin already captures timed microphone audio on phones (`Beam`, SpatialFin's mobile mode) and headsets.
3.  **Galaxy XR playback controls** still require opening the visual Theater HUD strip during active `Split A/V` sessions (where Galaxy XR renders video locally while `spatialfin-avr` drives the room speakers) to switch rooms, adjust AVR volume, toggle EQ bypass, or change upmix modes because `SpatialCommandCoordinator` has no Theater Audio voice intents.
4.  **Live theater diagnostics in the embedded Web UI** rely on 2-second REST status polling with no live per-speaker signal meters, drift history, or spatial object visualization on the 2D floorplan.
5.  **The embedded Web UI** follows OS `prefers-color-scheme` automatically but exposes no manual theme override toggle and lacks dedicated light/dark semantic tokens for the SVG floorplan and live visualizer overlays.

This design specifies five additive, [Spec 0 `v=1`](./theater-audio-protocol-v1.md)-compatible capabilities across the two sibling repositories (`spatialfin-avr` and `SpatialFin`, which mirror `schemas/theater-audio/v1/` byte-identically) to close those gaps without disrupting existing TrueHD Atmos, calibration, or multi-room workflows. Workstreams 2–5 are structured as independently shippable Phases 1–4 with zero code, DTO, or fixture dependency on E-AC-3 JOC; Workstream 1 (E-AC-3 JOC) is isolated in Phase 5 and gated behind a Phase 0 real-bitstream conformance spike.

## The Problem

*   **E-AC-3 JOC tracks lose height and object positioning:** Many broadcast and streaming-sourced titles in Jellyfin libraries use E-AC-3 JOC (DD+ Atmos) rather than Blu-ray TrueHD Atmos. Because `spatialfin-avr` does not advertise `"eac3-joc"` or parse EMDF payloads inside E-AC-3 frames, 5.1.2 and 7.1.4 rooms play only a flat bed mix (or synthetic upmix) instead of authored Atmos objects.
*   **Unbalanced speaker levels degrade surround imaging:** Mixed-output rooms (for example, an HDMI front soundbar combined with wireless `SendSpin` LAN synchronized rear speakers or ESP32-C5/S3 surrounds) differ in amplifier gain and speaker distance. Without Auto Speaker Level-Matching, surrounds often play 4–10 dB too loud or too quiet relative to the front stage unless the user owns an SPL meter or `UMIK-1`.
*   **Hands-free XR control stops at the AVR boundary:** On Samsung Galaxy XR, users invoke open-palm voice commands for subtitles, passthrough, screen curvature, and playback, but must drop out of hands-free mode and pinch the HUD during active Theater Audio sessions whenever they want to switch rooms, change AVR volume, toggle EQ bypass, or fold back to headset audio.
*   **Operators cannot verify spatial activity or signal flow at a glance:** When troubleshooting a speaker dropout, drift oscillation, or Atmos object placement from a laptop or tablet, a 2-second text status line does not show which physical channels have live audio energy, whether clock drift is converging or oscillating, or where active Atmos objects sit in the room.
*   **OS-locked Web UI theme reduces legibility across varying room lighting:** Room setup often happens in bright living rooms on dark-mode devices (or dim theater rooms on light-mode laptops) where the operator needs a 1-click theme override without changing OS appearance.

## Goals

*   **G1 — E-AC-3 JOC (DD+ Atmos) Object Decoding:** Decode E-AC-3 JOC streams in `spatialfin-avr` into the existing 12-channel logical bus via `VbapPanner` with `0 µs` net algorithmic delay, publishing live `renderer_mode` (`"eac3_joc"`, matching Spec 0) and `active_oamd_objects`, and falling back automatically within `200 ms` to the FFmpeg E-AC-3 bed with a `"decoder.fallback"` event on corrupt or unsupported EMDF/JOC frames without interrupting playback.
*   **G2 — Auto Speaker Level-Matching (Mic SPL Trim Calibration):** Measure relative in-room acoustic loudness across all configured non-Low-Frequency Effects (`LFE`) speakers using band-limited pink noise (`500 Hz – 2 kHz`) and the phone/headset microphone (`CalibrationCapture`). Compute cut-only `trim_db` offsets (clamped to `[-12.0, 0.0] dB`) that target equalizing unclamped speakers to within `±0.5 dB` of the front reference channel, enforce ambient SNR validation (`>= 15.0 dB`), unify `RoomSpeakerConfig.trim_db` as the authoritative playback trim across manual and Room EQ modes, and persist confirmed trims atomically via `PUT /api/v1/room/profile` (`If-Match`) with client-side revert support.
*   **G3 — XR Voice Theater Audio Commands:** Add deterministic offline Galaxy XR voice commands in `TheaterVoiceGrammar` (`SpatialCommandCoordinator` + `PlayerSessionController`) scoped to active Split A/V playback for switching active Theater Audio rooms by name, folding back to headset audio, adjusting/muting AVR volume, toggling `EQ Bypass`, and selecting any of the 4 upmix modes (`native`, `all_channel_stereo`, `dts_height_upmix`, `neural_height`), with visual HUD confirmation and no misfires when Theater Audio is inactive.
*   **G4 — Live Atmos Object Visualizer & Per-Speaker VU/Drift Telemetry in `web_ui.html`:** Capture non-blocking, zero-allocation `10 Hz` RT audio diagnostics (active Atmos object `(x, y, z, gain_db)` slots and per-speaker 10-block RMS dBFS + pre-limiter clip flags) and push live telemetry (including master `drift_us` and `resampler_ppm`) over an event-driven per-room `watch` channel behind a read-only authenticated WebSocket (`POST /api/v1/ws/ticket`). Render live object dots on the 2D SVG floorplan, per-speaker VU bars, and a rolling drift sparkline in `web_ui.html`, falling back to 2 s REST polling when idle, hidden, or disconnected.
*   **G5 — Web UI Light/Dark Theme Toggle:** Add a 3-state (`System` / `Light` / `Dark`) theme toggle in `web_ui.html` backed by `localStorage` and `prefers-color-scheme`, updating all HTML panels, badges, form controls, and SVG floorplan/visualizer tokens so informational text meets `>= 4.5:1` contrast and informational/interactive UI graphics meet `>= 3:1` contrast in both themes with zero external CSS/JS dependencies.
*   **G6 — Spec 0 `v=1` Backward Compatibility:** Keep every HTTP, WebSocket, and Android IPC addition additive with backward-compatible defaults (`#[serde(default)]` in Rust, nullable/default fields in Kotlin) and capability-gated client requests so older clients and servers interoperate without errors.

## Non-Goals

*   **Night Mode (Dynamic Range Compression / `DRC`) & Dialog Boost:** Excluded from this design (and omitted from XR voice commands) to keep scope focused on the five selected workstreams.
*   **Commercial Dolby SDKs or Outgoing Atmos Bitstream Encoding:** `spatialfin-avr` will not link proprietary Dolby libraries or re-encode HDMI Atmos/DD+ bitstreams; all outputs remain decoded 24-bit/48 kHz LPCM/FLAC through the Rust DSP engine.
*   **Uncalibrated Phone-Mic LFE Subwoofer Auto-Trim:** Phone and headset microphones roll off steeply below `~120 Hz`. Auto Speaker Level-Matching will not auto-adjust `LFE*` speaker trims from an uncalibrated mobile microphone; LFE level calibration remains manual or handled by the existing `UMIK-1` Tier 2 workflow.
*   **Voice-Initiated Local-to-Split-A/V Promotion:** During local headset playback (`splitAvVideoMaster == false`), `:xrplayer` does not bind `SplitAvBridgeIpcClient` (the Binder IPC client linking `:xrplayer` to the main-process Theater Audio engine). Promoting a local headset session to Theater Audio remains a HUD/route-picker action rather than a voice command.
*   **Cross-Host Multi-AVR Synchronization & Same-Host Room Grouping:** Linking multiple rooms to play one stream in lockstep remains deferred.
*   **Wear OS Theater Controls & Automated ESP-IDF CI:** Deferred to a separate milestone so this release stays focused on core AVR, XR, and Web UI workflows.

## Open Questions

Phases 1–4 have **no open questions**. Phase 5 (E-AC-3 JOC) has three explicit engineering gates resolved by the mandatory **Phase 0 real-bitstream conformance spike** before Phase 5 implementation begins:

1.  **OAMD Parser Entry Point:** Confirm whether EMDF Payload 11 bytes parse directly via `truehd::structs::oamd::ObjectAudioMetadataPayload::read` or via the already-depended `oamd = "0.1"` workspace crate.
2.  **Clean-Room vs. Vendored Apache-2.0 JOC Parser:** Benchmark clean-room ETSI TS 103 420 JOC matrix reconstruction (including Variable-Length Code / `VLC` tables and `joc_ste_enable` prevalence across real 5.1.2 and 7.1.4 DD+ Atmos bitstreams) against vendoring a permissive Apache-2.0 Rust JOC parser crate.
3.  **Exact QMF & AC-3 MDCT Alignment Offsets:** Verify the exact integer `QMF_GROUP_DELAY_SAMPLES` tap delay for the 640-tap prototype filterbank and FFmpeg `ac3dec`'s 256-sample MDCT overlap-add offset against reference PCM.

*Phase 0 Exit Criteria:* ARM64 RT decode CPU `< 30%` of the 10 ms DSP block budget per active room; delay-compensated QMF round-trip RMS error `< -60 dB`; verified object reconstruction on real 5.1.2 and 7.1.4 DD+ Atmos bitstreams. If clean-room JOC fails the CPU or conformance gate, Phase 5 switches to the vendored Apache-2.0 parser inside `eac3_joc.rs` behind the identical `SpatialRenderer` interface.

## Critical User Journeys (CUJs)

### CUJ 1: Streaming E-AC-3 JOC (DD+ Atmos) Playback With Automatic Bed Failover
*   **Given:** A user has a 5.1.2 or 7.1.4 room configured on `spatialfin-avr` and starts a Jellyfin movie whose audio track is E-AC-3 JOC (DD+ Atmos) from Galaxy XR, Beam (phone mode), Android TV, or WebXR.
*   **When:** `spatialfin-avr` opens the E-AC-3 stream and encounters valid EMDF Payload 11 (`OAMD`) and Payload 14 (`JOC`) extension frames.
*   **Then:** `spatialfin-avr` extracts the dynamic object signals and 3D trajectories, pans them onto the room's 3D speaker layout via `VbapPanner`, and surfaces `renderer_mode = "eac3_joc"` and `active_oamd_objects > 0` across Android player HUDs (XR/Beam/TV), WebXR (`TheaterAvrUi`), and `web_ui.html`. If a corrupt or unsupported JOC frame occurs, audio falls back to the FFmpeg E-AC-3 bed within `200 ms` and broadcasts `"decoder.fallback"` without dropping playback.

### CUJ 2: Guided Auto Speaker Level-Matching From Phone or Headset
*   **Given:** A room has two or more configured non-LFE speakers (e.g., `FL`, `FR`, `FC`, `SL`, `SR`) with unequal amplifier gains, and the user sits at the Main Listening Position holding an Android phone (Beam) or wearing Galaxy XR.
*   **When:** The user opens **Room Calibration → Auto Level-Match** and taps **Start**. SpatialFin records a 1.5 s ambient noise floor, then plays a continuous back-to-back sequence of 2.5 s band-limited (`500 Hz – 2 kHz`) pink-noise bursts across each configured non-LFE speaker (adding a 1.5 s silent wake-up prelude on the first speaker and skipping `LFE*` with an explicit note).
*   **Then:** SpatialFin verifies each channel achieved `SNR >= 15.0 dB`, displays the measured relative dB spread and proposed cut-only `trim_db` corrections (normalized to the front reference channel and clamped to `[-12.0, 0.0] dB`), saves confirmed trims via **Apply Trims** (`PUT /api/v1/room/profile` with `If-Match`), and provides a **Revert** action to restore the previous trims if desired.

### CUJ 3: Hands-Free XR Voice Control of Active Theater Audio During Playback
*   **Given:** The user is watching a movie in Galaxy XR Full Space with Theater Audio active on `"Living Room"` (`splitAvVideoMaster == true`) and a second paired room `"Big Bedroom"` is online.
*   **When:** The user triggers open-palm voice control and says *"Switch audio to Big Bedroom"*, *"Turn theater volume down 10 percent"*, *"Toggle EQ bypass"*, *"Set upmix to neural height"*, or *"Switch back to headset audio"*.
*   **Then:** `TheaterVoiceGrammar` resolves the intent offline before generic volume/track matchers, dispatches the corresponding `TheaterClientEvent` over `SplitAvTheaterBridge` (without mutating Android `STREAM_MUSIC`, without pausing Split A/V video, and without misfiring when Theater Audio is inactive or in Home Space), and displays visual HUD confirmation.

### CUJ 4: Live Atmos Object Visualizer & Per-Speaker VU/Drift Monitoring in Web UI
*   **Given:** The user has the `spatialfin-avr` embedded Web UI (`http://<host>:1984/`) open in a browser while a TrueHD Atmos or E-AC-3 JOC movie is playing.
*   **When:** The selected room transitions to `"playing"` while the tab is visible, so the browser acquires a single-use WebSocket ticket via `POST /api/v1/ws/ticket` and opens a read-only observer socket at `/ws/v1/control?room_id=<id>&visualizer=true`.
*   **Then:** Active Atmos objects render as ID-labeled, gain-sized dots moving at `10 Hz` across the 2D SVG floorplan (color-coded by elevation), each speaker card displays a live RMS VU bar with a pre-limiter clip indicator, and a status-strip sparkline plots recent `drift_us` alongside a live `resampler_ppm` readout. When the room pauses/idles or the tab is hidden (`document.visibilityState !== "visible"`), the browser closes the socket and falls back to 2 s REST status polling without displaying an error banner.

### CUJ 5: Switching Web UI Between Dark, Light, and System Themes
*   **Given:** The user opens the `spatialfin-avr` Web UI on a laptop or tablet in a bright living room during daytime speaker calibration.
*   **When:** The user clicks the header theme toggle to switch from `Dark` (or `System`) to `Light`.
*   **Then:** All cards, tables, modals, form inputs, SVG floorplan elements, Atmos object overlays, and VU meters switch without reloading the page to high-contrast light-mode CSS tokens. The choice persists in `localStorage` across page reloads (applied before first paint via a `<head>` boot script), and `System` tracks OS `prefers-color-scheme` changes live.

--------------------------------------------------------------------------------

## Technical Plan (Architecture)

All five workstreams extend existing boundaries in `spatialfin-avr` and SpatialFin additively without introducing new background services, new Docker runtimes, or breaking changes to Spec 0 `v=1`. Phases 1–4 have zero code, DTO, or fixture dependency on Phase 5.

```text
+======================================================================================+
|                           spatialfin-avr (Rust Daemon)                               |
|                                                                                      |
|  [ingest.rs: FfmpegAudioDecoder]                                                     |
|     |-- Decoded 5.1/7.1 Bed PCM (48 kHz f32)                                         |
|     |-- raw_truehd_packets     -----> TrueHdAtmosRenderer --\                        |
|     `-- Eac3JocFrame (paired)  -----> Eac3JocAtmosRenderer --+--> VbapPanner         |
|           (ETSI TS 102 366 EMDF -> Payload 11 OAMD           |    (12-ch logical bus)|
|            + Payload 14 JOC + Subband-Domain VBAP QMF        |          |            |
|            + Upstream QMF priming trim -> 0 us net delay)    |          v            |
|                                                              |  TheaterDspEngine     |
|  [calibration_audio.rs]                                      |  (RoomSpeakerConfig   |
|     `-- pink_noise_bandlimited (500Hz-2kHz LR4 + lead_in_ms) |   .trim_db authority) |
|                                                              |          |            |
|  [visualizer.rs + runtime.rs: spatialfin-dsp-rt]             |          +--> Outputs |
|     `-- Arc<Mutex<VisualizerFrame>> (try_lock @ 10 Hz)   <--------------+  (WS/ALSA/ |
|         (16 Atmos objs + up to 16 speaker 10-block RMS/clip  |             Noise TCP)|
|          + immutable launch-time speaker_roles)              |                       |
|                    | (event-driven tokio::sync::Notify)      |                       |
|                    v                                         |                       |
|  [avr-protocol: ws.rs / http.rs / web_ui.html]                                       |
|     |-- /ws/v1/control?room_id=...&visualizer=true (read-only, separate cap: 8)      |
|     |-- Per-host CSP: connect-src 'self' ws://<host> wss://<host>                    |
|     `-- web_ui.html: Auto-connect WS while playing & visible (2s REST when idle)     |
|                      + 2D SVG Atmos Object Dots + VU Bars + Drift Sparkline/PPM      |
|                      + 3-state System/Light/Dark Theme Toggle (<head> boot script)   |
+======================================================================================+

+======================================================================================+
|                           SpatialFin (Android Client)                                |
|                                                                                      |
|  [:fcast:session-ui — Main Process]                                                  |
|     `-- TheaterCalibrationViewModel -> TheaterLevelMatcher + TheaterLevelMatchCard   |
|           (CalibrationCapture + VoiceCaptureSuspensionRegistry                       |
|            + POST /api/v1/calibration/chime pink_noise_bandlimited + lead_in_ms      |
|            + 500Hz-2kHz LR4 onset-gated RMS -> cut-only trims -> PUT room/profile)   |
|                                                                                      |
|  [:player:core — IPC Contract]                                                       |
|     `-- SplitAvTheaterBridge (TheaterSessionSnapshot + TheaterClientEvent)           |
|           ^                                                                          |
|           | (Binder IPC, active Split A/V only)                                      |
|           v                                                                          |
|  [:player:session] <-------> [:player:xr — :xrplayer Process]                        |
|     |-- PlayerStateSnapshot     |-- PlayerSnapshotBuilder                            |
|     |-- XrPlayerAction          |-- TheaterVoiceGrammar (deterministic offline)      |
|     `-- PlayerSessionController `-- SpatialPlayerScreen (visual HUD confirmation)    |
+======================================================================================+
```

*(Note: `Noise TCP` is `spatialfin-avr`'s Noise-encrypted binary PCM/FLAC speaker transport on `:8937` defined in Spec 2.)*

### 1. In-Process Clean-Room E-AC-3 JOC (DD+ Atmos) Decoder (`spatialfin-avr` & SpatialFin — Phase 5, Gated on Phase 0)

#### Codec Negotiation & Paired Ingest
*   **Spec 0 Advertisement:** Expose `advertised_codecs(eac3_joc_enabled: bool)` returning all 19 canonical Spec 0 codec tokens (including hyphenated `"eac3-joc"`) when enabled and omitting `"eac3-joc"` when `SPATIALFIN_AVR_DISABLE_EAC3_JOC=true` (matching Spec 0 §4). Advertise snake_case `"eac3_joc"` in `HelloOkPayload.capabilities` (and Android `AvrCapabilities`), and use Spec 0's canonical `renderer_mode = "eac3_joc"` ([theater-audio-protocol-v1.md#L382](./theater-audio-protocol-v1.md#L382)) across `multi_room.rs`, Android `TheaterHudHelpers`, `web_ui.html`, and WebXR (`SpatialFin/spatialfin-webxr/src/theater/TheaterAvrUi.ts`).
*   **Paired E-AC-3 Ingest & Post-Render Seek Trim:** Capture raw `AV_CODEC_ID_EAC3` packets alongside FFmpeg's decoded 48 kHz bed PCM into a paired `IngestPacket::Eac3JocFrame` carrying untrimmed 1,536-sample core PCM plus `trim_leading_samples: usize` for backward-seek alignment. `Eac3JocAtmosRenderer` processes complete 32 ms frames (buffering into `spatialfin-dsp-rt`'s 10 ms output blocks) and trims `trim_leading_samples` *after* rendering so 24-slot Quadrature Mirror Filter (`QMF`) framing never breaks mid-frame after seeks. Non-48 kHz resampled E-AC-3 streams bypass JOC directly to `DecodedPcm`.

#### ETSI TS 103 420 Decoding Pipeline & `0 µs` Upstream Priming
1.  **Bit-Level Syncframe & EMDF Extraction (`ETSI TS 102 366 Annex E & H`):** Iterate concatenated syncframes inside each `AVPacket` (`0x0B77`, independent/dependent `strmtyp 0/1`), validate trailing 16-bit `crc2`, and reverse-parse `auxdata` (or `addbsi`/dependent substreams) for `0x5838` EMDF containers:
    *   **Payload ID 11 (`OAMD`):** Route `bed_assignment` directly to logical bus roles via `oamd_speaker_label_to_logical` (bypassing `VbapPanner`) and interpolate all OAMD sub-blocks across the 32 ms frame (up to 6 sub-blocks, up to 16 dynamic objects), reporting `active_oamd_objects` through `SpatialRenderer::live_metrics()`.
    *   **Payload ID 14 (`JOC`):** Decode `joc_dmx_config_idx` (`0` = 5.1, `1` = 7.1), `joc_num_objects` (mapping non-LFE reconstructed indices to OAMD beds/objects while `LFE` bypasses JOC via FFmpeg's core bed), quantization/VLC tables, sparse timeslot interpolation, and ETSI TS 103 420 Table 7.10 parameter bands. Unsupported modes trigger bed failover.
2.  **Subband-Domain VBAP Matrix Fusion & `0 µs` Upstream Priming Trim:** Transform non-LFE core channels into 64 complex QMF subbands, reconstruct object subbands (with pre-allocated ETSI TS 103 420 §7.4 all-pass decorrelators), and apply the scalar `VbapPanner` gain matrix directly in the QMF subband domain before running inverse QMF synthesis **only per active non-LFE logical bus channel** (~7 banks on 5.1.2 instead of 16). To avoid changing `playback_ready()`'s causal `t_play_avr_us` math or risking `MAX_DSP_GROUP_DELAY_US` (`100 ms`) overflow under FIR Room EQ, absorb `QMF_GROUP_DELAY_SAMPLES` (exact integer tap delay finalized in Phase 0, alongside the 256-sample AC-3 MDCT offset) **upstream inside `Eac3JocAtmosRenderer`**: decode one priming frame at open/seek and discard the leading `QMF_GROUP_DELAY_SAMPLES` across JOC, delay-matched `ROLE_LFE`, and a delay-matched FFmpeg bed shadow buffer (pushing zero-padded flush samples at EOF). Net algorithmic latency is `0 µs` for both JOC and non-Atmos E-AC-3.
3.  **Deterministic Bed Failover:** Non-Atmos E-AC-3 streams bypass QMF filterbank analysis/synthesis (incurring only per-packet EMDF header inspection). On parse error, `Eac3JocAtmosRenderer` latches `fallback_active = true` (`fallback_reason = "joc_parse_error"`, reset on seek/new stream) and cross-fades over 10 ms to the delay-matched FFmpeg bed shadow buffer (eliminating bulk delay mismatch and lip-sync shift). `RoomBackend`'s watchdog detects the `fallback_active: false -> true` edge once per session segment (`ActiveCinemaSession.fallback_broadcast_sent`) and broadcasts Spec 0 `"decoder.fallback"`.

### 2. Auto Speaker Level-Matching (`spatialfin-avr` & SpatialFin — Phase 2)

#### Server-Side Band-Limited Pink Noise, Wake Lead-In & Single Trim Source of Truth
*   **Stateless Additive Chime Options:** Preserve legacy `POST /api/v1/calibration/chime` unity-gain behavior for all existing callers (Tier 2 sweeps, Center Snap — the existing two-mic stereo center alignment tool, Lip-Sync Chirps, and legacy chimes). Add `"pink_noise_bandlimited"` to `validate_calibration_chime`, add optional `lead_in_ms: Option<u32>` (`0..=5_000`, reusing `play_lip_sync_chirp`'s silence warm-up prelude so cold HDMI/SendSpin DACs wake before the reference burst), add an `active_session.is_some()` check returning `409 session_busy`, and advertise `"level_match_bandlimited": true` in `GET /api/v1/info` `capabilities`.
*   **LR4 Bandpass Signal:** Synthesize `"pink_noise_bandlimited"` by passing deterministic Paul Kellet pink noise through a 4th-order Linkwitz-Riley (`LR4`, `500 Hz – 2 kHz`) bandpass filter reusing `crate::dsp::Lr4Filter::highpass` and `Lr4Filter::lowpass`, normalized to RMS `gain_dbfs` (capped `<= -18.0 dBFS` RMS so the ~12 dB crest factor never compresses into `LIMITER_CEILING_LINEAR`, `-1.5 dBFS`) with 20 ms Hann fade-in/out. The `500 Hz – 2 kHz` passband excludes low-frequency room axial modes (`< 300 Hz`), mobile microphone bass roll-off (`< 120 Hz`), and high-frequency beaming (`> 4 kHz`).
*   **Single Authoritative Playback Trim:** Make `RoomSpeakerConfig.trim_db` the single authoritative trim read by `PhysicalChannelState::new` in `dsp.rs`, copying EQ-derived trims into `RoomProfileResponse.speakers` on `apply_calibration` / restoring on `revert_calibration` (with one-time load migration if an existing active EQ profile carries non-zero channel trim while `RoomSpeakerConfig.trim_db == 0.0`). This eliminates split-brain dual-file mutation inside `put_room_profile`.

#### Android Calibration Orchestrator (`TheaterCalibrationViewModel` & `TheaterLevelMatcher`)
*   **Capability Gate & Eligibility:** `TheaterCalibrationViewModel.refreshRoomState()` calls `httpClient.getInfo()` and gates Start on `info.capabilities.levelMatchBandlimited == true` (disabling Start with an upgrade hint on pre-v3 servers). Eligibility enumerates all configured non-LFE speakers from `RoomProfileResponse.speakers` (requiring `>= 2` unique non-LFE roles; idle WS/ALSA rooms report `online == false` until `play_chime` wakes them on demand, so Start does not gate on idle `online` status). Any `LFE*` role is skipped explicitly; duplicate non-LFE roles surface a validation warning; speakers returning `503 speaker_offline_critical` during measurement are recorded as `SkippedChannel(role, "offline")`.
*   **Measurement & Cut-Only Trim Solver:** `TheaterLevelMatcher` acquires a `VoiceCaptureSuspensionRegistry` token, stops `stopSplHeadroomMeter()`, reads `CalibrationCapture.Result.usedUnprocessedSource` (surfacing `AgcFallbackWarning` when `AudioSource.MIC` Automatic Gain Control / `AGC` fallback is active and flagging `AgcDriftDetected` if at least 6 steady `200 ms` sub-windows exist and the final three drop `> 2.0 dB` below the first three), and checks for microphone PCM clipping (`abs(sample) >= 32700`).
    1.  Captures `1.5 s` ambient noise through the identical `500 Hz – 2 kHz` LR4 bandpass (`ambientDbfs`).
    2.  Orders speakers front-stage first (`FC`, `FL`, `FR`, `STEREO_L`, `STEREO_R`, then surrounds/heights). For each speaker, `POST /api/v1/calibration/chime` returns immediately on queuing (`lead_in_ms = 1500` on Speaker #1, `null` on subsequent speakers; `duration_ms = 2500`; `gain_dbfs = uiState.selectedGainDbfs.coerceAtMost(-18.0)`, default `-24.0`), and Android runs a `CalibrationCapture` sized to `lead_in_ms + 650 ms + duration_ms + 1000 ms`. Steady-state detection finds the plateau above `ambientDbfs + 10.0 dB` (discarding 200 ms from onset/offset edges), computes median `200 ms` sub-window RMS (`measuredDbfs[role]`), and waits `>= 1.0 s` decay.
    3.  Validates `snrDb >= 15.0 dB` (no-plateau or low-SNR marks `LowSnr`, excludes that channel from `refDbfs`/`shift`, disables **Apply Trims**, and advises reducing room noise or raising *physical amplifier/soundbar gain*).
    4.  Solves cut-only trims: selects `refDbfs` (`FC`, else `FL`, else `STEREO_L`, else `median`), computes `rawTrimDb[ch] = refDbfs - measuredDbfs[ch]`, shifts by `max(0.0, max(rawTrimDb))`, and clamps to `[-12.0, 0.0] dB` (`0.1 dB` step). **Apply Trims** updates only measured roles via `PUT /api/v1/room/profile` (`If-Match`, retrying once after ETag reload on `error_code == "version_conflict"` whether HTTP `412` or `409`), preserving `LFE*` trims and backing up prior trims client-side for **Revert**.

### 3. XR Voice Commands for Theater Audio (SpatialFin — Phase 3)

#### State Propagation & Active Split A/V Scope (`:player:core` -> `:player:session` -> `:player:xr`)
*   During active Split A/V playback (`splitAvVideoMaster == true`), `:player:core`'s `SplitAvTheaterBridge` delivers `TheaterSessionSnapshot` (including `maxSafeVolume`, default `0.90`) over Binder IPC to `:player:xr` (`SpatialPlayerScreen`), which populates defaulted Theater fields on `:player:session`'s `PlayerStateSnapshot` (`theaterAudioActive`, `theaterRoomName`, `theaterAvailableRooms: ImmutableList<TheaterRoomChoice>`, `theaterEqBypass`, `theaterUpmixMode`). All five Theater voice intents require `playerState.screenContext == VoiceScreenContext.PLAYER && playerState.theaterAudioActive` (Home Space playback never satisfies both).

#### Deterministic Offline Grammar & Visual-Only Confirmation (`TheaterVoiceGrammar`, `PlayerSessionController`)
*   Add five sealed `XrPlayerAction` variants in `:player:session`: `SwitchTheaterRoom(receiverId, roomName)`, `ReturnToHeadsetAudio`, `AdjustTheaterVolume(percentage, delta, muted)`, `SetTheaterEqBypass(enabled)`, and `SetTheaterUpmixMode(mode)`.
*   Implement deterministic `TheaterVoiceGrammar.match(normalized, playerState)` invoked in `SpatialCommandCoordinator.parse()` after `MusicVoiceGrammar.match` and **before** `exactKeywordMatch` (no LLM tool schema expansion):
    1.  **Headset Fold-Back:** Anchored phrases (*"switch back to headset"*, *"headset audio"*, *"use headset speakers"*, *"disconnect theater audio"*, *"local audio"*) -> `ReturnToHeadsetAudio`.
    2.  **Room Switching:** Matches *"switch/move/change/route (theater )?audio to \<target\>"* or *"switch room to \<target\>"* using exact case-insensitive match followed by normalized token/substring match against `theaterAvailableRooms` (preferring non-current rooms; yielding to `audioTrackNames` / `MediaStreamLanguage` whenever no explicit `"room"`/`"theater"` keyword is spoken; returning `null` if unmatched).
    3.  **AVR Volume & Mute:** Shares percentage/relative parsing with `SpatialCommandCoordinator.extractVolumeAdjustment` (handling `%`-stripped input, default nudge `±0.10f`, anchored whole-utterance `"mute"` / `"unmute"`). Relative nudges and absolute sets unmute (`muted = false`) and clamp to `0.0..maxSafeVolume`.
    4.  **EQ Bypass & Upmix Mode:** Anchored phrases requiring `"eq"` / `"equalizer"` / `"room eq"` for `SetTheaterEqBypass`, and explicit trigger phrases for all four modes (`native` via *"native" / "native upmix" / "direct" / "turn off upmix"*, plus `all_channel_stereo`, `dts_height_upmix`, and `neural_height`).
*   Add a single optional callback `onTheaterAudioAction: ((XrPlayerAction) -> String?)? = null` on `PlayerSessionController` (avoiding five additional constructor parameters and keeping `:player:session` free of `:fcast`). In `SpatialPlayerScreen`, the callback reads `SplitAvTheaterBridge.snapshot.value` live and dispatches `SwitchRoom(receiverId)`, a deduplicated single-path `onEndSplitAvFromMaster()` (fixing `XrPlayerActivity`'s duplicate `requestEndFromMaster` + `FoldBackRequested` emission), `SetVolume(nextVol, nextMuted)`, `SetEqBypass(nextBypass)`, or `SetUpmixMode(mode)`.
*   **Visual HUD Confirmation Only:** Consistent with all existing control actions in `PlayerVoiceCapture.shouldSpeakVoiceFeedback` (which speaks only read-only `Report*` queries), Theater control commands display visual HUD confirmation without TTS speech—eliminating playback pausing and Split A/V `SwitchRoom` IDR keyframe hold-barrier races by construction.

### 4. Live Atmos Object Visualizer & Per-Speaker VU/Drift Telemetry (`spatialfin-avr` — Phase 1)

#### Safe Non-Blocking RT Telemetry Capture (`visualizer.rs`, `dsp.rs`, `runtime.rs`, `spatial.rs`)
*   **`Arc<std::sync::Mutex<VisualizerFrame>>` (`10 Hz`) + Launch-Time Role Snapshot:** Uses safe Rust (no `unsafe` blocks). `VisualizerFrame` holds `renderer_mode: u8`, `room_profile_version: u32`, immutable launch-time `speaker_roles: Arc<[String]>`, up to `16` Atmos `VisualizerObjectSlot`s (`id`, `active`, non-unit-vector room-box `x`/`y`/`z`, OAMD `gain_db` sorted descending to retain the 16 loudest active objects), and up to `16` physical `VisualizerSpeakerSlot`s (`rms_dbfs`, `peak_dbfs` clamped to a `-96.0 dBFS` silence floor so JSON never emits `null`, and pre-limiter `clipped` flag captured inside `dsp.rs` `process_block` when `shaped.abs() > LIMITER_CEILING_LINEAR`).
*   **10-Block Accumulation + Event-Driven `Notify`:** `spatialfin-dsp-rt` accumulates RMS, peak, and pre-limiter clip state across all 10 DSP blocks (`100 ms` = `10 Hz`, `4,800` frames). Every 10th block, it snapshots active objects via `SpatialRenderer::snapshot_objects(...)` (using `truehd_vbap`'s room-box mapping: `x ∈ [-1, 1]` left→right, `y ∈ [-1, 1]` floor→ceiling elevation, `z ∈ [-1, 1]` front→back), publishes via non-blocking `try_lock()`, resets accumulators, and calls `Arc<tokio::sync::Notify>::notify_one()` **only** when `visualizer_tx.receiver_count() > 0`.

#### Read-Only Observer WebSocket, Per-Host CSP & Web UI Rendering (`http.rs`, `ws.rs`, `multi_room.rs`, `web_ui.html`)
*   **Dedicated `watch` Channel & Partitioned Read-Only Quota:**
    *   Extend `RoomQuery` on `GET /ws/v1/control` with standard `#[serde(default)] pub visualizer: bool` (`?visualizer=true`).
    *   Expose async `ControlPlaneBackend::subscribe_visualizer` in `http.rs` returning `Option<watch::Receiver<Option<Arc<String>>>>`. A per-room Tokio publisher task (shut down via `tokio::sync::watch::Sender<bool>` in `shutdown_gracefully()`) awaits `Notify::notified()`, reads `VisualizerFrame` (using its immutable `speaker_roles` with zero `RoomInner` locks) plus master `drift_us`/`resampler_ppm` from `shared_drift` (`VideoDriftController`), skips `LiveRendererModeCode::Idle`, serializes one `Arc<String>` envelope, and publishes via `visualizer_tx.send_replace(...)`.
    *   Enforce **read-only observer mode** when `query.visualizer == true` (rejecting inbound `Message::Text` RPCs with `rpc.error` `forbidden_observer_mode`), partition capacity (`MAX_WS_OBSERVERS = 16` control + `MAX_VISUALIZER_OBSERVERS = 8` read-only visualizer = `24` total, returning `503 too_many_connections` when full), move the RAII `Drop` guard into `ws.on_upgrade`, and close with `1001` when `watch_rx.changed().is_err()`.
    *   In `web_ui_handler`, construct per-request `connect-src 'self' ws://<host> wss://<host>` from the sanitized request `Host` header (enabling Safari/WebKit WebSockets without wildcard `ws: wss:` exfiltration).
*   **Auto-Connect Lifecycle & SVG/DOM Visualizer in `web_ui.html`:**
    *   Hold zero WS connections while idle, paused, stalled, or hidden (`document.visibilityState !== "visible"`), retaining 2 s REST polling.
    *   When `state === "playing"` and visible, fetch a single-use ticket (`POST /api/v1/ws/ticket` with `AbortController` + generation token; stop reconnect immediately on `401` and wire `clearSession()` to abort timers/sockets) and connect to `/ws/v1/control?room_id=<id>&visualizer=true`. Pause 2 s REST polling only while WS delivers `telemetry.session`/`room.state_changed`, closing the WS and resetting dots/VU on `"paused"`, `"stalled"`, `"idle"`, hidden, room switch, or sign-out. On unexpected disconnect while playing, fall back to 2 s REST without displaying an error banner and retry with `2 s -> 4 s -> 8 s` backoff capped at 5 attempts (preventing infinite ticket minting when `MAX_VISUALIZER_OBSERVERS` is full).
    *   Recreate `<g id="svg-atmos-objects" pointer-events="none">` at the end of `renderFloorplan()` via `svgEl` + `textContent` and rebind the `requestAnimationFrame` SVG node cache (100 ms linear interpolation). Project `(x, z)` onto the configured speakers' physical `[min_x..max_x] × [min_z..max_z]` bounding box, scale radius from `gain_db` (`[-48, 0] dBFS` -> `4..12 px`), label with object `id`, color by `y` (`< 0.25` floor, `>= 0.25` height + outer stroke ring), animate per-speaker `data-vu-role` horizontal bars via `transform: scaleX(...)`, and draw a 60-sample `drift_us` sparkline (`±50 ms`) with numeric `resampler_ppm` readout.

### 5. Web UI Light/Dark Theme Toggle (`spatialfin-avr` `web_ui.html` — Phase 1)

#### CSS Token System & SVG Migration
*   Define dark tokens as the `:root` baseline, scope light overrides to `:root[data-theme="light"]` and `@media (prefers-color-scheme: light) { :root:not([data-theme="dark"]) }`, and pin `:root[data-theme="dark"]`. Replace hardcoded dark `rgba(...)` SVG strokes in `renderFloorplan()` with 14 semantic CSS tokens (exact hex/rgba table specified in Phase 1 Item 5) tuned so informational text meets `>= 4.5:1` and informational/interactive graphics (speaker markers, Atmos objects, active VU bars, sparklines) meet `>= 3:1` in both themes (decorative gridlines and meter tracks are exempt per WCAG 2.1 SC 1.4.11).

#### Pre-Paint Boot Script & Header Control
*   Place an inline blocking `<script>` in `<head>` before `<style>` (wrapped in `try/catch`) reading `localStorage.getItem("spatialfin_avr_theme")` (`"system" | "light" | "dark"`, default `"system"`) to set `dataset.theme` (`delete dataset.theme` in `"system"` mode) and `<meta name="color-scheme">` (`"dark light"`, `"light"`, or `"dark"`) synchronously before first paint. Add a `.topbar-actions` button cycling `System / Light / Dark` with accessible `aria-label` and `title`.

--------------------------------------------------------------------------------

## Alternatives Considered

### Alternative A (Workstream 1): External Rust JOC Crate (`chyinan/OpenJOC`) Behind a Cargo Feature
*   **Pros:** Reuses an existing Apache-2.0 Rust implementation of EMDF/OAMD/JOC parsing and reconstruction without authoring Complex QMF filterbanks from scratch.
*   **Cons:** Not published on `crates.io` (requires pinned git commits or vendoring), structured around CLI/ADM batch workflows rather than unbounded live HTTP Range streaming, and introduces upstream API churn risk across multi-arch (`amd64`/`arm64`) Docker builds.
*   **Reason for Rejection:** Not chosen as the default path (re-evaluated during the Phase 0 real-bitstream spike): in-process clean-room ETSI TS 103 420 decoding paired directly with FFmpeg's E-AC-3 core avoids external git dependency instability while preserving exact frame-level `< 200 ms` bed failover and shared `VbapPanner` state.

### Alternative B (Workstream 1): Out-of-Process `.NET` Cavern Sidecar Worker Over Local Pipe/Socket
*   **Pros:** Isolates E-AC-3 JOC decoding from the core Rust daemon and uses Cavern's existing field testing across commercial streaming bitstreams.
*   **Cons:** Adds `150–250 MB` to the container image for the `.NET` runtime (or requires deploying a second container), introduces IPC framing/restart latency, increases per-room RAM overhead, and introduces a GPLv3 sidecar boundary alongside `ISC OR Apache-2.0` `spatialfin-avr`.
*   **Reason for Rejection:** Keeps `spatialfin-avr` as a single self-contained Docker image without a secondary runtime, license boundary, or IPC failure modes.

### Alternative C (Workstream 2): Broadband Full-Range Pink Noise Auto-Trim Including `LFE*` on Mobile Mics
*   **Pros:** Measures every configured speaker including subwoofers in one pass without skipping `LFE*`.
*   **Cons:** Uncalibrated phone and XR headset microphones roll off steeply below `~120 Hz`, and low-frequency room modes (`< 300 Hz`) vary by `±10 dB` across centimeters, causing uncalibrated auto-trim to mis-level subwoofers by `6–12 dB`.
*   **Reason for Rejection:** Band-limiting Auto Speaker Level-Matching to `500 Hz – 2 kHz` for non-LFE channels and explicitly skipping `LFE*` (deferring subwoofer calibration to manual trim or `UMIK-1` Tier 2) targets `±0.5 dB` equalization on main/surround/height channels.

### Alternative D (Workstream 2): Dedicated Server-Scheduled Multi-Speaker Level-Match Endpoint & `Verify Spread` Sweep
*   **Pros:** Emits all channels in one continuous server timeline without inter-channel HTTP calls and runs a second verification pass with stored trims applied.
*   **Cons:** Adds a new stateful calibration endpoint (or `hold_outputs_ms` inactivity timer + dangling `ResourceClaimRegistry` preemption hooks) and an `apply_trim` wire knob solely to re-verify linear digital attenuation (`10^(trim_db/20)`), doubling calibration time for a once-per-room setup flow.
*   **Reason for Rejection:** Reusing stateless `POST /api/v1/calibration/chime` with `lead_in_ms` on Speaker #1 and client-side **Revert** achieves reliable measurement with minimal server state and zero new HTTP endpoints.

### Alternative E (Workstream 3): Expand Gemma/Gemini LLM Tool Schemas, Spoken Control TTS & Passive Local-Playback IPC
*   **Pros:** Allows free-form phrasing via LLM fallbacks, speaks confirmations aloud, and allows voice-initiated room switching while watching on local headset audio.
*   **Cons:** Duplicates static `OpenApiTool` schemas across LiteRT and AICore paths in `GemmaCommandParser.kt` for five narrow hardware commands, adds spoken TTS interruptions and Split A/V `SwitchRoom` IDR hold-barrier races (inconsistent with all existing control commands in `PlayerVoiceCapture`), and forces every local XR video launch to bind `SplitAvBridgeIpcClient`.
*   **Reason for Rejection:** Deterministic `TheaterVoiceGrammar.match(...)` scoped to active Split A/V sessions with visual HUD confirmation covers all five commands offline with zero prompt overhead, zero playback interference, and zero changes to local playback startup.

### Alternative F (Workstream 4): Always-On WebSocket, Manual Toggle, or Shared `ws_tx` Control Broadcast
*   **Pros:** Always-on WS reflects idle changes in `< 100 ms`; sharing `ws_tx` avoids a dedicated `watch` channel; a manual toggle eliminates all automatic WS traffic.
*   **Cons:** Always-on WS holds observer slots on idle browser tabs; sharing `ws_tx` wakes playback controllers 10×/sec and risks `RecvError::Lagged` evicting critical control events (`session.released`, `playback.resync_required`); a manual-only toggle hides Atmos dots and VU bars until discovered.
*   **Reason for Rejection:** Auto-connecting read-only `?visualizer=true` on a dedicated per-room `watch` channel while `state === "playing"` and visible provides automatic live diagnostics with zero idle observer usage and zero interference on playback control sockets.

### Alternative G (Workstream 5): Server-Persisted or 2-State (`Light`/`Dark`) Web UI Theme Setting
*   **Pros:** Server-persisted theme syncs across browsers; a 2-state toggle removes the `"system"` state.
*   **Cons:** Server persistence couples a bright laptop and a dark theater tablet to the same theme and requires an extra HTTP route; a 2-state toggle removes automatic OS `prefers-color-scheme` tracking.
*   **Reason for Rejection:** A client-local 3-state (`System` / `Light` / `Dark`) toggle in `localStorage` lets each device match its own lighting without adding server API surface.

--------------------------------------------------------------------------------

## Risks & Limits

| Area | Risk / Hard Limit | Impact | Mitigation |
| :--- | :--- | :--- | :--- |
| **E-AC-3 JOC Bitstream Conformance & CPU** | Real streaming DD+ Atmos bitstreams use complex ETSI TS 103 420 VLC JOC tables, 256-sample AC-3 MDCT delay, and multi-substream framing; ARM SBCs have tight 10 ms RT budgets. | Silent failover to bed mode, audio artifacts, or RT underruns. | Gate Phase 5 on Phase 0 real-bitstream spike (`< 30%` ARM64 RT CPU, `< -60 dB` QMF round-trip, 5.1.2 + 7.1.4 bitstreams); Subband-Domain VBAP cuts inverse QMF banks (~7 vs 16); upstream priming gives `0 µs` net delay; `SPATIALFIN_AVR_DISABLE_EAC3_JOC=true` rollback flag. |
| **Visualizer Caps, Observer Security & Lookahead** | Hard caps of `16` objects, `16` speakers, `MAX_VISUALIZER_OBSERVERS = 8`; SendSpin `600 ms` buffer means visuals lead room acoustics by `~600–850 ms`. | Browser tabs starving playback (`503`), mutating RPC abuse, or truncated `> 16` OAMD objects. | Partition `8` read-only visualizer slots separately from `16` control slots (`24` total) with upgrade-safe RAII `Drop` guards; reject inbound RPCs on visualizer sockets; sort top-16 objects by `gain_db` descending; document `~600 ms` lookahead as expected diagnostic behavior. |
| **Mobile Mic AGC & Cold HDMI Wake** | Android devices without `AudioSource.UNPROCESSED` apply HAL AGC/NS on `AudioSource.MIC`; cold HDMI/SendSpin wake takes `0.9–2.5 s`. | Compressed level differences or measuring silence during burst start. | Pass `lead_in_ms = 1500` silence warm-up on Speaker #1, size capture to `lead_in_ms + 650 ms + duration_ms + 1000 ms`, gate steady plateau dynamically (`> ambient + 10 dB`), and display `AgcFallbackWarning` / `AgcDriftDetected` via `usedUnprocessedSource`. |
| **Calibration Concurrency & Room EQ Trim Ownership** | Active playback (`409 session_busy`), concurrent calibration (`409`), stale ETag (`412`/`409 version_conflict`), or duplicate non-LFE roles. | Calibration failure, ETag conflicts, or saved trims shadowed by Room EQ. | Enforce `active_session.is_some()` -> `409 session_busy` in `play_chime`; retry once on `error_code == "version_conflict"` (`412` or `409`); warn on duplicate non-LFE roles; unify `RoomSpeakerConfig.trim_db` as the single authoritative trim in `dsp.rs`. |
| **XR Voice One-Way Fold-Back & Room Disambiguation** | After saying *"Switch back to headset audio"*, local playback (`splitAvVideoMaster == false`) unbinds `SplitAvBridgeIpcClient`, so *"Switch back to Living Room"* is HUD-only. | One-way voice UX asymmetry; short room names colliding with audio tracks. | Document one-way fold-back UX explicitly; gate on `VoiceScreenContext.PLAYER && theaterAudioActive`; yield to `audioTrackNames`/`MediaStreamLanguage` unless `"room"`/`"theater"` is spoken; visual-only HUD confirmation avoids Split A/V IDR barrier races. |
| **Safari / WebKit WebSocket CSP** | Strict WebKit CSP rejects `ws:`/`wss:` under `connect-src 'self'`, while wildcard `ws: wss:` widens `localStorage` token exfiltration under `script-src 'unsafe-inline'`. | Visualizer broken on Safari or overly broad exfiltration surface. | Build per-request `connect-src 'self' ws://<host> wss://<host>` from the sanitized `Host` header in `web_ui_handler`. |

--------------------------------------------------------------------------------

## Non-Functional Requirements

*   **Security & Privacy:**
    *   Web UI live visualizer connections authenticate via single-use `POST /api/v1/ws/ticket` tickets (`15 s` TTL) and `Sec-WebSocket-Protocol: spatialfin-avr.v1, ticket.<id>`, subject to `validate_ws_origin` Cross-Site WebSocket Hijacking (`CSWSH`) checks, read-only observer enforcement (inbound RPCs rejected), and the partitioned `MAX_VISUALIZER_OBSERVERS = 8` cap (`24` total with `16` control slots).
    *   All dynamically created SVG Atmos object nodes, VU labels, and sparkline elements in `web_ui.html` use existing `svgEl` (`document.createElementNS`) and `textContent` (never `innerHTML`) to prevent DOM XSS under `web_ui_handler`'s CSP (`script-src 'unsafe-inline'`, per-request `connect-src 'self' ws://<host> wss://<host>`).
    *   Auto Speaker Level-Matching captures microphone audio transiently in memory inside `CalibrationCapture`, never writes raw audio to disk, and holds a `VoiceCaptureSuspensionRegistry` token so voice assistants cannot contend for `AudioRecord` or record calibration audio.
*   **Performance & Latency:**
    *   `Eac3JocAtmosRenderer` pre-allocates its 64-band Complex QMF buffers, delay lines, and decorrelators once on stream open so steady-state 10 ms DSP blocks perform zero heap allocations; non-Atmos E-AC-3 streams bypass QMF filterbank analysis/synthesis (incurring only per-packet EMDF header inspection).
    *   `VisualizerFrame` capture uses non-blocking `Mutex::try_lock()` (`< 1 µs` copy, zero heap allocations on `spatialfin-dsp-rt`), and the event-driven `10 Hz` Tokio publisher performs zero wakeups when `visualizer_tx.receiver_count() == 0` or `state != "playing"`.
    *   `TheaterVoiceGrammar.match(...)` resolves Theater Audio intents locally (target: `< 1 ms`) before `exactKeywordMatch` and LLM inference, adding zero tokens to Gemma/Gemini prompts.
*   **Accessibility:**
    *   Informational text and labels in `web_ui.html` meet WCAG 2.1 `>= 4.5:1` contrast, and informational/interactive UI graphics (speaker markers, Atmos object markers, active VU bars, and sparklines) meet `>= 3:1` contrast in both dark and light themes (decorative SVG gridlines and meter tracks are exempt under WCAG 2.1 SC 1.4.11).
*   **Rollout & Rollback:**
    *   All protocol additions (`"level_match_bandlimited"` capability, `CalibrationChimeRequest.lead_in_ms`, `"pink_noise_bandlimited"`, `?visualizer=true`, `"telemetry.visualizer"`, `PlayerStateSnapshot` Theater fields, and Phase 5 `"eac3-joc"` / `"eac3_joc"`) are additive and backward-compatible with Spec 0 `v=1`.
    *   An optional environment flag `SPATIALFIN_AVR_DISABLE_EAC3_JOC=true` forces FFmpeg bed-only E-AC-3 decoding and omits `"eac3-joc"` from `supported_audio_codecs` on service restart without rolling back the container image.

--------------------------------------------------------------------------------

## Additional Resources

*   **Spec 0 — Wire Protocol:** [theater-audio-protocol-v1.md](./theater-audio-protocol-v1.md) & [schemas/theater-audio/v1/](../../schemas/theater-audio/v1/)
*   **Spec 1 — Android Client Architecture:** [spatialfin-theater-audio-android-client.md](./spatialfin-theater-audio-android-client.md)
*   **Spec 2 — Rust AVR Service & Hardware:** [spatialfin-avr-rust-service-and-hardware.md](./spatialfin-avr-rust-service-and-hardware.md)
*   **Roadmap v2 (Completed Phases A–D):** [spatialfin-theater-audio-roadmap-v2.md](./spatialfin-theater-audio-roadmap-v2.md)
*   **ETSI Standards Referenced:** ETSI TS 102 366 (Digital Audio Compression AC-3 / Enhanced AC-3, Annex E & H EMDF) and ETSI TS 103 420 (Backwards-compatible object audio carriage using Enhanced AC-3 / JOC + OAMD).

## Future Improvements

*   **Night Mode (DRC) & Dialog Boost + Matching XR Voice Commands:** Soft-knee broadband dynamic range compressor and center/vocal-band boost persisted per room, wired into XR/Beam/TV/WebXR HUDs and `TheaterVoiceGrammar`.
*   **Calibrated `UMIK-1` LFE Auto Level-Matching & Optional Verification Sweep:** Enable automated `LFE*` trim solving whenever a verified `UMIK-1` calibration file is loaded in `TheaterCalibrationViewModel`, plus an optional post-trim acoustic verification sweep.
*   **Live Calibration VU Monitoring:** Opt-in live VU toggle during idle calibration chimes/sweeps without consuming persistent idle WS slots.

--------------------------------------------------------------------------------

## Detailed Implementation Plan

### Additive Protocol & Wire Contracts (Reference)

All Spec 0 `v=1` additions use `#[serde(default)]` in Rust and nullable/default values in Kotlin so older clients and servers interoperate:

```text
Spec 0 HTTP & Capabilities Additions:
  GET /api/v1/info & hello rpc.ok:
    capabilities (BTreeMap<String, Value> / AvrCapabilities):
      "level_match_bandlimited": bool (Phase 2; true on v3+ servers)
      "eac3_joc": bool                (Phase 5; true when SPATIALFIN_AVR_DISABLE_EAC3_JOC != true)
    supported_audio_codecs += "eac3-joc" (Phase 5; all 19 canonical tokens when enabled)

  POST /api/v1/calibration/chime:
    CalibrationChimeRequest:
      signal: "chime" | "pink_noise" | "pink_noise_burst" | "pink_noise_bandlimited"
      lead_in_ms: Option<u32> (default None; validated 0..=5000 ms silence warm-up prelude before burst)

Spec 0 WebSocket Additions (Opt-In Read-Only Visualizer Only):
  GET /ws/v1/control?room_id=<id>&visualizer=true
    (authenticates via POST /api/v1/ws/ticket -> Sec-WebSocket-Protocol: spatialfin-avr.v1, ticket.<id>;
     read-only: inbound RPC text frames rejected with rpc.error "forbidden_observer_mode";
     quota: MAX_VISUALIZER_OBSERVERS = 8 separate from MAX_WS_OBSERVERS = 16 -> 24 total, 503 too_many_connections)

  Server -> Opt-In Observer Event (10 Hz while room state is "playing" and >= 1 visualizer subscriber is connected):
    WsEnvelope { v: 1, type: "telemetry.visualizer", id: null, session_id: Some(active_session_id), ts_us }
    payload: {
      "renderer_mode": "bed" | "truehd_vbap" | "eac3_joc",
      "room_profile_version": u32,
      "drift_us": i64,
      "resampler_ppm": f64,
      "objects": [
        { "id": u8, "x": f32, "y": f32, "z": f32, "gain_db": f32 }
        // non-unit-vector room-box: x in [-1,1] L->R, y in [-1,1] floor->ceiling, z in [-1,1] front->back; gain_db = OAMD gain
      ],
      "speakers": [
        { "role": String, "rms_dbfs": f32, "peak_dbfs": f32, "clipped": bool }
        // rms_dbfs & peak_dbfs clamped to >= -96.0 dBFS silence floor; clipped = pre-limiter engagement
      ]
    }

  Phase 5 Existing Event Additions (TelemetrySessionPayload / AvrStatusResponse / DecoderFallbackPayload):
    renderer_mode   += "eac3_joc" (canonical Spec 0 token)
    fallback_reason += "joc_parse_error"
    WS event "decoder.fallback": { from_chain, to_chain, codec_active, renderer_mode: "bed", reason }

Auto Speaker Level-Matching Solver Invariants (TheaterLevelMatcher):
  1. Filter: 4th-order Linkwitz-Riley (LR4) 500 Hz - 2 kHz bandpass (2x Q=0.7071 HPF + 2x LPF).
  2. Ambient: ambientDbfs = rms_dbfs(lr4_bandpass(capture(1.5s))).
  3. Per configured non-LFE speaker (front stage FC/FL/FR/STEREO_L/STEREO_R first):
       POST /api/v1/calibration/chime(signal="pink_noise_bandlimited", duration_ms=2500,
                                      gain_dbfs=selectedGainDbfs.coerceAtMost(-18.0),
                                      lead_in_ms=(1500 if first else null)); // returns immediately on queue
       capture(lead_in_ms + 650ms + 2500ms + 1000ms);
       detect steady plateau (> ambientDbfs + 10 dB, discarding 200 ms from onset and offset edges);
       measuredDbfs[role] = median(200 ms window RMS);
       snrDb[role] = measuredDbfs[role] - ambientDbfs; require snrDb[role] >= 15.0 dB.
  4. Cut-only solver (excluding LowSnr / Clipped channels):
       refDbfs = measuredDbfs["FC"] ?: measuredDbfs["FL"] ?: measuredDbfs["STEREO_L"] ?: median(measuredDbfs.values)
       rawTrimDb[role] = refDbfs - measuredDbfs[role]
       shift = max(0.0, max(rawTrimDb.values))
       proposedTrimDb[role] = round1dp((rawTrimDb[role] - shift).coerceIn(-12.0, 0.0))
  5. Persistence: Apply Trims -> PUT /api/v1/room/profile (If-Match; retry once on 412/409 version_conflict);
                  client-side Revert restores backed-up pre-calibration trims via PUT /api/v1/room/profile.
```

### Target Files to Create/Modify

#### Phase 1 — Web UI Light/Dark Theme Toggle & Live Atmos/VU/Drift Visualizer (`spatialfin-avr`)

1.  `spatialfin-avr/crates/avr-protocol/src/lib.rs` (**Modify**)
    *   **Type / Scope:** Rust protocol crate (`avr-protocol`).
    *   **Proposed Changes:** Add `TelemetryVisualizerPayload` (`renderer_mode: String`, `room_profile_version: u32`, `drift_us: i64`, `resampler_ppm: f64`, `objects: Vec<VisualizerObjectTelemetry>`, `speakers: Vec<VisualizerSpeakerTelemetry>`), `VisualizerObjectTelemetry`, and `VisualizerSpeakerTelemetry`. Define `pub const MAX_VISUALIZER_OBSERVERS: usize = 8`.
    *   **Rationale:** Defines Spec 0 `v=1`-compatible visualizer wire DTOs and the read-only observer quota constant.

2.  `spatialfin-avr/bins/spatialfin-avr/src/spatial.rs`, `spatialfin-avr/bins/spatialfin-avr/src/truehd_vbap.rs`, & `spatialfin-avr/bins/spatialfin-avr/src/dsp.rs` (**Modify**)
    *   **Type / Scope:** Spatial renderer trait, TrueHD Atmos renderer, and physical DSP limiter metering.
    *   **Proposed Changes:**
        *   In `spatial.rs`, define `Copy` `VisualizerObjectSlot` (`id: u8`, `active: u8`, `x: f32`, `y: f32`, `z: f32`, `gain_db: f32`) and add `fn snapshot_objects(&self, out: &mut [VisualizerObjectSlot; 16]) -> usize` (default `0`) to `SpatialRenderer`.
        *   In `truehd_vbap.rs`, implement `snapshot_objects` exporting non-unit-vector room-box coordinates (`x = oamd_x * 2 - 1`, `y = oamd_z`, `z = oamd_y * 2 - 1`) and OAMD `gain_db`, sorted by `gain_db` descending (retaining the 16 loudest active objects) without heap allocations.
        *   In `dsp.rs`, record per-speaker pre-limiter engagement (`shaped.abs() > LIMITER_CEILING_LINEAR`) on `ProcessedPhysicalBlock` so post-limiter clamping (`-1.50000004 dBFS`) never hides clipping.
    *   **Rationale:** Exposes accurate Atmos trajectories and pre-limiter clip detection without heap allocations on the RT thread.

3.  `spatialfin-avr/bins/spatialfin-avr/src/visualizer.rs` (**Create**), `spatialfin-avr/bins/spatialfin-avr/src/lib.rs`, `spatialfin-avr/bins/spatialfin-avr/src/runtime.rs`, & `spatialfin-avr/bins/spatialfin-avr/src/multi_room.rs` (**Modify**)
    *   **Type / Scope:** Dedicated visualizer state/publisher module, RT audio thread (`spatialfin-dsp-rt`), and multi-room session orchestrator.
    *   **Proposed Changes:**
        *   Export `pub mod visualizer;` in `lib.rs`. In `visualizer.rs`, define `VisualizerFrame` (`renderer_mode: u8`, `room_profile_version: u32`, `speaker_roles: Arc<[String]>`, `object_count: u8`, `objects: [VisualizerObjectSlot; 16]`, `speaker_count: u8`, `speakers: [VisualizerSpeakerSlot; 16]`), shared via `Arc<std::sync::Mutex<VisualizerFrame>>` plus `Arc<tokio::sync::Notify>`, and a `spawn_visualizer_publisher(...)` task shut down via `tokio::sync::watch::Sender<bool>`.
        *   In `runtime.rs`, add `pub visualizer_frame: Option<Arc<VisualizerHandle>>` to `PipelineLaunchParams`. Accumulate `sum_sq[16]`, `max_abs[16]`, and pre-limiter `any_clipped[16]` across every 10 ms `ProcessedPhysicalBlock`. Every 10th block (`100 ms` = `10 Hz`, `4,800` frames), clamp `rms_dbfs`/`peak_dbfs` floor to `-96.0_f32`, read `renderer.live_metrics().0` and `renderer.snapshot_objects(...)`, publish via non-blocking `try_lock()`, reset accumulators, and call `notify.notify_one()` only when `visualizer_tx.receiver_count() > 0`.
        *   In `multi_room.rs`, own `visualizer_tx: tokio::sync::watch::Sender<Option<Arc<String>>>`, `visualizer_handle`, and `visualizer_shutdown_tx: tokio::sync::watch::Sender<bool>` on `RoomBackend`. Guard publisher spawn in `RoomBackend::from_record` with `if let Ok(rt) = tokio::runtime::Handle::try_current()`, pass `visualizer_handle` (initialized with launch-time `speaker_roles` and `room_profile_version`) in `playback_ready`, reset `VisualizerFrame` wherever `self.live_renderer.reset()` runs, cancel via `visualizer_shutdown_tx.send(true)` inside `shutdown_gracefully()`, implement async `ControlPlaneBackend::subscribe_visualizer` on `RoomBackend` and delegate on `MultiRoomAvrBackend`. The publisher reads `VisualizerFrame` (zero `RoomInner` locks) + `drift_us`/`resampler_ppm` from `shared_drift` (`VideoDriftController`), skips `LiveRendererModeCode::Idle` (`0`), and publishes one `WsEnvelope` (`v: PROTOCOL_VERSION`, `msg_type: "telemetry.visualizer"`, `id: None`, `session_id: Some(active_session_id)`, `ts_us: clock_boottime_us()`) as `Arc<String>`.
    *   **Rationale:** Keeps `multi_room.rs`/`runtime.rs` modular, eliminates `tokio-util`, eliminates beat jitter and `RoomInner` lock contention, prevents `-inf` JSON `null`s, and isolates playback sockets from visualizer traffic.

4.  `spatialfin-avr/crates/avr-protocol/src/http.rs`, `spatialfin-avr/crates/avr-protocol/src/ws.rs`, `spatialfin-avr/bins/spatialfin-avr/src/main.rs`, `spatialfin-avr/bins/spatialfin-avr/tests/tls_and_controls.rs`, & `spatialfin-avr/bins/spatialfin-avr/tests/multi_room.rs` (**Modify**)
    *   **Type / Scope:** Control-plane HTTP/WS router, trait hook, CSP header, and `ControlPlaneState` initializers.
    *   **Proposed Changes:**
        *   In `http.rs`: add `fn subscribe_visualizer(&self) -> BoxFuture<'_, Option<tokio::sync::watch::Receiver<Option<Arc<String>>>>> { Box::pin(async { None }) }` to `ControlPlaneBackend`; add standard `#[serde(default)] pub visualizer: bool` to `RoomQuery`; add `pub ws_visualizer_observer_count: AtomicUsize` to `ControlPlaneState`; construct per-request `connect-src 'self' ws://<host> wss://<host>` from the sanitized `Host` header in `web_ui_handler`.
        *   In `ws.rs`: when `query.visualizer == true`, enforce `ws_visualizer_observer_count < MAX_VISUALIZER_OBSERVERS` (returning `503 too_many_connections` without touching the 16 control slots), construct an RAII `Drop` guard moved into `ws.on_upgrade` (for both observer counters), enforce **read-only mode** (rejecting inbound `Message::Text` frames with `rpc.error` `forbidden_observer_mode`), forward `visualizer_rx.changed()` payloads, and close with `1001` if `visualizer_rx.changed()` returns `Err`.
        *   Initialize `ws_visualizer_observer_count: AtomicUsize::new(0)` in `ControlPlaneState` struct literals in `main.rs`, `tests/tls_and_controls.rs`, and `tests/multi_room.rs`.
    *   **Rationale:** Fixes async trait compilation, `ControlPlaneState` literal compilation, WS privilege escalation, upgrade-abort slot leaks, and Safari/WebKit CSP safely.

5.  `spatialfin-avr/crates/avr-protocol/src/web_ui.html` (**Modify**)
    *   **Type / Scope:** Zero-dependency embedded single-file Web UI.
    *   **Proposed Changes:**
        *   **Light/Dark Theme Toggle:** Add an inline blocking `<script>` in `<head>` before `<style>` (wrapped in `try/catch`) reading `localStorage.getItem("spatialfin_avr_theme")` (`"system" | "light" | "dark"`), setting `dataset.theme` (`delete document.documentElement.dataset.theme` for `"system"`) and `<meta name="color-scheme">` (`"dark light"`, `"light"`, or `"dark"`). Define dark `:root` baseline, light overrides (`:root[data-theme="light"]` and `@media (prefers-color-scheme: light) { :root:not([data-theme="dark"]) }`), `:root[data-theme="dark"]`, and 14 semantic tokens: `--svg-bg` (`#0f141c` / `#f8fafc`), `--svg-grid` (`rgba(169,177,190,0.18)` / `rgba(30,41,59,0.16)`), `--svg-axis` (`rgba(164,201,254,0.45)` / `rgba(37,99,235,0.45)`), `--svg-label` (`#cbd5e1` / `#1e293b`), `--svg-speaker-fill` (`#1e293b` / `#ffffff`), `--svg-speaker-stroke` (`#60a5fa` / `#2563eb`), `--svg-object-floor` (`#38bdf8` / `#0284c7`), `--svg-object-height` (`#f59e0b` / `#b45309`), `--vu-track` (`#1e293b` / `#e2e8f0`), `--vu-ok` (`#22c55e` / `#15803d`), `--vu-warn` (`#f59e0b` / `#b45309`), `--vu-clip` (`#ef4444` / `#b91c1c`), `--spark-drift` (`#60a5fa` / `#1d4ed8`), `--spark-ppm` (`#a78bfa` / `#6d28d9`). Migrate hardcoded `rgba(...)` in `renderFloorplan()` to CSS tokens and add the `.topbar-actions` 3-state `Theme: System / Light / Dark` button.
        *   **Auto-Connect Live Visualizer Client:** While selected room `state === "playing"` and `document.visibilityState === "visible"`, fetch a single-use ticket (`POST /api/v1/ws/ticket` with `AbortController` + generation token; stop reconnect on `401` and wire `clearSession()` to abort timers/sockets) and connect to `/ws/v1/control?room_id=<id>&visualizer=true` (deriving `ws:`/`wss:` from `location.protocol`). Pause 2 s REST polling only while WS updates `state.roomStatus` from `telemetry.session`/`room.state_changed`. Close the WS with a normal close frame and reset dots/VU to `-60 dBFS` on `"paused"`, `"stalled"`, `"idle"`, hidden (`visibilitychange`), room switch, or sign-out. On unexpected disconnect while playing, fall back to 2 s REST without displaying an error banner and retry with `2 s -> 4 s -> 8 s` backoff capped at 5 attempts.
        *   **SVG Atmos Object Overlay, VU Bars & Sparkline:** Recreate `<g id="svg-atmos-objects" pointer-events="none">` at the end of `renderFloorplan()` via existing `svgEl` + `textContent` and rebind the `requestAnimationFrame` SVG node cache (100 ms linear interpolation, clearing on empty `objects`). Project `(x, z)` onto the configured speakers' physical `[min_x..max_x] × [min_z..max_z]` bounding box, scale radius from `gain_db` (`[-48, 0] dBFS` -> `4..12 px`), label with object `id`, color by `y` (`< 0.25` floor, `>= 0.25` height + outer stroke ring), animate `data-vu-role="<ROLE>"` bars in `renderPairedSpeakers()` via `transform: scaleX(...)`, and render a 60-sample inline SVG `drift_us` sparkline (`±50 ms`) with numeric `resampler_ppm` readout.
    *   **Rationale:** Delivers real-time spatial diagnostics and high-contrast light/dark themes in a single offline-capable HTML file under strict per-host CSP.

*   **Phase 1 Checkpoint:** `cargo build --workspace && cargo clippy --workspace --all-targets -- -D warnings && cargo test -p avr-protocol && cargo test -p spatialfin-avr --test tls_and_controls --test multi_room` + Node `vm.Script` syntax check on `web_ui.html`.

#### Phase 2 — Auto Speaker Level-Matching (`spatialfin-avr` & SpatialFin)

6.  `spatialfin-avr/crates/avr-protocol/src/lib.rs`, `spatialfin-avr/bins/spatialfin-avr/src/calibration_audio.rs`, `spatialfin-avr/bins/spatialfin-avr/src/dsp.rs`, & `spatialfin-avr/bins/spatialfin-avr/src/multi_room.rs` (**Modify**)
    *   **Type / Scope:** Calibration protocol DTO, audio generator, unified DSP trim ownership, and chime dispatcher.
    *   **Proposed Changes:**
        *   In `avr-protocol/src/lib.rs`, add `#[serde(default)] pub lead_in_ms: Option<u32>` to `CalibrationChimeRequest` and validate `"pink_noise_bandlimited"` alongside `"chime" | "pink_noise" | "pink_noise_burst"` plus `lead_in_ms <= 5_000` in `validate_calibration_chime`.
        *   In `calibration_audio.rs`, add `generate_bandlimited_pink_noise_signal(sample_rate_hz, duration_ms, gain_dbfs)` reusing `crate::dsp::Lr4Filter::highpass(500.0, fs)` and `Lr4Filter::lowpass(2000.0, fs)` (`500 Hz – 2 kHz`), RMS-calibrated to `gain_dbfs.min(-18.0)` and peak-guarded below `LIMITER_CEILING_LINEAR` (`-1.5 dBFS`) with 20 ms Hann fade-in/out.
        *   In `dsp.rs`, update `PhysicalChannelState::new` to read `config.trim_db` (`RoomSpeakerConfig.trim_db`) as the single authoritative playback trim.
        *   In `multi_room.rs`: advertise `"level_match_bandlimited": true` in `RoomBackend::info()` `capabilities`; copy EQ trims into `room_profile.speakers` on `apply_calibration` and restore on `revert_calibration` (plus one-time load migration for existing rooms with non-zero EQ trim and `0.0` speaker trim); add `if g.active_session.is_some()` -> `409 session_busy` in `RoomBackend::play_chime`; match `req.signal == "pink_noise_bandlimited"` **before** `req.signal.starts_with("pink_noise")`; prepend `lead_in_ms` silence frames reusing `play_lip_sync_chirp`'s warm-up pattern.
    *   **Rationale:** Excludes frequencies affected by microphone bass roll-off (`< 120 Hz`) and low-frequency room modes (`< 300 Hz`), wakes cold HDMI/SendSpin DACs without stateful keepalive timers, and unifies playback trim ownership in `RoomSpeakerConfig.trim_db`.

7.  `SpatialFin/fcast/src/main/java/dev/jdtech/jellyfin/cast/adapter/sendspinavr/SendspinAvrProtocolModels.kt` & `SpatialFin/fcast/src/main/java/dev/jdtech/jellyfin/cast/adapter/sendspinavr/SendspinAvrRequestValidator.kt` (**Modify**)
    *   **Type / Scope:** `:fcast` Spec 0 DTOs and request validator.
    *   **Proposed Changes:** Add nullable `@SerialName("lead_in_ms") val leadInMs: Int? = null` to `CalibrationChimeRequest` (preserving existing chime JSON payloads under `encodeDefaults = true`) and `@SerialName("level_match_bandlimited") val levelMatchBandlimited: Boolean = false` to `AvrCapabilities`. In `SendspinAvrRequestValidator.kt`, validate `signal` against `setOf("chime", "pink_noise", "pink_noise_burst", "pink_noise_bandlimited")` and `leadInMs` in `0..5_000`.
    *   **Rationale:** Aligns Android DTOs and client-side validation with Phase 2's Spec 0 contract with zero Phase 5 leakage and zero dead production visualizer DTOs.

8.  `SpatialFin/fcast/session-ui/src/main/java/dev/spatialfin/fcast/session/calibration/TheaterLevelMatcher.kt` (**Create**)
    *   **Type / Scope:** `:fcast:session-ui` acoustic level matcher (pure-Kotlin DSP/solver plus `CalibrationCapture` orchestration).
    *   **Proposed Changes:** Implement pure testable companion helpers (`lr4Bandpass500To2000Hz`, `detectSteadyWindow`, `medianWindowRmsDbfs`, `solveCutOnlyTrims`) and coroutine orchestration:
        *   Acquire a `VoiceCaptureSuspensionRegistry` token, read `CalibrationCapture.Result.usedUnprocessedSource` (emitting `AgcFallbackWarning` when `false`, and `AgcDriftDetected` if `>= 6` steady `200 ms` sub-windows exist and the final three drop `> 2.0 dB` below the first three), and flag `Clipped` if `abs(sample) >= 32700`.
        *   Enumerate all configured non-LFE speakers from `RoomProfileResponse.speakers` (skipping `LFE*` explicitly, warning on duplicate non-LFE roles, requiring `>= 2` unique roles; marking a role `SkippedChannel(role, "offline")` if `play_chime` returns `503 speaker_offline_critical`).
        *   Record a 1.5 s ambient baseline, then step through eligible speakers (front stage `FC`, `FL`, `FR`, `STEREO_L`, `STEREO_R` first): call `POST /api/v1/calibration/chime` (`signal = "pink_noise_bandlimited"`, `duration_ms = 2500`, `gain_dbfs = selectedGainDbfs.coerceAtMost(-18.0)`, `lead_in_ms = if (isFirst) 1500 else null`), immediately capture `lead_in_ms + 650 + 2500 + 1000 ms`, detect steady plateau (`> ambientDbfs + 10.0 dB`, discarding `200 ms` from onset and offset edges; no-plateau or `< 3` `200 ms` sub-windows -> `LowSnr`), compute median `200 ms` RMS, and wait `>= 1.0 s` decay.
        *   Validate `SNR >= 15.0 dB` (excluding `LowSnr`/`Clipped` channels from `refDbfs`/`shift`), solve cut-only trims (`max <= 0.0 dB`, clamped `[-12.0, 0.0] dB`, `0.1 dB` step), and return `LevelMatchResult`.
    *   **Rationale:** Keeps DSP math and solver invariants deterministically testable on the JVM while handling cold HDMI wake-up, idle rooms, and mic fallback safety.

9.  `SpatialFin/fcast/session-ui/src/main/java/dev/spatialfin/fcast/session/calibration/TheaterLevelMatchCard.kt` (**Create**), `SpatialFin/fcast/session-ui/src/main/java/dev/spatialfin/fcast/session/calibration/TheaterCalibrationViewModel.kt`, & `SpatialFin/fcast/session-ui/src/main/java/dev/spatialfin/fcast/session/calibration/TheaterCalibrationScreen.kt` (**Modify**)
    *   **Type / Scope:** `:fcast:session-ui` Room Calibration ViewModel & modular Compose card.
    *   **Proposed Changes:**
        *   In `TheaterCalibrationViewModel.kt`: fetch `httpClient.getInfo(scopedEndpoint, token)` inside `refreshRoomState()` and expose `levelMatchSupported = info.capabilities.levelMatchBandlimited`, `levelMatchRunning`, `levelMatchProgressRole`, `levelMatchResult`, and `previousTrimsBackup: Map<String, Double>` on `UiState`; add `startAutoLevelMatch()`, `cancelAutoLevelMatch()`, `applyLevelMatchTrims()` (updating `trimDb` only on measured roles, preserving `LFE*`, retrying once after ETag reload on `error_code == "version_conflict"` whether HTTP `412` or `409`), and `revertLevelMatchTrims()`; call `stopSplHeadroomMeter()` before starting level-match; add `"session_busy"` (alongside `"calibration_in_progress"` and `"speaker_busy"`) in `applyError(...)`; cancel `levelMatchJob` in `onCleared()` and clear `levelMatchResult`/`previousTrimsBackup` in `selectRoom()`/`bindRoom()`.
        *   Create `TheaterLevelMatchCard.kt` rendered from `TheaterCalibrationScreen.kt` via existing `runWithMicPermission { ... }`, displaying server-upgrade hint when `!levelMatchSupported`, `AgcFallbackWarning`, skipped `LFE*`/offline notes, `LowSnr` physical-amplifier-gain guidance, `Old -> New trim_db` review table, **Apply Trims**, and **Revert**.
    *   **Rationale:** Modularizes the UI card out of `TheaterCalibrationScreen.kt`, adds missing `getInfo()` capability gating, and ensures scoped coroutine cancellation and microphone permission gating.

*   **Phase 2 Checkpoint:** `cargo test -p spatialfin-avr --test calibration_synth --test multi_room` + `./gradlew :fcast:testDebugUnitTest :fcast:session-ui:testDebugUnitTest :fcast:session-ui:assembleDebug`.

#### Phase 3 — XR Voice Commands for Theater Audio (SpatialFin)

10. `SpatialFin/player/core/src/main/java/dev/jdtech/jellyfin/player/core/splitav/SplitAvTheaterBridge.kt`, `SpatialFin/player/session/src/main/java/dev/jdtech/jellyfin/player/session/voice/PlayerStateSnapshot.kt`, & `SpatialFin/player/session/src/main/java/dev/jdtech/jellyfin/player/session/voice/XrPlayerAction.kt` (**Modify**)
    *   **Type / Scope:** `:player:core` Theater snapshot contract & `:player:session` voice state/action contracts.
    *   **Proposed Changes:** Add `val maxSafeVolume: Double = 0.90` to `TheaterSessionSnapshot` (populated from AVR status/profile). Add `@Immutable data class TheaterRoomChoice(val receiverId: String, val roomName: String)` and five defaulted fields to `PlayerStateSnapshot` (`theaterAudioActive`, `theaterRoomName`, `theaterAvailableRooms: ImmutableList<TheaterRoomChoice>`, `theaterEqBypass`, `theaterUpmixMode`). Add `SwitchTheaterRoom(receiverId, roomName)`, `ReturnToHeadsetAudio`, `AdjustTheaterVolume(percentage, delta, muted)`, `SetTheaterEqBypass(enabled)`, and `SetTheaterUpmixMode(mode)` to `XrPlayerAction`.
    *   **Rationale:** Exposes active Theater Audio state, typed room choices, and volume ceiling across module boundaries without adding `:fcast` to `:player:session`.

11. `SpatialFin/player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/voice/TheaterVoiceGrammar.kt` (**Create**) & `SpatialFin/player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/voice/SpatialCommandCoordinator.kt` (**Modify**)
    *   **Type / Scope:** `:player:xr` deterministic voice grammar & command coordinator.
    *   **Proposed Changes:** Create `TheaterVoiceGrammar` exposing `fun match(normalized: String, playerState: PlayerStateSnapshot): XrPlayerAction?` gated on `playerState.screenContext == VoiceScreenContext.PLAYER && playerState.theaterAudioActive`. Handle headset fold-back, room switching (exact case-insensitive then normalized token/substring match preferring non-current rooms, yielding to `audioTrackNames` or `MediaStreamLanguage` when no explicit `"room"`/`"theater"` keyword is present, returning `null` if unmatched), AVR volume/mute (sharing volume parsing with `SpatialCommandCoordinator.extractVolumeAdjustment` for `%`-stripped input, default `±0.10f` nudge, anchored whole-utterance `"mute"` / `"unmute"`), anchored EQ bypass, and all 4 upmix modes (`native` via *"native" / "native upmix" / "direct" / "turn off upmix"*, `all_channel_stereo`, `dts_height_upmix`, `neural_height`). Invoke `TheaterVoiceGrammar.match(...)` inside `SpatialCommandCoordinator.parse()` immediately between `MusicVoiceGrammar.match` and `exactKeywordMatch`.
    *   **Rationale:** Provides deterministic offline intent parsing for Theater Audio on Galaxy XR (target `< 1 ms`) while reusing existing volume-parsing logic and adding zero LLM prompt tokens.

12. `SpatialFin/player/session/src/main/java/dev/jdtech/jellyfin/player/session/voice/PlayerSessionController.kt`, `SpatialFin/player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/PlayerSnapshotBuilder.kt`, `SpatialFin/player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/SpatialPlayerScreen.kt`, & `SpatialFin/player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/XrPlayerActivity.kt` (**Modify**)
    *   **Type / Scope:** `:player:session` dispatcher & `:player:xr` screen/IPC wiring.
    *   **Proposed Changes:**
        *   Add a single optional `onTheaterAudioAction: ((XrPlayerAction) -> String?)? = null` callback to `PlayerSessionController` dispatching all 5 Theater `XrPlayerAction` variants (returning `"Theater audio is not active"` when callback is `null` or returns `null`).
        *   Pass `theaterSnapshot: TheaterSessionSnapshot?` into `buildPlayerStateSnapshot(...)` in `PlayerSnapshotBuilder.kt` (deriving `theaterRoomName` from `availableRooms.firstOrNull { it.isCurrent }?.roomName ?: roomGeometry?.roomName ?: serverName` and mapping `availableRooms` to `TheaterRoomChoice`) at both call sites in `SpatialPlayerScreen.kt` (`currentRecommendationSnapshot()` and `requestVoiceCommand()`).
        *   Wire `onTheaterAudioAction` in `SpatialPlayerScreen.kt` reading `SplitAvTheaterBridge.snapshot.value` live to emit `SwitchRoom(receiverId)` (or `"Already playing in $roomName"` if current), `onEndSplitAvFromMaster()`, `SetVolume(nextVol.coerceIn(0.0, snap.maxSafeVolume), nextMuted)` (mute-only preserves `snap.masterVolume`), `SetEqBypass(nextBypass)`, or `SetUpmixMode(mode)`, returning concise visual HUD confirmation strings (`"Switching audio to $roomName"`, `"Returning to headset audio"`, `"Theater volume $pct%"` / `"Theater audio muted"` / `"Theater audio unmuted"`, `"EQ bypass enabled"` / `"EQ bypass disabled"`, `"Upmix set to $label"`).
        *   In `XrPlayerActivity.kt`, deduplicate `onEndSplitAvFromMaster` to emit a single fold-back IPC path instead of firing both `requestEndFromMaster()` and `FoldBackRequested`.
    *   **Rationale:** Executes Theater voice actions without stale closures, additional constructor parameters, double fold-back races, or TTS playback interruptions.

*   **Phase 3 Checkpoint:** `./gradlew :player:core:testDebugUnitTest :player:xr:testDebugUnitTest :player:xr:assembleDebug`.

#### Phase 4 — Shared Spec 0 Fixtures, Contract Tests & Documentation Sync (`spatialfin-avr` & SpatialFin)

13. `spatialfin-avr/schemas/theater-audio/v1/` & `SpatialFin/schemas/theater-audio/v1/` (**Modify**)
    *   **Type / Scope:** Canonical mirrored Spec 0 fixtures & `SHA256SUMS`.
    *   **Proposed Changes:** Add 2 `valid/` golden fixtures for Phases 1–2 and register them in `fixtures/manifest.json` (`58` total, `47` valid):
        *   `valid/calibration_chime_bandlimited_req.json` (`transport: "http"`, `message_type: null`, `schema_kind: "calibration_chime_req"`, `direction: "client_to_server"`, `enforced_by: "both"`).
        *   `valid/telemetry_visualizer_playing.json` (`transport: "ws"`, `message_type: "telemetry.visualizer"`, `schema_kind: "telemetry_visualizer"`, `direction: "server_to_client"`, `enforced_by: "both"`).
        *   Regenerate `SHA256SUMS` using `LC_ALL=C` sorted relative paths and keep both directories byte-identical.
    *   **Rationale:** Guards cross-repo Spec 0 wire parity for Phases 1–4 without premature Phase 5 fixture leakage.

14. **Tests for Phases 1–4 (`spatialfin-avr` & SpatialFin):**
    *   **Type / Scope:** Cross-repo contract, unit, and integration test suites.
    *   **Proposed Changes:**
        *   `spatialfin-avr/crates/avr-protocol/tests/protocol_contract.rs` & `SpatialFin/fcast/src/test/java/dev/jdtech/jellyfin/cast/TheaterAudioSchemaContractTest.kt` (**Modify**) — validate the 2 new fixtures (`58` total, `47` valid), adding test-only `@Serializable` `TelemetryVisualizerPayload` structs inside `TheaterAudioSchemaContractTest.kt` for `schema_kind == "telemetry_visualizer"`, plus `lead_in_ms` / `"pink_noise_bandlimited"` / `AvrCapabilities.levelMatchBandlimited`.
        *   `spatialfin-avr/bins/spatialfin-avr/tests/calibration_synth.rs` & `spatialfin-avr/bins/spatialfin-avr/tests/multi_room.rs` (**Modify**) — verify `generate_bandlimited_pink_noise_signal` concentrates `>= 90%` spectral energy within `500 Hz – 2 kHz` below `LIMITER_CEILING_LINEAR`, test `lead_in_ms` validation (`<= 5_000`), `409 session_busy` during active playback, `"pink_noise_bandlimited"` dispatch ahead of `starts_with("pink_noise")`, and unified `RoomSpeakerConfig.trim_db` playback authority across `apply_calibration` / `put_room_profile` / `revert_calibration`.
        *   `spatialfin-avr/bins/spatialfin-avr/tests/tls_and_controls.rs` (**Modify**) — verify `?visualizer=true` receives `telemetry.visualizer` while playing (with `-96.0` silence floor, `u32` version, and pre-limiter clip flag), rejects inbound mutating RPCs with `forbidden_observer_mode`, enforces `MAX_VISUALIZER_OBSERVERS = 8` without blocking the 16 control slots, decrements counters on disconnect/upgrade abort, closes `1001` on room delete, and verifies per-host `connect-src 'self' ws://<host> wss://<host>` CSP.
        *   `SpatialFin/fcast/session-ui/src/test/java/dev/spatialfin/fcast/session/calibration/CalibrationPureTest.kt` (**Modify**) — test LR4 bandpass RMS math, onset-gated steady-window detection (including no-plateau -> `LowSnr`), cut-only trim recovery within `±0.5 dB` (`[-12.0, 0.0] dB`), `SNR < 15 dB` & `Clipped` exclusion, `LFE*` skip diagnostics, and 3-vs-3 `AgcDriftDetected` (`< 6` windows skipped).
        *   `SpatialFin/player/xr/src/test/java/dev/jdtech/jellyfin/player/xr/voice/TheaterVoiceGrammarTest.kt` (**Create**), `SpatialFin/player/xr/src/test/java/dev/jdtech/jellyfin/player/xr/voice/SpatialCommandCoordinatorTest.kt` (**Modify**), & `SpatialFin/player/xr/src/test/java/dev/jdtech/jellyfin/player/xr/voice/PlayerSessionControllerTest.kt` (**Modify**) — verify all 5 Theater voice intents (including `native` upmix), `VoiceScreenContext.PLAYER && theaterAudioActive` gate, language-track disambiguation, `onTheaterAudioAction` dispatch + confirmation/fallback strings, and `maxSafeVolume` clamping.
    *   **Rationale:** Covers the new wire contracts, DSP invariants, observer concurrency/security guards, and voice disambiguation rules introduced in Phases 1–4.

15. **Documentation & Website Sync for Phases 1–4 (`spatialfin-avr` & SpatialFin):**
    *   **Type / Scope:** Repository technical references and published user guides.
    *   **Proposed Changes:** Update `spatialfin-avr/README.md`, `SpatialFin/GEMINI.md`, `SpatialFin/README.md`, `SpatialFin/site/pages/guides/theater-audio.html`, and `SpatialFin/site/pages/guides/xr-cinema-voice.html` to document Auto Speaker Level-Matching, XR Voice Theater Audio commands, Live Web UI Atmos/VU/Drift visualizer, and Web UI Light/Dark theme toggle.
    *   **Rationale:** Keeps repository reference docs and published website guides synchronized with shipped Phases 1–4 capabilities per `GEMINI.md`.

*   **Phase 4 Checkpoint:** `(cd spatialfin-avr/schemas/theater-audio/v1 && sha256sum -c SHA256SUMS) && diff -ru SpatialFin/schemas/theater-audio/v1 spatialfin-avr/schemas/theater-audio/v1` + `cargo test --workspace` + `./gradlew :fcast:testDebugUnitTest :fcast:session-ui:testDebugUnitTest :player:core:testDebugUnitTest :player:xr:testDebugUnitTest` + `node site/build.mjs && node site/verify.mjs && node --test site/test/site-scripts.test.mjs`.

#### Phase 5 — E-AC-3 JOC (DD+ Atmos) In-Process Rust Decoder (Gated on Phase 0 Real-Bitstream Spike) (`spatialfin-avr` & SpatialFin)

> **Phase 0 Gate:** Before starting items 16–21, complete a standalone conformance spike against real 5.1.2 and 7.1.4 DD+ Atmos bitstreams verifying: (a) ARM64 RT decode CPU `< 30%` of the 10 ms DSP block per active room, (b) delay-compensated QMF round-trip RMS error `< -60 dB`, (c) exact `QMF_GROUP_DELAY_SAMPLES` and 256-sample AC-3 MDCT alignment offset, (d) `truehd::structs::oamd` vs `oamd` workspace crate entry point, and (e) clean-room vs vendored Apache-2.0 JOC parser selection.

16. `spatialfin-avr/crates/avr-protocol/src/lib.rs`, `spatialfin-avr/bins/spatialfin-avr/src/config.rs`, & `spatialfin-avr/bins/spatialfin-avr/src/main.rs` (**Modify**)
    *   **Type / Scope:** Rust codec advertisement, CLI/env config, and daemon bootstrap.
    *   **Proposed Changes:** Update `default_advertised_codecs()` to include `"eac3-joc"` and provide `advertised_codecs(eac3_joc_enabled: bool)`. Add `pub disable_eac3_joc: bool` (`SPATIALFIN_AVR_DISABLE_EAC3_JOC`, default `false`) to `AvrConfig` (`config.rs`) and `SharedServerState`, update `AvrConfig` literal in `tests/tls_and_controls.rs`, and wire `cfg.disable_eac3_joc` from `main.rs` into `MultiRoomAvrBackend` via a backward-compatible constructor/setter (preserving existing test constructors).
    *   **Rationale:** Exposes `"eac3-joc"` per Spec 0 §4 and threads the runtime environment disable flag end-to-end without breaking test constructors.

17. `spatialfin-avr/bins/spatialfin-avr/src/ingest.rs`, `spatialfin-avr/bins/spatialfin-avr/src/spatial.rs`, & `spatialfin-avr/bins/spatialfin-avr/src/truehd_vbap.rs` (**Modify**)
    *   **Type / Scope:** FFmpeg ingest packet pairing, `SpatialRenderer` bed fallback, and shared OAMD bed label helper.
    *   **Proposed Changes:**
        *   In `ingest.rs`, add `pub raw_eac3_packets: Vec<Vec<u8>>` to `DecodedAudioChunk` (`WavStreamDecoder` sets `Vec::new()`) and add `IngestPacket::Eac3JocFrame { pts_us: i64, raw_syncframes: Vec<Vec<u8>>, core_pcm: Vec<f32>, channels: u16, sample_rate_hz: u32, trim_leading_samples: usize }`. Store `is_eac3: bool` (`AV_CODEC_ID_EAC3`) on `FfmpegAudioDecoder`, gate capture on pre-resample `sr == BUS_SAMPLE_RATE_HZ`, drain `pending_raw_eac3` on full pre-roll drops, and pass untrimmed 1,536-sample `core_pcm` + `trim_leading_samples` on partial seek trims (falling back to `DecodedPcm` for non-48 kHz streams).
        *   In `spatial.rs`, add an `IngestPacket::Eac3JocFrame` arm to `IdentityBedRenderer::render` that renders `core_pcm` (applying `trim_leading_samples`) for bed fallback and `disable_eac3_joc`.
        *   In `truehd_vbap.rs`, add an `IngestPacket::Eac3JocFrame` arm to `TrueHdAtmosRenderer::render` and widen `oamd_speaker_label_to_logical` to `pub(crate) fn`.
    *   **Rationale:** Keeps raw E-AC-3 syncframes aligned 1:1 with untrimmed 1,536-sample core PCM across seeks while keeping all `SpatialRenderer` implementations exhaustive.

18. `spatialfin-avr/bins/spatialfin-avr/src/eac3_joc.rs` (**Create**) & `spatialfin-avr/bins/spatialfin-avr/src/lib.rs` (**Modify**)
    *   **Type / Scope:** Clean-room Rust (or Phase 0-selected Apache-2.0) ETSI TS 102 366 / 103 420 E-AC-3 JOC spatial renderer.
    *   **Proposed Changes:** Export `pub mod eac3_joc;` in `lib.rs`. Implement `Eac3JocAtmosRenderer` implementing `SpatialRenderer`:
        *   Bit-level E-AC-3 syncframe extraction with `crc2` validation, reverse-bit-parsed `auxdata` (`0x5838` EMDF only), and concatenated `strmtyp 0/1` substream support.
        *   EMDF Payload 11 (`OAMD`: direct bed routing via `oamd_speaker_label_to_logical` and up to 6 sub-blocks per 32 ms frame) and Payload 14 (`JOC`: `joc_dmx_config_idx` 0/1, VLC/quantization tables, ETSI TS 103 420 Table 7.10 parameter bands, sparse timeslot interpolation, JOC-index-to-OAMD mapping excluding `LFE`, failover on unsupported extensions).
        *   Pre-allocated 64-band Complex QMF analysis, JOC reconstruction + ETSI TS 103 420 §7.4 all-pass decorrelator, Subband-Domain VBAP Matrix Fusion (inverse QMF only per active non-LFE logical bus channel), upstream `QMF_GROUP_DELAY_SAMPLES` priming trim + zero-padded EOF flush across JOC, `ROLE_LFE`, and the FFmpeg bed shadow buffer (`0 µs` net delay), post-render `trim_leading_samples` seek slicing, 32 ms-to-10 ms output buffering, and `snapshot_objects(...)` export.
        *   QMF bypass for non-Atmos E-AC-3 frames and latched 10 ms cross-fade failover (`fallback_active = true`, `fallback_reason = "joc_parse_error"`) to the delay-matched FFmpeg bed shadow buffer within `200 ms` on parse errors.
    *   **Rationale:** Delivers in-process streaming DD+ Atmos object decoding under `ISC OR Apache-2.0` with `0 µs` net algorithmic delay, phase-aligned LFE, and deterministic bed failover.

19. `spatialfin-avr/bins/spatialfin-avr/src/runtime.rs`, `spatialfin-avr/bins/spatialfin-avr/src/multi_room.rs`, `spatialfin-avr/crates/avr-protocol/src/web_ui.html`, `spatialfin-avr/docker/Dockerfile`, & `spatialfin-avr/docker-compose.yaml` (**Modify**)
    *   **Type / Scope:** RT audio runtime, multi-room orchestrator, Web UI Atmos badge, and container manifests.
    *   **Proposed Changes:** Add `LiveRendererModeCode::Eac3Joc = 3` (`"eac3_joc"`) and `LiveFallbackReasonCode::JocParseError = 4` (`"joc_parse_error"`). Add `pub disable_eac3_joc: bool` to `PipelineLaunchParams`, construct `IngestPacket::Eac3JocFrame` from `DecodedAudioChunk` in `run_pipeline_loop`, and instantiate `Eac3JocAtmosRenderer` when codec is `"eac3"` / `"eac3-joc"` and `!disable_eac3_joc`. In `multi_room.rs`: insert `"eac3_joc": !disable_eac3_joc` and `advertised_codecs(!disable_eac3_joc)` in `RoomBackend::info()`; extend `"truehd_vbap"` branches in `run_watchdog_tick()`, `status()`, and `playback_ready()` to recognize `"eac3_joc"` (`active_decode_chain` `"eac3_joc+vbap"`); track `ActiveCinemaSession.fallback_broadcast_sent: bool` (reset on `playback_load`/`playback_ready`) in `run_watchdog_tick()` to emit Spec 0 `"decoder.fallback"` (`DecoderFallbackPayload { from_chain, to_chain, codec_active, renderer_mode: "bed", reason }`) once per failover. Update `web_ui.html` `renderRoomTelemetryAndControls()` to render `"eac3_joc"` Atmos badges. Add default `ENV SPATIALFIN_AVR_DISABLE_EAC3_JOC=false` to Docker manifests.
    *   **Rationale:** Wires E-AC-3 JOC decoding, failover event broadcasts, and Web UI badge display end-to-end without altering `playback_ready()`'s causal lip-sync delay math.

20. `SpatialFin/fcast/src/main/java/dev/jdtech/jellyfin/cast/adapter/sendspinavr/SendspinAvrProtocolModels.kt`, `SpatialFin/player/core/src/main/java/dev/jdtech/jellyfin/player/core/splitav/SplitAvTheaterBridge.kt`, & `SpatialFin/spatialfin-webxr/src/theater/TheaterAvrUi.ts` (**Modify**)
    *   **Type / Scope:** Android capability DTO, Android Theater HUD badge helper, and WebXR Theater UI badge.
    *   **Proposed Changes:** Add `@SerialName("eac3_joc") val eac3Joc: Boolean = false` to `AvrCapabilities`. Update `TheaterHudHelpers.formatAtmosBadge(...)` (`SplitAvTheaterBridge.kt`) and `TheaterAvrUi.ts` (`state.rendererMode === 'eac3_joc'`) to format `"eac3_joc"` as `"Atmos JOC · N obj"` (when `activeObjects > 0`) or `"Atmos JOC"` (when `0` / null).
    *   **Rationale:** Displays live E-AC-3 JOC Atmos badges consistently across Galaxy XR, Beam, Android TV (including Stats for Nerds), and WebXR.

21. **Phase 5 Fixtures, Tests & Docs (`spatialfin-avr` & SpatialFin):**
    *   **Type / Scope:** Mirrored E-AC-3 JOC fixture, Rust/Android/WebXR tests, and E-AC-3 JOC documentation updates.
    *   **Proposed Changes:**
        *   Add `valid/telemetry_session_eac3_joc.json` (`transport: "ws"`, `message_type: "telemetry.session"`, `schema_kind: "telemetry_session"`, `direction: "server_to_client"`, `enforced_by: "both"`) to both `schemas/theater-audio/v1/` repos (`59` total, `48` valid), regenerate `LC_ALL=C` `SHA256SUMS`, and update `protocol_contract.rs` and `TheaterAudioSchemaContractTest.kt`.
        *   Create `spatialfin-avr/bins/spatialfin-avr/tests/eac3_joc.rs` testing syncframe + reverse-`auxdata` `0x5838` EMDF Payload 11/14 parsing, delay-compensated QMF RMS reconstruction error `< -60 dB`, Subband-Domain VBAP panning, LFE & bed delay-line phase alignment (`0 µs` net delay + EOF flush), post-render seek trimming, non-Atmos E-AC-3 QMF bypass, `SPATIALFIN_AVR_DISABLE_EAC3_JOC=true` omitting `"eac3-joc"` from `/api/v1/info`, and corrupt-payload `< 200 ms` bed failover emitting `"decoder.fallback"` (`"joc_parse_error"`).
        *   Update `SpatialFin/player/core/src/test/java/dev/jdtech/jellyfin/player/core/splitav/SplitAvBridgeIpcTest.kt` for `"eac3_joc"` (`"Atmos JOC · N obj"` and zero-object `"Atmos JOC"`).
        *   Update `spatialfin-avr/README.md`, `SpatialFin/GEMINI.md`, `SpatialFin/README.md`, and `SpatialFin/site/pages/guides/theater-audio.html` to document E-AC-3 JOC decoding and `SPATIALFIN_AVR_DISABLE_EAC3_JOC`.
    *   **Rationale:** Verifies and documents E-AC-3 JOC decoding across all three stacks only once Phase 5 lands.

*   **Phase 5 Checkpoint:** `cargo build --workspace && cargo build -p spatialfin-avr --features alsa-native && cargo clippy --workspace --all-targets -- -D warnings && cargo test --workspace` + `./gradlew :fcast:testDebugUnitTest :player:core:testDebugUnitTest :app:unified:assembleLibreDebug :app:unified:assembleTvDebug` + `(cd spatialfin-webxr && npm test && npm run build)` + `node site/build.mjs && node site/verify.mjs`.

### Verification Plan

*   **Compilation & Build:**
    *   `spatialfin-avr`: `cargo build --workspace`, `cargo build -p spatialfin-avr --features alsa-native`, `docker compose config -q`, and `docker build -f docker/Dockerfile -t spatialfin-avr:verify .`.
    *   `SpatialFin`: `./gradlew :fcast:assembleDebug :fcast:session-ui:assembleDebug :player:core:assembleDebug :player:session:assembleDebug :player:xr:assembleDebug :app:unified:assembleLibreDebug :app:unified:assembleTvDebug`.
    *   `spatialfin-webxr` (Phase 5): `npm test && npm run build`.
    *   Website: `node site/build.mjs && node site/verify.mjs && node --test site/test/site-scripts.test.mjs`.
*   **Unit & Contract Tests:**
    *   Rust: `cargo test --workspace` and `cargo test -p spatialfin-avr --features alsa-native --test multi_room`.
    *   Android JVM: `./gradlew :fcast:testDebugUnitTest :fcast:session-ui:testDebugUnitTest :player:core:testDebugUnitTest :player:xr:testDebugUnitTest`.
*   **Static Analysis & Linting:**
    *   Schema parity: `(cd spatialfin-avr/schemas/theater-audio/v1 && sha256sum -c SHA256SUMS)` and `diff -ru SpatialFin/schemas/theater-audio/v1 spatialfin-avr/schemas/theater-audio/v1`.
    *   Rust lints: `cargo clippy --workspace --all-targets -- -D warnings` and `cargo clippy -p spatialfin-avr --features alsa-native --all-targets -- -D warnings`.
    *   Embedded Web UI JS syntax check:
        ```bash
        node -e 'const fs=require("fs"),vm=require("vm");const html=fs.readFileSync("spatialfin-avr/crates/avr-protocol/src/web_ui.html","utf8");for(const m of html.matchAll(/<script[^>]*>([\s\S]*?)<\/script>/gi)){new vm.Script(m[1]);}console.log("web_ui.html scripts OK");'
        ```
*   **Integration & Live Device Verification:**
    *   **Phase 1 (Web UI Theme & Visualizer):** Toggle `System / Light / Dark` across reload (confirming no theme flash and verifying `>= 4.5:1` text and `>= 3:1` informational/interactive graphic contrast via browser DevTools contrast checker); play a TrueHD Atmos title into `spatialfin-avr`, verify live moving Atmos dots + VU bars + drift sparkline in `web_ui.html` (including Safari/WebKit), and confirm zero WS connections while idle, paused, or hidden.
    *   **Phase 2 (Auto Speaker Level-Matching):** Run **Auto Level-Match** on an Android phone (Beam) or Galaxy XR in an idle multi-speaker room, verify `LFE*` is skipped explicitly, apply proposed cut-only `trim_db` (confirming playback trims reflect the new values even with an active Room EQ profile), and verify **Revert** restores previous trims.
    *   **Phase 3 (XR Voice):** During active Split A/V on Galaxy XR, speak *"Switch audio to <paired room>"*, *"Turn volume down 10 percent"*, *"Toggle EQ bypass"*, *"Set upmix to neural height"*, and *"Switch back to headset audio"*, verifying each produces the observable effect (room switch, AVR volume drop, EQ bypass toggle, upmix change, headset audio return) with visual HUD confirmation and without modifying Android `STREAM_MUSIC` or pausing Split A/V video.
    *   **Phase 5 (E-AC-3 JOC):** Play an E-AC-3 JOC (DD+ Atmos) Jellyfin title into `spatialfin-avr` and verify `renderer_mode = "eac3_joc"`, `Atmos JOC · N obj` HUD badge on Galaxy XR/Beam/TV/WebXR, live Atmos object dots in `web_ui.html`, and `< 200 ms` bed failover + `"decoder.fallback"` on injected corruption.

--------------------------------------------------------------------------------

*Drafted with EGM*
