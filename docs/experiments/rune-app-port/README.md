# Rune app-UI port (experiment)

Branch: `t3/rune-app-ui-hy4-rebase`, on `experiment/rune-overlay` (`68cc25a`,
which already carries the Rune transparency pin `aa6d3c49` and the overlay
behaviour fixes). No RC is cut. The temporary `.rune` install identity from the
overlay experiment is kept unchanged.

## Goal

Port the ordinary app UI — `MainActivity` (Harbour setup/settings home) and
`ProtoCameraActivity` — onto Rune, preserving the existing behaviour: the same
entry points, the same preference keys, the same dialogs/activities, the same
SAF picker, WorkManager/database work and camera handoff. Visual novelty is not
the goal; a Rune-native look with the same behaviour is acceptable.

## What exists to build on

`experiment/rune-overlay` established the host/bridge shape:

```
kotlin model  --Gson JSON-->  RuneOverlayBridge.setState  --> Rust UiState
kotlin poll   <--takeAction-- RuneOverlayBridge.takeAction <-- Rust action queue
```

- `dev.rune.RuneView` — an Android `SurfaceView` that loads a cdylib through
  `System.loadLibrary`, owns the surface lifecycle, forwards touch/key/IME/insets
  to Rust, and wakes the Rust app through `Choreographer`.
- `RuneOverlayBridge` (declared in `RuneOverlayHost.kt`) — three JNI functions
  (`nativeSetImage`, `nativeSetState`, `nativeTakeAction`) implemented by
  `rune_overlay/src/lib.rs` with `rune::android_main!`.
- `RuneShareModel` — the Kotlin side of the contract: state data classes, a
  40 ms action poll, action dispatch to the existing controller.

The overlay crate's `UiState` is **purpose-built** for a screenshot plus glyph
boxes and lookup cards. It has no notion of a settings card, a list row, a
switch, a dialog or a camera shutter, and this port does not change it. Instead
the same cdylib gains a **generic app-UI mode** (`rune_overlay/src/app_ui.rs`):
a JSON node-tree renderer with its own state and action queue, selected by
`RuneAppBridge.setMode(1)` before the `RuneView` is constructed. `nativeInit`
then runs the app AppSpec instead of the overlay's; the overlay AppSpec and its
hosts are untouched.

The original plan was a new, sibling cdylib (`rune_app`) with its own bridge.
Rune's Android host registers `RuneView`'s JNI natives per loaded library and
keeps **one live view per process**, so a second Rune library cannot coexist
with the overlay's. One cdylib with a mode flag is the minimum change that
keeps a single set of registered natives.

## Where the boundary sits

Rune can host directly:

- the app home screen — sections, body text, filled/tonal/outlined/text buttons,
  clickable rows, switch rows, chevrons, status banner, disclosure, and a pinned
  camera FAB;
- the dictionary catalog — a modal with one card per entry, Install / Cancel /
  Remove / Retry, progress and in-place phase text;
- the dictionary manager — the installed rows, reorder, Remove and Install-.zip.

