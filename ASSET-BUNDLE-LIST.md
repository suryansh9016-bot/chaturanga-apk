# Chaturanga v28.59 — APK asset bundle list

What the GitHub Actions workflow copies from the chaturanga web repo
(at the v28.59 release ref) into `app/src/main/assets/web/`, and what
stays out. Verified against the live v28.57 repo tree (commit
df54a2d2) and `sw.js` (cache `chaturanga-v28-57`).

## Bundle (copy verbatim)

| Web path | Why |
|---|---|
| `index.html` (2,493,087 B at v28.57) | The whole app — single file |
| `sw.js` | Ships for completeness; registration under the asset-loader origin is best-effort (see note) |
| `manifest.json` | PWA manifest (theme icons) |
| `icon-192.png`, `icon-512.png`, `icon-maskable-512.png`, `apple-touch-icon.png`, `favicon.png` | Icons / favicon |
| `assets/manifest-*.json` (17 theme manifests) | Theme packs |
| `assets/pieces/*.svg` (12, default set) | Pieces |
| `assets/pieces-modern/*.svg` (12) | Pieces |
| `assets/pieces-simple/*.svg` (12) | Pieces |
| `assets/pieces-pixel/*.png` (12) | Pieces |
| `assets/pieces-jungle/*.svg` (12) | Pieces |
| `assets/pieces-space/*.svg` (12) | Pieces |
| `assets/sounds/*.mp3`, `*.ogg` (35 files) | chesscom / lichess / nature / grass packs |
| `audio/leaves-of-chaturanga.mp3` | Green Wind theme track |
| **Vendored Stockfish** (new in v28.59 — web agent's job) | `stockfish.js` + `stockfish.wasm` (+ any `.worker.js`), wherever the web agent puts them — the bundle step copies the whole tree verbatim, so the directory name does not matter. REQUIRED: loaded by a **relative** URL from `index.html` (no CDN URL). |

## Do NOT bundle

| File | Why |
|---|---|
| `firebase-messaging-sw.js` | Web FCM does not work inside a WebView. The bundled page must skip FCM registration when `window.ChaturangaNative` exists; shipping the file would only invite a failed registration. |
| `version.json` | Fetched **live** by the updater from `https://suryansh9016-bot.github.io/chaturanga/version.json`. A bundled copy would go stale and could never announce an update. |
| `README.md` | Not part of the app. |
| `assets/pieces-twelve/*` | Not in the web repo — standalone preview only (`~/workspace/chaturanga-preview-v28bi2-single.html`). Do not add until the web agent vendors it. |

## Notes

- **No external assets were found in the v28.57 repo** (code search:
  0 hits for `jsdelivr`, `unpkg`, `esm.sh`, `googleapis`,
  `nmrugg`). The only network dependency that matters for offline
  play is Stockfish, which v28.57 loads from a CDN (see `sw.js`:
  "Stockfish JS from the CDN is runtime-cached"). The v28.59 web
  build must vendor it — the workflow **fails the build** if
  `index.html`/`sw.js` still contain an `http(s)://…stockfish` URL.
- **Assumption / fallback:** the design consumes whatever layout the
  web agent vendors (any directory name, any file names) because the
  bundle is a verbatim copy and the page is served from the
  `https://appassets.android.com/assets/` origin — relative URLs
  just work. If the web agent cannot vendor Stockfish in v28.59
  (CDN URL remains), the build fails loudly and the APK stays on
  v28.57 behaviour for the engine (bot needs one online load, then
  the runtime cache) — the fallback is "do not ship", not "ship
  broken". If the layout differs from this list (new piece sets,
  new sound packs), the workflow's verbatim copy still picks them
  up; only this list needs updating.
- **Root-absolute URLs:** the asset loader mounts the bundle at
  `/assets/`, so both `assets/pieces/bB.svg` and
  `/assets/pieces/bB.svg` resolve. A root-absolute URL **outside**
  `/assets/` (e.g. `/manifest.json`, `/icon-192.png`) would 404 —
  the workflow fails the build if `index.html` contains one.
- **Service worker:** `sw.js` is bundled but may not intercept
  requests served by `WebViewAssetLoader` (they never hit the
  network stack). That is fine — in the APK the assets come straight
  from the APK, so the SW cache is redundant. The web side must wrap
  `navigator.serviceWorker.register(...)` in try/catch (or skip it
  when `window.ChaturangaNative` exists) so a failed registration
  never breaks boot.
- **WASM:** `app/build.gradle` sets `aaptOptions { noCompress
  'wasm' }` so `stockfish.wasm` stays uncompressed in the APK
  (streaming compile needs raw bytes).
- **Expected APK size:** v28.57 web tree ≈ 2.5 MB `index.html` +
  sounds/icons ≈ 3–5 MB, plus Stockfish WASM (~7–10 MB
  depending on the build the web agent vendors). Expect a
  ~12–18 MB APK. Confirm at build time; no action needed unless
  it balloons past ~30 MB.
