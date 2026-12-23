# Clean-Room Provenance — SpatialFin Plugin Runtime

SpatialFin is licensed under the **GNU General Public License v3.0 (GPLv3)**.

## Clean-Room Boundary

1. **Strictly Prohibited Sources:** No source code, JavaScript polyfills, bridge implementations, manifest parsers, subtitle converters, or committed test fixtures in `:plugins:contract`, `:plugins:runtime`, `:plugins:ui`, `:player:core`, `:player:local`, `:core`, `:setup`, or `:shell:tv` may be copied, translated, or adapted from repositories licensed under the **FUTO Source First License (SFL)** (including `Grayjay.Engine`, `grayjay-android`, `Grayjay.Desktop`, and official FUTO SFL plugins).
2. **Permitted Reference Inputs:**
   - Public Grayjay plugin developer documentation describing the externally observable `source.js` and `manifest.json` contract.
   - Permissively licensed TypeScript interface declarations (`@types/grayjay-source`, MIT-licensed on DefinitelyTyped / npm) strictly for public type/method signatures.
   - Standard W3C / WHATWG / DASH-IF / HLS / RFC 6265 / JSON3 specifications.
3. **In-Tree CI Conformance Fixtures:**
   - All test scripts and HTTP fixtures committed under `plugins/runtime/src/test/resources/conformance/` are 100% author-written clean-room GPLv3 synthetic plugins exercising capability profiles (federated HLS + LAN opt-in, stateful JSON-RPC + `Pager` + `saveState()`, live HLS + `RequestModifier`, adaptive `UnMux` synthetic DASH + `JSON3` + `PlaybackTracker` + `allowEval`, audio-only playlists/filters, and public Widevine DRM).
   - Unmodified third-party Grayjay plugins are tested strictly out-of-tree on test hardware via URL/QR install and are never committed to git or read for implementation.
4. **Google Play Compliance Invariants:**
   - Zero bundled plugins and zero built-in plugin directory.
   - `canDownload = false` enforced across all plugin models, UI, and players.
   - Foreground-only playback across all universal video and audio players.
   - No `grayjay://` `<intent-filter>` claimed in `AndroidManifest.xml`.
