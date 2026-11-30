# SpatialFin Theater Audio — Automatic HDMI Output Mode Selection (IEC 61937 Bitstream + LPCM DSP)

*   **Author:** ignacio
*   **Status:** Ready for Implementation (Post-Round-2 Review)
*   **Date:** 2026-11-30

--------------------------------------------------------------------------------

## Overview

`spatialfin-avr` (the Linux host audio receiver service in the Theater Audio architecture) currently outputs audio to host PC HDMI soundbars and AV receivers exclusively as uncompressed 24-bit/48 kHz LPCM over ALSA (`local_alsa.rs`). Because standard consumer HDMI soundbars and Linux ALSA 8-channel HDMI LPCM carry at most 8 discrete channels (`7.1`), connecting an object-based Atmos or DTS:X soundbar (such as a Nakamichi Shockwafe Pro 7.1.4) drops discrete height channels and folds object audio down to a `7.1` bed. Conversely, forcing raw compressed HDMI bitstream passthrough for all content disables `spatialfin-avr`'s Room EQ, Auto Speaker Level-Matching, upmix modes, software volume control, multi-speaker synchronization, and continuous `±100 ppm` lip-sync resampling—even on stereo, `5.1`, or channel-based `7.1` tracks that carry no additional channels or object metadata beyond lossless 24-bit/48 kHz LPCM.

This design adds **Automatic HDMI Output Mode Selection** across `spatialfin-avr`, [Spec 0](./theater-audio-protocol-v1.md) (`schemas/theater-audio/v1/`), and `SpatialFin` (Galaxy XR, Beam, Android TV, and WebXR). `spatialfin-avr` probes the connected HDMI sink's live Linux ALSA EDID-Like Data (ELD) capabilities and inspects each stream's codec and object-audio metadata. For single-HDMI rooms with flat or bypassed Room EQ and bitstream-aware clients, the `auto` policy selects **IEC 61937 HDMI Bitstream Passthrough** on 48 kHz-family (`48 / 96 / 192 kHz`) object-based tracks (`TrueHD Atmos`, `E-AC-3 JOC Atmos`, or `DTS:X`). It keeps lossless **24-bit/48 kHz LPCM DSP** for non-object tracks, hybrid multi-speaker rooms, unsupported sinks, muted rooms without CEC, legacy clients, and rooms with active non-flat Room EQ under `auto`. A persisted per-room `hdmi_output_mode` setting (`auto`, `pcm_only`, `prefer_bitstream`) lets users override automatic selection.

## The Problem

A user with a multi-channel Atmos/DTS:X HDMI soundbar connected to a Linux host running `spatialfin-avr` faces a trade-off:

1. **Standard 8-channel HDMI LPCM cannot carry discrete height channels over a single cable:** Standard ALSA HDMI LPCM output for consumer soundbars is limited to 8 discrete channels (`7.1`: `FL, FR, FC, LFE1, BL, BR, SL, SR`). Even though `spatialfin-avr` decodes TrueHD Atmos and E-AC-3 JOC objects in-process, it has no discrete height channels on a single HDMI link to route `TFL/TFR/TBL/TBR` to a soundbar without adding networked external height speakers.
2. **Unconditional bitstream passthrough degrades channel-based playback:** Bitstreaming plain `AC-3`, channel-based `E-AC-3`, non-Atmos `TrueHD`, or channel-based (non-DTS:X) `DTS-HD MA` delivers the same `5.1`/`7.1` channel beds as lossless 24-bit/48 kHz LPCM while disabling Room EQ, Auto Speaker Level-Matching, software volume control, upmix modes, and continuous `±100 ppm` lip-sync resampling.
3. **Manual switching per movie is error-prone:** Requiring users to inspect each file's audio stream metadata and soundbar EDID/ELD capabilities forces manual reconfiguration between movies or between audio tracks in the same file.
4. **Hardware and protocol mismatches cause silent failures or abrupt volume changes:** Soundbars connected through standard TV HDMI ARC (non-eARC) instead of HDMI IN typically advertise at most 2-channel LPCM plus lossy codecs (such as `ac3`) and lack TrueHD/DTS-HD support; bitstreaming an unsupported format produces silence or static without capability probing and fast LPCM fallback. Switching between software-attenuated (or muted) LPCM output and full-scale `0 dBFS` bitstream output can also produce abrupt volume jumps unless mute gating, client capability gating, HUD cues, and optional HDMI-CEC volume control are coordinated.

## Goals

*   **Automatic Per-Track Mode Selection (`auto` policy):** For single-HDMI rooms with flat or bypassed Room EQ, unmuted playback (or active CEC), and a bitstream-aware client, automatically select IEC 61937 bitstream passthrough for 48 kHz-family streams carrying verified object-audio metadata (`TrueHD Atmos`, `E-AC-3 JOC Atmos`, or `DTS:X`) when the sink's live ELD advertises the base compressed codec. Automatically select lossless 24-bit/48 kHz LPCM DSP for non-object tracks (stereo, plain `5.1`/`7.1`), rooms with active non-flat Room EQ, muted rooms without CEC, unsupported sinks, and hybrid rooms mixing HDMI with networked speakers (Sendspin WebSocket or Noise `:8937` ESP32/PoE endpoints).
*   **Live Hardware Capability Detection:** Read Linux ALSA HDMI binary ELD controls directly via `/dev/snd` to detect the connected sink's monitor name, maximum LPCM channel count, and supported compressed bitstream formats (`ac3`, `eac3`, `truehd`, `dts`, `dts-hd`), surfacing those capabilities in the `spatialfin-avr` Web UI, SpatialFin Room Settings, and `GET /api/v1/outputs/local`.
*   **Pre-Launch ELD Gating and `< 200 ms` Runtime LPCM Fallback:** Reject ELD-unsupported codecs before launch with zero bitstream open attempt (`hdmi_route_reason: "sink_eld_unsupported"`). Validate ALSA non-audio bitstream opening synchronously inside `playback.ready` (falling back with zero audible glitch on open/config failure), and recover from mid-stream ALSA write or packetization failures by falling back to lossless 24-bit/48 kHz LPCM DSP within `< 200 ms` (AVR-side switch and ALSA reopen) and emitting a [Spec 0](./theater-audio-protocol-v1.md) `decoder.fallback` event.
*   **Per-Room Policy Override:** Persist a per-room `hdmi_output_mode` setting (`auto` default, `pcm_only`, `prefer_bitstream`) in `avr_state.json`, configurable via `POST /api/v1/room/controls` from the `spatialfin-avr` Web UI, SpatialFin Room Settings, and WebXR settings.
*   **Bounded Lip-Sync Drift in Bitstream Mode:** Align bitstream acoustic arrival (`T_play`, computed by `compute_causal_launch()`) using per-output hardware delay calibration and burst-quantized codec-lock pre-roll, and bound steady-state A/V drift within an asymmetric `-30 ms` audio-leading to `+45 ms` audio-lagging hold band (inside ITU-R BT.1359 detectability limits, with `±80 ms` hard resync ceiling) across a 3-hour movie while keeping client video locked at `1.0000×`.
*   **Volume Control & Telemetry Across Clients:** Amend [Spec 0](./theater-audio-protocol-v1.md) §6–§7 (`renderer_mode: "hdmi_bitstream"`), add `hdmi_bitstream_aware` to `hello`, add room-control fields (`hdmi_output_mode`, optional `cec_step`) to `POST /api/v1/room/controls`, `room.set_volume`, and `room.state_changed`, and add telemetry fields (`bitstream_codec`, `volume_control`, `hdmi_output_mode`, `hdmi_route_reason`) to `telemetry.session` and `GET /api/v1/status`, alongside optional fire-and-forget Linux HDMI-CEC (`/dev/cec*`) relative volume/mute forwarding.

## Non-Goals

*   **Dolby MAT 2.0 Software Encoding:** Encoding decoded PCM + Atmos objects into Dolby MAT 2.0 packets in software requires commercial licensing and is out of scope.
*   **Multi-Speaker Mixing During Bitstream:** Synchronizing an IEC 61937 HDMI bitstream output simultaneously with networked Sendspin WebSocket or Noise `:8937` speakers in the same room is out of scope; hybrid rooms always use LPCM DSP.
*   **DSP / Room EQ on Compressed Bitstreams:** Applying CamillaDSP/UMIK-1 Room EQ, LR4 crossovers, or per-channel `trim_db` requires decoded PCM and cannot run on compressed bitstreams.
*   **Non-48 kHz Compressed Bitstream Passthrough (v1):** Compressed 44.1 kHz streams (e.g., DTS-CD) route to LPCM DSP in v1 rather than switching HDMI clock families.
*   **Bidirectional HDMI-CEC Volume/Mute Readback (v1):** Polling `<Give Audio Status>` (`0x71`) / `<Report Audio Status>` (`0x7A`) is frequently ignored by HDMI IN soundbars outside ARC/eARC System Audio Mode and is out of scope in v1; CEC uses fire-and-forget relative steps.
*   **Android TV App Local Passthrough Changes:** Changing how SpatialFin's native Android TV ExoPlayer passes audio directly over local TV HDMI when *not* connected to `spatialfin-avr` is out of scope.

## Open Questions

No protocol or policy design questions remain open. Empirical Nakamichi soundbar lock-retention behavior on IEC 61937 Type 3 PAUSE bursts and E-AC-3/TrueHD sync-boundary drops is verified in **Phase 0 (Pre-Flight Hardware Gate)** ahead of Phase 3 discrete drift edits (see §5 and Risks).

## Critical User Journeys (CUJs)

### CUJ 1: Automatic Native 7.1.4 Atmos Playback from Galaxy XR to an HDMI Soundbar

*   **Given:** A Nakamichi Shockwafe Pro 7.1.4's HDMI IN port is connected to a Linux host PC's HDMI output, paired as the sole configured output (`client_id`) of the `Living Room Theater` room in `spatialfin-avr` with `hdmi_output_mode = auto`, flat or bypassed Room EQ, unmuted playback, a bitstream-aware Galaxy XR client, and an ELD advertising `8-ch LPCM`, `eac3`, `truehd`, and `dts-hd`.
*   **When:** The user starts a `TrueHD Atmos` or `E-AC-3 JOC Atmos` movie on Galaxy XR routed to `Living Room Theater`.
*   **Then:** `spatialfin-avr` probes the stream, detects Atmos object metadata, opens the ALSA HDMI port synchronously in IEC 61937 non-audio mode during `playback.ready`, emits a burst-quantized codec-lock pre-roll, and streams IEC 61937 bursts aligned to `T_play` so the soundbar receives and decodes native `7.1.4` Dolby Atmos. The Galaxy XR HUD displays an `Atmos Bitstream` badge and shows either `HDMI-CEC Volume` (when `/dev/cec*` is mapped and active) or `Hardware Volume (Soundbar Remote)`.

### CUJ 2: Automatic Lossless LPCM DSP on Channel-Based Tracks in the Same Session

*   **Given:** The same `Living Room Theater` setup (`hdmi_output_mode = auto`) as CUJ 1.
*   **When:** The user switches the movie's audio track to a plain `5.1 AC-3` commentary track or a channel-based (non-DTS:X) `7.1 DTS-HD MA` track, or starts a `2.0` stereo episode.
*   **Then:** `spatialfin-avr` inspects the new stream during `playback.ready`, determines it carries no object-audio metadata, switches the ALSA HDMI handle back to lossless 24-bit/48 kHz LPCM DSP (re-enabling Room EQ if configured, upmix mode, software volume control, and `±100 ppm` micro-resampling), reports the active LPCM `renderer_mode` (`"bed"` or `"dts_height_upmix"`), and updates the HUD badge to the LPCM output mode without user intervention.

### CUJ 3: Pre-Launch ELD Gating and `< 200 ms` Runtime LPCM Fallback

*   **Given:** Either (a) the PC HDMI cable runs through a non-eARC TV ARC path whose ELD advertises only `2-ch LPCM` and `ac3` (no `truehd` or `eac3`), or (b) the HDMI port fails to open or write IEC 61937 frames at runtime.
*   **When:** The user starts a `TrueHD Atmos` movie from Galaxy XR, Beam, or Android TV with `hdmi_output_mode = auto`.
*   **Then:** Under (a), `spatialfin-avr` routes upfront to LPCM DSP (`hdmi_route_reason: "sink_eld_unsupported"`) with zero bitstream open attempt and displays a non-blocking Web UI hint noting the HDMI link does not advertise TrueHD bitstream support. Under (b), `spatialfin-avr` falls back to lossless 24-bit/48 kHz LPCM DSP (zero audible glitch on `PrepareMode` failure; `< 200 ms` AVR-side switch on mid-stream write failure), emits a Spec 0 `decoder.fallback` event, and resumes playback without persistent silence or static.

### CUJ 4: Hybrid Room Safety (HDMI Soundbar + Networked Speakers)

*   **Given:** A room contains both the PC HDMI soundbar and one or more configured LAN Sendspin WebSocket or Noise `:8937` ESP32/PoE speakers.
*   **When:** The user plays a `TrueHD Atmos` or `E-AC-3 JOC Atmos` movie even with `hdmi_output_mode = auto` or `prefer_bitstream`.
*   **Then:** `spatialfin-avr` enforces LPCM DSP across all outputs so every speaker remains sample-locked, runs in-process `TrueHdAtmosRenderer` / `Eac3JocAtmosRenderer` VBAP rendering, and displays a reason in the Web UI explaining that bitstream passthrough requires a single-HDMI room.

### CUJ 5: Explicit Policy Overrides (`pcm_only`, `prefer_bitstream`, and Optional HDMI-CEC)

