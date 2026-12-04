# Unified UI Refresh Across Android XR, Phone/Beam, and Android TV

*   **Author:** Ignacio
*   **Status:** Implemented
*   **Date:** 2026-12-03

--------------------------------------------------------------------------------

## Overview

SpatialFin ships three native Android browsing shells inside one unified APK: Android XR (`:modes:film` + `:app:unified`), Phone and Beam Pro (`:shell:beam`), and Android TV (`:shell:tv`). Each shell currently uses a different navigation layout, Home shelf composition, card aspect ratio, and Show/Season/Episode routing graph.

This design defines a single fixed-default, artwork-first browsing and detail experience across all three Android shells with no new user-facing layout or theme configuration controls. Shared feed composition, cross-row deduplication, artwork URL rules, and series season/episode browsing move into headless models/stores in `:data` and `:settings` and shared domain/ViewModel controllers in `:modes:film` (where `HomeViewModel` is already shared across XR, Phone/Beam, and TV). Each shell renders platform-native UI screens conforming to its form-factor constraints in [`DESIGN.md`](../../DESIGN.md) and [`GEMINI.md`](../../GEMINI.md) (which are synchronized alongside this refresh for XR's `1400x824dp` panel and dark-only Beam/TV themes).

### System Glossary

| Term | Definition |
| --- | --- |
| **Beam / Beam Pro (`:shell:beam`)** | SpatialFin's phone and XREAL Beam Pro (external USB-C `Presentation` glasses) browsing shell built with `androidx.compose.material3` (`Compact` `<600dp`, `Medium` `600–839dp`, `Expanded` `>=840dp`). |
| **`:xrplayer` & `XR_PLAYER_PREF_KEYS`** | Isolated secondary process running Full Space XR video playback; preference access is bounded by an allowlist verified by `ArchitectureGuardsTest` (`core/src/test/java/dev/jdtech/jellyfin/session/ArchitectureGuardsTest.kt`). |
| **`PlayRequest`** | Shared playback launch contract in `:core:ui` passed from browsing shells into `:player:{xr,beam,tv}` so player modules stay decoupled from browsing navigation. |
| **`SmartJellyfinRepository` / `JellyfinRepository`** | `:core`'s provenance- and session-fenced repository facade (`sessionEpoch`, `AppLockObserver`) wrapping `:data`'s `JellyfinRepository` (online/offline Jellyfin gateway). |
| **Music Assistant (`MA`) & `SendSpin`** | Optional music-streaming integration (`:modes:music`) and its LAN audio-receiver fallback (`:sendspin`), surfaced via `MaMiniPlayer` and `MaCardActionsMenu`. |
| **Theater Audio / SpatialFin AVR** | Multi-room AVR audio-routing subsystem (`:fcast`, `:fcast:session-ui`) configured from XR/Phone Cast controls and TV's `TvTheaterAudioDialog`. |
| **Sources / `:plugins`** | Non-Jellyfin media sources (`Local & Network` SMB/NFS video shares and QuickJS `:plugins`) configured in `PluginSettingsScreen`. |
| **`WatchNextWorker` / `DiagnosticsExport`** | Android TV Leanback Watch Next sync worker (`WatchNextSync.kt`, querying `getResumeItems()` and `getNextUp()` separately) and crash/log exporter (`DiagnosticsExport.kt`, gated by `AppPreferences.loggingEnabled`). |

## The Problem

Using SpatialFin across a headset, a phone, and a TV exposes four recurring usability and visual defects:

1.  **Multi-step navigation when browsing TV series:** Opening an episode from Home's Continue Watching or Next Up row lands on an Episode detail screen that only lists siblings from the current season. Switching to another season requires 3 to 4 steps on XR (`Episode -> Season -> Series -> Other Season -> Episode`) or opening a `More actions` overflow menu on TV and Phone. Opening a Show on XR or Phone also forces an extra `SeasonScreen` step before any episodes appear, while Android TV already displays inline season tabs on its Show screen.
2.  **Fragmented navigation and wasted viewport space:** Android TV reserves a `104dp` horizontal `TvTopBar` plus `64dp` of hardcoded content top padding (`168dp` total unused vertical space) above a boxed hero card, shrinking artwork on 10-foot screens. XR Full Space puts its `NavigationRail` orbiter on the right edge (`CenterEnd`) while XR Home Space and `Medium`/`Expanded` Beam put their rail on the left, and XR mounts an extra `72dp` `HomeHeader` bar (`88dp` reserved top inset) plus an always-mounted `BottomCenter` Music Assistant orbiter. Compact Phone/Beam appends `Sign in` and `Cast` onto its 5-tab bar inside a horizontally scrolling `Row`, boxes heroes inside `12dp`/`18dp` outer padding, and paints a full-screen `80dp` blurred `CinematicBackdrop` behind hero artwork.
3.  **Cluttered, inconsistent Home feeds and broken artwork fallbacks:** Continue Watching and Next Up sit as two separate rows with no cross-row deduplication on Phone or TV (XR deduplicates inside `HomeScreen.kt`), so the same series appears twice. Card aspect ratios disagree across shells (Phone forces episodes into `2:3` portrait posters; TV forces square `1:1` music covers into `16:9` landscape cards). Meanwhile, `SpatialFinImages.kt` fabricates `showLogo` URLs from `seriesPrimaryImageTag` without checking whether a ClearLogo exists, causing HTTP 404s that leave blank hero titles because hero composables lack error fallback to text. `TvHomeHeroCard` also labels movies `"Play S1 E1"`, and both TV and Beam Settings expose non-functional `Theme (System / Light / Dark)` toggles on hardcoded dark themes.
4.  **Performance and query overhead in the current shells:** Unbounded Jellyfin image requests let TV hero cards decode 4K backdrops (~33 MB RGBA) against a 2 GB Mali-G31 budget (`DESIGN.md` caps TV backdrops at `960x540` / ~2 MB). `TvHomeHeroCard` instantiates a `TvItemDetailViewModel` on every 5-second carousel auto-scroll, firing background detail requests while idle. `JellyfinRepositoryImpl.getEpisodes()` executes `N+1` synchronous Room queries per `N`-episode season (`200+` for a 200-episode season), and offline Show loading repeats full-server reconciliation per season.

This design addresses these issues in four sequential phases: Phase 0 fixes artwork URL/decode caps, SQLite batching, and non-functional toggles; Phase 1 unifies Show/Season/Episode browsing around one cached inline season-and-episode controller; Phase 2 consolidates Home into one deduplicated `Up Next` shelf plus edge-to-edge single-canvas heroes and semantic card ratios; and Phase 3 aligns top-level navigation via a Z-overlay collapsible left rail on TV and left-edge (`CenterStart`) orbiter placement on XR.

## Goals

*   **Single-action cross-season browsing from both Show and Episode views:** Users on XR, Phone/Beam, and Android TV can view and switch seasons inline from any Show or Episode detail screen in one selection, without mutating the Episode hero until another episode is selected, and return to the origin screen in one `Back` press.
*   **Consistent start-edge navigation and artwork-first visual hierarchy:** Android TV, XR Home Space, XR Full Space, and `Medium`/`Expanded` Beam all use a start-edge (left) navigation rail; compact phones use a fixed, non-scrolling 5-tab bottom bar. Home and detail heroes render edge-to-edge single-canvas backdrops with verified ClearLogo-to-title fallback across all three shells (`Zero blank hero titles from ClearLogo 404s`).
*   **Single Home feed with zero duplicate series:** Continue Watching and Next Up merge into one `Up Next` row (in-progress resumables first, then unstarted Next Up episodes deduplicated by `item.id` and `seriesId`), cross-row deduplication runs once reactively in `HomeState.arrangedBy(layout)` for all shells, and legacy `HomeRowPreferences` migrate deterministically without adding new UI customization controls.
*   **Semantic artwork aspect contract:** All three shells use `16:9` landscape cards for `Up Next`, episodes, chapters, network video shares, and video plugins; `2:3` portrait cards for Movies, Shows, Collections, `More like this`, and video catalog grids; `1:1` square cards for Music Assistant and Jellyfin Music/Audiobooks; and `1:1`/`2:3` portraits for Cast/People (Photos keep original aspect ratio).
*   **Verifiable hardware and query ceilings:**
    *   TV backdrops capped at `960x540` (~2 MB RGBA) via Jellyfin URL parameters and a TV Coil `Interceptor` (`crossfade(false)`), zero `.blur()`, zero `.shadow()` / `tvCardGlow()` focus glows, `tween(120)` animations, zero sibling layout pass on TV rail expand/collapse, and `0` carousel detail HTTP requests/minute on an idle TV Home screen.
    *   Episode list loading executes `O(1)` batched Room queries (sources plus media streams/userdata/trickplay when offline sources exist) instead of `N+1` per-episode queries, and revisiting a cached season or switching sibling episodes triggers `0` redundant `getSeasons` / `getEpisodes` network calls.
*   **Preserved offline workflows and backward compatibility:** Per-season actions (`Download season`, `Download unwatched`, `Mark season watched` on XR/Beam; `Mark season watched` on TV — TV does not support offline downloads) remain accessible inline beside the active season header, and legacy `SeasonRoute` / `BeamRoute.Season` / `TvRoute.Season` entry points redirect directly to Show pre-selected to that `seasonId`.
*   **Structured diagnostics:** Structured logs cover opt-in Coil artwork HTTP/decode errors, TV focus failures, route transitions, `HomeRowPreferences` migration, and an allowlisted in-memory crash context snapshot (`deviceClass`, `xrSpaceMode`, `sessionMode`, and last 20 route class names).

## Non-Goals

*   **Follow-On Milestone (In-Player OSD Alignment):** Single-line seek overlays, chapter/queue player drawers, and transport changes across `:player:{xr,beam,tv}` and `:xrplayer` are deferred to a separate follow-on design document.
*   **Generic card long-press quick-action menus:** Excluded from this milestone so TV keeps single-step long-press Home row arrangement (`HomeRowArrangeState`), XR keeps `MaCardActionsMenu` without pinch-and-hold fatigue, and browse ViewModels remain read-only.
*   **User-facing UI customization controls:** No theme builders, accent color pickers, OLED black toggles, blur/opacity sliders, card-shape/density switches, or custom Home row pinning.
*   **WebXR and Wear OS UI rewrites:** Out of scope for this milestone.
*   **Cross-toolkit (`material3` vs. `tv.material3`) screen/card widget abstractions:** No shared screen or card widget layer straddling `androidx.compose.material3` and `androidx.tv.material3`. Pure Foundation primitives (`MediaLogoOrTitle` using `BasicText`) and same-toolkit M3 components (`InlineSeasonEpisodeBrowser` shared between XR and Beam) remain permitted.
*   **Jellyfin server companion plugins and non-core libraries:** No server-side home layout plugins, Live TV/DVR, or retro game libraries.
*   **Room database migration for `userData.lastPlayedDate`:** Ordering in-progress resumables before Next Up episodes avoids a Room schema migration in this milestone.

## Open Questions

None — all architectural choices resolved during drafting are documented in Technical Plan §§3–5 and Alternatives E, H, and I (`HomeRowIds.UP_NEXT = "up_next"`, XR inline `"Select episodes"` multi-select, and TV rail auto-hiding on secondary/two-pane routes).

## Critical User Journeys (CUJs)

### CUJ 1: Switching Seasons Directly From an Episode Opened via Home `Up Next` (XR, Phone/Beam, TV)

*   **Given:** The user is authenticated on XR, Phone/Beam, or Android TV and has an in-progress episode (for example, `S2E4` of a multi-season show) in the Home `Up Next` shelf.
*   **When:** The user opens `S2E4`, scrolls to the inline season switcher, selects Season 1, selects `S1E1`, switches the season tab back to Season 2, selects the series title link in the Episode header, and later presses `Back` from Episode detail.
*   **Then:**
    *   Stage 1 loads and paints the `S2E4` hero as soon as episode metadata arrives, without blocking on the series season list.
    *   Selecting Season 1 loads and displays Season 1's episode strip below while keeping the `S2E4` hero and Play button unchanged until `S1E1` is selected.
    *   Selecting `S1E1` swaps the Episode view in place to `S1E1`, scrolls back to the hero top, and resets pre-playback track/version selection to `S1E1`'s streams; switching back to Season 2 hits the in-memory season cache with zero extra network calls.
    *   Selecting the visible series title link in the Episode header opens the Show view for series-level metadata and actions.
    *   Pressing `Back` once from Episode detail returns directly to Home rather than stepping backward through prior episode swaps.

### CUJ 2: Resuming or Starting Next Episode From the Merged `Up Next` Home Shelf

*   **Given:** The user has both partially watched movies/episodes (`Continue Watching`) and unstarted next episodes (`Next Up`), including a show that has an in-progress episode (`S1E3` at 45%) and a queued next episode (`S1E4`). The user is upgrading from a prior SpatialFin version with persisted `HomeRowLayout` preferences and legacy `home_continue_watching` / `home_next_up` booleans.
*   **When:** The user opens Home on XR, Phone/Beam, or Android TV, and toggles `Display Up Next` in Settings.
*   **Then:**
    *   Home displays one `Up Next` shelf using `16:9` landscape cards across all three shells.
    *   In-progress items appear first with progress bars, followed by unstarted Next Up episodes; the colliding series appears once (`S1E3` suppresses `S1E4`), and no item duplicates across `Up Next`, `Suggestions`, `Latest`, or `Offline` rows.
    *   Persisted `HomeRowLayout` ordering migrates to `HomeRowIds.UP_NEXT` (hidden only if both legacy signals were disabled), no stale `"Continue Watching"` or `"Next Up"` entries appear in `HiddenHomeRowsCard`, and toggling `Display Up Next` updates Home visibility reactively without dropping items from `Latest` once hidden.

### CUJ 3: Navigating Android TV With the Z-Overlay Left Rail and Unified `BACK` Stack

*   **Given:** The user is browsing Android TV on a Mali-G31 class 2 GB device (1080p / `960x540dp` logical viewport) with an active SpatialFin AVR room configured for Theater Audio.
*   **When:** The user browses a Home shelf, navigates into a `Library` 6-column collection grid (`TvLibraryScreen`), scrolls down, presses `BACK` repeatedly to return to `Libraries` and open the left navigation rail, opens Theater Audio or Profile from the rail footer, and presses `DPAD_RIGHT` back to content.
*   **Then:**
    *   Home renders a single edge-to-edge `960x540` backdrop canvas from the top edge with zero `.blur()`, zero `.shadow()`/`tvCardGlow()` focus glows, and zero idle carousel HTTP requests.
    *   Pressing `BACK` while scrolled down `TvLibraryScreen` scrolls to index `0` and focuses item `0`; pressing `BACK` at index `0` pops back to the top-level `Libraries` hub; pressing `BACK` from content on any top-level browse route focuses and expands the left rail as a `tween(120)` Z-overlay without triggering a content layout pass.
    *   Theater Audio room status and User Profile/Sign-in remain reachable in the rail footer within the `492dp` safe height, and pressing `DPAD_RIGHT` restores focus to the previously focused content item via `focusRestorer()`.

### CUJ 4: Edge-to-Edge Hero Browsing and ClearLogo Fallback Across All Three Shells

*   **Given:** The user opens Home or a movie/show/episode detail view on a compact phone (`<600dp`), a `Medium`/`Expanded` Beam Pro or foldable (`>=600dp`), an Android TV, or an Android XR headset (Full Space and Home Space), including a series whose Jellyfin metadata has a primary poster but no ClearLogo.
*   **When:** The screen loads and renders its hero and browsing shelves.
*   **Then:**
    *   On Phone/Beam, hero artwork bleeds edge-to-edge under the top safe-area inset with zero `80dp` blurred root backdrop behind it; compact phones display a fixed, non-scrolling 5-tab bottom bar (`Home`, `Search`, `Downloads`, `Sources`, `Settings`) while `Medium`/`Expanded` layouts display `BeamSidebar`.
    *   On XR Full Space, the single `NavigationRail` orbiter sits on the left (`CenterStart`), `HomeHeader` is retired with error/retry/server controls preserved, and `MaMiniPlayer` renders inside the panel's `BottomEnd` overlay stack so Full Space maintains `<= 1` `Orbiter` even during playback.
    *   Across XR, Phone/Beam, and Android TV, items with a valid Jellyfin ClearLogo render the logo within bounded height/width; items without a logo (or where logo loading fails) fall back to headline text with zero blank title gaps, zero duplicate titles, and zero fabricated 404 requests.

### CUJ 5: Offline Season Downloads, XR Multi-Select, and Legacy `SeasonRoute` Entry Points

*   **Given:** The user is on XR, Phone/Beam, or Android TV and opens a multi-season Show or follows a direct `SpatialFinSeason` deep-link/saved-state route (`SeasonRoute`, `BeamRoute.Season`, `TvRoute.Season`) from Search, Downloads, Voice, or process-death restoration.
*   **When:** The user opens the season route or invokes per-season actions (`Download season`, `Download unwatched`, `Mark season watched`, or XR `"Select episodes"`) and switches season tabs.
*   **Then:**
    *   All three shells redirect legacy Season routes to Show detail pre-selected to `initialSeasonId`.
    *   On XR and Beam, the inline season header exposes `Download season`, `Download unwatched`, `Mark season watched`, and (on XR) `"Select episodes"` multi-select scoped to the active season (switching season tabs clears active selection); on TV, the header exposes `Mark season watched`.
    *   When offline, opening the Show renders cached seasons and downloaded episodes using one show-level `getEpisodesByShowId` Room query rather than per-season loops and reconciliation passes.

## Technical Plan (Architecture)

### 1. Module Boundaries & Headless State Sharing

SpatialFin keeps `androidx.compose.material3` screens/cards (`:modes:film`, `:shell:beam`) and `androidx.tv.material3` screens/cards (`:shell:tv`) isolated, preventing shared mobile widgets—and their touch idioms, `.blur()`, and elevation—from entering the Android TV tree, while `:player:{xr,beam,tv}` remains decoupled behind `PlayRequest` and Activity intents. Pure Foundation primitives (`MediaLogoOrTitle` using `BasicText` in `:core:ui`) and same-toolkit M3 components (`InlineSeasonEpisodeBrowser` shared between XR and Beam) avoid unnecessary duplication without crossing Material toolkits.

All browse/detail data models, Room batching, preference migration, deduplication, and series season/episode caching live in `:data`, `:settings`, `:core`, and `:modes:film` (`HomeViewModel` is already shared across XR, Beam, and TV):

```text
+-----------------------------------------------------------------------------+
|  :data, :settings, & :core                                                  |
|  - SpatialFinImages (parentLogo/Backdrop tag fix, withRemoteFallback,       |
|    Jellyfin /Images/ URL sizing helper)                                     |
|  - ServerDatabaseDao (O(1) chunked sources, streams, userdata, trickplay)   |
|  - HomeRowPreferences (one-shot UP_NEXT migration + guarded dual write)     |
|  - DeviceClassCapabilities (defaultImageCacheSizeMb) & CrashContextSnapshot |
+------------------------------------+----------------------------------------+
                                     |
                                     v
+-----------------------------------------------------------------------------+
|  :core:ui  &  :modes:film  (Shared UI Primitives + Headless Domain / VMs)   |
|  - :core:ui: Foundation MediaLogoOrTitle (BasicText), ImageSlotSize,        |
|    ItemPoster (+ Direction.SQUARE), ItemHeader, ItemCard                    |
|  - :modes:film (Domain/VMs): HomeViewModel + UpNextMerger (reactive         |
|    arrangedBy merge + dedupe), SeriesSeasonBrowser (VM-scoped cache),       |
|    DetailHeroMetadata, DetailRelatedRows (episode branch retired)           |
+------------------------------------+----------------------------------------+
                                     |
        +----------------------------+----------------------------+
        v                            v                            v
+------------------+       +--------------------+       +---------------------+
| XR Shell         |       | Phone / Beam Shell |       | Android TV Shell    |
| :modes:film (UI) |       | :shell:beam        |       | :shell:tv           |
| + :app:unified   |       | (material3)        |       | (tv.material3)      |
| - Left Orbiter   |       | - Fixed 5-tab bar  |       | - Z-overlay left    |
|   (CenterStart)  |       |   (Compact) /      |       |   rail on browse    |
| - <=1 Orbiter    |       |   BeamSidebar      |       |   routes; hidden on |
|   (inline MA)    |       |   (Medium/Exp)     |       |   secondary/2-pane  |
| - Shared M3      |       | - Shared M3        |       | - Single-canvas     |
|   InlineSeason   |       |   InlineSeason     |       |   960x540 backdrop  |
|   + Select eps   |       | - Leaf-owned inset |       | - tween(120), 0     |
| - SpatialDialog  |       |   edge hero (0 blur)|      |   blur / 0 glow     |
|   (125dp push)   |       | - Adaptive grid    |       | - Unified BACK      |
+------------------+       +--------------------+       +---------------------+
```

### 2. Artwork Pipeline, ClearLogo Fallback, and Decode Budgets

1.  **Fix `BaseItemDto.toSpatialFinImages()` and `withRemoteFallback()` in `data/.../SpatialFinImages.kt`:**
    *   Derive `showLogo` only when `parentLogoImageTag != null` and `(parentLogoItemId ?: seriesId) != null`, targeting `items/${parentLogoItemId ?: seriesId}/Images/Logo?tag=$parentLogoImageTag` (never from `seriesPrimaryImageTag`).
    *   Derive `showBackdrop` only when `parentBackdropImageTags?.firstOrNull() != null` and `(parentBackdropItemId ?: seriesId) != null`, targeting `items/${parentBackdropItemId ?: seriesId}/Images/Backdrop/0?tag=$tag` (never mixing item-own `backdropImageTags` into `showBackdrop` and never synthesizing from `seriesPrimaryImageTag`).
    *   Add a `seriesId != null` guard on `showPrimary`, stop `withRemoteFallback()` from fabricating untagged `BACKDROP/0` URLs offline, normalize schemeless `images/*` local URIs against `context.filesDir` across XR, Beam, and TV, and read `showLogo ?: logo` on TV episode hero cards.
2.  **Single-Layer URL Sizing & TV Coil `Interceptor`:**
    *   Add `Uri.withJellyfinImageSize(maxWidth: Int, maxHeight: Int? = null, quality: Int = 85): Uri` scoped exclusively to HTTP(S) Jellyfin `/Images/` paths (bypassing `file://`, `scheme == null` local paths, and third-party plugin/Music Assistant URLs).
    *   Slot targets matched at URL and Coil request layers:
        *   **TV backdrop / hero:** `maxWidth = 960`, `maxHeight = 540`, `quality = 85`, `crossfade(false)` (~2.0 MB RGBA per frame) — also enforced centrally by a TV Coil `Interceptor` in `UnifiedApplication.newImageLoader` (with an explicit opt-out extra for `PhotoViewerScreen`) so no unmigrated `AsyncImage` can allocate a 4K bitmap on 2 GB Mali-G31 TVs.
        *   **Phone/Beam hero:** `maxWidth = 1280`, `maxHeight = 720`, `quality = 85`.
        *   **XR hero / carousel:** `maxWidth = 1920`, `maxHeight = 1080`, `quality = 90` for detail heroes; `maxWidth = 960`, `quality = 85` for 3-column `HomeCarouselItem` tiles.
        *   **Browse cards (`16:9`, `2:3`, `1:1`):** `maxWidth = 480` (Phone/TV) / `640` (XR).
        *   **ClearLogos:** `maxWidth = 600`.
    *   Raise default `AppPreferences.imageCacheSize` from `20 MB` to `64 MB` on Phone/XR and `32 MB` on TV (via `DeviceClassCapabilities.defaultImageCacheSizeMb` and `AppPreferences.effectiveImageCacheSizeMb`, preserving any customized value `> 0`), and add a TV Coil `MemoryCache` cap (`maxSizePercent(0.15)` on `DeviceClass.TV`).
3.  **Shared Foundation `MediaLogoOrTitle` Primitive:**
    *   Implement one `MediaLogoOrTitle` composable in `:core:ui` using `androidx.compose.foundation.text.BasicText`, Coil `AsyncImage`, and a `Box` container (zero `material3` or `tv.material3` dependency so XR, Beam, and TV all share it directly).
    *   Tracks `logoFailed` via Coil `onError`. When `logoUri == null || logoFailed`, renders headline text inside the same bounding box (`maxHeight = 72dp` Phone, `88dp` TV/XR; `ContentScale.Fit`, start-aligned). When a logo renders and `showBackingScrim == true`, draws a radial dark scrim (`#000000` at `0.45f` center to `0.0f` edge) behind the logo. Deduplicate `ShowScreen.kt:145`'s bottom-start title against `ItemHeaderBase` so missing-logo shows never render titles twice.
4.  **Single-Canvas Backdrops (Zero Double Overdraw):**
    *   **Android TV:** Suppress root `TvAmbientBackground` (`TvNavigationRoot.kt:920`) on `TvHomeScreen`, `TvShowScreen`, and `TvItemDetailScreen`, rendering one edge-to-edge `960x540` backdrop canvas with directional scrims blending into `TvColorScheme.background` (`#06111B`). Strip `TvHomeHeroCard`'s per-slide `hiltViewModel<TvItemDetailViewModel>()` call and secondary mutation buttons (`Favorite`, `Mark watched`, `More actions`), disable 5-second automatic carousel rotation (manual D-pad stepping only while `crossfade(false)` is active), and fix CTA copy (`"Resume"` / `"Play"` for movies, `"Resume"` / `"Play S#E#"` for episodes).
    *   **Phone/Beam:** Remove the root `80dp` `CinematicBackdrop` blur across Beam routes (clearing `beamBackgroundUrl`), set `BeamNavigationRoot`'s `Scaffold(contentWindowInsets = WindowInsets(0))` so `BeamSidebar` consumes top/horizontal insets independently while hero routes (`Home`, `Show`, `Detail`) bleed to `y = 0` and preserve `innerPadding.calculateBottomPadding()` above bottom nav and mini-players.

### 3. Unified Show / Season / Episode Detail Model (`SeriesSeasonBrowser`)

1.  **Eliminate N+1 Room Queries and Per-Season Offline Scans in `:data`:**
    *   Add chunked (`chunked(500)` with empty-list guards) batch queries to `ServerDatabaseDao`: `getSourcesGroupedByItemIds`, `getMediaStreamsGroupedBySourceIds`, `getUserDataByItemIds`, and `getTrickplayInfoBySourceIds`, updating `SpatialFinSource.kt` and `SpatialFinEpisode.kt` so `getEpisodes()` / `getNextUp()` execute `O(1)` batched Room queries instead of `N+1`.
    *   Delete the per-season `offlineSeasons.flatMap { getEpisodes(..., offline = true) }` loops in `ShowViewModel` and `BeamShowViewModel`, replacing them with a single show-level `getDownloadedEpisodes(showId)` query (`database.getEpisodesByShowId(showId)`). Move full-server `downloadStorageManager.reconcileCurrentServerDownloads()` off read queries onto startup, `DownloadsViewModel` refresh, and download completion/deletion events.
2.  **Shared Headless `SeriesSeasonBrowser` in `:modes:film`:**
    *   Retire the `SpatialFinEpisode` branch of `DetailRelatedRows.loadDetailRelatedRows` (`DetailRelatedRows.kt:38–50`) so `SeriesSeasonBrowser` is the single episode fetcher.
    *   Introduce an `@Immutable` `SeriesBrowserState` and a ViewModel-scoped `SeriesSeasonBrowser` helper consumed by `ShowViewModel`, `EpisodeViewModel`, `BeamShowViewModel`, `BeamItemDetailViewModel`, `TvShowViewModel`, and `TvItemDetailViewModel`:
        *   Holds `seriesId`, `seasons: ImmutableList<SpatialFinSeason>` (numbered seasons ascending, `indexNumber == null` next, `indexNumber == 0` labeled `"Specials"` sorted last), `selectedSeasonId: UUID?`, `episodesBySeason: ImmutableMap<UUID, ImmutableList<SpatialFinEpisode>>`, `isLoadingSeasons: Boolean`, `isLoadingEpisodes: Boolean`, and `episodesError: String?`.
        *   **Initial Season Priority:** `explicit initialSeasonId -> nextUp?.seasonId -> first non-specials season -> first season`.
        *   **Two-Stage Loading:** Stage 1 fetches item metadata (`getShow` or `getEpisode`) without blocking on `SeriesSeasonBrowser.loadSeries(seriesId, preferredSeasonId)`, rendering the hero as soon as item metadata arrives; Stage 2 fetches seasons and episodes (passing `fields = listOf(ItemFields.OVERVIEW)`) off the critical path.
        *   **Caching & Cancellation:** Cancels in-flight `loadJob` and `episodesJob` before starting a new fetch, guards emissions with a monotonic request token and active `seriesId`, caches fetched seasons within the ViewModel lifetime (zero extra network calls when switching back to a visited season or hopping sibling episodes), and invalidates affected seasons on `JellyfinRealtimeEvent` and download events.
        *   **Explicit Error State:** Never swallows `getEpisodes` failures into `emptyList()`; sets `episodesError` with a `Retry` button and logs `Timber.tag("SeriesDetail").w(...)`.
        *   **Series Edge Cases:** Hides the season tab bar when `seasons.size <= 1`; auto-scrolls the horizontal episode strip on initial render to the active episode (on Episode detail) or `nextUp` episode (on Show detail).
3.  **Show vs. Episode Behavioral Contract & Navigation Stacks:**
    *   **On Show Detail (XR, Beam, TV):** Displays Show hero -> inline season tabs (with inline season actions beside the tabs, reusing `InlineSeasonEpisodeBrowser` across XR and Beam) -> horizontal `16:9` episode strip -> cast -> similar shows. Selecting an episode opens Episode detail; the Show hero Play button launches playback directly. Standalone `Downloaded • Episodes` and `Next up` rows on `ShowScreen` are removed once superseded by `InlineSeasonEpisodeBrowser`.
    *   **On Episode Detail (XR, Beam, TV):** Displays Episode hero (with single-action `episode.seriesName` header link to Show detail, Audio/Subtitle track controls plus version selector on XR/Beam hero and TV `TvVersionRow`, Play/Resume/Restart, Watched/Favorite) -> chapters -> cast -> inline season tabs + episode strip.
        *   Switching season tabs on Episode detail updates only the episode strip below (`selectedSeasonId`) without mutating the top Episode hero or Play target.
        *   Selecting an episode in the strip swaps `activeEpisodeId` in place across all three shells, scrolls back to index `0` so the new hero is visible, resets `selectedSourceIndex = 0` (only when `episodeId != state.value.episode?.id`, guarding `.getOrNull()`), clears stale `error`/`videoMetadata`/`actors`, and keys track chips on `rememberSaveable(activeEpisodeId, selectedSourceIndex)`. Pressing `Back` returns in one step to the entry origin.
    *   **Season Actions & Compatibility Redirects:**
        *   Place per-season actions (`Download season (N)`, `Download unwatched (N)`, `Mark season watched` on XR/Beam via `DownloadOptionsDialog`; `Mark season watched` on TV) in a compact inline trigger beside the active season header.
        *   On XR `ShowScreen`, include `"Select episodes"` inside that menu to toggle inline checkbox overlays + a `"Download selected (N)"` / `"Cancel"` bar (clearing selection on season switch).
        *   Retain `SeasonRoute`, `BeamRoute.Season`, and `TvRoute.Season` as thin redirect routes resolving `seriesId` and opening Show pre-selected to `initialSeasonId = seasonId`.
    *   **Fix Beam & TV Backstacks:** Replace Beam's single-slot `*BackRoute` scalars and TV's scalar `selectedItemId`/`selectedShowId` with `@Serializable` typed `BeamNavEntry` / `TvNavEntry` stacks persisted via `rememberSaveable(saver = listSaver(...))` (plus `proguard-rules.pro` keep rules for `**NavEntry`), resetting ViewModel state synchronously whenever `viewModel.load(id)` receives an `id != loadedId`.

### 4. Merged `Up Next` Home Feed, `HomeRowPreferences` Migration, & Semantic Cards

1.  **Concurrent Load & Reactive Projection in `HomeViewModel`:**
    *   Run `getResumeItems()`, `getNextUp()`, and (when online and `HomeRowIds.SUGGESTIONS` is visible) `getSuggestions()` concurrently inside `supervisorScope` with per-branch `runCatching` so one failed call does not cancel sibling rows.
    *   Keep `repository.getResumeItems()` and `repository.getNextUp()` separate so Android TV `WatchNextWorker` (`WatchNextSync.kt`) retains distinct `WATCH_NEXT_TYPE_CONTINUE` vs `WATCH_NEXT_TYPE_NEXT` inputs (`WearNextUpPublisher` reads `getResumeItems()`).
    *   Build `upNextSection: HomeItem.Section?` (`HomeRowIds.UP_NEXT`) via pure `mergeUpNextItems(resume, nextUp)`: emit all in-progress `resume` items first (online Jellyfin recency order; offline local order), then append `nextUp` episodes excluding any item whose `id` is already present, whose non-null `seriesId` matches an in-progress `SpatialFinEpisode` in `resume`, or whose `seriesId` was already emitted in `nextUp`.
    *   Move `deduplicateMovieVersions()` and cross-row deduplication (`Up Next -> Suggestions -> Latest -> Offline`, pruning empty shelves) into `HomeState.arrangedBy(layout)` under `HomeViewModel`'s reactive `combine` so XR, Beam, and TV apply identical cross-row item deduplication and toggling `Up Next` off immediately restores items in `Latest`.
2.  **`HomeRowIds.UP_NEXT` Storage Migration (`settings/.../HomeRowPreferences.kt`):**
    *   Add `HomeRowIds.UP_NEXT = "up_next"`.
    *   Perform an idempotent one-shot migration on initialization/read whenever raw JSON contains legacy `"continue"` or `"next_up"` keys:
        *   Compute `insertIndex = listOf(order.indexOf("continue"), order.indexOf("next_up")).filter { it >= 0 }.minOrNull()`; if non-null and `"up_next"` is absent, insert `"up_next"` at `insertIndex` and strip `"continue"` and `"next_up"`.
        *   Compute `continueOff = !homeContinueWatching || "continue" in hidden` and `nextUpOff = !homeNextUp || "next_up" in hidden`; mark `"up_next"` hidden if `"up_next" in hidden || (continueOff && nextUpOff)`, strip `"continue"` and `"next_up"` from `hidden` and `restorableHiddenRows()`, persist the migrated JSON once, and emit one `Timber.tag("HomeRowMigration").i(...)` log.
    *   In `HomeRowPreferences.setVisible(HomeRowIds.UP_NEXT, visible)`: update `"up_next"` in JSON `hidden` and write `visible` through to both `home_continue_watching` and `home_next_up` behind a re-entrancy guard (and have `HomeViewModel` observe `homeRowPreferences.layout` instead of legacy boolean keys, preventing triple reload storms).
    *   Collapse the duplicate `Continue Watching` and `Next Up` switches into one `Display Up Next` toggle across XR (`SettingsViewModel`), Beam (`BeamSettingsScreen`), TV (`TvSettingsPreferences`), and Sources (`PluginSettingsScreen` / `PluginSettingsViewModel`).
3.  **Semantic Card Aspect Contract:**
    *   **`16:9` landscape:** `Up Next` shelf (progress bar + remaining time when `playbackPositionTicks > 0 && runtimeTicks > 0`; `S#E#` badge when unstarted), episode strips, chapters, network video shares, and video plugins. Add `BeamLandscapeCard` (`248.dp` Compact with right-edge peek; `288.dp` `Medium`/`Expanded`).
    *   **`2:3` portrait:** Movies, Shows, Collections, `More like this`, and video Library grids (mapping `Latest in <Library>` by `CollectionType`: `1:1` for audio/books, `2:3` for movies/shows/collections, `16:9` for home videos/episodes). Replace `BeamPosterGrid`'s non-lazy `items.chunked(5)` with an adaptive `LazyVerticalGrid` (`GridCells.Adaptive(116.dp)` Compact / `144.dp` `Medium`/`Expanded`, honoring item aspect ratio).
    *   **`1:1` square:** Music Assistant rows and Jellyfin Music / Audiobook cards across XR, Beam, and TV (`Direction.SQUARE` in `ItemPoster`). Cast/People cards use `1:1`/`2:3` portraits; Photos keep original aspect ratio.
    *   Remove redundant chrome: collapse empty `24dp` ratings spacers in `ItemCard` and `HomeCarouselItem`, remove duplicate `TvEpisodeStillOverlay` text inside `TvEpisodeCard`, and remove non-functional `Theme (System / Light / Dark)` controls on dark-only Beam and TV Settings.

### 5. Cross-Shell Information Architecture & Navigation Architecture

| Surface / Utility | Android XR (Home & Full Space) | Phone / Beam (`Compact` `<600dp`) | Phone / Beam (`Medium` / `Expanded`) | Android TV (10-Foot) |
| --- | --- | --- | --- | --- |
| **Primary Nav Container & Destinations** | Scrollable left `NavigationRail` (`Orbiter(CenterStart, 20dp)` in Full Space; start `Row` in Home Space): `Home`, `Media/Search`, `Downloads`, `Sources`, `Settings` (authenticated); `Local`, `Network`, `Sources`, `Settings` (standalone) | Fixed non-scrolling 5-tab bottom bar: `Home`, `Search`, `Downloads`, `Sources`, `Settings` (authenticated); `standaloneTabs`/`offlineBrowseTabs` preserved (`Music` & `Favorites` via `Home`/`Search`) | Collapsible left `BeamSidebar` (`80dp <-> 200dp`): `Home`, `Search`, `Downloads`, `Sources`, `Settings` (authenticated); `standaloneTabs`/`offlineBrowseTabs` | Fixed `68dp` left gutter + Z-overlay `232dp` left rail on browse routes (`Home`, `Libraries`, `Music`, `Sources`, plus offline/standalone `Downloads`/`Local`); auto-hidden on `Search`, `Settings`, `Detail`, `Show`, `Person`, `Library` grid, `Collection`, `MaDetail`, `AudioDetail`, `NetworkShare`, `AddShare`, `Photo`, `Season` redirect, setup/auth *(TV has no offline downloads)* |
| **Profile / Server Switcher** | Rail footer slot (`UsersRoute` + `ServerSelectionBottomSheet`, visible even when `xrSpaceMode == null` or `activeUser == null`) | Top-right overlay avatar pill on `Home` (clearing `BeamVoiceFeedbackOverlay`); also reachable from `Settings` when off-Home | Top slot in `BeamSidebar` | Pinned footer slot in left rail |
| **Theater Audio / Cast** | Rail footer slot (`Cast`) | Top-right overlay icon beside avatar on `Home`; also reachable inside `Sources` when off-Home | Footer slot in `BeamSidebar` | Pinned footer slot in left rail (`Theater Audio` room indicator + dialog) |
| **Settings** | Rail destination (always reachable, authenticated or standalone) | Fixed 5th bottom-bar tab (always reachable, online or offline) | Footer slot in `BeamSidebar` | Rail destination (`Settings`, opens full-width `960dp` two-pane screen) |
| **Search** | Rail / `MediaRoute` destination (rail remains visible in Full Space) | Fixed 2nd bottom-bar tab | `BeamSidebar` item | Rail destination (`Search`, opens full-width `960dp` keyboard + 4-column grid) |
| **Voice Assistant** | Rail / spatial mic trigger (`HomeVoiceController`) | Bottom-end `BeamVoiceFab` + `TopCenter` `BeamVoiceFeedbackOverlay` (trailing clearance from top-right pill) | `BeamVoiceFab` + `TopCenter` chip | Not active on TV (settings/preferences only per `GEMINI.md`) |

#### Android TV Z-Overlay Left Rail & Unified `BACK` Stack

```text
+--------+-----------------------------------------------------------------+
|  68dp  |  Edge-to-Edge Single-Canvas Backdrop (960x540, 0 blur, 0 glow)  |
| fixed  |  +-----------------------------------------------------------+  |
| gutter |  | Hero ClearLogo / Title + Metadata + Play / More Info CTAs |  |
|        |  +-----------------------------------------------------------+  |
|  [H]   |  | Up Next (16:9 landscape shelf, key = id, focusRestorer)   |  |
|  [S]   |  | Latest Movies (2:3 portrait shelf)                        |  |
|  [L]   |  +-----------------------------------------------------------+  |
|  [M]   |                                                                 |
| [Src]  |                                                                 |
| [Set]  |                                                                 |
|  ---   |                                                                 |
| [AVR]  |  +-----------------------------------------------------------+  |
| [Usr]  |  | Bottom Mini-Player Host (constrained to content pane)     |  |
+--------+--+-----------------------------------------------------------+--+

Rail legend: [H] Home, [S] Search, [L] Libraries, [M] Music, [Src] Sources,
[Set] Settings, [AVR] Theater Audio, [Usr] Profile/Sign-In.
When any rail item holds focus, the 232dp overlay panel animates in over a
dark gradient scrim via graphicsLayer (tween(120)) — content layout width
never changes or triggers a layout pass.
```

*   **Vertical Height Budget (`540dp` TV logical height minus `48dp` overscan = `492dp`):** 6 primary icons (`Home`, `Search`, `Libraries`, `Music`, `Sources`, `Settings`) + divider + 2 footer utility items (`Theater Audio`, `Profile/Sign-In`) = 8 compact `44dp` focusable rows (`8 * 44dp + 6 * 6dp + 12dp divider + 24dp vertical container padding = 424dp <= 492dp`), guaranteeing zero clipping or vertical rail scrolling across authenticated and standalone/offline modes (`<= 8` items).
*   **Focus Contract:**
    *   Rail items navigate on `DPAD_CENTER` click only (never navigate-on-focus).
    *   Remove `TvNavigationRoot.kt`'s `LaunchedEffect(currentRoute) { delay(50); contentFocusRequester.requestFocus() }` focus override; attach `focusGroup().focusRestorer()` to the content pane so `DPAD_RIGHT` from the rail returns to the previously focused card, and explicitly invoke `contentFocusRequester.requestFocus()` on initial destination mount or rail `DPAD_CENTER` activation so newly mounted routes never leave focus stranded on the rail.
    *   Constrain the bottom mini-player stack (`RemoteControlMiniPlayerHost`, `MaMiniPlayer`, `JellyfinAudioMiniPlayer`) inside the content pane bounds.
    *   Strip `.shadow(TV_FOCUS_GLOW)` from `Modifier.tvFocus` and remove `tvCardGlow()` (`CardDefaults.glow`) from all 6 TV `Card` composables to satisfy `DESIGN.md` (focus uses `tween(120)` scale `1.00 -> 1.06` + `2dp` border outline only).
*   **Unified TV `BACK` Precedence Stack (top-to-bottom):**
    1.  Dismiss active modal dialog (`TvOverflowSheet`, `TvTheaterAudioDialog`, `TvUserSwitcherDialog`).
    2.  Exit `HomeRowArrangeState` (card long-press shelf-reordering mode) if active.
    3.  On `TvLibraryScreen` (or grid views) when `gridState.firstVisibleItemIndex > 0`: scroll to index `0` and request focus on item `0` (`FocusRequester`).
    4.  If on a secondary/two-pane route (`Detail`, `Show`, `Person`, `Search`, `Settings`, `Library` collection grid, `Collection`, `MaDetail`, `AudioDetail`, `NetworkShare`, `AddShare`, `Photo`, `Season` redirect): pop the typed `TvNavEntry` stack.
    5.  If on a top-level browse route (`Home`, `Libraries`, `Music`, `Sources`) with focus in content: move focus into the left rail (expanding it).
    6.  If focus is already in the left rail on a non-Home route: switch to `Home` and focus content; if on `Home`, allow system exit. (`DPAD_RIGHT` collapses the rail back to content.)

#### Phone / Beam Layout & Edge-to-Edge Chrome

*   **Compact (`<600dp`):** Fixed, non-scrolling 5-tab `BeamBottomNavigationRow` (`primaryTabs`: `Home`, `Search`, `Downloads`, `Sources`, `Settings`; preserving `standaloneTabs` and `offlineBrowseTabs`). `Profile/Server` and `Cast` sit in a top-right overlay cluster on `Home` (clearing `TopCenter` `BeamVoiceFeedbackOverlay`) and remain reachable from `Settings`/`Sources` when off-Home.
*   **`Medium` (`600–839dp`) / `Expanded` (`>=840dp`):** Collapsible left `BeamSidebar` (`80dp <-> 200dp`) consumes its own top/horizontal safe-area insets independently of hero bleed.
*   **Edge-to-Edge Backdrop Ownership:** `BeamNavigationRoot` sets `Scaffold(contentWindowInsets = WindowInsets(0))` and removes the root `80dp` `CinematicBackdrop` blur globally; hero routes (`Home`, `Show`, `Detail`) bleed artwork to `y = 0` while applying `WindowInsets.safeDrawing` to foreground overlay controls and `innerPadding.calculateBottomPadding()` above bottom nav/mini-players.

#### Android XR Spatial Alignment

*   Move XR Full Space's `NavigationRail` orbiter from `OrbiterPosition.CenterEnd` to `OrbiterPosition.CenterStart` (`20dp` offset per `DESIGN.md`) so XR Home Space, XR Full Space, `Medium`/`Expanded` Beam, and TV all anchor primary navigation on the start (left) edge.
*   Retire `HomeHeader.kt` (`72dp` bar + `16dp` spacing = `88dp` reserved top inset in `HomeScreen.kt:210`), reset `HomeScreen` top padding to `safePadding.top + spacings.small`, move `ErrorDialog` + `Retry` / loading status into an inline top banner on `HomeScreen`, keep `ServerSelectionBottomSheet` reachable via the rail profile/server control (outside `if (xrSpaceMode != null)` so non-XR fallback keeps Settings/Server), wrap XR `NavigationRail` in `verticalScroll(rememberScrollState())` for `0.5x` panel-scale safety (`412dp`), and update `shouldShowNavigationRail` so Search does not hide navigation in Full Space. Keep XR Home's existing `HomeCarousel` (`showHero = false`) with `960px` card sizing.
*   Remove `UnifiedMainActivity`'s `BottomCenter` `MaMiniPlayer` `Orbiter` and render `MaMiniPlayer` inside `NavigationRoot`'s existing `BottomEnd` panel overlay stack (matching Home Space, `FCastMiniController`, and `JellyfinAudioMiniPlayer`), enforcing `<= 1` active `Orbiter` across both idle and active playback states.

### 6. Observability, Diagnostics, & Monolith Decomposition

*   **Artwork & Frame-Budget Verification:**
    *   Attach a `CoilImageDiagnosticsListener` in `UnifiedApplication.newImageLoader` (active only when `loggingEnabled || BuildConfig.DEBUG`) emitting `Timber.tag("Artwork").w(...)` on HTTP/decode failures after stripping query parameters and URI userinfo (`user:pass@`). Active TV `<= 960x540` decode clamping is enforced centrally by the TV Coil `Interceptor` (`§2.2`).
    *   Verify frame timing out of process via `:baselineprofile` (`FrameTimingMetric`) and Compose stability CI checks rather than adding a runtime per-frame `JankStats` dependency onto low-RAM TVs.
*   **Navigation, Focus, & Crash Context:**
    *   Replace silent TV focus `runCatching` calls with `requestFocusLogged(requester, targetName, route)` logging `Timber.tag("TvFocus").w(...)` on failure and `.d(...)` on rail/BACK transitions.
    *   Emit structured logs for route changes (`Timber.tag("Nav").i("route=%s", routeName)`), Home fetch timings (`Timber.tag("HomeFeed").i("upNext=%d latest=%d ms=%d", ...)`), season/episode errors (`Timber.tag("SeriesDetail").w("series=%s season=%s err=%s", ...)`), and XR orbiter mount transitions (`Timber.tag("XrSurface").d("orbiter=%s space=%s", ...)`).
    *   Maintain a thread-safe, direct-call `CrashContextSnapshot` in `:core` storing only allowlisted context (`deviceClass`, `xrSpaceMode`, `sessionMode`, and a 20-entry FIFO ring of route class names — zero `Timber.Tree` interception, zero URLs, usernames, or route arguments) and append it to `DiagnosticsExport.writeCrashReport`.
*   **Monolith File Decomposition:**
    *   Extract `TvNavigationRail`, `TvHomeScreen`, `TvDetailScreens`, `TvCards`, and `TvDimens` from `TvNavigationRoot.kt` (3,727 LOC), leaving root shell orchestration and route dispatch in `TvNavigationRoot.kt`.
    *   Decompose `BeamJellyfinScreens.kt` (1,889 LOC) into `BeamHomeScreen.kt`, `BeamShowScreen.kt`, `BeamLibraryScreens.kt`, and `BeamCards.kt` (matching existing `BeamItemDetailScreen.kt`) and delete the retired monolith.

## Alternatives Considered

### Alternative A: Shared Cross-Toolkit Compose UI Widgets (`material3` + `tv.material3`)

*   **Pros:** One Compose widget codebase for cards, heroes, and detail screens across XR, Phone/Beam, and Android TV.
*   **Cons:** Forces branching abstractions across incompatible Material toolkits (`androidx.compose.material3` vs `androidx.tv.material3`), risks leaking `.blur()`, elevation shadows, or touch-first focus behavior onto Mali-G31 TV GPUs, and complicates XR's `:player:xr` module isolation (`PlayRequest` seam) and `SpatialDialog` rules.
*   **Reason for Rejection:** Sharing headless domain/ViewModel controllers in `:modes:film` (`HomeViewModel`, `SeriesSeasonBrowser`, `DetailHeroMetadata`), pure Foundation primitives (`MediaLogoOrTitle`), and same-toolkit M3 components (`InlineSeasonEpisodeBrowser` across XR + Beam) achieves functional parity while keeping TV rendering native and hardware-safe.

### Alternative B: Bundling In-Player OSD Updates Into This Initiative

*   **Pros:** Delivers browsing, detail, and playback OSD visual updates in one release.
*   **Cons:** Touches four separate player surfaces (`SpatialPlayerScreen` in isolated `:xrplayer`, `MultitaskPlayerActivity`, `BeamPlayerActivity` with USB-C `Presentation`, and `TvPlayerActivity` with first-frame audio gating and HDMI/Theater Audio HUDs), while `TvPlayerActivity` already ships D-pad seek, `TvChapterDialog`, and `TvUpNextCard`.
*   **Reason for Rejection:** Increases regression scope and couples browse-shell refactoring to `:xrplayer` process isolation (`XR_PLAYER_PREF_KEYS` allowlist). Deferred to the separate Follow-On Milestone: In-Player OSD Alignment design document.

### Alternative C: Slim Translucent Top Bar on Android TV Instead of a Collapsible Left Rail

*   **Pros:** Removes the `168dp` combined top unused vertical space (`104dp` `TvTopBar` + `64dp` hardcoded content padding) with lower D-pad focus wiring risk and keeps Theater Audio status permanently visible along the top bar.
*   **Cons:** Leaves Android TV structurally divergent from XR (`CenterStart` left rail) and `Medium`/`Expanded` Beam (`BeamSidebar`), keeps navigation chrome competing visually with the top edge of edge-to-edge hero artwork, and fails to deliver a collapsible left-rail TV navigation layout.
*   **Reason for Rejection:** Fixed `68dp` collapsed gutter + Z-layered overlay expansion (`graphicsLayer`, `tween(120)`, zero content layout pass) and the deterministic `BACK` / `focusRestorer()` contract resolve the Mali-G31 and D-pad risks of a left rail directly.

### Alternative D: Animating Android TV Left-Rail Width in a Sibling `Row` (Like `BeamSidebar`)

*   **Pros:** Reuses the exact `animateDpAsState(80.dp -> 200.dp)` width-expansion pattern already implemented in `BeamSidebar`.
*   **Cons:** Forces full-tree remeasure and layout passes across `TvHomeScreen` shelves, carousels, and 6-column library grids on every animation frame, stalling low-end Mali-G31 TV GPUs.
*   **Reason for Rejection:** Violates Android TV's frame-budget invariant in `DESIGN.md`. Fixed collapsed gutter plus Z-overlay expansion keeps content layout width invariant at all times.

### Alternative E: Keeping the Collapsed Android TV Left Rail Visible on `Search` and `Settings`

*   **Pros:** Keeps identical rail chrome across all six top-level TV routes and enables direct `DPAD_LEFT` switching from `Search` and `Settings` to other tabs.
*   **Cons:** Consumes `68dp` of the `960dp` TV viewport width (tightening `TvSearchScreen`'s `452dp` 6x6 keyboard or dropping a result column), creates a double-left-list layout beside `TvSettingsPreferences`'s `280dp` category rail, and invites accidental `DPAD_LEFT` exits while typing on the left edge of the keyboard.
*   **Reason for Rejection:** Auto-hiding the left rail on `Search`, `Settings`, and secondary routes preserves the full `960dp` two-pane layout and prevents keyboard/category focus collisions while pressing `BACK` returns to the prior browse route.

### Alternative F: Inline Season Switcher on Show Detail Only + Single-Action Series Link on Episode Detail

*   **Pros:** Keeps Episode detail focused solely on the current season's siblings and avoids an extra `getSeasons` call when opening an episode directly from Home.
*   **Cons:** Still requires leaving an Episode detail screen opened from `Up Next` just to browse episodes from another season (2 selections + screen transition instead of 1 inline selection).
*   **Reason for Rejection:** Fails to eliminate the primary episode-detail season-switching friction. Sharing one cached `SeriesSeasonBrowser` with batched Room queries resolves the performance concern without forcing a screen transition.

### Alternative G: Deleting `SeasonRoute`, `BeamRoute.Season`, and `TvRoute.Season` Outright

*   **Pros:** Immediately deletes all Season route definitions and redirects.
*   **Cons:** Breaks process-death saved-state restoration across app upgrades and drops direct `SpatialFinSeason` targets arriving from Search, Downloads, and Voice navigation.
*   **Reason for Rejection:** Retaining thin compatibility redirect routes that resolve `seriesId` and forward to `Show(seriesId, initialSeasonId)` preserves upgrade safety and deep-link/voice compatibility.

### Alternative H: Simplifying XR Season Downloads by Removing Multi-Select Episode Selection

*   **Pros:** Makes XR and Beam offline season actions identical (`Download season`, `Download unwatched`, per-episode download) and removes selection-mode state from XR `ShowScreen`.
*   **Cons:** Regresses an existing XR capability from `SeasonScreen` for users who select specific episode subsets (such as episodes 5 to 8 of a 24-episode season) for offline travel.
*   **Reason for Rejection:** Retaining an explicit `"Select episodes"` multi-select mode triggered from XR `ShowScreen`'s inline season action menu preserves selective episode downloads without relying on long-press.

### Alternative I: Reusing `HomeRowIds.CONTINUE_WATCHING` (`"continue"`) as the Merged `Up Next` Key

*   **Pros:** Requires no key rename in `pref_home_row_layout` JSON and preserves custom row order if a device downgrades to an older APK.
*   **Cons:** Persisted storage and diagnostic logs continue referencing `"continue"` for a merged row labeled `"Up Next"`, and separating the two shelves again in the future would require migrating off an overloaded key.
*   **Reason for Rejection:** Introducing `HomeRowIds.UP_NEXT = "up_next"` with one-shot migration from `"continue"` / `"next_up"` aligns storage keys with the UI while dual boolean write-through preserves visibility on downgrade.

### Alternative J: Unified Card Long-Press Quick-Action Context Menus Across All Three Shells

*   **Pros:** Exposes Play, Mark Watched, Favorite, and Go to Series directly from Home and Library cards without opening a detail screen.
*   **Cons:** Directly collides with TV's sole entry gesture for `HomeRowArrangeState` (holding OK on any Home card) and XR's `MaCardActionsMenu`, causes pinch-and-hold fatigue on scrolling XR rows, turns five read-only browse ViewModels into write paths requiring optimistic cache patching, and adds hidden secondary chrome.
*   **Reason for Rejection:** Preserves TV's single-step row arrangement, avoids XR gesture friction, and keeps browse ViewModels read-only; mutations stay on detail screens (with TV's unwired no-op overflow stubs removed).

### Alternative K: User-Configurable Theme, Blur, and Card-Layout Settings

*   **Pros:** Gives power users granular control over card shapes, blur radii, accent colors, and pinned home rows.
*   **Cons:** Multiplies state and QA matrices across three separate native shells, risks allowing users to enable blur/density modes that stall Mali-G31 TV GPUs, and adds settings clutter.
*   **Reason for Rejection:** SpatialFin enforces fixed defaults across all three shells with zero new UI customization controls and removes existing non-functional `Theme` toggles on dark-only shells.

--------------------------------------------------------------------------------

## Risks & Mitigations

*   **Long-running single-season series (`>200` episodes):** `SeriesSeasonBrowser` requests `limit = 200` per season to bound Room/network payloads; series with more than 200 episodes in a single season truncate beyond index 200. *Mitigation:* Documented as a known limit in Phase 1; season caching is ViewModel-scoped so switching series releases episode memory automatically.
*   **Process-death restoration on Beam and TV custom stacks:** Switching from scalar route fields to `SnapshotStateList<BeamNavEntry>` / `TvNavEntry` loses navigation history across process death unless serialized and retained under R8 minification. *Mitigation:* Persist both stacks via `rememberSaveable(saver = listSaver(...))` over `@Serializable` entries and add `proguard-rules.pro` keep rules for `**NavEntry`.
*   **Large-library truncation on Beam and TV:** `TvLibraryViewModel` (`PAGE_LIMIT = 200`) and `BeamLibraryViewModel` (`limit = 100`) are not migrated to `PagingData` in this refresh. *Mitigation:* Tracked explicitly under `## Future Improvements` while `BeamPosterGrid` moves to a lazy `LazyVerticalGrid` to avoid eager composition OOMs.
*   **Offline download freshness without per-read FUSE reconciliation:** Moving `reconcileCurrentServerDownloads()` off per-season read queries means external file deletions via third-party file managers while the app stays warm in memory are detected on `Downloads` refresh or app restart. *Mitigation:* `PlaylistManager` already checks `DownloadFileAccess.isReadableFile` before playback, and `DownloadsViewModel` / download workers trigger reconciliation on mutations.

--------------------------------------------------------------------------------

## Non-Functional Requirements

### Security & Privacy

*   **Token Redaction & PII Exclusion in Diagnostics:** `CoilImageDiagnosticsListener` must strip query parameters (`api_key`, `X-Emby-Token`, `Authorization`) and embedded URI userinfo (`user:pass@`) from logged URLs. `CrashContextSnapshot` records only allowlisted enum values (`deviceClass`, `xrSpaceMode`, `sessionMode`) and route class names — never URLs, usernames, server hostnames, or route arguments — before `DiagnosticsExport` writes to public `MediaStore.Downloads`.
*   **App Lock & Session Fencing Preserved:** All `SeriesSeasonBrowser` and `HomeViewModel` fetches continue routing through `SmartJellyfinRepository` (`:core`) / `JellyfinRepository` (`:data`) and existing `sessionEpoch` / `AppLockObserver` fences. No new keys are added to `:xrplayer`'s `XR_PLAYER_PREF_KEYS` allowlist (verified by `ArchitectureGuardsTest`).

### Accessibility

*   **Contrast & Legibility:** Hero directional scrims, ClearLogo radial backing scrims (`#000000` `0.45f -> 0.0f`), and compact Phone top-right overlay icons must maintain WCAG AA contrast (`>= 4.5:1` body text, `>= 3:1` large display text and icon controls) over bright artwork.
*   **Touch / Focus Targets & Screen Readers:** All interactive controls across XR, Beam, and TV meet `>= 48dp` hit/focus bounds (`44dp` visual TV rail pills with `>= 48dp` focusable container height) and provide explicit `contentDescription` strings for TalkBack (`MediaLogoOrTitle` exposes `title` semantics when rendering a ClearLogo image).

### Performance & Latency

*   **Android TV (Mali-G31, 2 GB RAM, 1080p / `960x540dp`):**
    *   Backdrop/hero bitmap decode capped at `<= 960x540` (~2.0 MB RGBA per frame) enforced at both Jellyfin `/Images/` URL (`maxWidth=960&maxHeight=540&quality=85`) and a TV Coil `Interceptor` (`size(960, 540)`, `crossfade(false)`), with Coil `MemoryCache` capped at `maxSizePercent(0.15)`.
    *   Single backdrop canvas per viewport (suppressing root `TvAmbientBackground` on hero routes).
    *   Zero Compose `.blur()`, zero `.shadow()` / `tvCardGlow()` focus glows, `tween(120)` animations only, zero sibling width layout pass during left-rail expansion, and `0` carousel detail HTTP requests/minute on an idle TV Home screen.
*   **Phone/Beam & Android XR:**
    *   Phone hero decode `<= 1280x720`; XR detail hero decode `<= 1920x1080` (`<= 960x540` for `HomeCarouselItem`); ClearLogos `maxWidth <= 600px`; browse cards `maxWidth <= 480px` (Phone/TV) / `640px` (XR); default Coil disk cache cap raised to `64 MB` (Phone/XR) / `32 MB` (TV).
    *   Beam removes the full-screen `80dp` `CinematicBackdrop` blur across all routes.
    *   XR renders `MaMiniPlayer` inside `NavigationRoot`'s `BottomEnd` panel overlay stack, maintaining `<= 1` active `Orbiter` across both idle and active playback states, and keeps all browsing dialogs as single-level `SpatialDialog` (`125dp` Z-pushback).
*   **Data & Query Ceilings:**
    *   `JellyfinRepositoryImpl.getEpisodes()` executes `O(1)` batched Room queries (`getSourcesGroupedByItemIds` + batched media streams/userdata/trickplay when local sources exist) instead of `N+1` per-item queries.
    *   Offline multi-season Show load executes `1` show-level `database.getEpisodesByShowId(showId)` query with `0` per-season FUSE reconciliation loops.
    *   Revisiting a cached season or swapping sibling episodes inside the same series triggers `0` redundant `getSeasons` or `getEpisodes` network calls.
    *   Home initial load executes `getResumeItems()`, `getNextUp()`, and `getSuggestions()` concurrently under `supervisorScope`.

### Rollout & Rollback

*   **Phased Rollout:** This refresh ships in 4 sequential phases (Phase 0 Foundations -> Phase 1 Unified Series Detail -> Phase 2 Merged `Up Next` & Edge-to-Edge Heroes -> Phase 3 TV Left Rail, XR `CenterStart`, & TV Grid Back-to-Top).
*   **Upgrade, Process-Death, & Downgrade Safety:**
    *   `HomeRowPreferences` migrates legacy `"continue"` and `"next_up"` once into `"up_next"` and mirrors `setVisible(UP_NEXT, visible)` to both `home_continue_watching` and `home_next_up` so downgrading to an older APK preserves visibility (custom row ordering for `"up_next"` reverts to default placement on downgrade).
    *   `SeasonRoute`, `BeamRoute.Season`, and `TvRoute.Season` remain registered as thin redirects to Show with `initialSeasonId`, and typed `BeamNavEntry` / `TvNavEntry` stacks persist via `rememberSaveable(saver = listSaver(...))`.
    *   `CompanionPreferenceSync.kt` already excludes `home_*` and `pref_home_row_layout`, preventing cross-device Companion sync conflicts.

--------------------------------------------------------------------------------

## Additional Resources

*   [`DESIGN.md`](../../DESIGN.md) — SpatialFin visual tokens, hardware invariants, and component catalog
*   [`GEMINI.md`](../../GEMINI.md) — Repository architecture, module boundaries, XR/TV gotchas, and CI guards

## Future Improvements

*   **Follow-On Milestone (In-Player OSD Alignment):** Single-line seek overlay, unified chapter/queue sheet layout, and optional resume-rewind across `:player:xr`, `:player:beam`, and `:player:tv`.
*   **True Chronological `Up Next` Interleaving:** Persist `userData.lastPlayedDate` in Room and `SpatialFinItem` in a future schema migration if chronological interleaving of in-progress movies and Next Up episodes becomes a requirement.
*   **Paged Library Grids on TV & Beam:** Migrate `TvLibraryViewModel` (`PAGE_LIMIT = 200`) and `BeamLibraryViewModel` (`limit = 100`) to `repository.getItemsPaging()` so large libraries are never truncated.
*   **Macrobenchmark & Advisory Stability Expansion:** Add TV left-rail and Show/Episode season-switch traces to `:baselineprofile` and optional `:shell:{beam,tv}` advisory stability checks in a follow-up PR.
*   **WebXR UI Alignment:** Port the unified `Up Next` merge and inline Show/Episode season switcher to `spatialfin-webxr/` in a separate web milestone.

--------------------------------------------------------------------------------

## Detailed Implementation Plan

Implementation executes in four sequential phases. Each phase compiles and passes its unit/Compose tests at phase completion. Reverting before Phase 2 preserves all routes and preferences; rolling back after Phase 2 preserves row visibility via dual-written legacy booleans, though custom row ordering for `"up_next"` reverts to default placement.

### Target Files to Create/Modify

#### Phase 0: Artwork Pipeline, SQLite Batching, Diagnostics, & Non-Functional Toggle Cleanup

##### 1. `data/src/main/java/dev/jdtech/jellyfin/models/SpatialFinImages.kt` (Modify)

*   **Type / Scope:** Data Layer — Jellyfin Artwork URI Builder
*   **Proposed Changes:**
    *   Fix `BaseItemDto.toSpatialFinImages(jellyfinRepository)`:
        *   Guard `showPrimary` on `seriesId != null`.
        *   Build `showLogo` only when `parentLogoImageTag != null` and `(parentLogoItemId ?: seriesId) != null`, targeting `items/${parentLogoItemId ?: seriesId}/Images/Logo?tag=$parentLogoImageTag` (never deriving from `seriesPrimaryImageTag`).
        *   Build `showBackdrop` only when `parentBackdropImageTags?.firstOrNull() != null` and `(parentBackdropItemId ?: seriesId) != null`, targeting `items/${parentBackdropItemId ?: seriesId}/Images/Backdrop/0?tag=$tag` (never mixing item-own `backdropImageTags` into `showBackdrop` and never deriving from `seriesPrimaryImageTag`).
    *   Update `SpatialFinImages.withRemoteFallback(...)` (`L112–162`) to stop synthesizing untagged `BACKDROP/0` or `PRIMARY` URLs when tags are absent and to preserve `logo`/`showLogo` fallback only when tagged.
    *   Add `Uri.withJellyfinImageSize(maxWidth: Int, maxHeight: Int? = null, quality: Int = 85): Uri` scoped strictly to HTTP(S) URIs whose path contains `/Images/` (leaving `file://`, `scheme == null` local paths, and third-party plugin/Music Assistant URLs untouched; overwriting existing `maxWidth`/`maxHeight`/`quality` only if absent).
    *   Add a shared `Uri.resolveLocalOrRemote(filesDir: File): Uri` helper resolving schemeless `images/*` local URIs consistently across XR, Beam, and TV.

##### 2. `data/src/main/java/dev/jdtech/jellyfin/database/ServerDatabaseDao.kt` (Modify)

*   **Type / Scope:** Data Layer — Room DAO
*   **Proposed Changes:**
    *   Add `@Query` methods: `getSourcesByItemIds(itemIds: List<UUID>)`, `getMediaStreamsBySourceIds(sourceIds: List<String>)`, `getUserDataByItemIds(itemIds: List<UUID>, userId: UUID)`, and `getTrickplayInfoBySourceIds(sourceIds: List<String>)`.
    *   Add chunked (`chunked(500)` to stay below SQLite's 999 bind-parameter limit) + empty-input early-return wrappers: `getSourcesGroupedByItemIds`, `getMediaStreamsGroupedBySourceIds`, `getUserDataByItemIdsGrouped`, and `getTrickplayInfoGroupedBySourceIds`.

##### 3. `data/src/main/java/dev/jdtech/jellyfin/models/SpatialFinSource.kt` (Modify) & `data/src/main/java/dev/jdtech/jellyfin/models/SpatialFinEpisode.kt` (Modify)

*   **Type / Scope:** Data Layer — Batched Source & Episode Mapping
*   **Proposed Changes:**
    *   In `SpatialFinSource.kt`: add an overload `SpatialFinSourceDto.toSpatialFinSource(preloadedStreams: List<SpatialFinMediaStreamDto>)` avoiding per-source `getMediaStreamsBySourceId(id)` calls.
    *   In `SpatialFinEpisode.kt`: add `BaseItemDto.toSpatialFinEpisode(jellyfinRepository: JellyfinRepository, preloadedLocalSources: List<SpatialFinSource>)` and `List<SpatialFinEpisodeDto>.toSpatialFinEpisodes(database, userId)` using `getSourcesGroupedByItemIds`, `getMediaStreamsGroupedBySourceIds`, `getUserDataByItemIdsGrouped`, and `getTrickplayInfoGroupedBySourceIds`.

##### 4. `data/src/main/java/dev/jdtech/jellyfin/repository/JellyfinRepositoryImpl.kt` (Modify) & `data/src/main/java/dev/jdtech/jellyfin/repository/JellyfinRepositoryOfflineImpl.kt` (Modify)

*   **Type / Scope:** Data Layer — Repository Batching & Scoped Offline Reconciliation
*   **Proposed Changes:**
    *   Update `JellyfinRepositoryImpl.getEpisodes(...)` and `getNextUp(...)` to resolve local sources and media streams in `O(1)` batched queries via `getSourcesGroupedByItemIds` and `getMediaStreamsGroupedBySourceIds`.
    *   Update `JellyfinRepositoryOfflineImpl.getEpisodes(...)` and `getNextUp(...)` to use `toSpatialFinEpisodes(database, userId)`.
    *   Add `getDownloadedEpisodes(showId: UUID): List<SpatialFinEpisode>` backed by `database.getEpisodesByShowId(showId).toSpatialFinEpisodes(database, userId)` so `ShowViewModel` and `BeamShowViewModel` replace per-season `offlineSeasons.flatMap` loops with one show-level Room read.
    *   Remove per-read `reconcileCurrentServerDownloads()` calls inside `getSeasons` / `getEpisodes` / `getResumeItems` / `getNextUp`, keeping full-server reconciliation on deferred startup, `DownloadsViewModel` refresh, and download completion/deletion events.

##### 5. `core/src/main/java/dev/spatialfin/unified/DeviceClass.kt` (Modify)

*   **Type / Scope:** Core Capabilities — Form-Factor Disk Cache Budget
*   **Proposed Changes:**
    *   Extend `DeviceClassCapabilities` with `defaultImageCacheSizeMb: Int` (`32` for TV, `64` for PHONE/XR) without leaking UI pixel dimensions into `:core`.

##### 6. `settings/src/main/java/dev/jdtech/jellyfin/settings/domain/AppPreferences.kt` (Modify)

*   **Type / Scope:** Settings — Disk Cache Default
*   **Proposed Changes:**
    *   Raise `imageCacheSize = Preference("pref_image_cache_size", 64)` (replacing `20`), and add `fun effectiveImageCacheSizeMb(defaultMb: Int): Int` that checks `sharedPreferences.contains(imageCacheSize.backendName)` and clamps persisted values `<= 0` back to `defaultMb` so untouched TV installs resolve `32 MB`, untouched Phone/XR installs resolve `64 MB`, and valid user overrides are preserved.
    *   Route cache-size Settings displays in `SettingsViewModel.kt:783`, `BeamSettingsScreen.kt:1079`, and `TvSettingsPreferences.kt:1157` through `effectiveImageCacheSizeMb(capabilities.defaultImageCacheSizeMb)`.
    *   Retain the `theme` preference key in `AppPreferences` without deleting stored values while removing the Theme selector from Beam and TV Settings.

##### 7. `core/ui/src/main/java/dev/jdtech/jellyfin/presentation/film/components/ImageSlotSize.kt` (Create) & `core/ui/src/main/java/dev/jdtech/jellyfin/presentation/film/components/MediaLogoOrTitle.kt` (Create)

*   **Type / Scope:** Shared Foundation Compose UI Primitives (`:core:ui`)
*   **Proposed Changes:**
    *   Create `ImageSlotSize` enum (`HERO_BACKDROP`, `CAROUSEL_CARD`, `CARD_LANDSCAPE`, `CARD_PORTRAIT`, `CARD_SQUARE`, `CLEAR_LOGO`) plus `rememberSizedImageRequest(uri: Uri?, slot: ImageSlotSize, isTv: Boolean, isXr: Boolean): ImageRequest?` that resolves local `file://`/`scheme == null` URIs via `resolveLocalOrRemote(context.filesDir)`, applies `Uri.withJellyfinImageSize(...)` for Jellyfin `/Images/` URLs, sets Coil `ImageRequest.Builder.size(...)` (`960x540` TV hero, `1280x720` Phone hero, `1920x1080` XR hero, `960x540` XR carousel, `maxWidth = 480`/`640` cards, `600` ClearLogo), and attaches `crossfade(!isTv)`.
    *   Create Foundation-only `MediaLogoOrTitle(logoUri: Uri?, title: String, modifier: Modifier, maxHeight: Dp, textStyle: TextStyle, showBackingScrim: Boolean = true)` using `BasicText`, `AsyncImage`, and `Box` (zero `material3` or `tv.material3` imports — shared directly by XR, Beam, and TV):
        *   Tracks `var logoFailed by remember(logoUri) { mutableStateOf(false) }`.
        *   When `logoUri != null && !logoFailed`, renders `AsyncImage` (`ImageSlotSize.CLEAR_LOGO`, `ContentScale.Fit`, start-aligned, `contentDescription = title`, `onError = { logoFailed = true }`) over a radial backing scrim (`#000000` `0.45f -> 0.0f`) when `showBackingScrim == true`.
        *   When `logoUri == null || logoFailed`, renders `BasicText(title, style = textStyle, maxLines = 2, overflow = TextOverflow.Ellipsis)` inside the same `heightIn(max = maxHeight)` container without the logo scrim.

##### 8. `core/ui/src/main/java/dev/jdtech/jellyfin/presentation/film/components/ItemPoster.kt` (Modify), `ItemHeader.kt` (Modify), & `ItemCard.kt` (Modify)

*   **Type / Scope:** Shared Browse Primitives (`:core:ui`)
*   **Proposed Changes:**
    *   Add `Direction.SQUARE` (`aspectRatio(1f)`) to `ItemPoster.kt` alongside `HORIZONTAL` (`1.77f`) and `VERTICAL` (`0.66f`), update `ItemCard` widths per `Direction`, and route `ItemPoster` and `ItemHeader` image loading through `rememberSizedImageRequest(...)` (bypassing Jellyfin sizing on `scheme == null`/`file://` local URIs).
    *   Replace raw logo `AsyncImage` in `ItemHeaderBase` with `MediaLogoOrTitle` (removing duplicate `Text(show.name)` in `ShowScreen.kt:145` when `ItemHeader` renders the title).
    *   Update `ItemCard` to collapse the `24dp` ratings `Box` spacer whenever `!displayRatings || item.ratings.isEmpty()`.

##### 9. `core/src/main/java/dev/jdtech/jellyfin/core/diagnostics/CrashContextSnapshot.kt` (Create)

*   **Type / Scope:** Core Diagnostics — Allowlisted In-Memory Crash Context
*   **Proposed Changes:**
    *   Create a thread-safe, direct-call state holder (`ArrayDeque` capped at 20 route class names guarded by a lock; zero `Timber.Tree` interception, zero disk/network I/O) storing `deviceClass`, `xrSpaceMode`, `sessionMode`, and recent route class names (`recordRoute(routeClassName: String)`, `updateContext(...)`, `format(): String`). Never stores URLs, usernames, hostnames, or route arguments.

##### 10. `app/unified/src/main/java/dev/spatialfin/unified/UnifiedApplication.kt` (Modify) & `app/unified/src/main/java/dev/spatialfin/DiagnosticsExport.kt` (Modify)

*   **Type / Scope:** Application Bootstrap & Crash Export (`:app:unified`)
*   **Proposed Changes:**
    *   In `UnifiedApplication.onCreate()`, record initial `deviceClass` in `CrashContextSnapshot` without planting a synchronous hot-path `Timber.Tree`.
    *   In `UnifiedApplication.newImageLoader()`:
        *   Wire `appPreferences.effectiveImageCacheSizeMb(capabilities.defaultImageCacheSizeMb)` into `DiskCache`, and cap `MemoryCache` at `maxSizePercent(0.15)` when `capabilities.isTv`.
        *   Register a TV Coil `Interceptor` clamping unbounded `Size.ORIGINAL` / oversized requests on `DeviceClass.TV` to `<= 960x540` (excluding requests carrying an explicit `PhotoViewerScreen` opt-out `Extras.Key`) and applying `/Images/` sizing uniformly.
        *   Attach a `CoilImageDiagnosticsListener` (`EventListener.Factory`) active when `loggingEnabled || BuildConfig.DEBUG` that logs `Timber.tag("Artwork").w(...)` on HTTP/decode failures after stripping query parameters and URI userinfo (`user:pass@`).
    *   In `DiagnosticsExport.writeCrashReport(...)`, append `CrashContextSnapshot.format()` before the stack trace.

##### 11. `app/unified/src/main/java/dev/spatialfin/unified/UnifiedMainActivity.kt` (Modify)

*   **Type / Scope:** Host Activity Context Updates (`:app:unified`)
*   **Proposed Changes:**
    *   Update `CrashContextSnapshot.updateContext(...)` whenever `xrSpaceMode` or `sessionMode` changes (zero new Gradle dependencies; frame budgets are verified out of process via `:baselineprofile` and Compose stability checks).

##### 12. `shell/beam/src/main/java/dev/spatialfin/beam/BeamSettingsScreen.kt` (Modify), `shell/tv/src/main/java/dev/spatialfin/tv/TvSettingsPreferences.kt` (Modify), & `settings/src/main/java/dev/jdtech/jellyfin/settings/presentation/settings/SettingsViewModel.kt` (Modify)

*   **Type / Scope:** Beam, TV, & XR Settings Cleanup
*   **Proposed Changes:**
    *   Remove the non-functional `Theme (System / Light / Dark)` selector and `"Theme"` category wording from `BeamSettingsScreen.kt` (category subtitle/keywords at lines `128–129`; theme block at lines `651–662`) and `TvSettingsPreferences.kt` (category subtitle at line `89`; `theme` state/listener/row at lines `984–987`, `997–999`, `1020–1028` — preserving active home/display prefs at `988–993` and `1000–1017`).
    *   Scope `SettingsViewModel.kt:138–152` `R.string.theme` exposure strictly to XR (omitting it on dark-only Beam/TV paths).

---

#### Phase 1: Unified Show / Season / Episode Detail Model (`SeriesSeasonBrowser`) & Navigation Backstack Fixes

##### 13. `modes/film/src/main/java/dev/jdtech/jellyfin/film/domain/SeriesSeasonBrowser.kt` (Create) & `modes/film/src/main/java/dev/jdtech/jellyfin/film/domain/DetailRelatedRows.kt` (Modify)

*   **Type / Scope:** Shared Headless Domain Controller (`:modes:film`)
*   **Proposed Changes:**
    *   In `DetailRelatedRows.kt`: retire the `SpatialFinEpisode` `getEpisodes` branch (`L38–50`) so `SeriesSeasonBrowser` is the sole episode fetcher on Episode detail.
    *   Define `@Immutable data class SeriesBrowserState(val seriesId: UUID? = null, val seasons: ImmutableList<SpatialFinSeason> = persistentListOf(), val selectedSeasonId: UUID? = null, val episodesBySeason: ImmutableMap<UUID, ImmutableList<SpatialFinEpisode>> = persistentMapOf(), val isLoadingSeasons: Boolean = false, val isLoadingEpisodes: Boolean = false, val episodesError: String? = null)` plus derived `val activeEpisodes: ImmutableList<SpatialFinEpisode>`.
    *   Define ViewModel-scoped `class SeriesSeasonBrowser(private val repository: JellyfinRepository, private val scope: CoroutineScope)`:
        *   Exposes `val state: StateFlow<SeriesBrowserState>`.
        *   `fun loadSeries(seriesId: UUID, preferredSeasonId: UUID? = null, fallbackNextUpSeasonId: UUID? = null, forceRefresh: Boolean = false)`: cancels in-flight `seriesJob` and `episodesJob`; if already loaded for `seriesId` and `!forceRefresh`, selects `preferredSeasonId ?: state.value.selectedSeasonId` from cache with zero network calls; otherwise loads online seasons (falling back to offline seasons), sorts via `sortedForInlineTabs()` (numbered `indexNumber > 0` ascending, `indexNumber == null` next, `indexNumber == 0` `"Specials"` sorted last), resolves initial season (`preferredSeasonId -> fallbackNextUpSeasonId -> first non-specials -> first`), and fetches its episodes with `fields = listOf(ItemFields.OVERVIEW)` and `limit = 200`.
        *   `fun selectSeason(seasonId: UUID, forceRefresh: Boolean = false)`: returns early when `!forceRefresh && state.value.selectedSeasonId == seasonId && (state.value.isLoadingEpisodes || state.value.episodesBySeason.containsKey(seasonId))`; serves immediately from `episodesBySeason[seasonId]` on cache hit; otherwise cancels prior `episodesJob`, tags request with monotonic `requestToken`, fetches `repository.getEpisodes(seriesId, seasonId, fields = listOf(ItemFields.OVERVIEW), limit = 200)` with offline fallback, and on failure sets `episodesError` + logs `Timber.tag("SeriesDetail").w(...)`.
        *   `fun retryActiveSeason()` and `fun invalidateSeason(seasonId: UUID? = null)` (non-null clears one season; `null` clears all cached seasons and reloads the active season when called by ViewModels observing `JellyfinRealtimeEvent` or download mutations).

##### 14. `modes/film/src/main/java/dev/jdtech/jellyfin/film/presentation/show/ShowState.kt` (Modify), `ShowAction.kt` (Modify), & `ShowViewModel.kt` (Modify)

*   **Type / Scope:** XR Show Presentation & State (`:modes:film`)
*   **Proposed Changes:**
    *   Embed `val seriesBrowser: SeriesBrowserState = SeriesBrowserState()`, `val bulkDownload: BulkDownloadState = BulkDownloadState()`, `val selectionMode: Boolean = false`, and `val selectedEpisodeIds: ImmutableSet<UUID> = persistentSetOf()` into `ShowState`.
    *   Add actions to `ShowAction`: `SelectSeason(seasonId: UUID)`, `RetrySeasonEpisodes`, `DownloadActiveSeason(unwatchedOnly: Boolean, settings: BulkDownloadSettings)`, `MarkActiveSeasonWatched`, `ToggleSelectionMode(enabled: Boolean)`, `ToggleEpisodeSelection(episodeId: UUID)`, `DownloadSelectedEpisodes(settings: BulkDownloadSettings)`, `ClearBulkDownloadResult`, `NavigateToEpisode(episodeId: UUID)`.
    *   Update `ShowViewModel` to cancel any prior `loadJob` before `loadShow(showId: UUID, initialSeasonId: UUID? = null)`, own a `SeriesSeasonBrowser` (passing `fallbackNextUpSeasonId = nextUp?.seasonId`), replace the `offlineSeasons.flatMap` loop with `repository.getDownloadedEpisodes(showId)`, inject `Downloader` for active-season and selected-episode bulk downloads, clear `selectedEpisodeIds` and `selectionMode` on season switch, and refresh the active season on `MarkActiveSeasonWatched` and `JellyfinRealtimeEvent`.

##### 15. `modes/film/src/main/java/dev/jdtech/jellyfin/film/presentation/episode/EpisodeState.kt` (Modify), `EpisodeAction.kt` (Modify), & `EpisodeViewModel.kt` (Modify)

*   **Type / Scope:** XR Episode Presentation & State (`:modes:film`)
*   **Proposed Changes:**
    *   Embed `val seriesBrowser: SeriesBrowserState = SeriesBrowserState()` into `EpisodeState`.
    *   Add `SelectSeason(seasonId: UUID)`, `RetrySeasonEpisodes`, and `NavigateToShow(showId: UUID)` to `EpisodeAction`.
    *   Update `EpisodeViewModel` to cancel prior `loadJob` before `loadEpisode(episodeId: UUID)`, reset `selectedSourceIndex = 0` and clear stale `error`/`videoMetadata`/`actors` synchronously only when `episodeId != state.value.episode?.id` (guarding `episode.sources.getOrNull(selectedSourceIndex)`), invoke `seriesBrowser.loadSeries(episode.seriesId, preferredSeasonId = episode.seasonId)` after emitting Episode hero state (reusing cached seasons/episodes on in-place sibling swaps within the same `seriesId`), and invalidate the active season strip on realtime playback/watched events.

##### 16. `modes/film/src/main/java/dev/jdtech/jellyfin/presentation/film/components/InlineSeasonEpisodeBrowser.kt` (Create), `modes/film/src/main/java/dev/jdtech/jellyfin/presentation/film/ShowScreen.kt` (Modify), & `modes/film/src/main/java/dev/jdtech/jellyfin/presentation/film/EpisodeScreen.kt` (Modify)

*   **Type / Scope:** Shared M3 Inline Season Browser (`:modes:film`, reused by XR & Beam) + XR Show/Episode UI
*   **Proposed Changes:**
    *   Create `InlineSeasonEpisodeBrowser` (`material3`, shared by XR and Beam) rendering:
        *   Horizontal season pill tabs (hidden when `seasons.size <= 1`) plus a trailing actions trigger gated by `showSeasonActions: Boolean` (`true` on Show, `false` on Episode) exposing `Download season`, `Download unwatched` (hidden when `0` unwatched or offline), `Mark season watched`, and XR-only `showMultiSelectAction: Boolean` (`"Select episodes"`).
        *   Horizontal `16:9` episode strip (`LazyRow`, keyed by `episode.id`) with initial auto-scroll to active/next-up episode, resetting scroll to index `0` on season tab switch, skeleton placeholders while loading, explicit error + `Retry` banner on `episodesError`, and checkbox overlays + `"Download selected (N)"` / `"Cancel"` bar when `selectionMode == true`.
    *   Update `ShowScreen(showId, initialSeasonId = null, ...)`: key `LaunchedEffect(showId, initialSeasonId)`, remove duplicate `Text(show.name)` at `L145` (delegating to `ItemHeader` / `MediaLogoOrTitle`), remove standalone `Downloaded • Episodes` and `Next up` rows superseded by `InlineSeasonEpisodeBrowser`, and reuse `DownloadOptionsDialog` inside single-level `SpatialDialog` (`125dp` pushback) for season and multi-select bulk downloads.
    *   Update `EpisodeScreen(episodeId, ...)`: introduce `var activeEpisodeId by rememberSaveable(episodeId) { mutableStateOf(episodeId) }`, update all 4 bindings (`L99` `LaunchedEffect(activeEpisodeId)`, `L108`/`L114` `DownloaderEvent`, `L172` `PlayRequest.LibraryItem(itemId = activeEpisodeId)`), scroll the detail screen back to index `0` on episode swap, key track chip state on `rememberSaveable(activeEpisodeId, state.selectedSourceIndex)`, replace the season link pill with a single-action `episode.seriesName` header link to Show detail, and replace `"More from this season"` with `InlineSeasonEpisodeBrowser(showSeasonActions = false)`.

##### 17. `modes/film/src/main/java/dev/jdtech/jellyfin/presentation/film/SeasonScreen.kt` (Modify) & `modes/film/src/main/java/dev/jdtech/jellyfin/film/presentation/season/SeasonViewModel.kt` (Modify)

*   **Type / Scope:** XR Compatibility Redirect (`:modes:film`)
*   **Proposed Changes:**
    *   Replace the full `SeasonScreen` UI with a redirect-only `SeasonRedirectScreen(seasonId: UUID, onResolvedShow: (showId: UUID, initialSeasonId: UUID) -> Unit, onBack: () -> Unit)` backed by `SeasonViewModel` (`repository.getSeason(seasonId).seriesId`, showing a loading spinner and Back fallback if resolution fails or `seriesId` is unavailable offline). Delete unused season-grid layout code.

##### 18. `app/unified/src/main/java/dev/spatialfin/NavigationRoot.kt` (Modify — Phase 1 Portion), `app/unified/src/main/java/dev/spatialfin/unified/UnifiedMainActivity.kt` (Modify — Phase 1 Portion), & `app/unified/proguard-rules.pro` (Modify)

*   **Type / Scope:** XR Navigation Graph & R8 Rules (`:app:unified`)
*   **Proposed Changes:**
    *   Extend `ShowRoute(val showId: String, val initialSeasonId: String? = null)` and remove `NavigationRoot.kt:1138–1142`'s redundant `EpisodeRoute` sibling re-navigation (swaps run in-place inside `EpisodeScreen`).
    *   Keep `SeasonRoute(val seasonId: String)` registered in `NavHost` and `OFFLINE_OR_LOCAL_CONTENT` policy, wiring it to `SeasonRedirectScreen` (`navController.navigate(ShowRoute(showId, initialSeasonId = route.seasonId)) { popUpTo<SeasonRoute> { inclusive = true } }`).
    *   Update `navigateToItem` (in `NavigationRoot.kt` and `UnifiedMainActivity.kt` voice dispatch) so `SpatialFinSeason` navigates directly to `ShowRoute(showId = item.seriesId.toString(), initialSeasonId = item.id.toString())` (falling back to `SeasonRoute` only if `seriesId` is absent).
    *   Add `-keep class dev.spatialfin.**NavEntry** { *; }` (and Kotlin serialization companion keep) to `app/unified/proguard-rules.pro` for persisted Beam/TV backstacks.
    *   Log route transitions via `Timber.tag("Nav").i(...)` and record allowlisted route class names in `CrashContextSnapshot`.

##### 19. `shell/beam/src/main/java/dev/spatialfin/beam/BeamJellyfinViewModels.kt` (Modify), `shell/beam/src/main/java/dev/spatialfin/beam/BeamJellyfinScreens.kt` (Modify — Phase 1 Portion), `shell/beam/src/main/java/dev/spatialfin/beam/BeamItemDetailScreen.kt` (Modify), & `shell/beam/src/main/java/dev/spatialfin/beam/BeamNavigationRoot.kt` (Modify — Phase 1 Portion)

*   **Type / Scope:** Phone/Beam Series Detail & Typed Backstack (`:shell:beam`)
*   **Proposed Changes:**
    *   Refactor `BeamShowViewModel` and `BeamItemDetailViewModel` to cancel prior `loadJob`, reset stale state synchronously when `load(id)` receives a new `id`, compose `SeriesSeasonBrowser` (passing `fallbackNextUpSeasonId = nextUp?.seasonId`), accept `initialSeasonId: UUID?`, support active-season bulk download (`Download season`, `Download unwatched`, `Mark season watched`) directly on `BeamShowViewModel`, and replace the `offlineSeasons.flatMap` loop with `repository.getDownloadedEpisodes(showId)`.
    *   Replace `BeamSeasonViewModel` full screen loading with `resolveShowId(seasonId: UUID)` for `BeamRoute.Season` redirect.
    *   Update `BeamShowScreen` (inside `BeamJellyfinScreens.kt` in Phase 1; extracted to `BeamShowScreen.kt` in Phase 2) and `BeamItemDetailScreen`:
        *   Reuse `:modes:film`'s M3 `InlineSeasonEpisodeBrowser` (`showSeasonActions = true` on Show, `false` on Episode; single-action `episode.seriesName` header link on Episode detail; in-place `activeEpisodeId` swap scrolling to index `0` and resetting `selectedSourceIndex`/track chips).
        *   Fix `BeamCastAndCrew` `LazyRow` to use composite keys `key = { "${it.id}_${it.role}_${it.type}" }`.
        *   Update `BeamDetailHeroCard` to use Foundation `MediaLogoOrTitle`.
    *   Replace `BeamNavigationRoot`'s scalar `*BackRoute` fields with a complete `@Serializable` sealed `BeamNavEntry` hierarchy (`Home`, `Search`, `Downloads`, `Local`, `Plugins`, `Settings`, `Library`, `Show`, `Detail`, `Person`, `SeasonRedirect`, `Collection`, `Servers`, `Users`, `AddServer`, `Login`, `MaDetail`, `AudioDetail`, `NetworkShare`, `Photo`, `Welcome`, `SetUpFromDevice`) persisted via `rememberSaveable(saver = listSaver(...))`.

##### 20. `shell/tv/src/main/java/dev/spatialfin/tv/TvJellyfinViewModels.kt` (Modify), `shell/tv/src/main/java/dev/spatialfin/tv/TvDetailScreens.kt` (Create from `TvNavigationRoot.kt` Split), & `shell/tv/src/main/java/dev/spatialfin/tv/TvNavigationRoot.kt` (Modify — Phase 1 Portion)

*   **Type / Scope:** Android TV Series Detail & Typed Backstack (`:shell:tv`)
*   **Proposed Changes:**
    *   In `TvJellyfinViewModels.kt (Modify)`: refactor `TvShowViewModel` and `TvItemDetailViewModel` to cancel prior `loadJob`, reset stale state when `load(id)` receives a new `id`, compose `SeriesSeasonBrowser` (preserving `fallbackNextUpSeasonId = nextUp?.seasonId`), accept `initialSeasonId: UUID?`, expose `episodesError` + `retryActiveSeason()`, and add `markActiveSeasonWatched()` on `TvShowViewModel`; reduce `TvSeasonViewModel` to `resolveShowId(seasonId: UUID)` for `TvRoute.Season` redirect.
    *   Create `TvDetailScreens.kt` extracting `TvShowScreen`, `TvItemDetailScreen`, `TvSeasonRedirectScreen`, `TvCastRow`, and `TvDetailHeroCard` from `TvNavigationRoot.kt`:
        *   Add inline D-pad season tabs + `16:9` episode strip to `TvItemDetailScreen` (when `item is SpatialFinEpisode`), with single-action `episode.seriesName` header link, in-place `activeEpisodeId` swap scrolling to index `0`, and `focusRestorer()` on both tabs and strip.
        *   Fix `TvCastRow` duplicate-credit crash using composite key `key = { "${it.id}_${it.role}_${it.type}" }`.
        *   Clean up `TvItemDetailScreen` / `TvShowScreen` actions: remove the empty `Download` `TvIconHeroButton` (`TvNavigationRoot.kt:2538`); keep existing hero buttons (`Play/Resume`, `Restart`, `Audio`, `Subtitles`, `Watched`, `Favorite`, `More actions`) and existing `TvVersionRow` (`L2570`); inside `TvOverflowSheet`, keep only wired actions (`syncplay`, `playback_options`, `trailer`, `go_to_series`, `cast`, `refresh` rewired to `viewModel.refreshMetadata()`) and remove `watchlist`, `go_to_season`, `edit_external_ids`, `share`, and `delete`.
        *   Render `TvShowScreen` and `TvItemDetailScreen` with a single-canvas `960x540` edge-to-edge backdrop (`rememberSizedImageRequest(HERO_BACKDROP)`) and shared Foundation `MediaLogoOrTitle` (replacing raw `tvBackdropArtwork` and `Text(item.name)`, reading `showLogo ?: logo` on episodes).
    *   In `TvNavigationRoot.kt`: replace scalar `selectedItemId` / `selectedShowId` / `selectedPersonId` / `selectedSeasonId` with a complete `@Serializable` sealed `TvNavEntry` stack (`Home`, `Search`, `Libraries`, `Music`, `Sources`, `Settings`, `Downloads`, `Local`, `Library`, `Collection`, `Show`, `Detail`, `Person`, `SeasonRedirect`, `MaDetail`, `AudioDetail`, `NetworkShare`, `AddShare`, `Photo`, setup/auth) persisted via `rememberSaveable(saver = listSaver(...))`.

---

#### Phase 2: Merged `Up Next` Feed, `HomeRowPreferences` Migration, Semantic Cards, & Edge-to-Edge Heroes

##### 21. `settings/src/main/java/dev/jdtech/jellyfin/settings/domain/HomeRowPreferences.kt` (Modify), `settings/src/main/res/values/strings.xml` (Modify), & `core/src/main/res/values/strings.xml` (Modify)

*   **Type / Scope:** Settings — Canonical `Up Next` Row ID & One-Shot Migration
*   **Proposed Changes:**
    *   Add `HomeRowIds.UP_NEXT = "up_next"` (retaining `LEGACY_CONTINUE_WATCHING = "continue"` and `LEGACY_NEXT_UP = "next_up"` strictly for migration).
    *   Run an idempotent one-shot migration on initialization/read when legacy keys exist:
        *   Insert `"up_next"` at `listOf(order.indexOf("continue"), order.indexOf("next_up")).filter { it >= 0 }.minOrNull()` if non-null and `"up_next"` is absent; strip `"continue"` and `"next_up"` from `order`.
        *   Compute `continueOff = !homeContinueWatching || "continue" in hidden` and `nextUpOff = !homeNextUp || "next_up" in hidden`; add `"up_next"` to `hidden` if `"up_next" in hidden || (continueOff && nextUpOff)`, strip `"continue"` and `"next_up"` from `hidden` and `restorableHiddenRows()`, persist migrated JSON once, and log one `Timber.tag("HomeRowMigration").i(...)` summary.
    *   In `setVisible(HomeRowIds.UP_NEXT, visible)`: update `"up_next"` in JSON `hidden` and dual-write `visible` to `home_continue_watching` and `home_next_up` behind a re-entrancy guard (and map incoming legacy key changes in `listener` to `UP_NEXT`).
    *   Update `homeRowFallbackTitle(HomeRowIds.UP_NEXT)` (`HomeRowPreferences.kt:317`) to `"Up Next"`, and add `home_up_next` (`"Display Up Next"`) in `settings/src/main/res/values/strings.xml` and `up_next` (`"Up Next"`) in `core/src/main/res/values/strings.xml`.

##### 22. `settings/src/main/java/dev/jdtech/jellyfin/settings/presentation/settings/SettingsViewModel.kt` (Modify), `plugins/src/main/java/dev/jdtech/jellyfin/plugins/ui/PluginSettingsScreen.kt` (Modify), `shell/beam/src/main/java/dev/spatialfin/beam/BeamSettingsScreen.kt` (Modify), & `shell/tv/src/main/java/dev/spatialfin/tv/TvSettingsPreferences.kt` (Modify)

*   **Type / Scope:** Settings UI Surfaces (4 Surfaces)
*   **Proposed Changes:**
    *   Inject/pass `HomeRowPreferences` into `SettingsViewModel`, `BeamSettingsScreen`, and `TvSettingsPreferences` (and update `PluginSettingsViewModel` inside `PluginSettingsScreen.kt:96–108, 185–196` from `"continue"`/`"nextUp"` to `"up_next"`).
    *   Replace the two separate `Continue Watching` and `Next Up` switches with one `Display Up Next` toggle wired through `HomeRowPreferences.setVisible(HomeRowIds.UP_NEXT, enabled)`.

##### 23. `modes/film/src/main/java/dev/jdtech/jellyfin/film/presentation/home/UpNextMerger.kt` (Create), `HomeState.kt` (Modify), & `HomeViewModel.kt` (Modify)

*   **Type / Scope:** Shared Home Feed Projection (`:modes:film`)
*   **Proposed Changes:**
    *   Create `UpNextMerger.kt` containing pure functions:
        *   `fun mergeUpNextItems(resumeItems: List<SpatialFinItem>, nextUpEpisodes: List<SpatialFinEpisode>): List<SpatialFinItem>` — emits `resumeItems` first, then appends `nextUpEpisodes` whose `id` is not in `resumeIds`, whose non-null `seriesId` is not already represented by an in-progress `SpatialFinEpisode` in `resumeItems`, and deduplicates duplicate series inside `nextUpEpisodes`.
        *   `fun HomeState.deduplicatedForDisplay(): HomeState` — applies `deduplicateMovieVersions()` and cross-row deduplication across `upNextSection -> suggestionsSection -> views (Latest) -> offlineLibrarySections`, pruning empty rows.
    *   Update `HomeState` to replace `resumeSection` and `nextUpSection` with `val upNextSection: HomeItem.Section? = null` (`HomeRowIds.UP_NEXT`, `UiText.StringResource(CoreR.string.up_next)`), invoking `deduplicatedForDisplay()` inside `arrangedBy(layout)` after filtering hidden rows.
    *   Update `HomeViewModel` (`L101–128`, `L312–520`) to remove legacy `uuidContinueWatching`/`uuidNextUp`/`uiText*` fields and legacy boolean listeners (observing `homeRowPreferences.layout`), execute `getResumeItems()`, `getNextUp()`, and (online + visible) `getSuggestions()` concurrently inside `supervisorScope` with per-branch `runCatching`, and log timings via `Timber.tag("HomeFeed").i(...)`.

##### 24. `modes/film/src/main/java/dev/jdtech/jellyfin/presentation/film/HomeScreen.kt` (Modify), `components/HomeCarouselItem.kt` (Modify), `components/HomeSection.kt` (Modify), & `components/HomeSkeleton.kt` (Modify)

*   **Type / Scope:** XR Home Screen & Semantic Cards (`:modes:film`)
*   **Proposed Changes:**
    *   Replace the two `FilmHomeRow(CONTINUE_WATCHING)` / `FilmHomeRow(NEXT_UP)` blocks in `HomeScreen.kt` with one `FilmHomeRow(HomeRowIds.UP_NEXT)` using `Direction.HORIZONTAL` (`16:9`) and remove Composable-level `filteredForUniqueHomeItems()`.
    *   Update `HomeCarouselItem` to use `MediaLogoOrTitle`, `rememberSizedImageRequest(CAROUSEL_CARD)` (`960px`), and collapse its empty `24dp` ratings `Box` (`L79–88`).
    *   Map card `Direction` in `HomeSection.kt` by row/item/collection kind (`HORIZONTAL` for `Up Next`/episodes/network videos/video plugins, `VERTICAL` for movies/shows/collections/video `Latest`, `SQUARE` for Music Assistant & audio/books `Latest`), and update `HomeSkeleton.kt` card proportions to match.

##### 25. `shell/beam/src/main/java/dev/spatialfin/beam/BeamHomeScreen.kt` (Create), `BeamShowScreen.kt` (Create), `BeamLibraryScreens.kt` (Create), `BeamCards.kt` (Create), `BeamJellyfinScreens.kt` (Delete), & `BeamNavigationRoot.kt` (Modify — Phase 2 Portion)

*   **Type / Scope:** Phone/Beam Edge-to-Edge Heroes, Landscape `Up Next`, & Lazy Library Grid (`:shell:beam`)
*   **Proposed Changes:**
    *   Split `BeamJellyfinScreens.kt` (1,889 LOC) into `BeamHomeScreen.kt`, `BeamShowScreen.kt`, `BeamLibraryScreens.kt`, and `BeamCards.kt`, then delete `BeamJellyfinScreens.kt` (updating `BeamHomeScreen`'s `featuredItem` fallback at `L217` from `resumeSection`/`nextUpSection` to `upNextSection` and removing duplicate Composable `.deduplicateMovieVersions()` calls).
    *   Create `BeamLandscapeCard` (`16:9`, `248.dp` Compact with right-edge peek / `288.dp` `Medium`/`Expanded`, bottom scrim progress bar + remaining time when `playbackPositionTicks > 0 && runtimeTicks > 0` or `S#E#` badge when unstarted, `ImageSlotSize.CARD_LANDSCAPE`) for `Up Next` and episode strips; enforce `2:3` portrait for Movies/Shows/video `Latest` and `1:1` square for Music/Audio/MA rows.
    *   Replace `BeamPosterGrid`'s non-lazy `items.chunked(5)` `Column` with a `LazyVerticalGrid(columns = GridCells.Adaptive(if (isCompact) 116.dp else 144.dp))` keyed by `item.id` (matching `1:1` / `16:9` / `2:3` per `CollectionType`).
    *   In `BeamNavigationRoot.kt`:
        *   Remove the root `80dp` `CinematicBackdrop` blur across Beam routes (`CinematicBackdrop.kt` remains in `:core`), set `Scaffold(contentWindowInsets = WindowInsets(0))`, apply top/horizontal safe-area insets to `BeamSidebar` and non-hero screens, and pass `innerPadding.calculateBottomPadding()` to hero routes so heroes bleed to `y = 0` without scrolling behind bottom nav/mini-players.
        *   Keep `BeamBottomNavigationRow` fixed at `5` non-scrolling tabs (`primaryTabs`: `Home`, `Search`, `Downloads`, `Sources`, `Settings`; preserving `standaloneTabs`/`offlineBrowseTabs`), removing `.horizontalScroll(...)` and placing `Profile/Server` + `Cast` in a top-right overlay on `Home` (clearing `BeamVoiceFeedbackOverlay`, with `Server`/`Cast` also reachable in `Settings`/`Sources` when off-Home).

##### 26. `shell/tv/src/main/java/dev/spatialfin/tv/TvHomeScreen.kt` (Create), `TvCards.kt` (Create), & `TvDimens.kt` (Create)

*   **Type / Scope:** Android TV Single-Canvas Home Hero & Card Fixes (`:shell:tv`)
*   **Proposed Changes:**
    *   Create `TvDimens.kt` extracting TV spacing/sizing/focus constants (`TV_FOCUS_SCALE = 1.06f`, `2.dp` focus border width; keeping color tokens in `TvTheme.kt`), stripping `.shadow(TV_FOCUS_GLOW)` from `Modifier.tvFocus` and removing `tvCardGlow()` (`CardDefaults.glow`) from all 6 TV `Card` composables (`TvActionTile`, `TvMediaCard`, `TvLibraryCard`, `TvEpisodeCard`, `TvEpisodeHighlightCard`, `TvVersionCard`).
    *   Create `TvCards.kt` extracting `TvMediaCard` and `TvEpisodeCard` and creating `TvLandscapeCard` (reusing `:core:ui`'s Foundation `MediaLogoOrTitle` instead of duplicating `TvMediaLogoOrTitle`):
        *   Use `rememberSizedImageRequest` (`960x540` backdrop, `480px` cards, `600px` logo, `crossfade(false)`, resolving local `images/*` URIs).
        *   Disable duplicate inline text in `TvEpisodeStillOverlay(..., showInlineDetails = false)` inside `TvEpisodeCard`.
        *   Enforce `16:9` for `Up Next` & episodes, `2:3` for movies/shows/video `Latest`, and `1:1` for music/MA cards.
    *   Create `TvHomeScreen.kt` extracting `TvHomeScreen` and `TvHomeHero`:
        *   Render a single edge-to-edge `960x540` backdrop canvas with directional gradient scrim into `#06111B` (zero blur).
        *   Remove the per-slide `hiltViewModel<TvItemDetailViewModel>()` + `load(item.id)` call and secondary mutation buttons (`Favorite`, `Mark watched`, `More actions`, `L2776–2782`), keeping `Play/Resume` + `More Info` driven directly by `HomeState` items, disable 5-second automatic rotation (manual D-pad stepping only), and fix CTA copy (`"Resume"` / `"Play"` for movies, `"Resume"` / `"Play S#E#"` for episodes).
        *   Update `featuredItems` (`TvNavigationRoot.kt:1403`) and shelf list from `resumeSection`/`nextUpSection` to `upNextSection` (`TvHomeRow(HomeRowIds.UP_NEXT)`).

---

#### Phase 3: Android TV Z-Overlay Left Rail, Unified TV `BACK` Stack, & XR Spatial Rail Alignment

##### 27. `shell/tv/src/main/java/dev/spatialfin/tv/TvNavigationRail.kt` (Create) & `shell/tv/src/main/java/dev/spatialfin/tv/TvTopBar.kt` (Delete)

*   **Type / Scope:** Android TV Navigation Rail (`:shell:tv`)
*   **Proposed Changes:**
    *   Create `TvNavigationRail` with a fixed `68dp` collapsed gutter and a Z-layered `232dp` overlay panel animated via `graphicsLayer` (`translationX`/`alpha`, `tween(120)`) over a dark translucent scrim when any rail item holds focus (zero content layout pass).
    *   Fit all `<= 8` `44dp` focusable rows within `424dp <= 492dp` safe TV height: 6 primary destinations (`Home`, `Search`, `Libraries`, `Music`, `Sources`, `Settings`, adapting cleanly to `Downloads`/`Local`/`Sources`/`Settings` in offline/standalone modes), divider, and 2 pinned footer utilities (`Theater Audio`, `Profile/Sign-In`).
    *   Enforce click-to-navigate (`DPAD_CENTER` only; clicking the already-active route collapses the rail back to content; `DPAD_UP`/`DPAD_DOWN` clamp at rail ends), wire `DPAD_RIGHT` back to the content pane's `focusRestorer()`, and trigger `onDestinationActivated` initial focus handoff when switching routes.
    *   Add `requestFocusLogged(requester: FocusRequester, targetName: String, route: String)` replacing silent `runCatching { requestFocus() }` calls with `Timber.tag("TvFocus").w(...)` on failure and `.d(...)` on transitions.
    *   Delete `TvTopBar.kt` once `TvNavigationRoot.kt` switches to `TvNavigationRail`.

##### 28. `shell/tv/src/main/java/dev/spatialfin/tv/TvNavigationRoot.kt` (Modify — Phase 3 Final)

*   **Type / Scope:** Android TV Root Shell & Unified `BACK` Precedence (`:shell:tv`)
*   **Proposed Changes:**
    *   Mount `TvNavigationRail` on top-level browse routes (`Home`, `Libraries`, `Music`, `Sources`, plus offline/standalone `Downloads`/`Local`) and auto-hide it on all secondary/two-pane routes (`Search`, `Settings`, `Detail`, `Show`, `Person`, `Library` collection grid, `Collection`, `MaDetail`, `AudioDetail`, `NetworkShare`, `AddShare`, `Photo`, `SeasonRedirect`, setup/auth).
    *   Suppress root `TvAmbientBackground` (`L920`) on hero routes (`TvHomeScreen`, `TvShowScreen`, `TvItemDetailScreen`) while retaining it on non-hero browse screens.
    *   Remove `TvTopBar` and `64dp` hardcoded top padding on browse/grid screens (`TvHomeScreen`, `TvLibraryScreen`, etc.; preserving `24dp` detail padding), remove `LaunchedEffect(currentRoute) { delay(50); contentFocusRequester.requestFocus() }`, attach `focusGroup().focusRestorer()` to the content pane, and wire initial content `FocusRequester` handoff on route activation.
    *   Constrain `RemoteControlMiniPlayerHost`, `MaMiniPlayer`, and `JellyfinAudioMiniPlayer` inside the content pane bounds.
    *   Implement the 6-level `TvBackPrecedence` decision helper + `BackHandler`: (1) dismiss active modal dialog (`TvOverflowSheet`, `TvTheaterAudioDialog`, `TvUserSwitcherDialog`) -> (2) exit `HomeRowArrangeState` -> (3) scroll `TvLibraryScreen` grid to index `0` and focus item `0` when `firstVisibleItemIndex > 0` -> (4) pop secondary/two-pane `TvNavEntry` -> (5) focus left rail from top-level browse content -> (6) if focus is in left rail on non-Home route, switch to `Home` and focus content; if on `Home`, allow system exit.

##### 29. `app/unified/src/main/java/dev/spatialfin/NavigationRoot.kt` (Modify — Phase 3), `app/unified/src/main/java/dev/spatialfin/NavigationRailVisibility.kt` (Modify), `app/unified/src/main/java/dev/spatialfin/unified/UnifiedMainActivity.kt` (Modify — Phase 3), `modes/film/src/main/java/dev/jdtech/jellyfin/presentation/film/HomeScreen.kt` (Modify — Phase 3), & `modes/film/src/main/java/dev/jdtech/jellyfin/presentation/film/components/HomeHeader.kt` (Delete)

*   **Type / Scope:** Android XR Left Rail Orbiter & Single-Orbiter Rule (`:app:unified`, `:modes:film`)
*   **Proposed Changes:**
    *   In `NavigationRoot.kt`:
        *   Move Full Space's `NavigationRail` `Orbiter` from `OrbiterPosition.CenterEnd(offset = DpVolumeOffset(x = 24.dp))` to `OrbiterPosition.CenterStart(offset = DpVolumeOffset(x = 20.dp))`.
        *   Add `settingsTab` to authenticated `xrNavigationItems`, move utility triggers (`Cast`, Profile/`ServerSelectionBottomSheet`, `Settings`) outside `if (xrSpaceMode != null)` so non-XR fallback stays functional, wrap XR `NavigationRail` items in `verticalScroll(rememberScrollState())`, and render `MaMiniPlayer` inside `NavigationRoot`'s existing `BottomEnd` overlay stack (matching Home Space, `FCastMiniController`, and `JellyfinAudioMiniPlayer`).
        *   Log XR orbiter mount/position transitions via `Timber.tag("XrSurface").d(...)`.
    *   In `NavigationRailVisibility.kt`: keep the rail visible during Full Space Search so navigating to Search never strands the user without navigation.
    *   In `UnifiedMainActivity.kt`: remove the `BottomCenter` `MaMiniPlayer` `Orbiter` block (`L1853–1872`), guaranteeing `<= 1` active `Orbiter` in Full Space both idle and during playback.
    *   In `HomeScreen.kt`: reset `contentPaddingTop` (`L210`) from `safePadding.top + 88.dp` to `safePadding.top + spacings.small`, add an inline error/loading status banner (`ErrorDialog` + `Retry`) above shelves, remove the `HomeHeader` call site, and delete `HomeHeader.kt`.

---

#### Tests, CI, & Documentation

##### 30. Unit & Robolectric Compose Tests

*   `data/src/test/java/dev/jdtech/jellyfin/models/SpatialFinImagesTest.kt` (Create): verifies `showLogo`/`showBackdrop`/`showPrimary` tag and null-ID guards, `withRemoteFallback` no-untagged-URL fix, `resolveLocalOrRemote`, and `withJellyfinImageSize` `/Images/` path guard.
*   `data/src/test/java/dev/jdtech/jellyfin/database/ServerDatabaseDaoBatchSourcesTest.kt` (Create) & `data/src/test/java/dev/jdtech/jellyfin/repository/JellyfinRepositoryOfflineImplTest.kt` (Modify): verifies `getSourcesGroupedByItemIds`, `getMediaStreamsGroupedBySourceIds`, `getUserDataByItemIdsGrouped`, and `getTrickplayInfoGroupedBySourceIds` chunking (`>500` items + empty inputs), and single-query `getDownloadedEpisodes(showId)`.
*   `core/src/test/java/dev/spatialfin/unified/DeviceClassCapabilitiesTest.kt` (Modify) & `core/src/test/java/dev/jdtech/jellyfin/core/diagnostics/CrashContextSnapshotTest.kt` (Create): verifies form-factor cache budgets, 20-entry FIFO route-name eviction, thread safety, and URL query/userinfo redaction in `CoilImageDiagnosticsListener`.
*   `core/ui/src/test/java/dev/jdtech/jellyfin/presentation/film/components/MediaLogoOrTitleTest.kt` (Create): Robolectric Compose test verifying text fallback on `null` logo URI and on Coil error via `SingletonImageLoader.setSafe` + a failing `Fetcher`.
*   `settings/src/test/java/dev/jdtech/jellyfin/settings/domain/HomeRowLayoutTest.kt` (Modify), `settings/src/test/java/dev/jdtech/jellyfin/settings/domain/HomeRowPreferencesTest.kt` (Modify), & `settings/src/test/java/dev/jdtech/jellyfin/settings/presentation/settings/SettingsViewModelTest.kt` (Modify): covers all `HomeRowIds.UP_NEXT` migration matrix cases (`continue`-only, `next_up`-only, missing-key non-negative index, split hidden flags, one-shot persistence without snap-back, `restorableHiddenRows` cleanup, guarded dual boolean write-through, `homeRowFallbackTitle`, and single `Display Up Next` toggle).
*   `modes/film/src/test/java/dev/jdtech/jellyfin/film/domain/SeriesSeasonBrowserTest.kt` (Create): covers numbered/`null`/Specials sorting, `initialSeasonId -> nextUp?.seasonId -> first` priority, single-season tab hiding, cache hit = `0` network calls, rapid switch cancellation + monotonic token guard, `ItemFields.OVERVIEW` request, explicit `episodesError` + retry, and offline fallback.
*   `modes/film/src/test/java/dev/jdtech/jellyfin/film/presentation/home/UpNextMergeTest.kt` (Create), `HomeViewModelTest.kt` (Modify), `HomeStateArrangeTest.kt` (Modify), & `HomeStateCacheTest.kt` (Modify): covers series-level & intra-`nextUp` deduplication, `seriesId == null` safety, reactive `arrangedBy(layout)` cross-row + movie-version deduplication (`Up Next -> Suggestions -> Latest -> Offline`), and `supervisorScope` partial-failure isolation.
*   `modes/film/src/test/java/dev/jdtech/jellyfin/film/presentation/show/ShowViewModelTest.kt` (Create), `modes/film/src/test/java/dev/jdtech/jellyfin/film/presentation/episode/EpisodeViewModelTest.kt` (Create), `modes/film/src/test/java/dev/jdtech/jellyfin/presentation/film/EpisodeScreenTest.kt` (Modify), & `modes/film/src/test/java/dev/jdtech/jellyfin/film/presentation/season/SeasonViewModelTest.kt` (Modify): covers `initialSeasonId`, migrated bulk-download assertions from `SeasonViewModelTest`, XR `"Select episodes"` multi-select clearing on season change, in-place `activeEpisodeId` swap resetting source/track state and scrolling to top, and Season redirect resolution.
*   `shell/beam/build.gradle.kts` (Modify) & `shell/tv/build.gradle.kts` (Modify): add `testImplementation(libs.kotlinx.coroutines.test)` and `testImplementation(libs.mockk)` for pure JVM ViewModel, backstack, and `BACK`-precedence unit tests.
*   `shell/beam/src/test/java/dev/spatialfin/beam/BeamNavigationPolicyTest.kt` (Modify), `shell/beam/src/test/java/dev/spatialfin/beam/BeamBackstackTest.kt` (Create), & `shell/beam/src/test/java/dev/spatialfin/beam/BeamShowViewModelTest.kt` (Create): covers `@Serializable` `BeamNavEntry` `listSaver` multi-hop pop, `BeamRoute.Season` redirect, 5-tab compact bar invariant across `SessionMode`s, and `BeamShowViewModel` `SeriesSeasonBrowser` wiring.
*   `shell/tv/src/test/java/dev/spatialfin/tv/TvNavigationPolicyTest.kt` (Modify), `shell/tv/src/test/java/dev/spatialfin/tv/TvBackPrecedenceTest.kt` (Create), & `shell/tv/src/test/java/dev/spatialfin/tv/TvShowViewModelTest.kt` (Create): covers all 6 TV `BACK` precedence levels (including Level 1 modal vs Level 6 rail reachability), canonical rail auto-hide routes, typed `TvNavEntry` multi-hop pop, `TvRoute.Season` redirect, and `TvShowViewModel` `episodesError`.
*   `app/unified/src/test/java/dev/spatialfin/unified/NavigationRailVisibilityTest.kt` (Modify), `app/unified/src/test/java/dev/spatialfin/XrNavigationPolicyTest.kt` (Modify), & `app/unified/src/test/java/dev/spatialfin/unified/TvOverflowSheetTest.kt` (Modify): updates assertions for consolidated XR rail items + Search visibility, `SeasonRoute` redirect policy, and exact wired `TvOverflowSheet` actions.

##### 31. `.github/workflows/ci.yml` (Modify)

*   **Type / Scope:** CI Pipeline
*   **Proposed Changes:**
    *   Add `:core:ui:testDebugUnitTest`, `:shell:beam:testDebugUnitTest`, and `:shell:tv:testDebugUnitTest` to the `Run debug unit tests` job so new UI/shell unit tests gate every PR. *(Note: `:core:ui` does not apply `compose.stability.analyzer`, so Compose stability checks remain on existing configured modules.)*

##### 32. `DESIGN.md` (Modify) & `GEMINI.md` (Modify)

*   **Type / Scope:** Canonical Architecture & Design Documentation
*   **Proposed Changes:**
    *   Update `DESIGN.md` (both YAML frontmatter and body) to sync `1400x824dp` XR panel dimensions, dark-only `BeamTheme`/`TvTheme` (`UnifiedApplication.applyNightMode()`), `rememberTvShelfListState` -> `rememberTvShelfCacheWindow`, `1.06f` focus scale, `CenterEnd` -> `CenterStart` XR orbiter, unified TV Z-overlay left rail, semantic card contract, `MediaLogoOrTitle`, and `Up Next` merge.
    *   Update `GEMINI.md` to list `SeriesSeasonBrowser`, `UpNextMerger`, `HomeRowIds.UP_NEXT`, `SeasonRoute` compatibility redirects, `CrashContextSnapshot`, and the decomposed TV/Beam screen files under Repository Navigation / Entry Points.

### Verification Plan

*   **Compilation & Variant Assembly:**
    *   `./gradlew :app:unified:assembleLibreDebug :app:unified:assembleTvDebug`
    *   `bash .github/scripts/build-release-bundles.sh` (verifies R8/ProGuard shrinking on both `libre` and `tv` release bundles; verify `@Serializable` `ShowRoute`/`BeamNavEntry`/`TvNavEntry` process-death restoration via debug/staging smoke tests).
*   **Unit & Robolectric Compose Tests:**
    *   `./gradlew :data:testDebugUnitTest :settings:testDebugUnitTest :core:testLibreDebugUnitTest :core:ui:testDebugUnitTest :modes:film:testDebugUnitTest :plugins:testLibreDebugUnitTest :shell:beam:testDebugUnitTest :shell:tv:testDebugUnitTest :app:unified:testLibreDebugUnitTest :app:unified:testTvDebugUnitTest`
    *   Verify `core/src/test/java/dev/jdtech/jellyfin/session/ArchitectureGuardsTest.kt` (`:core:testLibreDebugUnitTest`) passes (no new `:xrplayer` preference leakage, no cross-toolkit imports between `:shell:tv` and `:shell:beam`).
*   **Static Analysis, Formatting, Deprecations, & Compose Stability:**
    *   `./gradlew ktfmtCheck` (or `./gradlew ktfmtFormat` prior to commit)
    *   `./gradlew :app:unified:lintLibreDebug` (zero new lint errors against `lint-baseline.xml`)
    *   `bash .github/scripts/check-deprecations.sh` (zero new deprecated API kinds)
    *   Run `./gradlew stabilityDump`, inspect `git diff` across committed `*-stability.txt` files to verify `SeriesBrowserState` and `HomeState` are `@Immutable`/stable with zero unintended unskippable composables on hero/shelf/rail UI, commit intentional baseline updates, and confirm `:app:unified:libreDebugStabilityCheck :app:unified:tvDebugStabilityCheck :core:libreDebugStabilityCheck :modes:film:debugStabilityCheck` pass.
*   **Branch-Matrix Test Coverage Checklist:**
    *   Explicit unit-test branch assertions covering every branch of `UpNextMerger` (`mergeUpNextItems`, `deduplicatedForDisplay`), `HomeRowPreferences` migration matrix, `SeriesSeasonBrowser` state/caching/cancellation/sorting transitions, `SpatialFinImages` tag/null-ID/sizing builders, `TvBackPrecedence` 6-level stack, and `CrashContextSnapshot` / Coil URL redaction.
*   **On-Device Verification:**
    *   **Android TV (Chromecast with Google TV / Mali-G31 / 1080p):** Verify `0` idle Home carousel HTTP requests over 60 seconds via Jellyfin server access logs / OkHttp debug logs, `<= 960x540` TV Coil `Interceptor` clamping, smooth `tween(120)` left-rail expand/collapse (`adb shell dumpsys gfxinfo` / `:baselineprofile` `FrameTimingMetric`), all `<= 8` rail items inside `492dp` overscan, auto-hidden rail on secondary/two-pane routes, `BACK` grid-to-top + Level 6 rail behavior + `focusRestorer()`, and single-action season switching from both Show and Episode detail.
    *   **Phone / Beam (`Compact` `<600dp`, `Medium` `600–839dp`, `Expanded` `>=840dp`):** Verify edge-to-edge hero art behind transparent status bar with `BeamVoiceFeedbackOverlay` clearance, fixed non-scrolling 5-tab compact bottom bar across all `SessionMode`s, `16:9` `Up Next` horizontal row, lazy adaptive library grid, ClearLogo fallback on missing-logo shows, and multi-hop detail backstack (`Ep1 -> Person -> Ep2 -> Back -> Back`).
    *   **Android XR (Galaxy XR Home Space + Full Space):** Verify `NavigationRail` orbiter anchored at `CenterStart` (`20dp`), `<= 1` active orbiter on browsing surfaces both idle and during MA playback (`SpatialPlayerScreen`'s 3-orbiter player exception preserved), `HomeHeader` retired with inline error/retry and rail server/settings triggers intact, scrollable rail at `0.5x` panel scale, inline Show/Episode season switcher + `"Select episodes"` multi-select downloads, and single-level `SpatialDialog` (`125dp` pushback).

--------------------------------------------------------------------------------

<!-- Provenance: Indicates initial structural drafting via EGM. -->

*Drafted with EGM*
