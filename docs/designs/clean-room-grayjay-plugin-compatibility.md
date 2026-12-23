# Clean-Room Grayjay Plugin Compatibility for SpatialFin

*   **Author:** Ignacio
*   **Status:** Proposed
*   **Date:** 2026-12-23

---

## Overview

SpatialFin is a GPLv3 media client shipping across Android XR, Android Phone/Beam Pro, Android TV, Wear OS, and WebXR. Its existing `:plugins` module runs lightweight JavaScript plugins inside `quickjs-kt` with basic HTTP, HTML parsing, and single-URL stream resolution into Media3, allowing users to watch online video sources without a Jellyfin server.

This design rebuilds SpatialFin's plugin runtime, security boundary, Media3 playback pipeline, and discovery surfaces so unmodified third-party **Grayjay plugins** install, authenticate, browse, and play across **Android XR**, **Phone/Beam**, and **Android TV** for the v1 playback, auth, and discovery surface (excluding on-TV WebView/`Browser` execution, Comments, Live Chat, and Subscriptions). All implementation and committed test fixtures follow GPLv3 clean-room provenance (never inspecting or copying FUTO Source First License code) and the Google Play constraints defined in [Non-Functional Requirements](#non-functional-requirements).

### Key Terms

*   **`source.js` polyfill:** Built-in JavaScript classes (`PlatformVideoDetails`, `PlatformAuthorLink`, `ContentPager`, `VideoUrlSource`, etc.) that Grayjay plugins expect before their own code runs.
*   **Universal media (`PlayerContentSource.UNIVERSAL`):** SpatialFin's non-Jellyfin media path used by plugin items (`UniversalMediaItem`, `UniversalSpatialFinItem`, `PlayRequest.UniversalMedia`, mapped into `PlayerItem` for player launch).
*   **Beam / Beam Pro (`:player:beam`):** SpatialFin's phone and USB-C DisplayPort glasses form factor; grouped with Phone because both share the phone shell (`:shell:beam`), while glasses require Tier 0 zero-copy `SurfaceView` rendering for Widevine Digital Rights Management (DRM).
*   **`libre` and `tv` product flavors:** SpatialFin's two Android app variants (`libre` ships Phone/Beam + XR to Google Play; `tv` ships Android TV). Library modules without variant-specific code stay flavorless so the Android Gradle Plugin (AGP) resolves them uniformly across both flavors.
*   **`userScope` and `SessionMode.STANDALONE_SOURCES`:** Storage partition key isolating plugin data per signed-in Jellyfin user (`userId` UUID string) or `"default"` when running without a Jellyfin server (`SessionMode.STANDALONE_SOURCES`).
*   **`UnMux` (`UnMuxVideoSourceDescriptor`):** Streams delivered as separate video-only and audio-only URLs combined during playback.
*   **Range-based synthetic DASH (`VideoUrlRangeSource` / `AudioUrlRangeSource`):** Streams paired with byte-range offsets (`initStart/initEnd`, `indexStart/indexEnd`) compiled into an in-memory Dynamic Adaptive Streaming over HTTP (DASH) manifest so ExoPlayer runs adaptive bitrate (ABR) and track switching.
*   **`RequestModifier`:** Per-stream HTTP header rules (`Referer`, `Origin`, `User-Agent`, cookies) required by CDNs to serve media segments without HTTP `403` errors.
*   **`JSON3` subtitles:** Structured JSON caption tracks with per-word timing and screen-position cues, converted lazily to SubStation Alpha (ASS) when `libass` is active or WebVTT otherwise.
*   **`PlaybackTracker`:** Periodic playback-progress hook invoked by the host at the plugin-returned `nextRequest` interval (clamped to `>= 5 s`) so platforms can update watch history.
*   **Grayjay auth/CAPTCHA manifest fields (`cookiesToFind`, `cookiesExclHttpOnly`, `headersToFind`, `domainHeadersToFind`, `completionUrl`):** Manifest declarations specifying which cookie names (`cookiesToFind`, optionally excluding `HttpOnly` cookies when `cookiesExclHttpOnly` is set) and request headers (`headersToFind`, per-domain `domainHeadersToFind`) the host WebView captures once navigation reaches `completionUrl`.
*   **SpatialFin manifest extensions vs. Grayjay fields:** SpatialFin optional manifest fields (`homeRows`, `homeRowTemplates`, `projection`, `stereoMode`, `presentation`) configure Home rows, XR spherical/stereoscopic hints, and vertical feed labels. Standard Grayjay manifests already declare `capabilities`; `rowJson` is a runtime argument SpatialFin passes to `source.getHome(rowJson)` only when a manifest declares `homeRows` or `homeRowTemplates`.
*   **`ContentKeyManager` and `DEK`:** SpatialFin's key manager holding a 32-byte Data Encryption Key (DEK) wrapped by Android Keystore when App Lock is off (`StoredDekMode.OFF`, including lockless TVs) or bound to PIN/Biometrics when enabled, keeping the same DEK across `Off ↔ PIN ↔ Biometric` changes.
*   **`TOFU`, `SPKI`, `SSRF`, `LRU`, `LMK`, `JCA`, `NIC`:** Trust On First Use; Subject Public Key Info; Server-Side Request Forgery; Least Recently Used; Android Low Memory Killer; Java Cryptography Architecture; Network Interface Card.

---

## The Problem

Today, SpatialFin's `:plugins` module only runs adapted or minimal scripts (such as SpatialFin's PeerTube example). Installing unmodified Grayjay plugins fails across five areas:

