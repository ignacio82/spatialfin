# SpatialFin AVR Reliability, Unified Delay Accounting, and In-Player Auto-Sync

*   **Author:** Ignacio
*   **Status:** Proposed
*   **Date:** 2026-12-12

---

## Overview

SpatialFin supports Split A/V Theater Audio, where an Android playback client—phones and tablets (`Beam` player flavor), Galaxy XR headsets, or Android TV—renders video locally while `spatialfin-avr` (a Linux/Rust audio host) fetches, decodes or packetizes, and plays the matching audio track through a room's HDMI soundbar, AVR, or Sendspin network speakers (wired/wireless speaker endpoints using `spatialfin-avr`'s Sendspin WebSocket or Noise TCP transport).

This three-phase design resolves two recurring playback failures and adds in-player automatic lip-sync alignment across `spatialfin-avr` and SpatialFin's Android clients:

1.  **Phase 1 — Reliability, Failure Propagation, and Bounded Auto-Recovery:** Stops silent audio cutouts by absorbing transient ingest, decode, and ALSA errors inside a demuxed audio buffer, pausing video on sustained audio loss, automatically reconnecting within a bounded 15-second window, and presenting persistent Retry and Switch to Local Audio controls across Beam, XR, and Android TV.
2.  **Phase 2 — Unified Launch Delay Accounting, Safe Persistence, and Split-A/V Sync UI:** Unifies baseline timing math between HDMI LPCM and HDMI Bitstream playback, prevents silent `avr_state.json` overwrites via atomic `.bak` auto-recovery, persists room hardware delays per output mode and codec family on `spatialfin-avr` (separate from per-device video display latency), and connects the in-player Sync dialog to Theater Audio.
3.  **Phase 3 — Tone-Free In-Player Auto-Sync:** Adds a one-tap in-player Auto-Sync control that aligns live playback—including TrueHD Atmos, E-AC-3 JOC Atmos, and DTS:X in HDMI Bitstream mode—without test tones or mode switching, keeping microphone audio inside local volatile RAM on the playback device and persisting measured hardware delays for future playback.

---

## The Problem

Two recurring playback defects affect Android Split A/V clients (Beam phones/tablets, Galaxy XR, and Android TV) paired with an HDMI soundbar or AVR through `spatialfin-avr`:

1.  **Audio cuts out silently while video continues playing, leaving local audio fallback (fold-back) as the only recovery path.**
    *   On `spatialfin-avr`, synchronous `256 KiB` HTTP Range reads execute directly on the real-time audio worker thread (`spatialfin-dsp-rt`) with zero retry logic, triggering TCP resets whenever reverse-proxy `keepalive_requests` limits are exceeded on high-bitrate 4K remuxes. When an HTTP read, FFmpeg decode, or ALSA write fails, `spatialfin-dsp-rt` logs a warning and exits without notifying the room supervisor (or ALSA drops blocks while emitting unconditional 200 ms healthy heartbeats reporting zero underruns and zero delay error). `VideoDriftController` extrapolates audio position indefinitely past the last emitted sample, so telemetry continues reporting `state = "playing"` and `drift_us ≈ 0`.
    *   On Android, failed WebSocket `clock.ping` checks are logged and ignored without closing half-open sockets. When a disconnect or session release does arrive, video either keeps playing silently or leaves `active = true`, which hides the error banner on Beam and XR (and Android TV renders no banner at all). No player exposes a Retry button, and folding back to local device audio clears stored session config and leaves local audio unmuted without a reversible path to re-disable ExoPlayer audio—making local audio the viewer's only option.
2.  **HDMI Bitstream / object-based tracks start out of sync from frame zero while LPCM tracks play in sync, and viewers have no in-player sync controls.**
    *   `spatialfin-avr` routes standard audio tracks over HDMI LPCM and object-based tracks (TrueHD Atmos, E-AC-3 JOC, DTS:X) over HDMI Bitstream passthrough. In the current launch math, LPCM adds `fixed_hw_delay_us` to both DAC start and video launch timestamps so the term cancels out (and warm ALSA starts advance playback by up to ~100 ms without reporting `snd_pcm_delay`), whereas HDMI Bitstream subtracts hardware delay (yet defaults `bitstream_hw_delay_offset_us` to `0`, stamps 24-unit TrueHD MAT bursts ~19 ms late, and omits backward-seek pre-roll alignment).
    *   Room Settings chirp calibration (`lip_sync_chirp`) emits only LPCM chirps, which switch soundbars out of Dolby/DTS bitstream mode and cannot measure bitstream decoder latency. Meanwhile, the in-player Sync dialog adjusts only inactive local ExoPlayer audio delay, giving viewers no way to inspect, fine-tune, or automatically align Theater Audio during playback.

---

## Goals

### Phase 1 — Reliability, Failure Propagation, and Bounded Auto-Recovery
*   **Bounded stall detection and fault propagation:** Detect ingest, decode, HTTP truncation, critical front-speaker loss, and ALSA LPCM/bitstream failures on `spatialfin-avr` within 1.5 seconds of stalled hardware progress and propagate structured health/fault events to connected clients.
*   **Transient fault recovery without video pause:** Absorb brief network resets within a 4-second demuxed compressed-audio queue without audible gap, and recover isolated corrupt audio packets and transient ALSA XRUNs automatically without pausing video or latching session-wide bitstream downgrade (`bitstream_failed_for_session`).
*   **Bounded automatic recovery on sustained loss:** Pause video immediately when AVR audio headroom empties or the control WebSocket drops (detecting half-open sockets within 5 seconds), serialize server in-place recovery (`<= 4.5 s`) before client reconnect attempts within a single 15-second total budget using up-to-date session config (preserving audio track switches and episode transitions), and resume automatically via a fresh `T_play` barrier (a two-step handshake where video holds on a target keyframe while `spatialfin-avr` schedules a shared future playout timestamp `T_play`).
*   **Cross-form-factor recovery controls:** Display persistent, non-overlapping status and action controls (**Retry Now** / **Retry [Room Name]** and **Switch to [Device] Audio**) across Beam phones/tablets, XR (suppressing automatic passthrough opacity reset to `1.0f` and paused-state mascot animations during recovery), and Android TV (D-pad focusable), with symmetric local audio muting so Retry restores Theater Audio even after folding back to local playback.

### Phase 2 — Unified Launch Delay Accounting, Safe Persistence, and Split-A/V Sync UI
*   **Single closed-loop timing law:** Ensure LPCM (cold start, warm start, and mid-stream fallback) and HDMI Bitstream obey one causal launch equation (`t_play_avr_us - t_dac_0 == dsp_group_delay_us + effective_hw_delay_us + max_air_flight_us`), include `dsp_group_delay_us` and measured ALSA `snd_pcm_delay` in local ALSA LPCM drift feedback, fix TrueHD MAT burst PTS and seek pre-roll offsets, unify the hardware delay ceiling at 500 ms, and size `VideoDriftController`'s ring to retain at least 20 seconds at peak DTS-HD burst rates.
*   **Preserve pairing data on upgrades and prevent silent overwrite on corruption:** Rotate an atomic verified `avr_state.json.bak` for automatic recovery on corrupt primary files, rename corrupt primaries without regenerating `server_id`, and store learned hardware delays keyed by `"{output_id}|{mode}|{codec_family}"` (tagged with HDMI ELD `monitor_name`) outside `RoomProfileResponse` so legacy clients and Web UI saves cannot overwrite them.
*   **Orthogonal device vs. room delay ownership:** Keep room audio hardware delays on `spatialfin-avr` and device video presentation lag (`clientDisplayOffsetUs`) locally on each Android client so calibrating one device does not degrade sync on another device in the same room.
*   **Split-A/V-aware manual Sync dialog:** Route the existing Sync dialog on Beam, XR, and Android TV to adjust active Theater Audio offset via a debounced warm resync barrier (exempt from the fault resync-cap), with explicit directional copy, Save, Reset Learned Delays, and per-device Display Offset controls.

### Phase 3 — Tone-Free In-Player Auto-Sync
*   **Live bitstream-safe alignment without test tones:** Align live playback—including TrueHD Atmos, E-AC-3 JOC, and DTS:X—without leaving HDMI Bitstream mode, without interrupting playback with test chirps, and without opening a second Jellyfin HTTP stream.
*   **Zero-network microphone privacy:** Keep all microphone recordings in volatile RAM only on the Android playback device (never written to disk, never sent over LAN or Binder IPC) by pulling a compact `~64–96 KiB` 8 kHz mono reference window from `spatialfin-avr` and correlating on-device.
*   **Target accuracy and false-lock rejection:** Achieve within `±10 ms` on synthetic dialogue/action test suites with noise and reverberation (and within `±25–35 ms` end-to-end on real hardware, well inside ITU-R BT.1359 `±45 ms`), reject quiet/ambiguous scenes or invalid timestamps without altering saved delays, skip unnecessary resync barriers inside a `±10 ms` deadband, provide one-tap Undo, and disable Auto-Sync up front on Android TV boxes lacking a built-in non-Bluetooth microphone.

### Cross-Phase Compatibility and Observability
*   **Strict `PROTOCOL_VERSION = 1` backward compatibility:** Gate all new server capabilities behind additive `HelloOkPayload.capabilities` flags so mixed-version Android, `spatialfin-avr`, and `spatialfin-webxr` clients fall back to legacy v1 behavior without disconnecting.
*   **Actionable diagnostics:** Surface active delay budgets (with provenance), ingest/ALSA recovery counters, and numeric-only Auto-Sync correlation metrics (zero audio samples) in `/api/v1/status`, `spatialfin-avr` structured logs, and Android Stats for Nerds (preserved after fold-back until player exit).

---

## Non-Goals

*   Rewriting `spatialfin-avr`'s core DSP engine, room EQ filters, crossover network, or TrueHD/E-AC-3 VBAP spatial renderers.
*   Measuring optical TV or projector panel glass latency via camera or photodiode sensors (`clientDisplayOffsetUs` remains per-device configuration and manual visual adjustment).
*   Supporting acoustic Auto-Sync through Bluetooth remote push-to-talk microphones on Android TV (variable uncompensated Bluetooth SCO latency corrupts acoustic measurements).
*   Writing microphone audio to persistent or temporary storage, transmitting microphone audio outside the device, or adding WebXR Auto-Sync UI (WebXR wire compatibility with additive v1 events is preserved, while WebXR UI work is out of scope).
*   Porting legacy FCast `LearnedCodecCorrectionTracker` heuristics (used by the older FCast transport, which shares the `:fcast` Gradle module with `SendspinAvr`) onto `spatialfin-avr`.

---

## Resolved Design Decisions

*   **Existing room migration on LPCM timing fix:** Preserve existing `fixed_hw_delay_us` values when fixing LPCM causal launch math, because Room Settings `lip_sync_chirp` preview and HDMI Bitstream already use that physical definition. Expose delay provenance and a Reset Learned Delays action for rooms previously tuned manually around the old LPCM cancellation bug.
*   **Android microphone input HAL bias:** Prefer `MediaRecorder.AudioSource.UNPROCESSED` (minimal ADC delay), enforce multi-read `AudioTimestamp(TIMEBASE_BOOTTIME)` monotonicity verification, log `mic_source` and `routed_device_type` in diagnostics, and rely on Phase 2's manual fine-tune + Save rather than hardcoding OEM-specific HAL guesses.

---

## Critical User Journeys (CUJs)

### CUJ 1: Transient Network, Decode, or ALSA Fault Recovers Without Pausing Video (Phase 1)
*   **Given:** A Beam tablet/phone, XR headset, or Android TV is playing a 4K movie with TrueHD Atmos over HDMI Bitstream (or 5.1 LPCM) on `spatialfin-avr`.
*   **When:** Jellyfin's reverse proxy resets a keep-alive TCP connection during an HTTP Range read, an isolated corrupt audio packet arrives, or ALSA encounters a brief recoverable XRUN.
*   **Then:** Transient HTTP retries absorbed within the 4-second demuxed audio buffer complete without audible gap; isolated corrupt packet drops and recoverable ALSA XRUNs resume automatically without pausing video or latching `bitstream_failed_for_session = true`, while incrementing recovery counters in `/api/v1/status`.

### CUJ 2: Sustained Audio Outage Pauses Video and Auto-Recovers Within 15 Seconds (Phase 1)
*   **Given:** Active Split A/V playback on Beam, Galaxy XR, or Android TV.
*   **When:** `spatialfin-avr`'s demuxed audio buffer empties after transient retries, ALSA HDMI output stalls for `> 1.5 s` past `t_dac_0`, or Wi-Fi drops the control WebSocket (detected within `<= 5 s`).
*   **Then:** The player immediately pauses video at the current playback position, displays a persistent non-overlapping status banner (*"Reconnecting to [Room Name] audio…"* with immediate **Retry Now** and **Switch to [Device] Audio** actions), suppresses XR automatic passthrough opacity reset and paused-state mascot animations during recovery, waits for server in-place recovery (`<= 4.5 s`) before running client reconnect attempts within a single 15-second total budget using updated session config (preserving track switches and episode transitions), and resumes synchronized playback automatically via a fresh `T_play` barrier on recovery (unless the viewer had already paused playback before the outage).

### CUJ 3: Unrecoverable Outage Surfaces Retry and Local Audio Fallback (Phase 1)
*   **Given:** Auto-recovery exhausts its 15-second budget, or `spatialfin-avr` reports a non-retryable fault (such as `401`/`403`, `taken_over`, or unplugged HDMI output).
*   **When:** Automatic recovery stops.
*   **Then:** Video stays paused (never automatically routing audio to local device speakers) with an always-visible, D-pad-focusable prompt offering **Retry [Room Name]** and **Switch to [Device] Audio**. Selecting **Switch to [Device] Audio** restores local volume and re-enables ExoPlayer audio, dismisses the outage banner, and keeps the Room Switcher available so the user can return to Theater Audio later. Selecting **Retry [Room Name]** (from the prompt or the Room Switcher after fold-back) re-mutes and disables local ExoPlayer audio symmetrically, reconnects at the current video position, and resumes Theater Audio.