*   **Given:** A single-HDMI soundbar room.
*   **When:** (a) On a flat-EQ room, the user selects `hdmi_output_mode = pcm_only` in the AVR Web UI or SpatialFin Room Settings to keep software volume, Auto Speaker Level-Matching trims, and `±100 ppm` resampling on every movie; or (b) on a room with calibrated Room EQ or channel-based tracks, the user selects `prefer_bitstream` to pass through compressed codecs or override active Room EQ; or (c) a host `/dev/cec*` adapter is bound to the room during bitstream playback and the user presses volume up, volume down, or mute.
*   **Then:** `spatialfin-avr` persists the room's `hdmi_output_mode` across restarts, applies `pcm_only` or `prefer_bitstream` on the next `playback.load` / `playback.ready`, and in CEC mode dispatches fire-and-forget relative HDMI-CEC volume/mute steps to the soundbar without altering persisted LPCM `master_volume`.

## Technical Plan (Architecture)

Automatic HDMI Output Mode Selection extends `spatialfin-avr` with an ALSA binary ELD capability reader, a pure per-track routing policy, and a demux-only IEC 61937 packetizer with hardware-clock-anchored drift control. It pairs these with synchronous `playback.ready` ALSA mode validation on the single-owner ALSA thread, an optional per-room Linux HDMI-CEC volume bridge, and additive [Spec 0](./theater-audio-protocol-v1.md) telemetry and client UX updates.

### 1. End-to-End Data Flow

```mermaid
flowchart TD
    JF["Jellyfin Stream (SSRF-pinned HTTP Range)"] --> DEMUX["AudioSourceStream Demuxer (cached track probe + replay queue)"]
    DEMUX --> PROBE["Object-Metadata Probe (TrueHD OAMD / E-AC-3 JOC / DTS:X)"]
    ELD["ALSA Ctl PCM/ELD Reader (/dev/snd/controlC*)"] --> POLICY{"HdmiOutputRoutingPolicy (pure decision function)"}
    ROOM["Room State (hdmi_output_mode, outputs, eq, muted, cec_available, client_aware, latch)"] --> POLICY
    PROBE --> POLICY

    POLICY -- "LPCM DSP (default / non-object / EQ active / muted no CEC / legacy client / hybrid)" --> RENDER["SpatialRenderer (Bed / TrueHD VBAP / E-AC-3 JOC)"]
    RENDER --> RESAMP["DriftMicroResampler (±100 ppm)"]
    RESAMP --> DSP["TheaterDspEngine (EQ, LR4, trims, volume)"]
    DSP --> HUB["SendspinLiveHub (24-bit/48 kHz PCM)"]
    HUB --> NET["Sendspin WS / Noise :8937 Speakers"]
    HUB --> ALSA["Single-Owner ALSA Thread (alsa-{client_id}: SendspinWireFrame + LocalAlsaCommand)"]

    POLICY -- "HDMI Bitstream (auto object / prefer_bitstream)" --> PREP["Sync PrepareMode in playback.ready (<= 100 ms)"]
    PREP -- "Open Failed (zero glitch + emit decoder.fallback)" --> RENDER
    PREP -- "Opened (quantized pre-roll + T_play)" --> SPDIF["IEC 61937 Packetizer (libavformat spdif + PAUSE bursts)"]
    TIMING["2 Hz playback.video_timing + pre-write snd_pcm_delay"] --> DRIFT["BitstreamDriftController (-30/+45 ms band, 5 s cooldown)"]
    DRIFT -- "Discrete Edit (Phase-0 gated)" --> SPDIF
    DRIFT -- "|drift| > 80 ms or edits disabled" --> RESYNC["Emit playback.resync_required"]
    SPDIF -- "Packetize Error" --> FALLBACK["Latch bitstream_failed -> LPCM DSP + emit decoder.fallback"]
    SPDIF --> ALSA

    ALSA -- "Unrecoverable Write Error (< 200 ms)" --> FALLBACK
    FALLBACK --> RENDER
    ALSA --> HDMI["HDMI Soundbar / AVR (LPCM 7.1 or IEC 61937 Bitstream)"]

    VOL["POST /api/v1/room/controls or room.set_volume"] --> CEC{"Active Mode & Room /dev/cec*"}
    CEC -- "LPCM (software)" --> DSP
    CEC -- "Bitstream + CEC ready (cec_step)" --> CECDEV["HdmiCecVolumeBridge (Playback addr -> Audio System 0x5, relative steps)"]
    CECDEV --> HDMI
    CEC -- "Bitstream + no CEC (muted: true -> LPCM fallback)" --> FIXED["Preserve LPCM vol (no bitstream gain change); volume_control = hardware_fixed"]
```

### 2. Live HDMI Sink Capability Discovery (ALSA Binary ELD)

Linux HDA cards map HDMI ports to non-sequential ALSA PCM device indices (for example, `HDMI 0..3` on `card 0` map to `device 3, 7, 8, 9`), making `/proc/asound` pin ordinals fragile inside hardened Docker containers. `spatialfin-avr` instead reads the binary CTA-861 / HDA ELD byte array directly from the existing ALSA control handle (`iface = PCM, name = "ELD", device = dev_idx`) exposed via `/dev/snd:/dev/snd`.

*   **Binary ELD Parsing:** Validates the HDA ELD header version (`eld_ver == 2`), bounds-checks the monitor name and 3-byte CTA-861 Short Audio Descriptors (SADs) against the baseline ELD length, aggregates maximum LPCM channel count across all LPCM SADs, and extracts supported base compressed codecs using canonical Spec 0 codec tokens (`ac3`, `eac3`, `truehd`, `dts`, `dts-hd`).
*   **Live Cache Refresh:** `discover_local_alsa_outputs_blocking()` populates `eld_monitor_name`, `eld_max_lpcm_channels`, and `supported_bitstream_codecs` on `LocalAudioOutputDevice` and stores them in `alsa_capabilities_cache()`. Because `Ctl` ELD reads do not open the PCM stream, capabilities remain readable while playback is active (`in_use = true`) and are refreshed on `GET /api/v1/outputs/local` and before each `playback.ready` routing evaluation.

### 3. Pure Per-Track Routing Decision Engine (`HdmiOutputRoutingPolicy`)

A pure function `decide_hdmi_output_route(input: &HdmiRouteInput) -> HdmiRouteDecision` selects `LpcmDsp` or `HdmiBitstream` with a machine-readable `hdmi_route_reason`. Inputs are: room `hdmi_output_mode` (`"auto"`, `"pcm_only"`, `"prefer_bitstream"`), single-HDMI topology (checking distinct **configured** `client_id`s—not merely currently online endpoints—so an offline networked speaker reconnecting mid-movie cannot break bitstream, with `kind` resolved via `alsa_capabilities_cache()`), room EQ state (`eq_bypass` and whether `RoomEqProfile` has non-identity filters), `muted`, `cec_available`, `client_hdmi_bitstream_aware`, `bitstream_failed_for_session`, sink ELD (`eld_valid` and `supported_bitstream_codecs`), and cached probed stream metadata (base codec, sample rate, and verified object-audio flag).

