# Local Watch Together (Offline & LAN SyncPlay)

*   **Author:** ignacio@martinez.fyi
*   **Status:** Proposed
*   **Date:** 2026-12-21

---

## Overview

Local Watch Together allows two or more people using SpatialFin on separate Android devices to watch the same movie or TV episode together in sync when they have no internet access or cannot reach a Jellyfin server. One person (**Host**) opens a downloaded or locally accessible video on their device and shares it directly over a local Wi-Fi link—either an existing local area network (LAN) such as home, hotel, or travel-router Wi-Fi, or a temporary offline Wi-Fi hotspot (Software Access Point, SoftAP) created by the Host phone. Other viewers (**Guests**) join through a QR code or commit-reveal verification code without pre-downloading a copy of the media file or signing in to a Jellyfin server.

Each viewer listens on their own audio output (Bluetooth headphones, Android XR headset audio, or TV speakers), chooses their own audio language and subtitle track (including external sidecar subtitles and styled Matroska (MKV) Advanced SubStation Alpha (ASS) fonts), and shares playback controls (play, pause, seek, intro skip, and episode transitions). Interruptions on any participating device—such as removing a Bluetooth earbud, locking the screen, switching apps, or losing signal past the RAM buffer horizon—pause playback across the group and display who or what paused playback. Watch progress saves only on the Host device.

This document specifies an architecture spanning SpatialFin's Android build flavors (`libre` for phones/tablets/XR, `libreStaging` for release-minified staging verification, and `tv` for Android TV Leanback) across all three Android form factors—phones and foldables (`Beam`), Android XR headsets, and Android TV—delivered across three incremental milestones while adding zero Google Play Services or ML Kit dependencies in the new `:localsync` module.

## The Problem

Watching downloaded media together while traveling (for example, on a cruise ship, flight, or hotel with poor internet) breaks down in SpatialFin today for four reasons:

1.  **Existing SyncPlay requires a live Jellyfin server.** SpatialFin's current [SyncPlayCoordinator.kt](../../player/local/src/main/java/dev/jdtech/jellyfin/player/local/presentation/SyncPlayCoordinator.kt) is a client for Jellyfin's server-side SyncPlay protocol. The server owns the queue, clock, and play state over WebSocket, and each client streams independently from that server. Offline, or when playing local or USB media, SyncPlay is unavailable.
2.  **Pre-downloading onto multiple devices imposes high coordination tax.** Asking every viewer to download the same movies and TV episodes before a trip duplicates storage, requires every viewer to coordinate episode selection ahead of time, and fails whenever someone wants to watch a file stored on only one phone, tablet, or USB drive.
3.  **Travel Wi-Fi networks block peer-to-peer traffic.** Cruise ship and hotel Wi-Fi networks routinely enable Access Point (AP) / client isolation, which drops direct TCP/UDP packets and multicast DNS (mDNS) discovery between devices on the same SSID. Routing a multi-gigabyte video stream through metered ship satellite internet is slow and impractical.
4.  **Naively streaming local files across Android devices introduces failure modes that disrupt playback.** Android refuses to route sockets over a no-internet local hotspot unless the app binds sockets to that Wi-Fi `Network` (otherwise traffic fails or leaks onto cellular roaming at sea); SpatialFin's downloads and USB drives can be encrypted on disk; sidecar subtitles and embedded MKV ASS fonts live outside a single raw video stream; independent Bluetooth headphones have differing audio latencies; current player activities do not pause on earbud removal; current player activities auto-exit on episode end; and on Android XR the player runs in a separate `:xrplayer` process that exits by killing its own process.

**Proposed Direction:** Build a self-contained local hosting and sync subsystem inside a dedicated `:localsync` module backed by a main-app-process Foreground Service (`LocalSyncSessionService`), adding zero Google Play Services or ML Kit dependencies. The Host serves locally accessible media, sidecar subtitles, and extracted MKV fonts over an ephemeral Transport Layer Security (TLS) HTTP/1.1 Range server alongside a bundled `Java-WebSocket` Secure WebSocket (WSS) control server using SpatialFin's existing `EncryptedLocalDataSourceFactory`. Guests connect over either an existing LAN or an Android `LocalOnlyHotspot` with `Network`-bound sockets, buffer 30–60 s in RAM via a memory-bounded `DefaultLoadControl` (zero media bytes ever written to Guest flash), coast across brief wireless fades without pausing (`COASTING_RECONNECT`), synchronize timelines using NTP-style monotonic clock offsets and scheduled start barriers, and isolate audio/subtitle track selection and watch-progress writes per viewer.

## Goals