### CUJ 4: Mixed LPCM and HDMI Bitstream Library Starts Aligned From Frame Zero (Phase 2)
*   **Given:** A living room with calibrated LPCM and HDMI Bitstream codec delays stored on `spatialfin-avr`, watched from both a Beam tablet and a Galaxy XR headset (each holding its own device-local `clientDisplayOffsetUs`).
*   **When:** The viewer plays a 5.1 AAC movie (routed via LPCM, cold or warm start), seeks mid-movie, and then plays a TrueHD Atmos or E-AC-3 JOC movie (routed via HDMI Bitstream).
*   **Then:** Both movies launch in lip-sync using the unified causal timing law and measured `snd_pcm_delay` feedback, without the ~100 ms warm-start ALSA advance, TrueHD MAT ~19 ms PTS lag, or bitstream seek-preroll offset, and neither device's display latency affects the other.

### CUJ 5: Manual In-Player A/V Fine-Tuning Across Beam, XR, and Android TV (Phase 2)
*   **Given:** Active Split A/V playback on any Android form factor (including a mic-less Android TV box).
*   **When:** The viewer opens the in-player Sync dialog and taps directional audio sync step buttons (or adjusts per-device Display Offset).
*   **Then:** Rapid taps coalesce via a 350 ms trailing debounce and apply to the active Theater Audio session (not inactive local ExoPlayer audio) via a warm resync barrier exempt from the fault resync-cap fold-back limit, displaying explicit directional feedback (*"Audio moved 50 ms earlier"*) with **Save for [Room] ([Format])** and **Reset Learned Delays** actions.

