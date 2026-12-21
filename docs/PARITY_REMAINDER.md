# Parity remainder — honest partials (I-37…I-42, I-33, I-34)

Status as of the issues-20 batch (2026-12-12). "Partial" means
exactly what is written here — nothing below is claimed done
beyond the stated slice. The fallback for every missing native
surface is the Galaxy WebView (with its known I-07/I-23 limits).

## I-39 — Parked CarSettingsScreen on Android Auto: NOT DONE

AA screens are still Search/Routes/Nav only. There is no
personality, SLC-offset, or health surface on the head unit.
Deliberately not stubbed with a "use your phone" card: Play's
visual-info-on-phone rule (see SearchScreen Addendum 185)
forbids sending the driver to the phone. A real screen needs a
parked-only template design (host parked state is not reliably
exposed to the app today) plus write paths for personality/SLC
that currently live in phone dialogs. Next step: read-only
parked health/personality list template, writes later.

## I-40 — Galaxy native parity remainder: PARTIAL

Done earlier: cameras snapshot, Sentry events viewer, software
check/download/install/rollback. Still missing natively:

- Vehicle selector (no `/api/vehicle-selection` call in app;
  generic GalaxySettings "vehicle" page only; server-row
  completeness UNKNOWN).
- Blind Spot PIP / V-ASM crop UI (generic pip/vasm settings
  pages only).
- Remote software branch switcher (`availableBranches` parsed,
  unused; branch switching stays a portal job) and update
  schedule.
- Sentry sensitivity/mode toggle and push-subscribe.

This batch only made these findable: settings search now
matches vehicle/pip/vasm/blind spot/sentry sensitivity/branch/
rollback/schedule and lands on the existing generic pages.

## I-41 — Native StarPort/Spotify: PARTIAL (StarPort ladder + Spotify routing native; Soloist install/key in Galaxy)

Since 2026-12-17 (tracker idea #13) `starport_options` is in
the Comma settings menu as its own StarPort section, and the
guided-ladder control actions (continue_ladder /
dismiss_fix_suggestion) are consumed natively (2026-12-18).
Since 2026-12-21 (tracker idea #17) the Spotify & Music Pipe
sheet consumes GET `/api/spotify/setup` and POST
`/api/spotify/enable|preferences`: source (Spotify Connect vs
phone over Bluetooth), output (StarPort / Bluetooth audioSink /
silent test), phone picker, on/off, parked gating, journal
verification. Still Galaxy-only: Soloist install/upload, API
key entry, playback controls, cache/alert tuning. Settings
search for "spotify" lands on the native sheet; "starport"
lands on Comma settings.

## I-42 — Native tmux live console: NOT DONE

No `/api/tmux/live` call in the app. Crash reports, health,
and system-monitor diagnostics exist natively; a live console
needs a streaming/polling design that does not hold the
transport mutex (see I-11) and a parked-only presentation.
Settings search for "tmux"/"console" lands on Comma settings.

## I-37 — AA transient cards: PARTIAL

- Done this batch: the idle-nav MessageInfo notice card has a
  Dismiss action. Dismissal hides that exact text; a changed
  notice (queue set/cleared, connectivity change) shows again.
- Still open: parked-at-startup LastDrive card is phone-only
  (AA has arrival/drive-summary only), and the surface-drawn
  arrival/drive-summary cards still auto-expire with no tap
  dismiss — they are drawn on the map surface, which has no
  card hit-testing today.

## I-38 — Search/bookmark parity: PARTIAL

- Done this batch: phone POI category chips (Gas/Coffee/EV/
  Parking, horizontally scrollable) and the same four
  categories as car SearchScreen rows, from one shared
  `PoiCategories` list.
- Still open: AA bookmark still saves current GPS, not the
  destination/starred place; no 1-tap PlaceList screen on AA
  (saved/recents browse lives inside Search).

## I-48 — Gemini voice chunked search: PARTIAL (core done)

- Done: `VoiceChunkSearch` splits a voice destination into
  word chunks (instruction prefix/stop words stripped),
  builds progressive queries (chunks, then pairs, then full
  phrase), and matches favorites/recents by chunks ranked by
  coverage. Car SearchScreen retries chunk-by-chunk through
  the existing provider when the whole-phrase search is empty
  and pins chunk-matched favorites on top; phone results do
  the same favorites pinning. Results are always shown for
  the user to pick — never auto-navigated.
- Still open: phone network search (MainActivity) does not
  yet retry chunk queries when the whole phrase fails; only
  its favorites pinning is wired. Chunk fallback results are
  cached under the original phrase, so a stale favorite could
  ride in that cache entry until it expires (I-08 territory).

## I-33 — Startup/perf: PARTIAL

- Done this batch: the voice-recognizer availability probe
  (`queryIntentActivities`, a binder round-trip) no longer
  runs on the main thread during search-bar attach; the mic
  appears when the background probe answers, and the result
  is cached in `VoiceSearch`.
- Still open (from the register): CommaClient init/start
  still synchronous on main (prefs, DestinationQueue load,
  BLE pairing check, network callback); no `isListening`
  guard on location updates; sequential LAN candidate probes;
  eager arrival/drive-summary/last-drive/map-pick views;
  `bondedDevices` on main; no lastKnownCommaAvailable cache;
  MapLibre.getInstance in NavScreen.onCreate; disk-cache init
  duplicated. Baseline-profile regeneration still manual
  (docs/PERFORMANCE.md).

## I-34 — God classes: PARTIAL

44 Kotlin files over 300 lines (largest SettingsDialogs,
CommaClient, MainActivity) — unchanged in size by this batch.
Small extractions done here, following the pure-policy
convention in docs/ARCHITECTURE.md: `VoiceChunkSearch` +
`PoiCategories` (search policy out of the two search views),
and TopSearchBar's ETA subtitle now uses the shared
`SearchRowText.etaDistanceText` instead of its own copy.
Rule for future batches: extract one pure, unit-tested helper
per touched god class; never split a god class and change its
behavior in the same batch.