A pinned/centred modal scrim does not paint on the x86_64 software-GLES emulator
(anomalyco/rune#3229), but the same structure paints on a Pixel 7a and on the
PC. The catalog and manager use that canonical structure.

Kotlin must stay the owner of these boundaries (not a Rune gap, an Android
platform boundary):

- **CameraX `PreviewView`** — a live camera surface is a platform surface; Rune
  draws into its own `SurfaceView` and cannot sample or host the camera stream.
- **SAF document pickers** (`ACTION_OPEN_DOCUMENT` for dictionary import) — a
  system picker is an Intent/`ActivityResultContract`, not a composable node.
- **Runtime permissions** (`android.permission.CAMERA`) — platform API.
- **Intents/activities** — accessibility settings, feedback email, manual
  lookup, debug settings, the share-image handoff.
- **Room / `DictionaryImporter` / `DictionaryDownloader` / WorkManager-ish
  background work** — Kotlin coroutines, IO and DB stay in Kotlin; Rune gets a
  JSON snapshot.

A genuine Rune gap found on this branch:

- **`RuneView` is opaque.** `WindowOptions::transparent` is ignored by the
  Android host (see the overlay experiment README), so a `RuneView` cannot be
  layered over the live camera preview as transparent chrome. The camera
  activity therefore stays entirely Kotlin — real preview and chrome — and Rune
  is not inserted between the preview and the user. This is not faked with a
  fake preview.

## Host/bridge shape

```
MainActivity (AppCompatActivity)
  ├── window, insets, permissions, intents, SAF launcher   [Kotlin]
  ├── RuneAppHost  →  RuneView(librune_overlay, app mode)  [Rune surface]
  └── RuneAppModel
        ├── builds RuneAppUiState (screens + node tree)     [Gson → JNI]
        ├── polls RuneAppBridge.takeAction every 40 ms      [JNI → JSON]
        └── dispatch: dialogs / prefs / intents / import    [existing code]
```

`RuneAppUiState` is deliberately screen-agnostic: a `screen` id, title/subtitle,
status/toast, a recursive node list and an optional modal node list. Rust owns
only layout, styling and hit-testing; every action carries an `id` that Kotlin
maps to the existing behaviour. The catalog and manager confirmations are Rune
cards again, and bookmarks, gamepad settings, licences and debug settings are
Rune modals over the same preferences, database and bundled assets. The docked
pane renderer grew `radio` and `slider` nodes for them; a slider queues its id
with the chosen `value`, which Kotlin clamps and rounds to the row's step. The
old `GamepadSettingsDialog`, `LicenseDialog` and `BookmarkViewerDialog` are no
longer reached; they stay in the tree as the behavioural reference for their
Rune replacements. `ManualLookupActivity` is a Rune app screen too: its pinned
field and direction switch live outside the result nodes, and the cards are
built from the same `FormattedEntry` data the native renderer used.

### One live Rune view and the rebuild

Rune's Android backend keeps one host per process (`nativeInit` shuts the
previous one down), so the accessibility overlay and the share/camera view
destroy the app screen's Rune view when they open. `RuneSurfaceEpoch` records
which host currently owns the slot; a screen whose epoch is no longer live
rebuilds when nothing foreign is covering it. The manual screen uses
`recreate()` (an in-place `SurfaceView` swap left the window black on the
emulator) and carries its query through `onSaveInstanceState`, so the lookup
re-runs; the home recreates too, which returns a catalog/manager modal to the
home. The share activity re-installs its Rune surface from the retained image
after any in-flight OCR pass finishes. `RuneSurfaceEpochTest` pins the slot
arithmetic; the app-side blank-screen caveat is gone, but true simultaneous
views still need the upstream per-view host change.

`ProtoCameraActivity` remains the Kotlin host for the preview and handoff; the
port stops at the preview boundary and reports the transparency gap above.

## Phases

1. This design note.
2. A generic app-UI mode in the shared `rune_overlay` cdylib + `RuneAppBridge`
   + `RuneAppHost`/`RuneAppModel` and the home screen rendered by `RuneView`.
3. Catalog and manager screens inside the same Rune surface; camera boundary.
4. `:app:assembleDebug`, `:app:assembleRelease` and `:app:testBenchmarkUnitTest`.

## Result and the camera boundary

Ported: the home screen (setup card, settings card, status banner, disclosure,
top-level buttons and pinned camera FAB), the dictionary catalog (progress,
install/retry/cancel/remove) and the dictionary manager (reorder, confirmed
delete, Install .zip). All are a JSON node tree rendered by app mode in the
shared `librune_overlay.so`, driven by `RuneAppModel`/`RuneAppHost` and the two
screen helpers.

The catalog and manager share one responsive modal: it is inset by the safe
area and a margin, fills the phone's width and the available height, and a small
confirmation card sizes to its content. Removing a dictionary opens that
confirmation first, then calls the same delete path the Material dialog did.

`ProtoCameraActivity` was **not** ported. This is a real Rune gap, not a
shortcut:

- Rune's element API has `pixels`/`image` (a static `Pixels`) and a media
  `Player`, but no live camera/texture node. `PreviewView` is a CameraX
  `TextureView`/`SurfaceView` bound to a `ProcessCameraProvider`; Rune cannot
  sample or host it. Feeding PNG frames into Rune would be a fake preview, not
  a port.
- `RuneView` is opaque on Android (`WindowOptions::transparent` is ignored by
  the host). Rune chrome cannot be layered over a live preview; the overlay
  experiment already had to reveal its surface at `alpha = 0.82` instead of
  compositing transparently.
- Rune's Android host keeps one live view: `nativeInit` shuts down the previous
  host. A second `RuneView` in the camera activity would tear down the home
  screen's Rune surface (and vice versa).

The activity therefore stays the smallest honest Kotlin host: real preview,
permission request, EXIF/crop handoff and the existing `ShareImageActivity`
route. No camera code was changed.

Two further limitations worth review:

- Because the host is single-view-per-process, returning to `MainActivity`
  from the camera/share activity does not re-initialize its Rune surface; the
  home screen can come back blank until the activity is recreated. Fixing this
  needs a Rune host that supports multiple concurrent views. The app mitigates
  the blank frame by re-sending its state after attach and on resume, but that
  only repaints the surface Rune already owns; it cannot keep the home host
  alive while `ShareImageActivity` constructs a second one.
- The app shares one cdylib with the overlay. The mode flag is read in
  `nativeInit`, so the accessibility/share hosts explicitly restore overlay
  mode before constructing their view. This was the minimum change that keeps
  one set of registered `RuneView` JNI natives.

Other Rune-host behaviour found while testing on the emulator: the first frame
of a newly introduced overlay subtree (the catalog opened as the first action
after launch) could be presented as a blank surface and only repaint on the
next state change. `RuneAppHost` now uploads a state once more on the following
animation frame when a modal appears, which makes the first open paint
reliably; it also refreshes on resume.

## Verification

- `./gradlew :app:assembleDebug` — BUILD SUCCESSFUL (`.rune.debug` id).
- `./gradlew :app:assembleRelease` — BUILD SUCCESSFUL with R8 minification and
  resource shrinking. The new keep rules for `RuneAppBridge`, `RuneAppUiState`
  and `RuneAppNode` were checked on the emulator, not only at compile time: the
  R8 release APK was installed and launched, and its home screen still
  deserialized and rendered the node tree.
- `./gradlew :app:testBenchmarkUnitTest` — BUILD SUCCESSFUL.
- `RunePanesTest` (instrumentation, `:app:assembleBenchmarkAndroidTest`):
  builds the gamepad, debug, licence and bookmark panes against the real
  context and drives them through the queued JSON actions. It checks the
  `gamepad_prefs` keys the overlay reads, a feature toggle and a tuning write,
  the licence index/detail transition, and the bookmark pane's controls. 4/4 on
  the x86_64 emulator.
- Emulator (Android 15 x86_64, 1080x2400, 420 dpi), with locally built
  `librune_overlay` / `libnav_graph_core` x86_64 libraries copied into the
  gitignored `jniLibs/x86_64` and built with `-PemulatorAbi=x86_64`:

  - `home.png` — the home screen rendered by Rune.
  - `catalog*.png` and `manager.png` — earlier emulator captures of the
    catalog/manager flow. The x86_64 software GLES emulator does not paint the
    Rune modal card ([anomalyco/rune#3229](https://github.com/anomalyco/rune/issues/3229)),
    so use a real device for the modal; the home and the rest of the app still
    render on the emulator.

  Catalog install and remove were exercised earlier through the native dialogs
  and checked against the Room database (`dictionary_meta`) with `sqlite3`. The
  Rune modal itself is restored in this build and needs a device pass.
  `home-toggle.png` is the earlier switch round trip.

The emulator was shared and heavily loaded, so a few captures show a frame
delayed by seconds; the state log (`RuneApp: state …`) and the database were
used to confirm what was actually applied.

Still needs a real arm64 device: the live `PreviewView` camera activity and its
EXIF/crop handoff, and the accessibility/share hosts constructing their own
`RuneView` over this app (the single-live-view limitation above).