1.  **Incompatible runtime contract and lifecycle:** SpatialFin creates and destroys a fresh QuickJS VM on every `getHome`, `search`, or stream-resolve call, passes an empty `savedState`, never calls `source.saveState()` or `source.disable()`, discards stateful `Pager` objects (`nextPage()`), runs `setTimeout` synchronously, omits the `plugin` global, and uses mismatched class constructors (for example, `PlatformAuthorLink` expects a single options object instead of Grayjay's positional arguments).
2.  **Missing bridges and response bugs:** `RealHttpBridge` supports only `GET` and `POST`, executes `http.batch()` sequentially, omits post-redirect `response.url`, collapses duplicate headers, ignores `useAuth`, and misclassifies `.m3u8` and `.js` payloads as binary Base64. `RealDOMParserBridge` omits the lowercase `domParser` global, lacks most tree-traversal properties, and retains every parsed Jsoup `Element` indefinitely in a persistent runtime. SpatialFin lacks `Browser` and `Captcha` bridges.
3.  **Incomplete media playback:** Stream resolution takes only the first URL from `videoSources`, causing unmuxed platforms to play silent video and discarding quality/audio variants, `VideoUrlRangeSource` byte ranges, raw HLS manifests, `RequestModifier` headers, external subtitles (including `JSON3`), chapters, `PlaybackTracker`, and Widevine DRM. Universal playback also omits Media3's `libass` subtitle-extraction bypass, swallows initialization exceptions into a black screen, and uses legacy `android.widget.VideoView` for vertical feeds.
4.  **Broken security, privacy, and multi-process boundaries:**
    *   `XrPlayerActivity` runs in an isolated `:xrplayer` process that skips main-process App Lock initialization and terminates via `Process.killProcess()` on exit. Running persistent runtimes, `saveState()`, or WebViews in `:xrplayer` causes concurrent unsynchronized writes across processes, API 28+ multi-process WebView crashes, and incompatible XR Widevine setup (because XR's `SurfaceEntity` must know `isDrmProtected` before its single creation and cannot be disposed or recreated).
    *   `RealHttpBridge` falls back to an unguarded OkHttp client on SSRF builder error, while plugin HTTP, Media3, and Coil thumbnail fetches allow `PUBLIC_OR_LAN` (or unguarded HTTP) by default.
    *   `scriptSignature` / `scriptPublicKey` verification and `allowUrls` / `allowEval` restrictions are unenforced, `PluginAuthDialog` writes raw cookies to plaintext `settings.json`, `console.log` writes unredacted signed URLs into diagnostic log files, and R8 release builds have no keep rules for `quickjs-kt` or plugin DTOs.
5.  **Incomplete discovery and Android TV ergonomics:** SpatialFin invokes only Home, Search, and single-URL resolution—omitting Search filters, URL routing, Channels, and Playlists. Android TV lacks a D-pad-navigable plugin management screen and has no encrypted way to install URLs or handle OAuth/CAPTCHA logins without relying on absent or touch-only TV WebViews.

The proposed design rebuilds the plugin runtime, security boundary, Media3 playback pipeline, and discovery flows inside SpatialFin's `:main` process (bridged to `:xrplayer` via same-UID Binder IPC), split across three flavorless acyclic modules and delivered in five gated vertical slices (see [Rollout, Compatibility & Rollback](#rollout-compatibility--rollback)).

---

## Goals

*   **Clean-room Grayjay plugin compatibility:** Run unmodified third-party Grayjay plugins across **Android XR**, **Phone/Beam**, and **Android TV** (excluding headless `Browser` WebView challenges on Android TV in v1) under GPLv3 clean-room provenance documented in `plugins/CLEAN_ROOM_PROVENANCE.md`.
*   **Measurable compatibility benchmark:** Pass an in-tree GPLv3 synthetic `MockWebServer` CI conformance suite covering six capability profiles, plus out-of-tree manual hardware smoke checks on unmodified third-party Grayjay plugins before release:
    1.  **Federated HLS profile (e.g., PeerTube)** — HLS/progressive playback, instance settings, pagination, optional LAN self-hosted opt-in.
    2.  **Stateful JSON-RPC profile (e.g., Odysee)** — `plugin.config.constants`, `saveState()`, multi-page `Pager.nextPage()`, JSON-RPC `POST`, chapters, subtitles.
    3.  **Live GraphQL profile (e.g., Twitch)** — live HLS, `RequestModifier` custom headers, GraphQL `Http`, optional login.
    4.  **Adaptive UnMux profile (e.g., YouTube)** — `UnMuxVideoSourceDescriptor`, `VideoUrlRangeSource`/`AudioUrlRangeSource` synthetic DASH, lazy `JSON3` subtitles, `allowEval`, `PlaybackTracker`, spherical XR180/360 metadata, and `Browser` headless WebView on Phone/Beam and XR (non-Browser paths or typed `BROWSER_UNSUPPORTED_ON_TV` degradation on TV).
    5.  **Audio-only profile (e.g., SoundCloud)** — foreground audio-only `AudioUrlSource` playback, playlists, search filters, artwork fallback.
    6.  **Widevine DRM synthetic fixture** — public Widevine L1/L3 test streams validating XR `SurfaceProtection.PROTECTED`, Beam external glasses Tier 0 `SurfaceView`, and automatic L1→L3 fallback.
*   **Single-owner `:main` runtime and bounded resource caps:** Keep all QuickJS runtimes, encrypted auth/state storage, and `WebView` sessions inside `:main` behind an internal `JsRuntime` boundary backed by version-locked `quickjs-kt` (16 KB Executable and Linkable Format [ELF] page-aligned on 64-bit ABIs and R8-protected), enforcing the per-device quotas in the Canonical Quotas table (Technical Plan 2).
*   **Fail-closed security and host-only credential custody:** Enforce RSA `scriptSignature`/`scriptPublicKey` TOFU pinning with re-consent when security-sensitive manifest fields change, explicit consent for unsigned plugins, and `PUBLIC_INTERNET_ONLY` SSRF confinement across every outbound path (with per-plugin LAN opt-in). Enforce `allowUrls` domain checks on JS `Http`, WebViews, Widevine license POSTs, and credential injection; neutralize dynamic code paths when `allowEval=false` (with install consent for `allowEval=true`); store credentials in `ContentKeyManager`-backed AES-256-GCM storage; redact plugin logs; and stamp active plugin metadata into crash diagnostics.
*   **Multi-stream Media3 playback:** Support multi-quality/audio `UnMux`, codec-family-grouped synthetic DASH for range sources, raw DASH/HLS, URI-keyed `RequestModifier` headers, external subtitles (VTT/SRT/TTML/ASS and lazily converted `JSON3` routed through `libass`/Media3), Widevine DRM, chapters, foreground audio-only playback, `PlaybackTracker`, and dynamic XR projection/stereo updates.
*   **Core discovery and TV/XR handoff:** Support source-badged Home rows (preserving SpatialFin `homeRows`, `homeRowTemplates`, `projection`, and `stereoMode`), Search with `getSearchCapabilities()` filters, URL routing (`isContentDetailsUrl`, `isChannelUrl`, `isPlaylistUrl`), Channel and Playlist screens, `grayjay://plugin/` QR and paste-URL parsing, D-pad-navigable TV plugin management, browser-accessible `:41230` manifest URL install, and TLS 1.3/1.2 SPKI-pinned Phone → TV and Phone → XR auth/CAPTCHA handoff.
*   **Google Play compliance and safe upgrade migration:** Meet all Play constraints in [Non-Functional Requirements](#non-functional-requirements) and migrate existing SpatialFin v1 plugin installs and plaintext cookies without losing installed plugins.

---

## Non-Goals

*   **WebXR (`/web/`) plugin execution in v1:** Direct browser execution fails due to CORS and `HttpOnly` cookie restrictions; Companion-proxied WebXR support is deferred.
*   **Cross-platform creator Subscriptions feed and background polling:** Deferred to a later phase.
*   **Comments, Sub-comments, Live Chat UI, and `http.socket` WebSocket bridge:** Deferred together to a future Live Chat phase (no v1 browse or playback benchmark requires WebSockets).
*   **`ByteSkipDataSource` and `LocalVideoSource` in v1:** Neither is exercised by v1 targets (`LocalVideoSource` also conflicts with `canDownload = false` and `file://` blocking); v1 retains `byteSkip: Int = 0` on the contract DTO and rejects `byteSkip > 0` or `LocalVideoSource` with `SOURCE_UNSUPPORTED`.
*   **Offline downloading of third-party plugin streams:** `canDownload = false` is enforced across models, UI, and players.
*   **Bundling V8 (`v8-android` / Javet) in v1:** Deferred behind the internal `JsRuntime` boundary unless live benchmarks prove QuickJS insufficient.
*   **On-TV WebView (`Browser` headless execution and interactive TV login/CAPTCHA):** Excluded on Android TV in v1 to avoid Google Play TV D-pad quality (`TV-DP`) rejections and absent/touch-only TV WebView packages; TV supports Phone-assisted `login`/`captcha` handoff and returns `BROWSER_UNSUPPORTED_ON_TV` for `Browser` package calls.
*   **Custom swipe vertical-feed ExoPlayer (`VerticalExoPlayerFeed`):** `presentation: "verticalVideoFeed"` items open in each form factor's standard player (`BeamPlayerActivity`, `XrPlayerActivity`, `TvPlayerActivity`) with Next/Previous controls rather than adding a second ExoPlayer lifecycle inside `:plugins:ui`.
*   **Claiming `grayjay://` in `AndroidManifest.xml`:** Prevents intent collisions with the official Grayjay app and Play impersonation risk; SpatialFin parses `grayjay://plugin/...` only inside its QR scanner and URL input field, using `spatialfin://plugin?url=...` for OS deep links.
*   **Inspecting, translating, or linking FUTO SFL code:** Prohibited across all implementation, polyfills, and committed test fixtures.

---

## Open Questions

None.

---

## Critical User Journeys (CUJs)

### CUJ 1: Installing and Updating a Grayjay Plugin via QR or URL

*   **Given:** A user on Phone/Beam, Android XR, or Android TV opens **Sources → Plugins** (unlocked, or on a TV with App Lock off) with no preinstalled plugins.
*   **When:** The user scans a `grayjay://plugin/https://...` QR code (Phone/XR), pastes a manifest URL, or submits a manifest URL from a phone browser via the TV/XR `:41230` QR handoff.
*   **Then:**
    *   SpatialFin fetches the manifest (`<= 512 KiB`) and script (`<= 8 MiB`) over HTTPS (allowing HTTPS→HTTPS CDN redirects such as GitHub Releases while stripping credentials, blocking HTTPS→HTTP downgrades, and enforcing `PUBLIC_INTERNET_ONLY` unless the user explicitly enters or confirms a LAN manifest URL).
    *   SpatialFin verifies RSA `scriptSignature` against `scriptPublicKey` (or marks the script unsigned) and displays a **Plugin Install Review** sheet showing origin, signature status, allowed domains (`allowUrls`), wildcard or `allowEval=true` warnings when present, and a default-OFF **Allow Local Network Access** toggle.
    *   On confirmation, SpatialFin pins the canonical pre-redirect manifest URL, `scriptPublicKey`, and a SHA-256 digest of security-sensitive manifest fields (`allowUrls`, `allowEval`, `authentication.*`, `captcha.*`, `packages`, `sourceUrl` origin). Subsequent updates that change `manifest.id`, swap the pinned key, fail signature checks, or downgrade signed → unsigned are rejected until uninstall/reinstall; signed updates that expand or alter security-sensitive manifest fields require explicit re-consent.

### CUJ 2: Multi-Quality Adaptive Playback Across Phone, XR Full Space, and TV

*   **Given:** An unmodified Grayjay plugin is installed and the user selects an item returning an `UnMuxVideoSourceDescriptor` with multiple `VideoUrlRangeSource` / `AudioUrlRangeSource` renditions, `RequestModifier` headers, chapters, `JSON3`/VTT/ASS subtitles, and `PlaybackTracker`.
*   **When:** The user starts playback on Phone/Beam, Android XR (`:xrplayer` or `MultitaskPlayerActivity`), or Android TV.
*   **Then:**
    *   `PluginPlaybackSessionGateway` resolves `PlatformVideoDetails` in `:main` (surfacing typed error banners instead of a black screen on failure). On XR Full Space, `PlaybackLauncher` resolves pre-launch so `:main` determines `isDrmProtected` and completes any `Browser`/`Captcha` prompt before launching `:xrplayer` with a compact `playbackSessionId`.
    *   Media3 compiles a codec-family-grouped synthetic DASH manifest (or falls back to `MergingMediaSource` for non-range pairs) with per-URI `RequestModifier` headers, exposes resolutions and audio tracks in the track picker, renders lazily converted `JSON3` and VTT/ASS captions through `libass`/Media3, displays chapters, applies XR 180°/360°/stereo metadata, and sends `PlaybackTracker` pings to `:main`.

### CUJ 3: Host-Only Credential Custody, CAPTCHA Recovery, and App Lock Teardown

*   **Given:** A plugin declares `config.authentication` or throws `CaptchaRequiredException` during browse or resolution.
*   **When:**
    *   On **Phone/Beam** (or **XR** in-headset): The user completes login or CAPTCHA inside SpatialFin's ephemeral WebView sheet (`SpatialDialog` on XR).
    *   On **Android TV** (or **XR** via "Sign in from Phone"): The user scans the `sfauth://v1` QR code inside SpatialFin Phone's QR scanner, confirms the Phone-side consent sheet (target device name, target LAN IP, plugin ID, `loginUrl` origin, cookie domains), completes the WebView login/CAPTCHA using the target plugin's `User-Agent`, and sends the captured bundle over TLS 1.3/1.2 with SPKI pinning.
*   **Then:**
    *   WebView cookies, storage, and cache are wiped before opening and immediately after capture; only manifest-declared auth cookies and headers are stored in per-`(userScope, pluginId)` AES-256-GCM storage keyed via `ContentKeyManager`.
    *   Plugin JS sees `bridge.isLoggedIn() == true` without reading raw tokens; OkHttp interceptors inject credentials only on `useAuth == true` requests matching `allowUrls` and the captured domain (HTTPS-only on the internet; HTTP allowed only on explicitly opted-in LAN hosts).
    *   When App Lock transitions to `LOCKED` (or the user switches/logs out), persistent runtimes abort without running `saveState()`, in-memory credentials are zeroed, cached playback plans are revoked, and active universal playback terminates.

### CUJ 4: Self-Hosted LAN Plugin Opt-In vs. Default SSRF Blocking

*   **Given:** A user installs a PeerTube plugin pointing to a self-hosted LAN instance (`https://192.168.1.50` or `http://peertube.local`) alongside a public internet plugin.
*   **When:** Either plugin contacts a private RFC 1918, loopback, or link-local IP via `Http`, `Browser`, Media3, or Coil thumbnails.
*   **Then:**
    *   By default, `PluginNetworkPolicy` blocks the request (`SSRF_BLOCKED`) and displays a notice naming the plugin and blocked host with a one-tap link to the plugin's **Allow Local Network Access** setting.
    *   After the user enables LAN access for that plugin, RFC 1918 and local-network requests matching `allowUrls` succeed for it while all other plugins remain confined to `PUBLIC_INTERNET_ONLY`.

### CUJ 5: Discovery, Stateful Pagination, Search Filters, Channels, Playlists, and URL Routing

*   **Given:** Multiple Grayjay plugins are installed alongside optional Jellyfin servers (or in `SessionMode.STANDALONE_SOURCES`, using `userScope = "default"`).
*   **When:** The user browses source-badged Home rows, scrolls past page 1, applies Search filters (`getSearchCapabilities`), opens a Channel or Playlist, or pastes a link into Open URL.
*   **Then:**
    *   Plugins run inside the bounded `:main` LRU pool without stalling Jellyfin Home or sibling plugins if one plugin times out; the active Browse/Channel/Playlist screen pins its runtime so `Pager.nextPage()` continues across pages (showing a one-tap "Reload list" button after eviction).
    *   Open URL pre-filters installed plugins against their cached `allowUrls` hosts before booting any VM, runs `isContentDetailsUrl`, `isChannelUrl`, and `isPlaylistUrl` on matching candidates, shows a disambiguation picker if multiple plugins match, displays an "Unsupported URL" message if no plugin matches, and routes to playback, Channel view, or Playlist queue.

### CUJ 6: Widevine DRM and Foreground Audio-Only Playback

*   **Given:** A user plays a DRM-protected stream (synthetic Widevine fixture) or an audio-only track (such as SoundCloud `AudioUrlSource` with empty `videoSources`).
*   **When:** Playback starts on XR, Phone/Beam (including USB-C DisplayPort glasses), or Android TV.
*   **Then:**
    *   For Widevine DRM: `:main` passes `isDrmProtected = true` before launching `:xrplayer` so `SurfaceEntity` creates once with `SurfaceProtection.PROTECTED` on a flat `Quad` (never curved `CustomMesh`), disables XR voice `PixelCopy`, Split-A/V, FCast relay, and Local Watch Together, pins Beam external glasses to Tier 0 zero-copy `SurfaceView`, executes `:xrplayer` license POSTs over Binder IPC in `:main`, and performs an automatic single-shot retry with Widevine L3 (`securityLevel = "L3"`) if L1 fails (showing `DRM_LICENSE_FAILED` if L3 fails).
    *   For all universal items (both video and audio-only): playback enforces foreground-only behavior (pausing in `onStop()`, ignoring background-playback preferences, disabling background PiP, never binding SpatialFin's background audio `JellyfinAudioMediaSessionService`, and rejecting `MediaSession` play commands while not `STARTED`). Audio-only items start without waiting on video first-frame gates and render track artwork and metadata.

### CUJ 7: Upgrading Existing SpatialFin Plugin Installs

*   **Given:** An existing SpatialFin user upgrades with previously installed plugins using plaintext `settings.json` cookies, unsigned scripts, `source.resolveVideoUrl`, and SpatialFin manifest extensions (`homeRows`, `projection`, `stereoMode`).
*   **When:** The upgraded app launches and loads the user's plugin store (or unlocks App Lock for the first time if App Lock is active).
*   **Then:**
    *   Existing installs migrate non-destructively to `plugin_store_version = 2`, pre-existing unsigned installs are tagged `LEGACY_UNSIGNED_GRANDFATHERED` (runnable until updated, at which point re-consent and key pinning apply), plaintext cookie settings migrate atomically into `PluginAuthVault` once unlocked and are removed from `settings.json` after encrypted commit succeeds, `source.resolveVideoUrl` remains a fallback when `source.getContentDetails` is absent, and `rowJson` is passed to `source.getHome(...)` only when the manifest declares `homeRows` or `homeRowTemplates`.

---

## Technical Plan (Architecture)

### 1. Module Graph & Process Boundaries

#### Three-Module Flavorless Split

Split SpatialFin's combined `:plugins` module into **three flavorless Gradle libraries** (`:plugins:contract`, `:plugins:runtime`, `:plugins:ui` — matching `:data`, `:settings`, `:localsync`, `:setup`, `:player:core`, and `:player:local`, so AGP resolves them uniformly across `libre` and `tv` variants).

*Diagram direction:* `A ──► B` means **`A` depends on `B`**.

```text
                       ┌───────────────────────────────────────┐
                       │             :app:unified              │
                       │ (wires :plugins:runtime + process DI) │
                       └───┬──────────┬──────────┬─────────┬───┘
                           │          │          │         │
          ┌────────────────┘          │          │         └──────────────────┐
          ▼                           ▼          ▼                            ▼
┌───────────────────┐        ┌────────────┐ ┌───────────┐            ┌────────────────┐
│ :plugins:runtime  │        │:shell:beam │ │ :shell:tv │            │   :player:xr   │
│ QuickJS (internal)│        │:modes:film │ │ (D-pad;   │            │ (NO runtime!)  │
│ Bridges, AuthVault│        └─────┬──────┘ │  NO UI/   │            └───────┬────────┘
│ RSA Pin, TLS/Auth │              │        │  WebView) │                    │
│ (NO :core)        │              ▼        └─────┬─────┘                    ▼
└────────┬──────────┘        ┌────────────┐       │                  ┌────────────────┐
         │                   │:plugins:ui │       │                  │ :player:local  │
         │                   │ Compose UI │       │                  │ Coordinator,VM │
         │                   │ AuthSheet  │       │                  └───────┬────────┘
         │                   │ (NO Media3)│       │                          │
         │                   └─────┬──────┘       │                          ▼
         │                         │              │                  ┌────────────────┐
         │                         │              │                  │  :player:core  │
         │                         │              │                  │ Media3, DASH,  │
         │                         │              │                  │ Lazy JSON3     │
         │                         │              │                  └───────┬────────┘
         │                         ▼              ▼                          │
         │                   ┌──────────────────────────┐                    │
         ├──────────────────►│    :plugins:contract     │◄───────────────────┘
         │                   │ DTOs, Repository/Gateway │◄──── :core / :setup
         │                   │ Policy, ImageModel, IPC  │      (XrSessionSvc,
         │                   └────────────┬─────────────┘       LanSetupServer)
         │                                │
         ▼                                ▼
┌──────────────────┐             ┌───────────────────────┐
│    :settings     │             │         :data         │
│ ContentKeyMgr,   │             │ SafeUrlPolicy,        │
│ AppLockObserver  │             │ ActiveSessionObserver,│
└──────────────────┘             │ EphemeralTlsIdentity, │
                                 │ PhysicalLanAddr,      │
                                 │ CrashContextSnapshot  │
                                 └───────────────────────┘
```

*   **Zero `:plugins:runtime` dependency outside `:app:unified`:** `:plugins:ui`, `:modes:film`, `:shell:beam`, `:shell:tv`, `:player:core`, `:player:local`, `:player:xr`, `:core`, and `:setup` depend only on `:plugins:contract` (never `:plugins:runtime`). `:plugins:contract` defines the repository, playback gateway, handoff, interaction broker, and lifecycle-cleanup interfaces; `:app:unified` wires `:plugins:runtime` implementations in `:main` and routes `:xrplayer` playback through the `XrPlayerSessionService` Binder adapter via runtime process dispatch (`dagger.Lazy` gated on `appPreferences.isMainProcess`), with constructor assertions enforcing `:main`-only instantiation of `:plugins:runtime`.
*   **Zero `:core` dependency in `:plugins:runtime`:** `:plugins:runtime` depends only on `:plugins:contract`, `:data`, and `:settings` (keeping LiteRT, ML Kit, Media3, WorkManager, and Compose out of `:plugins:runtime`). Moving `PhysicalLanAddressResolver` and `CrashContextSnapshot` from `:core` into `:data` (preserving their package names) lets `:plugins:runtime` access LAN interface filtering and crash-context stamping without touching `:core`. User scope comes directly from `:data`'s existing `ActiveSessionObserver`.
*   **`:shell:tv` isolation from Phone UI and `WebView`:** `:shell:tv` depends on `:plugins:contract` (not `:plugins:ui`) and renders its own `androidx.tv.material3` D-pad screens, keeping Phone Material3 screens and `EphemeralWebViewHost` out of `:shell:tv`.
*   **Shared TLS identity in `:data`:** Extract only the generic EC P-256 ephemeral certificate and SPKI-pinning utility (`EphemeralTlsIdentity`) into `:data` alongside its BouncyCastle R8 keep rules, updating `:localsync`'s `EphemeralTlsContext` to delegate to it while keeping Local Watch Together helpers in `:localsync`. `:plugins:runtime` has no direct BouncyCastle dependency and uses Android JCA for all plugin RSA/HKDF/digest crypto.
*   **QR scanning without a 4th module:** `:plugins:ui` exposes a QR-scanner callback slot consumed by Phone/XR shells (reusing `:setup`'s `RawQrCodeScanner`), and `:setup` consumes `LanPluginHandoffHandler` from `:plugins:contract` for `:41230` browser installs.

#### Single-Owner `:main` Process Model vs. `:xrplayer`

`XrPlayerActivity` runs in `android:process=":xrplayer"` and exits via `Process.killProcess()`, whereas `MultitaskPlayerActivity` (XR Home Space 2D player), `BeamPlayerActivity`, and `TvPlayerActivity` run in `:main`. Therefore, **`:main` is the sole owner of all QuickJS runtimes, encrypted state/credential vaults, and WebViews**:

```text
┌──────────────────────────── :main PROCESS ────────────────────────────┐
│  • PluginRuntimeManager (LRU QuickJS Actor Pool, FIFO mailbox)        │
│  • ActiveCallTracker (out-of-band I/O & broker cancellation)          │
│  • Bridges: Http / DOMParser / Utilities / HeadlessBrowser            │
│  • PluginAuthVault (AES-256-GCM via ContentKeyManager DEK)            │
│  • EphemeralWebViewHost (AuthCapture sheet in :plugins:ui)            │
│  • XrPlayerSessionService (same-UID Binder IPC)                       │
│                                  ▲                                    │
└──────────────────────────────────┼────────────────────────────────────┘
                                   │ Same-UID Binder IPC:
                                   │ • Fetch / resolve PluginPlaybackPlan
                                   │   (stream-scoped origin-bound headers,
                                   │    PFD overflow > 64 KiB)
                                   │ • Widevine DRM license POSTs
                                   │ • PlaybackTracker ticks & 403 refresh
                                   │ • Session teardown / AppLock revoke
┌──────────────────────────────────┼────────────────────────────────────┐
│                                  ▼         :xrplayer PROCESS          │
│  XrPlayerActivity (no QuickJS, no WebView, no Auth Vault, no DEK)     │
│  • SurfaceEntity created ONCE (PROTECTED flat Quad if DRM)            │
│  • Unified PluginNetworkPolicy OkHttp client (direct CDN + scoped     │
│    auth headers on allowUrls/captured domains, stripped on redirect)  │
└───────────────────────────────────────────────────────────────────────┘
```

*   **Unified gateway resolution:** `PluginPlaybackCoordinator` (`:player:local`) calls `PluginPlaybackSessionGateway` across all form factors. Phone/Beam, TV, and `MultitaskPlayerActivity` resolve in-process inside `:main`. On XR Full Space, `PlaybackLauncher` resolves pre-launch in `:main` (showing a cancellable loading dialog if resolution or `Browser`/`Captcha` takes >300 ms) so `:main` determines `isDrmProtected`, caches the `PluginPlaybackPlan`, and passes compact extras (`pluginId`, `playbackSessionId`, `isDrmProtected`, `projection`, `stereoMode`, `isAudioOnly`, `title`) to `XrPlayerActivity`.
*   **In-player queue resolution & mixed-DRM transitions:** Playlist ("Play All") and `verticalVideoFeed` Next/Previous navigation inside `:xrplayer` resolve item N+1 via `TX_RESOLVE_PLUGIN_ITEM` on `XrPlayerSessionService`. Newly resolved sessions enter a `PENDING_ATTACH` (`15 s` TTL) state decoupled from the dying `clientToken` so an `XrPlayerActivity` self-relaunch across a `NONE ↔ PROTECTED` DRM boundary never races against `DeathRecipient` revoking the old process's sessions. If item N+1 triggers `LOGIN_REQUIRED` or `CAPTCHA_REQUIRED`, `:xrplayer` receives `STATUS_INTERACTION_REQUIRED` and returns to `:main` to run the interactive WebView before resuming.
*   **Process teardown & App Lock:** `:xrplayer` continues to fail closed on `onServiceDisconnected` and terminates immediately on `AppLock.LOCKED`; `:main` revokes cached playback plans on `:xrplayer` exit, `DeathRecipient`, or `AppLock.LOCKED`.

### 2. JS Runtime, Lifecycle & Clean-Room Polyfills

#### Internal `JsRuntime` Boundary & `quickjs-kt` Alignment

Keep `JsRuntime` `internal` to `:plugins:runtime` as a thin wrapper over `quickjs-kt` (with no custom `JsValue` boxing hierarchy). Lock Android (`quickjs-kt`) and JVM test (`quickjs-kt-jvm`) artifacts to the same version in the catalog, ship R8 keep rules via `consumer-rules.pro`, and verify 16 KB ELF alignment on packaged 64-bit `libquickjs*.so` binaries in CI.

#### `PluginRuntimeManager` State Machine & Canonical Quotas

Each `(userScope, pluginId)` runtime runs in a single-threaded FIFO coroutine actor confined to one dedicated dispatcher:

```text
UNLOADED ──(load + source.enable)──► ENABLED ◄──(pause watchdog / lock plugin)──► HEADLESS_BROWSER
                                        │
                  ┌─────────────────────┴─────────────────────┐
                  │                                           │
   (idle 120s / LRU evict / TRIM_MEMORY)       (AppLock.LOCKED / watchdog / crash)
                  ▼                                           │
               SAVING (<= 500 ms saveState + disable)         │ (skip JS!)
                  │                                           │
                  └─────────────────────┬─────────────────────┘
                                        ▼
             DISPOSED (close VM on actor thread, cancel ActiveCallTracker, clear handles)
```

*   **Actor thread safety:** `QuickJs.close()` runs solely on the actor's dedicated thread after the interrupted call unwinds. If an uninterruptible native/Jsoup call exceeds a `2 s` post-interrupt grace window, the runtime detaches the tainted thread and frees the LRU slot rather than calling `close()` cross-thread.
*   **Natural `saveState()` checkpoints:** Persist encrypted `state.enc` (`<= 512 KiB`, `<= 500 ms`) after `enable()`, after auth/settings updates, on `ProcessLifecycleOwner` `ON_STOP` (before App Lock zeroes the DEK), and on `120 s` idle / LRU eviction / `TRIM_MEMORY`. Never run JS `saveState()` after `AppLock.LOCKED` or a watchdog/crash abort.
*   **Selective circuit breaker:** Trip the 3-consecutive-fault circuit breaker only on untrusted plugin faults (`JS_TIMEOUT`, QuickJS OOM/crash, uncaught `enable()` exception)—never on `BROWSER_UNSUPPORTED_ON_TV`, user cancel, `INTERACTION_BUSY`, `INTERACTION_IN_PROGRESS`, `LOGIN_REQUIRED`, `CAPTCHA_REQUIRED`, `SSRF_BLOCKED`, or offline errors.

| Resource / Limit | Android TV (`DeviceClass.TV`) | Phone / Beam / XR | Notes |
|---|---|---|---|
| Warm QuickJS LRU pool | Max `2` runtimes | Max `4` runtimes | Reference-counted pinning strictly for active `PlaybackTracker` + single focused Browse/Channel/Playlist screen (never Home/Search/URL fan-out); FIFO waiter queue; evicted after `120 s` idle |
| Native QuickJS heap | `24 MiB` | `48 MiB` | Enforced via runtime memory cap |
| Native QuickJS stack | `512 KiB` | `1 MiB` | Fixed per-device-class byte limit |
| Execution watchdog | `15 s` browse / `30 s` resolve | `15 s` browse / `30 s` resolve | Paused during `HEADLESS_BROWSER` (`30 s` cap); aborts JS interrupt + out-of-band `ActiveCallTracker` I/O |
| `ActiveCallTracker` & teardown | Immediate cancel | Immediate cancel | Lock-free registry of `OkHttp.Call` + broker deferreds; skips `saveState()` on `AppLock.LOCKED` / abort |
| `saveState()` size & time | `<= 512 KiB` / `<= 500 ms` | `<= 512 KiB` / `<= 500 ms` | Encrypted as `state.enc` via `PluginAuthVault` (atomic `.tmp` rename) |
| Home row fan-out concurrency | Semaphore `2`, `10 s`/row | Semaphore `4`, `10 s`/row | Emits rows progressively via `Flow` (reusing `HomeViewModel`'s in-memory `StateFlow`, no extra disk/TTL cache) |
| DOMParser handle arena | `512` handles / `8 MiB` HTML | `512` handles / `8 MiB` HTML | Invocation-scoped cleanup + LRU eviction (evicted handles throw typed stale-handle error) + explicit `dispose()` |
| Active invocation timers | `<= 16` `setTimeout` (`>= 100 ms`) | `<= 16` `setTimeout` (`>= 100 ms`) | Scoped to active invocation; cancelled on call completion, abort, or `AppLock.LOCKED` (cross-call `setInterval` omitted in v1) |
| Pager handles | `<= 16` pagers / runtime | `<= 16` pagers / runtime | Evicted pagers show one-tap "Reload list" button |
| Download / response / JSON3 caps | `512 KiB` manifest, `1 MiB` icon, `8 MiB` script, `8 MiB` HTTP body, `5 MiB` JSON3 (`<= 16` depth, `<= 20,000` cues) | `512 KiB` manifest, `1 MiB` icon, `8 MiB` script, `8 MiB` HTTP body, `5 MiB` JSON3 (`<= 16` depth, `<= 20,000` cues) | Enforced fail-closed before full allocation |

#### Clean-Room `source.js` & Code-Integrity Controls

*   Ship clean-room JS polyfills and Grayjay contract shims as versioned asset files in `:plugins:runtime` (documented in `plugins/CLEAN_ROOM_PROVENANCE.md`), replacing inline Kotlin strings.
*   Provide invocation-scoped `setTimeout` (rejecting string code callbacks), `URL`/`URLSearchParams`, `TextEncoder`/`TextDecoder`, `crypto.getRandomValues` + JCA digests, binary-safe `atob`/`btoa`, global `plugin = { config, settings }`, full `bridge` metadata (`buildSpecVersion = 2`, `buildPlatform = "android"`, `devSubmit` no-op), and Grayjay model/source/pager/exception classes (including positional `PlatformAuthorLink` with legacy single-object fallback, `Thumbnail(url, quality)`, and `source.resolveVideoUrl` fallback when `getContentDetails` is absent).
*   Capture primordial `JSON.parse` and `Object.defineProperty` inside a hidden closure before loading plugin code, deep-freeze `plugin.config` and host globals (`http`, `bridge`, `domParser`, `utility`) as non-writable/non-configurable objects (leaving `plugin.settings` mutable), and pass all host → JS inputs through native bindings or the captured primordial `JSON.parse` (no JS string interpolation).
*   **`allowEval = false` post-signature integrity control:** When `config.allowEval != true`, delete `globalThis.eval`, replace `globalThis.Function` with a frozen throwing stub (`BlockedFunction`, defining `[Symbol.hasInstance](v) { return typeof v === "function"; }` so `fn instanceof Function` keeps working), install `BlockedFunction` non-configurably as `.constructor` on `Function.prototype`, `AsyncFunction.prototype`, `GeneratorFunction.prototype`, and `AsyncGeneratorFunction.prototype`, reject string timer callbacks, and disable dynamic `import()`. When `allowEval == true`, show an explicit install warning stating that the plugin may execute dynamic code outside its verified signature.
*   **Supported `packages` validation:** v1 supports `Http`, `DOMParser`, `Utilities`, and `Browser` (Phone/Beam/XR only). `"Browser"` is accepted at load time on Android TV so plugins can fall back to non-Browser paths when calls return `BROWSER_UNSUPPORTED_ON_TV`; any other undeclared/unsupported required package (including `WebSocket` in v1) fails load with `UNSUPPORTED_PACKAGE`. Pass `rowJson` to `source.getHome(...)` only when the manifest declares `homeRows` or `homeRowTemplates`.

### 3. Native Bridges & Ephemeral WebView Host

#### `RealHttpBridge`

*   Fail closed on `SafeUrlPolicy` client construction (no unguarded fallback). Support all standard HTTP verbs (`GET`, `POST`, `PUT`, `PATCH`, `DELETE`, `HEAD`, `OPTIONS`), `http.request`, `http.requestWithBody`, `http.newClient(useAuth)` / `http.getDefaultClient(useAuth)` (lightweight immutable config wrappers sharing one `OkHttpClient` `ConnectionPool` and `Dispatcher` with isolated per-auth-mode `InMemoryCookieJar` honoring RFC 6265 `Secure`), and single-JNI-crossing parallel `http.batch().execute()` (`6` concurrent requests on `Dispatchers.IO`).
*   Detect text vs. binary payloads cleanly (treating `.m3u8`, `.js`, JSON, XML, and text MIME types as UTF-8 text and binary responses as `ArrayBuffer`/`Uint8Array`), return post-redirect `response.url`, preserve multi-value headers as arrays, strip `Set-Cookie` and echoed `Authorization`/`Cookie` headers before returning to JS, re-validate `allowUrls` and `UrlTargetPolicy` on every redirect hop, strip credentials on cross-origin redirects, and enforce HTTPS-only on `useAuth == true` internet calls (allowing HTTP with `useAuth == true` only on explicitly opted-in LAN hosts).

#### `RealDOMParserBridge` & `RealUtilitiesBridge`

*   Expose both lowercase global `domParser.parseFromString(html, type)` and `new DOMParser()` backed by Jsoup with full DOM traversal inside the bounded handle arena (`8 MiB` input cap and bounded CSS query depth/timeout).
*   Implement Base64, UTF-8 byte conversion, UUID, MD5, SHA-1, SHA-256, and HMAC-SHA256 via standard Android JCA (no direct BouncyCastle dependency in `:plugins:runtime`).
*   Redact URL query strings and `Bearer`/`Cookie`/`Authorization`/API-key patterns in `RealUtilitiesBridge.log()` (`<= 512` chars/line) before forwarding to Timber.

#### `HeadlessBrowser` & Interactive `AuthCapture` (`PluginInteractionBroker`)

Separate the two WebView workloads cleanly while sharing one process-global `CookieManager` mutex (and `PackageManager.FEATURE_WEBVIEW` check):

*   **`HeadlessBrowser` (Phone/Beam and XR, `ApplicationContext`-backed, no Activity required):** Implements the Grayjay `Browser` JS API (`loadUrl`, `evaluateJs`, request/response interception) with no access to `PluginAuthVault`. While active, the plugin's execution watchdog pauses (bounded `30 s` browser cap) and concurrent calls to the same plugin fail fast with `INTERACTION_IN_PROGRESS`. If an interactive `AuthCapture` session opens, any in-flight `HeadlessBrowser` session is immediately cancelled and wiped; new `HeadlessBrowser` calls arriving during an active interactive session fail fast with `INTERACTION_BUSY`.
*   **Interactive `AuthCapture` (Phone/Beam and XR Activity UI sheet, or Phone TLS handoff):** Plugin JS always unwinds first via `ScriptLoginRequiredException` or `CaptchaRequiredException` so the actor returns to idle before UI opens (`180 s` interactive timeout). If no `:main` Activity is `RESUMED` (for example, during an `:xrplayer` 403 refresh), `PluginInteractionBroker` fails fast with `LOGIN_REQUIRED` / `CAPTCHA_REQUIRED` so `:xrplayer` prompts the user to switch to `:main` or trigger Phone handoff instead of hanging `180 s`. On XR, `SpatialDialog` keeps `UnifiedMainActivity` `RESUMED`; extended App Lock modal grace (`60 s` cap) applies only when a transient OS autofill/IME child dialog pauses `UnifiedMainActivity`.
*   **WebView hygiene & cookie extraction:** Await `CookieManager.removeAllCookies` callback + `flush()`, `WebStorage.deleteAllData()`, cache, form data, and history wipes under the mutex before opening, immediately after capture, on `AppLock.LOCKED`, and on cold-start recovery. Disable `file://` and `content://` schemes and enforce `UrlTargetPolicy` (SSRF + literal private IP block) on all navigations/subresources, permitting HTTPS third-party auth/CAPTCHA subresources (e.g., OAuth/CAPTCHA CDNs) while restricting credential capture solely to `loginUrl` / `allowUrls` / declared domains. Compare `CookieManager.getCookie(url)` against `evaluateJavascript("document.cookie")` to honor `cookiesExclHttpOnly`, derive `(domain, path="/", secure=url.isHttps)`, and pass captured credentials back through `PluginInteractionBroker` (keeping `:plugins:ui` decoupled from `:plugins:runtime`).
*   **Android TV:** No WebView is instantiated on TV. `Browser` calls return `BROWSER_UNSUPPORTED_ON_TV` immediately, and `login`/`captcha` flows route to the Phone → TV TLS handoff.

### 4. Security, Trust, Auth Vault & Cross-Device Handoff

#### Unified `PluginNetworkPolicy`

Every plugin-originated outbound request passes through one policy parameterized by `(userScope, pluginId, allowUrls, allowLanAccess, useAuth)`:

| Outbound Path | `UrlTargetPolicy` (SSRF) | `allowUrls` Domain Check | Credential Injection (`useAuth`) |
|---|---|---|---|
| Manifest / Script / Icon Install & Update | `PUBLIC_INTERNET_ONLY` (or `PUBLIC_OR_LAN` on explicit LAN manifest install) | Pins canonical pre-redirect manifest URL + `scriptPublicKey`; HTTPS→HTTPS CDN redirects allowed (creds stripped); blocks HTTPS→HTTP downgrade | Never |
| JS `RealHttpBridge` | `PUBLIC_INTERNET_ONLY` default; `PUBLIC_OR_LAN` on per-plugin opt-in | Enforced on every redirect hop | In OkHttp interceptor only if `useAuth == true`, HTTPS (or LAN opt-in), and host matches `allowUrls` + captured domain |
| `HeadlessBrowser` / `AuthCapture` WebView (Phone/Beam/XR) | `PUBLIC_INTERNET_ONLY` default; `PUBLIC_OR_LAN` on opt-in (blocks literal private IPs & `file://`/`content://`) | Enforced on credential capture (`loginUrl`, `allowUrls`, declared domains); allows HTTPS auth/CAPTCHA subresources | Ephemeral capture only; wiped pre/post |
| Media3 Streams (`useAuth == true` & unauthenticated) | `PUBLIC_INTERNET_ONLY` default; `PUBLIC_OR_LAN` on opt-in (on every hop) | Enforced when attaching credentials; stripped on cross-origin redirect so rotating public CDN segments succeed | Scoped stream headers in OkHttp interceptor only when `useAuth == true`, HTTPS (or LAN opt-in), and host matches `allowUrls` + captured domain |
| Widevine DRM License POSTs | `PUBLIC_INTERNET_ONLY` default; `PUBLIC_OR_LAN` on opt-in | Enforced on every hop | In `:main` OkHttp interceptor only (`TX_EXECUTE_PLUGIN_WIDEVINE_DRM` on `:xrplayer`) |
| Coil Plugin Thumbnails | `PUBLIC_INTERNET_ONLY` default; `PUBLIC_OR_LAN` on opt-in | Not required (supports rotating CDNs & federated PeerTube) | Never |

*   **`allowUrls` matching rules:** Normalize hostnames to lowercase ASCII punycode, strip trailing dots and any scheme/port/path included in manifest entries, and enforce dot-boundary suffix matching (`example.com` or `*.example.com` matches `example.com` and `api.example.com`, never `evil-example.com`). `"*"` or `"everywhere"` enables wildcard mode and shows an elevated install warning.
*   **Coil thumbnail isolation:** Wrap plugin image URLs in a typed `PluginImageModel(pluginId, url, allowLanAccess)` (`:plugins:contract`) and register `PluginImageFetcher.Factory` **before** `OkHttpNetworkFetcherFactory` in `UnifiedApplication.newImageLoader()`, backed by `:data`'s `SafeUrlPolicy`. This enforces SSRF uniformly in both `:main` and `:xrplayer` with no `:plugins:runtime` dependency and prevents raw-string bypasses.

#### RSA Signature Pinning, Manifest Diff Consent & v1→v2 Migration

*   Verify RSA `>= 2048`-bit `scriptPublicKey` and `scriptSignature` (RSA-SHA512 / RSA-SHA256) over exact downloaded script bytes via Android JCA.
*   Pin `scriptPublicKey`, canonical pre-redirect `manifestOrigin`, `manifest.id`, and a SHA-256 digest of security-sensitive manifest fields (`allowUrls`, `allowEval`, `authentication.*`, `captcha.*`, `packages`, `sourceUrl` origin) in `trust.json` (`plugin_store_version = 2`). Reject `manifest.id` mismatches, key swaps, invalid signatures, or signed → unsigned downgrades; require re-consent when security-sensitive manifest fields expand or change.
*   Migrate pre-existing v1 installs as `LEGACY_UNSIGNED_GRANDFATHERED` (runnable until updated) and move plaintext cookie keys atomically into `PluginAuthVault` on first unlocked startup before deleting them from `settings.json`.

#### `PluginAuthVault` (Host-Only Encrypted Storage via `ContentKeyManager`)

*   Store per-`(userScope, pluginId)` credentials (`auth.enc`) and persistent runtime state (`state.enc`) under `filesDir/universal_plugins/<userScope>/<pluginId>/` (with `userScope = "default"` in `SessionMode.STANDALONE_SOURCES`).
*   Derive each file key via JCA `HmacSHA256` HKDF over `ContentKeyManager`'s 32-byte DEK using a **per-file random 16-byte salt** (binding `pluginId` and `fileKind`, not mutable `userScope`, so `migrateUserScope()` is an atomic directory move without re-encryption). Zero defensive DEK byte copies in `finally`, and gate `XrPlayerSessionCoordinator.requestEphemeralDek()` strictly on encrypted offline download playback so `:xrplayer` never receives the DEK during plugin playback.
*   When App Lock is off (including lockless TVs), `ContentKeyManager` wraps the DEK in a non-auth-bound Android Keystore key (`StoredDekMode.OFF`) and displays a device-storage notice before sign-in. If broken TV Keystore hardware throws `ProviderException`/`KeyStoreException`, fail closed on `auth.enc` (`AUTH_LOCKED`) while allowing unauthenticated plugins to run with volatile in-memory state.
*   Register vault cleanup with `AppLockObserver`, `clearUserScope()`, `migrateUserScope()`, and `:core`'s existing `PreWipeHook` and `EncryptedDownloadsPurgeHook` (invoking `dagger.Lazy<PluginLifecycleCleanup>` only in `:main`, keeping DEK-invalidation recovery notices aligned).

#### TV & XR Phone-Assisted Handoff

*   **Non-secret Manifest URL Install (`:41230`):** Extend `LanSetupServer` (`:setup`) with `LanPluginHandoffHandler` (`:plugins:contract`) and `LanSetupMode.PLUGIN_URL_INSTALL` using `POST /api/v1/plugin-install` (enforcing existing `X-Pairing-Token`, NIC, rate-limit, Content Security Policy [CSP] nonce, and App Lock guards, and never calling `enterCompletedDrainLocked(...)` so multiple installs succeed per lease without a drain-bypass flag, returning `409` while a review dialog is open).
*   **Secret-Bearing Auth & CAPTCHA Handoff (`EphemeralTlsIdentity` in `:data`):**
    *   TV (or XR via "Sign in from Phone") binds a short-lived `SSLServerSocket` (`TLSv1.3`/`TLSv1.2` intersected with `supportedProtocols`, gated on `PhysicalLanAddressResolver`, torn down on `AppLock.LOCKED`, completion, or `5` failed token attempts) with a `120 s` QR-scan deadline that extends to a `180 s` completion lease after a single-claim `GET /handoff/spec`.
    *   QR payload (`sfauth://v1`, parsed strictly inside SpatialFin Phone's in-app QR scanner—no OS manifest deep link) encodes LAN IP, port, SPKI SHA-256 pin, 128-bit hex token, plugin ID, and mode.
    *   SpatialFin Phone validates private LAN IP + pin format, checks Phone App Lock, fetches and validates `/handoff/spec` (`https://` URLs only, `PUBLIC_INTERNET_ONLY`, capped non-wildcard cookie/header lists), shows a **mandatory Phone confirmation sheet** displaying target device name, target LAN IP, plugin ID, `loginUrl`/`captchaUrl` origin, and cookie domains, runs `AuthCapture` with the target plugin's `User-Agent`, and submits the bundle (`<= 256 KiB`) to `POST /handoff/complete` (single-use token invalidated on receipt). On failure, cancel, or timeout, both devices close the socket, dismiss the sheet, and show LAN/VPN troubleshooting guidance.

### 5. Media3 Playback Pipeline

Extract universal media assembly out of `PlayerViewModel` into `PluginMediaSourceFactory` (`:player:core`) and `PluginPlaybackCoordinator` (`:player:local`). Preserve `PluginHttpDataSourceFactory.create(...)` (`PUBLIC_OR_LAN` + SMB/NFS loopback) untouched for existing Jellyfin/LAN/SMB players, and add an immutable per-plan `PluginHttpDataSourceFactory.createForPlugin(...)` entry point defaulting to `PUBLIC_INTERNET_ONLY` for plugin streams.

#### Canonical `PluginPlaybackPlan` & Source Compilation

```text
PlatformVideoDetails (JS)
   │
   ├── Primary Media Source (mutually exclusive):
   │     ├─► VideoUrlRangeSource[] + AudioUrlRangeSource[] (duration > 0 && !isLive)
   │     │      └─► SyntheticDashMpdCompiler (group by trackType, container, codecFamily,
   │     │          language, colorProfile) ─► DashMediaSource (fallback: MergingMediaSource)
   │     ├─► UnMuxVideoSourceDescriptor (non-range VideoUrlSource[] + AudioUrlSource[])
   │     │      └─► MergingMediaSource + variant list in track picker (rebuild + seek)
   │     ├─► DashManifestRawSource / HLSManifestRawSource
   │     │      └─► DashManifestParser / HlsManifestUriRewriter + Media3 ByteArrayDataSource
   │     └─► HLSSource / DashSource / VideoUrlSource / AudioUrlSource
   │            └─► HlsMediaSource / DashMediaSource / ProgressiveMediaSource
   │
   ├── Orthogonal Modifiers (composed onto selected primary source):
   │     ├─► RequestModifier + scoped auth headers ─► URI-keyed PluginHttpDataSourceFactory
   │     ├─► External Subtitles (VTT/SRT/TTML/ASS direct; JSON3 ─► lazy Json3SubtitleConverter)
   │     │      └─► MediaItem.SubtitleConfiguration or multi-period-safe MergingMediaSource
   │     │          (with libass subtitle-extraction bypass preserved)
   │     └─► Widevine DRM ─► DefaultDrmSessionManager + guarded MediaDrmCallback
   │            (XR: SurfaceProtection.PROTECTED flat Quad + Binder DRM; Beam: Tier 0; L1->L3)
```

#### Subtitles, DRM, Expiry Refresh, XR Projection & Foreground-Only Invariants

*   **Subtitles:** Keep Media3's extractor-stage subtitle transcoding disabled whenever `libass` is active, preserve `visualSubtitlesEnabled` on every `libass` render loop, attach external subtitles safely across unknown/live durations and multi-period manifests, and fetch/convert `JSON3` subtitles lazily inside `:player:core` only when the user selects that subtitle track.
*   **403/410 stream-expiry refresh:** On mid-playback HTTP `403`/`410` from a signed CDN URL, `PluginPlaybackCoordinator` preserves position and track selection, invokes `PluginPlaybackSessionGateway.refreshStream()` once (bounded to 1 retry per `60 s`), swaps the updated `MediaSource`, and seeks back to the saved position.
*   **Widevine DRM:** On XR Full Space, `isDrmProtected == true` creates `SurfaceEntity` once with `SurfaceProtection.PROTECTED` on a flat `Quad` (self-relaunching across mixed `NONE ↔ PROTECTED` queue boundaries with `PENDING_ATTACH` grace), disables XR voice `PixelCopy`, Split-A/V, FCast relay, and Local Watch Together; `MultitaskPlayerActivity` sets `FLAG_SECURE` + `SurfaceView`; Beam external glasses pin to Tier 0 zero-copy `SurfaceView`; on Widevine L1 failure, rebuild once with `securityLevel = "L3"` (surfacing `DRM_LICENSE_FAILED` if L3 fails).
*   **XR projection, chapters, standalone teardown, foreground-only & vertical feeds:** Map chapters to `PlayerItem.chapters`, apply dynamic `projection`/`stereoMode` hints, extend `BoundSessionKey` for `SessionMode.STANDALONE_SOURCES` so standalone playback tears down only on `AppLock.LOCKED`/sign-in/epoch change, run `PlaybackTracker` pings via `PluginPlaybackSessionGateway`, enforce Play foreground-only playback across all universal video and audio players, and open `verticalVideoFeed` items in the standard form-factor player with Next/Previous controls backed by the gateway queue.

### 6. Discovery, Form-Factor Shells & Observability

#### Discovery Controllers & Navigation (`:plugins:ui`)

Own source-badged Home rows (registered in `HomeRowPreferences` alongside Jellyfin rows, working in `SessionMode.STANDALONE_SOURCES`), Search with `getSearchCapabilities()` filter chips, stateful `Pager.nextPage()`, Channel pages (`getChannel`, `getChannelContents`, `getChannelPlaylists`), Playlist queues (`getPlaylist`, `getUserPlaylists`, "Play All"), Settings (`Boolean`, `Text`, `Password`/`Secret`, `Dropdown`, `Warning`, `Header`), and `PluginUrlRouter` (pre-filtering against cached `allowUrls` hosts before invoking `isContentDetailsUrl`/`isChannelUrl`/`isPlaylistUrl`, with multi-plugin disambiguation and "Unsupported URL" feedback).

#### Install, Deep Links & Onboarding

QR scanner callback and "Install from URL" input parse `grayjay://plugin/<url>` (encoded and unencoded) and `https://...` URLs; `AndroidManifest.xml` registers `spatialfin://plugin?url=<httpsUrl>` (`https://`-only, buffered behind App Lock in `UnifiedMainActivity`, never claiming `grayjay://`). Empty-state **Sources → Plugins** screens explain URL/QR install (Phone/XR) or `:41230` Phone Browser QR install (TV).

#### Android TV Shell (`:shell:tv`)

Replace the read-only `TvSourcesScreen` Composable and touch `PluginBrowseScreen` with D-pad-navigable `androidx.tv.material3` screens depending only on `:plugins:contract` (with focus-ring bleed margins, existing TV back-key modal precedence, `:41230` browser URL install, `sfauth://v1` Phone → TV encrypted auth/CAPTCHA handoff, and no CameraX or WebView imports).

#### Typed Error Taxonomy & Crash Attribution

Replace silent universal playback/eval catches with typed `PluginErrorCode` recovery prompts, stamp sanitized `(pluginId, pluginVersion, operation)` into `CrashContextSnapshot` (`:data`) around JS execution for JVM/JNI exception and watchdog attribution, and rely on redacted per-plugin Timber logs (`LogFileTree`) without a custom diagnostics viewer UI.

| Category | `PluginErrorCode` Values | User Recovery Action |
|---|---|---|
| Trust & Integrity | `SIGNATURE_INVALID`, `KEY_PIN_MISMATCH`, `UNSIGNED_NOT_CONSENTED`, `EVAL_DENIED` | Show trust details; require reinstall or explicit consent |
| Network & Policy | `ALLOW_URL_DENIED`, `SSRF_BLOCKED` | Name blocked host; one-tap link to per-plugin LAN opt-in on `SSRF_BLOCKED` |
| Runtime & Platform | `UNSUPPORTED_PACKAGE`, `BROWSER_UNSUPPORTED_ON_TV`, `JS_TIMEOUT`, `JS_EXCEPTION`, `INTERACTION_BUSY`, `INTERACTION_IN_PROGRESS` | Retry, wait for active dialog, or explain v1 TV limitation |
| Auth & Playback | `AUTH_LOCKED`, `LOGIN_REQUIRED`, `CAPTCHA_REQUIRED`, `RESOLVE_EMPTY`, `DRM_LICENSE_FAILED`, `SOURCE_UNSUPPORTED` | Unlock App Lock, Sign In / Phone handoff, or Retry |

---

## Alternatives Considered

### Alternative 1: Embedding or Porting FUTO's `Grayjay.Engine` / `grayjay-android`

*   **Pros:** Immediate behavioral parity with upstream Grayjay plugins without re-specifying edge cases.
*   **Cons:** FUTO's `Grayjay.Engine`, `grayjay-android`, `Grayjay.Desktop`, and official Grayjay plugins use the non-commercial Source First License (SFL), which is incompatible with SpatialFin's GNU GPLv3 license.
*   **Reason for Rejection:** License incompatibility with GPLv3 requires a clean-room implementation derived solely from public plugin documentation and permissively licensed type definitions (verified in `plugins/CLEAN_ROOM_PROVENANCE.md`), backed by author-written GPLv3 synthetic CI fixtures.

### Alternative 2: Replacing `quickjs-kt` with V8 (`v8-android` / Javet)

*   **Pros:** Matches Grayjay's V8 semantics directly and runs obfuscated cipher scripts faster via JIT.
*   **Cons:** Adds ~15–25 MB per ABI, increases 16 KB ELF alignment and native JNI maintenance, and slows JVM test iteration.
*   **Reason for Rejection:** Keeping `quickjs-kt` behind an internal `JsRuntime` boundary keeps APK size small and JVM testing fast in v1 while preserving a swap path to V8 if live benchmarks exceed QuickJS CPU budgets.

### Alternative 3: Running QuickJS, Decrypted Auth, and WebViews Inside `:xrplayer`

*   **Pros:** Removes cross-process Binder IPC for XR Full Space playback.
*   **Cons:** `:xrplayer` skips main-process App Lock wiring, exits via `Process.killProcess()` (dropping `saveState()` and `PlaybackTracker`), causes concurrent unsynchronized writes against `:main`, and triggers fatal API 28+ multi-process WebView data-directory crashes.
*   **Reason for Rejection:** Confining all runtimes, `PluginAuthVault`, and WebViews to `:main` prevents multi-process corruption, maintains App Lock custody, and lets `:main` resolve `isDrmProtected` before XR creates its immutable `SurfaceEntity`.

### Alternative 4: Proxying `:xrplayer` Media Through a `:main` HTTP Loopback Server or HLS/DASH Manifest Rewriter

*   **Pros:** Keeps even stream-scoped HTTP auth headers out of `:xrplayer` memory.
*   **Cons:** `:xrplayer` runs under the same Android UID as `:main` with no untrusted plugin JS, so loopback proxying defends a non-existent security boundary while adding a custom HTTP/1.1 streaming server, `127.0.0.1` cross-app socket exhaustion risk, broken relative HLS/DASH URI resolution (`DataSource.getUri()`), `:main` LMK fragility, and double-copied 4K/8K video bytes (or a manifest-rewriting parser that must track playlist variants, encryption keys, and init maps).
*   **Reason for Rejection:** Passing stream-scoped, origin-bound auth headers (pre-filtered by `useAuth == true` + `allowUrls` + captured domain) inside `PluginPlaybackPlan` over same-UID Binder IPC lets `:player:core` enforce one unified `PluginNetworkPolicy` OkHttp interceptor across Phone, TV, and XR with zero loopback proxy overhead, while keeping `PluginAuthVault` and Widevine license POSTs in `:main`.

### Alternative 5: Using Plain Mobile Browser `/setup` on Cleartext `:41230` or On-TV WebView for TV Auth, CAPTCHA, or `Browser`

*   **Pros:** Reuses `:41230` without an ephemeral TLS listener or avoids requiring the SpatialFin Phone app for TV login.
*   **Cons:** Mobile browsers cannot read cross-origin third-party cookies (Same-Origin Policy) and disable WebCrypto on plaintext LAN HTTP; cleartext LAN cookies violate transport confidentiality; touch-only TV WebViews fail Play `TV-DP` D-pad checks and break on TVs with absent/stripped WebViews; building a bidirectional LAN remote-browser DOM-sync RPC for `Browser` adds scope outside v1.
*   **Reason for Rejection:** Split into browser-accessible non-secret manifest URL install on `:41230` plus SPKI-pinned TLS 1.3/1.2 SpatialFin Phone → TV/XR handoff for `login`/`captcha`, with `Browser` WebView explicitly unsupported on Android TV in v1.

### Alternative 6: Application-Layer X25519 + AES-256-GCM Envelope over Plaintext `:41230` HTTP

*   **Pros:** Requires no extra listening ports beyond `:41230` and avoids OEM `SSLServerSocket` quirks.
*   **Cons:** Requires maintaining custom Authenticated Encryption with Associated Data (AEAD) transcript binding and replay logic, exposes HTTP framing metadata in cleartext on the LAN, and mixes secret routes into the plaintext onboarding listener.
*   **Reason for Rejection:** Extracting SpatialFin's shared `EphemeralTlsIdentity` (`:data`) provides standard TLS 1.3/1.2 transport encryption for headers and body while keeping `:41230` non-secret.

### Alternative 7: Enforcing `allowUrls` on Unauthenticated Media3 Segments and Coil Thumbnails

*   **Pros:** Closes a blind one-way exfiltration channel via query strings on unauthenticated media or thumbnail URLs.
*   **Cons:** Breaks unmodified plugins whose API domains appear in `allowUrls` while media resolves to rotating third-party CDNs or federated PeerTube instances.
*   **Reason for Rejection:** Enforcing `allowUrls` on JS `Http`, credential capture, Widevine license POSTs, and credential injection (stripping credentials on cross-origin redirects) while applying `UrlTargetPolicy` (`PUBLIC_INTERNET_ONLY` default) on unauthenticated Media3 media and Coil thumbnails protects credentials and the user's LAN without breaking rotating CDNs.

### Alternative 8: Claiming `grayjay://plugin/` via `<intent-filter>` in `AndroidManifest.xml`

*   **Pros:** Tapping `grayjay://plugin/...` links anywhere on Android launches SpatialFin directly.
*   **Cons:** Collides with the official Grayjay app when both are installed and introduces Play Store impersonation risk.
*   **Reason for Rejection:** Parsing `grayjay://plugin/...` inside SpatialFin's QR scanner and URL input preserves `grayjay://plugin/` QR compatibility while avoiding intent hijacking; OS deep links use `spatialfin://plugin?url=...`.

### Alternative 9: Using `MergingMediaSource` for All `UnMux` Streams Instead of Synthetic DASH

*   **Pros:** Avoids building in-memory DASH manifests.
*   **Cons:** Locks ExoPlayer to one pre-selected video + audio pair, forfeiting native ABR and forcing player rebuild/re-prepare on every quality or audio change.
*   **Reason for Rejection:** Compiling `VideoUrlRangeSource` / `AudioUrlRangeSource` into a codec-family-grouped synthetic DASH manifest enables native Media3 ABR and track switching, keeping `MergingMediaSource` as the fallback for non-range pairs.

### Alternative 10: Custom Pooled `VerticalExoPlayerFeed` Inside `:plugins:ui`

*   **Pros:** Continuous vertical swipe playback for SpatialFin's custom `verticalVideoFeed` extension on Phone/Beam.
*   **Cons:** None of the five Grayjay capability profiles use `verticalVideoFeed`; adding a pooled ExoPlayer host forces `:plugins:ui` to depend on Media3 ExoPlayer and introduces a second player/surface/audio-focus lifecycle to maintain.
*   **Reason for Rejection:** Opening `verticalVideoFeed` items in `BeamPlayerActivity`, `XrPlayerActivity`, and `TvPlayerActivity` with Next/Previous controls keeps `:plugins:ui` free of Media3 and unifies playback across all form factors.

### Alternative 11: Permanently Cutting Advanced Features (Minimal Scope Only)

*   **Pros:** Cutting `Browser`/`Captcha`, synthetic DASH, Widevine, and Channel/Playlist screens permanently reduces initial engineering scope.
*   **Cons:** Leaves major Grayjay plugins (adaptive streams, anti-bot JS challenges, Widevine DRM, Channel/Playlist browsing) non-functional.
*   **Reason for Rejection:** Delivered via a gated five-slice vertical plan instead of a permanent cut, so each slice builds, verifies, and ships independently.

---

## Non-Functional Requirements

### Security & Privacy

*   **Clean-room provenance:** No code, scripts, polyfills, or committed test fixtures copied or translated from FUTO SFL repositories, audited and tracked in `plugins/CLEAN_ROOM_PROVENANCE.md`.
*   **Fail-closed network & credential isolation:** Every plugin outbound path fails closed on policy error and defaults to `UrlTargetPolicy.PUBLIC_INTERNET_ONLY`; plugin JS never receives raw credentials; `WebView` storage is wiped pre/post capture, on `AppLock.LOCKED`, and on cold-start recovery; `PluginAuthVault` encrypts `auth.enc` and `state.enc` via `ContentKeyManager` HKDF with per-file random salts (never exporting the DEK to `:xrplayer` during plugin playback); `RealUtilitiesBridge.log()` redacts URL queries and auth tokens before Timber emission.
*   **Google Play compliance (canonical rules):** Ship no bundled plugins, no built-in plugin directory, `canDownload = false`, foreground-only playback across all universal video and audio players (pausing in `onStop()`, disabling background PiP, never binding `JellyfinAudioMediaSessionService`, and blocking `MediaSession` play commands while not `STARTED`), no `grayjay://` `<intent-filter>`, and no site-specific platform names or workarounds in SpatialFin code or store assets.

### Performance & Memory

*   All runtime pool, native heap/stack, DOM arena, timer, `saveState()`, Home semaphore, and HTTP/JSON3 size caps follow the **Canonical Quotas** table in Technical Plan 2.
*   `:xrplayer` streams directly over Media3's guarded OkHttp client with no loopback copy overhead on 4K/8K VR180/360 streams, and `JSON3` captions are fetched and converted lazily only when selected.
*   `PluginRepository` reads `userScope` directly from `:data`'s `ActiveSessionObserver` `StateFlow` without blocking the Main thread on Room DB queries.

### Rollout, Compatibility & Rollback

*   **Store migration (`plugin_store_version = 2`):** Pre-existing installs run as `LEGACY_UNSIGNED_GRANDFATHERED` until updated; legacy plaintext cookies migrate atomically into `PluginAuthVault` once unlocked before removal from `settings.json`; `source.resolveVideoUrl` and SpatialFin manifest extensions remain backward-compatible.
*   **Gated 5-slice rollout ([Detailed Implementation Plan](#detailed-implementation-plan)):**
    1.  **Slice 1:** Flavorless 3-module scaffold (keeping legacy `:plugins` active until cutover), security core (`PluginAuthVault`, `PluginSignatureVerifier`, `PluginNetworkClientFactory`), `QuickJsRuntime` actor pool, Coil `PluginImageModel` SSRF fetcher, `CrashContextSnapshot` / `PhysicalLanAddressResolver` move to `:data`, and 16 KB ELF CI gate.
    2.  **Slice 2:** Clean-room JS shims, `RealHttpBridge`, `RealDOMParserBridge`, `RealUtilitiesBridge`, `PluginContentRepository`, and GPLv3 synthetic `MockWebServer` conformance suite.
    3.  **Slice 3:** Unified Media3 pipeline (`SyntheticDashMpdCompiler`, lazy `Json3SubtitleConverter`, `PluginMediaSourceFactory`, Widevine L1→L3), `XrPlayerSessionService` Binder IPC (`+13..+18`), and foreground-only player integration.
    4.  **Slice 4:** `HeadlessBrowser`, `AuthCapture` (`EphemeralWebViewHost`), XR/Beam discovery UI, deep links, and XR/Beam cutover off legacy `:plugins`.
    5.  **Slice 5:** Shared `EphemeralTlsIdentity` in `:data`, `:41230` browser URL install, `sfauth://v1` TLS handoff, Android TV D-pad screens, legacy `:plugins` deletion, and docs/website updates.

---

## Risks & Mitigations

| Risk | Impact | Mitigation / Residual Posture |
|---|---|---|
| **WebView Chromium DNS rebinding** | An allowlisted domain in `HeadlessBrowser`/`AuthCapture` WebView could resolve to a private LAN IP via Chromium's native DNS stack (proxying subresources through OkHttp breaks `POST` bodies, CORS, and TLS fingerprints). | Enforce `shouldOverrideUrlLoading` / `shouldInterceptRequest` host + literal-IP blocking, disable `file://`/`content://` schemes, wipe storage pre/post capture, and document top-level DNS rebinding as a residual risk limited to allowlisted origins with ephemeral wiped WebView storage. |
| **QuickJS ES2023+ / cipher performance ceiling** | Compute-intensive obfuscated player decipher scripts could exceed QuickJS CPU budgets on low-end 2 GB Android TV SoCs. | Enforce `15 s`/`30 s` watchdogs + selective circuit breaker; keep `JsRuntime` behind an internal boundary in `:plugins:runtime` so a V8 backend can be swapped in without touching bridges or Media3 if live benchmarks require it. |
| **Manifest tampering on signed plugin updates** | `scriptSignature` signs only `script.js`, not `manifest.json`; a compromised host could widen `allowUrls`, add `Browser`, alter `captcha.*`/`sourceUrl`, or flip `allowEval: true`. | Pin a SHA-256 digest of `(allowUrls, allowEval, authentication.*, captcha.*, packages, sourceUrl origin)` in `trust.json`, reject `manifest.id` changes, and require user re-consent whenever those fields expand or change. |
| **Android TV headless `Browser` incompatibility** | Unmodified plugins that require headless `Browser` anti-bot JS challenges (e.g., BotGuard) cannot run WebView on TV in v1. | Accept `"Browser"` at load time on TV and return `BROWSER_UNSUPPORTED_ON_TV` at call time so plugins fall back to non-Browser API paths where available, and document the v1 TV limitation in user docs. |
| **`allowEval = true` dynamic code risk** | Plugins requesting `allowEval = true` can execute remote JS not covered by `scriptSignature`. | Display an explicit install warning stating dynamic code runs outside the verified signature; deep-freeze host bridges and enforce all network/auth policies in Kotlin. |
| **Grandfathered legacy unsigned plugins & lockless/broken-Keystore TVs** | Upgraded unsigned installs lack pinned keys until updated; lockless TVs protect credentials with device Keystore encryption without PIN/biometrics; broken TV Keystore HALs can throw on AES-GCM. | Show a device-storage notice before TV sign-in, enforce key pinning/consent on the first update of any grandfathered plugin, and fall back to volatile in-memory state for unauthenticated plugins if AndroidKeyStore throws (failing closed on `auth.enc`). |
| **Blind one-way exfiltration via unauthenticated Media3/Coil URLs** | Allowing unlisted CDN hosts on unauthenticated media/thumbnails permits encoding data in outbound query strings. | Accepted trade-off to keep rotating CDNs and federated PeerTube working; `PUBLIC_INTERNET_ONLY` protects the LAN and `allowUrls` protects JS bridges, Widevine license POSTs, and credential injection. |
| **Upstream third-party plugin churn** | Video platforms change APIs frequently, breaking live third-party plugins. | Gate CI on deterministic author-written GPLv3 `MockWebServer` conformance suites and run out-of-tree manual hardware checks before release. |
| **Google Play Store policy shifts** | Store review policies around third-party video clients evolve over time. | Enforce zero bundled plugins, no directory, `canDownload = false`, foreground-only playback across all universal players, and no `grayjay://` `<intent-filter>`. |

---

## Additional Resources

*   [concepts_brief.md](../../concepts_brief.md) — Multi-lens brainstorm brief and locked decisions
*   [GEMINI.md](../../GEMINI.md) — SpatialFin architecture, XR/JNI/R8 invariants, and build conventions
*   [site/pages/plugins/index.html](../../site/pages/plugins/index.html) — Current SpatialFin plugin guide (to be updated alongside implementation)
*   [plugins/build.gradle.kts](../../plugins/build.gradle.kts) — Current combined `:plugins` module definition
*   [PlayerViewModel.kt](../../player/local/src/main/java/dev/jdtech/jellyfin/player/local/presentation/PlayerViewModel.kt) & [PluginHttpDataSourceFactory.kt](../../player/core/src/main/java/dev/jdtech/jellyfin/player/core/external/PluginHttpDataSourceFactory.kt) — Current universal playback pipeline
*   [LanSetupServer.kt](../../setup/src/main/java/dev/jdtech/jellyfin/setup/lan/LanSetupServer.kt) & [EphemeralTlsContext.kt](../../localsync/src/main/java/dev/spatialfin/localsync/hosting/EphemeralTlsContext.kt) — Existing LAN setup and RAM-only EC P-256 TLS SPKI-pinning utilities

---

## Future Improvements

*   **Cross-platform creator Subscriptions feed:** Local Room subscription store, `getUserSubscriptions()` import, and rate-limited feed aggregation across installed plugins.
*   **Comments, Sub-comments, XR Live Chat `SpatialPanel` & `RealWebSocketBridge`:** Add a guarded `http.socket` WebSocket bridge (`<= 2` sockets, `1 MiB` frame cap, `64`-message queue) and wire `getComments()`, `getSubComments()`, and `getLiveChatWindow()` into a dockable side `SpatialPanel` on Galaxy XR and drawer on Phone/TV.
*   **`ByteSkipDataSource`:** Add segment-only leading-byte skipping layered beneath `Fmp4NegativeTfdtSanitizingDataSource` if a future target plugin requires `RequestModifier.byteSkip > 0`.
*   **Optional V8 `JsRuntime` backend:** Add a `V8JsRuntime` implementation behind the internal `JsRuntime` boundary if live benchmarks later show obfuscated cipher scripts consistently exceeding QuickJS CPU limits on 2 GB TVs.
*   **WebXR (`/web/`) Companion plugin proxy:** Expose `:plugins:contract` DTOs over SpatialFin-Companion (optional self-hosted Docker hub on port `1982`) so WebXR browsers can browse and play plugin content without CORS or `HttpOnly` cookie barriers.
*   **Universal watch history & cross-device resume:** Persist local Room playback positions for `PlayerContentSource.UNIVERSAL` items alongside `PlaybackTracker` callbacks.

---

## Detailed Implementation Plan

All changes are ordered across five independently buildable vertical slices. Every slice compiles, passes CI gates, and is non-destructive for installed plugins (rolling back to v1 after `settings.json` cookie migration preserves installed plugins, though users must sign in again because v1 cannot read `auth.enc`).

### Key Wire, Storage, Kotlin & IPC Contracts

*   **Storage schemas (`plugin_store_version = 2`):**
    *   Store-wide metadata at `filesDir/universal_plugins/store_meta.json`: `{ "version": 2 }`.
    *   Per-plugin trust at `filesDir/universal_plugins/<userScope>/<pluginId>/trust.json`: `{ "status": "VERIFIED_PINNED" | "UNSIGNED_CONSENTED" | "LEGACY_UNSIGNED_GRANDFATHERED", "pinnedPublicKeySha256": string?, "securityManifestSha256": string, "manifestOrigin": string, "allowLanAccess": boolean, "consentedAtMs": long }`. `securityManifestSha256` hashes canonicalized `(allowUrls, allowEval, authentication.*, captcha.*, packages, sourceUrl origin)`.
    *   `auth.enc` & `state.enc` at `filesDir/universal_plugins/<userScope>/<pluginId>/`: binary envelope `[versionByte=0x01][salt: 16 bytes][iv: 12 bytes][aes256GcmCiphertext][gcmTag: 16 bytes]`, `key = HKDF-SHA256(ContentKeyManager.dek, salt, info="spatialfin-plugin-vault:$pluginId:$fileKind", len=32)`, Additional Authenticated Data (`AAD`) = UTF-8 `"$pluginId|$fileKind"` with exact `$fileKind` literals `"auth"` and `"state"`. Because `userScope` is omitted from HKDF/AAD, `migrateUserScope()` is an atomic directory move.
    *   Legacy `settings.json` migration: match keys case-insensitively ending in `Cookies` or `LoggedIn` plus manifest-declared `options.cookieSetting` / `options.loggedInSetting`, map plain cookie strings using `(domain = canonical manifestOrigin host or first non-wildcard allowUrls host, path = "/", secure = true)`, commit `auth.enc` via atomic `.tmp` rename once App Lock is unlocked, then rewrite `settings.json` without those keys.
*   **`:plugins:contract` Kotlin Interfaces:**
    *   `PluginNetworkPolicy(val pluginId: String, val userScope: String, val allowUrls: List<String>, val allowLanAccess: Boolean, val useAuth: Boolean)` + `PluginImageModel(val pluginId: String, val url: String, val allowLanAccess: Boolean)`.
    *   `PluginPlaybackSessionGateway`:
        *   `suspend fun preparePlayback(pluginId: String, videoUrl: String, itemId: String, queueItems: List<UniversalMediaItem> = emptyList()): Result<PreparedPluginSession>`
        *   `suspend fun fetchPlan(playbackSessionId: String): Result<PluginPlaybackPlan>`
        *   `suspend fun resolveNextItem(pluginId: String, videoUrl: String, itemId: String): Result<PreparedPluginSession>`
        *   `suspend fun refreshStream(playbackSessionId: String, failedUrl: String, httpCode: Int): Result<PluginPlaybackPlan>`
        *   `suspend fun tickPlaybackTracker(playbackSessionId: String, positionSeconds: Long)`
        *   `suspend fun executeWidevineDrm(playbackSessionId: String, isProvisioning: Boolean, url: String, requestBody: ByteArray): Result<DrmHttpResponse>`
        *   `suspend fun endSession(playbackSessionId: String)`
    *   `XrPluginSessionDelegate`: same-UID `:core` bridge invoking `PluginPlaybackSessionGateway` in `:main` (`fetchPlanForClient(clientToken, sessionId)`, `resolveItemForClient(clientToken, pluginId, videoUrl, itemId)`, `tickTracker(clientToken, sessionId, positionSeconds)`, `refreshStreamForClient(...)`, `executeWidevineDrm(...)`, `endSession(clientToken, sessionId)`, `revokeClientSessions(clientToken)`, `revokeAllSessions()`).
    *   `PluginInteractionBroker`: `val pendingRequests: StateFlow<PluginInteractionRequest?>`, `suspend fun requestAuthCapture(req: AuthCaptureRequest): Result<CapturedAuthBundle>`, `fun submitAuthResult(requestId: String, result: Result<CapturedAuthBundle>)`, `fun setMainActivityResumed(resumed: Boolean)`.
    *   `PluginLifecycleCleanup`: `suspend fun onAppLocked()`, `suspend fun onDekPurged()`, `fun wipeAllPluginDataSync()`.
*   **`XrPlayerSessionService` Binder transactions (`FIRST_CALL_TRANSACTION + 13..18`, following `TX_FORWARD_DIAGNOSTICS_LINE` at `+12`):**
    *   All requests authenticate via `clientToken: IBinder` (`data.readStrongBinder()`, matching `XrPlayerSessionService.kt:618`).
    *   Reply `statusCode: Int` constants: `0 = STATUS_OK`, `1 = STATUS_LOCKED`, `2 = STATUS_SESSION_NOT_FOUND`, `3 = STATUS_INTERACTION_REQUIRED`, `4 = STATUS_PLUGIN_ERROR`, `5 = STATUS_HTTP_ERROR`, `6 = STATUS_TIMEOUT`.
    *   Reply `payloadKind: Int` framing: `0 = inline` (`<= 64 KiB` serialized `PluginPlaybackPlan`, hard inline cap `<= 128 KiB`), `1 = ParcelFileDescriptor` (`writeFileDescriptor()` / `readFileDescriptor()` via `Os.memfd_create` or `ParcelFileDescriptor.createPipe()`, closed by caller after read, used when inline raw manifests exceed `64 KiB`).
    *   `TX_FETCH_PLUGIN_PLAYBACK_PLAN (+13)`: Request `(clientToken, playbackSessionId)` → Reply `(statusCode, payloadKind, inlineJsonBytes?, pfd?)`.
    *   `TX_RESOLVE_PLUGIN_ITEM (+14)`: Request `(clientToken, pluginId, videoUrl, itemId)` → Reply `(statusCode, newPlaybackSessionId, isDrmProtected, projection?, stereoMode?, isAudioOnly, payloadKind, inlineJsonBytes?, pfd?)`. Creates a `PENDING_ATTACH` (`15 s` TTL) session decoupled from the dying `clientToken` so `DeathRecipient` revokes only sessions attached to the old `clientToken`.
    *   `TX_TICK_PLUGIN_PLAYBACK_TRACKER (+15)`: Request `(clientToken, playbackSessionId, positionSeconds)` → Reply `(statusCode)`.
    *   `TX_REFRESH_PLUGIN_STREAM (+16)`: Request `(clientToken, playbackSessionId, failedUrl, httpCode)` → Reply `(statusCode, payloadKind, inlineJsonBytes?, pfd?)`.
    *   `TX_END_PLUGIN_PLAYBACK_SESSION (+17)`: Request `(clientToken, playbackSessionId)` → Reply `(statusCode)`.
    *   `TX_EXECUTE_PLUGIN_WIDEVINE_DRM (+18)`: Request `(clientToken, playbackSessionId, isProvisioning, url, requestBodyBytes)` → Reply `(statusCode, httpCode, responseBodyBytes)` (`:main` resolves DRM `RequestModifier` and scoped auth headers from the cached `PluginPlaybackPlan`).
*   **`:41230` Non-Secret Plugin Install & `sfauth://v1` TLS Handoff:**
    *   `LanPluginHandoffHandler` (`:plugins:contract`): `suspend fun submitManifestUrl(rawUrl: String): PluginUrlHandoffResult` (`Accepted` → `200`, `InvalidUrl` → `400`, `ReviewInProgress` → `409`, `UnsupportedScheme` → `422`, `RateLimited` → `429`). Exposed on `LanSetupServer` as `POST /api/v1/plugin-install` requiring existing `X-Pairing-Token` auth under `LanSetupMode.PLUGIN_URL_INSTALL` (never calling `enterCompletedDrainLocked(...)`; `setup/index.html` selects the plugin-URL form from `mode` in `GET /api/v1/tv-pairing/info` or `/setup?mode=plugin`).
    *   `sfauth://v1` (reusing `HttpRangeParser.readHttpRequestHead`, which parses general HTTP request heads): `GET /handoff/spec` (header `X-Handoff-Token`, constant-time verified, locked out after `5` bad attempts, extends `120 s` scan TTL to a `180 s` completion lease on first valid claim) returns `{ "deviceName": string, "pluginId": string, "pluginName": string, "mode": "login" | "captcha", "url": string, "completionUrl": string?, "userAgent": string?, "cookiesToFind": string[], "headersToFind": string[], "domainHeadersToFind": map<string, string[]>, "cookiesExclHttpOnly": boolean, "allowUrls": string[] }`. `POST /handoff/complete` (`<= 256 KiB`, single-use token invalidated on receipt) accepts `{ "cookies": [{ "name": string, "value": string, "domain": string, "path": string, "secure": boolean }], "headers": map<string, string>, "domainHeaders": map<string, map<string, string>>, "userAgent": string? }`.
*   **Media3, Log Redaction & Converter Contracts:**
    *   Log redaction regexes in `RealUtilitiesBridge.log()`: strip query strings `(\?[^\s"'<>]+)` → `?<redacted>`, redact `(?i)(authorization|cookie|set-cookie|x-api-key)\s*[:=]\s*[^\s,;]+` and `(?i)bearer\s+[A-Za-z0-9._~+/=-]+`.
    *   `Json3SubtitleConverter`: max `5 MiB` input, max JSON nesting depth `16`, max `20,000` cues; maps `events[].tStartMs`, `dDurationMs`, `segs[].utf8`, and `tOffsetMs` into `MimeTypes.TEXT_SSA` (with minimal `[Script Info]` `PlayResX: 1920`, `PlayResY: 1080` and `[V4+ Styles]` header) when `activeLibass == true` and `MimeTypes.TEXT_VTT` otherwise.
    *   `SyntheticDashMpdCompiler`: requires `durationSeconds > 0 && !isLive`; emits `type="static"`, `mediaPresentationDuration="PT<N>S"`, separate `AdaptationSet` per `(trackType, containerMimeType, codecFamily, language, colorProfile)`, XML-escaped `<BaseURL>`, MIME-keyed fallback `codecs` (`video/mp4`→`avc1.640028`, `audio/mp4`→`mp4a.40.2`, `video/webm`→`vp9`, `audio/webm`→`opus`), `bandwidth`, and `<SegmentBase indexRange="indexStart-indexEnd"><Initialization range="initStart-initEnd"/></SegmentBase>`; falls back to `MergingMediaSource` on malformed/missing ranges.
    *   HTTP text MIME allowlist in `RealHttpBridge`: `text/*`, `*+json`, `*+xml`, `application/json`, `application/xml`, `application/javascript`, `application/x-javascript`, `application/ecmascript`, `application/vnd.apple.mpegurl`, `application/x-mpegurl`, `application/x-www-form-urlencoded`.

### Target Files to Create, Modify, or Delete

#### Slice 1 — Flavorless 3-Module Scaffold, Security Core, Runtime Pool & Observability

1.  `settings.gradle.kts` (`Modify`)
    *   **Type / Scope:** Incremental Gradle module registry
    *   **Proposed Changes:** Add `include(":plugins:contract")`, `include(":plugins:runtime")`, and `include(":plugins:ui")` alongside existing `include(":plugins")` during Slices 1–4 so all existing callers and all 5 legacy `:plugins` unit tests continue compiling and passing CI until Slice 5 removes `include(":plugins")`.
2.  `gradle/libs.versions.toml` (`Modify`)
    *   **Type / Scope:** Version catalog
    *   **Proposed Changes:** Add `quickjs-kt-jvm = { module = "io.github.dokar3:quickjs-kt-jvm", version.ref = "quickjs-kt" }` (`1.0.18`); remove all three unused `zipline` entries (`[versions]` line 91, `[libraries]` line 206, `[plugins]` line 224).
3.  `plugins/CLEAN_ROOM_PROVENANCE.md` (`Create`)
    *   **Type / Scope:** Clean-room legal documentation
    *   **Proposed Changes:** Document the GPLv3 clean-room boundary, verified SPDX licenses for all public reference inputs (`@types/grayjay-source`, public Grayjay plugin documentation), provenance of author-written GPLv3 synthetic CI fixtures, and prohibition on inspecting or copying FUTO SFL code.
4.  `plugins/contract/build.gradle.kts` & `plugins/contract/consumer-rules.pro` (`Create`)
    *   **Type / Scope:** Flavorless contract library + R8 serializer keep rules
    *   **Proposed Changes:**
        *   Depend on `projects.data`, `libs.androidx.core`, `kotlinx.serialization`, and `kotlinx.coroutines` only (no Compose, QuickJS, Media3, CameraX, or ML Kit).
        *   Wire `consumerProguardFiles("consumer-rules.pro")` keeping `dev.jdtech.jellyfin.plugins.contract.**` serializers.
5.  `plugins/contract/src/main/java/dev/jdtech/jellyfin/plugins/contract/PluginManifestModels.kt` (`Create`)
    *   **Type / Scope:** Manifest & config `@Serializable` DTOs (no named `companion object`s per `data/proguard-rules.pro:29-40`, which keeps only default `Companion` serializer accessors under R8)
    *   **Proposed Changes:** Define `PluginConfig`, `PluginAuthConfig` (including `cookiesExclHttpOnly`, `cookiesToFind`, `headersToFind`, `domainHeadersToFind`, `completionUrl`), `PluginCaptchaConfig`, `PluginSetting` (`Dropdown`, `Warning`, `Header`), and preserve SpatialFin extensions (`homeRows`, `homeRowTemplates`, `presentation`, `projection`, `stereoMode`) plus standard `capabilities`.
6.  `plugins/contract/src/main/java/dev/jdtech/jellyfin/plugins/contract/PluginMediaModels.kt` (`Create`)
    *   **Type / Scope:** Playback, discovery & image domain models
    *   **Proposed Changes:** Define `PluginVideoDetails`, sealed `PluginVideoSource` (`Url`, `UrlRange`, `DashManifestRaw`, `DashManifestUrl`, `HlsManifestRaw`, `HlsManifestUrl`, `Widevine`), sealed `PluginAudioSource`, `PluginRequestModifier` (`byteSkip: Int = 0`), `PluginSubtitle`, `PluginChapter`, `PluginPlaybackPlan`, `PreparedPluginSession`, `DrmHttpResponse`, `PluginChannel`, `PluginPlaylist`, `PluginSearchCapabilities`, `PluginPagerPage`, `PluginUrlMatch`, `PluginErrorCode`, `PluginImageModel`, `UniversalMediaItem`, and `UniversalSpatialFinItem` (`canDownload = false`).
7.  `plugins/contract/src/main/java/dev/jdtech/jellyfin/plugins/contract/PluginSecurityContracts.kt` (`Create`)
    *   **Type / Scope:** Policy, repository, gateway, interaction, handoff & cleanup interfaces
    *   **Proposed Changes:** Define `PluginNetworkPolicy`, `PluginTrustRecord`, `PluginAuthState`, `PluginRepository`, `PluginContentRepository`, `PluginPlaybackSessionGateway`, `XrPluginSessionDelegate`, `PluginInteractionBroker`, `LanPluginHandoffHandler`, `PluginUrlHandoffResult`, `PluginAuthHandoffServer`, `PluginAuthHandoffClient`, and `PluginLifecycleCleanup`.
8.  `plugins/runtime/build.gradle.kts` & `plugins/runtime/consumer-rules.pro` (`Create`)
    *   **Type / Scope:** Flavorless runtime library + R8 JNI keep rules
    *   **Proposed Changes:**
        *   Depend on `projects.plugins.contract`, `projects.data`, `projects.settings`, `libs.quickjs.kt`, `libs.jsoup`, `libs.okhttp` (no `:core`, no direct BouncyCastle, no Compose/Media3/CameraX), with `testImplementation(libs.quickjs.kt.jvm)`.
        *   Wire `consumerProguardFiles("consumer-rules.pro")` keeping `com.dokar.quickjs.**` JNI entrypoints.
9.  `plugins/runtime/src/main/java/dev/jdtech/jellyfin/plugins/runtime/JsRuntime.kt` & `plugins/runtime/src/main/java/dev/jdtech/jellyfin/plugins/runtime/QuickJsRuntime.kt` (`Create`)
    *   **Type / Scope:** Thin internal JS runtime boundary and QuickJS implementation
    *   **Proposed Changes:**
        *   Implement thin `internal interface JsRuntime` over `quickjs-kt` with single-thread confinement, per-device heap (`24 MiB` TV / `48 MiB` Phone & XR) and stack (`512 KiB` TV / `1 MiB` Phone & XR) caps, `15 s`/`30 s` interrupt watchdog, and `CompletableDeferred` Promise settlement.
        *   Wire `ActiveCallTracker` cancellation, regex-sanitized `CrashContextSnapshot` `try/finally` stamping, and actor-thread-only `close()` (detaching a tainted thread after a `2 s` post-interrupt grace window).
        *   In Slice 1, check `quickjs-kt 1.0.18` native eval flags and unconditionally enforce the 5-path `allowEval=false` JS neutralization (`eval`, `Function` → `BlockedFunction` preserving `Symbol.hasInstance`, `.constructor` on all 4 function prototypes, string timers, dynamic `import()`), deep-freezing host configs and capturing primordial `JSON.parse`/`Object.defineProperty`.
10. `plugins/runtime/src/main/java/dev/jdtech/jellyfin/plugins/runtime/PluginRuntimeManager.kt` & `plugins/runtime/src/main/java/dev/jdtech/jellyfin/plugins/runtime/ActiveCallTracker.kt` (`Create`)
    *   **Type / Scope:** Persistent runtime LRU pool & out-of-band I/O tracker
    *   **Proposed Changes:**
        *   Assert `check(appPreferences.isMainProcess)` on construction.
        *   Implement the `:main`-only LRU pool (`2` TV / `4` Phone & XR) with reference-counted pinning (strictly for active `PlaybackTracker` + single focused Browse/Channel/Playlist screen) and FIFO waiter queue.
        *   Wire `ActiveCallTracker` out-of-band cancellation, `HEADLESS_BROWSER` watchdog pause (`30 s`) + `INTERACTION_IN_PROGRESS` lock, `saveState()` checkpoints (`enable()`, auth/settings write, `ProcessLifecycleOwner` `ON_STOP` before DEK zeroing, `120 s` idle / LRU evict / `TRIM_MEMORY`), skip `saveState()` on `AppLock.LOCKED`/aborts, and selective 3-fault circuit breaker.
11. `plugins/runtime/src/main/java/dev/jdtech/jellyfin/plugins/runtime/PluginSignatureVerifier.kt` (`Create`)
    *   **Type / Scope:** RSA signature verification & manifest security-diff pinning
    *   **Proposed Changes:** Verify RSA `>= 2048`-bit `scriptPublicKey` via JCA (`KeyFactory("RSA")` + `X509EncodedKeySpec` after PEM stripping) and `scriptSignature` (RSA-SHA512 / RSA-SHA256) over exact script bytes; compute `securityManifestSha256` over canonicalized `(allowUrls, allowEval, authentication.*, captcha.*, packages, sourceUrl origin)`; reject `manifest.id` swaps on update; detect wildcard `allowUrls`.
12. `plugins/runtime/src/main/java/dev/jdtech/jellyfin/plugins/runtime/PluginAuthVault.kt` (`Create`)
    *   **Type / Scope:** Encrypted credential and state store (isolated from JS)
    *   **Proposed Changes:**
        *   Assert `check(appPreferences.isMainProcess)` on construction.
        *   Encrypt `auth.enc` (`$fileKind = "auth"`) and `state.enc` (`$fileKind = "state"`) with AES-256-GCM using a per-file random 16-byte salt and JCA `HmacSHA256` HKDF over `ContentKeyManager.getOrCreateDek()` / `getDekOrNull()` (zeroing defensive DEK `ByteArray` copies in `finally`, mapping locked `IllegalStateException` to `AUTH_LOCKED`).
        *   Support atomic directory move in `migrateUserScope()`, deferred `settings.json` cookie migration on first unlock, and volatile in-memory fallback for unauthenticated plugins if AndroidKeyStore throws on broken TV hardware.
13. `plugins/runtime/src/main/java/dev/jdtech/jellyfin/plugins/runtime/PluginNetworkClientFactory.kt` (`Create`)
    *   **Type / Scope:** Unified fail-closed OkHttp policy factory
    *   **Proposed Changes:** Build per-plugin OkHttp clients sharing one base `ConnectionPool`/`Dispatcher` on top of `SafeUrlPolicy` (no fallback), enforcing `PUBLIC_INTERNET_ONLY` default (`PUBLIC_OR_LAN` on opt-in), dot-boundary `allowUrls` matching (stripping scheme/port/path and trailing dots) on every redirect hop, isolated `useAuth=true` vs `useAuth=false` `InMemoryCookieJar` (RFC 6265 `Secure`), HTTPS-only on `useAuth == true` internet calls (HTTP allowed only on explicitly opted-in LAN hosts), OkHttp-interceptor credential injection, and cross-origin redirect credential stripping.
14. `plugins/runtime/src/main/java/dev/jdtech/jellyfin/plugins/runtime/PluginRepositoryImpl.kt` (`Create`)
    *   **Type / Scope:** `PluginRepository` implementation (`plugin_store_version = 2`), installer, updater & migration
    *   **Proposed Changes:**
        *   Assert `check(appPreferences.isMainProcess)` on construction; observe `:data`'s `ActiveSessionObserver.activeSessionState` directly (`userId?.toString() ?: "default"`, zero `runBlocking`).
        *   Enforce download caps (`512 KiB` manifest, `1 MiB` icon, `8 MiB` script), allow HTTPS→HTTPS CDN install redirects (blocking HTTPS→HTTP downgrades and stripping credentials), pin canonical pre-redirect manifest URL while resolving relative `scriptUrl`/`iconUrl` against post-redirect URL, verify/pin via `PluginSignatureVerifier`, migrate v1 installs as `LEGACY_UNSIGNED_GRANDFATHERED`, check updates via `config.sourceUrl`, and implement `clearUserScope()` / `migrateUserScope()`.
15. `plugins/runtime/src/main/java/dev/jdtech/jellyfin/plugins/runtime/di/PluginRuntimeModule.kt` (`Create`)
    *   **Type / Scope:** Hilt DI module (using `@ApplicationContext`, no unscoped `Context` provider)
    *   **Proposed Changes:** Bind `PluginRepositoryImpl`, `PluginContentRepositoryImpl`, `XrPluginSessionDelegate`, `LanPluginHandoffHandler`, `PluginAuthHandoffServer`, `PluginAuthHandoffClient`, and `PluginLifecycleCleanup` (`PluginPlaybackSessionGateway` is bound via `PluginProcessBindingModule` in `:app:unified`).
16. Move `core/src/main/java/dev/jdtech/jellyfin/core/diagnostics/CrashContextSnapshot.kt` → `data/src/main/java/dev/jdtech/jellyfin/core/diagnostics/CrashContextSnapshot.kt` & `core/src/main/java/dev/jdtech/jellyfin/network/PhysicalLanAddressResolver.kt` → `data/src/main/java/dev/jdtech/jellyfin/network/PhysicalLanAddressResolver.kt` (`Move` / `Modify`)
    *   **Type / Scope:** Zero-import diagnostic snapshot & LAN address helper relocation into `:data`
    *   **Proposed Changes:** Relocate both files into `:data` keeping their exact package names (zero caller import churn, no `DiagnosticsExport.kt` edit needed since it already calls `CrashContextSnapshot.format()`); add strictly sanitized `activePluginId`, `activePluginVersion`, and `activePluginOperation` fields to `CrashContextSnapshot`.
17. `core/build.gradle.kts`, `core/src/main/java/dev/jdtech/jellyfin/di/SessionModule.kt`, `app/unified/src/main/java/dev/spatialfin/unified/images/PluginImageFetcher.kt` (`Create`), `app/unified/src/main/java/dev/spatialfin/unified/UnifiedApplication.kt`, and `app/unified/src/test/java/dev/spatialfin/unified/images/PluginImageFetcherTest.kt` (`Create`) (`Modify` / `Create`)
    *   **Type / Scope:** Process-safe lifecycle hooks, Coil `PluginImageModel` SSRF fetcher & cold-start WebView sweep
    *   **Proposed Changes:**
        *   Add `implementation(projects.plugins.contract)` to `core/build.gradle.kts`.
        *   Keep single `@Provides` `PreWipeHook` and `EncryptedDownloadsPurgeHook` in `SessionModule.kt` (no `@IntoSet` multibinding), injecting `dagger.Lazy<PluginLifecycleCleanup>` and invoking it strictly when `appPreferences.isMainProcess`.
        *   Implement `PluginImageFetcher.Factory` (handling `PluginImageModel` backed by `:data`'s `SafeUrlPolicy`, working in both `:main` and `:xrplayer` with no `:plugins:runtime` dependency) and register it **before** `OkHttpNetworkFetcherFactory` in `UnifiedApplication.newImageLoader()`; run cold-start WebView crash-sweep in `:main`.
18. `plugins/ui/build.gradle.kts` (`Create`), `app/unified/build.gradle.kts`, `player/core/build.gradle.kts`, `player/local/build.gradle.kts`, `setup/build.gradle.kts`, and `data/build.gradle.kts` (`Modify`)
    *   **Type / Scope:** Incremental Gradle module wiring
    *   **Proposed Changes:** Create flavorless `:plugins:ui` (depending only on `:plugins:contract`, `:core:ui`, `:data`, `:settings` — no `:plugins:runtime`, no Media3 ExoPlayer, no CameraX/ML Kit); add `projects.plugins.contract` to `:app:unified`, `:player:core`, `:player:local`, and `:setup`; add `projects.plugins.runtime` to `:app:unified` only; add `libs.bcpkix.jdk18on` to `:data`.
19. `.github/scripts/verify-quickjs-elf.sh` (`Create`), `.github/scripts/check-deprecations.sh` (`Modify`), and `.github/workflows/ci.yml` (`Modify`)
    *   **Type / Scope:** CI 16 KB ELF gate, deprecation coverage & unit-test matrix
    *   **Proposed Changes:**
        *   Create `.github/scripts/verify-quickjs-elf.sh` inspecting `app/unified/build/outputs/bundle/libreRelease/spatialfin-libre-release.aab` (`base/lib/arm64-v8a/libquickjs*.so`) and `app/unified/build/outputs/apk/libre/debug/spatialfin-arm64-v8a-libre-debug.apk` (`lib/arm64-v8a/libquickjs*.so`), asserting `p_align >= 0x4000` (`16384`) and binary count `>= 1` (keeping `verify-libass-jni.sh` standalone for checked-in `libass_jni.so`).
        *   Add `:plugins:contract:compileDebugKotlin :plugins:runtime:compileDebugKotlin :plugins:ui:compileDebugKotlin` to `.github/scripts/check-deprecations.sh`.
        *   Add `:plugins:contract:testDebugUnitTest :plugins:runtime:testDebugUnitTest :plugins:ui:testDebugUnitTest` and `verify-quickjs-elf.sh` to `.github/workflows/ci.yml` (retaining `:plugins:testLibreDebugUnitTest` until Slice 5 removes `:plugins`).
20. `core/src/test/java/dev/jdtech/jellyfin/session/ArchitectureGuardsTest.kt` (`Modify`)
    *   **Type / Scope:** Architectural invariant unit tests (static `build.gradle.kts` transitive graph walker + source scanner)
    *   **Proposed Changes:** Assert: (a) `:player:xr`, `:plugins:ui`, `:shell:beam`, `:shell:tv`, `:modes:film`, `:player:local`, `:core`, and `:setup` have no direct or transitive dependency on `:plugins:runtime` (computed by walking `projects.*` / `project(":...")` edges across `build.gradle.kts` files), (b) `:plugins:contract`, `:plugins:runtime`, `:plugins:ui`, `:player:core`, and `:player:local` have no CameraX/ML Kit dependencies, (c) `:shell:tv` has no `:plugins:ui` dependency and zero CameraX/`WebView` source imports, (d) `XR_PLAYER_PREF_KEYS` (cross-process preference sync allowlist) stays at 15 keys, and (e) extend the `JellyfinApi` mutation scan (ensuring non-data modules never mutate Jellyfin API sessions) to include `"plugins/contract"`, `"plugins/runtime"`, and `"plugins/ui"`.

#### Slice 2 — Clean-Room `source.js`, Native Bridges & GPLv3 Synthetic Conformance Suite

21. `plugins/runtime/src/main/assets/plugins/shims/01_web_polyfills.js`, `02_bridge_wrappers.js`, and `03_grayjay_models.js` (`Create`)
    *   **Type / Scope:** Clean-room JavaScript runtime shims
    *   **Proposed Changes:** Implement invocation-scoped async `setTimeout` (function-only, `<= 16` timers, `>= 100 ms`), `URL`/`URLSearchParams`, `TextEncoder`/`TextDecoder`, `crypto.getRandomValues` + JCA digests, binary-safe `atob`/`btoa`, captured primordial `JSON.parse`/`Object.defineProperty`, deep-frozen `http`/`bridge`/`domParser`/`utility`/`plugin.config` globals, `BlockedFunction` (`allowEval=false` 5-path neutralization preserving `Symbol.hasInstance`), full `bridge` metadata, and Grayjay constructors (`PlatformAuthorLink` positional + legacy object fallback, `Thumbnail(url, quality)`, `ContentPager`, `Platform*`/`VideoSource`/`AudioSource`/`Subtitle`/`RequestModifier`/`PlaybackTracker`/`Type`/`Language`/exception classes).
22. `plugins/runtime/src/main/java/dev/jdtech/jellyfin/plugins/runtime/bridge/RealHttpBridge.kt` (`Create`)
    *   **Type / Scope:** Synchronous & parallel-batched HTTP bridge
    *   **Proposed Changes:** Implement all HTTP verbs, `http.request`/`requestWithBody`, lightweight `http.newClient(useAuth)`/`getDefaultClient(useAuth)` wrappers over the shared `OkHttpClient`, single-JNI-crossing parallel `http.batch().execute()` (semaphore `6`), text/binary MIME detection (`.m3u8`/`.js` as UTF-8 text), post-redirect `response.url`, multi-value headers with `Set-Cookie`/`Authorization`/`Cookie` scrubbing, `8 MiB` response cap, `ActiveCallTracker` cancellation, and `PluginNetworkClientFactory` enforcement.
23. `plugins/runtime/src/main/java/dev/jdtech/jellyfin/plugins/runtime/bridge/RealDOMParserBridge.kt` (`Create`)
    *   **Type / Scope:** Bounded Jsoup DOM bridge
    *   **Proposed Changes:** Implement full DOM tree traversal (`querySelector*`, `getElementsBy*`, `getElementById`, `attributes`, `children`, `childNodes`, `parentNode`/`parentElement`, siblings, `tagName`/`nodeName`/`nodeType`, `classList`, `dataset`, `textContent`/`innerText`/`innerHTML`/`outerHTML`, `dispose()`), expose lowercase `domParser` global + `new DOMParser()`, bound input to `8 MiB` + query depth/timeout, and manage handles via invocation-scoped cleanup + `512`-handle LRU eviction (throwing a typed stale-handle error on evicted handle access).
24. `plugins/runtime/src/main/java/dev/jdtech/jellyfin/plugins/runtime/bridge/RealUtilitiesBridge.kt` (`Create`)
    *   **Type / Scope:** JCA crypto/encoding and redacted logging bridge
    *   **Proposed Changes:** Implement `toBase64`, `fromBase64` (`Uint8Array`), `stringToBytes`, `bytesToString`, `randomUUID`, `md5String`, `sha1`, `sha256`, `hmacSha256` via JCA, and apply query-string + bearer/cookie/token redaction regexes (`<= 512` chars/line) in `log()`.
25. `plugins/runtime/src/main/java/dev/jdtech/jellyfin/plugins/runtime/PluginContentRepositoryImpl.kt` (`Create`)
    *   **Type / Scope:** `PluginContentRepository` implementation (content, pagers, URL routing & resolution)
    *   **Proposed Changes:** Emit `getHomeByPlugin()` progressively via `Flow` behind a concurrency semaphore (`2` TV / `4` Phone & XR, `10 s`/row timeout, never pinning Home slots); pass `rowJson` only when `homeRows`/`homeRowTemplates` exist; manage `<= 16` live `Pager` handles per runtime with `runtimeEpoch` check; pre-filter `matchUrl` against cached `allowUrls` hosts before booting VMs; implement `search` (with filters), `getChannel`, `getChannelContents`, `getChannelPlaylists`, `getPlaylist`, `getUserPlaylists`, `resolveContentDetails` (with `source.resolveVideoUrl` fallback), and `tickPlaybackTracker`.
26. `plugins/runtime/src/test/resources/conformance/{federated_hls,jsonrpc_stateful,live_graphql,unmux_adaptive,audio_only}/` & unit test files: `plugins/runtime/src/test/java/dev/jdtech/jellyfin/plugins/runtime/QuickJsRuntimeSecurityTest.kt`, `PluginSignatureVerifierTest.kt`, `PluginAuthVaultTest.kt`, `RealHttpBridgeTest.kt`, `RealDOMParserBridgeTest.kt`, `GrayjayConformanceSuiteTest.kt`, `DocsPeerTubeExampleTest.kt` (`Create` / migrate)
    *   **Type / Scope:** JVM unit & clean-room GPLv3 conformance tests (Robolectric `@Config(sdk = [35])`, `quickjs-kt-jvm`, `MockWebServer`)
    *   **Proposed Changes:**
        *   Verify `allowEval=false` 5-path neutralization + `fn instanceof Function` + primordial `JSON.parse` immunity + timer-string/dynamic `import()` blocks.
        *   Verify RSA pinning, `manifest.id` mismatch rejection, manifest security-diff re-consent, `ContentKeyManager` per-file-salt HKDF vault + `migrateUserScope()` + locked startup deferral + TV Keystore fallback.
        *   Verify SSRF fail-closed, dot-boundary `allowUrls`, isolated `InMemoryCookieJar`, `.m3u8`/`.js` text, parallel `batch()`, 1,000-parse DOM leak test, migrated `DocsPeerTubeExampleTest` (loading untouched `site/examples/peertube/{manifest.json,script.js}` fixtures), and 5 author-written GPLv3 synthetic conformance fixtures.

#### Slice 3 — Media3 Playback Pipeline, Lazy `JSON3`, Widevine & `:xrplayer` Binder IPC

27. `player/core/src/main/java/dev/jdtech/jellyfin/player/core/external/PluginHttpDataSourceFactory.kt` (`Modify`)
    *   **Type / Scope:** Shared Jellyfin/LAN/SMB factory preservation + policy-parameterized plugin factory
    *   **Proposed Changes:** Preserve `create(allowNetworkProxyLoopback = ...)` unchanged (`PUBLIC_OR_LAN` + `NetworkStreamProxy` loopback) for all 5 Jellyfin/LAN/SMB players; add immutable per-plan `createForPlugin(policy: PluginNetworkPolicy, requestModifierRules, scopedAuthHeaders)` defaulting to `PUBLIC_INTERNET_ONLY` with URI-keyed `RequestModifier` dispatch (and post-redirect rule fallback), origin-bound credential injection on `useAuth == true` matching `allowUrls` + captured domain, and cross-origin redirect credential stripping.
28. `player/core/src/main/java/dev/jdtech/jellyfin/player/core/external/SyntheticDashMpdCompiler.kt` & `player/core/src/main/java/dev/jdtech/jellyfin/player/core/external/HlsManifestUriRewriter.kt` (`Create`)
    *   **Type / Scope:** In-memory DASH & raw-HLS manifest compilers
    *   **Proposed Changes:** Compile static DASH MPDs (`duration > 0 && !isLive`) grouped by `(trackType, containerMimeType, codecFamily, language, colorProfile)` with MIME-keyed fallback codecs (`video/mp4`→`avc1.640028`, `audio/mp4`→`mp4a.40.2`, `video/webm`→`vp9`, `audio/webm`→`opus`) and `MergingMediaSource` fallback; resolve relative URIs (`#EXT-X-KEY`, `#EXT-X-MAP`, `#EXT-X-MEDIA`, `#EXT-X-I-FRAME-STREAM-INF`, segments) in `HLSManifestRawSource` against `baseUrl` for Media3's built-in `ByteArrayDataSource`.
29. `player/core/src/main/java/dev/jdtech/jellyfin/player/core/subtitles/Json3SubtitleConverter.kt` (`Create`)
    *   **Type / Scope:** Clean-room lazy JSON3 subtitle converter + Media3 `DataSource`/parser hook
    *   **Proposed Changes:** Fetch and convert `<= 5 MiB` JSON3 (`<= 16` depth, `<= 20,000` cues) lazily when the subtitle track is selected into `MimeTypes.TEXT_SSA` (minimal `[Script Info]` / `[V4+ Styles]`) when `activeLibass == true` and `MimeTypes.TEXT_VTT` otherwise.
30. `player/core/src/main/java/dev/jdtech/jellyfin/player/core/external/PluginMediaSourceFactory.kt` (`Create`)
    *   **Type / Scope:** Unified Media3 universal source builder (retaining `Fmp4NegativeTfdtSanitizingDataSource`, which sanitizes negative MP4 `tfdt` timestamps above HTTP)
    *   **Proposed Changes:** Assemble `DashMediaSource` (including `DashManifestParser` for raw XML), `HlsMediaSource` (using `ByteArrayDataSource` for rewritten raw HLS), `MergingMediaSource` (`adjustPeriodTimeOffsets = true`, `clipDurations = true`), external subtitles via `MediaItem.SubtitleConfiguration` or multi-period/`C.TIME_UNSET`-safe `MergingMediaSource` (threading `experimentalParseSubtitlesDuringExtraction(!activeLibass)`), and `DefaultDrmSessionManager` (`C.WIDEVINE_UUID`) + guarded `MediaDrmCallback` (delegating to `PluginPlaybackSessionGateway.executeWidevineDrm` in `:xrplayer`, direct guarded OkHttp in `:main`) with automatic single-shot L1→L3 retry. Reject `byteSkip > 0` or unsupported sources with `SOURCE_UNSUPPORTED`.
31. `plugins/runtime/src/main/java/dev/jdtech/jellyfin/plugins/runtime/PluginPlaybackSessionGatewayImpl.kt` (`Create`), `core/src/main/java/dev/jdtech/jellyfin/core/util/XrBinderPluginPlaybackSessionGateway.kt` (`Create`), and `app/unified/src/main/java/dev/spatialfin/di/PluginProcessBindingModule.kt` (`Create`)
    *   **Type / Scope:** `:main` gateway implementation, `:xrplayer` Binder adapter & process-switching Hilt binding
    *   **Proposed Changes:**
        *   Implement `PluginPlaybackSessionGateway` and `XrPluginSessionDelegate` in `:plugins:runtime` (compiling stream-scoped, origin-bound auth headers into `PluginPlaybackPlan`, managing `PENDING_ATTACH` `15 s` TTL sessions and `verticalVideoFeed`/Playlist item queues, and executing Widevine DRM POSTs under `allowUrls`).
        *   Implement `XrBinderPluginPlaybackSessionGateway` in `:core` over `XrPlayerSessionClient` transactions `+13..+18`.
        *   In `PluginProcessBindingModule` (`:app:unified`), provide `@Singleton PluginPlaybackSessionGateway` branching on `appPreferences.isMainProcess` using `dagger.Lazy<PluginPlaybackSessionGatewayImpl>` vs `dagger.Lazy<XrBinderPluginPlaybackSessionGateway>`.
32. `core/src/main/java/dev/jdtech/jellyfin/core/util/XrPlayerSessionService.kt` (`Modify`)
    *   **Type / Scope:** Same-UID `:main` ↔ `:xrplayer` Binder IPC & DEK guard
    *   **Proposed Changes:** Add `TX_FETCH_PLUGIN_PLAYBACK_PLAN (+13)` through `TX_EXECUTE_PLUGIN_WIDEVINE_DRM (+18)` delegating to injected `XrPluginSessionDelegate` with `clientToken: IBinder`, `statusCode` constants, `64 KiB` inline / `ParcelFileDescriptor` overflow framing, and `DeathRecipient`/`AppLock.LOCKED` revocation scoped by `clientToken`. Gate `requestEphemeralDek()` strictly on `isOfflineLocalDownload == true`.
33. `player/local/src/main/java/dev/jdtech/jellyfin/player/local/domain/PluginPlaybackCoordinator.kt` (`Create`), `player/local/src/main/java/dev/jdtech/jellyfin/player/local/domain/PlaylistManager.kt` (`Modify`), and `player/local/src/main/java/dev/jdtech/jellyfin/player/local/presentation/PlayerViewModel.kt` (`Modify`)
    *   **Type / Scope:** Universal playback coordinator & ViewModel integration
    *   **Proposed Changes:** Inject `PluginPlaybackSessionGateway` (`:plugins:contract` only) to handle resolution, non-range `UnMux` track-picker variant switching (source rebuild and seek), single-retry 403/410 stream-expiry refresh, chapters, `PlaybackTracker`, extended `BoundSessionKey(isStandaloneUniversal = true)` for `SessionMode.STANDALONE_SOURCES`, typed `PluginErrorCode` surfacing in `uiState.playbackError`, and foreground-only playback enforcement across all universal video and audio items.
34. `player/core/src/main/java/dev/jdtech/jellyfin/player/core/domain/models/PlayerItem.kt` & `core/ui/src/main/java/dev/jdtech/jellyfin/presentation/player/PlayRequest.kt` (`Modify`)
    *   **Type / Scope:** Compact player launch contract
    *   **Proposed Changes:** Align `PlayRequest.UniversalMedia.videoUrl` and `@Parcelize PlayerItem` to carry compact launch identifiers (`pluginId`, `videoUrl`, `playbackSessionId`, `isDrmProtected`, `projection`, `stereoMode`, `isAudioOnly`) without serializing raw manifests or credentials in `Intent` extras.
35. `app/unified/src/main/java/dev/spatialfin/PlaybackLauncher.kt`, `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/XrPlayerActivity.kt`, `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/MultitaskPlayerActivity.kt`, `player/xr/src/main/java/dev/jdtech/jellyfin/player/xr/SpatialPlayerScreen.kt`, `player/beam/src/main/java/dev/jdtech/jellyfin/player/beam/BeamPlayerActivity.kt`, and `player/tv/src/main/java/dev/jdtech/jellyfin/player/tv/TvPlayerActivity.kt` (`Modify`)
    *   **Type / Scope:** Form-factor players, XR DRM/projection, Beam Tier 0 & foreground-only guards
    *   **Proposed Changes:**
        *   In `PlaybackLauncher` (`:main`): inject `PluginPlaybackSessionGateway`, run async pre-launch resolution with a cancellable >300 ms loading dialog (composed inside XR `SpatialDialog`, cancelled on disposal), call `XrPlayerSessionCoordinator.notifyPendingLaunch` and `XrPlayerSessionCoordinator.onPrepareMultitaskLaunch`.
        *   In `XrPlayerActivity` (`:xrplayer`): initialize `SurfaceEntity` once with `SurfaceProtection.PROTECTED` on a flat `Quad` when `isDrmProtected`, resolve Next/Previous queue items via `TX_RESOLVE_PLUGIN_ITEM` (self-relaunching via `XrPlayerSessionClient.notifyPendingLaunch` across `NONE ↔ PROTECTED` boundaries, or returning to `:main` on `STATUS_INTERACTION_REQUIRED`), and disable `PixelCopy` voice capture, Split-A/V, FCast relay, and Local Watch Together on DRM items.
        *   In `MultitaskPlayerActivity` (`:main`), `BeamPlayerActivity` (`:main`), and `TvPlayerActivity` (`:main`): enforce foreground-only lifecycle on all `PlayerContentSource.UNIVERSAL` video and audio items (pause in `onStop()`, ignore `playerBackgroundPlayback`, disable background PiP, block `MediaSession` play while not `STARTED`), set `FLAG_SECURE` + `SurfaceView` on `MultitaskPlayerActivity` DRM, pin Beam external glasses to Tier 0 `SurfaceView` on DRM, wire non-range `UnMux` track pickers, render audio-only artwork, and wire `verticalVideoFeed` Next/Previous controls via the gateway queue.
36. `player/core/src/test/java/dev/jdtech/jellyfin/player/core/external/SyntheticDashMpdCompilerTest.kt`, `HlsManifestUriRewriterTest.kt`, `PluginHttpDataSourceFactoryTest.kt`, `PluginMediaSourceFactoryTest.kt`, and `player/core/src/test/java/dev/jdtech/jellyfin/player/core/subtitles/Json3SubtitleConverterTest.kt` (`Create`)
    *   **Type / Scope:** Media3 & network policy unit tests
    *   **Proposed Changes:** Verify codec-family-grouped synthetic DASH + WebM/Opus/MP4 MIME defaults + malformed fallback, M3U8 URI rewriting with `ByteArrayDataSource`, `create(...)` Jellyfin/LAN preservation vs `createForPlugin(...)` SSRF + `allowUrls` + cross-origin credential stripping, lazy `Json3SubtitleConverter` (`TEXT_SSA`/`TEXT_VTT` + `5 MiB`/`16`/`20,000` caps), and `PluginMediaSourceFactory` (`libass` flag, multi-period subtitles, mocked `ExoMediaDrm` L1→L3 retry).

#### Slice 4 — `HeadlessBrowser`, `AuthCapture` WebView, Discovery UI (XR & Beam) & Cutover

37. `plugins/runtime/src/main/java/dev/jdtech/jellyfin/plugins/runtime/browser/HeadlessBrowserRunner.kt` & `plugins/ui/src/main/java/dev/jdtech/jellyfin/plugins/ui/webview/EphemeralWebViewHost.kt` (`Create`)
    *   **Type / Scope:** Split headless `Browser` runner (`ApplicationContext`) and interactive `AuthCapture` WebView host (Phone/Beam/XR)
    *   **Proposed Changes:**
        *   Share a process-global `CookieManager` mutex + `FEATURE_WEBVIEW` check with `AuthCapture` preempting `HeadlessBrowserRunner` (`INTERACTION_BUSY` fail-fast).
        *   Await `CookieManager.removeAllCookies` callback + `flush()` + `WebStorage.deleteAllData()` + cache/history wipe pre/post capture; disable `file://`/`content://`; enforce `UrlTargetPolicy` on navigations/subresources while allowing HTTPS auth/CAPTCHA subresources and confining capture to declared domains.
        *   Compare `CookieManager.getCookie(url)` vs `document.cookie` to honor `cookiesExclHttpOnly`, submit captured bundles back through `PluginInteractionBroker`, mount `EphemeralWebViewHost` in XR `SpatialDialog` (`SystemModalGraceHook.acquireExtendedGrace(60_000L)` for OS autofill/IME child modals), and fail fast when no `:main` Activity is `RESUMED`.
38. `plugins/ui/src/main/java/dev/jdtech/jellyfin/plugins/ui/install/PluginInstallReviewDialog.kt`, `plugins/ui/src/main/java/dev/jdtech/jellyfin/plugins/ui/install/PluginUriParser.kt`, and `plugins/ui/src/main/java/dev/jdtech/jellyfin/plugins/ui/settings/PluginSettingsScreen.kt` (`Create`)
    *   **Type / Scope:** Install consent, URI parser, updates & settings UI (consuming `:plugins:contract` only)
    *   **Proposed Changes:** Parse `grayjay://plugin/...`, `sfauth://v1?...`, and `https://...` URLs; expose `onScanQrCode` callback slot; render Install Review (signature trust badge, `allowUrls`, wildcard and `allowEval=true` warnings, manifest-diff re-consent, default-OFF LAN toggle), empty-state onboarding copy, manual update checks, and Grayjay `Dropdown`/`Warning`/`Header` setting rows.
39. `plugins/ui/src/main/java/dev/jdtech/jellyfin/plugins/ui/discovery/PluginDiscoveryViewModels.kt`, `plugins/ui/src/main/java/dev/jdtech/jellyfin/plugins/ui/discovery/PluginBrowseScreen.kt`, `plugins/ui/src/main/java/dev/jdtech/jellyfin/plugins/ui/discovery/PluginChannelScreen.kt`, `plugins/ui/src/main/java/dev/jdtech/jellyfin/plugins/ui/discovery/PluginPlaylistScreen.kt`, and `plugins/ui/src/main/java/dev/jdtech/jellyfin/plugins/ui/discovery/PluginUrlRouterDialog.kt` (`Create`)
    *   **Type / Scope:** Shared discovery ViewModels & XR/Beam Compose screens (using `PluginImageModel` for all plugin thumbnails)
    *   **Proposed Changes:** Wire stateful `Pager.nextPage()` (with "Reload list" recovery after eviction), Search filter chips (`getSearchCapabilities`), source-badged Home rows (`HomeRowPreferences`), Channel & Playlist screens, Open URL routing with multi-plugin disambiguation and "Unsupported URL" feedback, typed `PluginErrorCode` recovery banners, and route `verticalVideoFeed` items to the standard player with Next/Previous controls (replacing legacy `PluginBrowseScreen` and removing plaintext `PluginAuthDialog` + legacy `VideoView`).
40. `app/unified/src/main/AndroidManifest.xml`, `app/unified/src/main/java/dev/spatialfin/unified/UnifiedMainActivity.kt`, `app/unified/src/main/java/dev/spatialfin/NavigationRoot.kt`, `app/unified/src/main/java/dev/spatialfin/companion/CompanionUserExtrasApplier.kt`, `shell/beam/src/main/java/dev/spatialfin/beam/BeamNavigationRoot.kt`, `modes/film/src/main/java/dev/jdtech/jellyfin/film/presentation/home/HomeViewModel.kt`, `shell/beam/build.gradle.kts`, `modes/film/build.gradle.kts`, and `player/beam/build.gradle.kts` (`Modify`)
    *   **Type / Scope:** Deep links, XR/Beam/Home cutover off legacy `:plugins` & `CompanionUserExtrasApplier` update
    *   **Proposed Changes:**
        *   Register `spatialfin://plugin?url=...` (`https://`-only, App Lock buffered in `UnifiedMainActivity`, never claiming `grayjay://`).
        *   Wire `:setup`'s `RawQrCodeScanner` into the `onScanQrCode` slot, plus Channel, Playlist, URL Router, Install Review, and `EphemeralWebViewHost` into `NavigationRoot` and `BeamNavigationRoot`.
        *   Update `CompanionUserExtrasApplier.kt` (SpatialFin's companion-sync/session-teardown applier) to replace legacy `HttpBridge` calls with `PluginRepository.clearUserScope()` / `PluginRuntimeManager.evictAll()` and adapt `installPlugin` to the v2 API; remove legacy `httpBridge: Lazy<HttpBridge>` from `UnifiedApplication.kt`.
        *   Collect progressive `Flow` plugin Home rows in `HomeViewModel`; switch `:shell:beam`, `:modes:film`, and `:player:beam` Gradle deps from `:plugins` to `:plugins:contract` / `:plugins:ui`.
41. `plugins/ui/src/test/java/dev/jdtech/jellyfin/plugins/ui/EphemeralWebViewHostTest.kt`, `PluginInstallReviewDialogTest.kt`, `PluginUriParserTest.kt`, and `PluginUrlRouterTest.kt` (`Create`)
    *   **Type / Scope:** Slice 4 UI & WebView Robolectric unit tests (`@Config(sdk = [35])`)
    *   **Proposed Changes:** Verify WebView pre/post async cookie wipe + preemption mutex + `cookiesExclHttpOnly` diff + SSRF blocking, unsigned/manifest-diff consent gating, `grayjay://plugin/` + `sfauth://v1` + `spatialfin://plugin?url=` parsing, and URL disambiguation.

#### Slice 5 — Shared `EphemeralTlsIdentity` in `:data`, Android TV (`:shell:tv`), Handoff & Legacy `:plugins` Removal

42. `data/src/main/java/dev/jdtech/jellyfin/security/EphemeralTlsIdentity.kt` (`Create`), `data/proguard-rules.pro` (`Modify`), and `localsync/src/main/java/dev/spatialfin/localsync/hosting/EphemeralTlsContext.kt` (`Modify`)
    *   **Type / Scope:** Narrow generic EC P-256 TLS + SPKI-pinning utility in `:data` + R8 keep rules
    *   **Proposed Changes:** Extract only the generic EC P-256 cert generator (`cnPrefix` parameter) + `TlsPinMismatchException` + SPKI-pinned `SSLSocket`/`SSLServerSocket` (`TLSv1.3`/`TLSv1.2` intersected with `supportedProtocols`) into `EphemeralTlsIdentity` in `:data`; keep `EphemeralTlsContext` (`LocalSyncTlsPinMismatchException`, SAS helpers) in `:localsync` delegating to `EphemeralTlsIdentity`; copy BouncyCastle X.509/EC keep rules from `localsync/consumer-rules.pro:12-17` into `data/proguard-rules.pro`.
43. `plugins/runtime/src/main/java/dev/jdtech/jellyfin/plugins/runtime/handoff/PluginAuthTlsHandoffServerImpl.kt`, `PluginAuthTlsHandoffClientImpl.kt`, and `plugins/ui/src/main/java/dev/jdtech/jellyfin/plugins/ui/handoff/PluginAuthHandoffConsentDialog.kt` (`Create`)
    *   **Type / Scope:** TLS 1.3/1.2 SPKI-pinned Phone → TV/XR auth & CAPTCHA handoff
    *   **Proposed Changes:** Implement the `SSLServerSocket` (`120 s` scan TTL + `180 s` completion lease after single-claim `GET /handoff/spec`, `PhysicalLanAddressResolver`, `HttpRangeParser.readHttpRequestHead`, `5`-attempt lockout, single-use `X-Handoff-Token`, `AppLock.LOCKED` teardown) and Phone client validating `/handoff/spec` (`https://`, `PUBLIC_INTERNET_ONLY`, capped non-wildcard lists) with mandatory `PluginAuthHandoffConsentDialog` (showing target device name, target LAN IP, plugin ID, `loginUrl` origin, cookie domains, cancel/timeout/LAN-failure guidance).
44. `setup/src/main/java/dev/jdtech/jellyfin/setup/lan/LanSetupServer.kt`, `setup/src/main/java/dev/jdtech/jellyfin/setup/lan/LanSetupController.kt`, `setup/src/main/java/dev/jdtech/jellyfin/setup/lan/LanSetupWireModels.kt`, and `setup/src/main/assets/setup/index.html` (`Modify`)
    *   **Type / Scope:** `:41230` non-secret browser manifest URL install seam
    *   **Proposed Changes:** Inject `LanPluginHandoffHandler` into `LanSetupController` (defaulting `LanPluginHandoffHandler? = null` in its `@VisibleForTesting` constructor), add `LanSetupMode.PLUGIN_URL_INSTALL` and `POST /api/v1/plugin-install` enforcing `X-Pairing-Token` without calling `enterCompletedDrainLocked(...)` (`200`/`400`/`409`/`422`/`429` JSON responses), and add a plugin-URL panel to `setup/src/main/assets/setup/index.html` selected via `mode` in `GET /api/v1/tv-pairing/info` (or `/setup?mode=plugin`).
45. `shell/tv/build.gradle.kts`, `shell/tv/src/main/java/dev/spatialfin/tv/TvNavEntry.kt`, `shell/tv/src/main/java/dev/spatialfin/tv/TvNavigationRoot.kt` (`Modify`, replacing inline `TvSourcesScreen` Composable), `shell/tv/src/main/java/dev/spatialfin/tv/TvPluginManagementScreen.kt`, `shell/tv/src/main/java/dev/spatialfin/tv/TvPluginBrowseScreen.kt`, `shell/tv/src/main/java/dev/spatialfin/tv/TvPluginChannelScreen.kt`, and `shell/tv/src/main/java/dev/spatialfin/tv/TvPluginPlaylistScreen.kt` (`Create`)
    *   **Type / Scope:** Android TV D-pad plugin screens (`androidx.tv.material3`, depending on `:plugins:contract` only)
    *   **Proposed Changes:** Switch `:shell:tv` from `:plugins` to `:plugins:contract`; add `@Serializable` Channel/Playlist entries to `TvNavEntry.kt`; build D-pad-navigable TV Plugin Management, Browse, Channel, and Playlist screens (`.graphicsLayer { clip = false }` bleed margins, wiring new plugin modal flags into `decideTvBackAction` / `hasActiveModal`, `:41230` browser QR install, `sfauth://v1` Phone → TV handoff, LAN/VPN guidance, zero CameraX or WebView imports).
46. `plugins/runtime/src/test/java/dev/jdtech/jellyfin/plugins/runtime/handoff/PluginAuthTlsHandoffTest.kt`, `setup/src/test/java/dev/jdtech/jellyfin/setup/lan/LanSetupServerPluginHandoffTest.kt`, and `shell/tv/src/test/java/dev/spatialfin/tv/TvPluginBackPrecedenceTest.kt` (`Create`)
    *   **Type / Scope:** Slice 5 handoff & TV unit tests
    *   **Proposed Changes:** Verify SPKI pin mismatch rejection, `/handoff/spec` validation, wrong-token lockout, single-use invalidation, `120 s` scan + `180 s` completion lease, `AppLock.LOCKED` teardown, `X-Pairing-Token` + multi-install `PLUGIN_URL_INSTALL` behavior on `:41230`, and `decideTvBackAction` / `TvBackAction` behavior for TV plugin modals.
47. Remove `include(":plugins")` from `settings.gradle.kts` (`Modify`), remove `:plugins:testLibreDebugUnitTest` from `.github/workflows/ci.yml` (`Modify`), audit any remaining unqualified `Context` `@Inject` constructors across `:app:unified` dependencies, and delete legacy monolithic `:plugins` files (`Delete`): `plugins/build.gradle.kts`, `plugins/src/main/java/dev/jdtech/jellyfin/plugins/bridge/{PluginBridges.kt,RealDOMParserBridge.kt,RealHttpBridge.kt,RealUtilitiesBridge.kt}`, `plugins/src/main/java/dev/jdtech/jellyfin/plugins/di/PluginModule.kt`, `plugins/src/main/java/dev/jdtech/jellyfin/plugins/engine/{PluginClient.kt,PluginEngine.kt}`, `plugins/src/main/java/dev/jdtech/jellyfin/plugins/model/{PluginModels.kt,ResolvedVideoUrl.kt,UniversalMediaModels.kt,UniversalSpatialFinItem.kt}`, `plugins/src/main/java/dev/jdtech/jellyfin/plugins/repository/{PluginContentRepository.kt,PluginRepository.kt}`, `plugins/src/main/java/dev/jdtech/jellyfin/plugins/ui/{PluginBrowseScreen.kt,PluginHomeSection.kt,PluginSettingsScreen.kt,UniversalHomeScreen.kt,UniversalQrScanner.kt}`, and legacy `plugins/src/test/java/dev/jdtech/jellyfin/plugins/{engine/DocsPeerTubeExampleTest.kt,engine/PluginClientTest.kt,engine/PluginEngineTest.kt,repository/PluginContentRepositoryTest.kt,repository/PluginRepositoryTest.kt}`.
    *   **Type / Scope:** Legacy module cleanup
    *   **Proposed Changes:** Remove all replaced monolithic `:plugins` build, source, and test files once Slices 1–5 complete.
48. `site/pages/plugins/index.html`, `README.md`, and `GEMINI.md` (`Modify`)
    *   **Type / Scope:** User-facing website guide & repository documentation
    *   **Proposed Changes:** Update `site/pages/plugins/index.html` to document the clean-room Grayjay plugin runtime, RSA pinning, security consent model, TV/XR handoff, multi-stream playback, and v1 TV `Browser` limitation (keeping `site/examples/peertube/{manifest.json,script.js}` untouched as backward-compatibility fixtures and reviewing external links at `site/pages/plugins/index.html:112` against SpatialFin's clean-room and zero-directory posture); keep `README.md` and `GEMINI.md` synced.

### Verification Plan

*   **Compilation & Release Bundles:**
    *   `./gradlew :plugins:contract:assembleDebug :plugins:runtime:assembleDebug :plugins:ui:assembleDebug :app:unified:assembleLibreDebug :app:unified:assembleTvDebug`
    *   AAB build only (unsigned CI check): `bash .github/scripts/build-release-bundles.sh`.
    *   Full preflight + site + R8 full-mode AABs with debug signing: `bash .github/scripts/release-bundles.sh --allow-debug-signing`; signed Play release check: `bash .github/scripts/release-bundles.sh` (verifies `libre`, `tv`, and `wear` bundles, signing parity, and `EphemeralTlsIdentity` ECDSA cert generation under R8 full mode).
*   **Unit & Conformance Tests (Robolectric tests pinned to `@Config(sdk = [35])`):**
    *   `./gradlew :plugins:contract:testDebugUnitTest :plugins:runtime:testDebugUnitTest :plugins:ui:testDebugUnitTest :player:core:testDebugUnitTest :player:local:testDebugUnitTest :core:testLibreDebugUnitTest :app:unified:testLibreDebugUnitTest :setup:testDebugUnitTest :shell:tv:testDebugUnitTest`
    *   Verify all 5 author-written GPLv3 synthetic `MockWebServer` conformance suites plus `DocsPeerTubeExampleTest`, mocked `ExoMediaDrm` Widevine L1→L3 tests, `ArchitectureGuardsTest`, `PluginImageFetcherTest`, and unit tests covering SSRF, `allowUrls`, `allowEval=false`, RSA pinning, manifest-diff re-consent, `PluginAuthVault` per-file-salt HKDF + `migrateUserScope()` + App Lock teardown, WebView wipe + preemption, DOM handle caps, and TV/XR TLS handoff.
*   **Static Analysis, Linting, Deprecations, ELF & Website Gates:**
    *   `./gradlew :player:core:lintDebug :player:xr:lintDebug :app:unified:lintLibreDebug`
    *   `bash .github/scripts/check-deprecations.sh`
    *   `bash .github/scripts/verify-libass-jni.sh` and `bash .github/scripts/verify-quickjs-elf.sh`
    *   `node site/build.mjs && node site/verify.mjs && node --test site/test/site-scripts.test.mjs`
    *   `bash .github/scripts/test-release-bundles.sh`
*   **Manual Hardware Smoke Verification (Out-of-Tree Third-Party Plugins, Release Gate):**
    *   **Galaxy XR:** Install unmodified third-party plugins via `grayjay://plugin/...` QR, play adaptive UnMux + VR180/360 + lazy `JSON3`/`libass` subtitles + Widevine L1/L3 fixture in Full Space (`:xrplayer`) and `MultitaskPlayerActivity`, test Playlist Next/Previous across DRM boundaries, run Phone → XR TLS handoff and App Lock lock/unlock, and verify zero `SurfaceEntity` creation/disposal errors, zero uncaught `:xrplayer` exceptions, and zero leaked credentials in `DiagnosticsExport`.
    *   **Phone / Beam Pro + USB-C Glasses:** Test ephemeral WebView login/CAPTCHA, Widevine Tier 0 on external glasses, foreground-only video & audio playback (confirming pause in `onStop()` and blocked background `MediaSession` play), Next/Previous controls on `verticalVideoFeed` items, and Phone → TV TLS handoff.
    *   **Android TV (2 GB RAM target):** Test D-pad navigation (Google Play `TV-DP` focus rings + `decideTvBackAction` Back behavior), browser `:41230` URL install, Phone → TV TLS handoff, zero OOMs and bounded native Resident Set Size (`RSS`, `<= 64 MiB` plugin delta across 10 consecutive plugin switches under the `max 2` LRU cap), and lockless-TV `ContentKeyManager` vault persistence across reboot.

---

*Drafted with EGM*
