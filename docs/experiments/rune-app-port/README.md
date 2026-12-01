# Rune app-UI port (experiment)

Branch: `experiment/rune-overlay` base `b68c0ec`, ported on `t3/port-app-ui-to-rune`.
No RC is cut. The temporary `.rune` install identity from the overlay experiment is
kept unchanged.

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
switch, a dialog or a camera shutter. Reusing it for the app would mean editing
the overlay Rust crate, which this experiment must not do. Therefore this port
adds a **new, sibling cdylib** (`rune_app`) with its own bridge and its own
generic UI-node renderer, following exactly the same pattern. The overlay
crate and the accessibility/share hosts are left untouched.

## Where the boundary sits

Rune can host directly:

- the app home screen — sections, body text, filled/tonal/outlined/text buttons,
  clickable rows, switch rows, chevrons, status banner, disclosure, and a pinned
  camera FAB;
- the dictionary catalog — a modal screen with one card per entry, name,
  description, size/licence/source line, chips, progress text and Install /
  Cancel / Remove / Retry actions;
- the dictionary manager — a modal screen with the installed rows, Remove and
  Install-.zip actions;
- licence/gamepad/debug screens to the extent their content is text/rows.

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
  layered over the live camera preview as transparent chrome. Consequently the
  camera viewfinder keeps its Kotlin chrome (back, shutter, framing, lock,
  reticle) and only its *chrome* is not ported. This is not faked with a fake
  preview: the camera activity remains a Kotlin host with a real `PreviewView`,
  and Rune is not inserted between the preview and the user.

## Host/bridge shape

```
MainActivity (AppCompatActivity)
  ├── window, insets, permissions, intents, SAF launcher   [Kotlin]
  ├── RuneAppHost  →  RuneView(librune_app)                [Rune surface]
  └── RuneAppModel
        ├── builds RuneAppUiState (screens + node tree)     [Gson → JNI]
        ├── polls RuneAppBridge.takeAction every 40 ms      [JNI → JSON]
        └── dispatch: dialogs / prefs / intents / import    [existing code]
```

`RuneAppUiState` is deliberately screen-agnostic: a `screen` id, title/subtitle,
status/toast, a recursive node list and an optional modal node list. Rust owns
only layout, styling and hit-testing; every action carries an `id` that Kotlin
maps to the existing behaviour. Dialogs that need an Android-only surface
(confirmation alerts) stay as Android dialogs.

`ProtoCameraActivity` remains the Kotlin host for the preview and handoff; the
port stops at the preview boundary and reports the transparency gap above.

## Phases

1. This design note.
2. `rune_app` cdylib + `RuneAppBridge` + `RuneAppHost`/`RuneAppModel` and the
   home screen rendered by `RuneView`.
3. Catalog and manager screens inside the same Rune surface; camera boundary.
4. `:app:assembleDebug` and `:app:testBenchmarkUnitTest`.

## Result and the camera boundary

Ported: the home screen (setup card, settings card, status banner, disclosure,
top-level buttons and pinned camera FAB), the dictionary catalog (progress,
install/retry/cancel/remove) and the dictionary manager (reorder, confirmed
delete, Install .zip). All of these are a JSON node tree rendered by app mode
in the shared `librune_overlay.so`, driven by `RuneAppModel`/`RuneAppHost` and
the two screen helpers.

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
  needs a Rune host that supports multiple concurrent views.
- The app shares one cdylib with the overlay. The mode flag is read in
  `nativeInit`, so the accessibility/share hosts explicitly restore overlay
  mode before constructing their view. This was the minimum change that keeps
  one set of registered `RuneView` JNI natives.

## Verification

- `./gradlew :app:assembleDebug` — BUILD SUCCESSFUL (debug APK, `.rune.debug`
  id, 84 MB; arm64 only by default).
- `./gradlew :app:testBenchmarkUnitTest` — BUILD SUCCESSFUL, 761 tests, 0
  failures, 0 errors.
- Emulator screenshots: `docs/experiments/rune-app-port/home.png` and
  `home-toggle.png` (1080x2400 x86_64 emulator). They were captured with a
  locally built x86_64 `librune_overlay.so` and a temporary local-only tweak
  that swallowed an `UnsatisfiedLinkError` from the bundled-pitch install:
  this branch ships no x86_64 `libnav_graph_core.so`, and building one needs an
  x86_64 ncnn fork that does not exist. The tweak was reverted; the screenshots
  show the real Rune-rendered home screen and a working tap → preference →
  re-render round trip, not a mocked surface.