*   **Single-Device Media Hosting Across Local & USB Sources:** Enable a Host to share Jellyfin downloads (plain and AES-256-CTR encrypted), MediaStore/local files, seekable Storage Access Framework (SAF) `content://` files, and encrypted USB-C vault files (`spatialfin-usb://`) without copying or transcoding files ahead of time.
*   **Reliable Operation on Isolated and Normal Networks:** Work on client-isolated travel Wi-Fi or zero-internet environments via Android `LocalOnlyHotspot` + `WifiNetworkSpecifier` (with zero cellular roaming leaks from SpatialFin's Guest sockets), and on normal home/hotel/travel-router Wi-Fi via Android `NsdManager` LAN discovery with automatic 2.5 s isolation detection and one-tap switch to direct offline mode.
*   **End-to-End Local Encryption & Zero Added Play Services:** Encrypt all local media and control traffic with per-session ephemeral EC P-256 TLS + Subject Public Key Info (SPKI) pinning (QR) or SHA-256 commit-reveal Short Authentication String (SAS) confirmation + Host approval (LAN), authenticated via header-only 256-bit bearer tokens (`X-SyncPlay-Token`), introducing zero Google Play Services or ML Kit dependencies in `:localsync`.
*   **Synchronized Playback Without Audio Artifacts:** Align visual/PCM playback pipelines on start, resume, seek, and episode transitions within `<= 50 ms` via a coordinated monotonic start barrier (`PREPARE -> READY -> START_AT`), hold steady-state playback at exact `hostSpeed` inside a `±120 ms` deadband (unresampled PCM output with ExoPlayer `SonicAudioProcessor` bypassed, preserving TV HDMI passthrough), gently adjust medium drift (`120–1500 ms` at `±2.5%` on PCM routes), and expose a per-Guest `±25 ms` step (range `±500 ms`) Bluetooth sync nudge.
*   **Independent Tracks & Full Subtitle Fidelity:** Allow every viewer to select embedded audio tracks, embedded subtitles, and downloaded external sidecar subtitles independently with readable language labels and host-extracted MKV ASS fonts rendered in memory via `libass`.
*   **Symmetric Controls & Pause-on-Interruption With Attribution:** Let Host and Guests play, pause, seek, skip intros, and trigger episode transitions; coast smoothly across brief (`<= 10 s`) wireless fades while buffered in RAM; pause all peers when any device loses audio focus, removes a Bluetooth earbud, backgrounds the app, locks the screen, or hits sustained buffering; display clear attribution (*"Paused by [Name]"*, *"Waiting for [Name]…"*); require an explicit Play action after interruptions instead of auto-resuming; and resume mid-playback buffering stalls via a coordinated `PREPARE -> READY -> START_AT` barrier when no peer is paused.
*   **Multi-Peer Protocol & Cross-Form-Factor Coverage:** Ship a peer-indexed `v = 1` protocol capped at 4 Guests (`<= 5` total devices) with full Host/Join flows across `Beam` (phones/foldables), Android XR (bridging the main app process and `:xrplayer` via IPC), and Android TV (Leanback D-pad LAN discovery + commit-reveal SAS approval), respecting hardware limits (TV cannot host a SoftAP or scan QR codes).
*   **Zero Guest Disk Persistence & Fail-Closed Security:** Keep watch progress Host-only, buffer Guest playback exclusively in RAM (`DefaultLoadControl` bounded by `setTargetBufferBytes`: `64 MiB` on TV, `128 MiB` on Beam & XR) so zero media bytes ever touch Guest flash storage, leave Room DB v19 schema untouched, and sever Host media sockets fail-closed when App Lock engages or a USB drive detaches.
*   **Unified UX & Offline Debuggability:** Consolidate under one **Watch Together** UI (**Nearby / Offline** and **Jellyfin Server**) plus an offline-capable top-level shell **Join Watch Together** entry point (including when unconfigured with zero Jellyfin servers), non-destructive reconnect banners with a **Continue solo** escape hatch, and live sync telemetry in `PlaybackStatsOverlay` plus secret-free `LogFileTree` diagnostics.

## Non-Goals

*   **WebXR Browser Clients:** Browsers cannot directly decode raw MKV containers, DTS/TrueHD audio, or raw ASS subtitles without server-side transcoding.
*   **Live Video or Audio Transcoding on the Host:** Hosting streams unmodified container bytes; incompatible Guest hardware decoders fail fast with a structured `PEER_CODEC_UNSUPPORTED` state rather than triggering phone-side transcoding.
*   **Re-Streaming Online Jellyfin, HLS, DASH, Universal Plugin Streams, or LAN SMB/NFS Shares Through a Host Device:** SpatialFin's universal plugin streams are third-party media streams fetched via plugin HTTP data sources (`PluginHttpDataSourceFactory`). When devices share a home LAN with Jellyfin, users should use Jellyfin Server Watch Together (`SyncPlayCoordinator`); hairpinning LAN SMB/NFS shares through a Host phone doubles half-duplex Wi-Fi airtime and is deferred to `## Future Improvements`. Unseekable live streams and DRM-protected streams are marked non-hostable upfront.
*   **Guest Watch-Progress Reconciliation:** Guests do not write playback progress or watched flags to local Room tables or Jellyfin accounts.
*   **Modifying Existing Jellyfin SyncPlay or FCast/Split-A/V Protocols:** SpatialFin's existing FCast casting and Split-A/V Theater Audio stack (`:fcast`, `:fcast:session-ui`) handles remote casting and muted-video AVR playback. Local Watch Together runs on its own decoupled wire protocol and service; only pure monotonic clock offset math (`ClockOffsetEstimator`) and strict HTTP Range parsing are extracted and shared.
*   **New Google Play Services Dependencies:** No `com.google.android.gms.*` or `com.google.mlkit.*` dependencies may be introduced by `:localsync` or Local Watch Together UI in either the `libre` or `tv` builds.

## Open Questions

*   **Pixel `LocalOnlyHotspot` Band Behavior in Airplane Mode:** Confirm on Pixel hardware whether `startLocalOnlyHotspot()` negotiates 5 GHz or falls back to 2.4 GHz world regulatory domain `00` when cellular radios are off in Airplane Mode (informing user guidance for high-bitrate 4K files at sea).
*   **`targetSdk 36` Pre-Playback `connectedDevice` Foreground Service Validation:** Verify on Android 15/16 (`targetSdk 36`) that starting `LocalSyncSessionService` with `FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE` in both pre-playback lobby and active playback states satisfies all system foreground-service start restrictions and Google Play Console declaration requirements for both `libre` and `tv` tracks.

## Critical User Journeys (CUJs)

### CUJ 1: Offline Cruise Phone-to-Phone Watch Together (Encrypted Download & Independent Tracks)

*   **Given**: Viewer A (Host, phone) has a Jellyfin TV season downloaded locally (AES-256-CTR encrypted MKV with multiple audio tracks, embedded ASS subtitles with custom fonts, and an external `.srt` sidecar). Viewer B (Guest, foldable phone) has SpatialFin installed with no local copy of the show and no reachable Jellyfin server. Both phones are in Airplane Mode with Wi-Fi and Bluetooth enabled, connected to separate Bluetooth headphones, and joined to client-isolated cruise Wi-Fi.
*   **When**:
    1. Viewer A opens Episode 1, taps **Watch Together → Nearby / Offline → Direct Offline Connection**, and sees a dark-cabin-safe QR card with a one-line scanner instruction.
    2. Viewer B opens SpatialFin (without signing in or opening a video), taps the top-level **Join Watch Together → Scan QR**, reads the one-card notice explaining Android's *"no internet"* prompt and temporary cruise Wi-Fi pause, scans Viewer A's screen, and taps **Connect** on Android's system Wi-Fi sheet.
    3. Both phones complete TLS SPKI verification, NTP-style monotonic clock sync, and the `PREPARE -> READY -> START_AT` start barrier.
    4. Viewer A keeps English audio with no subtitles; Viewer B selects Japanese audio and styled ASS subtitles (or the external `.srt` sidecar), and taps Guest **Sync Nudge (+25 ms)** twice (`+50 ms` total) to align mismatched Bluetooth headset latency.
*   **Then**:
    *   Both phones start playback with visual/PCM pipelines aligned within `<= 50 ms` over encrypted HTTPS/WSS routed through the hotspot Wi-Fi link with zero cellular bytes used by SpatialFin.
    *   Both Viewer A and Viewer B see readable track names, embedded MKV subtitles, external sidecar subtitles, and rendered ASS custom fonts without stripping embedded tracks.
    *   Guest read-ahead buffers exclusively in RAM (zero media bytes written to Guest flash storage).
    *   Watch progress saves only on Viewer A's phone; ending the session tears down the hotspot and restores Viewer B to cruise Wi-Fi.

### CUJ 2: Home or Hotel LAN Watch Together Across Mixed Form Factors (Beam, Android XR, Android TV)

*   **Given**: A Beam phone, an Android XR headset (running playback in the `:xrplayer` process), and an Android TV are connected to the same home Wi-Fi or pocket travel router. The Host holds a local movie (downloaded, on local storage, or on a USB-C vault).
*   **When**:
    1. The Host starts **Watch Together → Nearby / Offline → Same Wi-Fi**, advertising via Android `NsdManager` LAN discovery and opening the Watch Together lobby (showing a QR bitmap for phone Guests and awaiting approval requests from LAN Guests).
    2. On Android TV (camera-less, D-pad) or Android XR (`SpatialDialog`), the Guest opens top-level **Join Watch Together**, selects the discovered Host, runs the automatic commit-reveal handshake, and reads the displayed 6-character SAS verification code (`XXX-XXX`). The Host verifies the matching code and taps **Approve** (zero D-pad code typing required on TV).
    3. If run on an isolated hotel/cruise Wi-Fi where the Guest's 2.5 s reachability probe times out, the Guest UI immediately informs the user that the Wi-Fi network blocks direct connections and prompts the pair to switch to **Direct Offline Connection** on the Host phone/tablet.
*   **Then**:
    *   All devices connect over ephemeral TLS with SPKI pinning and commit-reveal SAS verification with no manual IP typing on LAN.
    *   Android XR playback runs inside `:xrplayer` bridged to the main app process over cross-process IPC without triggering App Lock timeouts or losing the session on Activity recreation.
    *   Android TV preserves HDMI audio passthrough (disabling PCM speed nudges on passthrough sinks) and executes synchronized play, pause, and seek commands.
    *   If a Guest hardware decoder cannot decode the Host's video profile (for example, Dolby Vision Profile 7 on an older TV), it reports an unsupported codec status with a plain-English explanation instead of hanging or falling back to Jellyfin transcoding.

### CUJ 3: Interruptions, Foldable Continuity, & Transient Disconnect Recovery

*   **Given**: Two or more devices are actively playing a synced movie, including a foldable phone.
*   **When**:
    1. Viewer B pulls out a Bluetooth earbud (audio becoming noisy), locks their screen, or switches apps to read a message.
    2. Viewer B later reinserts the earbud or returns to SpatialFin.
    3. Mid-movie, Viewer B unfolds the foldable phone from cover screen to inner display.
    4. Later, Viewer B walks out of Wi-Fi range for 8 seconds while holding `> 2 s` of forward RAM buffer, then walks back in; in another scenario, Viewer B stays disconnected for `> 15` seconds.
*   **Then**:
    *   On earbud pull, screen lock, or app switch, playback pauses on all devices with clear attribution (*"Paused — [Guest] disconnected headphones"* or *"Paused — [Guest] switched apps"*).
    *   Reinserting the earbud or returning to the foreground does **not** auto-unpause the group; playback resumes only on an explicit Play tap (via a coordinated start barrier).
    *   Folding or unfolding the foldable phone causes zero hotspot teardown, zero session drop, and zero false interruption pause.
    *   An 8-second wireless fade coasts smoothly in RAM without interrupting playback (showing a non-destructive inline *"Reconnecting…"* badge and silently resyncing on reconnect, never an exit-on-dismiss modal error dialog). If the buffer drops below `2 s`, a user acts, or reconnect exceeds `10 s`, playback pauses; after `15 s` disconnected, the Host sees **Keep waiting** and **Continue solo** options so a dropped Guest never traps the Host indefinitely.

### CUJ 4: Multi-Episode Transitions

*   **Given**: Host and Guest are watching Episode 1 of a downloaded TV season on the Host; Episode 2 is also downloaded on the Host.
*   **When**:
    1. Episode 1 reaches end-of-file (EOF) on the Guest 150 ms before the Host.
    2. The Host advances to Episode 2 (either automatically or via **Play Next**).
*   **Then**:
    *   At EOF, the Guest holds on a calm waiting overlay (*"Episode ended — waiting for [Host] to start the next video"*) instead of exiting the player or recreating the TV player Activity.
    *   Host publishes Episode 2 under a new opaque media ID and runs a coordinated start barrier over the existing keep-alive HTTPS connection; Guest retains its chosen audio and subtitle language preferences automatically across the transition.

### CUJ 5: Local SAF & Encrypted USB Vault Hosting + Fail-Closed Security

*   **Given**: Host opens either an arbitrary `> 4 GiB` seekable SAF `content://` MKV or an encrypted movie on a connected USB-C vault drive (`spatialfin-usb://`), and has SpatialFin App Lock enabled.
*   **When**:
    1. Host starts Watch Together and Guest seeks repeatedly across the file.
    2. During USB hosting, the USB-C drive is bumped and detached.
    3. During encrypted download or USB hosting, Host App Lock transitions to `LOCKED` briefly (under 5 minutes) and is then unlocked, or stays locked past 5 minutes.
*   **Then**:
    *   64-bit HTTP Range seeks succeed across `> 4 GiB` files; SAF seekability is verified upfront (non-seekable providers fail fast before hosting) and SAF read grants persist across the session in `LocalSyncSessionService`.
    *   Upon physical USB detach, playback pauses across all peers and shows *"USB drive disconnected on [Host]"* rather than infinite Guest buffering.
    *   When Host App Lock engages, active HTTP media and manifest sockets close immediately, new HTTP media requests return `423 Locked`, and control playback pauses with *"Paused — [Host] locked screen"* for a bounded 5-minute grace window so brief screen locks resume without re-pairing; staying locked past 5 minutes terminates the session and purges the opaque asset map.

## Technical Plan (Architecture)

### 1. Module Boundaries & Module Dependency Graph

Local Watch Together lives in a new, flavorless Android library module **`:localsync`** (inherited automatically by both `libre` and `tv` variants in `:app:unified`, adding zero Google Play Services or ML Kit dependencies).

```text
Legend: Arrow A ──► B means "B depends on A" (DAG flows downward to leaf app).

                       ┌───────────────────────────────────────────────┐
                       │                   :settings                   │
                       │  ContentKeyManager, AppLockObserver,          │
                       │  SystemModalGraceHook, PlaybackSyncArbiter    │
                       └───────────────────────┬───────────────────────┘
                                               │
                                               ▼
                       ┌───────────────────────────────────────────────┐
                       │                     :data                     │
                       │  SafeUrlPolicy (+networkBinder),              │
                       │  HttpRangeParser, ClockOffsetEstimator,       │
                       │  PairingSecrets, UsbObjectReader,             │
                       │  DownloadFileAccess                           │
                       └───┬───────────────┬───────────────┬───────────┘
                           │               │               │
  ┌──────────────────┐     ▼               ▼               ▼
  │     :fcast       │  ┌──────┐    ┌────────────┐  ┌──────────────┐
  │ (0-dep wire leaf)│  │:core │    │ :localsync │  │ :player:core │
  │ SendspinTlsPin   │  │QrBmp │    │ (0 GMS/XR/ │  │EncryptedLocal│
  └────────┬─────────┘  │QrDec │    │  ExoPlayer/│  │AssFontCoord  │
           │            └──┬───┘    │  SQLite)   │  └──────┬───────┘
           ▼               │        └─────┬──────┘         │
   ┌───────────────┐       │              ├────────────────┤
   │:fcast:session-│       │              │                ▼
   │      ui       │       │              │      ┌──────────────────┐
   └───────┬───────┘       │              │      │  :player:local   │
           │               │              │      │ PlayerViewModel, │
           │               │              │      │ LocalSyncCoord.  │
           │               │              │      └────────┬─────────┘
           │               │              │               │
           │               │              │               ▼
           │               │              │      ┌──────────────────┐
           │               │              ├─────►│    :player:xr    │
           │               │              │      │(PlaybackStatsOvl)│
           │               │              │      └───┬──────────┬───┘
           │               │              │          │          │
           │               │              ▼          ▼          ▼
           │               │       ┌──────────────┐     ┌──────────────┐
           │               │       │ :player:beam │     │  :player:tv  │
           │               │       └──────┬───────┘     └──────┬───────┘
           │               │              │                    │
           │               │              ▼                    ▼
           │               │       ┌──────────────┐     ┌──────────────┐
           │               │       │ :shell:beam  │     │  :shell:tv   │
           │               │       └──────┬───────┘     └──────┬───────┘
           │               │              │                    │
           └───────────────┴──────────────┴─────────┬──────────┘
                                                    ▼
                                          ┌───────────────────┐
                                          │   :app:unified    │
                                          │ (Hilt DI root &   │
                                          │  LocalSyncModule) │
                                          └───────────────────┘
```

Key structural invariants:

*   **Zero dependency from `:localsync` onto `:player:*`, `:fcast`, Compose, `ExoPlayer`, or SQLite (`media3-database`):** `:localsync` depends only on `:settings`, `:data`, Media3 data-source modules, OkHttp, BouncyCastle (`bcprov` + `bcpkix`), already-bundled `Java-WebSocket`, Kotlin serialization, Hilt, AndroidX Core, and Timber. Exact coordinates live in Milestone 1 of the Detailed Implementation Plan.
*   **Single media-source & font adapter via DI:** `:localsync` defines `HostMediaDataSourceProvider` and `MkvFontExtractor` interfaces fulfilled in `:app:unified` (`LocalSyncModule`) by SpatialFin's existing [EncryptedLocalDataSource.kt](../../player/core/src/main/java/dev/jdtech/jellyfin/player/core/security/EncryptedLocalDataSource.kt) and [MatroskaAttachmentExtractor.kt](../../player/core/src/main/java/dev/jdtech/jellyfin/player/core/subtitles/MatroskaAttachmentExtractor.kt). All v1 Host sources (plain/encrypted Jellyfin downloads, MediaStore/local files, seekable SAF `content://`, and `spatialfin-usb://`) flow through this single adapter with zero new DataSource classes or connection pools.
*   **Shared pure clock math & secrets in `:data`:** Extract only `ClockOffsetEstimator` from [SplitAvDrift.kt](../../fcast/session-ui/src/main/java/dev/spatialfin/fcast/session/SplitAvDrift.kt) into `:data` (preserving typealias compatibility in `:fcast:session-ui`) and share the 30-character Crockford alphabet from [PairingSecrets.kt](../../setup/src/main/java/dev/jdtech/jellyfin/setup/lan/PairingSecrets.kt) via `:data`. Leave Split-A/V's 20 Hz `DriftEstimator`, `BeaconFreshnessGate`, and 3-seeks/30 s `HardSeekRateLimiter` ([SplitAvPolicy.kt](../../fcast/session-ui/src/main/java/dev/spatialfin/fcast/session/SplitAvPolicy.kt)) untouched in `:fcast:session-ui`.
*   **Leaf mutual-exclusion arbiter in `:settings`:** `PlaybackSyncArbiter` sits in `:settings` (already depended on by `:localsync`, `:fcast:session-ui`, `:core`, and `:player:local`) following the same zero-dependency singleton pattern as [SystemModalGraceHook.kt](../../settings/src/main/java/dev/spatialfin/unified/applock/SystemModalGraceHook.kt) and `AppLockObserver`.
*   **Shared diagnostics overlay:** `:player:beam` and `:player:tv` already depend on `:player:xr`, which is how `PlaybackStatsOverlay.kt` is shared across XR, Beam, TV, and Multitask players.
*   **Internal `:localsync` packages:** Split into `protocol` (versioned serializable wire models), `engine` (pure Kotlin state machine with `COASTING_RECONNECT`, barrier coordinator, 3-band hysteresis drift controller), `hosting` (ephemeral TLS context, keep-alive HTTPS Range server + `Java-WebSocket` WSS control server, manifest/asset registry), `transport` (`LocalOnlyHotspot` host manager, `WifiNetworkSpecifier` guest joiner, `NsdManager` LAN discovery + 2.5 s isolation probe, QR/SAS codec), `ipc` (`LocalSyncBridgeIpc` Messenger protocol), and `service` (`LocalSyncSessionService`, `LocalSyncBridgeService`, `LocalSyncSessionManager`).

---

### 2. Process Ownership, Foreground Service, & Multi-Process `:xrplayer` Bridge

Android XR runs `XrPlayerActivity` in a separate `android:process=":xrplayer"` and calls `Process.killProcess(myPid())` on exit, while Beam and TV players run inside the main app process. To keep sessions, hotspots, and open sockets alive across Activity recreations (foldable fold/unfold), episode browsing, and `:xrplayer` restarts, **all network, hotspot, server, discovery, and session ownership stays in the main app process inside `LocalSyncSessionService`**.

```text
┌─────────────────────────── Main App Process ────────────────────────────┐
│                                                                         │
│  Shell & Home UI (:shell:beam / :shell:tv / XR Home / Unconfigured)     │
│    └─ Join Watch Together / Host Lobby ◄──► LocalSyncSessionManager     │
│                                                    │                    │
│  LocalSyncSessionService (ForegroundService: connectedDevice)           │
│    ├─ Host: LocalOnlyHotspotReservation (Beam), LocalSyncHttpServer,    │
│    │        LocalSyncWsServer (Java-WebSocket), NsdManager advertiser   │
│    ├─ Guest: WifiNetworkSpecifier NetworkCallback (Beam), NsdManager    │
│    │         browser + 2.5 s probe, Guest WSS client                    │
│    ├─ Power: WifiLock (low-latency) + bounded PARTIAL_WAKE_LOCK         │
│    ├─ Guards: AppLockObserver (5-min grace) + UsbObjectReader detach    │
│    └─ Persistent notification ("Watch Together · N connected · End")    │
│             │                                      ▲                    │
│             │ In-process bridge                    │ In-process         │
│             ▼ (Beam & TV)                          ▼                    │
│  LocalSyncPlayerCoordinator             LocalSyncBridgeService          │
│  (:player:local PlayerViewModel)        (Messenger + DeathRecipient)    │
└────────────────────────────────────────────────────┬────────────────────┘
                                                     │ Bidirectional IPC
                                                     │ MSG_UI_SNAPSHOT
                                                     │ MSG_UI_ACTION
                                                     │ Playback Cmds/Events
                                                     ▼
┌──────────────────────────── :xrplayer Process ──────────────────────────┐
│  LocalSyncBridgeIpcClient (IBinder.DeathRecipient)                      │
│    ├─ XR Guest: receives {hostUrl, spki, sessionToken} via              │
│    │            MSG_UI_SNAPSHOT; streams directly into RAM-only         │
│    │            OkHttpDataSource over XR LAN / system Wi-Fi             │
│    ├─ XR Host: forwards StartHost(uri, metadata, externalSubs) + SAF    │
│    │           read grant via MSG_UI_ACTION / service Intent to main    │
│    └─ Drives XR PlayerViewModel, SpatialDialog UI, & telemetry overlay  │
└─────────────────────────────────────────────────────────────────────────┘
```

*   **`LocalSyncPlayerBridge` interface:** Exposes symmetric session commands (`loadItem`, `prepareBarrier`, `startAtMonotonicMs`, `pause`, `seekTo`, `setSpeedMultiplier`, `endSession`), session UI actions (`startHost`, `approvePeer`, `rejectPeer`, `setBtNudgeMs`, `keepWaiting`, `continueSolo`, `leave`), state/telemetry streams (`uiState`, `statsSnapshot`), and player events (`onUserPlay`, `onUserPause`, `onUserSeek`, `onUserSkipIntro`, `onUserSelectItem`, `onInterruption`, `onBufferingChanged`, `onItemEnded`, `onDecoderUnsupported`, `onPositionSample`).
*   **Beam & TV (main app process):** Bind directly in-process via Hilt singleton `LocalSyncSessionManager`.
*   **Android XR (`:xrplayer`):** Bind via `LocalSyncBridgeIpc` (`Messenger` + `IBinder.DeathRecipient`, mirroring [SplitAvBridgeIpc.kt](../../player/core/src/main/java/dev/jdtech/jellyfin/player/core/splitav/SplitAvBridgeIpc.kt)). On Android XR, Guests connect over LAN or Android XR system Wi-Fi settings—never `WifiNetworkSpecifier`—eliminating cross-process `Parcelable Network` forwarding. Because Guest buffering is RAM-only, `:xrplayer` simply instantiates a pinned `OkHttpDataSource.Factory` from the forwarded `{ hostUrl, spki, sessionToken }` credentials in `MSG_UI_SNAPSHOT` (zero disk cache, zero SQLite cross-process locking, zero loopback proxy). `MSG_UI_ACTION` sends Watch Together `SpatialDialog` actions (including XR Host `StartHost` with SAF URI grant forwarded via service `Intent`) back to the main app process.
*   **`targetSdk 36` Foreground Service (FGS) lifecycle:** `LocalSyncSessionService` declares `android:exported="false"` and `android:foregroundServiceType="connectedDevice"` (not `mediaPlayback`, since the service does not host a `MediaSession`, and never `dataSync`, avoiding Android 15/16's 6-hour rolling quota). Both Host and Guest sessions run under this FGS while paired or connected, stopping automatically when the session ends.

---

### 3. Network Underlays, Socket Binding, & Dual Pairing

The sync server is decoupled from IP provisioning behind a `LinkTransport` abstraction supporting two underlays:

1.  **Same Wi-Fi (Home, Hotel, Travel Router, TV, XR):**
    *   Host resolves its active physical LAN IPv4 address, binds both HTTPS and WSS servers directly to that `InetAddress` on ephemeral ports (preventing exposure on cellular or VPN interfaces), and advertises `_spatialfin-watch._tcp` via Android `NsdManager` (TXT records: `v=1`, `sid`, `name`, `pairMode=sas`).
    *   Guest discovers Hosts on LAN or enters manual `IP:port`. Before committing to Same Wi-Fi, Guest runs a **2.5 s TCP/TLS probe** against the Host. If packets time out (indicating AP/client isolation on cruise or hotel Wi-Fi), Guest immediately reports *"This Wi-Fi blocks direct connections"* and prompts the pair to switch to **Direct Offline Connection** on a phone/tablet Host.
    *   **Commit-Reveal SAS + Host Approval (Zero D-Pad Typing, MITM-Resistant):** Because a static 4-hex fingerprint can be collided offline in `< 300 ms` and sending a plaintext PIN over unverified TLS leaks the PIN to an active LAN attacker, LAN pairing uses a non-blocking 3-step commit-reveal handshake accepted only while the Host's Watch Together lobby sheet is open (capped at 1 pending request per source IP and 3 pending total):
        1. Guest opens TLS (recording `tlsPeerSpki`), generates a 128-bit `clientNonce`, and sends `POST /v1/pair/start` with `{ deviceName, clientCommit = SHA-256(clientNonce) }`.
        2. Host responds immediately with `202 Accepted` and `{ pairId, serverNonce }` (128-bit CSPRNG).
        3. Guest sends `POST /v1/pair/confirm` with `{ pairId, clientNonce }`; Host verifies `SHA-256(clientNonce) == clientCommit`.
        4. Both devices independently derive a 6-character Crockford SAS (`XXX-XXX`, `30^6 ≈ 29.4 bits` using `PairingSecrets`'s 30-character alphabet) over `SHA-256("spatialfin-sas-v1" || tlsPeerSpki || sessionId || clientNonce || serverNonce)`.
        5. Guest displays `XXX-XXX` and polls `GET /v1/pair/status?pairId=...` (`202 Pending` / `200 Approved` / `403 Rejected` / `410 Expired`). Host displays *"Allow [Device Name]? Code: XXX-XXX"* and taps **Approve**; only then does Host return `{ peerId, sessionToken, wsPort }`, and Guest pins `tlsPeerSpki` for the session.
2.  **Direct Offline Connection (Cruise, Flight, Isolated Wi-Fi):**
    *   Host runs pre-flight checks (Wi-Fi enabled in Airplane Mode, no conflicting mobile tethering active, active VPN warning), verifies API-level permissions (`NEARBY_WIFI_DEVICES` on API 33+, or `ACCESS_FINE_LOCATION` + system Location enabled on API 31–32), snapshots current `NetworkInterface` IPv4 addresses, calls `WifiManager.startLocalOnlyHotspot()`, and reads `softApConfiguration`. `onStopped()` transitions the session to `ENDED`; `onFailed(reason)` shows an actionable recovery card.
    *   **Host IP Resolution:** Diffs `NetworkInterface` addresses before vs. after `onStarted()` (retrying up to 2 s for SoftAP IPv4 assignment), selecting the new non-loopback RFC 1918 IPv4 address (avoiding [PhysicalLanAddressResolver.kt](../../core/src/main/java/dev/jdtech/jellyfin/network/PhysicalLanAddressResolver.kt), which omits SoftAP interfaces, and alphabetical `wlan0` ties in [CalibrationServer.kt](../../fcast/session-ui/src/main/java/dev/spatialfin/fcast/session/calibration/CalibrationServer.kt)). Both HTTPS and WSS servers bind directly to this SoftAP IP.
    *   **Guest Connection & Zero Cellular Leak:** Guest runs a pre-flight check warning if an Always-On VPN is active, scans the dark-cabin-safe QR card inside SpatialFin using a single shared pure-ZXing CameraX scanner (`QrCodeDecoder.decodeYuv`, zero ML Kit), reads a one-card notice explaining Android's *"no internet"* sheet and temporary Wi-Fi pause (bracketed by `SystemModalGraceHook` with a 45 s Wi-Fi-picker timeout), and requests the AP via `ConnectivityManager.requestNetwork(WifiNetworkSpecifier)` with `NET_CAPABILITY_INTERNET` explicitly removed from `NetworkRequest.Builder` and WPA2 vs. WPA3-SAE passphrase selected from QR `secType` (plus optional `bssid`).
    *   **Authoritative Host IP Fallback & Dynamic `Network` Reconnects:** In `NetworkCallback.onLinkPropertiesChanged`, Guest validates the QR IP and falls back to the IPv4 default-route gateway or DHCP server address if SoftAP subnet addressing changed. On `onAvailable`/`onLost`, Guest updates an `AtomicReference<Network?>` and evicts idle OkHttp pool connections so RF reconnects that allocate a new Android `netId` never wedge on a stale `Network` reference.
    *   **Fixed `GuardedSocketFactory` Routing:** Update [SafeUrlPolicy.kt](../../data/src/main/java/dev/jdtech/jellyfin/network/SafeUrlPolicy.kt) so `withSsrfGuard(...)` and `newBuilderWithSsrfGuard(...)` accept an optional `networkBinder` (included in `GuardedSocketFactory.equals`/`hashCode`) invoked right before `super.connect()`. Guest builds a dedicated per-session `OkHttpClient` with Server-Side Request Forgery (SSRF) protection (`PRIVATE_LAN_ONLY`, `Proxy.NO_PROXY`, `maxRedirects = 0`, blocking CGNAT `100.64.0.0/10`, link-local `169.254/16`, and `fe80::`), dynamic `networkBinder`, and a pinned SPKI `X509TrustManager` + `HostnameVerifier` that skips wall-clock `notBefore`/`notAfter` validity checks (preventing failures under offline clock skew).

**QR Pairing Payload Schema (JSON, compact keys):**

```json
{
  "v": 1,
  "minSupportedVersion": 1,
  "mode": "hotspot",
  "sid": "8f3c...9a",
  "ssid": "AndroidShare_4821",
  "psk": "k9m2-p7x4-...",
  "secType": "WPA3_SAE",
  "bssid": "02:1a:11:f0:12:34",
  "ip": "192.168.43.1",
  "port": 49152,
  "spki": "<base64url-sha256-spki>",
  "sec": "<128-bit-base64url-lobby-pair-secret>"
}
```

*(For QR joins, `sec` remains valid while the Host's Watch Together lobby is open—allowing up to 4 Guests to scan sequentially—and rotates on Host tap or clears when the lobby closes. Returning Guests reconnect using their issued `sessionToken` without re-pairing.)*

---

### 4. Ephemeral TLS, Keep-Alive HTTPS Range Server, & Bundled WSS Control Server

*   **Per-Session Ephemeral TLS:** At session start, Host generates an ephemeral EC P-256 keypair and self-signed X.509 certificate in memory using `bcprov-jdk18on` + `bcpkix-jdk18on` (zero keystore writes) and computes its SHA-256 SPKI fingerprint (sharing SPKI helpers from [SendspinAvrTlsPinning.kt](../../fcast/src/main/java/dev/jdtech/jellyfin/cast/adapter/sendspinavr/SendspinAvrTlsPinning.kt)).
*   **Dual-Port Bound Host Servers (Zero QR Bloat):**
    *   **Control WSS (`LocalSyncWsServer`):** Reuses already-bundled `Java-WebSocket` (`WebSocketServer` + `DefaultSSLWebSocketServerFactory`) bound directly to the active SoftAP or LAN `InetAddress` on an ephemeral `wsPort` returned inside `/v1/pair/*` responses. Validates `X-SyncPlay-Token` (constant-time `MessageDigest.isEqual`) during handshake and uses NIO non-blocking per-client queues so one slow peer never stalls broadcasts or starves HTTP media slots.
    *   **Media & Pairing HTTPS (`LocalSyncHttpServer`):** Compact `SSLServerSocket` bound to the same `InetAddress` supporting HTTP/1.1 `Connection: keep-alive` (avoiding repeated EC P-256 handshakes on seeks and episode transitions), buffered request-head reads bounded by a 5 s cumulative handshake/header deadline (preventing slowloris attacks) and 8 KiB / 32-header caps (`431` on overflow), and per-IP pairing rate limiting (locking out only the offending source IP without rotating Host secrets for other Guests):
        *   `POST /v1/pair/qr`: Authenticated via lobby-scoped QR `sec`; returns `{ peerId, sessionToken, wsPort }`.
        *   `POST /v1/pair/start`, `POST /v1/pair/confirm`, `GET /v1/pair/status`: Non-blocking commit-reveal LAN pairing flow returning `{ peerId, sessionToken, wsPort }` once approved.
        *   `GET /v1/manifest`: Authenticated via `X-SyncPlay-Token`; returns queue metadata, opaque media IDs, track language labels, chapters, and `encryptedAtRest` flag.
        *   `HEAD` & `GET /v1/media/{opaqueId}/stream.{ext}`: Authenticated via `X-SyncPlay-Token` header only (added to `SafeUrlPolicy.SENSITIVE_HEADERS`, never in URL query strings so [PlayerViewModel.kt](../../player/local/src/main/java/dev/jdtech/jellyfin/player/local/presentation/PlayerViewModel.kt) never logs secrets). Reuses strict 64-bit `parseRangeStrict` extracted from [NetworkStreamProxy.kt](../../data/src/main/java/dev/jdtech/jellyfin/network/NetworkStreamProxy.kt) (`Accept-Ranges: bytes`, `206 Partial Content`, `416 Range Not Satisfiable`, `ETag` + `If-Range` tied to `mediaRevision`, real container MIME type). Guest `OkHttp` retries automatically on `EOFException`/`ProtocolException` after idle-socket closes.
        *   `GET /v1/media/{opaqueId}/sub/{idx}.{ext}`: Serves locally readable external sidecar subtitle files (`file://`, `content://`, `spatialfin-usb://`) with explicit MIME (`text/x-ssa`, `application/x-subrip`, `text/vtt`). Never forwards unreachable remote Jellyfin URLs.
        *   `GET /v1/media/{opaqueId}/fonts.bundle`: Serves all MKV font attachments extracted once in memory via injected `MkvFontExtractor` ([MatroskaAttachmentExtractor.kt](../../player/core/src/main/java/dev/jdtech/jellyfin/player/core/subtitles/MatroskaAttachmentExtractor.kt), bounded to 64 files / 64 MiB shared across peers) in a single batched length-prefixed binary response (eliminating up to 64 per-font HTTP requests per Guest).
*   **Unified Source Adapter (`EncryptedLocalDataSourceFactory`):**
    *   **Plain & AES-256-CTR Jellyfin Downloads:** Served through injected `EncryptedLocalDataSourceFactory`. Verified in [ContentKeyManager.kt](../../settings/src/main/java/dev/jdtech/jellyfin/security/ContentKeyManager.kt) that `getDekOrNull()` returns defensive Data Encryption Key (DEK) copies, so `EncryptedLocalDataSource.close()` zeroing its local copy never affects the Host player. Upgrade `EncryptedLocalDataSource.read()` to reuse a clamped per-instance ciphertext buffer (eliminating per-read `ByteArray` allocations of ~2× stream bitrate) and zero it on `close()`. Gate eligibility with [DownloadFileAccess.kt](../../data/src/main/java/dev/jdtech/jellyfin/downloads/DownloadFileAccess.kt).
    *   **SAF `content://` & MediaStore:** Resolve exact 64-bit byte length upfront and verify random-access seekability via `Os.lseek(fd, 0, SEEK_CUR)` (rejecting non-seekable pipes/virtual streams and `UNKNOWN_LENGTH` providers before hosting). Forward read permission to `LocalSyncSessionService` via `Intent.data` + `FLAG_GRANT_READ_URI_PERMISSION`, checking `FLAG_GRANT_PERSISTABLE_URI_PERMISSION` before calling `takePersistableUriPermission`.
    *   **USB-C Encrypted Vault (`spatialfin-usb://`):** Served through `EncryptedLocalDataSourceFactory` → [UsbVaultDataSource.kt](../../player/core/src/main/java/dev/jdtech/jellyfin/player/core/security/UsbVaultDataSource.kt) (which already maintains a 512 KiB sequential read-ahead buffer) backed by [UsbObjectReader.kt](../../data/src/main/java/dev/jdtech/jellyfin/usb/UsbObjectReader.kt) (canonical scheme `spatialfin-usb` verified in [UsbVolumeUri.kt](../../data/src/main/java/dev/jdtech/jellyfin/usb/UsbVolumeUri.kt)). Subscribe to `UsbObjectReader.observeDetachEvents()` to pause the session and broadcast `SOURCE_DETACHED`.
    *   **Fail-Closed App Lock With Bounded Resume Grace:** `LocalSyncHttpServer` registers every accepted socket in `activeSockets` *before* checking `AppLockObserver.isLocked` (closing the check-then-act race). When `AppLockObserver` transitions to `LOCKED`, `ContentKeyManager.lock()` zeroes the DEK, all active HTTP media and manifest sockets close immediately, and new HTTP media requests receive `423 Locked`. The control WSS and opaque routing map remain open for a bounded 5-minute grace window broadcasting `PAUSED_INTERRUPTION(APP_LOCK)` so brief Host screen locks resume without re-pairing; remaining locked past 5 minutes terminates the session and clears the asset map.

---

### 5. Guest Playback Pipeline, RAM-Only Buffering, & Subtitle Preservation

```text
Host HTTPS Range Server (/v1/media/{id}/stream.{ext}, /sub/{idx}, /fonts.bundle)
         │  (Network-bound OkHttpClient + SPKI TLS pin + X-SyncPlay-Token)
         ├──────────────────────────────────────────────┐
         ▼ (Media & Sidecar Subs)                       ▼ (/fonts.bundle — memory only)
Guest OkHttpDataSource.Factory                  AssFontCoordinator
         │ (zero disk writes)                   (generalized memory-only spec ->
         ▼                                       libass RAM, zero disk cache)
Guest DefaultMediaSourceFactory (direct exoPlayer.setMediaSource in PlayerViewModel)
  └─ Preserves embedded MKV tracks + external sidecars (no Zlib stripping)
         │
         ▼
ExoPlayer + Bounded DefaultLoadControl
  ├─ minBuffer=30s, maxBuffer=60s, targetBufferBytes=64 MiB (TV) / 128 MiB (Beam & XR)
  └─ PlayerContentSource.LOCAL_SYNC_GUEST (zero progress writes, holds at EOF)
```

*   **RAM-Only Buffering & Zero Guest Disk Persistence:** Guests stream directly from `OkHttpDataSource.Factory` into ExoPlayer's `DefaultLoadControl(minBuffer = 30s, maxBuffer = 60s)` bounded by `setTargetBufferBytes` (`64 MiB` on Android TV to prevent OOM on 2–4 GB TVs; `128 MiB` on Beam phones and Android XR, holding ~40–85 s of forward video at 12–25 Mbps). Because zero media bytes ever hit Guest flash storage, encrypted-at-rest privacy holds by construction, `androidx-media3-database` is unnecessary, and `:xrplayer` process termination leaves zero orphaned SQLite tables or cache files.
*   **`PlayerContentSource.LOCAL_SYNC_GUEST` & `initializeLocalSyncGuest(...)`:** `PlayerContentSource` exposes declarative capability booleans (`persistsWatchProgress`, `exitsOnMediaEnd`, `allowsJellyfinRemoteControl`, `persistsLanguageOverrides`). `initializeLocalSyncGuest(...)` populates `PlayerViewModel.items` from the Host manifest (avoiding `playExternalStream()`, which leaves `items` empty and crashes inside `onMediaItemTransition()`), skips `ensureRemotePlaybackSessionReady()` (Jellyfin server-session keepalive) while retaining App Lock observation, gates inbound Jellyfin WebSocket remote-control collectors even when `boundSessionKey` (the active Jellyfin server-session binding) is null, disables watch-progress/outro writes, adaptive bitrate downgrade, transcode fallback, AniSkip segment auto-skip, subtitle cache prefetch, and `SeriesLanguageOverride` persistence (`PlayerTrackSelector`), preserves `currentMediaSourceStreams` track labels on item transitions, holds at EOF (guarding `onPlayWhenReadyChanged(END_OF_MEDIA_ITEM)` before `STATE_ENDED`), reports unsupported video profiles from `onTracksChanged`, suppresses fatal error dialogs during transient IO reconnects, and updates media items in place on TV without triggering `TvPlayerActivity.onNewIntent -> recreate()`.
*   **Subtitle & Font Pipeline Fixes:**
    *   `SideloadedSubtitleMediaSourceFactory` in [ZlibSubtitleExtractorsFactory.kt](../../player/core/src/main/java/dev/jdtech/jellyfin/player/core/extractor/mkv/ZlibSubtitleExtractorsFactory.kt) normally replaces the default Matroska extractor with `ZlibSubtitleExtractorsFactory` to strip embedded MKV tracks whenever remote Jellyfin sideloads external subtitles (and falls back to `PluginHttpDataSourceFactory`). For Guests, `PlayerViewModel` bypasses `SideloadedSubtitleMediaSourceFactory` completely by passing a session `DefaultMediaSourceFactory` directly to `exoPlayer.setMediaSource(...)` (preserving `experimentalParseSubtitlesDuringExtraction` and `loadErrorHandlingPolicy`, which also handles zlib-compressed MKV ASS tracks via Media3's default Matroska extractor). For Hosts playing local downloads with both embedded MKV ASS and external `.srt` sidecars, gate embedded-track stripping in `SideloadedSubtitleMediaSourceFactory` on a 1-field `MediaMetadata.extras` boolean (`replacesEmbeddedSubtitles = true` only for remote Jellyfin streams).
    *   Generalize [AssFontCoordinator.kt](../../player/core/src/main/java/dev/jdtech/jellyfin/player/core/subtitles/AssFontCoordinator.kt)'s existing memory-only `LocalMatroska` spec with `:player:core`-owned font metadata on [PlayerItem.kt](../../player/core/src/main/java/dev/jdtech/jellyfin/player/core/domain/models/PlayerItem.kt), branching on `LOCAL_SYNC_GUEST` *before* `isMatroskaCandidate` so Guest `.mkv` URLs fetch `/fonts.bundle` directly into `libass` memory without touching disk.
    *   Disable Guest access to Host/server-only player controls (**Quality**, **Source**, **Search Subtitles**, **Cast**, and local **Playback Speed**), while relocating **Stats for Nerds** out of the hidden **Quality** menu into the Watch Together / overflow sheet so Guest diagnostics remain accessible across Beam, XR, and TV.

---

### 6. Versioned Sync Protocol (`v = 1`), Clock Math, & State Machine

All WebSocket messages are UTF-8 JSON carrying `{ "v": 1, "minSupportedVersion": 1, "type": "...", "sessionId": "...", "peerId": "...", "stateEpoch": <long>, "commandId": "<uuid>" }` (parsed with unknown-field tolerance). Replacing `SyncPlayCoordinator`'s 1,500 ms wall-clock suppression timer with `(stateEpoch, commandId)` origin tracking eliminates feedback loops when buffering exceeds 1.5 s.

**Core Message Types (`@SerialName` discriminators):**

| Direction | `type` | Payload / Purpose |
| :--- | :--- | :--- |
| Guest → Host | `HELLO` | `deviceName`, `formFactor`, `supportedCodecs[]` (`mimeType` + MediaCodec profile/level tuples), `appVersion`, `capabilities[]` |
| Host → All | `SESSION_STATE` | `peers[]`, `state`, `pauseReason?`, `actorName?`, `activeItem?`, `stateEpoch` |
| Guest ↔ Host | `CLOCK_PING` / `CLOCK_PONG` | Monotonic `t1, t2, t3` (`SystemClock.elapsedRealtime()`); Guest records `t4` into `ClockOffsetEstimator` |
| Host → All | `LOAD_ITEM` | `itemSeq`, `mediaRevision`, `opaqueId`, `title`, `seriesInfo`, `durationMs`, `encryptedAtRest`, `mediaStreams[]`, `externalSubtitles[]`, `fontBundleUrl?`, `chapters[]` |
| Host → All | `PREPARE` | `barrierSeq`, `itemSeq`, `targetPosMs`, `playbackSpeed` (all peers seek paused & buffer) |
| Guest → Host | `READY` | `barrierSeq`, `codecSupported`, `unsupportedReason?` |
| Host → All | `START_AT` | `barrierSeq`, `targetPosMs`, `startHostMonoMs` (`hostNow + 350 ms`), `playbackSpeed` |
| Any → Host | `TRANSPORT_REQ` | `action` (`PLAY`, `PAUSE`, `SEEK`, `SKIP_INTRO`, `SELECT_ITEM`), `posMs?`, `reason` (`PauseReason`) |
| Guest → Host | `BUFFERING_STATE` | `buffering: Boolean`, `bufferedDurationMs: Long` |
| Any → Host | `LEAVE` | `reason` (`USER_EXIT`, `APP_TERMINATING`, `CODEC_UNSUPPORTED`) |
| Host → Peer | `COMMAND_REJECTED` | `commandId`, `code` (`STALE_EPOCH`, `INVALID_STATE`) |
| Host → All | `HEARTBEAT` (1 Hz) | `stateEpoch`, `playing`, `itemSeq`, `hostMediaPosMs`, `hostMonoMs`, `playbackSpeed` |

Unified `PauseReason` enum: `USER`, `BT_NOISY`, `AUDIO_FOCUS`, `BACKGROUNDED`, `SCREEN_LOCK`, `APP_LOCK`, `SOURCE_DETACHED`, `BUFFERING`, `PEER_DISCONNECTED`.

**Coordinated Start & Episode Handoff Flow:**

```text
Host                                              Guest(s)
 │── LOAD_ITEM (itemSeq, manifest, subs, fonts) ─────►│ (opens RAM-only OkHttpDataSource)
 │── PREPARE (barrierSeq=7, targetPosMs=0) ──────────►│ (seeks paused, pre-buffers)
 │◄─ READY (barrierSeq=7, codecSupported=true) ───────│
 │   [waits for Host STATE_READY + all Guests READY]  │
 │── START_AT (barrierSeq=7, startHostMonoMs=+350ms) ►│ (maps via θ -> Handler.postDelayed)
 │   [visual/PCM pipelines start within <= 50 ms]     │
 │── HEARTBEAT (1 Hz, hostMediaPosMs, hostMonoMs) ───►│ (3-band hysteresis drift check)
```

*   **NTP-Style Monotonic Clock Exchange:** 8-ping burst at 50 ms spacing on join (seeded from min-RTT samples in `ClockOffsetEstimator`), then 1 ping every 5 s. All timestamps use `SystemClock.elapsedRealtime()` so cruise ship timezone shifts never skew sync. Sign convention: `θ = hostMonoMs - guestMonoMs` (`hostTime ≈ guestTime + θ`).
*   **Three-Band Hysteresis Drift Controller:**
    *   `expectedPosMs = hostMediaPosMs + (guestMonoMs + θ - hostMonoMs) * hostSpeed + guestBtNudgeMs`.
    *   `driftMs = expectedPosMs - actualPosMs`, where `actualPosMs = exoPlayer.currentPosition`. Because [AudioSyncOffsetSink.kt](../../player/core/src/main/java/dev/jdtech/jellyfin/player/core/audio/AudioSyncOffsetSink.kt) already shifts `exoPlayer.currentPosition` backward by `|audioOffsetMs|` when a user sets a negative local Bluetooth lip-sync offset (`audioOffsetMs < 0`), `exoPlayer.currentPosition` already equals viewer-perceived video/heard-audio presentation time and is compared directly without undoing `AudioSyncOffsetSink`.
    *   A 1 Hz exponentially weighted moving average (`smoothedDrift`) filters single-sample Wi-Fi jitter.
    *   **Zone 1 (Hold, `|smoothedDrift| <= 120 ms`):** Exact `hostSpeed` (unresampled PCM output with ExoPlayer `SonicAudioProcessor` bypassed).
    *   **Zone 2 (Gentle Catch-Up, `120 ms < |smoothedDrift| <= 1500 ms`):** Apply `±2.5%` relative to `hostSpeed` (`hostSpeed * 0.975` or `hostSpeed * 1.025`) until `|smoothedDrift| <= 40 ms`, then lock back to `hostSpeed`. Automatically disabled on non-PCM HDMI passthrough sinks (read from `AudioSubtitleSyncController.isCurrentFormatPcm`; passthrough holds until Zone 3).
    *   **Zone 3 (Hard Seek, `|smoothedDrift| > 1500 ms`):** Issue lead-compensated `seekTo` gated by an explicit 3 s cooldown timer inside `ThreeBandDriftController`, or trigger a fresh `PREPARE -> START_AT` barrier if multiple peers drift.
*   **State Machine & Interruption Policy:**
    *   States: `IDLE` → `LOBBY` → `PREPARING_BARRIER` (10 s timeout banner offering **Retry barrier** / **Play without lagging peer**) → `SCHEDULED_START` → `PLAYING` ↔ `COASTING_RECONNECT` / `PAUSED_USER` / `PAUSED_INTERRUPTION(peerId, reason)` / `BUFFERING_WAIT(waitingPeerIds)` / `RECONNECTING(graceUntilMs)` → `ENDED`.
    *   **Non-Pausing `COASTING_RECONNECT` & Disconnect Grace:** Calibrated monotonic clocks drift `< 1 ms` over 10 s. When a Guest WebSocket drops during active playback while `bufferedDuration > 2 s` and `θ` is calibrated, both Host and Guest enter `COASTING_RECONNECT`—continuing playback through brief RF fades while showing a non-destructive inline *"Reconnecting…"* badge and reconnecting in the background. Playback transitions to paused `RECONNECTING` only if Guest `bufferedDuration` falls below `2 s`, either viewer initiates a transport action, or reconnection exceeds `10 s`. After `15 s` disconnected, Host gets **Keep waiting** or **Continue solo** (a dropped Guest can still rejoin later at the live timestamp).
    *   **Barrier & Epoch Safety:** `TRANSPORT_REQ(PLAY)` must match `req.stateEpoch == currentStateEpoch` (otherwise Host replies `COMMAND_REJECTED(STALE_EPOCH)`). `PREPARING_BARRIER` requires both Host `STATE_READY` and all connected Guests `READY` before issuing `START_AT`. Any state transition cancels pending `START_AT` runnables. If `START_AT` arrives on a Guest after `startHostMonoMs`, the Guest seeks forward by `(now - startHostMonoMs) * hostSpeed` and starts immediately.
    *   **Buffering Debounce & Resume:** Require 600 ms of sustained mid-playback `STATE_BUFFERING` before sending `BUFFERING_STATE(true)` and transitioning to `BUFFERING_WAIT`. Once all waiting peers send `BUFFERING_STATE(false)` and no peer is in `PAUSED_USER` or `PAUSED_INTERRUPTION`, Host resumes via a full `PREPARE -> READY -> START_AT` barrier (preventing `>= 600 ms` resume skew). If a peer remains stuck in `BUFFERING_WAIT` past 15 s, Host gets **Keep waiting** / **Continue solo**.
    *   **Audio, Control, & Lifecycle Interruption Hooks (`Beam`, `XR`, `TV`):** While Watch Together is active, wrap `MediaSession`'s player in a `ForwardingPlayer` so headset `MEDIA_PLAY`/`MEDIA_PAUSE`/`MEDIA_NEXT` route through `LocalSyncPlayerCoordinator` (blocking auto-unpause after interruptions); enable `setHandleAudioBecomingNoisy(true)`; explicitly call `player.pause()` on `AUDIOFOCUS_LOSS_TRANSIENT` (preventing `AudioFocusManager` from auto-resuming on `AUDIOFOCUS_GAIN`); disable Picture-in-Picture (PiP) auto-enter on background; bypass `BeamPlayerActivity` and `TvPlayerActivity`'s first-frame play gates (which otherwise defer play until first audio render); suppress `onResume()` auto-resume over a paused session; guard `BeamPlayerActivity.onStop()` with `!isChangingConfigurations` so fold/unfold configuration changes never pause playback; and suppress `SCREEN_LOCK` pause on Beam while external AR glasses are actively projecting (pausing with `BACKGROUNDED` if AR glasses disconnect).
    *   **Mutual Exclusion (`PlaybackSyncArbiter` in `:settings`):** Enforces mutual exclusion across Local Watch Together, Jellyfin Server SyncPlay (`SyncPlayCoordinator`), Split-A/V Theater Audio (`SplitAvController`), and inbound Jellyfin Remote Control. Attempting to start a conflicting mode rejects the start and displays a confirmation prompt offering to end the active session first.

---

### 7. Cross-Form-Factor UX & Offline Observability

*   **Unified Naming & Entry Points:** Consolidate player UI under **Watch Together** (**Nearby / Offline** and **Jellyfin Server** tabs inside one dialog/sheet across Beam, XR, and TV), visually separated from **Cast / Split A/V** and **Audio/Subtitle Delay**. Add a top-level **Join Watch Together** action to `:shell:beam` (including unconfigured welcome screen), XR Home / unconfigured welcome screen, and `:shell:tv` (including unconfigured setup screen) that remains accessible when offline or with zero configured Jellyfin servers.
*   **Form-Factor Pairing Matrix:**
    *   **Beam (Phone/Foldable):** Host via Direct Offline (dark-cabin QR card) or Same Wi-Fi (`NsdManager` + commit-reveal SAS approval + QR); Join via offline ZXing CameraX scan, LAN list + commit-reveal SAS, or manual IP + SAS.
    *   **Android XR:** Host/Join primarily via Same Wi-Fi (`SpatialDialog` + LAN list + commit-reveal SAS + Host QR display for phones); can also join a phone's hotspot via Android XR system Wi-Fi settings + LAN discovery or manual IP + SAS.
    *   **Android TV:** Host/Join via Same Wi-Fi Leanback D-pad UI (LAN list + commit-reveal SAS approval with zero D-pad text entry + Host QR display for phone Guests); zero camera or SoftAP dependency.
*   **Attribution & Diagnostics:** Pause overlay (`PlayerPauseOverlay` on Beam/TV and `PauseClockContent` on XR) displays plain attribution (*"Paused by [Name]"*, *"Waiting for [Name] (buffering…)"*, *"Paused — [Host] locked screen"*). `PlaybackStatsOverlay` adds a **Watch Together** section showing role, underlay, IP:port, peer count, RTT, monotonic offset `θ`, smoothed drift, playback speed multiplier, hard-seek count (30 s), HTTP byte throughput/error count, Guest RAM buffer duration, and last pause cause. Structured, secret-free `LocalSyncPlay` Timber logs (never printing passphrases, QR secrets, or `X-SyncPlay-Token`) route to SpatialFin's diagnostic log file tree ([LogFileTree.kt](../../app/unified/src/main/java/dev/spatialfin/LogFileTree.kt)), including `:xrplayer` log forwarding via `TX_FORWARD_DIAGNOSTICS_LINE` in [XrPlayerSessionService.kt](../../core/src/main/java/dev/jdtech/jellyfin/core/util/XrPlayerSessionService.kt).

## Alternatives Considered

### Alternative A: Pre-Download Content Onto Both Devices (Control-Only Sync)

*   **Pros**: Eliminates the embedded HTTP Range server, cuts Host battery and thermal draw roughly in half, avoids 2.4 GHz SoftAP bandwidth limits on 4K remuxes, and shrinks wireless traffic to sub-kilobyte control packets.
*   **Cons**: Forces every viewer to coordinate and pre-download the same movies and TV seasons onto every device before leaving home, duplicates storage usage across devices, and fails whenever someone wants to watch a video stored on only one phone or USB drive.
*   **Reason for Rejection**: High upfront coordination and storage duplication tax violates the primary single-device hosting goal. (An optional content-hashed local-copy short-circuit can be added later under `## Future Improvements` if dual-download overlap proves common.)

### Alternative B: Pixel Native Bluetooth LE Audio / Auracast Audio Sharing (or Dual-BT Transmitter)

*   **Pros**: Zero new SpatialFin code ($0 with LE Audio headsets on compatible phones, or ~$35 for a dual-Bluetooth transmitter dongle), hardware-level audio sync, and zero Wi-Fi or battery-draining media server overhead.
*   **Cons**: Forces both viewers to share one screen and identical audio language and subtitle tracks, does not work with Classic Bluetooth headphones unless using an external dongle, and provides no path for Android XR headsets or Android TV.
*   **Reason for Rejection**: Does not satisfy independent two-screen viewing, independent audio/subtitle track selection, or cross-form-factor playback across Beam, XR, and TV.

### Alternative C: Require a Pocket Travel Router Instead of Supporting Android `LocalOnlyHotspot`

*   **Pros**: Eliminates Android `LocalOnlyHotspot`, `WifiNetworkSpecifier` consent sheets, SoftAP IP discovery quirks, and at-sea 2.4 GHz `cfg80211` world-domain fallbacks by supplying a dedicated 5 GHz LAN subnet.
*   **Cons**: Requires carrying, powering, and configuring extra travel hardware every time two people want to watch together offline.
*   **Reason for Rejection**: Rejected as a hard prerequisite because phones can establish a direct offline link without extra hardware. A pocket travel router remains optional complementary hardware supported natively via the **Same Wi-Fi** underlay.

### Alternative D: Extend Jellyfin `SyncPlayCoordinator` or Reuse `CastSessionManager` / `FCastSplitAvEngine`

*   **Pros**: Shares existing player sync or casting discovery entry points without adding a new session service.
*   **Cons**: [SyncPlayCoordinator.kt](../../player/local/src/main/java/dev/jdtech/jellyfin/player/local/presentation/SyncPlayCoordinator.kt) depends on a live Jellyfin server WebSocket and server-owned queues (`PlayerContentSource.JELLYFIN`), and uses a 1,500 ms timer suppression window that oscillates under buffering. `CastSessionManager` (3,790 LOC) and `FCastSplitAvEngine` (948 LOC) assume single-screen handoff or muted video with remote AVR audio (`±8%` speed modulation that causes audible warble on Bluetooth headphones and breaks HDMI passthrough).
*   **Reason for Rejection**: Coupling incompatible server/casting lifecycles risks regressions across Jellyfin SyncPlay, FCast, and Theater Audio. Only `ClockOffsetEstimator` and strict HTTP Range parsing (`parseRangeStrict`) are extracted and shared.

### Alternative E: Place Local Watch Together Inside `:player:local` or `:fcast`

*   **Pros**: Avoids adding one Gradle module (`:localsync`) to [settings.gradle.kts](../../settings.gradle.kts).
*   **Cons**: `:fcast` is a zero-project-dependency wire-protocol leaf; adding `:data` couples public FCast framing to storage internals and risks Gradle cycles (`:player:core` depends on `:fcast`). Placing hosting, hotspot reservations, TLS servers, and LAN discovery inside `:player:local` couples network/service lifecycles to `PlayerViewModel` (3,452 LOC) and mixes Android service dependencies into the player ViewModel module.
*   **Reason for Rejection**: Violates module separation and increases long-term maintenance debt across form factors. A dedicated flavorless `:localsync` module keeps the dependency graph acyclic while injecting `EncryptedLocalDataSourceFactory` via DI.

### Alternative F: Wi-Fi Direct (`WifiP2pManager`) or Wi-Fi Aware (`WifiAwareManager`) as Primary Offline Underlay

*   **Pros**: Can maintain simultaneous Station (STA, cruise Wi-Fi) + peer-to-peer / Neighbor Awareness Networking (NAN) links without pulling the Guest off ship Wi-Fi.
*   **Cons**: `WifiP2pManager` suffers from unpredictable Group-Owner negotiation, extra runtime permissions, OS pairing dialogs, screen-off disconnects, and uneven OEM/XR stack support. `WifiAwareManager` lacks consistent support across non-Pixel Android devices and TVs.
*   **Reason for Rejection**: High Android platform flakiness for two-hour playback sessions when temporarily pausing ship Wi-Fi on the Guest via `LocalOnlyHotspot` + `WifiNetworkSpecifier` is more predictable across Android devices.

### Alternative G: Google Nearby Connections or `:setup`'s ML Kit Barcode Scanner

*   **Pros**: Offloads peer discovery/transport or QR scanning to prebuilt Google SDKs.
*   **Cons**: Introduces proprietary Google Play Services dependencies (`com.google.android.gms.*`, `com.google.mlkit:barcode-scanning`) into `:localsync` and offline QR flows. ML Kit also relies on Play Services Dynamite model downloads that can fail offline at sea if uncached.
*   **Reason for Rejection**: Breaks offline reliability at sea and violates the zero-added-Play-Services constraint for `:localsync`; replaced with standard Android Wi-Fi APIs and SpatialFin's existing pure-ZXing [QrBitmap.kt](../../core/src/main/java/dev/jdtech/jellyfin/core/util/QrBitmap.kt) and [QrCodeDecoder.kt](../../core/src/main/java/dev/jdtech/jellyfin/core/util/QrCodeDecoder.kt) + CameraX.

### Alternative H: Embedded Ktor Server or NanoHTTPD vs. Bundled `Java-WebSocket` + Compact HTTPS Range Server

*   **Pros**: Ktor Server or NanoHTTPD provide full-featured HTTP routing abstractions.
*   **Cons**: Ktor Server and NanoHTTPD add new third-party dependencies and R8/Kotlin compatibility surface for a narrow 6-route media/pairing server. Conversely, hand-rolling RFC 6455 WebSocket framing inside a raw single-port blocking `SSLServerSocket` duplicates NIO framing and risks slow-peer broadcast stalls and HTTP/WS semaphore starvation—whereas `org.java-websocket:Java-WebSocket:1.6.0` is already packaged into every APK by `:sendspin` and its Android XR R8 monitor-region issue is already resolved via pinned R8 `9.5.33` + `NEVER_INLINE` ([settings.gradle.kts](../../settings.gradle.kts)).
*   **Reason for Rejection**: Reject Ktor Server and NanoHTTPD; adopt already-bundled `Java-WebSocket` on an ephemeral control `wsPort` alongside a ~200-line keep-alive HTTPS Range + `/fonts.bundle` server bound to the active interface IP.

### Alternative I: Disk-Backed Encrypted `SimpleCache` + Active `CacheWriter` (and Disk Next-Episode Prefetch)

*   **Pros**: Could hold multi-minute read-ahead beyond RAM limits on 60–90 Mbps 4K remuxes and pre-cache Episode 2's opening segment to disk before Episode 1 finishes.
*   **Cons**: Media3 `CacheDataSource` is passive (caching only already-read bytes behind the playhead), so gaining forward RF tolerance beyond `DefaultLoadControl` requires writing a custom seek-cancellable active `CacheWriter`, a session-local `SQLiteOpenHelper` (to avoid `StandaloneDatabaseProvider`'s app-global `exoplayer_internal.db` table leaks and `:xrplayer` cross-process DB corruption), per-instance `AesCipherDataSink` scratch buffers, custom `CacheKeyFactory`, and startup orphan sweeps (~500+ LOC of stateful disk code). Any disconnect past 15 s already triggers the Host's **Keep waiting / Continue solo** prompt.
*   **Reason for Rejection**: Bounded RAM-only `DefaultLoadControl` (`64 MiB` TV / `128 MiB` Beam & XR, holding ~40–85 s at 12–25 Mbps) paired with non-pausing `COASTING_RECONNECT` absorbs transient 8–10 s wireless fades with zero disk I/O, zero SQLite cross-process hazards, and zero plaintext media bytes ever touching Guest flash.

### Alternative J: Cleartext HTTP on Shared LANs (TLS Only Later)

*   **Pros**: Skips self-signed certificate generation and SPKI `X509TrustManager` wiring.
*   **Cons**: Exposes media bytes, track metadata, and session tokens in cleartext to any other client on shared hotel, home, or non-isolated ship Wi-Fi.
*   **Reason for Rejection**: Adding `bcpkix-jdk18on` alongside existing `bcprov-jdk18on` enables per-session ephemeral EC P-256 TLS + SPKI pinning from the start without leaving LAN traffic unencrypted.

### Alternative K: Re-Hosting LAN SMB/NFS Shares Through a Host Device in v1

*   **Pros**: Lets a Host share an SMB/NFS NAS video directly over Watch Together without Jellyfin.
*   **Cons**: Hairpinning a LAN NAS stream through a Host phone doubles half-duplex Wi-Fi airtime and requires rewriting `SmbFileClient` and `NfsFileClient` into thread-safe exclusive-borrow pools with NFSv4 `stateid4` recovery plus a new `NetworkFileDataSource` so `MatroskaAttachmentExtractor` can read fonts.
*   **Reason for Rejection**: High engineering complexity and poor Wi-Fi airtime efficiency compared to Jellyfin Server Watch Together on a home LAN; deferred to `## Future Improvements`.

---

## Risks & Mitigations

*   **Multi-Peer Wireless Congestion (Hard Peer Cap):** Hosting raw 15–40 Mbps MKV streams to unlimited Guests saturates half-duplex Wi-Fi airtime and Host CPU/disk I/O. **Mitigation:** Enforce a hard protocol cap of **4 Guests (`<= 5` total devices)** and return `503 Session Full` beyond 4 Guests.
*   **Host Exit or Process Termination:** Because the Host owns the source media, hotspot, and TLS server, closing the Host app or stopping `LocalSyncSessionService` terminates media delivery for all Guests. **Mitigation:** Broadcast `LEAVE` before teardown when user-initiated, display a plain *"Host ended Watch Together"* banner on Guests (without triggering Jellyfin error dialogs), and release Guest Wi-Fi network leases so Guests return automatically to their previous Wi-Fi.
*   **Bluetooth A2DP Wake Jitter vs. Start-Barrier Accuracy:** Wireless Bluetooth A2DP headphones exhibit 80–200 ms of uncalibrated DAC wake-up and codec buffer jitter outside ExoPlayer's control. **Mitigation:** Calibrate the `<= 50 ms` start-barrier requirement explicitly to **visual and PCM audio pipeline alignment**, and expose the per-Guest `±25 ms` (range `±500 ms`) **Sync Nudge** so viewers can trim residual headset DSP delay in two taps.
*   **Asymmetric Wi-Fi Jitter & Clock Offset Bias:** Heavy downlink media traffic can skew one-way `CLOCK_PING`/`CLOCK_PONG` latency. **Mitigation:** `ClockOffsetEstimator` filters toward minimum-RTT samples and `ThreeBandDriftController` applies a 1 Hz EWMA with a `±120 ms` deadband so transient asymmetric RTT spikes do not cause speed oscillations.
*   **Host Font Memory Budget:** Extracting embedded MKV fonts per peer or per request could exhaust Host RAM (`4 × 64 MiB`). **Mitigation:** Extract MKV font attachments **once per active item** inside `LocalSyncAssetRegistry` (capped at 64 files / 64 MiB total), share the single in-memory bundle across all Guests via `/fonts.bundle`, and release it immediately when the active item changes or the session ends.
*   **Android XR `:xrplayer` Crash or Kill Recovery:** `XrPlayerActivity` exits via `Process.killProcess(myPid())` and may be killed independently of the main app process. **Mitigation:** `LocalSyncBridgeService` attaches `IBinder.DeathRecipient` to the `:xrplayer` client; an unexpected `:xrplayer` death pauses the group with `PEER_DISCONNECTED` (or terminates an XR-hosted session gracefully) rather than leaking an orphaned foreground service or hotspot.

---

## Non-Functional Requirements

### Security & Privacy

*   **Transport Encryption & Authentication:** Every Host session generates an ephemeral EC P-256 TLS certificate in memory (zero keystore writes) and pins its SHA-256 SPKI fingerprint via QR payload or 6-character Crockford commit-reveal SAS + Host approval (`< 1.4 × 10^-9` single-attempt online MITM probability). Both pairing flows exchange once for a 256-bit CSPRNG per-peer `sessionToken` and `wsPort`.
*   **Secret Hygiene & Path Isolation:** All authenticated HTTP and WebSocket endpoints accept `X-SyncPlay-Token` headers exclusively (registered in `SafeUrlPolicy.SENSITIVE_HEADERS`, verified via `MessageDigest.isEqual`, never placed in URL query strings or Timber logs). Media routes use opaque random per-session IDs (`/v1/media/{opaqueId}/...`); filesystem paths, SAF URIs, and Jellyfin tokens never cross the wire.
*   **SSRF & Maritime Roaming Protection:** Guest `OkHttpClient` enforces `PRIVATE_LAN_ONLY` (`Proxy.NO_PROXY`, `maxRedirects = 0`, blocking CGNAT `100.64.0.0/10`, `169.254/16`, and `fe80::`) and dynamic `networkBinder` (`AtomicReference<Network?>`) so SpatialFin's Guest sockets bind directly to the hotspot `Network` and cannot route over cellular roaming or a ship HTTP proxy.
*   **Zero Guest Disk Persistence & Fail-Closed Host Teardown:** Guests buffer exclusively in RAM (zero media bytes ever written to Guest flash). `LocalSyncSessionService` registers sockets before checking `AppLockObserver`, closes HTTP media sockets immediately with `423 Locked` on App Lock (holding control WSS for a bounded 5-minute resume grace), and pauses on USB detach.

### Performance, Battery, RF & Storage Economics

*   **Control-Plane Efficiency:** Steady-state Host `HEARTBEAT` runs at 1 Hz (`< 1 KiB/s`) and monotonic `CLOCK_PING` every 5 s (never Split-A/V's 20 Hz ticker) to protect Wi-Fi power-save and battery life.
*   **Host Memory & I/O Efficiency:** Reusing a clamped ciphertext buffer inside `EncryptedLocalDataSource.read()` eliminates per-read `ByteArray` allocations (~2× stream bitrate) under dual Host+Guest playback. USB vault hosting reuses `UsbVaultDataSource`'s existing 512 KiB sequential read-ahead buffer.
*   **Guest RAM Budget & Doze Survival:** `DefaultLoadControl` caps Guest forward RAM allocation at `64 MiB` on Android TV and `128 MiB` on Beam phones and Android XR (`minBuffer = 30s`, `maxBuffer = 60s`), preventing OOM on 2–4 GB TVs while absorbing 8–10 s RF fades via `COASTING_RECONNECT`. `LocalSyncSessionService` holds a low-latency `WifiLock` and a bounded `PARTIAL_WAKE_LOCK` so Wi-Fi Doze does not stall TCP connections when screens dim.

### Rollout, Backward Compatibility & Rollback Safety

*   **Zero Persistence Migration:** Local Watch Together stores zero persistent session rows, zero Guest cache files, and zero preferences read by `PlayerViewModel`—zero Room DB v19 schema changes and zero additions to [ArchitectureGuardsTest.kt](../../core/src/test/java/dev/jdtech/jellyfin/session/ArchitectureGuardsTest.kt)'s 15-key `:xrplayer` preference allowlist.
*   **Forward-Compatible Wire Contract:** QR payloads, `/v1/manifest`, and WebSocket `HELLO` frames carry `"v": 1`, `"minSupportedVersion": 1`, and `"capabilities"` arrays; clients ignore unrecognized JSON keys. Incompatible major versions fail fast with *"Update SpatialFin on both devices"*.
*   **Additive Core Changes & Zero Startup Footprint:** `UnifiedApplication` performs zero startup work for Local Watch Together. Changes to `SafeUrlPolicy` and `SideloadedSubtitleMediaSourceFactory` preserve existing defaults so non-Watch-Together playback, Split-A/V, and Jellyfin SyncPlay behavior remain unchanged.
*   **Build & Store Compliance:** `:localsync` ships `consumer-rules.pro` preserving `@Serializable` wire models and BouncyCastle EC/X.509 classes under R8 full mode (`isMinifyEnabled = true`); manifest marks optional hardware features (including `android.hardware.location` and `android.hardware.location.network` required by `ACCESS_FINE_LOCATION` on API 31–32) `android:required="false"` so the `tv` Play Store bundle passes device filtering; zero deprecated APIs so `.github/scripts/check-deprecations.sh` stays green.

---

## Additional Resources

*   [spatialfin-avr-reliability-and-auto-sync.md](./spatialfin-avr-reliability-and-auto-sync.md) — Prior SpatialFin patterns for monotonic clock sync, SPKI TLS pinning, and non-destructive recovery banners.
*   [unified-subtitle-engine-and-xr-spatial-subtitles.md](./unified-subtitle-engine-and-xr-spatial-subtitles.md) — `AssFontCoordinator`, `MatroskaAttachmentExtractor`, and `libass` font pipeline invariants.
*   [SyncPlayCoordinator.kt](../../player/local/src/main/java/dev/jdtech/jellyfin/player/local/presentation/SyncPlayCoordinator.kt), [SplitAvDrift.kt](../../fcast/session-ui/src/main/java/dev/spatialfin/fcast/session/SplitAvDrift.kt), [SplitAvPolicy.kt](../../fcast/session-ui/src/main/java/dev/spatialfin/fcast/session/SplitAvPolicy.kt), [SplitAvBridgeIpc.kt](../../player/core/src/main/java/dev/jdtech/jellyfin/player/core/splitav/SplitAvBridgeIpc.kt), [NetworkStreamProxy.kt](../../data/src/main/java/dev/jdtech/jellyfin/network/NetworkStreamProxy.kt), [SafeUrlPolicy.kt](../../data/src/main/java/dev/jdtech/jellyfin/network/SafeUrlPolicy.kt), [EncryptedLocalDataSource.kt](../../player/core/src/main/java/dev/jdtech/jellyfin/player/core/security/EncryptedLocalDataSource.kt), [SendspinAvrTlsPinning.kt](../../fcast/src/main/java/dev/jdtech/jellyfin/cast/adapter/sendspinavr/SendspinAvrTlsPinning.kt).

## Future Improvements

*   **LAN SMB/NFS Re-Hosting & Pooled Random-Access Handles:** Add exclusive-borrow `PooledRandomAccessHandle` pools with NFSv4 `stateid4` reopen in `SmbFileClient`/`NfsFileClient` and a `:player:core` `NetworkFileDataSource` if real users request re-hosting LAN NAS shares through a Host device.
*   **Shared `:data`-Layer USB Read-Ahead Slab Cache:** If real-device profiling shows dual Host+Guest reads over USB-C SCSI Bulk-Only Transport (BOT) outstripping `UsbVaultDataSource`'s existing 512 KiB buffer, wrap singleton `UsbObjectReader` in `:data` with a shared aligned read-ahead slab cache.
*   **Content-Hashed Local-Copy Short-Circuit & Multi-Peer Policy UI:** Add optional `{ serverId, itemId, mediaSourceId, byteLength, headTailDigest }` short-circuit detection, Host-only control lock (`hostControlLock`) UI for 3–5 peer sessions, RF-band bitrate headroom warnings, and USB low-battery notices.
*   **In-RAM Next-Episode Opening-Chunk Prefetch:** If measured episode-transition latency over keep-alive HTTPS exceeds 2 s, prefetch a bounded ~16 MiB opening segment of Episode `N+1` in RAM.
*   **Optional Wi-Fi Aware (Neighbor Awareness Networking, NAN) Underlay:** Once Android XR and non-Pixel Android OEMs support stable concurrent STA + Wi-Fi Aware data paths, adding a third `LinkTransport` implementation lets Guests stay connected to cruise Wi-Fi during playback without changing the sync engine or TLS servers.
*   **Optional Guest Watch-Progress Reconciliation:** For households where Guests have their own Jellyfin profiles on the same server, an opt-in setting could queue local Guest watch-progress sync back to Jellyfin when online again.
*   **Host-Assisted Remux/Transcode Fallback for Legacy TVs:** If an older Android TV lacks HEVC 10-bit or Dolby Vision Profile 7 hardware decode, Media3 Transformer or audio-only transcoding could eventually convert incompatible tracks instead of returning `PEER_CODEC_UNSUPPORTED`.
*   **Multi-File Local Folder Queueing:** Allow Hosts playing local MediaStore or SAF folders (outside Jellyfin downloads) to auto-queue sequential files in the same folder for multi-episode transitions.

---

## Detailed Implementation Plan

All changes are partitioned into three sequential, buildable milestones inside one unified file inventory so every milestone passes SpatialFin's build, lint, deprecation, and unit-test gates independently with colocated tests.

### Target Files to Create/Modify

#### Milestone 1 — Core Engine, Security, Dual-Port TLS/WSS Server, DI Root, & Transport (`:settings`, `:data`, `:localsync`, `:player:core`, `:app:unified`, Manifest/Gradle)

##### 1. `settings.gradle.kts` & `gradle/libs.versions.toml` (Modify)
*   **Type / Scope**: Gradle Build & Version Catalog Configuration
*   **Proposed Changes**: Register `include(":localsync")` in `settings.gradle.kts`. Add `androidx-media3-datasource = { module = "androidx.media3:media3-datasource", version.ref = "androidx-media3" }` (matching existing `androidx-media3 = "1.11.1"`) and `bcpkix-jdk18on = { module = "org.bouncycastle:bcpkix-jdk18on", version.ref = "bouncycastle" }` (matching existing `bcprov-jdk18on = "1.87"`) to `gradle/libs.versions.toml`.

##### 2. `localsync/build.gradle.kts` (Create)
*   **Type / Scope**: Gradle Module Build Configuration
*   **Proposed Changes**: Apply convention plugin `id("spatialfin.android.library")` (inheriting `staging` buildType, `compileSdkMinor`, `buildToolsVersion`, Java 21 `compileOptions`, and `unitTests.isIncludeAndroidResources = true`) along with `kotlin.serialization`, `kotlin.parcelize`, `ksp`, and `hilt`. Set `namespace = "dev.spatialfin.localsync"` and `consumerProguardFiles("consumer-rules.pro")`. Limit dependencies to `projects.settings`, `projects.data`, `libs.androidx.core`, `libs.kotlinx.coroutines.core`, `libs.androidx.media3.datasource`, `libs.androidx.media3.datasource.okhttp`, `libs.okhttp`, `libs.java.websocket`, `libs.bcprov.jdk18on`, `libs.bcpkix.jdk18on`, `libs.kotlinx.serialization.json`, `libs.hilt.android`, `ksp(libs.hilt.compiler)`, `libs.timber`, plus unit-test deps (`junit4`, `mockk`, `robolectric`, `turbine`, `kotlinx-coroutines-test`). Exclude `androidx-media3-database`, `libs.jmdns`, `libs.zxing.core`, `:fcast`, `:player:*`, `ExoPlayer`, Compose, and Play Services.

##### 3. `localsync/consumer-rules.pro` (Create)
*   **Type / Scope**: R8 / ProGuard Consumer Rules
*   **Proposed Changes**: Preserve all `@Serializable` wire models, companion `$$serializer` classes, and `@SerialName` annotations under `dev.spatialfin.localsync.protocol.**`, and add explicit `-keep` rules for `org.bouncycastle.asn1.x509.**`, `org.bouncycastle.cert.**`, and `org.bouncycastle.operator.jcajce.**` classes used by `EphemeralTlsContext` under R8 full mode (`libreRelease` / `libreStaging` / `tvRelease`).

##### 4. `localsync/src/main/AndroidManifest.xml` (Create)
*   **Type / Scope**: Library Manifest
*   **Proposed Changes**: Declare `LocalSyncSessionService` (`android:exported="false"`, `android:foregroundServiceType="connectedDevice"`).

##### 5. `app/unified/src/main/AndroidManifest.xml` (Modify)
*   **Type / Scope**: Application Manifest
*   **Proposed Changes**: Add permissions `android.permission.CHANGE_WIFI_STATE`, `android.permission.CHANGE_NETWORK_STATE`, `android.permission.NEARBY_WIFI_DEVICES` (`android:usesPermissionFlags="neverForLocation"`), `android.permission.ACCESS_FINE_LOCATION` (`android:maxSdkVersion="32"`), and `android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE`. Add `<uses-feature android:name="android.hardware.location" android:required="false" />` and `<uses-feature android:name="android.hardware.location.network" android:required="false" />` to prevent implicit `ACCESS_FINE_LOCATION` Play Store filtering on Android TV (`camera.any`, `wifi`, and `location.gps` already exist as `required="false"`).

##### 6. `settings/src/main/java/dev/spatialfin/unified/sync/PlaybackSyncArbiter.kt` (Create)
*   **Type / Scope**: Leaf Mutual-Exclusion Arbiter (`:settings`)
*   **Proposed Changes**: Create a zero-dependency Hilt `@Singleton` exposing `activeMode: StateFlow<ActiveSyncMode>` (`NONE`, `LOCAL_WATCH_TOGETHER`, `JELLYFIN_SYNCPLAY`, `SPLIT_AV`, `REMOTE_CONTROL`) and `tryAcquire(mode)` / `release(mode)`. Reject starting a conflicting mode and return the active conflicting mode so callers surface a confirmation prompt offering to end the active session first. Wire `SplitAvController` (`:fcast:session-ui`) and `RemoteControlSessionCoordinator` (`:core`) to check `PlaybackSyncArbiter` in-process in the main app process.

##### 7. `data/src/main/java/dev/jdtech/jellyfin/network/SafeUrlPolicy.kt` (Modify)
*   **Type / Scope**: Network Security / SSRF Policy
*   **Proposed Changes**:
    *   Add `"x-syncplay-token"` to `SENSITIVE_HEADERS`.
    *   Add an optional `networkBinder: ((Socket) -> Unit)? = null` parameter (defaulting to `null`) to `OkHttpClient.Builder.withSsrfGuard(...)`, `OkHttpClient.newBuilderWithSsrfGuard(...)`, and `GuardedSocketFactory`.
    *   Include `networkBinder` in `GuardedSocketFactory.equals` and `hashCode` to prevent OkHttp connection-pool collisions across different Android `Network` bindings.
    *   Inside `GuardedSocket.connect(endpoint, timeout)`, invoke `networkBinder?.invoke(this)` immediately after `validateEndpoint(...)` and before `super.connect(endpoint, timeout)`.
    *   Ensure Local Watch Together clients pass `maxRedirects = 0` to `SafeRedirectInterceptor` and add a helper validating Host target IPs strictly as RFC 1918 / IPv6 ULA while rejecting CGNAT `100.64.0.0/10`, `169.254.0.0/16`, and `fe80::/10`.

##### 8. `data/src/main/java/dev/jdtech/jellyfin/network/HttpRangeParser.kt` (Create) & `data/src/main/java/dev/jdtech/jellyfin/network/NetworkStreamProxy.kt` (Modify)
*   **Type / Scope**: Shared HTTP Range Utility
*   **Proposed Changes**: Extract strict 64-bit `parseRangeStrict(...)` (`bytes=N-M`, `bytes=N-`, `bytes=-N`, `416` handling) and buffered `readHttpRequestHead(...)` (max 8 KiB / 32 headers, configurable cumulative deadline) from `NetworkStreamProxy.kt` into `HttpRangeParser.kt` in `:data` so both `NetworkStreamProxy` and `LocalSyncHttpServer` share one tested parser.

##### 9. `data/src/main/java/dev/jdtech/jellyfin/sync/MonotonicSyncMath.kt` (Create), `data/src/main/java/dev/jdtech/jellyfin/security/PairingSecrets.kt` (Create), `fcast/session-ui/src/main/java/dev/spatialfin/fcast/session/SplitAvDrift.kt` (Modify), & `setup/src/main/java/dev/jdtech/jellyfin/setup/lan/PairingSecrets.kt` (Modify)
*   **Type / Scope**: Shared Pure Kotlin Clock Math & Pairing Alphabet
*   **Proposed Changes**: Move pure Android-free `ClockOffsetEstimator` into `data/src/main/java/dev/jdtech/jellyfin/sync/MonotonicSyncMath.kt` and keep a typealias in `SplitAvDrift.kt` (leave `DriftEstimator`, `BeaconFreshnessGate`, and `HardSeekRateLimiter` in `:fcast:session-ui`). Share the canonical 30-character Crockford alphabet (`PairingSecrets.kt`) from `:data` and delegate `:setup`'s `PairingSecrets` to it.

##### 10. `player/core/src/main/java/dev/jdtech/jellyfin/player/core/security/EncryptedLocalDataSource.kt` (Modify)
*   **Type / Scope**: Media3 Decryption DataSource
*   **Proposed Changes**: Replace per-`read()` double `ByteArray` allocations (`val ct = ByteArray(want)` and `cipher.update(ct, 0, n)`) with a lazily resized per-instance `ctBuffer`, clamping `want` to `MAX_CHUNK_BYTES = 128 * 1024`, decrypting via `cipher.update(ctBuffer, 0, n, buffer, offset)`, and zeroing `ctBuffer?.fill(0)` alongside `dek.fill(0)` on `close()`.

##### 11. `localsync/src/main/java/dev/spatialfin/localsync/protocol/LocalSyncProtocol.kt` (Create)
*   **Type / Scope**: Versioned Wire Schema (`v = 1`)
*   **Proposed Changes**: Define `@Serializable` wire models with `Json { ignoreUnknownKeys = true; encodeDefaults = true }`: `QrPairingPayload` (`v`, `minSupportedVersion`, `mode`, `sid`, `ssid`, `psk`, `secType`, `bssid?`, `ip`, `port`, `spki`, `sec`), `QrPairRequest`, `PairStartRequest` (`deviceName`, `clientCommit`), `PairStartResponse` (`pairId`, `serverNonce`), `PairConfirmRequest` (`pairId`, `clientNonce`), `PairStatusResponse` (`status`, `peerId?`, `sessionToken?`, `wsPort?`), `SessionManifest`, `HostedItemManifest`, `HostedStreamLabel`, `HostedSubtitleRef`, `HostedChapterRef`, `SupportedCodecTuple` (`mimeType`, `profile`, `level`), `PauseReason`, and sealed `SyncWsMessage` with explicit `@SerialName` discriminators (`HELLO`, `SESSION_STATE`, `CLOCK_PING`, `CLOCK_PONG`, `LOAD_ITEM`, `PREPARE`, `READY`, `START_AT`, `TRANSPORT_REQ`, `BUFFERING_STATE`, `LEAVE`, `COMMAND_REJECTED`, `HEARTBEAT`).

##### 12. `localsync/src/main/java/dev/spatialfin/localsync/engine/LocalSyncEngine.kt` & `ThreeBandDriftController.kt` (Create)
*   **Type / Scope**: Pure Kotlin State Machine & Drift Controller
*   **Proposed Changes**:
    *   Implement `LocalSyncEngine`: Host-authoritative peer-indexed state machine (`IDLE`, `LOBBY`, `PREPARING_BARRIER`, `SCHEDULED_START`, `PLAYING`, `COASTING_RECONNECT`, `PAUSED_USER`, `PAUSED_INTERRUPTION`, `BUFFERING_WAIT`, `RECONNECTING`, `ENDED`) capped at 4 Guests, `(stateEpoch, commandId)` echo suppression, `req.stateEpoch == currentStateEpoch` validation on `TRANSPORT_REQ(PLAY)` (returning `COMMAND_REJECTED(STALE_EPOCH)`), `PREPARING_BARRIER` gated on both Host `STATE_READY` and connected Guests `READY`, pending `START_AT` runnable cancellation on state changes, late `START_AT` forward seek, 10 s barrier timeout banner (**Retry barrier** / **Play without lagging peer**), non-pausing `COASTING_RECONNECT` while Guest `bufferedDuration > 2 s` and `θ` is calibrated (falling back to paused `RECONNECTING` if `< 2 s`, user acts, or `> 10 s`), 600 ms buffering debounce with `PREPARE -> READY -> START_AT` resume + 15 s escape hatch, and 15 s disconnect grace with **Keep waiting / Continue solo**.
    *   Implement `ThreeBandDriftController`: Use `ClockOffsetEstimator` (`θ = hostMonoMs - guestMonoMs`), compute `expectedPosMs = hostMediaPosMs + (guestMonoMs + θ - hostMonoMs) * hostSpeed + guestBtNudgeMs` and `driftMs = expectedPosMs - actualPosMs` directly against `exoPlayer.currentPosition` (never undoing `AudioSyncOffsetSink`), filter with a 1 Hz EWMA (`smoothedDrift`), hold exact `hostSpeed` inside `|smoothedDrift| <= 120 ms` (Zone 1), nudge `hostSpeed * (1 ± 0.025)` for `120–1500 ms` until `<= 40 ms` (Zone 2, disabled when `isPassthroughAudio = true`), and trigger hard seek above `1500 ms` gated by an explicit 3 s cooldown timer (Zone 3).

##### 13. `localsync/src/main/java/dev/spatialfin/localsync/hosting/EphemeralTlsContext.kt`, `LocalSyncAssetRegistry.kt`, `LocalSyncHttpServer.kt`, & `LocalSyncWsServer.kt` (Create)
*   **Type / Scope**: Embedded Ephemeral TLS, Keep-Alive HTTPS Range Server, & Bundled WSS Control Server
*   **Proposed Changes**:
    *   Implement `EphemeralTlsContext`: Generate in-memory EC P-256 keypair and self-signed X.509 certificate via `bcprov-jdk18on` + `bcpkix-jdk18on`, expose `SSLContext` / `SSLServerSocketFactory`, compute SHA-256 SPKI base64url pin (reusing shared SPKI helper logic), and implement commit-reveal 6-character Crockford SAS derivation (`Crockford6(SHA-256("spatialfin-sas-v1" || tlsPeerSpki || sessionId || clientNonce || serverNonce))`).
    *   Implement `LocalSyncAssetRegistry`: Hold injected `HostMediaDataSourceProvider` and `MkvFontExtractor`, map opaque random per-session IDs to playable `Uri`, resolved 64-bit length (`File.length`, `AssetFileDescriptor.length`, `OpenableColumns.SIZE`, `UsbObjectReader.stat`), MIME type, local-only sidecar subtitles, single-extraction in-memory `/fonts.bundle` byte payload (capped at 64 files / 64 MiB), and `mediaRevision`. Verify SAF `content://` seekability via `Os.lseek(fd, 0, SEEK_CUR)` (rejecting non-seekable streams before hosting), check `FLAG_GRANT_PERSISTABLE_URI_PERMISSION` before taking persistable grants, and enforce `DownloadFileAccess.isReadableFile()`.
    *   Implement `LocalSyncHttpServer`: Bind `SSLServerSocket` directly to the resolved SoftAP or LAN `InetAddress` on an ephemeral port; register each accepted socket in `activeSockets` *before* checking `AppLockObserver.isLocked`; support HTTP/1.1 `Connection: keep-alive`, `BufferedInputStream` with a 5 s cumulative handshake/header deadline, `HttpRangeParser`, constant-time `X-SyncPlay-Token` verification, lobby-scoped `POST /v1/pair/qr`, non-blocking commit-reveal `/v1/pair/start`, `/v1/pair/confirm`, `/v1/pair/status` (capped at 1 pending/IP, 3 total, per-IP failure lockout without rotating Host secrets), `HEAD`/`GET` Range (`206`/`416`, `ETag`/`If-Range`, `tcpNoDelay = true`, `SO_SNDBUF = 256 KiB`, 128 KiB copy buffer), `/sub/{idx}.{ext}`, and batched `/fonts.bundle`. On `AppLockObserver.LOCKED`, immediately close all active HTTP sockets and return `423 Locked`.
    *   Implement `LocalSyncWsServer`: Extend bundled `Java-WebSocket` `WebSocketServer` with `DefaultSSLWebSocketServerFactory` bound to the same `InetAddress` on an ephemeral `wsPort` (returned in `/v1/pair/*` responses), validate `X-SyncPlay-Token` in `onWebsocketHandshakeReceivedAsServer`, and leverage NIO non-blocking per-client queues for 1 Hz heartbeats and control broadcasts.

##### 14. `localsync/src/main/java/dev/spatialfin/localsync/transport/LocalHotspotManager.kt`, `LocalSyncGuestConnector.kt`, `LocalLanDiscovery.kt`, & `PairingCodec.kt` (Create)
*   **Type / Scope**: Underlay Transport, Discovery, & QR/SAS Codec
*   **Proposed Changes**:
    *   Implement `LocalHotspotManager`: Run pre-flight checks (Wi-Fi on in Airplane Mode, active tethering, active VPN), gate API 31–32 (`ACCESS_FINE_LOCATION` + `LocationManager.isLocationEnabled()`) vs. API 33+ (`NEARBY_WIFI_DEVICES`), snapshot `NetworkInterface` RFC 1918 IPv4s, call `WifiManager.startLocalOnlyHotspot()`, read `softApConfiguration` (including `securityType` → `WPA2` | `WPA3_SAE` and optional `bssid`), diff post-start interfaces (2 s retry loop) to select the SoftAP IPv4, and handle `onStopped()` / `onFailed(reason)`.
    *   Implement `LocalSyncGuestConnector`: Run Guest Always-On VPN pre-flight check (`NetworkCapabilities.TRANSPORT_VPN`), handle Same Wi-Fi 2.5 s TCP/TLS isolation probe, execute `ConnectivityManager.requestNetwork(WifiNetworkSpecifier)` with `.removeCapability(NET_CAPABILITY_INTERNET)`, WPA2/WPA3 passphrase dispatch from `secType`, and 45 s timeout, apply `LinkProperties` IPv4 gateway / DHCP fallback, update an `AtomicReference<Network?>` + `connectionPool.evictAll()` on `onAvailable`/`onLost`, and build per-session `OkHttpClient` (`UrlTargetPolicy.PRIVATE_LAN_ONLY`, `maxRedirects = 0`, RFC 1918/ULA excluding CGNAT `100.64.0.0/10`, dynamic `networkBinder`, SPKI `X509TrustManager` skipping wall-clock expiry + `HostnameVerifier`, `X-SyncPlay-Token` header, and retry on idle `EOFException`/`ProtocolException`).
    *   Implement `LocalLanDiscovery`: Advertise and browse `_spatialfin-watch._tcp` exclusively via Android `NsdManager`.
    *   Implement `PairingCodec`: Encode/decode compact JSON `QrPairingPayload` (version + flavor diagnostics) and validate 6-character Crockford SAS codes via `:data`'s shared 30-character `PairingSecrets`.

##### 15. `localsync/src/main/java/dev/spatialfin/localsync/service/LocalSyncSessionService.kt`, `LocalSyncSessionManager.kt`, & `LocalSyncPlayerBridge.kt` (Create)
*   **Type / Scope**: Main-App-Process Foreground Service & Session Coordinator
*   **Proposed Changes**:
    *   Implement `LocalSyncSessionService`: Main-app-process `Service` (`connectedDevice`) owning Host `LocalOnlyHotspotReservation`, Guest `NetworkCallback` lease, `LocalSyncHttpServer`, `LocalSyncWsServer`, `LocalLanDiscovery`, `WifiLock(WIFI_MODE_FULL_LOW_LATENCY)`, bounded `PARTIAL_WAKE_LOCK`, `AppLockObserver` media-socket kill switch + 5-minute control-plane grace timer, `UsbObjectReader.observeDetachEvents()` pause handler, ongoing notification (*"Watch Together · N connected · End"* with Stop `PendingIntent`), and SAF `FLAG_GRANT_READ_URI_PERMISSION` retention.
    *   Implement `LocalSyncSessionManager`: Hilt `@Singleton` coordinating `PlaybackSyncArbiter`, session state `StateFlow<LocalSyncUiState>`, commit-reveal SAS approvals, peer roster, Host/Guest transitions, and live telemetry snapshot (`LocalSyncStatsSnapshot`).
    *   Implement `LocalSyncPlayerBridge`: Narrow symmetric bidirectional interface consumed by `:player:local` (in-process on Beam/TV; IPC proxy on XR).

##### 16. `app/unified/build.gradle.kts` (Modify) & `app/unified/src/main/java/dev/spatialfin/di/LocalSyncModule.kt` (Create)
*   **Type / Scope**: App DI Wiring (Milestone 1 — Zero Startup Work in `UnifiedApplication`)
*   **Proposed Changes**: Add `implementation(projects.localsync)` to `app/unified/build.gradle.kts`. Create `LocalSyncModule.kt` with `@Provides` constructing `EncryptedLocalDataSourceFactory` (from `Context`, `ContentKeyManager`, `UsbObjectReader`) to satisfy `HostMediaDataSourceProvider`, binding `MkvFontExtractor` to `MatroskaAttachmentExtractor`, and wiring `AppLockObserver` + `UsbObjectReader` into `:localsync`.

##### 17. Milestone 1 Unit & Integration Tests (Create)
*   **Type / Scope**: Automated JVM & Robolectric Tests (Milestone 1 Gate)
*   **Proposed Changes**:
    *   Create `data/src/test/java/dev/jdtech/jellyfin/network/SafeUrlPolicyNetworkBindingTest.kt`: Verify `GuardedSocketFactory` invokes `networkBinder` before `super.connect()`, includes `networkBinder` in `equals`/`hashCode`, rejects CGNAT `100.64.0.0/10` / public / link-local targets under `PRIVATE_LAN_ONLY`, enforces `Proxy.NO_PROXY` and `maxRedirects = 0`, and strips `x-syncplay-token`.
    *   Create `data/src/test/java/dev/jdtech/jellyfin/network/HttpRangeParserTest.kt`: Verify 64-bit `> 4 GiB` ranges, suffix/open ranges, malformed headers, `416`, 8 KiB / 32-header caps, and cumulative header timeout.
    *   Create `data/src/test/java/dev/jdtech/jellyfin/sync/MonotonicSyncMathTest.kt`: Verify `ClockOffsetEstimator` (`Long` uptime `> 2^31 ms`) and min-RTT outlier filtering.
    *   Create `localsync/src/test/java/dev/spatialfin/localsync/engine/LocalSyncEngineTest.kt` & `ThreeBandDriftControllerTest.kt`: Verify `PREPARE -> READY -> START_AT` (Host `STATE_READY` gate, late `START_AT`, runnable cancellation, 10 s timeout), `stateEpoch` validation on `PLAY`, `(stateEpoch, commandId)` echo rejection, `COASTING_RECONNECT` (coasting `> 2 s` buffer vs. pause on `< 2 s` / user action / `> 10 s`), 600 ms buffering debounce + barrier resume, interruption pause vs. user pause, 15 s disconnect grace + Continue solo, 4-Guest cap, Zone 1/2/3 hysteresis (`hostSpeed`), 3 s hard-seek cooldown, and HDMI passthrough Zone-2 bypass.
    *   Create `localsync/src/test/java/dev/spatialfin/localsync/hosting/LocalSyncServerTest.kt`: Verify ephemeral TLS SPKI pinning (including skewed wall-clock dates), commit-reveal SAS handshake & Host approval, per-IP lockout without rotating Host secrets, keep-alive `GET`/`HEAD` 206/416 + `ETag`/`If-Range`, SAF `Os.lseek` non-seekable rejection, sidecar subtitles, batched `/fonts.bundle`, `Java-WebSocket` WSS auth/broadcast, and App Lock socket-registration TOCTOU + immediate `423 Locked` media teardown with 5-minute WSS grace.

---

#### Milestone 2 — Shared Player Integration, App Lock Grace, & Beam UI (`:settings`, `:core`, `:player:core`, `:player:local`, `:player:beam`, `:shell:beam`)

##### 18. `settings/src/main/java/dev/spatialfin/unified/applock/SystemModalGraceHook.kt` & `core/src/main/java/dev/jdtech/jellyfin/core/util/XrPlayerSessionService.kt` (Modify)
*   **Type / Scope**: App Lock Extended Modal Grace
*   **Proposed Changes**: Preserve SAM compatibility on `fun interface SystemModalGraceHook` while adding `SystemModalGraceState.acquireExtendedGrace(maxGraceMs: Long)` (`45_000L` for `WifiNetworkSpecifier` system confirmation sheets; `20_000L` default for standard modals). Extend `TX_SET_PERMISSION_PROMPT_PENDING` in `XrPlayerSessionService.kt` to carry optional `maxGraceMs` and honor the scoped ceiling.

##### 19. `player/core/src/main/java/dev/jdtech/jellyfin/player/core/domain/models/PlayerContentSource.kt` & `PlayerItem.kt` (Modify)
*   **Type / Scope**: Domain Enum & Playback Item Model
*   **Proposed Changes**: Add `LOCAL_SYNC_GUEST` to `PlayerContentSource` with declarative capability properties (`persistsWatchProgress`, `exitsOnMediaEnd`, `allowsJellyfinRemoteControl`, `persistsLanguageOverrides`) and audit all exhaustive `when` branches across `:player:local`, `:player:beam`, `:player:xr`, and `:player:tv`. Add `:player:core`-owned `localSyncOpaqueId: String? = null` and `localSyncFontBundleUrl: String? = null` fields to `PlayerItem`.

##### 20. `player/core/src/main/java/dev/jdtech/jellyfin/player/core/extractor/mkv/ZlibSubtitleExtractorsFactory.kt` (Modify)
*   **Type / Scope**: Media3 MediaSource Factory (`SideloadedSubtitleMediaSourceFactory`)
*   **Proposed Changes**: Gate `ZlibSubtitleExtractorsFactory` inside `SideloadedSubtitleMediaSourceFactory.createMediaSource` (`#L95-L191`) on a 1-field `MediaMetadata.extras` boolean (`replacesEmbeddedSubtitles = true` only for remote Jellyfin streams) so Host local downloads preserve embedded MKV ASS subtitles alongside external `.srt` sidecars. Do not add Guest callback lambdas here (Guests bypass this factory via direct `exoPlayer.setMediaSource(...)` in `PlayerViewModel`).

##### 21. `player/core/src/main/java/dev/jdtech/jellyfin/player/core/subtitles/AssFontCoordinator.kt` (Modify)
*   **Type / Scope**: ASS Subtitle Font Pipeline
*   **Proposed Changes**: Generalize `AssFontSourceSpec.LocalMatroska` (memory-only, enforcing existing 64 files / 64 MiB / magic-byte budgets) so `specForPlayerItem(...)` branches on `item.contentSource == PlayerContentSource.LOCAL_SYNC_GUEST` *before* `isMatroskaCandidate` and invokes an injected suspend font-bundle fetcher for `item.localSyncFontBundleUrl` straight into `libass` memory (zero disk cache).

##### 22. `player/core/src/main/java/dev/jdtech/jellyfin/player/core/sync/AudioSubtitleSyncController.kt` & `player/core/src/main/java/dev/jdtech/jellyfin/player/core/audio/AudioPassthroughSinks.kt` + `AudioSyncOffsetSink.kt` (Modify)
*   **Type / Scope**: Audio Passthrough Detection
*   **Proposed Changes**: Publish `isCurrentFormatPcm: StateFlow<Boolean>` on `AudioSubtitleSyncController` updated by `AudioSyncOffsetSink` (wired inside `AudioPassthroughSinks.buildOverride`) so `LocalSyncPlayerCoordinator` reads HDMI passthrough state across TV, Beam, and XR without modifying drift position math.

##### 23. `player/local/build.gradle.kts` (Modify), `player/local/src/main/java/dev/jdtech/jellyfin/player/local/presentation/LocalSyncPlayerCoordinator.kt` (Create), `PlayerTrackSelector.kt` (Modify), & `PlaybackStatsCollector.kt` (Modify)
*   **Type / Scope**: Player-Layer Sync Coordinator, Track Selector, & Stats Collector
*   **Proposed Changes**:
    *   Add `implementation(projects.localsync)` to `player/local/build.gradle.kts`.
    *   Create `LocalSyncPlayerCoordinator`: Bridge `PlayerViewModel` and `LocalSyncPlayerBridge`, execute `PREPARE -> READY -> START_AT` via `Handler.postDelayed`, drive `ThreeBandDriftController` on 1 Hz heartbeats (reading `AudioSubtitleSyncController.isCurrentFormatPcm`), report `bufferedDurationMs` for `COASTING_RECONNECT`, persist Guest audio/subtitle language preferences across episode switches in memory, and construct Guest `DefaultMediaSourceFactory(guestOkHttpDataSourceFactory)` preserving `.experimentalParseSubtitlesDuringExtraction(true)` and `loadErrorHandlingPolicy`.
    *   Update `PlayerTrackSelector.kt` to skip `SeriesLanguageOverride` writes to `AppPreferences` when `!contentSource.persistsLanguageOverrides`.
    *   Define a `:player:local`-owned `LocalSyncPlaybackTelemetry` DTO (mirroring `GlassesPlaybackTelemetry`) inside `PlaybackStatsCollector.kt` so `:player:xr` and `:player:tv` compile cleanly in Milestone 2 without depending on `:localsync` yet.

##### 24. `player/local/src/main/java/dev/jdtech/jellyfin/player/local/presentation/PlayerViewModel.kt` (Modify)
*   **Type / Scope**: Shared Player ViewModel
*   **Proposed Changes**:
    *   Add `initializeLocalSyncGuest(manifest: HostedItemManifest, streamUri: String, externalSubtitles: List<ExternalSubtitle>, startPositionMs: Long, guestMediaSourceFactory: MediaSource.Factory)` populating `items`, setting `contentSource = LOCAL_SYNC_GUEST`, passing `guestMediaSourceFactory` directly to `exoPlayer.setMediaSource(...)`, gating inbound Jellyfin WebSocket collectors (`PlaybackSyncArbiter` + `contentSource.allowsJellyfinRemoteControl`), suppressing watch-progress/outro writes, adaptive-auto downgrade, Jellyfin transcode fallback, AniSkip `getSegments` & `segmentsAutoSkip`, `prefetchSubtitleCache`, and `ensureRemotePlaybackSessionReady()`.
    *   Preserve `currentMediaSourceStreams` inside `onMediaItemTransition` for `LOCAL_SYNC_GUEST` so track picker labels remain populated.
    *   Guard both `onPlayWhenReadyChanged(false, PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM)` and `STATE_ENDED` so `LOCAL_SYNC_GUEST` holds on the final frame (no `NavigateBack`) and Host waits for Guest barrier instead of auto-advancing prematurely.
    *   Emit `PEER_CODEC_UNSUPPORTED` from `onTracksChanged` (`NO_SUPPORTED_VIDEO_TRACK`) as well as `onPlayerError`, suppress fatal `uiState.playbackError` dialogs for transient `ERROR_CODE_IO_*` during Guest reconnection, disable Guest local playback speed controls, and forward user transport / interruption events to `LocalSyncPlayerCoordinator`.

##### 25. `core/src/main/java/dev/jdtech/jellyfin/core/presentation/components/PlayerPauseOverlay.kt` & `core/src/main/java/dev/jdtech/jellyfin/core/util/QrBitmap.kt` (Modify)
*   **Type / Scope**: Shared Pause Attribution Overlay & Dark-Cabin QR Generator
*   **Proposed Changes**: Add optional `statusBadge: String? = null` to `PlayerPauseOverlay` and `PauseClockContent` to render attribution (*"Paused by [Name]"*, *"Waiting for [Name] (buffering…)"*, *"Paused — [Host] locked screen"*). Add optional `backgroundColor: Int = Color.WHITE` and `margin: Int = 1` parameters to `QrBitmap.kt` to support dark-cabin `#D0D0D0` quiet zones.

##### 26. `player/beam/build.gradle.kts` & `shell/beam/build.gradle.kts` (Modify)
*   **Type / Scope**: Beam Module Dependencies
*   **Proposed Changes**: Add `implementation(projects.localsync)` to both modules. Add CameraX (`androidx-camera-core`, `androidx-camera-camera2`, `androidx-camera-lifecycle`, `androidx-camera-view`) exclusively to `player/beam/build.gradle.kts` (reused by `shell/beam`, which already depends on `player/beam`, zero ML Kit).

##### 27. `player/beam/src/main/java/dev/jdtech/jellyfin/player/beam/BeamPlayerActivity.kt` (Modify) & `player/beam/src/main/java/dev/jdtech/jellyfin/player/beam/LocalWatchTogetherSheets.kt` (Create)
*   **Type / Scope**: Beam Player Lifecycle, Shared QR Scanner, & Watch Together UI
*   **Proposed Changes**:
    *   Add `createIntentForLocalSyncGuest(...)` / `EXTRA_LOCAL_SYNC_GUEST` launch path so Guest launches do not `finish()` immediately.
    *   Configure `DefaultLoadControl.Builder().setBufferDurationsMs(30_000, 60_000, 2_500, 5_000).setTargetBufferBytes(128 * 1024 * 1024)` on `ExoPlayer.Builder` for Watch Together Guest sessions (RAM-only, zero disk cache).
    *   When Local Watch Together is active: wrap `MediaSession`'s player in a `ForwardingPlayer` blocking headset `MEDIA_PLAY` auto-unpause after interruptions; enable `setHandleAudioBecomingNoisy(true)`; call `player.pause()` explicitly on `AUDIOFOCUS_LOSS_TRANSIENT`; disable PiP auto-enter on background; bypass the first-frame play gate (`splitAvVideoRole || localSyncActive`); suppress `onResume()` auto-resume over a paused session and compose with `glassesSessionBinder.shouldRestorePlayWhenReadyOnResume` & `glassesSessionBinder.canTriggerWearAutoPause(syncPlayActive = ...)`; report `SCREEN_LOCK` / `BACKGROUNDED` in `onStop()` before `playWhenReady = false` (suppressing `SCREEN_LOCK` while AR glasses are projecting, and guarding `!isChangingConfigurations` so foldable fold/unfold never pauses playback or releases `MediaSession`/fonts).
    *   Wire `AssFontCoordinator` font-bundle fetcher, intercept transient Guest IO drops into an inline *"Reconnecting…"* banner, hide Host/server-only buttons on Guest (**Quality**, **Source**, **Search Subtitles**, **Cast**, **Playback Speed**), relocate **Stats for Nerds** into the overflow / Watch Together sheet when **Quality** is hidden, and expose Guest **Sync Nudge (±25 ms, range ±500 ms)**.
    *   Create `LocalWatchTogetherSheets.kt`: Unified **Watch Together** bottom sheet (**Nearby / Offline** and **Jellyfin Server** tabs replacing the standalone SyncPlay button), dark-cabin QR card (`#D0D0D0` quiet zone + scanner hint), ONE shared pure-ZXing CameraX + `QrCodeDecoder.decodeYuv` scanner composable (reused by `:shell:beam`), pre-prompt card for Android's *"no internet"* sheet (bracketed by `SystemModalGraceState.acquireExtendedGrace(45_000L)`), pre-flight warning cards (Wi-Fi off / tethering / VPN / API 31–32 Location off), LAN discovery + commit-reveal SAS approval sheet, and Host **Continue solo** reconnect banner.

##### 28. `shell/beam/src/main/java/dev/spatialfin/beam/BeamNavigationRoot.kt`, `BeamHomeScreen.kt`, & `BeamSetupScreens.kt` (Modify)
*   **Type / Scope**: Beam Shell Pre-Playback Join Entry Point (Authenticated, Offline, & Unconfigured)
*   **Proposed Changes**: Add top-level **Join Watch Together** action in `BeamNavigationRoot.kt`, `BeamHomeScreen.kt`, and `BeamSetupScreens.kt` (for `SessionMode.UNCONFIGURED` / offline users with zero Jellyfin servers), reusing `:player:beam`'s shared pure-ZXing CameraX scanner and LAN commit-reveal sheet to launch `BeamPlayerActivity.createIntentForLocalSyncGuest(...)`.

##### 29. Milestone 2 Unit & Integration Tests (Create)
*   **Type / Scope**: Automated JVM & Robolectric Tests (Milestone 2 Gate)
*   **Proposed Changes**:
    *   Create `player/core/src/test/java/dev/jdtech/jellyfin/player/core/extractor/mkv/SideloadedSubtitleMediaSourceFactoryTest.kt` (Create): Verify `replacesEmbeddedSubtitles = false` preserves embedded MKV tracks alongside external sidecars on Host local downloads while `true` preserves existing remote Jellyfin behavior.
    *   Create `player/local/src/test/java/dev/jdtech/jellyfin/player/local/presentation/LocalSyncPlayerCoordinatorTest.kt` (Create): Verify `LOCAL_SYNC_GUEST` writes zero progress/played state, skips `SeriesLanguageOverride`, preserves `currentMediaSourceStreams`, holds at EOF on `onPlayWhenReadyChanged(END_OF_MEDIA_ITEM)`, emits `PEER_CODEC_UNSUPPORTED` on `onTracksChanged`, and respects `PlaybackSyncArbiter` mutual exclusion.

---

#### Milestone 3 — Android XR (`:xrplayer` IPC), Android TV Leanback UI, CI Guards, & Docs (`:localsync`, `:player:xr`, `:player:tv`, `:shell:tv`, `:setup`, `:core`, CI/Docs)

##### 30. `localsync/src/main/java/dev/spatialfin/localsync/ipc/LocalSyncBridgeIpc.kt` (Create) & `localsync/src/main/java/dev/spatialfin/localsync/service/LocalSyncBridgeService.kt` (Create)
*   **Type / Scope**: Main App Process ↔ `:xrplayer` Symmetric Cross-Process Messenger IPC
*   **Proposed Changes**: Implement `LocalSyncBridgeIpc` (`Messenger` + `IBinder.DeathRecipient`, mirroring `SplitAvBridgeIpc.kt`) with symmetric envelopes: Main → `:xrplayer` (`MSG_UI_SNAPSHOT` carrying `LocalSyncUiState`, lobby/SAS prompts, telemetry, and Guest `{ hostUrl, spki, sessionToken }` + playback commands `LOAD_ITEM`/`PREPARE`/`START_AT`/`PAUSE`/`SEEK`/`SET_SPEED`/`END`), and `:xrplayer` → Main (`MSG_UI_ACTION` carrying `StartHost(uri, itemId, mediaSourceId, externalSubtitles)` with SAF URI grant forwarded via service `Intent`, `ApprovePeer`, `RejectPeer`, `ContinueSolo`, `SetBtNudge`, `Leave` + complete `LocalSyncPlayerBridge` events). Register `LocalSyncBridgeService` in `localsync/src/main/AndroidManifest.xml` (`android:exported="false"`).

##### 31. `player/xr/build.gradle.kts`, `XrPlayerActivity.kt`, `SpatialPlayerScreen.kt`, `PlayerSecondaryControls.kt`, `PlaybackStatsOverlay.kt`, `core/src/main/java/dev/jdtech/jellyfin/core/util/XrPlayerSessionService.kt`, `app/unified/src/main/java/dev/spatialfin/NavigationRoot.kt`, & `setup/src/main/java/dev/jdtech/jellyfin/presentation/setup/welcome/WelcomeScreen.kt` (Modify)
*   **Type / Scope**: Android XR Player, SpatialDialog UI, Diagnostics, & Home/Welcome Entry Points
*   **Proposed Changes**:
    *   Add `implementation(projects.localsync)` to `player/xr/build.gradle.kts`.
    *   Add `createIntentForLocalSyncGuest(...)` / `EXTRA_LOCAL_SYNC_GUEST` to `XrPlayerActivity.kt` and update `playerMediaKey` in `SpatialPlayerScreen.kt`. Configure `DefaultLoadControl.Builder().setBufferDurationsMs(30_000, 60_000, 2_500, 5_000).setTargetBufferBytes(128 * 1024 * 1024)` for RAM-only Guest playback.
    *   Bind `XrPlayerActivity` (`:xrplayer`) to `LocalSyncBridgeService` via `LocalSyncBridgeIpc`, construct Guest `OkHttpDataSource.Factory` from `MSG_UI_SNAPSHOT` credentials (over XR LAN / system Wi-Fi, no `WifiNetworkSpecifier`, zero disk cache), enable `setHandleAudioBecomingNoisy(true)`, `ForwardingPlayer` `MediaSession`, and explicit `AUDIOFOCUS_LOSS_TRANSIENT` pause, wire `AssFontCoordinator` font-bundle fetcher, report `SCREEN_LOCK`/`BACKGROUNDED` in `onStop()`, suppress `onStop()` teardown on episode transitions, and disconnect IPC cleanly inside `XrPlayerActivity.killProcessIfFinishing`.
    *   Allowlist `INFO`-level `LocalSyncPlay` logs inside `XrPlayerSessionClient.shouldForwardDiagnosticsLine` (`XrPlayerSessionService.kt`).
    *   Update `PlayerSecondaryControls.kt` (where XR SyncPlay lives) and `SpatialPlayerScreen.kt` to present a unified **Watch Together** `SpatialDialog` (**Nearby / Offline** + **Jellyfin Server** tabs, LAN discovery + commit-reveal SAS approval + Host QR display + Guest **Sync Nudge ±25 ms**), render `PauseClockContent` attribution, and relocate **Stats for Nerds** out of hidden **Quality** on Guest.
    *   Add Watch Together live metrics block to `PlaybackStatsOverlay.kt` (shared across XR, Beam, TV, and Multitask players).
    *   Add top-level offline **Join Watch Together** entry points to `NavigationRoot.kt` (XR Home & Full Space) and `setup/.../welcome/WelcomeScreen.kt` (unconfigured XR users).

##### 32. `player/tv/build.gradle.kts`, `shell/tv/build.gradle.kts`, `player/tv/src/main/java/dev/jdtech/jellyfin/player/tv/TvPlayerActivity.kt`, `player/tv/src/main/java/dev/jdtech/jellyfin/player/tv/TvWatchTogetherDialog.kt` (Create), `shell/tv/src/main/java/dev/spatialfin/tv/TvNavigationRoot.kt`, `TvHomeScreen.kt`, & `TvSetupScreens.kt` (Modify)
*   **Type / Scope**: Android TV Leanback D-Pad Integration
*   **Proposed Changes**:
    *   Add `implementation(projects.localsync)` to `player/tv` and `shell/tv`.
    *   Add `createIntentForLocalSyncGuest(...)` / `EXTRA_LOCAL_SYNC_GUEST` and configure `DefaultLoadControl.Builder().setBufferDurationsMs(30_000, 60_000, 2_500, 5_000).setTargetBufferBytes(64 * 1024 * 1024)` on `TvPlayerActivity.kt` (preventing OOM on 2–4 GB Android TV hardware).
    *   Wire `TvPlayerActivity` to `LocalSyncPlayerCoordinator`, enable `setHandleAudioBecomingNoisy(true)` / explicit `AUDIOFOCUS_LOSS_TRANSIENT` pause / `ForwardingPlayer` `MediaSession`, bypass `TvPlayerActivity`'s first-frame play gate, disable `setAutoEnterEnabled(true)` PiP during Watch Together, read `AudioSubtitleSyncController.isCurrentFormatPcm` (disabling Zone 2 PCM speed-trim on HDMI passthrough sinks), update episode items in place inside `PlayerViewModel` without firing `onNewIntent -> recreate()`, suppress `onResume()` auto-unpause over partner pauses, report `onStop()` interruptions, wire `AssFontCoordinator` font-bundle fetcher, add a Watch Together button to `TvControllerOverlay`, and relocate **Stats for Nerds** out of hidden **Quality** on Guest.
    *   Create `TvWatchTogetherDialog.kt`: D-pad navigable **Watch Together** modal (**Nearby / Offline** + **Jellyfin Server** tabs, LAN discovery list, commit-reveal SAS display/approval with zero D-pad typing, Host QR display for phone Guests, Guest **Sync Nudge ±25 ms**, zero camera/SoftAP assumptions).
    *   Add top-level offline D-pad **Join Watch Together** entry points to `TvNavigationRoot.kt`, `TvHomeScreen.kt`, and `TvSetupScreens.kt`.

##### 33. `core/src/test/java/dev/jdtech/jellyfin/session/ArchitectureGuardsTest.kt`, `.github/workflows/ci.yml`, `.github/scripts/check-deprecations.sh` (Modify), `localsync/src/test/java/dev/spatialfin/localsync/ipc/LocalSyncBridgeIpcTest.kt` (Create), & Documentation (`GEMINI.md`, `README.md`, `site/pages/...`) (Modify)
*   **Type / Scope**: Repository Architecture Guards, CI Wiring, Milestone 3 Tests, & Project Docs (per `GEMINI.md` Self-Update Mandate)
*   **Proposed Changes**:
    *   Register `:localsync` in `ArchitectureGuardsTest.kt`, `.github/workflows/ci.yml`, and `.github/scripts/check-deprecations.sh`.
    *   Create `LocalSyncBridgeIpcTest.kt` verifying `MSG_UI_SNAPSHOT`, `MSG_UI_ACTION` (XR Host & Guest), playback command/event round-trips, and `IBinder.DeathRecipient` teardown.
    *   Update `GEMINI.md`: Add `:localsync` to Module Map and Subsystem Cheat Sheet; document `GuardedSocketFactory` `networkBinder`, `LocalSyncSessionService`, `PlaybackSyncArbiter` (`:settings`), and `PlayerContentSource.LOCAL_SYNC_GUEST`.
    *   Update `README.md`: Add concise user-facing summary of **Watch Together (Nearby / Offline)**.
    *   Update `site/pages/guides/playback-offline.html`, `site/pages/guides/index.html`, and `site/pages/index.html`: Document offline/LAN Watch Together setup (QR scan, Android no-internet prompt, Bluetooth sync nudge, TV/XR LAN commit-reveal SAS pairing) without naming competing Jellyfin clients.

---

### Verification Plan

#### Automated Build, Lint, & Unit Test Gates (Every Milestone)

*   **Compilation & Release R8 Minification**:
    *   `./gradlew :localsync:assembleDebug :app:unified:assembleLibreStaging :app:unified:assembleTvRelease`
*   **Unit & Integration Tests**:
    *   `./gradlew :data:testDebugUnitTest :core:testDebugUnitTest :localsync:testDebugUnitTest :fcast:session-ui:testDebugUnitTest :player:core:testDebugUnitTest :player:local:testDebugUnitTest :player:beam:testDebugUnitTest :player:xr:testDebugUnitTest :shell:beam:testDebugUnitTest :shell:tv:testDebugUnitTest :app:unified:testLibreDebugUnitTest`
*   **Static Analysis, Linting, & Repository CI Gates**:
    *   `./gradlew :player:core:lintDebug :player:xr:lintDebug :app:unified:lintLibreDebug`
    *   `.github/scripts/check-deprecations.sh`
    *   `.github/scripts/verify-libass-jni.sh`
    *   `node site/build.mjs && node site/verify.mjs && node --test site/test/site-scripts.test.mjs`
    *   `.github/scripts/test-release-bundles.sh`
*   **Scenario & Branch Verification Gate**: Each milestone's colocated test suites must cover all state transitions, error paths, security rejection branches, and edge cases introduced in that milestone (target `>= 85%` branch coverage on `localsync/protocol`, `localsync/engine`, `localsync/hosting`, `HttpRangeParser`, and `MonotonicSyncMath` verified via IDE/JaCoCo report when executed locally).

#### Hardware & Adversarial Soak Matrix (Minified `libreStaging` / `libreRelease` & `tvRelease` APKs)

1.  **Offline Travel Test (Phone Host + Foldable Guest):** Enable Airplane Mode with Wi-Fi ON and Bluetooth ON on both phones, pair separate Bluetooth headphones, and disable home Wi-Fi auto-join. Verify offline unconfigured shell **Join Watch Together**, dark-cabin ZXing QR scan (including WPA3-SAE `secType`), `WifiNetworkSpecifier` prompt + 45 s `SystemModalGraceState` (App Lock enabled), TLS SPKI pin verification (with one device clock skewed by +7 days), playback start, and automatic Wi-Fi restoration on session exit.
2.  **Cellular-ON Socket-Binding Trap Test:** Leave cellular data ON (or connect Guest to a separate internet Wi-Fi with an HTTP proxy configured) while joining Host's `LocalOnlyHotspot`. Pass threshold: `adb shell dumpsys netstats --uid <spatialfin_uid>` reports `0 bytes` delta on `MOBILE` interfaces across a 5-minute playback run and `0` `SafeUrlBlockedException` occurrences.
3.  **240 fps Clapper Sync Accuracy Test:** Play a 24 fps / 60 fps visual-flash + audio-beep clapper MKV side-by-side and record both screens at 240 fps across cold start, 10 seeks, pause/resume, and episode transition. Pass threshold: visual start/seek delta `<= 50 ms` on 10/10 trials, steady-state visual drift within `±120 ms` holding exact `hostSpeed` (`1.000x`), and verified `±25 ms` Guest Bluetooth nudge step alignment.
4.  **Source, Track, & Security Matrix:**
    *   AES-256-CTR encrypted multi-track MKV (multi-audio + embedded ASS w/ custom fonts + external `.srt`): Host plays English/no subs, Guest plays alternate audio + styled ASS. Pass threshold: `0` stripped embedded tracks on Host and Guest, custom fonts rendered by `libass` via single `/fonts.bundle` request, `0` media cache files created under Guest `cacheDir` (RAM-only), and `0` watch-progress DB rows written on Guest. Trigger Host App Lock: pass threshold is active HTTP media sockets closed and new HTTP requests returning `423 Locked` within `500 ms`, brief unlock (`< 5 min`) resumes via Play without re-pairing, and lock `> 5 min` terminates the session.
    *   `> 4 GiB` seekable SAF `content://` MKV: seek to 95% duration; pass threshold `206 Partial Content` within `2 s`; non-seekable `content://` provider rejected before hosting.
    *   Encrypted USB-C vault drive (`spatialfin-usb://`): 15-minute dual-reader seek test and mid-play physical USB detach pausing all peers within `2 s`.
5.  **Interruptions, `COASTING_RECONNECT`, Foldable Continuity, & 90-Minute Soak:**
    *   Disconnect Guest Bluetooth earbud → all peers pause with attribution within `1 s`; reinsert earbud → stays paused until explicit Play tap.
    *   Lock Host screen / background Guest app → all peers pause with attribution; `onResume()` does not auto-unpause.
    *   Fold and unfold a foldable phone 5 times mid-movie → `0` hotspot drops and `0` false interruption pauses.
    *   Walk Guest out of range 8 s while RAM buffer `> 2 s` → `COASTING_RECONNECT` keeps playback running (`0` pauses, `0` modal error dialogs) and silently resyncs on reconnect; walk out `> 15 s` → playback pauses and Host **Continue solo** unlocks playback.
    *   Episode 1 EOF → Guest holds at waiting overlay (`0` `NavigateBack` exits), Episode 2 starts cleanly over keep-alive HTTPS, and Guest audio/subtitle language choice persists.
    *   90-minute uninterrupted movie on battery → pass threshold `0` Doze stalls, open file-descriptor delta `<= 4` (`adb shell ls /proc/<pid>/fd | wc -l`), and native+Dalvik PSS delta `<= 50 MiB` (`adb shell dumpsys meminfo`).
6.  **Cross-Form-Factor XR & TV Matrix:**
    *   Android XR (`:xrplayer`) hosting and joining over LAN + joining phone hotspot over XR system Wi-Fi; kill `:xrplayer` mid-session via `adb shell am kill` to verify `IBinder.DeathRecipient` pauses/tears down within `2 s` with `0` orphaned FGS notifications.
    *   Android TV Leanback D-pad LAN discovery + commit-reveal SAS approval (`0` D-pad text entry); pass threshold: HDMI passthrough holds `isCurrentFormatPcm == false` (`0` Zone-2 speed nudges), RAM stays within the `64 MiB` `DefaultLoadControl` budget, episode transitions trigger `0` `Activity.recreate()` calls, and an unsupported video profile (e.g., Dolby Vision Profile 7 on a non-Dolby-Vision TV) surfaces `PEER_CODEC_UNSUPPORTED` within `3 s`.
    *   5th-Guest join attempt returns `503 Session Full` while active 4-Guest session stays uninterrupted.

---

<!-- Provenance: Initial structural drafting via EGM; updated via /egm-resolve (19 PROPOSE FIX + 2 ESCALATE Option A resolved). -->

*Drafted with EGM*