*   **Track-Level Object-Audio Probe (Cached Across Seeks):** Object-audio presence is an immutable track property. `spatialfin-avr` probes `StreamProbeResult` once per `(stream_url, media_source_id, audio_stream_index)` into a bounded replay queue (`>= 132` packets / `<= 512 KiB`, sufficient to span Blu-ray TrueHD's 128-AU major-sync stride) and caches it on `ActiveCinemaSession` across pauses and seeks, invalidating only on `session.start` or `playback.load`:
    *   **TrueHD Atmos (`truehd`):** Uses the existing TrueHD parser to detect a 4th substream (16-channel presentation / Object Audio Metadata, `OAMD`).
    *   **E-AC-3 JOC Atmos (`eac3`):** Uses the existing `eac3_joc` parser to detect Extensible Metadata Delivery Format (`EMDF`) containers carrying Joint Object Coding (`JOC`) or `OAMD` payloads.
    *   **DTS:X (`dts-hd`):** Checks the FFmpeg decoder profile for DTS:X (`61` = `AV_PROFILE_DTS_HD_MA_X`, `62` = `AV_PROFILE_DTS_HD_MA_X_IMAX`), falling back to a single-packet `dca` / Extension Substream lossless (`ExSS XLL`) metadata scan when container headers omit profile metadata.

#### Decision Matrix (Evaluated Top-to-Bottom, First Match Wins)

| Priority | Condition | Result | `hdmi_route_reason` |
| :--- | :--- | :--- | :--- |
| 1 | `hdmi_output_mode == "pcm_only"` | **LPCM DSP** | `policy_pcm_only` |
| 2 | `bitstream_failed_for_session == true` | **LPCM DSP** | `session_bitstream_fallback_latched` |
| 3 | Room is hybrid (more than 1 distinct configured `client_id` or non-HDMI output) | **LPCM DSP** | `hybrid_room_requires_lpcm` |
| 4 | Stream sample rate is not 48 kHz-family (e.g., 44.1 kHz) | **LPCM DSP** | `sample_rate_requires_lpcm` |
| 5 | Stream codec is not bitstreamable (e.g., PCM, FLAC, ALAC, AAC, MP3, Opus, Vorbis) | **LPCM DSP** | `codec_not_bitstreamable` |
| 6 | `muted == true` AND `!cec_available` | **LPCM DSP** | `room_muted_requires_lpcm` |
| 7 | `hdmi_output_mode == "auto"` AND `!client_hdmi_bitstream_aware` | **LPCM DSP** | `client_not_bitstream_aware` |
| 8 | `hdmi_output_mode == "auto"` AND `has_active_non_flat_eq && !eq_bypass` | **LPCM DSP** | `active_room_eq_priority` |
| 9 | `hdmi_output_mode == "auto"` AND `!has_object_audio` | **LPCM DSP** | `no_object_audio_metadata` |
| 10 | `hdmi_output_mode == "auto"` AND `!eld_valid` | **LPCM DSP** | `sink_eld_unavailable` |
| 11 | `eld_valid` AND sink ELD does not advertise the required base codec (`truehd`, `eac3`, `dts-hd`, `ac3`, `dts`) | **LPCM DSP** | `sink_eld_unsupported` |
| 12 | `hdmi_output_mode == "auto"` AND single-HDMI AND EQ flat/bypassed AND `has_object_audio` AND ELD matches base codec | **HDMI Bitstream** | `auto_object_audio_bitstream` |
| 13 | `hdmi_output_mode == "prefer_bitstream"` AND single-HDMI AND (`!eld_valid` OR ELD matches base codec) | **HDMI Bitstream** | `prefer_bitstream_policy` |

To handle Linux HDA drivers that omit HDMI 2.1 extended SAD object flags, `auto` matches base ELD codec entries (`eac3` for E-AC-3 JOC, `dts-hd` for DTS:X, `truehd` for TrueHD Atmos) combined with verified stream object metadata. Non-object sinks advertising `eac3`, `truehd`, or `dts-hd` decode the backward-compatible `5.1`/`7.1` bed, while `prefer_bitstream` allows attempting bitstream even when a sleeping soundbar or splitter reports `!eld_valid` (guarded by synchronous `PrepareMode` in `playback.ready`).

### 4. IEC 61937 Bitstream Framing, Synchronous `playback.ready` Handshake & Single-Owner ALSA Switching

#### Single-Owner ALSA Thread (`SendspinWireFrame` + `LocalAlsaCommand`)

`run_local_alsa_thread` (`alsa-{client_id}`) remains the sole owner of the ALSA PCM handle for its device, preventing concurrent `EBUSY` races across track switches or fallbacks. It retains its existing `frame_rx: Receiver<SendspinWireFrame>` registered directly on `SendspinLiveHub` (requiring zero changes to `sendspin.rs` or `calibration_audio.rs`) and adds a narrow 2-variant `LocalAlsaCommand` channel (`PrepareMode`, `BitstreamBurst`) polled ahead of data frames and fenced against `hub.current_clear_seq()`. Stale `clear_seq` frames and LPCM `AudioChunk` frames arriving while in `Bitstream` mode are discarded, preventing cues from Music Assistant (an optional home-audio handoff server integrated into `spatialfin-avr`) or trailing previous-track LPCM chunks from thrashing HDMI mode. Calibration chimes/sweeps (`calibration.*`) return `session_busy` while a bitstream cinema session is active. To avoid blocking `< 15 ms` `StreamClear` or `<= 100 ms` `PrepareMode` behind a full ALSA ring buffer, writes are gated on `pcm.avail_update() >= burst_frames` (or `SND_PCM_NONBLOCK`) with priority draining of control commands.

#### ALSA Non-Audio Device Open & Hardware Parameters

Bitstream playback bypasses `plughw:` (which can resample or reformat samples and corrupt IEC 61937 syncwords) and opens `hw:{card_idx},{dev_idx}` directly with non-audio IEC958 status bits (`AES0 = 0x06`, consumer non-audio + non-copyright). Because `IEC958 Playback PCM Stream` is inactive until the PCM stream is opened, the open sequence is strictly: `PCM::new(hw:card,dev)` → configure `IEC958 Playback PCM Stream` (`iface = PCM, device = dev_idx`, which the kernel auto-resets on close) → apply `hw_params` / `prepare`. On drivers lacking the stream-scoped control, `run_local_alsa_thread` falls back to `IEC958 Playback Default` (`iface = MIXER, index = hdmi_ordinal`), resetting `AES0` bit 1 to `0` on **every** runtime `Bitstream -> LPCM / Closed` teardown as well as on daemon startup and `SIGTERM` (so a prior crash is cleared on restart). Same-format `PrepareMode` requests (e.g., pause/resume or seek on the same codec) execute a fast `pcm.drop() + pcm.prepare()` no-op without closing the handle, avoiding unnecessary HDMI re-blanking; cross-format switches apply a bounded `2 × 15 ms` `EBUSY` retry against PipeWire/WirePlumber probes.

| Bitstream Codec (`bitstream_codec`) | ALSA Format | Channels | ALSA Sample Rate | Canonical PAUSE Burst Size & Duration | `AES3` Byte |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **TrueHD Atmos (`truehd-atmos`) / TrueHD (`truehd`)** | `S16_LE` | 8 (High Bit Rate, HBR) | `192,000 Hz` | `61,440` bytes (`20.0 ms`, 24 access units) | `0x09` (`768 kHz` HBR) |
| **E-AC-3 JOC (`eac3-joc`) / E-AC-3 (`eac3`)** | `S16_LE` | 2 | `192,000 Hz` | `24,576` bytes (`32.0 ms`, 6-block syncframe) | `0x0E` (`192 kHz`) |
| **DTS:X (`dts-x`) / DTS-HD (`dts-hd`)** | `S16_LE` | 8 (HBR) | `192,000 Hz` | `32,768` bytes (`10.67 ms`) | `0x09` (`768 kHz` HBR) |
| **AC-3 (`ac3`)** (`prefer_bitstream` only) | `S16_LE` | 2 | `48,000 Hz` | `6,144` bytes (`32.0 ms`) | `0x02` (`48 kHz`) |
| **DTS Core (`dts`)** (`prefer_bitstream` only) | `S16_LE` | 2 | `48,000 Hz` | `2,048` bytes (`10.67 ms`) | `0x02` (`48 kHz`) |

#### Demux-Only Packetization, Causal `T_play` Launch & `< 200 ms` Mid-Stream Fallback

*   **Zero PCM Decode Overhead in Bitstream Mode:** `FfmpegAudioDecoder::open()` keeps `AVCodecContext` eagerly initialized (`< 0.5 ms`, zero idle CPU), while the real-time pipeline thread (`spatialfin-dsp-rt` in `runtime.rs`) pulls compressed packets directly via `AudioSourceStream::next_raw_packet()` without invoking FFmpeg software PCM decoding or `rubato` resampling. FFmpeg's in-memory `spdif` muxer (configured with `dtshd_rate = "768000"` so DTS-HD MA / DTS:X extensions are preserved) frames compressed packets into IEC 61937 bursts.
*   **Synchronous `playback.ready` Handshake:** Inside `playback.ready`, `spatialfin-avr` snapshots inputs, drops the room mutex, opens/probes the stream (using the cached track probe when unchanged), runs `decide_hdmi_output_route()`, and—when `HdmiBitstream` is chosen—sends synchronous `LocalAlsaCommand::PrepareMode` (`<= 100 ms` timeout) to `alsa-{client_id}` before computing `t_play_avr_us`. If `PrepareMode` fails, `spatialfin-avr` falls back immediately to `LpcmDsp` with zero audible glitch, accurate `dsp_group_delay_us`, and a Spec 0 `decoder.fallback` event.
*   **Causal Launch & Burst-Quantized Pre-Roll:** When `PrepareMode` succeeds, `spatialfin-avr` computes total sink hardware latency as `effective_bitstream_hw_delay_us = (fixed_hw_delay_us + bitstream_hw_delay_offset_us).max(0)` and rounds `actual_preroll_us` up to an integer multiple of `pause_burst_duration_us` (keeping launch quantization `< 1 ms`). `compute_causal_launch()` runs with `dsp_group_delay_us = 0`, `max_uncompensated_hw_us = effective_bitstream_hw_delay_us`, `sendspin_buffer_us = DEFAULT_SENDSPIN_BUFFER_US.max(actual_preroll_us + 50_000)` (budgeting pre-roll into existing `lead_breakdown_us.sendspin_buffer_us`), and `max_air_flight_us` (acoustic travel time from the farthest configured speaker to the main listening position, per Spec 0 §5). Idle IEC 61937 pre-roll bursts start at `t_dac_bitstream_0_us - actual_preroll_us` so codec-typed frame 0 lands at `t_dac_bitstream_0_us = t_play_avr_us - max_air_flight_us - effective_bitstream_hw_delay_us`. On `playback.pause`, playback stops and flushes; resume re-runs `playback.ready` (using fast same-format `PrepareMode`).
*   **Mid-Stream Fallback (`< 200 ms` AVR Switch):** Transient ALSA `EPIPE`/`ESTRPIPE` underruns are recovered in-place (max 2 retries within `50 ms`). On unrecoverable `writei`, packetizer error, or mid-stream `muted: true` in `hardware_fixed` mode, `spatialfin-avr` executes a deterministic 5-step fallback: (1) latch `bitstream_failed_for_session` (reset on next `session.start` / `playback.load`) and bump `clear_seq`; (2) send `PrepareMode(Lpcm)` to `alsa-{client_id}` (resetting `AES0` bit 1 to `0`); (3) call `VideoDriftController::set_bitstream_mode(false)`; (4) push unplayed packets back to the replay queue, advance to the next sync/major-sync boundary aligned to `live_target_pts_us` (bypassing the 600 ms Sendspin launch fill for local-only HDMI rejoin, or emitting `playback.resync_required` if the acoustic delay jump exceeds `±80 ms`), and resume LPCM DSP (honoring the existing `SPATIALFIN_AVR_DISABLE_EAC3_JOC` kill-switch to route E-AC-3 JOC to `ffmpeg-bed` when disabled); and (5) emit `decoder.fallback` within `< 200 ms` (target `30–60 ms`, excluding sink HDMI re-lock blanking).

### 5. Hardware-Anchored AVR Bitstream Drift Controller

Because SpatialFin preserves a `1.0000×` client video cadence across Galaxy XR, Beam, Android TV, and WebXR, compressed bitstream drift is measured and bounded entirely on `spatialfin-avr`:

*   **Pre-Write Hardware-Clock Playout Anchor:** Host GPU HDMI pixel clocks skew `20–60 ppm` typically (and up to `150 ppm` on some GPUs) relative to `CLOCK_BOOTTIME` (`0.22–1.62 s` over 3 hours). To prevent unmeasured ALSA XRUNs or `writei` stalls, `run_local_alsa_thread` samples ALSA `snd_pcm_delay()` **pre-write** (converted at `alsa_rate_hz` with light period-jitter smoothing) and feeds `now_boottime_us + snd_pcm_delay_us + effective_bitstream_hw_delay_us + max_air_flight_us` into `shared_drift.record_emitted()` as the sole persistent playout source of truth.
*   **Asymmetric Hold Band & Safety Rules:** While `renderer_mode == "hdmi_bitstream"`, `VideoDriftController` pins `resampler_ppm = 0.0` while continuing to track `drift_us` from `2 Hz` `playback.video_timing` beacons. Inside `[-30 ms, +45 ms]` (audio-leading / audio-lagging), zero bitstream edits occur. Corrections freeze when `clock_uncertainty_us > 5_000 µs (5 ms)`, enforce a `5 s` cooldown, and call `VideoDriftController::notify_discrete_edit()` to reset only the transient dwell timer and damped cached estimate (never shifting persistent `record_emitted()`, avoiding double-counting):
    *   **Audio lagging (`drift_us > +45 ms`):** Skip one complete compressed unit (E-AC-3 6-block independent + dependent AU: `-32.0 ms`; AC-3: `-32.0 ms`; DTS-HD/DTS:X / DTS Core: `-10.67 / -21.33 / -42.67 ms` depending on frame size). For TrueHD Atmos, never drop raw access units mid-MAT-frame upstream of stateful `spdifenc`; skip only when buffered packets reveal a major-sync stride `<= 40 ms` and reset the `spdif` MAT framer at the major-sync boundary.
    *   **Audio leading (`drift_us < -30 ms`):** Insert one IEC 61937-1 §6.2.1 Type 3 PAUSE burst (`Pd = 0x0020` + 32-bit gap length in IEC 60958 frames, padded to `pause_burst_bytes`).
*   **Phase 0 Hardware Gate & `±80 ms` Resync Fallback:** Because some consumer soundbars mute briefly on Type 3 PAUSE transitions or TrueHD major-sync skips, discrete edits are gated by **Phase 0 (Pre-Flight Hardware Gate)** and an operator opt-out env var (`SPATIALFIN_AVR_DISABLE_BITSTREAM_EDITS`). Whenever discrete editing is disabled for a codec or unsupported by a stream (e.g., Blu-ray TrueHD with `64–128` AU major-sync stride), drift falls back to Spec 0's `playback.resync_required` barrier at `±80 ms` sustained for `> 1 s`. At typical `20–60 ppm` clock skew, an `80 ms` excursion accumulates once every `22–67 minutes`.

### 6. Volume Control, Mute Safety & Linux HDMI-CEC Bridge (`hdmi_cec.rs`)

When `renderer_mode == "hdmi_bitstream"`, software PCM attenuation is bypassed. `spatialfin-avr` reports `volume_control: "software" | "cec" | "hardware_fixed"`:

*   **Per-Room CEC Binding & Strict `Playback` Logical Address:** Each local HDMI output may bind a Linux CEC device (`cec_device: Option<String>` on `LocalAlsaOutputConfig`, configurable via `POST /api/v1/outputs/local/pair`, falling back to `SPATIALFIN_AVR_CEC_DEVICE` on single-room hosts when `rooms.len() == 1`). `HdmiCecVolumeBridge` inspects existing logical addresses via `CEC_ADAP_G_LOG_ADDRS` first (reusing an existing valid non-`0x05`/non-`0x0F` address if configured by host software) or claims strictly `CEC_LOG_ADDR_TYPE_PLAYBACK` (never claiming `Audio` address `5`, and never falling back to unregistered `0x0F`, which soundbars reject). If no valid logical address can be acquired, it fails closed to `cec_available() == false` (`volume_control = "hardware_fixed"`). Non-Linux hosts compile a no-op stub returning `cec_available() == false`.
*   **Fire-and-Forget Relative CEC Steps:** CEC control uses explicit relative actions (`cec_step: "volume_up" | "volume_down" | "mute_toggle"`) on `POST /api/v1/room/controls` and `room.set_volume`, completely decoupled from persisted LPCM `master_volume` / `muted`. `HdmiCecVolumeBridge` executes Linux `ioctl` transmissions via `tokio::task::spawn_blocking` (`<= 250 ms` timeout), sending `<User Control Pressed>` (`0x44`) + `<User Control Released>` (`0x45`) addressed to Audio System `0x5` (`0x41` Volume Up, `0x42` Volume Down, `0x43` Mute Toggle) rate-limited to `10 Hz`.
*   **`hardware_fixed` Mode & Loudness / Mute Safety:** When no CEC adapter is active (`volume_control = "hardware_fixed"`):
    *   If `muted == true` at `playback.ready`, `HdmiOutputRoutingPolicy` routes to LPCM DSP (`room_muted_requires_lpcm`). If any client sends `muted: true` **mid-stream** during `hardware_fixed` bitstream playback, `spatialfin-avr` triggers the `< 200 ms` LPCM fallback (`decoder.fallback` `reason: "room_muted_requires_lpcm"`) so `TheaterDspEngine` immediately mutes output.
    *   Switching from LPCM (`master_volume < 0.70`) into `hardware_fixed` bitstream emits a one-shot client HUD warning toast (`"Soundbar controls volume in Bitstream mode"`).
    *   Returning to LPCM restores persisted `master_volume` and `muted` inside `TheaterDspEngine` without mutation.
*   **Docker Permissions:** Because Linux `/dev/cec*` nodes are typically owned by `root:video` (commonly GID `44`, overridable via `SPATIALFIN_VIDEO_GID`), `docker-compose.yaml` documents optional commented-out `- "/dev/cec0:/dev/cec0"` and `"${SPATIALFIN_VIDEO_GID:-44}"` in `group_add`, preserving `cap_drop: ALL` and `user: "1000:1000"`.

### 7. Additive Spec 0 Wire Protocol & Client UX

All new JSON fields are optional/defaulted under [Spec 0](./theater-audio-protocol-v1.md) (`protocol_version: 1`); adding `"hdmi_bitstream"` formally amends Spec 0 §6–§7 (`Canonical Enum Domains: renderer_mode`) and `schemas/theater-audio/v1/` golden fixtures:

*   **Client Capability Gate (`hello`):** Adds optional `#[serde(default)] pub hdmi_bitstream_aware: bool` on `HelloRequest` (sent as `true` by Phase 4 Android/WebXR clients; defaults to `false` for `v2.7.75` clients so `auto` keeps legacy clients safely on LPCM DSP unless an operator explicitly forces `prefer_bitstream`).
*   **Local Output Discovery & Pairing (`GET /api/v1/outputs/local`, `POST /api/v1/outputs/local/pair`):**
    *   `LocalAudioOutputDevice` adds `eld_monitor_name: Option<String>`, `eld_max_lpcm_channels: Option<u32>`, and `supported_bitstream_codecs: Vec<String>` (canonical Spec 0 codec tokens).
    *   `LocalOutputPairRequest` adds optional `bitstream_hw_delay_offset_us: Option<i64>`, `bitstream_preroll_ms: Option<u32>`, and `cec_device: Option<String>` (persisted on `LocalAlsaOutputConfig` in `avr_state.json`, preserved when omitted on re-pair, and editable on the `web_ui.html` local-output card).
*   **Room Controls (`POST /api/v1/room/controls`, `room.set_volume`, `room.state_changed`, `GET /api/v1/status`):**
    *   Adds `hdmi_output_mode: String` (`"auto"` default, `"pcm_only"`, `"prefer_bitstream"`), persisted per room in `avr_state.json` and updated via `POST /api/v1/room/controls`.
    *   Adds optional `cec_step: Option<String>` (`"volume_up" | "volume_down" | "mute_toggle"`) on HTTP `RoomControlsUpdateRequest` and WS `RoomSetVolumeRequest` (with `room.set_volume` replying via Spec 0's uniform `type: "rpc.ok"` and `volume`/`muted` defaulted when `cec_step` is present).
    *   **Delay-Invariant `room.set_eq_bypass`:** `eq_bypass` continues toggling LPCM DSP live with `0 µs` lip-sync delta. Changes to `hdmi_output_mode` or `eq_bypass` never cancel active playback or emit `playback.resync_required`; HDMI mode routing (LPCM ↔ Bitstream) re-evaluates on the next `playback.load` / `playback.ready`.
*   **Live Telemetry (`telemetry.session`, `GET /api/v1/status`, `playback.ready` `rpc.ok`):**
    *   `renderer_mode`: amends Spec 0 §6 closed enum (`"bed"`, `"truehd_vbap"`, `"eac3_joc"`, `"dts_height_upmix"`) with `"hdmi_bitstream"`.
    *   `active_decode_chain`: uses pipeline-trace formatting (`"{bitstream_codec} -> iec61937-spdif -> alsa-hdmi"`).
    *   `bitstream_codec: Option<String>`: `"truehd-atmos" | "eac3-joc" | "dts-x" | "truehd" | "eac3" | "ac3" | "dts" | "dts-hd"`.
    *   `volume_control: String`: `"software"` (default), `"cec"`, or `"hardware_fixed"`.
    *   `hdmi_route_reason: Option<String>`: machine-readable routing reason from `HdmiOutputRoutingPolicy`.
    *   `dsp_group_delay_us`: reported as `0` when `renderer_mode == "hdmi_bitstream"`.
    *   `telemetry.visualizer` (`?visualizer=true`): publishes static `renderer_mode: "hdmi_bitstream"` frames (`1 Hz` or `publish_static()`) with empty `objects`/`speakers` so the Web UI visualizer renders `"HDMI Bitstream — DSP & VU Bypassed"`.
    *   `PlaybackReadyOkPayload` keeps its existing JSON schema (populating `codec_active`, `renderer_mode`, `active_decode_chain`, and budgeting `actual_preroll_us` into existing `lead_breakdown_us.sendspin_buffer_us` and `effective_bitstream_hw_delay_us` into `max_uncompensated_hw_us`).
*   **Client HUD & Room Settings (Galaxy XR, Beam, Android TV, WebXR, AVR Web UI):**
    *   **Shared Badge Formatting:** Maps all 8 `bitstream_codec` values to 7 display badges (`Atmos Bitstream` for both `truehd-atmos` and `eac3-joc`, plus `DTS:X Bitstream`, `TrueHD Bitstream`, `E-AC-3 Bitstream`, `AC-3 Bitstream`, `DTS-HD Bitstream`, and `DTS Bitstream`) in `TheaterHudHelpers` (Android `:player:core`) and `TheaterAvrUi.ts` (WebXR).
    *   **Volume Controls:** In `hardware_fixed` mode, Android players replace their `Vol X%` / `Muted` button (and `FCastMiniController` / WebXR / AVR Web UI replace their range slider) with a non-interactive `"Hardware Volume (Soundbar Remote)"` indicator; Android TV and Beam hardware volume keys pass through (`return false` + toast) and Galaxy XR voice `AdjustTheaterVolume` reports `"Volume is controlled by your soundbar remote"`. In `cec` mode, all clients render stepped `- / + / Mute` `"HDMI-CEC Volume"` controls dispatching `cec_step` (and TV/Beam remote keys and XR voice volume dispatch `cec_step`).
    *   **Room Settings:** AVR Web UI (`web_ui.html`), SpatialFin's `TheaterRoomManageDialog` (`TheaterPairingDialog.kt`), and WebXR (`TheaterAvrUi.ts`) expose the 3-way `HDMI Output Mode` selector (`Auto` / `LPCM Only` / `Prefer Bitstream`) via `POST /api/v1/room/controls` alongside detected ELD monitor name and supported bitstream codec badges.

## Non-Functional Requirements

*   **Fallback Latency SLA:** Pre-launch ALSA bitstream open failures caught in `playback.ready` (`PrepareMode`, `<= 100 ms` timeout) fall back to LPCM with zero audible glitch. Mid-stream ALSA write or packetization failures fall back to lossless 24-bit/48 kHz LPCM DSP within `< 200 ms` AVR-side switch and ALSA reopen (target `30–60 ms`, excluding sink HDMI re-lock blanking) and emit `decoder.fallback`.
*   **Lip-Sync & Drift Bound:** Initial `T_play` acoustic launch alignment targets `±15 ms` (using `effective_bitstream_hw_delay_us` and burst-quantized `actual_preroll_us`). Steady-state drift during 3-hour bitstream playback stays within `-30 ms` leading to `+45 ms` lagging (with `±80 ms` hard resync ceiling) while client video stays locked at `1.0000×`.
*   **Zero ALSA Contention:** One OS thread (`alsa-{client_id}`) owns the ALSA PCM handle per configured local output; all mode transitions (`LPCM` ↔ `Bitstream`) execute serially on that thread with `clear_seq` fencing and non-blocking write gating (`< 15 ms` pause stop).
*   **Hot-Path Allocation & CPU Target:** `LiveRendererSnapshot` remains lock-free using minimal hot-path atomics. Bypassing software PCM decoding and in-process Atmos VBAP / QMF / FIR DSP targets `< 2%` single-core CPU on a baseline x86-64 host (e.g., Intel N100 or desktop x86-64) for demuxing and `spdif` framing.
*   **Security & Container Hardening:** Retains `cap_drop: ALL`, non-root `user: "1000:1000"`, `group_add: [29]` (plus optional `video` GID `44` for `/dev/cec*`), and SSRF-pinned `HttpRangeIngestClient` (Rust performs the HTTP Range fetch with zero redirects and feeds FFmpeg locally under `protocol_whitelist=file,pipe`).
*   **Protocol Backward Compatibility:** Existing SpatialFin clients (`v2.7.75` and earlier) omit `HelloRequest.hdmi_bitstream_aware` (defaulting to `false`), keeping them safely on LPCM DSP under `auto`; formal Spec 0 §6–§7 amendment and mirrored `schemas/theater-audio/v1/` fixtures keep Rust, Kotlin, and TypeScript schemas synchronized.

## Risks & Limits

| Risk / Limit | Failure Mode & Impact | Mitigation |
| :--- | :--- | :--- |
| **HDMI Format-Switch / Codec-Lock Blanking (`150–800 ms`)** | Soundbar mutes briefly when HDMI transitions from 48 kHz LPCM to 192 kHz HBR IEC 61937, swallowing opening audio frames. | Synchronous `PrepareMode` in `playback.ready`, fast same-format `pcm.drop() + pcm.prepare()` on seek/resume, and burst-quantized `bitstream_preroll_ms` budgeted into `lead_breakdown_us.sendspin_buffer_us`. |
| **Differential Soundbar Decoder Latency (`+40–150 ms`)** | Soundbar's internal Atmos/DTS:X decoder adds higher fixed latency than its LPCM path, biasing `T_play` lip-sync. | Per-HDMI-output `bitstream_hw_delay_offset_us` added to `fixed_hw_delay_us` (`effective_bitstream_hw_delay_us`), configurable via `POST /api/v1/outputs/local/pair` and `web_ui.html`. |
| **Soundbar Mute/Unlock on IEC 61937 Type 3 PAUSE or TrueHD Drop** | Some sinks mute 200–500 ms on `Pc = 0x0003` bursts, or Blu-ray TrueHD major-sync intervals (`64–128` AUs) exceed `40 ms`. | Phase 0 Nakamichi hardware lock-retention gate + `SPATIALFIN_AVR_DISABLE_BITSTREAM_EDITS` opt-out; forbid mid-MAT upstream TrueHD drops; fall back to Spec 0 `±80 ms` `playback.resync_required`. |
| **GPU HDMI Oscillator Skew (`20–60 ppm` typical, up to `150 ppm`)** | Unmeasured GPU clock skew relative to `CLOCK_BOOTTIME` causes ALSA XRUNs or `writei` blocking over 2–3 hour movies. | Anchor `shared_drift.record_emitted()` to pre-write `now_boottime_us + snd_pcm_delay_us(...)` on every ALSA write. |
| **Headless Linux DRM/KMS & HBR Pixel Clock (`>= 74.25 MHz`)** | HDMI audio requires an active GPU video clock; 8-ch 192 kHz HBR (`24.58 Mbps`) stalls on DPMS-blanked consoles or `640x480` modes. | Host setup documentation to keep KMS active, disable console DPMS blanking, and maintain `>= 720p60` / `1080p60` HDMI video mode. |
| **Loudness Jump & Muted-Room Blast on LPCM → Bitstream** | Switching from attenuated or muted LPCM to `0 dBFS` `hardware_fixed` bitstream causes abrupt volume jump or audio in a muted room. | Gate `muted == true` (`!cec_available`) to LPCM upfront, trigger `< 200 ms` muted LPCM fallback on mid-stream `muted: true`, gate legacy clients via `hdmi_bitstream_aware`, and show one-shot HUD warning toast when LPCM `master_volume < 0.70`. |
| **Mid-Stream Fallback Acoustic Delay Jump** | Falling back from Bitstream to LPCM mid-movie shifts acoustic latency by `effective_bitstream_hw_delay_us - (fixed_hw_delay_us + dsp_group_delay_us)` (`30–130 ms`). | Advance LPCM rejoin to `live_target_pts_us` bypassing the 600 ms Sendspin launch fill, or emit `playback.resync_required` if delta exceeds `±80 ms`. |
| **`SIGKILL` / Crash Leaving Host IEC958 Non-Audio** | Mutating global `IEC958 Playback Default` persists non-audio `AES0=0x06` across crashes, breaking host LPCM playback until restart. | Prefer stream-scoped `IEC958 Playback PCM Stream` (kernel auto-resets on close); on fallback `IEC958 Playback Default`, clear `AES0` bit 1 on every runtime Bitstream→LPCM/Closed teardown plus daemon startup and `SIGTERM`. |
| **PipeWire / WirePlumber `EBUSY` During Mode Switch** | Host desktop audio daemon probes the HDMI device during the brief reopen window. | Bounded `2 × 15 ms` `EBUSY` retry on mode switch + host documentation to set HDMI card profile to `Off` in PipeWire/PulseAudio. |
| **Sleeping Soundbar / HDMI Hotplug (`eld_valid == false`)** | Standby soundbar reports empty ELD until woken, or HDMI cable unplug interrupts playback. | Distinguish `sink_eld_unavailable` vs `sink_eld_unsupported`; allow `prefer_bitstream` when `!eld_valid` (guarded by `PrepareMode`); recover transient `EPIPE`/`ESTRPIPE` (2 retries) before latching LPCM fallback. |
| **Docker `/dev/cec*` Bus Exposure & `EACCES`** | `/dev/cec0` typically requires host `video` GID (`44`) and exposes shared HDMI-CEC bus. | Opt-in commented-out device/GID mapping in `docker-compose.yaml`; claim only `Playback` logical address (fail closed, never `0x0F`); transmit strictly volume/mute User Control opcodes to Audio System `0x5`. |
| **Malformed Compressed Packets in FFmpeg `spdif` Muxer** | Corrupt container packets can trigger `spdif` muxer errors mid-stream. | Catch `av_interleaved_write_frame` errors and latch `< 200 ms` LPCM fallback + `decoder.fallback`. |

## Alternatives Considered

### 1. Unconditional HDMI Bitstream Passthrough (Single Mode)

Sending every compressed codec (`ac3`, `eac3`, `truehd`, `dts`, `dts-hd`) raw over IEC 61937 whenever an HDMI soundbar is attached avoids per-track object-metadata probing and mode switching.

*   **Trade-off:** Disables Room EQ, Auto Speaker Level-Matching, upmix modes, software volume control, and continuous `±100 ppm` lip-sync resampling on plain stereo, `5.1`, and non-object `7.1` tracks that gain no additional channels over lossless 24-bit/48 kHz LPCM.
*   **Decision:** Rejected as the default mode — retained only as an opt-in per-room override (`hdmi_output_mode = "prefer_bitstream"`).

### 2. Unconditional 24-Bit/48 kHz LPCM Output (Status Quo)

Keeping `spatialfin-avr` exclusively on LPCM DSP preserves Room EQ, software volume, hybrid multi-speaker synchronization, and `±100 ppm` resampling on all tracks with zero ALSA mode switching.

*   **Trade-off:** Standard ALSA HDMI LPCM for consumer soundbars is limited to 8 discrete channels (`7.1`), discarding the 4 discrete height channels on standalone `7.1.4` Atmos/DTS:X soundbars.
*   **Decision:** Rejected as the sole mode — retained as the `hdmi_output_mode = "pcm_only"` policy and automatic fallback path.

### 3. Software Dolby MAT 2.0 Re-Encoding

Decoding TrueHD/E-AC-3 Atmos in `spatialfin-avr`, running Room EQ, volume attenuation, and `±100 ppm` resampling in PCM, and re-encoding the result plus OAMD object metadata into HDMI Dolby MAT 2.0 would preserve both DSP and discrete height channels.

*   **Trade-off:** Dolby MAT 2.0 encoding is proprietary and requires commercial Dolby licensing and certified encoder libraries unavailable to an open-source AVR service.
*   **Decision:** Rejected — out of scope due to proprietary licensing.

### 4. Client-Side Video Playback-Rate Nudge (`±0.02%`) for Bitstream Drift

Instead of AVR-side drift handling, SpatialFin clients could adjust ExoPlayer / WebXR video playback rate (`0.9998×` to `1.0002×`) during `hdmi_bitstream` mode to absorb crystal skew without modifying the compressed audio stream.

*   **Trade-off:** Violates SpatialFin's `1.0000×` client video cadence invariant across Galaxy XR, Beam, Android TV, and WebXR, introduces frame-pacing judder on 24 Hz/60 Hz/90 Hz XR displays, and duplicates drift-control logic across four client codebases.
*   **Decision:** Rejected — preserving `1.0000×` client video cadence and bounding drift on `spatialfin-avr` keeps all clients uniform and free of playback-rate-induced judder.

### 5. Hard Barrier Re-Sync Only at `±45 ms` (No Discrete Frame Edits)

Playing the bitstream untouched until cumulative clock drift exceeds `±45 ms` and triggering `playback.resync_required` avoids IEC 61937 PAUSE burst insertion and frame skips.

*   **Trade-off:** At typical `20–60 ppm` oscillator skew relative to a headset, `45 ms` accumulates every `12–38 minutes`, causing brief audio/video resync pauses (`playback.resync_required`) several times per movie.
*   **Decision:** Rejected as the primary strategy — an asymmetric `-30/+45 ms` hold band with Phase-0-validated discrete edits bounds drift without pausing video, reserving `playback.resync_required` for the `±80 ms` ceiling or sinks that reject discrete edits.

### 6. Always Hardware-Fixed Volume (No CEC) or Unity-Gain LPCM Lock (`0 dB`)

Two simpler volume alternatives omit CEC or lock LPCM gain: (a) omitting HDMI-CEC entirely and always requiring the soundbar remote during bitstream, or (b) locking LPCM output to `0 dB` unity gain whenever `hdmi_output_mode != "pcm_only"` to eliminate loudness steps between LPCM and bitstream tracks.

*   **Trade-off:** Omitting optional `/dev/cec*` support leaves CEC-capable hosts unable to drive soundbar volume from SpatialFin. Locking LPCM to `0 dB` forfeits in-app volume control on all non-object stereo, `5.1`, and `7.1` tracks to avoid occasional track-switch loudness steps.
*   **Decision:** Rejected — v1 supports optional per-room fire-and-forget Linux HDMI-CEC (`/dev/cec*`) relative volume/mute forwarding (`volume_control = "cec"`) with automatic fallback to `hardware_fixed` + mute gating + HUD notice while keeping normal software `master_volume` active on LPCM tracks.

### 7. Strict HDMI 2.1 ELD Object-Extension Flag Requirement Under `auto`

This option requires the kernel ELD Short Audio Descriptor to advertise HDMI 2.1 `supports_joc` / `supports_dtsx` extension bits before `auto` selects `E-AC-3 JOC` or `DTS:X` bitstream.

*   **Trade-off:** Many Linux HDA kernel drivers omit HDMI 2.1 extended SAD object bits even on Atmos/DTS:X soundbars, keeping `auto` mode stuck in `7.1` LPCM unless the user forces `prefer_bitstream`.
*   **Decision:** Rejected — matching base ELD codecs (`eac3` for E-AC-3 JOC, `dts-hd` for DTS:X, `truehd` for TrueHD Atmos) plus verified stream object metadata works across Linux kernel versions while letting non-object sinks advertising `eac3`, `truehd`, or `dts-hd` decode the backward-compatible `5.1`/`7.1` bed.

### 8. Bitstream Overrides Active Non-Flat Room EQ Under `auto`

This option allows `hdmi_output_mode = "auto"` to engage `hdmi_bitstream` for Atmos/DTS:X tracks even when non-flat calibrated Room EQ is active (`eq_bypass == false`).

*   **Trade-off:** Silently disables calibrated CamillaDSP/UMIK-1 room correction filters whenever an Atmos track starts, contradicting explicit room calibration state.
*   **Decision:** Rejected — active non-flat Room EQ takes priority under `auto`; users can toggle `eq_bypass = true` (effective on the next load/ready) or set `hdmi_output_mode = "prefer_bitstream"` to override EQ.

### 9. Procfs-Only ELD Discovery (`/proc/asound/cardX/eld#Y.Z`)

This option reads text ELD files from `/proc/asound/card{card}/eld#*` without querying ALSA `Ctl`.

*   **Trade-off:** Linux HDA maps HDMI pins (`eld#0.0..0.3`) to non-sequential ALSA PCM device indices (`device 3, 7, 8, 9`), and `/proc/asound` is fragile in hardened Docker containers.
*   **Decision:** Rejected — ELD discovery reads binary CTA-861 ELD directly from ALSA `Ctl` (`iface = PCM, name = "ELD", device = dev_idx`).

### 10. Parallel `room.set_hdmi_output_mode` WS RPC and In-Player Mode Cycle Chips

This option introduces a dedicated WebSocket RPC (`room.set_hdmi_output_mode`) and in-player cycle chips across XR, Beam, Android TV, and WebXR alongside `POST /api/v1/room/controls`.

*   **Trade-off:** Duplicates existing `POST /api/v1/room/controls` transport, adds Android Binder IPC plumbing, and clutters in-player HUDs for a set-once room hardware preference.
*   **Decision:** Rejected — `hdmi_output_mode` reuses `POST /api/v1/room/controls` from the AVR Web UI, SpatialFin Room Settings, and WebXR settings.

## Detailed Implementation Plan

Implementation runs in a pre-flight hardware check (**Phase 0**) followed by five sequential buildable phases (**Phases 1–5**) so each phase compiles and passes unit and contract tests at its checkpoint.

### Phase 0: Pre-Flight Hardware Lock-Retention Gate (Ahead of Phase 3 Discrete Edits)

*   Run a short hardware probe on the Nakamichi Shockwafe Pro 7.1.4 over PC HDMI output (`hw:0,{dev}`) verifying:
    1. Whether IEC 61937-1 §6.2.1 Type 3 PAUSE bursts (`Pd = 0x0020`) and E-AC-3/TrueHD sync-boundary drops hold codec lock without mute blanking.
    2. Measured `bitstream_hw_delay_offset_us` (delta relative to LPCM `fixed_hw_delay_us`) and minimum `bitstream_preroll_ms` required for codec lock.
    3. Verification of `AES3 = 0x09` (`768 kHz` HBR) for 8-ch TrueHD/DTS-HD and `AES3 = 0x0E` for 2-ch E-AC-3.
*   If any codec triggers mute blanking on discrete PAUSE/drop edits, default `SPATIALFIN_AVR_DISABLE_BITSTREAM_EDITS` to disable discrete edits for that codec so it relies solely on hardware-clock-anchored `snd_pcm_delay()` + Spec 0's `±80 ms` `playback.resync_required`.

### Phase 1: Mirrored Spec 0 Schema, Protocol Models, Persistence & Contract Tests

Extend [Spec 0](./theater-audio-protocol-v1.md) (`protocol_version: 1`) additively across both `spatialfin-avr` and `SpatialFin` (including all exhaustive struct literals, Kotlin models, and contract tests so both repositories build and pass tests at the Phase 1 checkpoint).

#### Wire Schema Additions (`protocol_version: 1`)

```jsonc
// HelloRequest addition (WS hello)
{
  "hdmi_bitstream_aware": true      // optional, default false (keeps v2.7.75 clients on LPCM under auto)
}

// LocalAudioOutputDevice additions (GET /api/v1/outputs/local)
{
  "eld_monitor_name": "Shockwafe 7.1.4",
  "eld_max_lpcm_channels": 8,
  "supported_bitstream_codecs": ["ac3", "eac3", "truehd", "dts", "dts-hd"]
}

// LocalOutputPairRequest optional additions (POST /api/v1/outputs/local/pair)
{
  "bitstream_hw_delay_offset_us": 60000,
  "bitstream_preroll_ms": 300,
  "cec_device": "/dev/cec0"
}

// RoomControlsUpdateRequest (POST /api/v1/room/controls)
{
  "hdmi_output_mode": "auto",       // optional: "auto" | "pcm_only" | "prefer_bitstream"
  "cec_step": "volume_up"           // optional: "volume_up" | "volume_down" | "mute_toggle"
}

// WS RPC room.set_volume optional addition (reply uses Spec 0 uniform type: "rpc.ok")
{
  "cec_step": "volume_up"           // volume/muted #[serde(default)] when cec_step is provided
}

// TelemetrySessionPayload additions (1 Hz telemetry.session)
{
  "renderer_mode": "hdmi_bitstream",
  "active_decode_chain": "truehd-atmos -> iec61937-spdif -> alsa-hdmi",
  "bitstream_codec": "truehd-atmos",
  "volume_control": "cec",          // "software" | "cec" | "hardware_fixed"
  "hdmi_route_reason": "auto_object_audio_bitstream"
}

// AvrStatusResponse additions (GET /api/v1/status)
{
  "hdmi_output_mode": "auto",
  "bitstream_codec": "truehd-atmos",
  "volume_control": "cec",
  "hdmi_route_reason": "auto_object_audio_bitstream"
}
```

#### Files to Modify (Phase 1)

*   `spatialfin-avr/crates/avr-protocol/src/lib.rs`
    *   Add `#[serde(default)] pub hdmi_bitstream_aware: bool` to `HelloRequest`.
    *   Add optional fields with `#[serde(default, skip_serializing_if = "Option::is_none")]` (`pub eld_monitor_name: Option<String>`, `pub eld_max_lpcm_channels: Option<u32>`) and `#[serde(default)] pub supported_bitstream_codecs: Vec<String>` to `LocalAudioOutputDevice`.
    *   Add optional fields with `#[serde(default, skip_serializing_if = "Option::is_none")]` (`pub bitstream_hw_delay_offset_us: Option<i64>`, `pub bitstream_preroll_ms: Option<u32>`, `pub cec_device: Option<String>`) to `LocalOutputPairRequest`.
    *   Add optional fields with `#[serde(default, skip_serializing_if = "Option::is_none")]` (`pub hdmi_output_mode: Option<String>`, `pub cec_step: Option<String>`) to `RoomControlsUpdateRequest`; add `#[serde(default)]` to `volume` and `muted` plus `#[serde(default, skip_serializing_if = "Option::is_none")] pub cec_step: Option<String>` on `RoomSetVolumeRequest`.
    *   Add `#[serde(default = "default_hdmi_output_mode")] pub hdmi_output_mode: String` (`"auto"`) to `RoomStateChangedPayload` and `AvrStatusResponse`.
    *   Add optional fields with `#[serde(default, skip_serializing_if = "Option::is_none")]` (`pub bitstream_codec: Option<String>`, `pub hdmi_route_reason: Option<String>`) and `#[serde(default = "default_volume_control")] pub volume_control: String` (`"software"`) to `TelemetrySessionPayload` and `AvrStatusResponse` (leaving `PlaybackReadyOkPayload` schema unchanged).
    *   Add `validate_hdmi_output_mode(mode: &str) -> Result<String, ProtocolValidationError>` and `validate_cec_step(step: &str) -> Result<String, ProtocolValidationError>` returning canonical `code: "invalid_request"`, plus unit tests for valid and invalid inputs.
*   *(Note: `http.rs` `room_controls_handler` already forwards `RoomControlsUpdateRequest` verbatim to `ControlPlaneBackend::update_room_controls()`, and `ws.rs` already replies with `type: "rpc.ok"` for `room.set_volume`; neither file requires edits.)*
*   `spatialfin-avr/bins/spatialfin-avr/src/storage.rs`
    *   Add `default_room_hdmi_output_mode() -> String` (`"auto"`) and `#[serde(default = "default_room_hdmi_output_mode")] pub hdmi_output_mode: String` to `PersistedRoomRecord`, updating struct literals in `load_or_init_state` and `ensure_rooms_initialized`.
*   `spatialfin-avr/bins/spatialfin-avr/src/local_alsa.rs`
    *   Add optional defaulted fields to `LocalAlsaOutputConfig`: `bitstream_hw_delay_offset_us: i64` (`0`), `bitstream_preroll_ms: u32` (`300`), and `cec_device: Option<String>` (`None`).
    *   Initialize the new `LocalAudioOutputDevice` fields in `discover_local_alsa_outputs_blocking` struct literals so `--features alsa-native` compiles at Phase 1.
*   `spatialfin-avr/bins/spatialfin-avr/src/multi_room.rs` & `spatialfin-avr/bins/spatialfin-avr/tests/multi_room.rs`
    *   Initialize newly added struct fields with defaults across exhaustive struct literals (`PersistedRoomRecord`, `LocalAlsaOutputConfig`, `TelemetrySessionPayload`, `AvrStatusResponse`, `RoomStateChangedPayload`, `RoomControlsUpdateRequest`, `RoomSetVolumeRequest`) so `cargo test --workspace` compiles and passes at Phase 1.
*   `SpatialFin/fcast/src/main/java/dev/jdtech/jellyfin/cast/adapter/sendspinavr/SendspinAvrProtocolModels.kt`
    *   Mirror all additive optional/defaulted fields on `HelloRequestPayload`, `LocalAudioOutputDevice`, `LocalOutputPairRequest`, `RoomControlsUpdateRequest`, `RoomSetVolumePayload`, `RoomStateChangedPayload`, `TelemetrySessionPayload`, and `AvrStatusResponse`.
*   `spatialfin-avr/schemas/theater-audio/v1/` & `SpatialFin/schemas/theater-audio/v1/` (mirrored)
    *   Add golden fixtures (manifest fields: `transport`, `message_type`, `schema_kind`):
        *   `fixtures/valid/telemetry_session_hdmi_bitstream.json` (`ws`, `telemetry.session`, `telemetry_session`)
        *   `fixtures/valid/telemetry_session_hdmi_cec.json` (`ws`, `telemetry.session`, `telemetry_session`)
        *   `fixtures/valid/local_outputs_discover_eld_ok.json` (`http`, `null`, `local_outputs_discover_ok`)
        *   `fixtures/additive-forward-compat/telemetry_session_hdmi_extra.json` (`ws`, `telemetry.session`, `telemetry_session`)
    *   Update `fixtures/manifest.json` and recompute `SHA256SUMS` identically in both repositories.
*   `spatialfin-avr/crates/avr-protocol/tests/protocol_contract.rs` & `SpatialFin/fcast/src/test/java/dev/jdtech/jellyfin/cast/TheaterAudioSchemaContractTest.kt`
    *   Update manifest fixture counts (`63` total: `51` valid, `4` additive-forward-compat, `8` invalid) and add the `local_outputs_discover_ok` deserialization branch so both contract test suites pass at the Phase 1 checkpoint.

### Phase 2: Binary ELD Parser, Routing Policy & Linux HDMI-CEC Bridge (`spatialfin-avr`)

Implement pure parsing, routing, and CEC frame-encoding logic alongside their Linux ALSA/CEC wrappers, with unit tests covering routing precedence and parser boundaries before modifying the real-time audio loop.

#### Files to Create (Phase 2)

*   `spatialfin-avr/bins/spatialfin-avr/src/hdmi_eld.rs`
    *   `ParsedHdmiEld { monitor_name: Option<String>, max_lpcm_channels: Option<u32>, supported_bitstream_codecs: Vec<String>, valid: bool }`.
    *   `parse_binary_eld(raw: &[u8]) -> ParsedHdmiEld`: verifies `raw.len() >= 20`, validates `eld_ver == 2` (`(raw[0] >> 3) & 0x1F == 2`), extracts `baseline_eld_len = raw[2] as usize`, `mnl = (raw[4] & 0x1F) as usize` (`<= 16`), and `sad_count = ((raw[5] >> 4) & 0x0F) as usize`, bounds-checks `20 + mnl + 3 * sad_count <= raw.len().min(4 + baseline_eld_len * 4)`, extracts ASCII `monitor_name`, aggregates the maximum LPCM channel count across all Format 1 SADs, and extracts canonical Spec 0 codec tokens (`Format 2 -> "ac3"`, `Format 7 -> "dts"`, `Format 10 -> "eac3"`, `Format 11 -> "dts-hd"`, `Format 12 -> "truehd"`).
    *   `read_alsa_pcm_eld(ctl: &alsa::ctl::Ctl, dev_idx: i32) -> Option<ParsedHdmiEld>` (under `#[cfg(feature = "alsa-native")]`): reads ALSA `Ctl` element `(iface = PCM, name = "ELD", device = dev_idx)` directly on the existing card `Ctl` handle.
*   `spatialfin-avr/bins/spatialfin-avr/src/hdmi_routing.rs`
    *   `HdmiOutputPolicy` (`Auto`, `PcmOnly`, `PreferBitstream`), `BitstreamCodec` (`TrueHdAtmos`, `Eac3Joc`, `DtsX`, `TrueHd`, `Eac3`, `Ac3`, `Dts`, `DtsHd`), `StreamProbeResult { base_codec: String, sample_rate_hz: u32, has_object_audio: bool }`.
    *   `normalize_stream_codec(codec_name: &str, codec_profile: i32) -> String`: matches `"dca" | "dts"` (lowercased, handling FFmpeg's `"dca"` decoder name for `AV_CODEC_ID_DTS`), mapping explicit HD profiles `50 | 60 | 61 | 62` (`DTS_HD_HRA`, `DTS_HD_MA`, `DTS_HD_MA_X`, `DTS_HD_MA_X_IMAX`) to `"dts-hd"` and all other DTS profiles (including `70` `DTS_EXPRESS`) to `"dts"`; also maps `"dts-hd" | "dts_hd" | "dts-hd-ma" | "dts-x"` to `"dts-hd"` and `"eac3-joc" | "ec3"` to `"eac3"`.
    *   `decide_hdmi_output_route(input: &HdmiRouteInput) -> HdmiRouteDecision`: implements the 13-row top-to-bottom Decision Matrix in Technical Plan §3 with canonical `hdmi_route_reason` codes.
    *   `AlsaBitstreamConfig { codec: BitstreamCodec, sample_rate_hz: u32, channels: u32, aes3_byte: u8, pause_burst_bytes: usize, pause_burst_duration_us: i64 }` with one canonical PAUSE burst size per codec:
        *   `TrueHdAtmos` / `TrueHd`: `192_000 Hz`, 8 ch, `AES3 = 0x09`, `61,440` bytes / `20,000 µs`
        *   `Eac3Joc` / `Eac3`: `192_000 Hz`, 2 ch, `AES3 = 0x0E`, `24,576` bytes / `32,000 µs`
        *   `DtsX` / `DtsHd`: `192_000 Hz`, 8 ch, `AES3 = 0x09`, `32,768` bytes / `10,667 µs`
        *   `Ac3`: `48,000 Hz`, 2 ch, `AES3 = 0x02`, `6,144` bytes / `32,000 µs`
        *   `Dts`: `48,000 Hz`, 2 ch, `AES3 = 0x02`, `2,048` bytes / `10,667 µs`
*   `spatialfin-avr/bins/spatialfin-avr/src/hdmi_cec.rs`
    *   `VolumeControlMode` (`Software`, `Cec`, `HardwareFixed`).
    *   Pure CEC frame helpers: `encode_cec_user_control_pressed(initiator: u8, dst: u8, ui_cmd: u8)` (`0x44`) and `encode_cec_user_control_released(initiator: u8, dst: u8)` (`0x45`), plus `10 Hz` rate limiter.
    *   `HdmiCecVolumeBridge` (`#[cfg(target_os = "linux")]`): opens the room-bound `cec_device` (or `SPATIALFIN_AVR_CEC_DEVICE` on single-room hosts), defines `<linux/cec.h>` `#[repr(C)]` `cec_msg` and `cec_log_addrs` structs and ioctl codes (`CEC_ADAP_G_PHYS_ADDR`, `CEC_ADAP_G_LOG_ADDRS`, `CEC_ADAP_S_LOG_ADDRS`, `CEC_TRANSMIT`) via `libc::ioctl`. Inspects `CEC_ADAP_G_LOG_ADDRS` first (reusing an existing valid non-`0x05`/non-`0x0F` address) or registers strictly `CEC_LOG_ADDR_TYPE_PLAYBACK`; fails closed to `cec_available() == false` if no valid address can be acquired (never `0x0F`). Dispatches Volume Up (`0x41`), Volume Down (`0x42`), and Mute Toggle (`0x43`) to Audio System `0x05` via `tokio::task::spawn_blocking` (`<= 250 ms` timeout).
    *   `#[cfg(not(target_os = "linux"))]` no-op `HdmiCecVolumeBridge` returning `cec_available() == false`.

#### Files to Modify (Phase 2)

*   `spatialfin-avr/bins/spatialfin-avr/Cargo.toml`: add `libc = "0.2"` under `[target.'cfg(target_os = "linux")'.dependencies]`.
*   `spatialfin-avr/bins/spatialfin-avr/src/lib.rs`: export `pub mod hdmi_eld; pub mod hdmi_routing; pub mod hdmi_cec;`.
*   `spatialfin-avr/bins/spatialfin-avr/src/config.rs`: add `pub cec_device: Option<PathBuf>` (`SPATIALFIN_AVR_CEC_DEVICE`) and `pub disable_bitstream_edits: String` (`SPATIALFIN_AVR_DISABLE_BITSTREAM_EDITS`, default `""`, supporting `"true"` or comma-separated codecs like `"truehd"`).
*   `spatialfin-avr/bins/spatialfin-avr/src/main.rs`: reset fallback `IEC958 Playback Default` non-audio bit to `0` on startup and `SIGTERM` (gated under `#[cfg(feature = "alsa-native")]`, preserving existing `MultiRoomAvrBackend` signature until Phase 3).
*   `spatialfin-avr/bins/spatialfin-avr/src/dsp.rs`: add `RoomEqProfile::has_active_filters(&self) -> bool`:
    *   `BiquadF64::is_identity()`: `(b0 - 1.0).abs() <= 1e-6 && b1.abs() <= 1e-6 && b2.abs() <= 1e-6 && a1.abs() <= 1e-6 && a2.abs() <= 1e-6`.
    *   `fir_taps` is trivial if and only if empty, or exactly one tap satisfies `(t - 1.0).abs() <= 1e-6` while all other taps satisfy `t.abs() <= 1e-6`.
    *   Explicitly excludes `RoomSpeakerConfig` `trim_db`, `polarity_invert`, and `room_geom_delay_us`.
*   `spatialfin-avr/bins/spatialfin-avr/src/local_alsa.rs`:
    *   Update `discover_local_alsa_outputs_blocking()` to call `read_alsa_pcm_eld(&ctl, dev_idx)` directly on the open `Ctl` handle and keep ELD refreshed even when `PCM::new()` returns `EBUSY`.
    *   Expose `lookup_cached_device(device_id: &str) -> Option<LocalAudioOutputDevice>` for `kind` and ELD lookup.
    *   Preserve the existing 3-argument `compute_alsa_capability_warning(kind, max_channels, probe_succeeded)` signature (called by `tests/multi_room.rs:834–837`) and add an ELD-aware helper `compute_alsa_capability_warning_with_eld(...)` noting 2-ch ARC ports lacking TrueHD/E-AC-3 bitstream support.

### Phase 3: IEC 61937 Bitstream Packetizer, Hardware-Anchored Drift & Single-Owner ALSA Mode Switching (`spatialfin-avr`)

Wire the compressed bitstream path across `bitstream.rs`, `ingest.rs`, `dsp.rs`, `local_alsa.rs`, `runtime.rs`, `multi_room.rs`, `main.rs`, and `visualizer.rs` to meet the `< 200 ms` fallback SLA, and expose mode, ELD, and optional CEC configuration in `web_ui.html` and `docker-compose.yaml`.

#### Files to Create (Phase 3)

*   `spatialfin-avr/bins/spatialfin-avr/src/bitstream.rs`
    *   `build_iec61937_pause_burst(pause_burst_bytes: usize) -> Vec<u8>`: pure-Rust IEC 61937-1 §6.2.1 Type 3 PAUSE burst generator computing `gap_iec60958_frames = (pause_burst_bytes / 4) as u32` and encoding little-endian `S16_LE` words `[0xF872, 0x4E1F, 0x0003, 0x0020, (gap >> 16) as u16, (gap & 0xFFFF) as u16]` followed by zero padding to `pause_burst_bytes`.
    *   `BitstreamDriftController`: pure state machine enforcing `-30_000 µs` leading / `+45_000 µs` lagging hold band, `5_000_000 µs` cooldown, `> 5_000 µs` uncertainty freeze, and `allow_discrete_edits: bool` (driven by `SPATIALFIN_AVR_DISABLE_BITSTREAM_EDITS`), returning `BitstreamDriftAction::{Hold, DropAccessUnit, InsertPauseBurst}`.
    *   `Iec61937Packetizer` (under `#[cfg(feature = "ffmpeg-native")]`): wraps `libavformat` `spdif` muxer (`avformat_alloc_output_context2(..., "spdif")`, `avformat_new_stream`, `avcodec_parameters_copy`, custom write `AVIOContext` accumulating bursts into `VecDeque<Vec<u8>>`). Configures `dtshd_rate = "768000"` and `dtshd_fallback_time = "0"` via `AVDictionary` for `DtsHd`/`DtsX`, groups E-AC-3 independent + dependent substreams into 6-block access units, supports `reset_at_major_sync()` for TrueHD, and emits byte-aligned bursts (`61,440` bytes MAT, `24,576` bytes E-AC-3, `32,768 / 65,536` bytes DTS-HD HBR, `6,144` bytes AC-3, `2,048` bytes DTS Core).
    *   `detect_stream_object_audio(codec: &str, codec_profile: i32, initial_packets: &[Vec<u8>]) -> bool`: reuses `truehd_vbap::is_truehd_major_sync` + `truehd::process::parse::Parser` (4th substream / OAMD), `eac3_joc::{extract_eac3_syncframes, extract_auxdata_bytes, parse_emdf_container}` (`JOC` / `OAMD`), and portable numeric FFmpeg DTS:X profile constants (`61` = `AV_PROFILE_DTS_HD_MA_X`, `62` = `AV_PROFILE_DTS_HD_MA_X_IMAX`, distinct from `60` = plain `AV_PROFILE_DTS_HD_MA`) plus ExSS/MDA syncword `0x47004A03` scan.

#### Files to Modify (Phase 3)

*   `spatialfin-avr/bins/spatialfin-avr/src/lib.rs`: export `pub mod bitstream;`.
*   `spatialfin-avr/bins/spatialfin-avr/src/ingest.rs`
    *   Add `RawCompressedPacket { pts_us: i64, duration_us: i64, data: Vec<u8>, is_major_sync: bool }` and owned `BitstreamCodecParams` (carrying codec ID, sample rate, channel layout, profile, and extradata for `Iec61937Packetizer`).
    *   Extend `trait AudioSourceStream` (with default stubs for `WavStreamDecoder`) with:
        *   `codec_profile(&self) -> i32` and `sample_rate_hz(&self) -> u32`
        *   `probe_initial_packets(&mut self, max_packets: usize, max_bytes: usize) -> Result<Vec<RawCompressedPacket>, String>` (storing peeked packets in a `VecDeque<RawCompressedPacket>` replay queue capped at `>= 132` packets / `512 KiB`, consumed before reading new packets by both `next_raw_packet()` and `next_chunk_48k()`)
        *   `push_front_raw_packets(&mut self, pkts: Vec<RawCompressedPacket>)` (used during mid-stream fallback)
        *   `next_raw_packet(&mut self) -> Result<Option<RawCompressedPacket>, String>` (demuxes via `av_read_frame` without calling `avcodec_send_packet` / `rubato`)
        *   `bitstream_codec_params(&self) -> Option<BitstreamCodecParams>`
    *   Keep `AVCodecContext` eagerly initialized in `FfmpegAudioDecoder::open()` (`< 0.5 ms`, zero idle CPU until `next_chunk_48k()` is called) and keep `DecodedAudioChunk` free of new per-codec packet vectors.
*   `spatialfin-avr/bins/spatialfin-avr/src/dsp.rs`
    *   Add `BitstreamDriftSample { pub drift_us: i64, pub clock_uncertainty_us: i64, pub last_timing_avr_us: i64 }`.
    *   Add `bitstream_mode: bool`, `last_clock_uncertainty_us: i64`, `last_timing_avr_us: i64`, `set_bitstream_mode(&mut self, enabled: bool)` (pinning `current_ppm = 0.0` and `integral_ppm = 0.0` while preserving `±80_000 µs` / `> 1_000 ms` `resync_required`), `bitstream_drift_sample(&self) -> BitstreamDriftSample`, and `notify_discrete_edit(&mut self)` (resetting only the transient dwell timer / damped cached estimate during `5 s` cooldown).
*   `spatialfin-avr/bins/spatialfin-avr/src/local_alsa.rs`
    *   Define `#[repr(u8)] pub enum LocalAlsaBitstreamStatus { Idle = 0, Active = 1, Failed = 2 }`, `LocalAlsaOutputMode` (`Closed`, `Lpcm`, `Bitstream(AlsaBitstreamConfig)`), and narrow `LocalAlsaCommand`:
        *   `PrepareMode { mode: LocalAlsaOutputMode, clear_seq: u64, shared_drift: Option<Arc<Mutex<VideoDriftController>>>, max_air_flight_us: i64, effective_bitstream_hw_delay_us: i64, reply: oneshot::Sender<Result<(), String>> }`
        *   `BitstreamBurst { clear_seq: u64, pts_us: i64, play_at_avr_us: i64, config: AlsaBitstreamConfig, iec61937_bytes: Vec<u8> }`
    *   Keep `hub.register_peer(cfg.client_id.clone(), frame_tx)` (`Receiver<SendspinWireFrame>`) untouched (zero edits to `sendspin.rs` / `calibration_audio.rs`), expose `LocalAlsaHandle { cmd_tx, bitstream_status: Arc<AtomicU8>, clear_seq: Arc<AtomicU64> }` via `LocalAlsaOutputManager::handle(client_id)`, and drain `cmd_rx` + `StreamClear` ahead of data bursts using non-blocking `pcm.avail_update() >= burst_frames` (or `SND_PCM_NONBLOCK`) gating.
    *   Validate `(card_idx, dev_idx)` + `Ctl::new("hw:{card_idx}", false)` + PCM playback info before sending `ready_tx.send(true)` so missing hardware preserves `503 speaker_offline_critical`.
    *   For bitstream `PrepareMode`: if already open in the identical `AlsaBitstreamConfig`, run fast `pcm.drop() + pcm.prepare()` no-op; otherwise open `hw:{card_idx},{dev_idx}` first, then set stream-scoped `IEC958 Playback PCM Stream` (`iface = PCM, device = dev_idx`, falling back to `IEC958 Playback Default` `iface = MIXER, index = hdmi_ordinal` with `AES0` bit 1 reset to `0` on every runtime `Bitstream -> LPCM / Closed` teardown), apply `hw_params` (`2 × 15 ms` `EBUSY` retry), sample `snd_pcm_delay()` **pre-write** to anchor `shared_drift.record_emitted()`, recover transient `EPIPE`/`ESTRPIPE` (max 2 retries in `50 ms`), and latch `LocalAlsaBitstreamStatus::Failed` on unrecoverable errors.
*   `spatialfin-avr/bins/spatialfin-avr/src/visualizer.rs`
    *   Add `VisualizerHandle::publish_static(&self, renderer_mode: &str)` (bypassing the `!self.has_subscribers()` early return) so `?visualizer=true` tabs opened mid-session receive the static `"hdmi_bitstream"` state.
*   `spatialfin-avr/bins/spatialfin-avr/src/runtime.rs`
    *   Add only `LiveRendererModeCode::HdmiBitstream = 4` and `LiveFallbackReasonCode::{AlsaBitstreamOpenFailed = 5, BitstreamPacketizeError = 6, RoomMutedRequiresLpcm = 7}` to `LiveRendererSnapshot` (no extra hot-path atomics).
    *   Update `PipelineLaunchParams` to accept `preopened_source: Option<Box<dyn AudioSourceStream>>` (skipping inner Tokio runtime creation when provided), resolved `HdmiRouteDecision`, `effective_bitstream_hw_delay_us`, `actual_preroll_us`, `allow_discrete_edits: bool`, `force_fallback_flag: Arc<AtomicBool>` (for mid-stream `muted: true` in `hardware_fixed`), and `LocalAlsaHandle`.
    *   In `run_pipeline_loop()`: when `HdmiBitstream`, emit `actual_preroll_us` of idle bursts starting at `t_dac_bitstream_0_us - actual_preroll_us` (`t_dac_bitstream_0_us = t_play_avr_us - max_air_flight_us - effective_bitstream_hw_delay_us`), stream `next_raw_packet()` through `Iec61937Packetizer` + `BitstreamDriftController`, and on `LocalAlsaBitstreamStatus::Failed`, packetizer error, or `force_fallback_flag`, execute the 5-step mid-stream fallback sequence (`clear_seq` bump → `PrepareMode(Lpcm)` → `set_bitstream_mode(false)` → `push_front_raw_packets` + sync/major-sync rejoin bypassing 600 ms launch fill, honoring `disable_eac3_joc` → `ffmpeg-bed` → update `LiveRendererSnapshot`).
*   `spatialfin-avr/bins/spatialfin-avr/src/multi_room.rs`, `spatialfin-avr/bins/spatialfin-avr/src/main.rs`, & `spatialfin-avr/bins/spatialfin-avr/tests/multi_room.rs`
    *   Wire `cfg.cec_device` and `cfg.disable_bitstream_edits` from `main.rs` into `MultiRoomAvrBackend` (updating test constructors in `tests/multi_room.rs`).
    *   Persist `hdmi_output_mode` in `RoomInner` and `snapshot_record()`, preserve existing `bitstream_hw_delay_offset_us` / `bitstream_preroll_ms` / `cec_device` when omitted in `pair_local_output()`, and store `bitstream_codec`, `hdmi_route_reason`, `bitstream_failed_for_session`, `client_hdmi_bitstream_aware`, and cached `Option<(TrackKey, StreamProbeResult)>` on `ActiveCinemaSession` (computing `volume_control` directly in `RoomBackend`).
    *   Share `RoomBackend::dispatch_cec_step()` across `update_room_controls()` and `set_volume()`, invoking `validate_hdmi_output_mode()` and `validate_cec_step()` (`400 invalid_request`). In `set_volume()`: when `cec_step.is_some()`, short-circuit LPCM mutation and dispatch CEC (treating `10 Hz` rate-limit drops as `Ok` no-op; returning `400 invalid_request` if `volume_control != "cec"`); for scalar `volume`/`muted` updates when `volume_control == "hardware_fixed"`, persist LPCM state without altering bitstream gain—and if `muted == true` while playing `hardware_fixed` bitstream, flip `force_fallback_flag` to trigger `< 200 ms` fallback to muted LPCM (`room_muted_requires_lpcm`).
    *   In `playback_ready()`: snapshot session/room inputs, drop `self.inner.lock().await`, open `Box<dyn AudioSourceStream>` via `spawn_blocking` (passing `tokio::runtime::Handle::current()`), reuse/populate the cached track `StreamProbeResult`, evaluate `decide_hdmi_output_route()`, run synchronous `PrepareMode` (`<= 100 ms`), re-acquire `self.inner` and re-verify `session_id` / `barrier_seq`, and call `compute_causal_launch()` with exact bitstream parameters (`decode_prime_us = 40_000`, `dsp_group_delay_us = 0`, `max_air_flight_us`, `sendspin_buffer_us = DEFAULT_SENDSPIN_BUFFER_US.max(actual_preroll_us + 50_000)`, `max_uncompensated_hw_us = effective_bitstream_hw_delay_us`, `launch_margin_us = 40_000`).
    *   Keep `set_eq_bypass()` `0 µs` delay-invariant; reset `bitstream_failed_for_session` and cached track probe on `session.start` / `playback.load`; fence `calibration.*` with `session_busy` during active bitstream.
    *   Report `hdmi_output_mode` in `status()` and `room.state_changed`; report `bitstream_codec`, `volume_control`, `hdmi_route_reason`, `dsp_group_delay_us = 0`, and pipeline-trace `active_decode_chain` (`"{bitstream_codec} -> iec61937-spdif -> alsa-hdmi"`) in `status()`, `telemetry.session`, and `PlaybackReadyOkPayload`; call `visualizer_handle.publish_static("hdmi_bitstream")`; detect `fallback_active` edge transitions to broadcast `decoder.fallback` (`from_chain: "{bitstream_codec} -> iec61937-spdif -> alsa-hdmi"`, `to_chain: "{codec} -> {chain}({layout}) -> rust-dsp -> sendspin"`).
*   `spatialfin-avr/crates/avr-protocol/src/web_ui.html`
    *   Render `eld_monitor_name` and `supported_bitstream_codecs` pills (`AC-3`, `E-AC-3`, `TrueHD`, `DTS`, `DTS-HD`) from `GET /api/v1/outputs/local`, plus inputs for `bitstream_hw_delay_offset_us`, `bitstream_preroll_ms`, and `cec_device` on each local-output card (`POST /api/v1/outputs/local/pair`).
    *   Add a 3-way `HDMI Output Mode` selector (`Auto` / `LPCM Only` / `Prefer Bitstream`) posting `{ "hdmi_output_mode": ... }` to `POST /api/v1/room/controls`, bind `renderer_mode` / `bitstream_codec` / `volume_control` / `hdmi_route_reason` from `GET /api/v1/status`, adapt the volume widget (`Hardware Volume (Soundbar Remote)` label or CEC `- / + / Mute` buttons posting `{ "cec_step": ... }`), and render `"HDMI Bitstream — DSP & VU Bypassed"` in `?visualizer=true` mode.
*   `spatialfin-avr/docker-compose.yaml`
    *   Document optional commented-out `- "/dev/cec0:/dev/cec0"`, `"${SPATIALFIN_VIDEO_GID:-44}"` under `group_add`, `SPATIALFIN_AVR_CEC_DEVICE: "${SPATIALFIN_AVR_CEC_DEVICE:-}"`, and `SPATIALFIN_AVR_DISABLE_BITSTREAM_EDITS: "${SPATIALFIN_AVR_DISABLE_BITSTREAM_EDITS:-}"` (retaining `cap_drop: ALL` and `user: "1000:1000"`).

### Phase 4: SpatialFin Android Clients (Galaxy XR, Beam, Android TV) & WebXR

Surface bitstream badges, `software` / `cec` / `hardware_fixed` volume UX, loudness warning toast, and Room Settings `HDMI Output Mode` selection across all four SpatialFin clients.

#### Files to Modify (Phase 4)

*   `SpatialFin/fcast/src/main/java/dev/jdtech/jellyfin/cast/adapter/sendspinavr/SendspinAvrTransport.kt`
    *   Send `hdmiBitstreamAware = true` in `HelloRequestPayload`.
    *   Add optional `cecStep: String? = null` parameter on `SendspinAvrTransport.setVolume(sessionId, volume, muted, cecStep, timeoutMs)` (preserving direct payload return / `SendspinAvrRpcException` semantics).
*   *(Note: `SendspinAvrHttpClient.updateRoomControls()` already serializes `RoomControlsUpdateRequest` verbatim to `POST /api/v1/room/controls` and requires no code edits.)*
*   `SpatialFin/player/core/src/main/java/dev/jdtech/jellyfin/player/core/splitav/TheaterAudioTelemetry.kt` & `SplitAvTheaterBridge.kt`
    *   Add `bitstreamCodec: String? = null`, `volumeControl: String = "software"`, and `hdmiRouteReason: String? = null` to `TheaterAudioTelemetry` (with JSON round-trip).
    *   Add `hdmiOutputMode: String = "auto"` (JSON key `"hdmi_output_mode"`) to `TheaterSessionSnapshot` and `TheaterClientEvent.CecVolumeStep(val action: String)` (`TYPE_CEC_VOLUME_STEP = "cec_volume_step"`, JSON key `"action"`) to the IPC contract (`:fcast` ↔ `:player:core`).
    *   Extend `TheaterHudHelpers` in `SplitAvTheaterBridge.kt` with badge mappings for all 8 `bitstream_codec` values (`formatAtmosBadge()` → 7 display labels) and a shared `formatVolumeControlLabel()` helper reused by XR, Beam, and TV.
    *   *(Note: `SplitAvController.kt` and `PlaybackStatsCollector.kt` already forward events and `TheaterAudioTelemetry` verbatim and require no edits.)*
*   `SpatialFin/fcast/session-ui/src/main/java/dev/spatialfin/fcast/session/SendspinAvrSplitAvEngine.kt`, `CastSessionManager.kt`, `TheaterPairingDialog.kt`, & `FCastSessionUi.kt`
    *   Forward `hdmiOutputMode` (including propagating `RoomStateChanged.hdmiOutputMode` inside `handlePushEvent`), `bitstreamCodec`, `volumeControl`, and `hdmiRouteReason` into `TheaterSessionSnapshot`, and dispatch `TheaterClientEvent.CecVolumeStep` through `SendspinAvrTransport.setVolume(..., cecStep = ...)`.
    *   Track `previousRendererMode: String?` in `SendspinAvrSplitAvEngine.kt` (reset on `start()` / `stopInternal()`) to latch the one-shot HUD warning toast (`"Soundbar controls volume in Bitstream mode"`) only on the edge transition into `rendererMode == "hdmi_bitstream" && volumeControl == "hardware_fixed"` when `masterVolume < 0.70`.
    *   Add the 3-way `HDMI Output Mode` selector (`Auto` / `LPCM Only` / `Prefer Bitstream`) and detected ELD capability badges (`eldMonitorName`, `supportedBitstreamCodecs`) to `TheaterRoomManageDialog` in `TheaterPairingDialog.kt` (backed by `CastSessionManager` wrappers around `SendspinAvrHttpClient.getStatus()`, `discoverLocalOutputs()`, and `updateRoomControls()`).
    *   Gate `FCastMiniController`'s volume row in `FCastSessionUi.kt` on `volumeControl` (`hardware_fixed` label or `cec` stepped controls).
*   `SpatialFin/player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/PlayerControlPanel.kt`, `PlaybackStatsOverlay.kt`, `SpatialPlayerScreen.kt`, & `PlayerVoiceCapture.kt`
    *   Use `TheaterHudHelpers.formatAtmosBadge()` for bitstream badges; replace the `Vol X%` / `Muted` `TextButton` with a non-interactive `"Hardware Volume (Soundbar Remote)"` chip when `volumeControl == "hardware_fixed"` or stepped `- / + / Mute` `"HDMI-CEC Volume"` buttons (`CecVolumeStep`) when `volumeControl == "cec"`.
    *   Branch `SpatialPlayerScreen` `AdjustTheaterVolume` voice command on `volumeControl`: report `"Volume is controlled by your soundbar remote"` for `hardware_fixed` (updating `PlayerVoiceCapture.kt` `shouldSpeakVoiceFeedback` or calling `speakAssistantReply` directly when `assistantSpokenReplies` is on), emit `CecVolumeStep` for relative `cec` deltas, and return `"Use volume up or volume down in HDMI-CEC mode"` for absolute-percentage `cec` requests.
    *   Display `bitstreamCodec`, `volumeControl`, and `hdmiRouteReason` in `PlaybackStatsOverlay`.
*   `SpatialFin/player/beam/src/main/java/dev/jdtech/jellyfin/player/beam/BeamPlayerActivity.kt` & `SpatialFin/player/tv/src/main/java/dev/jdtech/jellyfin/player/tv/TvPlayerActivity.kt`
    *   Mirror the shared `TheaterHudHelpers` bitstream badge and `hardware_fixed` / `cec` replacement for the `Vol X%` / `Muted` button (D-pad-accessible on `TvPlayerActivity`).
    *   Update both `TvPlayerActivity.dispatchKeyEvent` and `BeamPlayerActivity.dispatchKeyEvent` (`KEYCODE_VOLUME_UP`, `KEYCODE_VOLUME_DOWN`, `KEYCODE_VOLUME_MUTE`): return `false` (passing through to TV/soundbar) with a brief toast when `volumeControl == "hardware_fixed"`, or dispatch `CecVolumeStep` when `volumeControl == "cec"`.
*   `SpatialFin/spatialfin-webxr/src/theater/TheaterAvrClient.ts` & `TheaterAvrUi.ts`
    *   Send `hdmi_bitstream_aware: true` on `hello`, track `hdmiOutputMode`, `bitstreamCodec`, `volumeControl`, and `hdmiRouteReason` in `TheaterAvrState`, and extend the existing `TheaterAvrClient.updateRoomControls(patch)` type with `hdmi_output_mode?: string; cec_step?: string;`.
    *   Add the 3-way `HDMI Output Mode` selector to the WebXR Theater settings panel, mirror badge mappings for all 8 `bitstream_codec` values, and swap the range slider for `"Hardware Volume (Soundbar Remote)"` or CEC `- / + / Mute` buttons when `renderer_mode == "hdmi_bitstream"`.
*   **Test Files to Update (Phase 4):**
    *   `SpatialFin/fcast/src/test/java/dev/jdtech/jellyfin/cast/adapter/sendspinavr/SendspinAvrTransportTest.kt`
    *   `SpatialFin/fcast/session-ui/src/test/java/dev/spatialfin/fcast/session/SplitAvEngineSendspinAvrTest.kt`
    *   `SpatialFin/player/core/src/test/java/dev/jdtech/jellyfin/player/core/splitav/SplitAvBridgeIpcTest.kt`
    *   `SpatialFin/spatialfin-webxr/test/theater-avr.test.mjs`

### Phase 5: Documentation & Website Synchronization

*   `SpatialFin/docs/designs/theater-audio-protocol-v1.md`: amend §6–§7 (`Canonical Enum Domains: renderer_mode: "hdmi_bitstream"`, `hello.hdmi_bitstream_aware`, live status and telemetry payloads) and document additive Spec 0 v1 fields (`hdmi_output_mode`, `cec_step`, `bitstream_codec`, `volume_control`, `hdmi_route_reason`, and ELD / per-output pairing fields).
*   `SpatialFin/site/pages/guides/theater-audio.html`: add a guide section covering direct HDMI IN wiring for Atmos/DTS:X soundbars, `Auto` / `LPCM Only` / `Prefer Bitstream` modes, active Room EQ priority, PipeWire/PulseAudio HDMI profile `Off` and headless KMS/DPMS `>= 720p60` guidance, and optional `/dev/cec0` + `video` GID `44` Docker mapping; verify with `node site/build.mjs && node site/verify.mjs`.
*   `SpatialFin/README.md`, `SpatialFin/GEMINI.md`, and `spatialfin-avr/README.md`: sync concise feature summaries and architectural entries.

### Verification Plan

#### 1. Automated Unit & Contract Tests (CI / Dev Host)

*   **`spatialfin-avr` (`cargo test --workspace` and `cargo test -p spatialfin-avr --features ffmpeg-native,alsa-native`):**
    *   `hdmi_eld` tests: CTA-861 binary ELD fixtures (`eld_ver == 2`, Nakamichi 7.1.4 with `8-ch LPCM + ac3 + eac3 + truehd + dts + dts-hd`, multi-SAD LPCM max aggregation, `2-ch` TV ARC ELD with `2-ch LPCM + ac3` only, invalid `eld_ver`, truncated/corrupt buffers).
    *   `hdmi_routing` tests: all 13 Decision Matrix rows (CUJ 1–5, `bitstream_failed_for_session` latch, 44.1 kHz gate, muted-room gate, `client_hdmi_bitstream_aware` gate, active non-flat EQ priority under `auto`, `eq_bypass = true` override, `!eld_valid` under `auto` vs `prefer_bitstream`, FFmpeg `"dca"`/`"dts"` profile `50 | 60 | 61 | 62` normalization vs `70` `DTS_EXPRESS`, hybrid room rejection).
    *   `bitstream` tests: IEC 61937-1 §6.2.1 Type 3 PAUSE burst `S16_LE` word layout (`0xF872, 0x4E1F, 0x0003, 0x0020` + 32-bit gap length, canonical `pause_burst_bytes`); `BitstreamDriftController` (`-30/+45 ms` hold band, `5 s` cooldown, `> 5 ms` uncertainty freeze, simulated 3-hour `40 ppm` drift within `-30/+45 ms`); `detect_stream_object_audio` (TrueHD 4-substream OAMD vs. 3-substream non-Atmos, E-AC-3 JOC `0x5838` EMDF vs. plain E-AC-3, DTS:X profile `61`/`62` + ExSS/MDA `0x47004A03` vs. plain `60` DTS-HD MA); and `Iec61937Packetizer` `spdif` muxer burst-size/syncword/`dtshd_rate = "768000"` tests (under `-p spatialfin-avr --features ffmpeg-native,alsa-native`).
    *   `hdmi_cec` tests: CEC frame encoding (`0x44`/`0x45` + `0x41`/`0x42`/`0x43`), `Playback`-only logical address selection (failing closed instead of `0x0F`), `10 Hz` rate limiting, and `HardwareFixed` fallback when `/dev/cec*` is absent.
    *   `multi_room` & `storage` tests: existing `avr_state.json` migration (missing `hdmi_output_mode` defaults to `"auto"`), `POST /api/v1/room/controls` persistence, `LocalOutputPairRequest` re-pair preservation, `0 µs` delay-invariant `room.set_eq_bypass`, `effective_bitstream_hw_delay_us` + 7-param `compute_causal_launch()` math, mid-stream `muted: true` fallback in `hardware_fixed`, and `decoder.fallback` broadcast on mocked ALSA open/write failure (`< 200 ms`).
*   **`SpatialFin` Android (`./gradlew :fcast:testDebugUnitTest :fcast:session-ui:testDebugUnitTest :player:core:testDebugUnitTest`):**
    *   `TheaterAudioSchemaContractTest`: verifies deserialization and validation of all 63 manifest fixtures (`51` valid, `4` forward-compat, `8` invalid).
    *   `SendspinAvrTransportTest` & `SplitAvEngineSendspinAvrTest`: verify `hdmi_bitstream_aware`, `cec_step`, `RoomStateChanged.hdmiOutputMode` propagation, `renderer_mode == "hdmi_bitstream"`, `volume_control == "hardware_fixed"` / `"cec"`, one-shot loudness warning toast, and backward compatibility when fields are absent.
    *   `SplitAvBridgeIpcTest`: round-trips `TheaterSessionSnapshot`, `TheaterHudHelpers` 8-value badge mapping, and `TheaterClientEvent.CecVolumeStep`.
*   **Cross-Repo Schema Mirror Parity:**
    *   `cmp schemas/theater-audio/v1/SHA256SUMS ../spatialfin-avr/schemas/theater-audio/v1/SHA256SUMS && (cd schemas/theater-audio/v1 && sha256sum -c SHA256SUMS) && (cd ../spatialfin-avr/schemas/theater-audio/v1 && sha256sum -c SHA256SUMS)`.
*   **`SpatialFin` WebXR & Docs (`cd spatialfin-webxr && npm test && npm run build`, `node site/build.mjs && node site/verify.mjs`):**
    *   `SpatialFin/spatialfin-webxr/test/theater-avr.test.mjs` (`hdmi_bitstream_aware`, `updateRoomControls` with `hdmi_output_mode`/`cec_step`, `volumeControl`, `bitstreamCodec` state updates), full TypeScript + Vite production build, plus static site build and link verification.

#### 2. Real-Hardware Validation (Nakamichi Shockwafe Pro 7.1.4 + Galaxy XR)

1.  **Build & Deploy Container:** Rebuild `spatialfin-avr` Docker image (`docker compose up -d --build`) with `--features ffmpeg-native,alsa-native` and `/dev/snd:/dev/snd` (plus optional `/dev/cec0` + `video` GID `44` if a CEC adapter is attached).
2.  **ELD Discovery Check:** Connect the Nakamichi Shockwafe Pro 7.1.4 HDMI IN to the host PC HDMI output; confirm `GET /api/v1/outputs/local` lists `eld_monitor_name`, `eld_max_lpcm_channels: 8`, and `supported_bitstream_codecs` containing `eac3`, `truehd`, and `dts-hd`.
3.  **Hardware Lock-Retention Calibration:** Verify on the Nakamichi soundbar whether IEC 61937-1 Type 3 PAUSE (`Pd = 0x0020`) bursts and E-AC-3/TrueHD sync-boundary drops hold codec lock without mute blanking; calibrate `bitstream_hw_delay_offset_us` and `bitstream_preroll_ms` via `web_ui.html`, and add any codec that triggers mute blanking to `SPATIALFIN_AVR_DISABLE_BITSTREAM_EDITS`.
4.  **CUJ 1 (Atmos Bitstream):** Play a `TrueHD Atmos` and an `E-AC-3 JOC Atmos` movie from Galaxy XR; verify the soundbar front display indicates **Dolby Atmos**, Galaxy XR HUD shows `Atmos Bitstream` + `Hardware Volume (Soundbar Remote)` (or `HDMI-CEC Volume` if `/dev/cec0` is mapped), and `T_play` lip-sync error stays within `±15 ms`.
5.  **CUJ 2 (Same-Session Track Switch to LPCM):** Switch audio track mid-movie to a plain `5.1 AC-3` or `2.0` commentary track; verify `spatialfin-avr` transitions back to 24-bit/48 kHz LPCM DSP without hangs or static, software volume re-enables, telemetry reports the active LPCM `renderer_mode` (`"bed"` / `"dts_height_upmix"`), and the HUD badge updates to the LPCM output mode.
6.  **CUJ 3 (ELD Gating & Runtime Fallback):** (a) Route through a `2-ch` ARC port and confirm pre-launch ELD gating selects LPCM DSP (`hdmi_route_reason: "sink_eld_unsupported"`) with uninterrupted audio and the Web UI ARC hint; (b) inject a simulated ALSA `PrepareMode` open error (confirm zero audible glitch fallback) and a mid-stream write error (confirm `< 200 ms` AVR-side LPCM fallback), each emitting a `decoder.fallback` event.
7.  **CUJ 4 & CUJ 5 (Hybrid Safety & Policy Overrides):** Add a Sendspin speaker to the room and confirm LPCM DSP is enforced; remove it, set `hdmi_output_mode = "pcm_only"` via SpatialFin `TheaterRoomManageDialog`, restart the container, and confirm `pcm_only` persists; verify `room.set_eq_bypass` stays `0 µs` delay-invariant during playback and mid-stream `muted: true` in `hardware_fixed` immediately mutes via LPCM fallback.
8.  **Long-Duration Drift Check:** Run a `>= 2-hour` TrueHD Atmos soak session on Galaxy XR (complementing the 3-hour simulated `40 ppm` test in Verification Plan §1). Confirm hardware-anchored telemetry `drift_us` stays within `-30 ms / +45 ms` with zero `playback.resync_required` stalls when discrete edits are active, or stays bounded by the `±80 ms` `playback.resync_required` ceiling when discrete edits are gated off for long major-sync strides or sink lock limits.