### CUJ 6: One-Tap Tone-Free In-Player Auto-Sync During Bitstream Playback (Phase 3)
*   **Given:** Active Split A/V playback of a TrueHD Atmos, E-AC-3 JOC, DTS:X, or LPCM video on a Beam device or XR headset with a built-in non-Bluetooth microphone and a Phase 3-capable `spatialfin-avr` (room unmuted and audible).
*   **When:** The viewer taps **Auto-Sync** during dialogue or action.
*   **Then:** If needed, the app displays a 1-sentence local-only privacy notice before requesting `RECORD_AUDIO` (setting XR's permission-prompt grace flag so the system dialog does not tear down the XR player session), suspends local voice-assistant capture, arms `spatialfin-avr`'s reference tap alongside a fresh 5-sample clock burst, waits `~1.0 s` total (avoiding touch-input noise while filling wire lookback and TrueHD major-sync priming), records `4.5 s` of `CLOCK_BOOTTIME`-stamped room audio in volatile RAM, verifies local signal activity before fetching a `~64–96 KiB` 8 kHz mono reference window from `spatialfin-avr` without leaving HDMI Bitstream mode or playing test tones, runs two-stage spectral-flux envelope + GCC-PHAT correlation locally, and zeroes both buffers immediately. If all acceptance gates pass and measured error exceeds the `±10 ms` deadband, the player persists the learned hardware delay for `(output_id, mode, codec_family)` tagged with HDMI ELD `monitor_name`, applies a warm resync barrier, and shows *"Audio aligned · Saved for [Room] (TrueHD Bitstream)"* with a temporary **Undo** action.

### CUJ 7: Safe Rejection on Quiet Scenes, Muted Rooms, and Unsupported Android TV Microphones (Phase 3)
*   **Given:** Auto-Sync is invoked during a silent/ambient scene, while the room is muted, across a seek/pause discontinuity, or on an Android TV box lacking a built-in non-Bluetooth microphone.
*   **When:** Pre-checks or correlation confidence gates fail, or a transport discontinuity occurs mid-capture.
*   **Then:** No delay is modified or saved. Muted rooms and quiet/noisy captures reject locally with explicit retry guidance (*"Audio was too quiet to lock onto — retry during dialogue or action"*), and Android TV boxes without a supported built-in microphone disable the Auto-Sync control up front while displaying guidance to use Phase 2's manual Sync controls.

---

## Technical Plan (Architecture)

### System Component Ownership and Process Boundaries

State ownership is partitioned across four boundaries so recovery state, timing math, authentication, and microphone access stay isolated and avoid duplication across form factors:

```mermaid
flowchart LR
    subgraph AVR["spatialfin-avr (Rust Host)"]
        Ingest["Background Demux Worker (4 s Compressed Audio Queue)"]
        Pipeline["spatialfin-dsp-rt + Armed AutoSyncReferenceTap"]
        Alsa["LocalAlsaHandle (HwProgress + snd_pcm_delay)"]
        Timing["timing.rs (Unified Launch + VideoDriftController)"]
        Storage["AvrStorage (Atomic .bak + learned_hw_delays)"]
        Room["RoomBackend + Watchdog + HTTP/WS API"]
        Ingest --> Pipeline --> Alsa
        Pipeline --> Timing
        Alsa --> Timing
        Pipeline -.->|"PipelineHealthState"| Room
        Alsa -.->|"HwProgress"| Room
        Room --> Storage
    end

    subgraph MainProc["SpatialFin :main (:fcast / :fcast:session-ui)"]
        Transport["SendspinAvrTransport (WS + Dead-Ping Watchdog + TLS Pin)"]
        Recovery["SplitAvRecoveryPolicy + SendspinAvrSplitAvEngine"]
        HttpClient["SendspinAvrHttpClient (Sync Reset + 8 kHz Reference)"]
        Bridge["SplitAvTheaterBridge (In-Proc or Messenger IPC)"]
        Transport <--> Recovery
        HttpClient <--> Recovery
        Recovery <--> Bridge
        HttpClient -.->|"<=128 KiB 8 kHz Ref"| Bridge
    end

    subgraph PlayerProc["Player Process (:main on Beam/TV, :xrplayer on XR)"]
        Adapter["PlayerSplitAvAdapter (Symmetric setAudioMuted)"]
        Hud["Persistent Recovery Banner + Split-A/V Sync Dialog"]
        AutoSync["LiveAutoSyncController + CalibrationCapture + Correlator (Local RAM)"]
    end

    Room <-->|"TLS /ws/v1/control (v=1 additive)"| Transport
    Room <-->|"TLS HTTPS /api/v1/room/sync-delays & /api/v1/sessions/{session_id}/sync-reference"| HttpClient
    Bridge <--> Adapter
    Bridge --> Hud
    Bridge <-->|"Bounded ByteArray Ref / Compact JSON Result"| AutoSync
```

*   **`spatialfin-avr`:** Sole authority for HTTP ingest/demux, decode/packetize health, ALSA hardware progress, canonical launch and drift timing algebra, persisted per-output/mode/codec hardware delays, and armed on-demand 8 kHz mono reference extraction.
*   **`:fcast` / `:fcast:session-ui` (`:main` process):** Sole authority for Bearer auth, TLS SPKI pinning, WebSocket control transport, dead-socket detection, recovery policy (`SplitAvRecoveryPolicy`), preserved `recoverableConfig`, device-local `theaterClientDisplayOffsetMs` persistence, and authenticated HTTP requests.
*   **`:player:core` (`splitav`):** Shared cross-process contracts (`TheaterSessionSnapshot`, `TheaterSessionPhase`, `TheaterAutoSyncState`, `TheaterClientEvent`), symmetric `PlayerSplitAvAdapter` audio mute (with Activity callbacks for `:player:local` view-model state), promoted `CalibrationCapture` volatile-RAM capture utility (with Activity callback for `:core` voice suspension), and `LiveAutoSyncCorrelator` + `LiveAutoSyncController`.
*   **`:player:{beam,xr,tv}`:** Thin Activity/UI hosts for `RECORD_AUDIO` permission prompts, `:core` `VoiceCaptureSuspensionRegistry` hooks (suspending local voice assistants during capture), `:player:local` `viewModel.splitAvAudioDisabled` hooks, form-factor recovery banner and Sync dialog UI, and hardware key/D-pad arbitration.

---

### Phase 1: Reliability, Failure Propagation, and Bounded Auto-Recovery

#### 1.1 Background Demuxed-Audio Ingest and Fault Classification (`spatialfin-avr`)
*   **Single background ingest/demux worker (`ingest.rs`):** Replace synchronous `256 KiB` Range reads on `spatialfin-dsp-rt` with one background ingest/demux worker running `av_read_frame` (reusing the main Tokio runtime handle instead of creating a runtime per launch) that immediately discards non-selected video/subtitle streams and pushes `4 s` (`~2–3 MiB` even at peak TrueHD Atmos) of demuxed `RawCompressedPacket`s into a single bounded channel fenced by `barrier_seq` (the monotonic barrier counter incremented on every seek, pause, track switch, or resync).
*   **Adaptive Range sizing and strict validation:**
    *   Use `64 KiB` reads during container probe (`avformat_open_input`) and seeks (`av_seek_frame`) before ramping to `1 MiB` sequential chunks (cutting sequential Range GET volume by `4x` compared to `256 KiB` and avoiding reverse-proxy `keepalive_requests` resets without inflating probe latency).
    *   Reject `200 OK` on non-zero `Range` offsets (`offset > 0` requires `206 Partial Content` with matching `Content-Range`).
    *   Treat `Ok(0)` while `pos < content_length` as a transient truncation error rather than `AVERROR_EOF`.
    *   Retry transient network faults (TCP reset, timeout, 5xx) up to 3 attempts (`150 ms`, `400 ms`, `800 ms` backoff; `4 s` per-request timeout; total in-place retry cap `<= 4.5 s`) with immediate cancellation when `barrier_seq` advances. Classify `401`/`403`/`404`/SSRF rejections as non-retryable faults (`retryable = false`).
    *   Record classified faults and retry counts directly into shared `Arc<PipelineHealthTracker>` before `AVIOContext` returns `AVERROR`, so error provenance is never lost across FFmpeg's `i32` return boundary.
    *   In `FfmpegAudioDecoder`, drop up to 5 consecutive `AVERROR_INVALIDDATA` corrupt packets and resync on the next independent/major-sync frame instead of terminating playback.
    *   **Bitstream fallback latch boundary:** Latch `bitstream_failed_for_session = true` (forcing LPCM for the rest of the session) **only** on deterministic ALSA format/capability rejection (`EINVAL`/`ENOTSUP` during `prepare_mode`), never on transient HTTP/decode I/O errors or recoverable ALSA XRUNs.

#### 1.2 ALSA Proof-of-Progress Liveness and Pipeline Health Reporting (`spatialfin-avr`)
*   **Hardware progress counters (`local_alsa.rs`):** Replace unconditional 200 ms `(underruns=0, delay_err=0)` heartbeats with measured hardware progress (`frames_committed_to_hw`, `last_hw_commit_us`, `xrun_count`, `pcm_healthy`). Report `online = false` when `ActivePcm::Closed` has queued frames or `pcm_healthy == false`. Loop partial LPCM `writei` calls (matching Bitstream). On persistent LPCM open/write errors (`EIO`, `ENODEV`, or `>= 3` XRUNs within `5 s`), close and reopen the ALSA PCM handle up to 3 attempts (`100 ms`, `300 ms`, `600 ms` backoff) before marking the output faulted. Return `prepare_mode` errors to the caller instead of discarding them, and ensure bitstream `"stopped"` returns `BitstreamExit::Stopped` without triggering spurious LPCM fallback.
*   **Generation-fenced `PipelineHealthTracker` (`runtime.rs`, `multi_room.rs`):** Attach an `Arc<PipelineHealthTracker>` (fenced by `pipeline_epoch`—incremented on every pipeline spawn—and `barrier_seq`) to every `spatialfin-dsp-rt` thread. Every open, decode, or EOF exit updates `PipelineHealthTracker` (`Starting | Streaming | Recovering(stage) | Stalled(stage) | Failed(stage, code, retryable) | CleanEof`) and counters (`http_retries`, `decode_skips`, `alsa_xruns`, `alsa_reopens`).
*   **Watchdog staleness and speaker liveness (`multi_room.rs`, `dsp.rs`):**
    *   Bound `VideoDriftController::audio_heard_pts_us` extrapolation to `<= 1_500_000 µs` past the last recorded point.
    *   In `run_watchdog_tick`, inspect `PipelineHealthTracker`, worker thread exit, ALSA progress staleness (`> 1.5 s`, fenced strictly to `state == "playing" && now_avr_us > t_dac_0 + 1_500_000` so pauses and `T_play` barrier holds never trigger false stalls), `VideoDriftController` staleness, and `critical_front_roles_online()` (verifying that required front speaker roles `FL`/`FR`/`FC`/`MONO`/`STEREO_L`/`STEREO_R` remain online in multi-speaker rooms and the local HDMI sink remains healthy in single-sink rooms).
    *   Emit additive WS push events (gated by `HelloOkPayload.capabilities["pipeline_health_events"] = true`) **only** when audio headroom empties or hardware stalls (never during cushioned retries that succeed silently):
        *   `playback.audio_interrupted { barrier_seq, stage, code, retryable, recovering, recovery_budget_ms }`
        *   `playback.audio_recovered { barrier_seq, stage, elapsed_ms }`
    *   On unrecoverable failure or expired server recovery budget, emit `session.released { reason, retryable }`. Non-retryable `reason` values are `taken_over`, `user_stopped`, `auth_revoked`, `hdmi_unplugged`, `codec_unsupported`, and `fatal_decode_error`. Avoid re-triggering Music Assistant zone handoff (pausing/resuming an optional Music Assistant music player sharing the room) or tearing down healthy ALSA handles during fast in-session recovery.

#### 1.3 Dead-Socket Watchdog, Recovery FSM, and Symmetric Split A/V (`SpatialFin`)
*   **Dead-socket detection (`SendspinAvrTransport.kt`):** Run steady `clock.ping` at `1 s` intervals with `1.5 s` per-ping timeout; after 3 consecutive failures (`~4.5 s`), close the socket and emit `SendspinAvrPushEvent.Disconnected`. Check `socket.send()` boolean return values on `sendHeartbeat` and `sendVideoTiming` so write failures feed directly into disconnect handling.
*   **Serialized recovery FSM (`SplitAvRecoveryPolicy.kt`, `SendspinAvrSplitAvEngine.kt`):** Consolidate public UI state into a 6-state `TheaterSessionPhase` enum serialized on `TheaterSessionSnapshot` (deriving legacy `active = phase in {CONNECTING, PLAYING, RECOVERING}` and mapping directly onto `SplitAvController.State`), keeping server-wait vs. client-reconnect internal to `SplitAvRecoveryPolicy`:

```mermaid
stateDiagram-v2
    [*] --> IDLE
    IDLE --> CONNECTING : Start session
    CONNECTING --> PLAYING : T_play barrier ready
    CONNECTING --> RECOVERY_PROMPT : Fatal / timeout
    PLAYING --> RECOVERING : audio_interrupted / WS Disconnected / retryable SessionReleased
    RECOVERING --> PLAYING : audio_recovered or reconnect + T_play barrier
    RECOVERING --> RECOVERY_PROMPT : 15 s budget exhausted / non-retryable fault
    RECOVERING --> FOLDED_BACK_LOCAL : Switch to Device Audio
    RECOVERY_PROMPT --> CONNECTING : Retry Room
    RECOVERY_PROMPT --> FOLDED_BACK_LOCAL : Switch to Device Audio
    FOLDED_BACK_LOCAL --> CONNECTING : Retry Room (Room Switcher)
    PLAYING --> FOLDED_BACK_LOCAL : Switch to Device Audio
    PLAYING --> IDLE : USER_EXIT
    RECOVERING --> IDLE : USER_EXIT
    RECOVERY_PROMPT --> IDLE : USER_EXIT
    FOLDED_BACK_LOCAL --> IDLE : USER_EXIT
```

*   **Time-partitioned recovery ownership and `PauseOwnership`:**
    *   *Server lease first:* While WS is open and `playback.audio_interrupted.recovering == true`, the engine pauses video, enters `RECOVERING`, and waits up to `recovery_budget_ms + 500 ms` (`<= 5 s`) without firing client reconnects.
    *   *Client reconnect second:* If server recovery fails/expires, `session.released { retryable: true }` arrives, or WS drops, the engine runs reconnect attempts at cumulative elapsed timestamps **`T+1 s`, `T+3 s`, `T+6 s`, `T+10 s`** (`3 s` per-attempt connect/ready timeout, hard total wall-clock cap **`15_000 ms`** from initial outage start). Reconnect reuses `sessionId` and live `master.currentPositionMs()`, setting `forceTakeover = true` **only** for same-owner reconnects (never after `reason == "taken_over"`, which transitions immediately to `RECOVERY_PROMPT`).
    *   *Explicit `PauseOwnership` (`NONE`, `USER_PAUSED`, `SYSTEM_HOLD_BARRIER`, `SYSTEM_HOLD_RECOVERY`):* While in `RECOVERING`, Play/Pause remote inputs are ignored (or routed to immediate Retry Now), preventing silent video playback. If `PauseOwnership == USER_PAUSED` prior to the outage, recovery restores the AVR connection in paused state without auto-resuming video.
    *   *Preserved `recoverableConfig`:* Store `recoverableConfig` separately from `activeTransport`, updating `streamUrl`, `audioStreamIndex`, `mediaSourceId`, `sourceCodec`, and `jellyfinToken` on every `performAudioTrackSwitch` and `performMediaItemTransition`. Clear and release `recoverableConfig` only on `USER_EXIT` / `shutdown()`.
*   **Symmetric local audio mute and `:xrplayer` bridge:** Make existing `SplitAvVideoMaster.setAudioMuted(muted: Boolean)` over existing `MSG_SET_AUDIO_MUTED = 10` symmetric: `muted = true` saves `player.volume`, sets `volume = 0f`, disables `C.TRACK_TYPE_AUDIO`, invokes Activity callback `onSplitAvAudioDisabledChanged(true)` (setting `viewModel.splitAvAudioDisabled = true`), and sets `_splitAvActive = true`; `muted = false` restores `savedVolume`, re-enables `C.TRACK_TYPE_AUDIO`, invokes `onSplitAvAudioDisabledChanged(false)`, and sets `_splitAvActive = false`. Keep `SplitAvBridgeService` accepting `:xrplayer` `MSG_REGISTER` while `SplitAvController` reports a recoverable Theater session. Bypass Android TV's first-frame audio gate (which pauses playback waiting for local audio track start and runs a 15 s anti-hang timer) while Split A/V is active, re-engaging it only after fold-back.
*   **Cross-form-factor recovery surface (`Beam`, `XR`, `TV`):**
    *   Mount the recovery banner/card outside auto-hiding playback chrome (`controlsVisible` on Beam, `isLocked` on XR), driven by `TheaterSessionPhase` (never `!active`).
    *   Use phase-specific action labels: **Retry Now** + **Switch to [Tablet/Phone/Headset/TV] Audio** during `RECOVERING`; **Retry [Room Name]** + **Switch to [Tablet/Phone/Headset/TV] Audio** during `RECOVERY_PROMPT`. Once in `FOLDED_BACK_LOCAL`, dismiss the error banner and keep **Retry [Room Name]** accessible via the Room Switcher.
    *   Stack the Beam banner above the Theater Room bar without overlap, add a status badge on Beam's USB-C external-display Presentation, and use `smallestScreenWidthDp >= 600` so tablets display `"Tablet"` instead of `"Phone"`.
    *   On XR, suppress automatic passthrough opacity reset (`1.0f`) and paused-state mascot animations while `phase == RECOVERING`, and update `XrPlayerActivity` hardware volume keys to honor `volumeControl` (`software` vs `cec` vs `hardware_fixed`) and `KEYCODE_VOLUME_MUTE` (matching Beam and TV).
    *   Render a D-pad-focusable recovery banner/modal on Android TV, suppress AVR volume-key forwarding during `RECOVERING`/`RECOVERY_PROMPT`, and retain the last Theater telemetry block in `PlaybackStatsCollector` after fold-back until player exit.

#### 1.4 Server Fault Stage/Code to UI Message Dictionary

| Server `stage` / `code` | Retryable | User-Facing Message |
| :--- | :--- | :--- |
| `ingest` / `http_timeout`, `http_reset`, `http_5xx`, `http_truncated` | `true` | `"Connection to media server interrupted — reconnecting to [Room]…"` |
| `ingest` / `http_auth`, `http_not_found`, `ssrf_rejected` | `false` | `"Media stream unavailable for [Room]. Switch to [Device] Audio or retry."` |
| `decode` / `decode_error`, `codec_unsupported` | `false` | `"[Room] could not decode this audio track. Switch to [Device] Audio."` |
| `alsa` / `alsa_xrun`, `alsa_io`, `alsa_stalled` | `true` | `"HDMI audio output stalled on [Room] — reconnecting…"` |
| `alsa` / `hdmi_unplugged`, `alsa_open_failed` | `false` | `"HDMI output unavailable on [Room]. Check soundbar power or switch to [Device] Audio."` |
| `speaker` / `critical_speaker_offline` | `true` | `"Front speaker offline in [Room] — waiting to reconnect…"` |
| `session` / `taken_over` | `false` | `"[Room] is now playing from another device."` |
| `transport` / `ws_disconnected` | `true` | `"Lost connection to [Room] — reconnecting…"` |

---

### Phase 2: Unified Launch Delay Accounting, Safe Persistence, and Split-A/V Sync UI

#### 2.1 Single Canonical Timing Law (`spatialfin-avr` & `SpatialFin`)
Consolidate launch and drift timing into a pure Rust module (`timing.rs`) used identically by LPCM, HDMI Bitstream, mid-stream Bitstream->LPCM fallback, and `local_alsa.rs`:

```text
Server (spatialfin-avr):
  t_dac_0       = now_avr_us + decode_prime_us + max(sendspin_buffer_us, actual_preroll_us + 50_000) + launch_margin_us
  t_play_avr_us = t_dac_0 + dsp_group_delay_us + effective_hw_delay_us + max_air_flight_us

Client (Android video master):
  t_play_client_us = t_play_avr_us - theta_us - client_display_offset_us
  where theta_us maps client CLOCK_BOOTTIME to AVR CLOCK_BOOTTIME: t_avr_us = t_boot_us + theta_us
```

*   **Fixed launch constants:** `decode_prime_us = 40_000 µs` for LPCM (`0 µs` for Bitstream; `now_avr_us` sampled after demux/first-frame prime completes), `sendspin_buffer_us = 600_000 µs` (`DEFAULT_SENDSPIN_BUFFER_US`, the downstream audio buffering lead), `launch_margin_us = 40_000 µs` (control-plane scheduling slack), `actual_preroll_us = 300_000 µs` for cold Bitstream (`80_000 µs` when `LocalAlsaHandle::prepare_mode` reports `was_warm == true` for an identical open `AlsaBitstreamConfig`, `0 µs` for LPCM).
*   **Physical symmetry:** Both LPCM and HDMI Bitstream schedule sample/burst 0 onto the DAC at `t_dac_0` (`dsp_group_delay_us = 0` for Bitstream). Acoustic arrival at the Main Listening Position (MLP) equals `t_dac_0 + dsp_group_delay_us + effective_hw_delay_us + max_air_flight_us == t_play_avr_us`, eliminating LPCM's `fixed_hw_delay_us` cancellation bug and mid-stream fallback omission.
*   **TrueHD MAT burst PTS fix:** Record the **first** packet's `pts_us` when accumulating a 24-unit TrueHD MAT burst inside `Iec61937Packetizer` instead of stamping with the last packet's `pts_us` (eliminating ~19 ms bias).
*   **Bitstream seek pre-roll alignment:** After trimming backward-seek packets to the TrueHD major-sync or independent E-AC-3 boundary, shift `next_play_at_us` by `delta = first_pkt.pts_us - params.start_pts_us`. If `delta < 0` would pull burst 0 earlier than `t_dac_0`, drop leading complete access units/major-sync groups or clamp burst 0 to `t_dac_0` and advance `t_play_avr_us` accordingly so burst 0 never underflows `t_dac_0`.
*   **LPCM local ALSA phase accuracy and drift feedback:** On warm LPCM starts, compute exact silence/dither padding frames from `pcm.delay()` so sample 0 reaches the wire at `play_at_us` identically to cold starts (if `play_at_us` has already passed the current ring tail, emit immediately and trim excess lead frames). Pass `Some(self.shared_drift.clone())` into `PrepareMode(Lpcm)` and feed **`now_anchor_us + snd_delay_us + dsp_group_delay_us + effective_hw_delay_us + max_air_flight_us`** into `VideoDriftController` so launch and steady-state LPCM drift share the exact same acoustic MLP reference.
*   **Unified delay ceiling and drift ring:** Unify all `fixed_hw_delay_us` / `effective_hw_delay_us` clamps to `0..=500_000 µs`. Expand `VideoDriftController::ring` to `2_048` entries (`>= 21 s` at 94 bursts/s DTS-HD), add an inverse lookup `expected_mlp_avr_us_for_pts(pts_us) -> Option<i64>` for Phase 3, and increment an atomic `drift_edit_epoch: AtomicU64` on every discrete bitstream drift edit.

#### 2.2 Atomic Backup Storage and Additive Per-Codec Delay Schema (`spatialfin-avr`)
*   **Atomic `.bak` auto-recovery (`storage.rs`):** On every valid `save_state`, rotate the previously verified `avr_state.json` to `avr_state.json.bak` and write the new state via `atomic_write_0600` (`tmp -> sync_all -> rename`). On startup, if `avr_state.json` fails JSON parsing, atomically **rename** (not copy) it to `avr_state.json.corrupt.<unix_ts>`, automatically load `avr_state.json.bak` (restoring it to `avr_state.json`), and surface a degraded-storage warning in `/api/v1/status` and logs. Fail closed (`Err(...)`, no duplicate corrupt files created on restarts) only if both primary and `.bak` fail validation.
*   **Dedicated delay map outside `RoomProfileResponse` (`storage.rs`, `avr-protocol`):**

```rust
// Added to PersistedRoomRecord (outside RoomProfileResponse so legacy PUT /api/v1/room/profile cannot overwrite it)
#[serde(default)]
pub learned_hw_delays: BTreeMap<String, LearnedHardwareDelay>, // capped at 64 entries per room

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LearnedHardwareDelay {
    pub delay_us: i64,                    // clamped 0..=500_000
    pub eld_monitor_name: Option<String>, // CTA-861 HDMI ELD monitor identity
    pub source: String,                   // "auto_sync" | "manual" | "chirp"
    pub confidence: Option<f64>,
    pub updated_at_ms: i64,
}
```

*   **Canonical key format:** `"{output_id}|{mode}|{codec_family}"`, where `output_id` is the local ALSA output `client_id` (or `"room"` for multi-speaker Sendspin/Noise LPCM rooms, preserving relative inter-speaker `hw_align_us` and `room_geom_delay_us`—per-speaker alignment delays compensating DAC differences and speaker-to-MLP distance), `mode` is `"lpcm"` or `"hdmi_bitstream"`, and `codec_family` is `"lpcm"`, `"truehd"`, `"eac3"`, `"ac3"`, `"dts-hd"`, or `"dts"`.
*   **Two-step resolution at `playback.ready`:**
    1. Exact `"{output_id}|{mode}|{codec_family}"` entry whose `eld_monitor_name` matches the active sink ELD (or is `None`).
    2. Legacy scalar fallback (`fixed_hw_delay_us`, plus `bitstream_hw_delay_offset_us` in Bitstream mode) **only** if active ELD matches the last-known sink ELD (or no ELD is present); if an HDMI sink swap caused an ELD mismatch, fall back to safe default `0 µs` instead of applying the previous soundbar's delay.
*   **Minimal legacy projection and rollback caveat:** Drop bitstream scalar mirroring into `bitstream_hw_delay_offset_us` (preventing negative-offset signedness issues and cross-codec coupling). Mirror only single-output ALSA LPCM writes into `fixed_hw_delay_us` when ELD matches. Note: if `spatialfin-avr` is rolled back to an older binary that subsequently saves `avr_state.json`, unknown `learned_hw_delays` entries will be stripped on save while `fixed_hw_delay_us` survives.
*   **Minimalist additive API (gated by `HelloOkPayload.capabilities["per_codec_delays"] = true`):**
    *   Readback: include `learned_hw_delays` and active `delay_budget_us` + `hw_delay_source` in `GET /api/v1/status` (`AvrStatusResponse`), `PlaybackReadyOkPayload`, and `TelemetrySessionPayload` (no redundant `GET` or `PUT /api/v1/room/sync-delays` routes).
    *   Live mutation + save: WS RPC `room.set_sync_delay { delay_us: i64, persist: bool, source: String, confidence?: f64 }` -> `rpc.ok { applied_delay_us, delay_key, persisted }` (requires active session owner; validates `delay_us in 0..=500_000` and map size `<= 64`).
    *   Reset: `DELETE /api/v1/room/sync-delays?room_id=...&key=...` (authenticated Bearer or `static-admin`; optional `key` deletes a single entry for Undo or clears all entries for the room when omitted, returning `200 OK { deleted_count }`).

#### 2.3 Split-A/V-Aware Manual Sync Dialog and Per-Device Display Offset (`SpatialFin`)
*   **Orthogonal `clientDisplayOffsetUs` via `:main`:** Persist `theaterClientDisplayOffsetMs` (`-300..+300 ms`, default `0 ms`) in `AppPreferences` exclusively from `:main` (never directly from `:xrplayer`, where `AppPreferences.setValueInternal()` throws `IllegalStateException` in debug builds). Route edits from all players via `TheaterClientEvent.SetClientDisplayOffset(offsetMs)` and mirror the active value in `TheaterSessionSnapshot.clientDisplayOffsetMs`.
*   **Responsive Split-A/V Sync dialog (`Beam`, `XR`, `TV`):**
    *   Update `SyncOffsetDialogContent` from fixed `XrGlassSheet(width = 560.dp)` to `widthIn(max = 560.dp)` + `fillMaxWidth(0.94f)` + `verticalScroll` so portrait phones do not clip.
    *   When Theater Audio is active, replace inactive local ExoPlayer Audio Delay controls with: (a) active format and delay provenance readout (`"TrueHD Bitstream · 145 ms (Learned)"`), (b) directional step buttons (`±25 ms` / `±100 ms`: *"Audio earlier"* adds `+delta_us` to `effective_hw_delay_us`; *"Audio later"* subtracts), (c) **Save for [Room] ([Format])** (`persist = true`; unsaved nudges preview with `persist = false` and retain for the current session until Save/Reset), (d) **Reset Learned Delays**, (e) secondary **Device Display Offset** stepper (`±10 ms` / `±50 ms`, device-local), and (f) Phase 3 **Auto-Sync**.
    *   Apply a `350 ms` trailing debounce on rapid step taps (flushing on Save/dismiss, cancelling on Reset) before issuing `room.set_sync_delay` and a warm-handle resync barrier (`reason = "sync_calibration"`, exempt from `MAX_RESYNCS_BEFORE_FOLD_BACK` and `VideoDriftController`'s 3-in-30s resync cap).

---

### Phase 3: Tone-Free In-Player Live Auto-Sync

#### 3.1 Armed On-Demand Reference Tap and Compact HTTP Endpoint (`spatialfin-avr`)
*   **Armed on-demand ring (`auto_sync_ref.rs`, `runtime.rs`):** Gate tapping behind `tap_armed_until_us: AtomicI64` armed via WS RPC `room.arm_sync_reference { duration_ms?: u32 }` (default `15_000 ms` TTL; `0 bytes` RAM and zero packet cloning or downsampling during normal playback).
    *   *HDMI Bitstream mode (armed):* Snapshot immutable `AVCodecParameters` at stream open. While armed, buffer up to `24 MiB` (`~8–10 s` even at 18–24.5 Mbps TrueHD Atmos / DTS-HD MA) of `(pts_us, barrier_seq, RawCompressedPacket)`. Resolve decoded `AVFrame.pts -> t_wire_avr_us` off-RT via `VideoDriftController::expected_mlp_avr_us_for_pts(pts_us)` minus `(applied_hw_delay_us + max_air_flight_us)`.
    *   *LPCM mode (armed):* Push raw post-DSP `48 kHz` mono `i16` samples (`~672 KiB` for `7 s`) tagged with actual DAC wire time **`t_dac_avr_us`** (without adding `dsp_group_delay_us`, which is already baked into the post-DSP waveform). Resample to `8 kHz` mono `i16` off-RT on `spawn_blocking` using existing `rubato`.
*   **Authenticated HTTP endpoint (`POST /api/v1/sessions/{session_id}/sync-reference`, gated by `HelloOkPayload.capabilities["live_auto_sync"] = true`):**
    *   Authorization: Bearer token must match `ActiveCinemaSession.owner_client_id` (`403 sync_not_owner` otherwise, including non-owner `static-admin`); rate-limited to 1 in-flight request per room (`429 sync_busy`); requires armed tap (`409 sync_not_armed`).
    *   Request JSON: `{ window_start_avr_us: i64, window_end_avr_us: i64, barrier_seq: u64 }` (span `2.0–6.0 s`, else `400 invalid_sync_window`).
    *   Verifies active `session_id`, `barrier_seq`, and unchanged `drift_edit_epoch` across the window (`409 sync_discontinuity` if seek/pause/track-switch/discrete-edit intervened).
    *   Runs FFmpeg decode (from an `is_major_sync` / independent frame `~400 ms` before `window_start_avr_us`) + mono downmix + `rubato` `8 kHz` resampling on `tokio::task::spawn_blocking` with a `5 s` wall-clock timeout (`504 sync_decode_timeout`), disarms and clears the tap ring immediately after snapshotting, and returns `200 OK` (`application/octet-stream`, `8 kHz` mono little-endian `i16`, `~64–96 KiB`) with headers: `X-Ref-Start-Avr-Us`, `X-Ref-Sample-Rate-Hz`, `X-Barrier-Seq`, `X-Drift-Edit-Epoch`, `X-Applied-Hw-Delay-Us`, `X-Air-Flight-Us`, `X-Output-Mode`, `X-Codec-Family`. Zero disk I/O.

#### 3.2 Device-Side Capture, Clock Verification, and Two-Stage Correlation (`SpatialFin`)

```mermaid
flowchart TD
    Tap["User taps Auto-Sync"] --> PreCheck["1. Pre-Checks: Room unmuted + AudioManager built-in non-BT mic + RECORD_AUDIO rationale (XR setPermissionPromptPending)"]
    PreCheck --> Arm["2. :main sends room.arm_sync_reference + runBurstSync(5) -> trimmed RTT uncertainty <= 5 ms (MSG_AUTO_SYNC_PREPARED on XR)"]
    Arm --> Capture["3. Wait ~1.0 s total arm/settle lead -> suspend VoiceCaptureSuspensionRegistry -> capture 4.5 s 48 kHz mono in local RAM (UNPROCESSED -> MIC, setPreferredDevice BUILTIN_MIC, multi-read TIMEBASE_BOOTTIME)"]
    Capture --> LocalGate["4. Local Gate (a): verify mic RMS, flux activity & <0.5% clipping BEFORE network fetch"]
    LocalGate --> Fetch["5. :main fetches POST /api/v1/sessions/{session_id}/sync-reference with wire lookback [t_mic_start - 550 ms, t_mic_end + 50 ms] -> bounded <=128 KiB ByteArray (MSG_AUTO_SYNC_REFERENCE on XR)"]
    Fetch --> Correlate["6. Local Kotlin Correlator: Stage 1 spectral-flux envelope (±500 ms) -> Stage 2 GCC-PHAT (±15 ms) -> Gates (a)-(d) -> zero & discard both buffers"]
    Correlate --> Apply["7. |measured_lag_us| <= 10_000 µs -> deadband; else room.set_sync_delay(persist=true) + warm resync barrier + Undo (restores priorEntry or DELETE)"]
```

*   **Exact correlation math and sign convention:**
    *   `t_mic_start_avr_us = capture_start_boot_us + theta_us`.
    *   The correlator searches lag `peak_lag_us` aligning mic sample `m(t)` to reference sample `r(t - peak_lag_us)`, yielding acoustic arrival `t_mic_arrival_avr_us = t_mic_start_avr_us + peak_lag_us` corresponding to reference wire emission `t_ref_start_avr_us`.
    *   Expected acoustic arrival at the Main Listening Position (MLP) is `t_expected_mlp_avr_us = t_ref_start_avr_us + applied_hw_delay_us + air_flight_us`.
    *   Residual error is `measured_lag_us = t_mic_arrival_avr_us - t_expected_mlp_avr_us`. Positive `measured_lag_us` means sound arrived late at the seat; increase hardware delay (`new_hw_delay_us = applied_hw_delay_us + measured_lag_us`) so `spatialfin-avr` emits audio earlier by `measured_lag_us`.
*   **Concrete DSP parameters and rejection gates (`LiveAutoSyncCorrelator` & `CalibrationCapture`):**

| Parameter / Gate | Concrete Value / Rule | Failure `reject_reason` |
| :--- | :--- | :--- |
| Pre-permission mic check | `AudioManager.getDevices(GET_DEVICES_INPUTS)` must include `TYPE_BUILTIN_MIC` or non-BT `TYPE_USB_DEVICE` (exclude `TYPE_BLUETOOTH_SCO`, `TYPE_BLE_HEADSET`); pre-check room `!muted && volume > 0.05` | `unsupported_mic` / `room_muted` |
| Capture & timestamping | `48 kHz` mono `PCM_16BIT` -> decimated via anti-alias FIR to `8 kHz` LE `i16`; `setPreferredDevice(TYPE_BUILTIN_MIC)` + post-start `routedDevice` check; `>= 3` mid/late `AudioTimestamp(TIMEBASE_BOOTTIME)` reads with `<= 2 ms` monotonic drift | `bt_mic_rejected` / `invalid_timestamp` |
| Clock sync burst | Fresh 5-sample `clock.ping` burst; drop single worst RTT outlier when `>= 5` samples; require `clock_uncertainty_us <= 5_000 µs` | `high_clock_uncertainty` |
| Stage 1 (Coarse `±500 ms`) | `8 kHz` `256`-sample Hann STFT, `40`-sample (`5 ms`) hop, `250–3500 Hz` log-energy spectral-flux onset envelope | `low_confidence` |
| Stage 2 (Fine `±15 ms`) | `4096`-point FFT band-limited (`250–3500 Hz`) GCC-PHAT (`eps = 1e-6`) with parabolic sub-sample interpolation | `low_confidence` |
| Gate (a) Signal activity & clip | `ref_rms_dbfs >= -42 dBFS`, `mic_rms_dbfs >= -52 dBFS`, active flux frames `>= 25%`, clipped samples (`>= 0.99` FS) `< 0.5%` | `low_signal` / `clipped_audio` |
| Gate (b) Peak sharpness (PSR) | `PSR = (peak - median) / MAD >= 8.0` and `peak / second_peak >= 1.8` (excluding `±10 ms` mainlobe) | `periodic_ambiguity` / `low_confidence` |
| Gate (c) Sub-window consensus | Two overlapping `2.5 s` sub-windows (`[0.0..2.5 s]`, `[2.0..4.5 s]`) each pass `PSR >= 6.0` and agree within `<= 10 ms` | `low_confidence` |
| Gate (d) Physical bounds & fence | `|measured_lag_us| <= 500_000 µs`, resulting `new_hw_delay_us in 0..=500_000 µs`, `t_mic_arrival_avr_us >= t_ref_start_avr_us`, unchanged `(session_id, barrier_seq, drift_edit_epoch)` | `out_of_range` / `sync_discontinuity` |

*   **Undo semantics:** Retain `priorEntry: LearnedHardwareDelay?`, `priorAppliedDelayUs`, and `delayKey` in `SendspinAvrSplitAvEngine` (invalidated after 30 s, on manual sync edit, or on codec/track/room switch). Tapping **Undo** restores `priorEntry` via `room.set_sync_delay` if non-null, or deletes the newly created entry via `DELETE /api/v1/room/sync-delays?key=...` + reapplies `priorAppliedDelayUs` if `priorEntry == null`, followed by a warm resync barrier.

---

### Cross-Phase Observability and Wire Compatibility

*   **Additive `PROTOCOL_VERSION = 1` contract:** `HelloOkPayload.capabilities` (`BTreeMap<String, Value>` in Rust, `AvrCapabilities` in Kotlin) advertises `pipeline_health_events`, `per_codec_delays`, and `live_auto_sync` (all defaulting to `false` on older servers). Register new error codes (`sync_not_owner`, `sync_busy`, `sync_discontinuity`, `sync_not_armed`, `invalid_sync_window`, `sync_decode_timeout`) in `TheaterAudioProtocol.ERROR_CODES`.
*   **Structured logs and diagnostics:** Attach `tracing::info_span!` (`room_id`, `session_id`, `barrier_seq`, `pipeline_epoch`) across `spatialfin-avr` worker threads. Expose a bounded 32-event room fault/recovery ring and full active `delay_budget_us` breakdown with provenance (`default | chirp | auto_sync | manual`) in `/api/v1/status` and Android Stats for Nerds (retained after fold-back until player exit).
*   **Zero-audio Auto-Sync telemetry:** Emit a single numeric-only `auto_sync.result` record (`sync_attempt_id`, `output_mode`, `codec_family`, `mic_source`, `routed_device_type`, `clock_uncertainty_us`, `ref_rms_dbfs`, `mic_rms_dbfs`, `psr`, `subwindow_spread_us`, `measured_lag_us`, `applied_delay_us`, `accepted`, `reject_reason`) with zero raw audio samples.

---

## Alternatives Considered

### Alternative A: Correlate Microphone Audio Against Locally Decoded ExoPlayer Audio
*   **Pros:** Runs entirely on the Android playback device without adding any reference tap or HTTP endpoint to `spatialfin-avr`.
*   **Cons:** In Split A/V mode, ExoPlayer mutes and disables `C.TRACK_TYPE_AUDIO`. Many Android devices cannot decode TrueHD Atmos or DTS-HD locally, and even when local decoding works, ExoPlayer produces a different downmix and dynamic-range curve than `spatialfin-avr` or an HDMI soundbar.
*   **Reason for Rejection:** Fails on HDMI Bitstream formats (TrueHD Atmos, E-AC-3 JOC, DTS:X) that exhibit initial sync errors.

### Alternative B: Run the Existing LPCM Chirp Calibrator (`TheaterLipSyncCalibrator`) Mid-Movie
*   **Pros:** Reuses existing 5-chirp synthesis and `ChirpDetector` code with high SNR even in quiet scenes.
*   **Cons:** Playing LPCM chirps over HDMI switches soundbars and AVRs out of Dolby/DTS bitstream mode into LPCM mode, measuring only LPCM latency rather than the soundbar's bitstream decoder delay, and interrupts playback with audible sweeps.
*   **Reason for Rejection:** Cannot measure HDMI Bitstream decoder latency, which causes format-dependent lip-sync divergence.

### Alternative C: Upload Raw 48 kHz Microphone PCM Over `/ws/v1/control` or Reuse `http.rs` Multipart Sweep Upload
*   **Pros:** Reuses an existing WebSocket connection or calibration HTTP upload route without defining a new endpoint.
*   **Cons:** A 4-second 48 kHz 16-bit mono capture is `375 KiB` raw (`~500 KiB` Base64 JSON), exceeding `MAX_WS_FRAME_BYTES = 256 KiB`, forcing WebSocket close `1009`, and head-of-line blocking `clock.ping` and `session.heartbeat`. Reusing the sweep upload writes files to `storage.temp_dir()` on disk (violating zero-disk-write privacy) and rejects active bitstream sessions with `409 session_busy`.
*   **Reason for Rejection:** Terminates live playback sessions over WebSocket and violates zero-disk-write microphone privacy on the legacy sweep route.

### Alternative D: Open a Second Concurrent Jellyfin HTTP Range FFmpeg Stream During Auto-Sync
*   **Pros:** Avoids maintaining an armed compressed-packet ring tap inside `run_bitstream_loop`.
*   **Cons:** Seeking an interleaved 4K MKV remux bursts 45–75 MiB of discarded HEVC video over the LAN concurrently with ExoPlayer and live audio ingest—triggering the LAN-contention dropouts Phase 1 mitigates—fails on non-seekable streams, and misses discrete bitstream drift edits.
*   **Reason for Rejection:** Creates severe LAN bandwidth contention during active playback and timeline skew relative to actually emitted HDMI bursts.

### Alternative E: Upload Downsampled 16 kHz Microphone PCM to `spatialfin-avr` for Server-Side Correlation
*   **Pros:** Keeps FFmpeg reference decoding and GCC-PHAT correlation co-located in Rust on `spatialfin-avr`.
*   **Cons:** Transmits live room microphone audio across the LAN and across XR's `:xrplayer` -> `:main` Binder IPC boundary, and places FFT correlation load on low-power Linux/ARM AVR hosts.
*   **Reason for Rejection:** Pulling a `~64–96 KiB` 8 kHz mono reference to Android keeps microphone audio inside local volatile RAM on the playback device with zero network or cross-process microphone transmission.

### Alternative F: Skip Live Movie-Audio Auto-Sync (Manual In-Player Offset Plus Pre-Encoded Static Bitstream Chirps)
*   **Pros:** Eliminates live correlation DSP, quiet-scene rejections, and microphone capture plumbing during playback.
*   **Cons:** Standard FFmpeg cannot encode TrueHD Atmos or DTS:X chirp assets, leaving object-based bitstream formats without automated calibration and forcing viewers to estimate lip-sync manually whenever a new soundbar or format is out of sync.
*   **Reason for Rejection:** Retaining tone-free live movie-audio correlation in Phase 3 (sequenced after Phase 2's manual offset + Save) automates all bitstream formats on mic-equipped devices while keeping manual controls for mic-less Android TV boxes and display panel lag.

### Alternative G: Persist Only Two Hardware Delay Values (`lpcm` and One Shared `bitstream` Scalar)
*   **Pros:** Reuses existing `fixed_hw_delay_us` and `bitstream_hw_delay_offset_us` scalars with no new persistence map.
*   **Cons:** Soundbars can exhibit 30–100 ms latency differences across TrueHD MAT Atmos, E-AC-3 JOC Atmos, and DTS:X pipelines; a single bitstream scalar leaves mixed libraries out of sync when switching formats.
*   **Reason for Rejection:** An additive per-output/mode/codec map on `PersistedRoomRecord` (tagged with HDMI ELD `monitor_name`, with ELD-checked fallback) prevents mixed-library drift while keeping the UI minimal.

### Alternative H: Deliver All Three Phases in One Monolithic Change
*   **Pros:** Single rollout across both repositories.
*   **Cons:** Mixes urgent silent-cutout fixes with timing-math refactors, storage schema changes, and live correlation DSP; if Phase 2 timing math reveals residual hardware quirks, Phase 3 Auto-Sync would calibrate around incorrect launch timing calculations.
*   **Reason for Rejection:** Phased delivery (Phase 1 -> Phase 2 -> Phase 3) ships cutout reliability first, verifies unified timing math before Auto-Sync calibrates against it, and keeps each change independently testable.

---

## Non-Functional Requirements

### Security and Privacy
*   **Zero-network, zero-disk microphone handling:** Microphone PCM remains in volatile RAM only inside the foreground Android player process (`:main` on Beam/TV, `:xrplayer` on XR), is zeroed and released in `finally` immediately after local correlation completes or fails, and is never logged, written to disk, or transmitted over LAN or Binder IPC.
*   **Session-owner authorization on reference endpoint:** `POST /api/v1/sessions/{session_id}/sync-reference` enforces Bearer token auth matching `ActiveCinemaSession.owner_client_id`, caps concurrency at one in-flight request per room, and caps decode time at `5 s`.
*   **Secret hygiene on preserved reconnect config:** `recoverableConfig.jellyfinToken` is cleared on player exit (`USER_EXIT` / `onDestroy`), and server logs use `RedactedSecret`.
*   **SSRF pinning preserved:** Background demuxed-audio ingest retains `resolve_and_pin_url`, zero redirects, and LAN-only/pinned-host guards.

### Performance and Resource Budgets
*   **Real-time audio thread isolation:** `spatialfin-dsp-rt` performs zero blocking HTTP reads, zero container demuxing, zero reference FFmpeg decoding, and zero LPCM resampling (all offloaded to background ingest or `tokio::task::spawn_blocking`).
*   **Bounded memory overhead per active room:** Background demuxed audio queue uses `~2–3 MiB` (`4 s`); `AutoSyncReferenceTap` uses `0 bytes` steady-state and at most `24 MiB` (bitstream) or `~672 KiB` (LPCM) during the `<= 15 s` armed Auto-Sync window.
*   **LAN and Binder efficiency:** Auto-Sync fetches `~64–96 KiB` over authenticated HTTP (`<10 ms` on LAN) and passes it to `:xrplayer` as a strictly capped `<= 128 KiB` `ByteArray` in `MSG_AUTO_SYNC_REFERENCE` (avoiding Binder's 1 MiB transaction limit without `SharedMemory` FD cleanup overhead). Device-side two-stage correlation targets `<150 ms` on mid-range Android SoCs.
*   **Recovery timing bounds:** Half-open WebSocket detection completes within `<= 5 s`; server hardware-stall detection completes within `<= 1.5 s`; server in-place recovery is capped at `<= 4.5 s`; total automatic recovery is bounded to `15 s` before holding paused in `RECOVERY_PROMPT`.

### Rollout, Backward Compatibility, and Rollback
*   **Strict `PROTOCOL_VERSION = 1` additive compatibility:** All new WebSocket events, RPCs, HTTP routes, and telemetry fields use `#[serde(default)]` / `ignoreUnknownKeys` and are gated behind `HelloOkPayload.capabilities` flags (`pipeline_health_events`, `per_codec_delays`, `live_auto_sync`).
*   **Mixed-version fallback:**
    *   New SpatialFin APK + older `spatialfin-avr` (`capabilities = false`): client-side dead-ping detection, pause-and-reconnect, and persistent Retry/Local banners still operate; Auto-Sync is disabled with an *"Update spatialfin-avr"* hint.
    *   Older SpatialFin APK or `spatialfin-webxr` + upgraded `spatialfin-avr`: unknown WS event types and extra JSON fields are ignored without disconnecting; `PUT /api/v1/room/profile` never overwrites `learned_hw_delays`.
*   **Rollback of `avr_state.json`:** `schema_version` stays compatible with older binaries, atomic `.bak` rotation prevents silent overwrites, and single-output LPCM writes mirror into `fixed_hw_delay_us`. Caveat: if an older binary saves `avr_state.json` after rollback, unknown `learned_hw_delays` entries are dropped on save while `fixed_hw_delay_us` is preserved.

---

## Risks & Mitigations

| Risk / Limit | Impact | Mitigation |
| :--- | :--- | :--- |
| Spatialized soundbar DSP / Atmos virtualization alters waveform phase relative to FFmpeg's core downmix | Elevated GCC-PHAT rejection rate on certain soundbar sound modes | Stage 1 phase-invariant spectral-flux envelope narrows search to `±15 ms`; strict PSR + split-half consensus reject uncertain locks rather than saving bad delays; Phase 2 manual offset + Save remains available; `auto_sync.result` telemetry reveals real-world PSR distribution. |
| Android OEM `AudioTimestamp` / non-`UNPROCESSED` HAL latency (`10–30 ms`) | Residual static bias on devices without `UNPROCESSED` mic support | Prefer `UNPROCESSED`, enforce `setPreferredDevice(TYPE_BUILTIN_MIC)` + `>= 3` monotonic `TIMEBASE_BOOTTIME` reads (`<= 2 ms` drift), keep end-to-end target calibrated to `±25–35 ms`, and provide Phase 2 manual fine-tune + Save. |
| Corrupt `avr_state.json` on headless Linux/Docker AVR host | Service crash-loop or wiped device pairings | Atomic `avr_state.json.bak` rotation + rename (not copy) of corrupt primary restores service automatically without SSH; fail closed only if both primary and `.bak` are corrupt. |
| Multi-client room takeover racing with 15 s auto-reconnect | Reconnect takeover ping-pong between two household devices | Enumerate `taken_over` as non-retryable in `session.released`; never send `forceTakeover = true` after `taken_over`, transitioning directly to `RECOVERY_PROMPT`. |
| High Wi-Fi jitter spikes pushing `clock_uncertainty_us > 5 ms` | Auto-Sync blocked during temporary Wi-Fi congestion | Trimmed-percentile RTT spread drops single beacon outliers; fresh 5-sample burst precedes capture; fail fast with `high_clock_uncertainty` guidance rather than corrupting saved delays. |
| Low-power ARM SBC CPU load during 6 s TrueHD/DTS-HD reference decode | Brief CPU spike or request pile-up during Auto-Sync | Offload decode to `tokio::task::spawn_blocking`, enforce 1 in-flight request per room (`429 sync_busy`), cap decode wall time at `5 s` (`504 sync_decode_timeout`), and gate local RMS/activity before issuing `/sync-reference`. |

---

## Future Improvements

*   **Companion-device Auto-Sync for Android TV:** Allow a paired phone or tablet running SpatialFin Remote Control to capture room audio on behalf of an active Android TV Split A/V session and apply the learned hardware delay to the shared room.
*   **Automated visual display-latency probe (`clientDisplayOffsetUs`):** Optional optical flash-plus-camera measurement on phones/tablets for estimating external HDMI TV/projector video pipeline lag separately from `spatialfin-avr` audio delay.
*   **WebXR recovery banner and Sync controls:** Bring Phase 1 recovery banners and Phase 2 manual offset controls to `spatialfin-webxr` using the same additive v1 capabilities.

---

## Detailed Implementation Plan

### Target Files to Create/Modify

Files are grouped by rollout phase (`Phase 1` -> `Phase 2` -> `Phase 3` -> `Cross-Phase Documentation`). Each phase must compile, pass its full test matrix (including its phase-specific golden schema fixtures), and ship independently.

---

#### Phase 1 — Reliability, Failure Propagation, and Bounded Auto-Recovery

##### `spatialfin-avr` (`/home/ignacio/spatialfin-avr`)

1.  **`bins/spatialfin-avr/src/ingest.rs`** (Modify)
    *   **Type / Scope:** Rust background HTTP ingest and FFmpeg demux/decode module.
    *   **Proposed Changes:** Replace synchronous `256 KiB` Range reads on `spatialfin-dsp-rt` with a single background ingest/demux worker running `av_read_frame` (discarding non-selected video/subtitle streams) on the caller-supplied Tokio runtime handle and pushing `4 s` (`~2–3 MiB`) of demuxed `RawCompressedPacket`s into a bounded `barrier_seq`-fenced channel. Ramp `HttpRangeIngestClient` reads from `64 KiB` (probe/seek) to `1 MiB` (sequential). Reject `200 OK` on `offset > 0` (`206 Partial Content` + `Content-Range` required). Classify `Ok(0)` with `pos < content_length` as transient truncation rather than `AVERROR_EOF`. Retry transient errors up to 3 attempts (`150 ms`, `400 ms`, `800 ms` backoff; `4 s` per-request timeout; total in-place cap `<= 4.5 s`), cancelling immediately on `barrier_seq` change or seek, and classify `401`/`403`/`404`/SSRF rejections as non-retryable. Write classified faults and retry counts directly to `Arc<PipelineHealthTracker>` before returning `AVERROR`. In `FfmpegAudioDecoder`, drop up to 5 consecutive `AVERROR_INVALIDDATA` corrupt packets and resync on the next independent/major-sync frame.

2.  **`bins/spatialfin-avr/src/local_alsa.rs`** (Modify)
    *   **Type / Scope:** Rust ALSA LPCM/Bitstream output manager.
    *   **Proposed Changes:** Replace unconditional 200 ms `(0, 0)` heartbeats in `run_local_alsa_thread` with measured hardware-commit tracking (`frames_committed_to_hw`, `last_hw_commit_us`, `xrun_count`, `pcm_healthy`). Report `online = false` when `ActivePcm::Closed` has queued audio or `pcm_healthy == false`. Loop partial LPCM `io.writei` calls (matching Bitstream). On persistent LPCM open/write errors (`EIO`, `ENODEV`, or `>= 3` XRUNs in `5 s`), close and reopen PCM up to 3 attempts (`100 ms`, `300 ms`, `600 ms` backoff) before flagging the output faulted. Return `prepare_mode` errors to the caller and record them in `PipelineHealthTracker` instead of discarding them.

3.  **`bins/spatialfin-avr/src/runtime.rs`** (Modify)
    *   **Type / Scope:** Rust real-time audio pipeline worker.
    *   **Proposed Changes:** Add `PipelineHealthTracker` (`Arc` shared with `RoomBackend`, fenced by `pipeline_epoch` and `barrier_seq`) tracking `Starting | Streaming | Recovering(stage) | Stalled(stage) | Failed(stage, code, retryable) | CleanEof` plus counters (`http_retries`, `decode_skips`, `alsa_xruns`, `alsa_reopens`). Accept `rt_handle: tokio::runtime::Handle` in `PipelineLaunchParams` instead of creating a new `Runtime` per launch. Publish terminal or recovering status to `PipelineHealthTracker` on every open, decode, or EOF exit. Restrict latching `bitstream_failed_for_session = true` to deterministic ALSA capability errors (`EINVAL`/`ENOTSUP` in `prepare_mode`), never transient HTTP/decode errors or recoverable XRUNs. Fix `run_bitstream_loop` `InsertPauseBurst` error check (`err == "stopped"` returns `BitstreamExit::Stopped`) and flush error propagation (`alsa_bitstream_open_failed` returns `Fallback`). Attach `tracing::info_span!` (`room_id`, `session_id`, `barrier_seq`, `pipeline_epoch`) to the worker thread.

4.  **`bins/spatialfin-avr/src/dsp.rs`** (Modify — Phase 1 subset)
    *   **Type / Scope:** Rust drift controller.
    *   **Proposed Changes:** Bound `VideoDriftController::audio_heard_pts_us` extrapolation to `<= 1_500_000 µs` past the last recorded point and add `is_emitted_stale(now_avr_us, max_age_us) -> bool`.

5.  **`bins/spatialfin-avr/src/multi_room.rs`** & **`bins/spatialfin-avr/src/main.rs`** (Modify — Phase 1 subset)
    *   **Type / Scope:** Rust room supervisor, watchdog, and runtime entry point.
    *   **Proposed Changes:**
        *   `main.rs`: Pass the shared Tokio `Handle` into `MultiRoomAvrBackend` / `RoomBackend`.
        *   `multi_room.rs`: Wire `PipelineHealthTracker` and shared Tokio handle into `spawn_session_pipeline`. Return an error response to `playback.ready` if initial stream pre-open fails instead of spawning a pipeline thread that exits immediately. Serve startup-cached ALSA/ELD capabilities on `playback.ready`. In `run_watchdog_tick`, inspect `PipelineHealthTracker`, worker thread exit, ALSA progress staleness (`> 1.5 s`, fenced strictly to `state == "playing" && now_avr_us > t_dac_0 + 1_500_000`), `VideoDriftController` staleness, and `critical_front_roles_online()`. Emit `playback.audio_interrupted` (`recovery_budget_ms <= 4_500`) only on audio headroom depletion or hardware stall, `playback.audio_recovered` on recovery, and `session.released { reason, retryable }` on unrecoverable faults. Maintain a bounded 32-event room fault/recovery ring exposed via `/api/v1/status`. Skip Music Assistant handoff and healthy ALSA teardown during fast in-session recovery.

6.  **`crates/avr-protocol/src/lib.rs`** & **`crates/avr-protocol/src/ws.rs`** (Modify — Phase 1 subset)
    *   **Type / Scope:** Shared Rust wire protocol definitions and WS handler.
    *   **Proposed Changes:** Add `#[serde(default)]` `PlaybackAudioInterruptedPayload { barrier_seq, stage, code, retryable, recovering, recovery_budget_ms }`, `PlaybackAudioRecoveredPayload { barrier_seq, stage, elapsed_ms }`, `retryable: Option<bool>` on `SessionReleasedPayload`, optional health/recovery counter + fault-ring fields on `TelemetrySessionPayload` and `AvrStatusResponse`, and set `capabilities["pipeline_health_events"] = json!(true)` in `HelloOkPayload`.

##### `SpatialFin` (`/home/ignacio/SpatialFin`)

7.  **`fcast/src/main/java/dev/jdtech/jellyfin/cast/adapter/sendspinavr/SendspinAvrProtocolModels.kt`** (Modify — Phase 1 subset)
    *   **Type / Scope:** Kotlin Theater Audio v1 protocol models.
    *   **Proposed Changes:** Add additive `@Serializable` `PlaybackAudioInterruptedPayload` and `PlaybackAudioRecoveredPayload`, `retryable: Boolean? = null` on `SessionReleasedPayload`, health/recovery counter fields on `TelemetrySessionPayload`, and `pipelineHealthEvents: Boolean = false` on `AvrCapabilities`.

8.  **`fcast/src/main/java/dev/jdtech/jellyfin/cast/adapter/sendspinavr/SendspinAvrTransport.kt`** (Modify — Phase 1 subset)
    *   **Type / Scope:** Kotlin WebSocket client and clock ping monitor.
    *   **Proposed Changes:** Run `maintenancePingJob` at `1_000 ms` intervals with `1_500 ms` per-ping timeout; after 3 consecutive failures (`~4.5 s`), close the socket and emit `SendspinAvrPushEvent.Disconnected`. Inspect `socket.send()` boolean return values in `sendHeartbeat` and `sendVideoTiming` to feed disconnect detection. Parse and emit `SendspinAvrPushEvent.AudioInterrupted` and `SendspinAvrPushEvent.AudioRecovered`.

9.  **`fcast/session-ui/src/main/java/dev/spatialfin/fcast/session/SplitAvRecoveryPolicy.kt`** (Create)
    *   **Type / Scope:** Pure Kotlin recovery state-machine policy (JVM-testable).
    *   **Proposed Changes:** Define `PauseOwnership` (`NONE`, `USER_PAUSED`, `SYSTEM_HOLD_BARRIER`, `SYSTEM_HOLD_RECOVERY`), internal sub-states (`WaitingServerRecovery(deadlineMs)` vs `ClientReconnecting`), cumulative client reconnect timestamps (`T+1_000 ms`, `T+3_000 ms`, `T+6_000 ms`, `T+10_000 ms`; `3_000 ms` per-attempt timeout; `15_000 ms` total wall-clock cap), non-retryable `session.released` reasons (`taken_over`, `user_stopped`, `auth_revoked`, `hdmi_unplugged`, `codec_unsupported`, `fatal_decode_error`), Play/Pause/Seek gating during `RECOVERING`, and `USER_PAUSED` preservation rules.

10. **`fcast/session-ui/src/main/java/dev/spatialfin/fcast/session/SendspinAvrSplitAvEngine.kt`** & **`fcast/session-ui/src/main/java/dev/spatialfin/fcast/session/SplitAvController.kt`** (Modify — Phase 1 subset)
    *   **Type / Scope:** Kotlin Theater Audio Split A/V session engine and controller.
    *   **Proposed Changes:**
        *   `SendspinAvrSplitAvEngine.kt`: Delegate recovery decisions to `SplitAvRecoveryPolicy`. Maintain `recoverableConfig: SendspinAvrSessionConfig?` separately from `activeTransport`, updating `streamUrl`, `audioStreamIndex`, `mediaSourceId`, `sourceCodec`, and `jellyfinToken` on every `performAudioTrackSwitch` and `performMediaItemTransition`, clearing it only on `USER_EXIT` / `shutdown()`. Wait during `WaitingServerRecovery` (`<= recovery_budget_ms + 500 ms`) before running client reconnects; reuse `sessionId` + live `master.currentPositionMs()` with `forceTakeover = true` only for same-owner recovery (never after `taken_over`). On `ReconnectRequested`, invoke `master.setAudioMuted(true)` before restarting from `recoverableConfig`. On `FoldBackRequested`, invoke `master.setAudioMuted(false)`, clear error banners, and transition to `FOLDED_BACK_LOCAL` while preserving `availableRooms` and `recoverableConfig`.
        *   `SplitAvController.kt`: Expose `hasRecoverableTheaterSession(): Boolean` for `SplitAvBridgeService` registration gating and map `TheaterSessionPhase` cleanly onto `SplitAvController.State`.

11. **`player/core/src/main/java/dev/jdtech/jellyfin/player/core/splitav/SplitAvTheaterBridge.kt`** & **`TheaterAudioTelemetry.kt`** (Modify — Phase 1 subset)
    *   **Type / Scope:** Shared cross-process Theater snapshot/event contracts and `TheaterHudHelpers`.
    *   **Proposed Changes:** Add `TheaterSessionPhase` (`IDLE`, `CONNECTING`, `PLAYING`, `RECOVERING`, `RECOVERY_PROMPT`, `FOLDED_BACK_LOCAL`), `recoveryAttempt: Int`, `recoveryRemainingSeconds: Int?`, and `canRetryRoom: Boolean` to `TheaterSessionSnapshot` (deriving `active = phase in {CONNECTING, PLAYING, RECOVERING}`). Add recovery counters and last fault stage/code to `TheaterAudioTelemetry`. Implement the fault `stage`/`code` -> user-facing message table in `TheaterHudHelpers` (inside `SplitAvTheaterBridge.kt`).

12. **`player/core/src/main/java/dev/jdtech/jellyfin/player/core/splitav/PlayerSplitAvAdapter.kt`** & **`fcast/session-ui/src/main/java/dev/spatialfin/fcast/session/SplitAvBridgeService.kt`** (Modify — Phase 1 subset)
    *   **Type / Scope:** Local ExoPlayer adapter and `:main` <-> `:xrplayer` IPC service.
    *   **Proposed Changes:**
        *   `PlayerSplitAvAdapter.kt`: Add constructor callback `onSplitAvAudioDisabledChanged: (Boolean) -> Unit` (avoiding any `:player:core` -> `:player:local` Gradle dependency). Make existing `setAudioMuted(muted: Boolean)` symmetric (reusing `MSG_SET_AUDIO_MUTED = 10` on XR): `true` saves `player.volume`, sets `volume = 0f`, disables `C.TRACK_TYPE_AUDIO`, invokes `onSplitAvAudioDisabledChanged(true)`, and sets `_splitAvActive = true`; `false` restores `savedVolume`, re-enables `C.TRACK_TYPE_AUDIO`, invokes `onSplitAvAudioDisabledChanged(false)`, and sets `_splitAvActive = false`.
        *   `SplitAvBridgeService.kt`: Continue accepting `:xrplayer` `MSG_REGISTER` while `SplitAvController.hasRecoverableTheaterSession()` is true.

13. **Form-Factor Player Activities, HUDs, and Stats Collector** (Modify — Phase 1 subset)
    *   **`player/beam/src/main/java/dev/jdtech/jellyfin/player/beam/BeamPlayerActivity.kt`**: Wire `onSplitAvAudioDisabledChanged` to `viewModel.splitAvAudioDisabled`; render dedicated recovery banner outside `BeamControllerOverlay` (`controlsVisible`), stacked above the Theater Room bar without overlap, wired to `ReconnectRequested` (**Retry Now** / **Retry [Room Name]**) and `FoldBackRequested` (**Switch to Tablet/Phone Audio**, using `smallestScreenWidthDp >= 600` to choose `"Tablet"` vs `"Phone"`); show matching status cue on the USB-C external-display `Presentation` composable; guard volume/play keys during `RECOVERING`/`RECOVERY_PROMPT`.
    *   **`player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/PlayerControlPanel.kt`**: Drive recovery banner from `TheaterSessionPhase` (not `!active`) outside `!isLocked`, with buttons wired to `ReconnectRequested` and `FoldBackRequested` (**Switch to Headset Audio**).
    *   **`player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/SpatialPlayerScreen.kt`**: Suppress automatic passthrough opacity reset (`1.0f`) and paused-state mascot animation while `phase == RECOVERING`.
    *   **`player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/XrPlayerActivity.kt`**: Wire `onSplitAvAudioDisabledChanged` to `viewModel.splitAvAudioDisabled`; update hardware volume key handling (`KEYCODE_VOLUME_UP`, `KEYCODE_VOLUME_DOWN`, `KEYCODE_VOLUME_MUTE`) to honor `telemetry.volumeControl` (`software` vs `cec` vs `hardware_fixed`), matching Beam and TV, and suppress AVR volume forwarding during `RECOVERING`/`RECOVERY_PROMPT`.
    *   **`player/tv/src/main/java/dev/jdtech/jellyfin/player/tv/TvPlayerActivity.kt`**: Wire `onSplitAvAudioDisabledChanged`; render a D-pad-focusable recovery banner/modal driven by `TheaterSessionPhase` with **Retry Now** / **Retry [Room Name]** and **Switch to TV Audio**; bypass the first-frame local audio gate while Split A/V is active (re-engaging only on fold-back); guard remote Play/Pause/Volume keys during recovery.
    *   **`player/local/src/main/java/dev/jdtech/jellyfin/player/local/presentation/PlaybackStatsCollector.kt`**: Retain the last Theater Audio telemetry snapshot after fold-back until player exit.

14. **Phase 1 Schemas and Tests:**
    *   `SpatialFin/schemas/theater-audio/v1/fixtures/valid/{playback_audio_interrupted.json,playback_audio_recovered.json}` + `manifest.json` + `SHA256SUMS` (and identical copies in `spatialfin-avr/schemas/theater-audio/v1/`) (Create/Modify); register in `protocol_contract.rs` and `TheaterAudioSchemaContractTest.kt`.
    *   `spatialfin-avr/bins/spatialfin-avr/tests/e2e_loopback.rs` (Modify) — update `PipelineLaunchParams` struct literal with `PipelineHealthTracker` and Tokio `Handle`.
    *   `spatialfin-avr/bins/spatialfin-avr/tests/failover.rs` (Modify) — add tests for `200`-on-non-zero-range rejection, truncated-read retry, isolated corrupt-packet skip, transient I/O non-latch of `bitstream_failed_for_session`, ALSA reopen + heartbeat suppression, and `VideoDriftController` staleness watchdog.
    *   `SpatialFin/fcast/session-ui/src/test/java/dev/spatialfin/fcast/session/SplitAvRecoveryPolicyTest.kt` (Create) & `SplitAvEngineSendspinAvrTest.kt` (Modify) — test dead-ping disconnect, video pause on WS loss, serialized server-then-client 15 s recovery, `taken_over` non-retry, `USER_PAUSED` non-auto-resume, Retry after fold-back, Retry after track switch/episode change, and symmetric `setAudioMuted`.
    *   `SpatialFin/fcast/src/test/java/dev/jdtech/jellyfin/cast/adapter/sendspinavr/SendspinAvrTransportTest.kt` (Modify) — test 3-failure `maintenancePingJob` close and `AudioInterrupted`/`AudioRecovered` decoding.
    *   `SpatialFin/player/core/src/test/java/dev/jdtech/jellyfin/player/core/splitav/SplitAvBridgeIpcTest.kt` (Modify) — test `TheaterSessionPhase` JSON round-trip, `active` derivation, and `TheaterHudHelpers` fault dictionary.

---

#### Phase 2 — Unified Launch Delay Accounting, Safe Persistence, and Split-A/V Sync UI

##### `spatialfin-avr` (`/home/ignacio/spatialfin-avr`)

15. **`bins/spatialfin-avr/src/timing.rs`** (Create) & **`bins/spatialfin-avr/src/lib.rs`** (Modify)
    *   **Type / Scope:** Pure Rust launch-timing and delay-resolution module (`pub mod timing;` exported from `lib.rs`).
    *   **Proposed Changes:** Implement `compute_unified_causal_launch` (`t_dac_0 = now + decode_prime_us + max(sendspin_buf, actual_preroll_us + 50_000) + launch_margin_us`, `t_play_avr_us = t_dac_0 + dsp_group_delay_us + effective_hw_delay_us + max_air_flight_us`), `MAX_HW_DELAY_US = 500_000`, `format_delay_key(output_id, mode, codec_family)`, and 2-step ELD-checked `resolve_effective_hw_delay(room, output_id, mode, codec_family, active_eld)` returning `(delay_us, provenance, matched_key)`.

16. **Rust DSP, Packetizer, and ALSA Timing Integration** (Modify — Phase 2 subset)
    *   **`bins/spatialfin-avr/src/dsp.rs`**: Unify `fixed_hw_delay_us` clamp to `0..=500_000 µs`; expand `VideoDriftController::ring` to `2_048` entries; add `expected_mlp_avr_us_for_pts(pts_us) -> Option<i64>` and `drift_edit_epoch: AtomicU64`.
    *   **`bins/spatialfin-avr/src/bitstream.rs`**: Stamp each 24-unit TrueHD MAT burst with the **first** packet's `pts_us` instead of the last.
    *   **`bins/spatialfin-avr/src/runtime.rs`**: Route LPCM, Bitstream, and mid-stream fallback launches through `timing::compute_unified_causal_launch`; align bitstream burst 0 by `(first_pkt.pts_us - params.start_pts_us)` after backward-seek major-sync trimming (dropping/clamping negative deltas so burst 0 never precedes `t_dac_0`).
    *   **`bins/spatialfin-avr/src/local_alsa.rs`**: Change `PrepareMode` reply to `Result<bool /* was_warm */, String>` (so `multi_room.rs` computes warm `80 ms` vs cold `300 ms` `actual_preroll_us` after `prepare_mode`); align warm LPCM block 0 release phase from `pcm.delay()` (emitting immediately/trimming if late); add `shared_drift` field to `ActivePcm::Lpcm` and report `now_anchor_us + snd_delay_us + dsp_group_delay_us + effective_hw_delay_us + max_air_flight_us` into `VideoDriftController`.

17. **`bins/spatialfin-avr/src/storage.rs`** & **`bins/spatialfin-avr/src/main.rs`** (Modify — Phase 2 subset)
    *   **Type / Scope:** Persistent state store (`avr_state.json`) and startup handling.
    *   **Proposed Changes:** Rotate verified last-known-good `avr_state.json.bak` on `save_state`. Modify `load_or_init_state` to rename (not copy) a corrupt primary to `avr_state.json.corrupt.<unix_ts>`, automatically load and restore `avr_state.json.bak` (recording a degraded-storage warning flag), and fail closed (`Err(...)`, logged explicitly in `main.rs` without writing duplicate backups) only if both primary and `.bak` fail validation. Add `#[serde(default)] pub learned_hw_delays: BTreeMap<String, LearnedHardwareDelay>` (capped at 64 entries) to `PersistedRoomRecord`.

18. **Protocol, Control Plane, and Web UI Sync-Delay Integration** (Modify — Phase 2 subset)
    *   **`crates/avr-protocol/src/lib.rs`**: Add `LearnedHardwareDelay`, `SyncDelayBudget`, `SetSyncDelayRequest`, `SetSyncDelayOkPayload`, `DeleteSyncDelaysResponse`, `delay_budget_us` / `hw_delay_source` / `learned_hw_delays` on `PlaybackReadyOkPayload`, `TelemetrySessionPayload`, and `AvrStatusResponse`, and `capabilities["per_codec_delays"] = json!(true)`.
    *   **`crates/avr-protocol/src/ws.rs` & `crates/avr-protocol/src/http.rs`**: Wire WS RPC `room.set_sync_delay` (validating active session owner, `0..=500_000 µs`, map cap `<= 64`) and `DELETE /api/v1/room/sync-delays?room_id=...&key=...` (Bearer or `static-admin`); add trait methods to `ControlPlaneBackend`.
    *   **`bins/spatialfin-avr/src/multi_room.rs`**: Implement `ControlPlaneBackend` sync-delay methods on both `RoomBackend` and `MultiRoomAvrBackend`; pass `Some(self.shared_drift.clone())` into `PrepareMode(Lpcm)`; compute `actual_preroll_us` using `prepare_mode`'s `was_warm` return; mirror only single-output ALSA LPCM writes into `fixed_hw_delay_us` when ELD matches (no bitstream mirroring).
    *   **`crates/avr-protocol/src/web_ui.html`**: Display active delay budget/provenance and a **Reset Learned Delays** button calling `DELETE /api/v1/room/sync-delays` without overwriting `learned_hw_delays` during `PUT /api/v1/room/profile`.

##### `SpatialFin` (`/home/ignacio/SpatialFin`)

19. **`settings/src/main/java/dev/jdtech/jellyfin/settings/domain/AppPreferences.kt`** & **`fcast/session-ui/src/main/java/dev/spatialfin/fcast/session/CastSessionManager.kt`** (Modify)
    *   **Type / Scope:** Device-local display latency preference and Split A/V config builder.
    *   **Proposed Changes:** Add `theaterClientDisplayOffsetMs` (`-300..+300 ms`, default `0`) to `AppPreferences` (written exclusively from `:main`) and feed `theaterClientDisplayOffsetMs * 1_000L` into `SendspinAvrSessionConfig.clientDisplayOffsetUs` in `CastSessionManager`.

20. **Client Sync-Delay APIs, Display-Offset Persistence, and Calibration Barrier** (Modify — Phase 2 subset)
    *   **`fcast/src/main/java/dev/jdtech/jellyfin/cast/adapter/sendspinavr/SendspinAvrProtocolModels.kt`**, **`SendspinAvrHttpClient.kt`**, & **`SendspinAvrTransport.kt`**: Add `perCodecDelays` capability flag, `setSyncDelay` WS RPC, and `deleteSyncDelays(endpoint, bearerToken, roomId, key)` HTTP method.
    *   **`fcast/session-ui/src/main/java/dev/spatialfin/fcast/session/SplitAvController.kt`** & **`SendspinAvrSplitAvEngine.kt`**: Inject `SendspinAvrHttpClient` into `SendspinAvrSplitAvEngine` from `SplitAvController`; handle `AdjustTheaterSyncDelay` (350 ms trailing debounce -> `room.set_sync_delay` + warm resync barrier tagged `reason = "sync_calibration"`, exempt from `MAX_RESYNCS_BEFORE_FOLD_BACK`), `ResetTheaterSyncDelays` (`DELETE /api/v1/room/sync-delays`), and `SetClientDisplayOffset` (persisting `theaterClientDisplayOffsetMs` on `:main` and updating `TheaterSessionSnapshot`).
    *   **`player/core/src/main/java/dev/jdtech/jellyfin/player/core/splitav/SplitAvTheaterBridge.kt`** & **`fcast/session-ui/src/main/java/dev/spatialfin/fcast/session/SplitAvBridgeService.kt`**: Add `clientDisplayOffsetMs` and active delay budget/provenance fields to `TheaterSessionSnapshot` / `TheaterAudioTelemetry`, and forward the new Phase 2 `TheaterClientEvent` types across `:xrplayer` <-> `:main`.

21. **In-Player Sync Dialogs and Stats Overlay** (Modify — Phase 2 subset)
    *   **`player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/PlayerDialogs.kt`**: Update `SyncOffsetDialogContent` from fixed `XrGlassSheet(width = 560.dp)` to `widthIn(max = 560.dp)` + `fillMaxWidth(0.94f)` + `verticalScroll`; when Split A/V is active, render Theater Audio Sync controls (active mode/codec delay + provenance, directional `±25 ms`/`±100 ms` steppers, **Save for [Room]**, **Reset Learned Delays**, and **Device Display Offset** `±10 ms`/`±50 ms` stepper) instead of inactive local ExoPlayer audio delay controls.
    *   **`player/beam/src/main/java/dev/jdtech/jellyfin/player/beam/BeamPlayerActivity.kt`** & **`player/tv/src/main/java/dev/jdtech/jellyfin/player/tv/TvPlayerActivity.kt`**: Wire `SyncOffsetDialogContent` (Beam) and `TvSyncDialog` (TV) to emit `AdjustTheaterSyncDelay`, `ResetTheaterSyncDelays`, and `SetClientDisplayOffset` when Split A/V is active.
    *   **`player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/PlaybackStatsOverlay.kt`**: Display active `delay_budget_us` breakdown and provenance.

22. **Phase 2 Schemas and Tests:**
    *   `schemas/theater-audio/v1/fixtures/valid/{room_set_sync_delay_req.json,room_set_sync_delay_ok.json,sync_delays_delete_ok.json}` + `manifest.json` + `SHA256SUMS` in both repos; update `protocol_contract.rs` (including mock `ControlPlaneBackend`) and `TheaterAudioSchemaContractTest.kt`.
    *   `spatialfin-avr/bins/spatialfin-avr/tests/dsp_physics.rs` (Modify) & `tests/timing_and_storage.rs` (Create) — verify unified launch math for cold/warm LPCM, Bitstream, and fallback; LPCM `snd_pcm_delay + dsp_group_delay_us` drift anchoring; TrueHD MAT first-packet PTS; negative bitstream seek-preroll clamp; 20 s drift ring at 94 bursts/s; `.bak` auto-recovery on corrupt primary; ELD-mismatch guard; and `PUT /api/v1/room/profile` preserving `learned_hw_delays`.
    *   `SpatialFin/fcast/session-ui/src/test/java/dev/spatialfin/fcast/session/SplitAvEngineSendspinAvrTest.kt` (Modify) & `SendspinAvrHttpClientTest.kt` (Modify) — test `sync_calibration` barrier exemption, 350 ms debounce coalescing, `SetClientDisplayOffset` persistence, and `DELETE /api/v1/room/sync-delays`.

---

#### Phase 3 — Tone-Free In-Player Auto-Sync

##### `spatialfin-avr` (`/home/ignacio/spatialfin-avr`)

23. **`bins/spatialfin-avr/src/auto_sync_ref.rs`** (Create) & **`bins/spatialfin-avr/src/lib.rs`** (Modify)
    *   **Type / Scope:** Rust armed on-demand reference tap and off-RT 8 kHz mono extractor (`pub mod auto_sync_ref;` in `lib.rs`).
    *   **Proposed Changes:** Implement `AutoSyncReferenceTap` gated by `tap_armed_until_us: AtomicI64` (`0 bytes` steady-state). Armed Bitstream ring buffers up to `24 MiB` of `(pts_us, barrier_seq, RawCompressedPacket)` alongside immutable `AVCodecParameters` snapshotted at stream open; armed LPCM ring buffers raw post-DSP `48 kHz` mono `i16` (`~672 KiB`) tagged at wire feed time `t_dac_avr_us` (no `+ dsp_group_delay_us`). Implement `extract_8k_mono_reference` on `tokio::task::spawn_blocking` (`5 s` timeout): verify `(session_id, barrier_seq, drift_edit_epoch)` continuity, decode bitstream from an `is_major_sync` / independent frame `~400 ms` early anchored by `AVFrame.pts` -> `VideoDriftController::expected_mlp_avr_us_for_pts` minus `(applied_hw_delay_us + max_air_flight_us)`, downmix to mono, resample to `8 kHz` little-endian `i16` via existing `rubato`, and disarm/clear the ring immediately.

24. **Tap Wiring, Arming RPC, and Authenticated Reference Endpoint** (Modify — Phase 3 subset)
    *   **`bins/spatialfin-avr/src/runtime.rs`**: Pass `AutoSyncReferenceTap` in `PipelineLaunchParams` (updating `tests/e2e_loopback.rs`), snapshot immutable `AVCodecParameters`, and record packets/samples only while `tap_armed_until_us` is active.
    *   **`bins/spatialfin-avr/src/multi_room.rs`**: Promote `ActiveCinemaSession._owner_client_id` to `owner_client_id`; implement `arm_sync_reference` and `get_sync_reference(caller_client_id, session_id, req)` on `RoomBackend` and `MultiRoomAvrBackend`.
    *   **`crates/avr-protocol/src/lib.rs`**, **`ws.rs`**, & **`http.rs`**: Add `capabilities["live_auto_sync"] = json!(true)`, WS RPC `room.arm_sync_reference`, and `POST /api/v1/sessions/{session_id}/sync-reference` forwarding `caller_client_id` from `authorize_headers` (`403 sync_not_owner`, `429 sync_busy`, `409 sync_not_armed`, `409 sync_discontinuity`, `400 invalid_sync_window`, `504 sync_decode_timeout`; zero disk I/O).

##### `SpatialFin` (`/home/ignacio/SpatialFin`)

25. **Clock Sync Hardening, Reference Fetch, and Error Registry** (Modify — Phase 3 subset)
    *   **`fcast/src/main/java/dev/jdtech/jellyfin/cast/adapter/sendspinavr/SendspinAvrProtocolModels.kt`**: Add `liveAutoSync: Boolean = false` on `AvrCapabilities` and register `sync_not_owner`, `sync_busy`, `sync_discontinuity`, `sync_not_armed`, `invalid_sync_window`, and `sync_decode_timeout` in `TheaterAudioProtocol.ERROR_CODES`.
    *   **`fcast/src/main/java/dev/jdtech/jellyfin/cast/adapter/sendspinavr/SendspinAvrTransport.kt`**: Update `SendspinAvrClockSync.snapshotLocked` to compute trimmed-percentile RTT uncertainty (dropping the single worst outlier when `>= 5` samples exist), add `runBurstSync(samples = 5)`, and add `armSyncReference` WS RPC.
    *   **`fcast/src/main/java/dev/jdtech/jellyfin/cast/adapter/sendspinavr/SendspinAvrHttpClient.kt`**: Add `fetchSyncReference(endpoint, bearerToken, sessionId, windowStartAvrUs, windowEndAvrUs, barrierSeq)` returning `SyncReferenceSlice` (`ShortArray` + parsed timing headers).

26. **Promoted Shared Capture, Pure Correlator, and Auto-Sync Orchestrator** (Create/Move)
    *   **`player/core/src/main/java/dev/jdtech/jellyfin/player/core/splitav/CalibrationCapture.kt`** (Move from `fcast/session-ui/.../calibration/CalibrationCapture.kt` and update existing imports in `CalibrationOrchestrator`, `TheaterLipSyncCalibrator`, `TheaterLevelMatcher`): Extend with pre-permission `AudioManager.getDevices(GET_DEVICES_INPUTS)` non-BT allowlist check, `AudioRecord.setPreferredDevice(TYPE_BUILTIN_MIC)`, post-start `routedDevice` BT rejection, `suspendVoiceCapture: () -> AutoCloseable` callback (preserving `:player:core` module boundaries), `>= 3` mid/late `AudioTimestamp(TIMEBASE_BOOTTIME)` monotonicity checks (`<= 2 ms` drift), anti-alias `48 kHz -> 8 kHz` FIR decimation, and `finally` array zeroing.
    *   **`player/core/src/main/java/dev/jdtech/jellyfin/player/core/splitav/LiveAutoSyncCorrelator.kt`** (Create): Pure Kotlin JVM-testable correlator implementing Stage 1 (`250–3500 Hz` `256`-sample Hann / `5 ms` hop spectral-flux envelope across `±500 ms`), Stage 2 (`4096`-point GCC-PHAT across `±15 ms`, `eps = 1e-6`, parabolic interpolation), all four acceptance gates (including Gate (a) local pre-fetch helper and signed residual lag + `0..=500_000 µs` resulting hardware delay check in Gate (d)), and numeric-only `AutoSyncCorrelationResult`.
    *   **`player/core/src/main/java/dev/jdtech/jellyfin/player/core/splitav/LiveAutoSyncController.kt`** (Create): Foreground orchestrator executing pre-checks (room unmuted + built-in mic) -> request arm+clock burst -> wait remaining lead to `1.0 s` -> capture `4.5 s` via `CalibrationCapture` -> run local Gate (a) -> request reference with wire lookback `[t_mic_start_avr_us - 550_000, t_mic_end_avr_us + 50_000]` -> correlate via `LiveAutoSyncCorrelator` -> zero buffers -> emit `AutoSyncResult`.

27. **Cross-Process Auto-Sync IPC and Undo State** (Modify — Phase 3 subset)
    *   **`player/core/src/main/java/dev/jdtech/jellyfin/player/core/splitav/SplitAvTheaterBridge.kt`** & **`SplitAvBridgeIpc.kt`**: Add `TheaterAutoSyncState` (`IDLE`, `PREPARING`, `CAPTURING`, `CORRELATING`, `APPLYING`, `SUCCEEDED(summary, canUndo)`, `FAILED(message)`), `TheaterClientEvent.{AutoSyncStartRequested, AutoSyncReferenceRequested, AutoSyncResult, UndoAutoSyncRequested}`, `MSG_AUTO_SYNC_PREPARED = 25` (carrying `sync_attempt_id, theta_us, clock_uncertainty_us, barrier_seq` or `error_code`), and `MSG_AUTO_SYNC_REFERENCE = 26` (carrying strictly capped `<= 128 KiB` `ByteArray` + timing headers or `error_code`).
    *   **`fcast/session-ui/src/main/java/dev/spatialfin/fcast/session/SplitAvBridgeService.kt`**, **`SplitAvController.kt`**, & **`SendspinAvrSplitAvEngine.kt`**: Bridge `MSG_AUTO_SYNC_PREPARED` and `MSG_AUTO_SYNC_REFERENCE` between `:main` and `:xrplayer` (returning explicit error codes on failure so `:xrplayer` never deadlocks); on accepted result outside `±10_000 µs` deadband, send `room.set_sync_delay(persist = true)`, run warm resync barrier, emit numeric-only `auto_sync.result` log, and retain `priorEntry: LearnedHardwareDelay?` (30 s TTL, cleared on manual edit / codec / track / room change) so Undo restores `priorEntry` or calls `DELETE /api/v1/room/sync-delays?key=...` when `priorEntry == null`.

28. **Player UI Auto-Sync Controls, Privacy Rationale, and Manifest Check** (Modify — Phase 3 subset)
    *   **`app/unified/src/main/AndroidManifest.xml`**: Verify/ensure `<uses-feature android:name="android.hardware.microphone" android:required="false" />` is declared so Android TV Play Store filtering is unaffected.
    *   **`player/beam/src/main/java/dev/jdtech/jellyfin/player/beam/BeamPlayerActivity.kt`**: Wire `LiveAutoSyncController` with `VoiceCaptureSuspensionRegistry` + TTS stop, 1-sentence local-only privacy rationale before `RECORD_AUDIO`, persistent status/Undo pill outside `controlsVisible`, and Auto-Sync trigger in Sync dialog + Theater HUD.
    *   **`player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/PlayerDialogs.kt`**, **`PlayerControlPanel.kt`**, **`SpatialPlayerScreen.kt`**, & **`XrPlayerActivity.kt`**: Add **Auto-Sync** button inside responsive `SyncOffsetDialogContent` and compact HUD shortcut pill in `PlayerControlPanel.kt`; wrap `RECORD_AUDIO` permission request with `XrPlayerSessionClient.setPermissionPromptPending(true/false)` in `XrPlayerActivity.kt`; pass `VoiceCaptureSuspensionRegistry` hook into `LiveAutoSyncController`; mount status/Undo pill outside controls auto-hide timer.
    *   **`player/tv/src/main/java/dev/jdtech/jellyfin/player/tv/TvPlayerActivity.kt`**: Inspect `AudioManager.getDevices(GET_DEVICES_INPUTS)` and `liveAutoSync` capability up front; disable Auto-Sync control on mic-less / BT-remote Android TV boxes or older `spatialfin-avr` daemons with guidance pointing to manual Sync controls.

29. **Phase 3 Schemas and Tests:**
    *   `schemas/theater-audio/v1/fixtures/valid/{room_arm_sync_reference_req.json,room_arm_sync_reference_ok.json}` + `manifest.json` + `SHA256SUMS` in both repos; update `protocol_contract.rs` and `TheaterAudioSchemaContractTest.kt`.
    *   `spatialfin-avr/bins/spatialfin-avr/tests/auto_sync_ref.rs` (Create) — verify armed TrueHD/E-AC-3/AC-3/DTS packet decode alignment via `VideoDriftController::expected_mlp_avr_us_for_pts`, LPCM off-RT `rubato` alignment, `409 sync_not_armed`, `409 sync_discontinuity`, `403 sync_not_owner`, `429 sync_busy`, and assert `storage.temp_dir()` remains empty.
    *   `SpatialFin/player/core/src/test/java/dev/jdtech/jellyfin/player/core/splitav/LiveAutoSyncCorrelatorTest.kt` (Create) — synthetic dialogue/action clips convolved with room impulse responses, pink noise, and known lags (`-180 ms`, `0 ms`, `+145 ms`, `+380 ms`) asserting `<= 5 ms` accuracy, sign polarity, `±10 ms` deadband, and rejection of silence, tonal drones, clipped audio (`>= 0.5%`), low-SNR noise, and out-of-range resulting delays.
    *   `SpatialFin/player/core/src/test/java/dev/jdtech/jellyfin/player/core/splitav/CalibrationCaptureFilterTest.kt` (Create) — verify BT SCO/BLE device rejection, pre-permission `AudioManager` allowlist, and monotonic `AudioTimestamp` validation.
    *   `SpatialFin/fcast/src/test/java/dev/jdtech/jellyfin/cast/adapter/sendspinavr/SendspinAvrTransportTest.kt` & `SendspinAvrHttpClientTest.kt` (Modify) — verify trimmed-RTT outlier resistance, `403`/`409`/`429`/`504` reference-fetch error handling, and Undo deletion when `priorEntry == null`.

---

#### Cross-Phase WebXR Verification and Documentation

30. **`SpatialFin/spatialfin-webxr/test/theater-avr.test.mjs`** (Modify; `TheaterAvrClient.ts` already verified to ignore unknown WS event types and extra fields without code changes)
    *   **Type / Scope:** WebXR Theater Audio forward-compatibility regression test.
    *   **Proposed Changes:** Add tests confirming `TheaterAvrClient` ignores `playback.audio_interrupted`, `playback.audio_recovered`, and additive `telemetry.session` fields without disconnecting.

31. **`SpatialFin/GEMINI.md`**, **`SpatialFin/README.md`**, **`SpatialFin/site/pages/guides/theater-audio.html`**, & **`spatialfin-avr/README.md`** (Modify)
    *   **Type / Scope:** Technical reference and user-facing documentation.
    *   **Proposed Changes:** Document the recovery state machine, unified LPCM/Bitstream delay accounting, `learned_hw_delays` schema, and tone-free in-player Auto-Sync workflow (including Android TV mic guidance); rebuild and verify site pages.

---

### Verification Plan

*   **Compilation and Build:**
    *   `spatialfin-avr`: `cargo build --workspace` and `cargo build -p spatialfin-avr --features ffmpeg-native,alsa-native` (Docker / Linux build host).
    *   `SpatialFin`: `./gradlew :fcast:assembleDebug :fcast:session-ui:assembleDebug :player:core:assembleDebug :player:beam:assembleDebug :player:xr:assembleDebug :player:tv:assembleDebug :app:unified:compileLibreDebugKotlin :app:unified:compileTvDebugKotlin`.
*   **Unit Tests:**
    *   `spatialfin-avr`: `cargo test --workspace` and `cargo test -p spatialfin-avr --features ffmpeg-native,alsa-native` (covering `failover.rs`, `dsp_physics.rs`, `timing_and_storage.rs`, `auto_sync_ref.rs`, `protocol_contract.rs`, and `e2e_loopback.rs`).
    *   `SpatialFin`: `./gradlew :fcast:testDebugUnitTest :fcast:session-ui:testDebugUnitTest :player:core:testDebugUnitTest :player:local:testDebugUnitTest :player:xr:testDebugUnitTest :settings:testDebugUnitTest` (covering `SplitAvRecoveryPolicyTest`, `SplitAvEngineSendspinAvrTest`, `SendspinAvrTransportTest`, `SendspinAvrHttpClientTest`, `SplitAvBridgeIpcTest`, `LiveAutoSyncCorrelatorTest`, `CalibrationCaptureFilterTest`, and `TheaterAudioSchemaContractTest`).
    *   `spatialfin-webxr`: `npm test` inside `spatialfin-webxr/` confirming additive WS event compatibility.
*   **Static Analysis, Linting, and Docs Verification:**
    *   `spatialfin-avr`: `cargo clippy --workspace --all-targets -- -D warnings`.
    *   `SpatialFin`: `node site/build.mjs && node site/verify.mjs` and `sha256sum -c SHA256SUMS` inside `schemas/theater-audio/v1/` in both repos.
*   **Hardware / E2E Integration Matrix (Beam Tablet + HDMI Soundbar + Galaxy XR + Android TV):**
    *   *Phase 1 soak:* Play 4K TrueHD Atmos and 5.1 LPCM movies on Beam tablet + soundbar while injecting proxy TCP resets, brief Wi-Fi drops (`<10 s`), and sustained Wi-Fi drops (`>20 s`). Pass criteria: zero silent video playback; automatic resume within `15 s` on brief drops; non-overlapping Retry / Switch to Tablet Audio controls on sustained drops; symmetric Retry after local fold-back (including XR across `:xrplayer` IPC and TV via D-pad).
    *   *Phase 2 timing check:* Measure frame-0 lip-sync on cold/warm LPCM starts, seeks, and TrueHD Atmos / E-AC-3 JOC / DTS:X HDMI Bitstream starts. Pass criteria: calibrated LPCM and Bitstream launches align within `<= 15 ms` of expected acoustic arrival; `PUT /api/v1/room/profile` preserves `learned_hw_delays`; corrupt `avr_state.json` renames to `.corrupt.<ts>` and auto-recovers from `avr_state.json.bak`.
    *   *Phase 3 Auto-Sync check:* Trigger Auto-Sync mid-movie on TrueHD Atmos and E-AC-3 JOC on Beam tablet and Galaxy XR. Pass criteria: HDMI soundbar stays in Dolby Atmos bitstream mode with zero test tones; `storage.temp_dir()` remains empty; synthetic correlation converges within `<= 10 ms` and real-world playback aligns within `±25–35 ms` and persists to the next movie in the same codec family; Undo restores `priorEntry` or deletes a first-time learned entry; quiet-scene taps reject without modifying saved delays and display the retry guidance message; Android TV without a built-in non-Bluetooth mic disables the Auto-Sync control and displays manual-sync guidance while manual Sync controls operate.

---

<!-- Provenance: Indicates initial structural drafting via EGM. -->

*Drafted with EGM*
