# XR Embedded Host Playback Routing and Multitask Player Intent Factories

*   **Author**: ignacio
*   **Status**: Proposed
*   **Date**: 2026-12-11

--------------------------------------------------------------------------------

## Overview

SpatialFin on Android XR runs two playback activities with different windowing modes: `XrPlayerActivity` requests Android XR Full Space (`XR_ACTIVITY_START_MODE_FULL_SPACE_MANAGED`) for Full Space playback, while `MultitaskPlayerActivity` runs in Home Space (`XR_ACTIVITY_START_MODE_HOME_SPACE`) for flat 2D windowed playback alongside other apps.

When an external Android XR host (such as a multi-panel workspace shell or a downstream fork that embeds SpatialFin in a `SpatialActivityPanel`) launches SpatialFin, starting `XrPlayerActivity` takes over Full Space and evicts the host workspace. At the same time, `MultitaskPlayerActivity` already implements playback for universal plugin media (video items exposed by third-party source plugins via `UniversalSpatialFinItem`), Jellyfin library items, local/network videos, and URIs, yet lacks the companion intent factory methods (`createIntentForUniversalMedia` and `createIntentForItem`) that `XrPlayerActivity` exposes.

This design adds those missing `MultitaskPlayerActivity` intent factories and introduces an opt-in, host-agnostic `EmbeddedHostMode` contract (`dev.spatialfin.extra.EMBEDDED_HOST`) so any XR host or downstream embedding build can keep SpatialFin playback in Home Space (`MultitaskPlayerActivity` and 2D inbound FCast, SpatialFin's open-source LAN media casting protocol) without maintaining Kotlin patches across multiple playback entry points.

## The Problem

Two gaps affect SpatialFin on Android XR:

1.  **Incomplete `MultitaskPlayerActivity` intent API**: `MultitaskPlayerActivity.onCreate()` already parses `universalPluginId`, `universalItemId`, `universalVideoUrl`, `universalTitle`, `itemId`, `itemKind`, `startFromBeginning`, `localMediaId`, `networkVideoId`, and URI extras (`mediaUri` / `intent.data`), and its companion already exposes `createIntent`, `createIntentForLocalMedia`, `createIntentForNetworkMedia`, and `createIntentForUri`. However, callers have no `createIntentForUniversalMedia` or `createIntentForItem` factory methods on `MultitaskPlayerActivity`, forcing manual extra assembly or defaulting callers to `XrPlayerActivity`.
2.  **Unconditional Full Space takeover when hosted inside another XR app**: SpatialFin's universal-media, `ACTION_VIEW`, voice, Wear/remote, and inbound FCast paths default to Full Space (`XrPlayerActivity` or `XrFCastInboundPlayerActivity`), browse playback defaults to Full Space on primary Play actions, and startup space management promotes to Full Space when `xrLaunchMode` or `xrLastUsedMode` selects it. When SpatialFin is launched by an external multi-panel workspace shell (either in Home Space multi-window or inside a Full Space `SpatialActivityPanel` in a build that opts into embedding), those transitions take over Full Space from the host. Today, anyone embedding SpatialFin must patch multiple files (`PlaybackLauncher`, `NavigationRoot`, `UnifiedMainActivity`, `XrSpaceController`, `FCastReceiverWiring`) and re-merge those patches on every release.

This design closes the `MultitaskPlayerActivity` factory gap and adds an immutable per-activity `EmbeddedHostMode` contract that suppresses Full Space transitions and routes XR playback to `MultitaskPlayerActivity` (and 2D `FCastInboundPlayerActivity` for inbound LAN casts). It preserves standalone XR session tracking (`XrPlayerSessionClient`, which manages out-of-process `:xrplayer` Binder verification, ephemeral key/USB IPC, and App Lock grace windows) and standalone `onPrepareMultitaskLaunch` callbacks (which exit Full Space to Home Space before launching `MultitaskPlayerActivity`), while keeping Split A/V (video on headset, audio routed to an external receiver or Theater Audio AVR) excluded from `MultitaskPlayerActivity`.

## Goals

*   Provide `createIntentForUniversalMedia` and `createIntentForItem` companion factory methods on `MultitaskPlayerActivity` matching `XrPlayerActivity`'s intent construction patterns (without Full Space stereo/projection arguments that `MultitaskPlayerActivity` does not render).
*   Define a stable, host-agnostic opt-in intent extra (`dev.spatialfin.extra.EMBEDDED_HOST`) that keeps XR playback in `MultitaskPlayerActivity` across embedded-instance entry points (library, local, network, URI, universal plugin media, `ACTION_VIEW` video intents, voice navigation/launch, and Wear/remote library launches—blocking SyncPlay with a `Toast`) and keeps inbound LAN FCast playback in 2D `FCastInboundPlayerActivity` while any embedded activity is started.
*   Treat embedded-host state as a per-activity creation invariant in `UnifiedMainActivity` (resolved once in `onCreate`, persisted in `onSaveInstanceState`, preserved across single-top `onNewIntent` deliveries) without allowing untrusted follow-up intents to downgrade an active standalone session.
*   Enforce embedded-mode UI and session restrictions without mutating standalone preferences:
    *   Suppress `XrSpaceController` transitions (`requestFullSpace()` / `requestHomeSpace()`), NavigationRail space-toggle UI, `onPrepareMultitaskLaunch`, XR hand-tracking permission prompts/gesture capture, Split A/V cast picker controls, and 6DoF room pinning when `EmbeddedHostMode` is active, without overwriting `xrLastUsedMode` or preventing future standalone hand-tracking permission prompts.
    *   Keep standard remote casting (Chromecast, AirPlay, standard FCast TV) working in embedded mode even if `splitAvMode` was enabled in a prior standalone session, while bypassing audio-only Theater Audio AVR targets to local `MultitaskPlayerActivity`.
*   Preserve existing standalone invariants:
    *   Keep `XrPlayerSessionClient.notifyPendingLaunch(...)` on shared launch paths so standalone `:xrplayer` (`XrPlayerActivity` / `XrFCastInboundPlayerActivity`) tracking does not regress (it is a no-op for in-process `MultitaskPlayerActivity`).
    *   Keep standalone SpatialFin behavior on XR, Android TV, and Phone unchanged when `EXTRA_EMBEDDED_HOST` is absent or `false`.
*   Cover embedded-mode detection, request downgrading, Split A/V seam routing, `XrSpaceController` suppression, Wear/playback routing, and inbound FCast 2D fallback with unit tests.

## Non-Goals

*   **Pinning third-party signing certificates in `AndroidManifest.xml`**: Upstream SpatialFin will not add `android:knownActivityEmbeddingCerts` or trust any third-party app's release or debug signing certificate. Downstream builds handle manifest certificate trust separately.
*   **Implementing SyncPlay or Split A/V in `MultitaskPlayerActivity`**: Watch-party (`openSyncPlayDialogOnStart`) and Split A/V / Theater Audio AVR remain Full Space features of `XrPlayerActivity`.
*   **Adding stereoscopic 3D or VR projection rendering to `MultitaskPlayerActivity`**: Embedded playback stays flat 2D inside `MultitaskPlayerActivity`.
*   **Changing `UnifiedMainActivity`'s manifest launch mode or permissions**: `UnifiedMainActivity` remains `launchMode="standard"` and no new Android permissions are added.
*   **Propagating embedded-host state into shared UI/feature modules (`:core:ui`, `:modes:film`)**: Detail screens keep their existing buttons; embedded-host policy stays inside `:app:unified` (plus the minimal `allowSplitAv` parameter and picker guard in `:fcast:session-ui`).

## Open Questions

None. All architectural decisions are captured in **Goals**, **Technical Plan (Architecture)**, and **Alternatives Considered**.

## Critical User Journeys (CUJs)

### CUJ 1: Embedded Host Plays Media Without Losing Its XR Space

*   **Given**: An XR host (or a downstream embedding build) launches `UnifiedMainActivity` on an Android XR device with boolean extra `dev.spatialfin.extra.EMBEDDED_HOST = true`, even if the user's standalone startup preference (`xrLaunchMode`, the explicit user setting, or `xrLastUsedMode`, the persisted last-used mode) is set to Full Space.
*   **When**: The user browses SpatialFin and starts playback (library, local, network SMB, URI, or universal plugin media) via browse screens, voice commands, an `ACTION_VIEW` video intent, or a Wear/remote play command; triggers SyncPlay (`openSyncPlayDialogOnStart`); or receives an inbound LAN FCast stream while browsing or watching embedded playback.
*   **Then**: SpatialFin remains in Home Space layout without calling `requestFullSpace()` or `requestHomeSpace()`, hides the NavigationRail space-mode toggle and Cast picker Split A/V controls, disables XR hand-tracking pinch capture and 6DoF room pinning, launches `MultitaskPlayerActivity` (or 2D `FCastInboundPlayerActivity` for inbound FCast) instead of `XrPlayerActivity` / `XrFCastInboundPlayerActivity`, and keeps standard remote casting functional while bypassing Theater Audio AVR to `MultitaskPlayerActivity`. If the user triggers SyncPlay (`openSyncPlayDialogOnStart`), SpatialFin displays a `Toast` explaining that SyncPlay requires launching SpatialFin directly instead of starting `XrPlayerActivity`.

### CUJ 2: Embedded Mode Persists Across Single-Top Follow-Up Intents and Activity Recreation

*   **Given**: `UnifiedMainActivity` was created with `dev.spatialfin.extra.EMBEDDED_HOST = true`.
*   **When**: A follow-up intent arrives at the same activity instance via `onNewIntent` without `EXTRA_EMBEDDED_HOST` (such as a single-top `spatialfin://ma/...` Music Assistant audio-player deep link or `ACTION_VIEW` video intent), or the activity is recreated with saved instance state after a configuration change.
*   **Then**: `UnifiedMainActivity` retains its embedded-host state and continues routing playback to `MultitaskPlayerActivity`.

### CUJ 3: Direct Programmatic Construction of `MultitaskPlayerActivity` Intents

*   **Given**: A caller in `:app:unified` needs to launch `MultitaskPlayerActivity` for a `SpatialFinItem` (movie, episode, season, or series) or a `UniversalSpatialFinItem`.
*   **When**: The caller invokes `MultitaskPlayerActivity.createIntentForItem(...)` or `MultitaskPlayerActivity.createIntentForUniversalMedia(...)`.
*   **Then**: The factory returns an `Intent` populated with the exact extras consumed by `MultitaskPlayerActivity.onCreate()` (or `null` for non-playable `SpatialFinItem` subtypes), without duplicating extra keys at call sites.

### CUJ 4: Standalone SpatialFin Launch Is Unchanged

*   **Given**: A user opens SpatialFin from the Android XR, Android TV, or Phone launcher (`EXTRA_EMBEDDED_HOST` absent or `false`).
*   **When**: The user starts immersive playback, multitask playback, Split A/V Theater Audio AVR, SyncPlay, universal media playback, inbound FCast Full Space promotion, or toggles Home/Full Space from the NavigationRail.
*   **Then**: Routing behavior, startup space preference (`xrLaunchMode` / `xrLastUsedMode`), space-transition callbacks (`onPrepareMultitaskLaunch`), hand-tracking voice permissions and gestures, stereo/projection extras, and player activity selections remain unchanged.

## Technical Plan (Architecture)

### Architectural Overview

Embedded-host detection lives in a dedicated stateless utility (`EmbeddedHostMode.kt`) inside `:app:unified`. `UnifiedApplication`'s existing `mainProcessActivityLifecycleCallbacks` tracks started embedded activities across the main process (`UnifiedMainActivity` and `MultitaskPlayerActivity`) and supplies a provider lambda to `FCastReceiverWiring.installOnAppStart(...)`, mirroring its existing `isForegroundProvider`. `:player:xr` adds two stateless intent factories to `MultitaskPlayerActivity`, `:fcast:session-ui` adds an `allowSplitAv` parameter to `launchPlayback` plus a 1-token picker guard, and `:core:ui` updates one KDoc comment. No new modules, Gradle dependencies, permissions, or manifest attributes are introduced.

```mermaid
flowchart TD
    Host["External XR Host or Shell"] -->|"Intent with EXTRA_EMBEDDED_HOST=true"| UMA["UnifiedMainActivity (Immutable EmbeddedHostState)"]
    UMA -->|"Forwards extra to MultitaskPlayerActivity"| MPA["MultitaskPlayerActivity (Home Space)"]
    App["UnifiedApplication (ActivityLifecycleCallbacks)"] -->|"isEmbeddedHostActiveProvider"| FCast["FCastReceiverWiring (2D FCastInboundPlayerActivity)"]
    UMA -.->|"onActivityStarted / Stopped"| App
    MPA -.->|"onActivityStarted / Stopped"| App
    UMA -->|"isEmbeddedHost: Boolean"| XSC["XrSpaceController (blocks Full/Home Space requests)"]
    UMA -->|"onEnterFullSpace=null"| NR["NavigationRoot (hides rail toggle, Split A/V, room pinning)"]
    UMA -->|"ACTION_VIEW video (XR)"| MPA
    UMA -->|"HomeVoiceNavigation"| PL["PlaybackLauncher (Central XR Router)"]
    NR -->|"PlayRequest & UniversalSpatialFinItem"| PL
    Wear["Wear / Remote (wearIdleLauncher via Activity context)"] -->|"launchWearLibraryItem"| PL
    PL -->|"openSyncPlayDialogOnStart & embedded"| Toast["Block with Toast (no XrPlayerActivity)"]
    PL -->|"Standard & Universal media & embedded"| MPA
    PL -->|"Standalone immersive"| XPA["XrPlayerActivity (Full Space)"]
    PL -->|"Cast routing (allowSplitAv)"| FCP["fcast.session.launchPlayback"]
```

### Component Responsibilities and Contracts

#### 1. `MultitaskPlayerActivity` Intent Factories (`:player:xr`)

`MultitaskPlayerActivity` already exposes `createIntent` (which accepts `startFromBeginning`), `createIntentForLocalMedia`, `createIntentForNetworkMedia`, and `createIntentForUri`. Two additional companion factories complete parity with `XrPlayerActivity`:

*   `createIntentForUniversalMedia` builds a flat 2D playback intent carrying plugin ID, item ID, video URL, and title without Full Space stereo/projection extras.
*   `createIntentForItem` maps playable `SpatialFinItem` subtypes (`Movie`, `Episode`, `Season`, `Series`) to `createIntent(...)` and returns `null` for non-playable items (`SpatialFinBoxSet` collections, photos).

#### 2. Stateless `EmbeddedHostMode` Contract and Immutable Activity Lifecycle (`:app:unified`)

`EmbeddedHostMode` (in `app/unified/src/main/java/dev/spatialfin/unified/EmbeddedHostMode.kt`) is stateless and defines:

*   **Intent Extra**: `dev.spatialfin.extra.EMBEDDED_HOST` (boolean, default `false`).
*   **Context Detection**: `EmbeddedHostMode.isActive(context)` checks whether `context` implements `EmbeddedHostState` or is an `Activity` carrying `EXTRA_EMBEDDED_HOST`, unwrapping `ContextWrapper` chains safely with a bounded step guard and returning `false` for non-Activity contexts.

`UnifiedMainActivity` implements `EmbeddedHostState` as a **per-activity creation invariant** (intentionally diverging from [nightcinder/spatialfin PR #1](https://github.com/nightcinder/spatialfin/pull/1), which latched monotonically in `onNewIntent`):

*   **Resolved once in `onCreate`**: Read once at the top of `onCreate` (before `ingestIncomingViewOrPlayIntent`, which can immediately launch a video intent and finish the activity) from saved instance state or launch intent, and persisted in `onSaveInstanceState` inline alongside the activity's existing boolean flags.
*   **Never mutated in `onNewIntent`**: Follow-up single-top intents delivered to an embedded instance cannot clear embedded mode, and an untrusted external intent sent to a running standalone instance cannot downgrade it or trap an active `FullSpaceContent` session.
*   **Forwarding to `MultitaskPlayerActivity`**: `UnifiedMainActivity.startActivity` (which already notifies `XrPlayerSessionClient.notifyPendingLaunch`) attaches `EXTRA_EMBEDDED_HOST = true` strictly when `isEmbeddedHost` is `true` and the explicit target component is `MultitaskPlayerActivity`. Because Android starts incoming `MultitaskPlayerActivity` before stopping outgoing `UnifiedMainActivity`, `UnifiedApplication`'s started embedded-activity set stays non-empty (`1 -> 2 -> 1`) across the transition and covers cold-start `ACTION_VIEW` launches where `UnifiedMainActivity` finishes in `onCreate`.

`UnifiedApplication` tracks started embedded activities inside its existing `mainProcessActivityLifecycleCallbacks` using a thread-safe identity set keyed by `System.identityHashCode(activity)` (added on `onActivityStarted` when `EmbeddedHostMode.isActive(activity)` is `true`, removed on `onActivityStopped` and `onActivityDestroyed`), and injects `isEmbeddedHostActiveProvider` into `FCastReceiverWiring.installOnAppStart(...)`.

**Mixed-instance coexistence rule**: Because `UnifiedMainActivity` remains `launchMode="standard"`, a stopped embedded instance and a started standalone instance can coexist in the same process. Because `UnifiedApplication` tracks only *started* embedded activities, a stopped embedded instance does not suppress inbound FCast Full Space promotion when the user switches to a standalone session, and `CastSessionManager.splitAvMode` is never mutated by embedded sessions.

#### 3. Strict XR Space, Session, and Cast-UI Suppression (`XrSpaceController`, `UnifiedMainActivity`, `NavigationRoot`)

*   **`XrSpaceController`**: Accepts `isEmbeddedHost: Boolean = false` on its primary constructor. When `true`, `applyLaunchPreference()`, `enterFullSpace()`, and `enterHomeSpace()` (and `toggleSpace()`, which delegates to them) return early without calling `requestFullSpace()`, `requestHomeSpace()`, or mutating `appPreferences.xrLastUsedMode`. Because `XrSpaceUiState` starts in `XrSpaceMode.HOME`, `XrContent` mounts `HomeSpaceContent` without requesting any OS space change.
*   **`UnifiedMainActivity` XR Capabilities**: When `isEmbeddedHost` is `true`, `UnifiedMainActivity` passes `null` for `HomeSpaceContent`'s `onEnterFullSpace` (which `HomeSpaceContent` forwards to `NavigationRoot`), suppresses `session.configure(HandTrackingMode.BOTH)` and `SecondaryHandPinchDetector` gesture collection inside `XrContent`, and omits `HAND_TRACKING_PERMISSION` from startup permission requests. To avoid permanently blocking standalone hand-tracking prompts on fresh installs, `HAND_TRACKING_PERMISSION` is tracked under its own one-shot `SharedPreferences` key (mirroring `REMOTE_NOTIFICATION_PERMISSION_REQUESTED_KEY`) that is only checked and marked when `!isEmbeddedHost`.
*   **`NavigationRoot`**: Renders the NavigationRail space-mode toggle only when its resolved action callback is non-null (hiding `"Immersive"` when embedded). Inside the Cast-session host block (`if (fcastSession != null)`, which owns the Cast picker and Theater Audio AVR calibration/6DoF room-pinning flows), passes `showSplitAvOption = !embeddedHost` and `onOpenTheaterCalibration = if (embeddedHost) null else ...` to `FCastGlobalPickerHost`, and sets `onOpenXrPinning = null` when embedded so 6DoF ARCore room calibration cannot run on an embedded session.

#### 4. Central XR Playback Routing & Root-Seam Split A/V Gating (`PlaybackLauncher`, `:fcast:session-ui`, `UnifiedMainActivity`, `FCastReceiverWiring`)

`PlaybackLauncher.kt` is the central XR playback router for browse `PlayRequest`s, universal-media taps, voice launches, and Wear/remote commands (`ACTION_VIEW` video routing remains in `UnifiedMainActivity.launchViewVideoIntent`, and inbound LAN FCast routing remains in `FCastReceiverWiring`):

*   **Existing `PlayRequest` routing contract**: Four `PlayRequest` variants (`LibraryItem`, `LocalMedia`, `NetworkMedia`, `UriMedia`) already carry an `immersive: Boolean` flag that selects `XrPlayerActivity` (`true`) vs. `MultitaskPlayerActivity` (`false`), while `UniversalMedia` has no `immersive` field.
*   **`launchPlayRequest`**: When `EmbeddedHostMode.isActive(context)` is `true`, blocks `PlayRequest.LibraryItem` with `openSyncPlayDialogOnStart == true` via a `Toast` (`R.string.embedded_syncplay_unavailable`), suppresses `onPrepareMultitaskLaunch` (`null`), downgrades the four `immersive`-bearing variants via `asNonImmersive()`, and routes `UniversalMedia` to `MultitaskPlayerActivity.createIntentForUniversalMedia(...)`. Explicit `XrPlayerSessionClient.notifyPendingLaunch(...)` calls in `launchLibraryItem` and `launchWearLibraryItem` remain intact for standalone `:xrplayer` launches.
*   **Root-seam Split A/V gating (`fcast.session.launchPlayback` & `FCastSessionPickerSheet`)**: `launchPlayback(...)` currently intercepts every active cast target (`sessionManager.hasCastIntent()`, meaning a remote receiver is selected) and calls `castSpatialItemSplitAv(...)` whenever `splitAvMode` or `isTheaterAvrPicked()` is true. Adding `allowSplitAv: Boolean = true` to `launchPlayback(...)` handles both cases cleanly: when `!allowSplitAv`, audio-only Theater Audio AVR targets log at info level and fall through synchronously to local `intentBuilder()` (`MultitaskPlayerActivity`), while standard remote receivers (Chromecast, AirPlay, standard FCast TV) proceed to normal `castSpatialItem(...)` even if stale `splitAvMode` was enabled in standalone mode. This removes the duplicated 4-condition Split A/V bypass from `:app:unified`. Separately, `FCastSessionPickerSheet` checks `sections.splitAvActive` instead of raw `splitAvMode` before prompting for `RECORD_AUDIO` calibration permission.
*   **Shared Universal & Voice Helpers**: `launchUniversalMedia(...)` and `launchVoiceItem(...)` in `PlaybackLauncher.kt` serve `NavigationRoot.navigateToItem` and `HomeVoiceNavigation`, eliminating duplicated universal-media and Split A/V branching.
*   **Wear/Remote Launches (`launchWearLibraryItem`)**: Invoked by `UnifiedMainActivity.wearIdleLauncher` (handling Wear OS idle launches and Jellyfin WebSocket `PLAY_MEDIA_SOURCE` commands) passing `this` only while `RESUMED`, so `EmbeddedHostMode.isActive(context)` resolves `UnifiedMainActivity` and routes XR launches to `MultitaskPlayerActivity` when embedded.
*   **`ACTION_VIEW` Video Intents (`UnifiedMainActivity.launchViewVideoIntent`)**: Selects `MultitaskPlayerActivity.createIntentForUri(...)` for XR when `isEmbeddedHost` is `true`.
*   **Inbound LAN FCast (`FCastReceiverWiring`)**: Gates `IntentBasedExternalStreamPlayer`'s `fullSpaceEnabled` lambda on `!isEmbeddedHostActiveProvider()`, routing inbound casts to 2D `FCastInboundPlayerActivity` (`InboundPlaybackDestination.FLAT`) while any embedded activity is started.

## Alternatives Considered

### Alternative A: Pin Third-Party `android:knownActivityEmbeddingCerts` in Upstream `AndroidManifest.xml`

*   **Pros**: Allows stock upstream SpatialFin APKs to be embedded inside a specific third-party Android XR workspace app (`com.nightcinder.helix`) without requiring a custom build.
*   **Cons**: Grants a specific third-party application OS-level permission to embed SpatialFin's activities inside its own task and window hierarchy across all official SpatialFin builds, expanding the UI-redressing trust boundary. Including another project's debug signing certificate in `src/debug` also ties upstream debug builds to external key management.
*   **Reason for Rejection**: Upstream SpatialFin remains host-agnostic and does not hardcode third-party signing certificates in its manifest; downstream embedding builds supply their own manifest certificate array.

### Alternative B: Limit Upstream Changes to `MultitaskPlayerActivity` Intent Factories Only

*   **Pros**: Minimal diff (~40 lines in one file) with zero additional branching in `:app:unified`.
*   **Cons**: Forces every XR shell or downstream embedding fork to maintain recurring Kotlin patches across `PlaybackLauncher`, `NavigationRoot`, `UnifiedMainActivity`, `XrSpaceController`, and `FCastReceiverWiring` and resolve merge conflicts whenever playback routing or XR space management evolves.
*   **Reason for Rejection**: Upstreaming the host-agnostic `EmbeddedHostMode` contract keeps downstream embedding builds isolated to manifest configuration and provides a supported opt-in Home Space playback contract for external XR shells.

### Alternative C: Playback-Only Suppression with Manual Rail Toggle and SyncPlay Breakout

*   **Pros**: Avoids NavigationRail conditional rendering, `XrSpaceController` guards, FCast receiver gating, and a blocked-SyncPlay toast, while leaving SyncPlay reachable from an embedded session by breaking out into `XrPlayerActivity`.
*   **Cons**: Leaves multiple unguarded paths (`XrSpaceController.applyLaunchPreference`, the NavigationRail `"Immersive"` button, SyncPlay, inbound FCast Full Space promotion, and Wear/remote launches) that request Full Space and evict the embedding host's workspace, or overwrite the user's standalone `xrLastUsedMode` preference.
*   **Reason for Rejection**: Strict Full Space suppression across all entry points is required so an embedded SpatialFin session cannot evict its host's Full Space workspace.

### Alternative D: Detect Embedded Mode via Multi-Window or ActivityEmbedding System APIs Instead of an Intent Extra

*   **Pros**: Eliminates the need for an explicit intent extra agreement (`dev.spatialfin.extra.EMBEDDED_HOST`) between hosts and SpatialFin.
*   **Cons**: Standalone SpatialFin already runs in windowed Home Space on Android XR, where users expect tapping Play to promote into Full Space `XrPlayerActivity`; gating on `isInMultiWindowMode` would break standalone Home Space-to-Full Space playback. Relying on `ActivityEmbeddingController.isActivityEmbedded` adds Jetpack WindowManager runtime coupling and misses non-ActivityEmbedding multi-window shells that explicitly want Home Space-only playback.
*   **Reason for Rejection**: An explicit opt-in intent extra keeps standalone Home Space-to-Full Space playback intact while giving external hosts explicit opt-in control.

### Alternative E: Track Embedded State for Inbound FCast Only in `UnifiedMainActivity.onStart()` / `onStop()` via a Static Counter

*   **Pros**: Avoids touching `UnifiedApplication.kt` or forwarding `EXTRA_EMBEDDED_HOST` to `MultitaskPlayerActivity`.
*   **Cons**: When opaque `MultitaskPlayerActivity` launches on top of `UnifiedMainActivity` (or on cold-start `ACTION_VIEW`, where `UnifiedMainActivity` finishes in `onCreate`), `UnifiedMainActivity.onStop()` fires or `onStart()` never runs—dropping the count to `0` mid-playback and reopening inbound FCast Full Space eviction. It also duplicates `UnifiedApplication`'s existing `ActivityLifecycleCallbacks` and requires static test reset helpers.
*   **Reason for Rejection**: Reusing `UnifiedApplication.mainProcessActivityLifecycleCallbacks` with `EXTRA_EMBEDDED_HOST` forwarded to `MultitaskPlayerActivity` eliminates both mid-playback and cold-start gaps while keeping `EmbeddedHostMode` stateless.

## Risks & Mitigations

*   **External Intents and `NEW_TASK` Launches Under `launchMode="standard"`**: Because `UnifiedMainActivity` keeps `launchMode="standard"`, external `ACTION_VIEW` / deep-link intents without `FLAG_ACTIVITY_SINGLE_TOP` or `FLAG_ACTIVITY_CLEAR_TOP`, as well as OS-triggered `FLAG_ACTIVITY_NEW_TASK` trampolines such as `UsbAttachTrampolineActivity` (`singleInstance`, `taskAffinity=""`), instantiate a new non-embedded `UnifiedMainActivity` task. *Mitigation*: Hosts forwarding intents into an embedded panel must attach `EXTRA_EMBEDDED_HOST = true` or deliver to the existing instance with `SINGLE_TOP`/`CLEAR_TOP`; USB storage auto-attach while embedded is documented as a host/OS limitation rather than mutating `UsbAttachTrampolineActivity`.
*   **Unverified On-Device `SpatialActivityPanel` Behaviors (Requires Hardware Verification in [Verification Plan](#verification-plan))**:
    *   `MultitaskPlayerActivity` (`XR_ACTIVITY_START_MODE_HOME_SPACE`) is expected to remain inside the host's embedded panel task stack.
    *   `FCastInboundPlayerActivity` (`launchMode="singleTask"`, `screenOrientation="sensorLandscape"`, no `PROPERTY_XR_ACTIVITY_START_MODE`) is expected to open in a separate flat Home Space window rather than inside the host panel, without Full Space eviction.
    *   Cold-start `ACTION_VIEW` with `EXTRA_EMBEDDED_HOST = true` finishes `UnifiedMainActivity` after starting `MultitaskPlayerActivity`, which may leave an empty host panel when playback closes.
    *   `SpatialDialog` (used in Cast QR and settings modals), `Toast` (used for blocked SyncPlay), and `Session.create(this)` (expected to succeed inside `SpatialActivityPanel` so `HomeSpaceContent` mounts voice and Music Assistant overlays) require on-device confirmation.
    *   *Mitigation*: Execute the embedded host-panel checklist in [Verification Plan](#verification-plan) before documenting host embedding as generally supported. Concrete fallbacks if hardware testing fails: replace blocked-SyncPlay `Toast` with an in-panel Compose `SnackbarHost`, fall back from `SpatialDialog` to Material3 `Dialog` while embedded, or decouple `HomeSpaceContent` from `xrSession != null` if `Session.create(this)` fails inside a host panel.
*   **Pre-Enabled Split A/V or Theater Audio AVR Before Entering Embedded Mode**: If a user selected an audio-only Theater Audio AVR room in standalone mode before launching embedded, `showSplitAvOption = false` hides the Theater Audio controls and playback falls back to local `MultitaskPlayerActivity` without an in-picker banner. *Mitigation*: `launchPlayback` logs the Theater Audio AVR bypass at info level for triage without mutating saved standalone cast state, while standard remote video receivers (Chromecast, AirPlay, standard FCast TV) continue casting normally despite stale `splitAvMode`.
*   **Untrusted Caller Launching a Fresh Instance with `EXTRA_EMBEDDED_HOST = true`**: An untrusted third-party app launching a new `UnifiedMainActivity` with `EXTRA_EMBEDDED_HOST = true` can restrict that single instance to Home Space playback with SyncPlay disabled until closed. *Mitigation*: `isEmbeddedHost` is immutable after `onCreate` (so untrusted intents cannot downgrade an already-running standalone session), and closing/relaunching from the launcher starts a normal standalone instance.

## Non-Functional Requirements

*   **Security & Privacy**: No manifest embedding certificates (`android:knownActivityEmbeddingCerts`), permissions, or signature checks are added. `EXTRA_EMBEDDED_HOST` only restricts capabilities and is scoped to a single `UnifiedMainActivity` instance created with that extra.
*   **Performance & Latency**: No background services, IPC calls, or startup I/O are added. Overhead is limited to reading one intent/bundle boolean in `UnifiedMainActivity.onCreate`, checking an in-memory boolean in `XrSpaceController` and Compose, adding/removing an integer identity hash on started embedded activities in `UnifiedApplication`, and walking the `ContextWrapper` chain at playback launch.
*   **Rollout & Rollback**: Backward-compatible; standalone behavior when `EXTRA_EMBEDDED_HOST` is omitted or `false` is unchanged. Rollback is a single git revert with no database or preference migration.

## Additional Resources

*   Reference fork PR: [nightcinder/spatialfin PR #1](https://github.com/nightcinder/spatialfin/pull/1) (`feat(xr): trust Helix release cert for activity embedding; route embedded playback to MultitaskPlayerActivity`).
*   Upstream codebase baseline: [ignacio82/spatialfin `5d76031a`](https://github.com/ignacio82/spatialfin/commit/5d76031a) (`v2.7.84`).

## Future Improvements

*   **Configurable build-time embedding certificate hook**: If multiple downstream XR shells adopt `EmbeddedHostMode`, a Gradle property (empty by default in upstream release builds) could inject `knownActivityEmbeddingCerts` at build time without committing third-party certificates to git.
*   **Multitask SyncPlay support**: If `MultitaskPlayerActivity` later gains SyncPlay UI support, the embedded-mode SyncPlay block in `PlaybackLauncher` can be replaced with direct routing to `MultitaskPlayerActivity`.
*   **Detail-screen capability UI (`LocalEmbeddedHostMode`)**: If hiding SyncPlay and collapsing redundant Play vs. Multitask buttons inside `:modes:film` detail screens becomes a priority, introduce a `LocalEmbeddedHostMode` `CompositionLocal` in `:core:ui` (mirroring `LocalOfflineMode`, the existing offline-mode `CompositionLocal`) while keeping `PlaybackLauncher`'s runtime guard.

--------------------------------------------------------------------------------

## Detailed Implementation Plan

The implementation is partitioned into three incremental phases; each leaves the repository compiling and testable before advancing.

### Phase 1 — `:player:xr`, `:core:ui`, and `:fcast:session-ui` Foundation

#### 1. `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/MultitaskPlayerActivity.kt` (Modify)

*   **Type / Scope**: XR Home Space player activity (`:player:xr`)
*   **Rationale**: `MultitaskPlayerActivity.onCreate()` already parses `universalPluginId`, `universalItemId`, `universalVideoUrl`, `universalTitle`, `itemId`, `itemKind`, and `startFromBeginning`, and `createIntent(...)` already accepts `startFromBeginning`, but the companion object lacks typed factory methods for universal media and `SpatialFinItem`.
*   **Proposed Changes**:
    *   Add `createIntentForUniversalMedia(context: Context, pluginId: String, itemId: String, videoUrl: String, title: String): Intent` to `MultitaskPlayerActivity.Companion`, populating `universalPluginId`, `universalItemId`, `universalVideoUrl`, and `universalTitle`.
    *   Add `createIntentForItem(context: Context, item: SpatialFinItem, startFromBeginning: Boolean = false): Intent?` to `MultitaskPlayerActivity.Companion`, mapping `SpatialFinMovie -> "Movie"`, `SpatialFinEpisode -> "Episode"`, `SpatialFinSeason -> "Season"`, `SpatialFinShow -> "Series"` via `createIntent(...)` and returning `null` for other `SpatialFinItem` subtypes.
    *   Do not modify `onCreate()` or window chrome, and do not introduce `LocalSession` (Compose XR session local) usage.

#### 2. `core/ui/src/main/java/dev/jdtech/jellyfin/presentation/player/PlayRequest.kt` (Modify)

*   **Type / Scope**: Playback request model KDoc (`:core:ui`)
*   **Rationale**: `PlayRequest.UniversalMedia` currently states `"(always immersive)"` in its KDoc, which becomes inaccurate once embedded mode routes it to `MultitaskPlayerActivity`.
*   **Proposed Changes**:
    *   Update `PlayRequest.UniversalMedia` KDoc to note that standalone XR playback uses `XrPlayerActivity` while embedded host mode routes to `MultitaskPlayerActivity`.

#### 3. `fcast/session-ui/src/main/java/dev/spatialfin/fcast/session/PlaybackLauncher.kt` (Modify)

*   **Type / Scope**: Shared Cast / Split A/V playback interceptor (`:fcast:session-ui`)
*   **Rationale**: Eliminates duplicated 4-condition Split A/V bypass workarounds in `:app:unified` and preserves standard remote TV casting when `splitAvMode` was left enabled from a standalone session while `allowSplitAv = false`.
*   **Proposed Changes**:
    *   Add `allowSplitAv: Boolean = true` parameter to `launchPlayback(...)`.
    *   When `sessionManager.hasCastIntent()` is `true`:
        *   If `!allowSplitAv && sessionManager.isTheaterAvrPicked()`: log at info level (`Timber.tag("PlaybackLauncher").i(...)`) and fall through synchronously to `intentBuilder()` so local playback runs without modifying `sessionManager`.
        *   Otherwise launch coroutine as before, gating `castSpatialItemSplitAv(...)` on `allowSplitAv && (sessionManager.splitAvMode.value || isTheaterAvr)` so `!allowSplitAv` on standard video receivers proceeds to `sessionManager.castSpatialItem(...)`.

#### 4. `fcast/session-ui/src/main/java/dev/spatialfin/fcast/session/FCastSessionPickerSheet.kt` (Modify)

*   **Type / Scope**: Cast receiver picker UI (`:fcast:session-ui`)
*   **Rationale**: Prevents `ensureMicForFCastSplitAv` from prompting for `RECORD_AUDIO` calibration permission when `showSplitAvOption = false` hides Split A/V while `splitAvMode` is `true`.
*   **Proposed Changes**:
    *   At line 201, change `if (!isRecalibrate && (!splitAvMode || hasLatency))` to `if (!isRecalibrate && (!sections.splitAvActive || hasLatency))`.

*   **Phase 1 Checkpoint**: `./gradlew :player:xr:compileDebugKotlin :core:ui:compileDebugKotlin :fcast:session-ui:compileDebugKotlin`

---

### Phase 2 — `:app:unified` Embedded Host Contract, Routing, Space Guards, and FCast Gating

#### 5. `app/unified/src/main/res/values/strings.xml` (Modify)

*   **Type / Scope**: Android string resources (`:app:unified`)
*   **Rationale**: Provides the user-facing toast message when SyncPlay is blocked in embedded mode.
*   **Proposed Changes**:
    *   Add string resource `embedded_syncplay_unavailable`: `"SyncPlay requires opening SpatialFin directly outside an embedded window."`

#### 6. `app/unified/src/main/java/dev/spatialfin/unified/EmbeddedHostMode.kt` (Create)

*   **Type / Scope**: Stateless embedded-host contract (`:app:unified`)
*   **Rationale**: Places the cross-cutting host-mode contract alongside `UnifiedMainActivity.kt` and `XrSpaceController.kt` rather than coupling activity/UI/application wiring to `PlaybackLauncher.kt`.
*   **Proposed Changes**:
    *   Define `object EmbeddedHostMode` in package `dev.spatialfin.unified`:
        *   `const val EXTRA_EMBEDDED_HOST = "dev.spatialfin.extra.EMBEDDED_HOST"`
        *   `interface EmbeddedHostState { val isEmbeddedHost: Boolean }`
        *   `fun hasExtra(intent: Intent?): Boolean`
        *   `fun isActive(context: Context): Boolean`: iterates `while (current != null && steps < 32)`, checking `current is EmbeddedHostState` (returning `current.isEmbeddedHost`) and `current is Activity` (returning `hasExtra(current.intent)`) **before** unwrapping `(current as? ContextWrapper)?.baseContext`, breaking early on `next == null || next === current`, and returning `false` otherwise.

#### 7. `app/unified/src/main/java/dev/spatialfin/PlaybackLauncher.kt` (Modify)

*   **Type / Scope**: Central XR playback router (`:app:unified`)
*   **Rationale**: Consolidates browse, universal-media, voice, and Wear/remote XR playback routing in one file and delegates Split A/V exclusion to `fcast.session.launchPlayback(..., allowSplitAv = ...)`.
*   **Proposed Changes**:
    *   Add `internal fun PlayRequest.asNonImmersive(): PlayRequest`, setting `immersive = false` on `LibraryItem`, `LocalMedia`, `NetworkMedia`, and `UriMedia`, and returning `UniversalMedia` unchanged.
    *   Add `internal fun launchUniversalMedia(context: Context, pluginId: String, itemId: String, videoUrl: String, title: String, stereoMode: String? = null, projection: String? = null): Unit`, launching `MultitaskPlayerActivity.createIntentForUniversalMedia(...)` when `EmbeddedHostMode.isActive(context)` is `true`, otherwise `XrPlayerActivity.createIntentForUniversalMedia(...)`.
    *   Add `internal fun launchVoiceItem(context: Context, fcastSession: CastSessionManager, scope: CoroutineScope, item: SpatialFinItem): Boolean`, calling `launchPlayback(...)` with `allowSplitAv = !embedded`, `splitAvIntentBuilder = { if (embedded) null else XrPlayerActivity.createIntentForItem(context, item, splitAvVideoRole = true) }`, and `intentBuilder = { if (embedded) MultitaskPlayerActivity.createIntentForItem(context, item) else XrPlayerActivity.createIntentForItem(context, item) }`.
    *   Update `internal fun launchPlayRequest(...)` (retaining its existing signature and `request: PlayRequest` parameter name):
        *   When `EmbeddedHostMode.isActive(context)` is `true` and `request` is `PlayRequest.LibraryItem` with `openSyncPlayDialogOnStart == true`, show `Toast.makeText(context, R.string.embedded_syncplay_unavailable, Toast.LENGTH_LONG).show()` and return without calling `onPrepareMultitaskLaunch` or `startActivity`.
        *   When embedded, suppress `onPrepareMultitaskLaunch` (`null`), downgrade `request` via `asNonImmersive()`, and delegate `PlayRequest.UniversalMedia` to `launchUniversalMedia(...)`.
        *   In `launchLibraryItem(...)`, delete the duplicated 4-condition Split A/V bypass and pass `allowSplitAv = request.immersive` into `launchPlayback(...)` (keeping `XrPlayerSessionClient.notifyPendingLaunch(localIntent)` inside `buildLocalIntent()` / local launch path so standalone `:xrplayer` tracking is preserved).
    *   Update `internal suspend fun launchWearLibraryItem(...)`: on `DeviceClass.XR`, select `MultitaskPlayerActivity.createIntentForItem(context, item)` when `EmbeddedHostMode.isActive(context)` is `true`, else `XrPlayerActivity.createIntentForItem(context, item)`, keeping `XrPlayerSessionClient.notifyPendingLaunch(intent)`.

#### 8. `app/unified/src/main/java/dev/spatialfin/unified/XrSpaceController.kt` (Modify)

*   **Type / Scope**: XR space-mode state machine (`:app:unified`)
*   **Rationale**: Prevents `applyLaunchPreference()` (when `xrLaunchMode` is `"full"` or `"last_used"` with `xrLastUsedMode == "full"`) and `enterFullSpace()` / `enterHomeSpace()` from requesting OS space changes or overwriting the user's saved `xrLastUsedMode` preference while embedded. An `internal` secondary constructor keeps the public primary constructor clean while allowing unit tests to inject a `Scene` without static mocking of the `Session.scene` Kotlin extension property.
*   **Proposed Changes**:
    *   Add `private val isEmbeddedHost: Boolean = false` to the primary constructor (keeping the public constructor free of test seams) and add an `internal` secondary constructor accepting `sceneProvider: () -> androidx.xr.scenecore.Scene` (defaulting to `{ session.scene }`), replacing the three direct `session.scene` accesses with `sceneProvider()`.
    *   At the top of `applyLaunchPreference(...)`, `enterFullSpace()`, and `enterHomeSpace()`: if `isEmbeddedHost` is `true`, log at debug level and return early without calling `sceneProvider().requestFullSpace()`, `sceneProvider().requestHomeSpace()`, or writing `appPreferences.xrLastUsedMode`. (`toggleSpace()` delegates to `enterFullSpace()` / `enterHomeSpace()`.)

#### 9. `app/unified/src/main/java/dev/spatialfin/unified/UnifiedMainActivity.kt` (Modify)

*   **Type / Scope**: Main unified activity (`:app:unified`)
*   **Rationale**: Owns immutable per-activity embedded state, forwards `EXTRA_EMBEDDED_HOST` to `MultitaskPlayerActivity` for process-wide FCast tracking, suppresses XR hand tracking without poisoning standalone first-run permission prompting, routes `ACTION_VIEW` XR videos to `MultitaskPlayerActivity`, and delegates voice launches to `PlaybackLauncher.kt`.
*   **Proposed Changes**:
    *   Add `import dev.jdtech.jellyfin.player.xr.MultitaskPlayerActivity`.
    *   Implement `EmbeddedHostMode.EmbeddedHostState` with `private var embeddedHostMode: Boolean = false` and `override val isEmbeddedHost: Boolean get() = embeddedHostMode`.
    *   In `onCreate(savedInstanceState)`: resolve `embeddedHostMode = (savedInstanceState?.getBoolean(EmbeddedHostMode.EXTRA_EMBEDDED_HOST, false) == true) || EmbeddedHostMode.hasExtra(intent)` **before** `ingestIncomingViewOrPlayIntent(intent, finishAfterLaunch = true)`. Do **not** mutate `embeddedHostMode` in `onNewIntent`.
    *   In `onSaveInstanceState(outState)`: write `outState.putBoolean(EmbeddedHostMode.EXTRA_EMBEDDED_HOST, embeddedHostMode)`.
    *   In `startActivity(intent: Intent?, options: Bundle?)`: when `embeddedHostMode && intent != null && intent.component?.className == MultitaskPlayerActivity::class.java.name`, attach `intent.putExtra(EmbeddedHostMode.EXTRA_EMBEDDED_HOST, true)` before `super.startActivity(intent, options)`.
    *   Construct `XrSpaceController(session, appPreferences, isEmbeddedHost = isEmbeddedHost)`.
    *   Change `HomeSpaceContent`'s `onEnterFullSpace` parameter from `() -> Unit` to `(() -> Unit)?` and pass `if (isEmbeddedHost) null else spaceController::enterFullSpace` (leave `FullSpaceContent.onEnterHomeSpace` unchanged).
    *   In `requestStartupPermissionsIfNeeded()`: track `HAND_TRACKING_PERMISSION` under its own one-shot key (`HAND_TRACKING_PERMISSION_REQUESTED_KEY` in `PERMISSIONS_PREFS`, mirroring `REMOTE_NOTIFICATION_PERMISSION_REQUESTED_KEY`), requesting and marking it only when `!isEmbeddedHost` so a first embedded run never prevents a later standalone run from prompting for hand tracking.
    *   In `XrContent`: guard both the `session.configure(HandTrackingMode.BOTH)` and `pinchDetector.gestureStates.collect` `LaunchedEffect` blocks on `!isEmbeddedHost`.
    *   In `launchViewVideoIntent(incoming)`: for `DeviceClass.XR`, when `isEmbeddedHost` is `true`, use `MultitaskPlayerActivity.createIntentForUri(context = this, uri = uri, title = displayName)` instead of `XrPlayerActivity.createIntentForUri(...)`.
    *   In `HomeVoiceNavigation`: delegate `UniversalSpatialFinItem` in `navigateToItem` to `dev.spatialfin.launchUniversalMedia(...)` and delegate `launchItem` to `dev.spatialfin.launchVoiceItem(context, fcastSession, voiceCoroutineScope, item)` (falling through to `navigateToItem(item)` on `false`).

#### 10. `app/unified/src/main/java/dev/spatialfin/NavigationRoot.kt` (Modify)

*   **Type / Scope**: XR navigation root and rail/cast UI (`:app:unified`)
*   **Rationale**: Hides the NavigationRail space-mode toggle when its callback is `null`, hides Split A/V, Theater calibration, and 6DoF room pinning in the Cast picker while embedded, and delegates `UniversalSpatialFinItem` taps to `launchUniversalMedia(...)` in `PlaybackLauncher.kt`.
*   **Proposed Changes**:
    *   Remove unused `import dev.jdtech.jellyfin.player.xr.XrPlayerActivity`.
    *   In the NavigationRail space-mode block (`if (xrSpaceMode != null)`): render the space-mode `NavigationRailItem` only when `toggleAction != null`.
    *   In the `if (fcastSession != null)` block: compute `val embeddedHost = EmbeddedHostMode.isActive(navContext)`, pass `showSplitAvOption = !embeddedHost` and `onOpenTheaterCalibration = if (embeddedHost) null else { receiver -> theaterCalibrationTarget = receiver }` to `FCastGlobalPickerHost`, and change `onOpenXrPinning` from `if (hasXrSession)` to `if (hasXrSession && !embeddedHost)`.
    *   In `navigateToItem(navController, item)` for `UniversalSpatialFinItem`: replace direct `XrPlayerActivity.createIntentForUniversalMedia(...)` construction with `launchUniversalMedia(...)`.

#### 11. `app/unified/src/main/java/dev/spatialfin/unified/UnifiedApplication.kt` (Modify)

*   **Type / Scope**: Process-wide application lifecycle (`:app:unified`)
*   **Rationale**: Reuses the existing `mainProcessActivityLifecycleCallbacks` and `isForegroundProvider` architecture to track started embedded activities (`UnifiedMainActivity` and `MultitaskPlayerActivity`) with zero gap across playback transitions and cold-start `ACTION_VIEW`.
*   **Proposed Changes**:
    *   Add `private val startedEmbeddedActivityIds = ConcurrentHashMap.newKeySet<Int>()` and `private val isEmbeddedHostActive: () -> Boolean = { startedEmbeddedActivityIds.isNotEmpty() }`.
    *   In `mainProcessActivityLifecycleCallbacks`: add `System.identityHashCode(activity)` on `onActivityStarted` when `EmbeddedHostMode.isActive(activity)` is `true`, and remove it on `onActivityStopped` and `onActivityDestroyed`.
    *   Pass `isEmbeddedHostActiveProvider = isEmbeddedHostActive` to `FCastReceiverWiring.installOnAppStart(...)`.

#### 12. `app/unified/src/main/java/dev/spatialfin/fcast/FCastReceiverWiring.kt` (Modify)

*   **Type / Scope**: Inbound FCast receiver wiring (`:app:unified`)
*   **Rationale**: Disables Full Space autopromote for inbound LAN FCast streams while any embedded activity is started, and exposes an `internal` player factory (matching `buildCompanionRegistrar`) for reflection-free unit testing.
*   **Proposed Changes**:
    *   Add `isEmbeddedHostActiveProvider: () -> Boolean = { false }` to `installOnAppStart(...)`.
    *   Extract `internal fun buildExternalStreamPlayer(appContext: Context, prefs: AppPreferences, deviceClass: DeviceClass, isEmbeddedHostActiveProvider: () -> Boolean = { false }, isAppLocked: () -> Boolean = { false }): ExternalStreamPlayer`, constructing `IntentBasedExternalStreamPlayer` with `fullSpaceEnabled = { prefs.getValue(prefs.fcastReceiverAutopromote) && !isEmbeddedHostActiveProvider() }`, and call it from `installOnAppStart(...)`.

*   **Phase 2 Checkpoint**: `./gradlew :app:unified:compileLibreDebugKotlin :app:unified:compileTvDebugKotlin` (`libre` = XR/Phone variant; `tv` = Android TV variant)

---

### Phase 3 — Unit Tests & Repository Documentation

#### 13. `app/unified/src/test/java/dev/spatialfin/unified/EmbeddedHostModeTest.kt` (Create)

*   **Type / Scope**: Robolectric unit test (`:app:unified`, `@Config(sdk = [35], application = SpatialFinTestApplication::class)`, using the repo's Hilt-free test application)
*   **Rationale**: Tests `EmbeddedHostMode` context unwrapping, cycle safety, `PlayRequest.asNonImmersive()`, and the new `MultitaskPlayerActivity` companion intent factories.
*   **Proposed Changes**:
    *   Test `isActive` returns `false` for `Application` context, for an `Activity` without `EXTRA_EMBEDDED_HOST`, for explicit `EXTRA_EMBEDDED_HOST = false`, and for both 1-node and 2-node `ContextWrapper` cycles (terminating and returning `false`).
    *   Test `isActive` unwraps nested `ContextWrapper` chains to read `EXTRA_EMBEDDED_HOST = true` on an `Activity`, detects a direct non-`ContextWrapper` `EmbeddedHostState` mock, prefers `EmbeddedHostState(isEmbeddedHost = true)` after `activity.intent` is replaced without the extra, and prefers `EmbeddedHostState(isEmbeddedHost = false)` even when `activity.intent` carries `EXTRA_EMBEDDED_HOST = true`.
    *   Test `hasExtra(null) == false`.
    *   Test `asNonImmersive()` sets `immersive = false` on `LibraryItem` (with and without `openSyncPlayDialogOnStart`), `LocalMedia`, `NetworkMedia`, and `UriMedia`, and leaves `UniversalMedia` unchanged.
    *   Test `MultitaskPlayerActivity.createIntentForUniversalMedia` populates all four universal extras, and `createIntentForItem` returns valid intents for Movie, Episode, Season, and Series (including `startFromBeginning`) and `null` for `SpatialFinBoxSet`.

#### 14. `app/unified/src/test/java/dev/spatialfin/PlaybackLauncherTest.kt` (Modify)

*   **Type / Scope**: Robolectric unit test (`:app:unified`)
*   **Rationale**: Verifies embedded routing, `onPrepareMultitaskLaunch` suppression, SyncPlay toast blocking, Split A/V seam behavior (standard TV cast vs. Theater Audio AVR fallback), `launchUniversalMedia`, and `launchVoiceItem`.
*   **Proposed Changes**:
    *   Add helper class `EmbeddedTestContext(base: Context, val started: MutableList<Intent>, override val isEmbeddedHost: Boolean = true) : ContextWrapper(base), EmbeddedHostMode.EmbeddedHostState` wrapping `ApplicationProvider.getApplicationContext<Context>()` and overriding `startActivity(intent: Intent)` to record intents (while `onPrepareMultitaskLaunch` records `"prepareMultitask"` events in the test's `events` list).
    *   Add tests verifying:
        *   Embedded `LibraryItem`, `LocalMedia`, `NetworkMedia`, and `UriMedia` with `immersive = true` launch `MultitaskPlayerActivity` and do **not** call `onPrepareMultitaskLaunch`.
        *   `PlayRequest.UniversalMedia` launches `XrPlayerActivity` when standalone and `MultitaskPlayerActivity` when embedded (without calling `onPrepareMultitaskLaunch`).
        *   Embedded `LibraryItem` with `openSyncPlayDialogOnStart = true` displays `ShadowToast.getTextOfLatestToast()` matching `context.getString(R.string.embedded_syncplay_unavailable)`, does **not** call `onPrepareMultitaskLaunch`, and does **not** call `startActivity`.
        *   Embedded `LibraryItem` with active Theater Audio AVR (`isTheaterAvrPicked() = true`) bypasses `castSpatialItemSplitAv`, does not call `onPrepareMultitaskLaunch`, and launches `MultitaskPlayerActivity`; embedded `LibraryItem` with a standard FCast TV and stale `splitAvMode = true` (`isTheaterAvrPicked() = false`) routes to normal `castSpatialItem(...)` instead of `castSpatialItemSplitAv(...)` or local fallback.
        *   `launchVoiceItem` routes embedded items to `MultitaskPlayerActivity` (both without FCast and bypassing Theater Audio AVR), casts normally to standard receivers with stale `splitAvMode = true`, and returns `false` for non-playable items.

#### 15. `app/unified/src/test/java/dev/spatialfin/WearPlaybackLauncherTest.kt` (Modify)

*   **Type / Scope**: Robolectric unit test (`:app:unified`)
*   **Rationale**: Verifies Wear/remote launches on XR respect `EmbeddedHostMode` without regressing standalone XR/TV/Phone behavior.
*   **Proposed Changes**:
    *   Add a test using `mockk<Context>(relaxed = true, moreInterfaces = arrayOf(EmbeddedHostMode.EmbeddedHostState::class))` (or a `ContextWrapper` implementing `EmbeddedHostState`) reporting `isEmbeddedHost = true` on `DeviceClass.XR`, asserting `launchWearLibraryItem` starts `MultitaskPlayerActivity` with matching `itemId` and `itemKind`.

#### 16. `app/unified/src/test/java/dev/spatialfin/unified/XrSpaceControllerTest.kt` (Create)

*   **Type / Scope**: Robolectric unit test (`:app:unified`, `@RunWith(RobolectricTestRunner::class)`, `@Config(sdk = [35], application = SpatialFinTestApplication::class)`)
*   **Rationale**: Verifies `XrSpaceController` never calls `requestFullSpace()` / `requestHomeSpace()` or overwrites `xrLastUsedMode` while `isEmbeddedHost = true`, executing on Robolectric's main `Looper` against `SharedPreferences`-backed `AppPreferences`.
*   **Proposed Changes**:
    *   Use real `AppPreferences` backed by Robolectric `SharedPreferences` with `xrLaunchMode = "full"` and `xrLastUsedMode = "full"`, plus `mockk<Session>(relaxed = true)` and `mockk<androidx.xr.scenecore.Scene>(relaxed = true)` injected via the `internal` secondary constructor.
    *   Assert that with `isEmbeddedHost = true`, calling `applyLaunchPreference()`, `enterFullSpace()`, `enterHomeSpace()`, and `toggleSpace()` makes zero calls to `mockScene.requestFullSpace()` or `mockScene.requestHomeSpace()`, keeps `uiState.value.mode == XrSpaceMode.HOME`, and preserves `xrLastUsedMode == "full"`.
    *   Assert that with `isEmbeddedHost = false`, `enterFullSpace()` calls `mockScene.requestFullSpace()` and updates `uiState.value.mode == XrSpaceMode.FULL`.

#### 17. `app/unified/src/test/java/dev/spatialfin/fcast/FCastReceiverWiringForegroundTest.kt` (Modify)

*   **Type / Scope**: Robolectric unit test (`:app:unified`)
*   **Rationale**: Verifies that `FCastReceiverWiring.buildExternalStreamPlayer(...)` routes inbound XR FCast streams to 2D `FCastInboundPlayerActivity` while `isEmbeddedHostActiveProvider` returns `true` and to `XrFCastInboundPlayerActivity` when it returns `false`.
*   **Proposed Changes**:
    *   Add a test with `fcastReceiverAutopromote = true` calling `FCastReceiverWiring.buildExternalStreamPlayer(app, appPreferences, DeviceClass.XR, isEmbeddedHostActiveProvider = { embedded }).play(ExternalStreamRequest(ExternalStreamSource.Url("https://example/video.mp4"), "video/mp4"))`, asserting `shadowOf(app).nextStartedActivity?.component?.className` equals `FCastInboundPlayerActivity::class.java.name` when `embedded = true` and `XrFCastInboundPlayerActivity::class.java.name` when `embedded = false`.

#### 18. `GEMINI.md` (Modify)

*   **Type / Scope**: Repository architecture reference (kept in sync with code changes per `CLAUDE.md`, the repo's contributor guidelines, staying within its ~700-line budget)
*   **Rationale**: Keeps `GEMINI.md`'s descriptions of `XrSpaceController.kt`, `MultitaskPlayerActivity.kt`, `FCastReceiverWiring.kt`, and `PlaybackLauncher.kt` accurate in the same commit as the code change.
*   **Proposed Changes**:
    *   Update the `XrSpaceController.kt` (line ~75), `MultitaskPlayerActivity.kt` (line ~78), `FCastReceiverWiring.kt` (line ~98), and `PlaybackLauncher.kt` (line ~174) entries in place to document `EmbeddedHostMode` (`dev.spatialfin.extra.EMBEDDED_HOST`), `XrSpaceController`'s embedded-host guard, `UnifiedApplication` / `FCastReceiverWiring`'s embedded 2D fallback, `launchPlayback`'s `allowSplitAv` parameter, and `MultitaskPlayerActivity`'s `createIntentForUniversalMedia` / `createIntentForItem` factories.

*   **Phase 3 Checkpoint**: Run all targeted unit tests, full `:app:unified:testLibreDebugUnitTest`, `:fcast:session-ui:testDebugUnitTest`, lint, and build verification below.

### Verification Plan

*   **Compilation/Build**:
    *   `./gradlew :player:xr:compileDebugKotlin :core:ui:compileDebugKotlin :fcast:session-ui:compileDebugKotlin :app:unified:compileLibreDebugKotlin :app:unified:compileTvDebugKotlin`
    *   `./gradlew :app:unified:assembleLibreDebug :app:unified:assembleTvDebug` (confirms both XR/Phone `libre` and Android TV `tv` variants compile and package without errors).
    *   `git diff -- '**/AndroidManifest.xml'` (confirms zero manifest changes).
*   **Unit Tests**:
    *   Targeted new & modified suites:
        `./gradlew :app:unified:testLibreDebugUnitTest --tests "dev.spatialfin.unified.EmbeddedHostModeTest" --tests "dev.spatialfin.PlaybackLauncherTest" --tests "dev.spatialfin.WearPlaybackLauncherTest" --tests "dev.spatialfin.unified.XrSpaceControllerTest" --tests "dev.spatialfin.fcast.FCastReceiverWiringForegroundTest"`
    *   Full regression suites:
        `./gradlew :fcast:session-ui:testDebugUnitTest :app:unified:testLibreDebugUnitTest`
*   **Static Analysis & Linting**:
    *   `./gradlew :player:xr:lintDebug :fcast:session-ui:lintDebug :app:unified:lintLibreDebug` (confirms zero new error-level Android Lint issues against `lint-baseline.xml`; inspect the generated lint report for any new `UnusedResources` warnings since `warningsAsErrors = false`).
*   **Manual / On-Device XR Verification**:
    *   **Standalone ADB verification (no host shell required):** Launch via `adb shell am start -n dev.spatialfin.debug/dev.spatialfin.unified.UnifiedMainActivity --ez dev.spatialfin.extra.EMBEDDED_HOST true` after setting standalone `xrLaunchMode = full`:
        1.  Confirm SpatialFin opens in Home Space layout without entering Full Space, hides the `"Immersive"` NavigationRail button, hides Split A/V and Theater calibration in the Cast picker, disables 6DoF room pinning, and does not request `HAND_TRACKING` or capture secondary-hand pinch gestures.
        2.  Confirm playing a movie, local video, network video, URI video (`ACTION_VIEW`), universal plugin item, voice-launched item, and Wear/remote item all launch `MultitaskPlayerActivity`, and confirm an inbound LAN FCast stream (both while browsing and during active `MultitaskPlayerActivity` playback) launches 2D `FCastInboundPlayerActivity` rather than `XrFCastInboundPlayerActivity`.
        3.  Confirm tapping SyncPlay displays the `embedded_syncplay_unavailable` toast and does not start `XrPlayerActivity`.
        4.  Deliver a follow-up single-top `ACTION_VIEW` or `spatialfin://ma/...` intent without the extra and confirm playback still routes to `MultitaskPlayerActivity`.
        5.  Force-stop and relaunch SpatialFin without `dev.spatialfin.extra.EMBEDDED_HOST`; confirm standalone `xrLaunchMode = full` was preserved, hand-tracking permission prompts on a fresh install, and playback launches `XrPlayerActivity` in Full Space.
    *   **Embedded host `SpatialActivityPanel` verification (with an embedding XR host build):**
        1.  Confirm `Session.create(this)` succeeds (voice button and Music Assistant overlays remain mounted) and `MultitaskPlayerActivity` stays inside the host's panel task stack without evicting the host's Full Space.
        2.  Confirm `Toast` (blocked SyncPlay) and `SpatialDialog` (Cast QR / settings modal) render visibly without clipping or crashing inside the embedded panel.
        3.  Confirm an inbound LAN FCast stream opens 2D `FCastInboundPlayerActivity` in a separate flat Home Space window without Full Space eviction.
        4.  Confirm cold-start `ACTION_VIEW` + `EXTRA_EMBEDDED_HOST = true` starts `MultitaskPlayerActivity` (keeping inbound FCast in 2D) and record panel behavior when playback closes after `UnifiedMainActivity.finish()`.

--------------------------------------------------------------------------------

<!-- Provenance: Initial draft and two-pass Elephant-Goldfish Model (EGM) review consolidation. -->

*Drafted with EGM*
