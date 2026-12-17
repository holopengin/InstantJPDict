# Rune overlay rewrite

Branch: `experiment/rune-overlay`, based on `e9b389d` (`v1.0.0-rc16`). No RC is
cut from this branch.

Install identity (experiment): `com.holopengin.instantjpdict.rune`, version
`1.0.0-rc16-rune`, label **InstantJPDict Rune**. Debug is
`com.holopengin.instantjpdict.rune.debug` / **InstantJPDict Rune Debug**. Both
install beside the rc16 release; enable the accessibility service once for the
new id. Set `runeExperiment = false` in `app/build.gradle.kts` to restore the
normal tagged/dev identity logic.

## Current state

Both overlay hosts are Rune. `OcrAccessibilityService` and
`ShareImageActivity` create a full-screen `dev.rune.RuneView`; the screenshot,
recognised glyphs, gestures and dictionary/alternatives panels are Rune. Kotlin
still owns OCR, the dictionary and `OcrOverlayStateController`.
`OcrOverlayView` and `LineOverlayView` are deleted.

```
capture/share → OCR / #106 route → controller
             → JSON UI state + PNG screenshot → rune_overlay (Rust)
             → Rune draws screenshot, glyphs, cards, alternatives
             → action queue → host → lookup/close/bookmark/copy/replace
```

The accessibility service uses `RuneOverlayHost` (WindowManager window); the
share activity uses `RuneShareModel` + a RuneView in its own content container.
The share activity's rotate controls recompose the image and re-run OCR.

Implemented in Rune:

- full-screen screenshot background with the recognised glyph overlay at the
  per-character boxes (red for OCR, orange for tree text, yellow selection);
  the displayed copy is sent at the screenshot's own resolution (Rune's image
  atlas grows pages past 1024 for large images), and the window is shown before
  the OCR engine has finished loading (the recognition pass joins it), so the
  first activation is not a blank wait;
- tap a glyph to look up, per-glyph press targets;
- pan (drag/two-finger wheel) from the fit view as well as when zoomed, and
  pinch zoom over the old overlay's 0.5x–5x range. The screenshot and the glyph
  layer use visual scale/offset transforms with an instant curve, so a pinch
  moves a composited layer instead of re-laying out and re-rasterising every
  glyph on each event; glyph hit testing follows the drawn rect;
- results cards with headword, reading, tags, senses, examples, dictionary,
  deinflection, bookmark, copy and close;
- neighbour character strip and alternative-character grid, with the actual
  screenshot crop of the character under correction in the alternatives header;
- manual correction text field above the candidate grid (the panel follows the
  IME inset, so the field and preview stay visible over the keyboard) and Apply;
  the accessibility service ignores the IME's own full-screen window event, so
  opening the keyboard does not close the overlay;
- back button that closes one layer, Escape/arrow keys, status and toasts;
- OCR error-spotting view (off by default; `Settings -> Overlay diff button` shows the
  `Diff` button at the top-right): the captured page is
  tinted to blue ink on white paper and the recognised transcription is drawn
  over it in pure red with multiply blending. Where the two agree the colour
  cancels to black; a missed character stays blue and a wrong one shows red
  (or red beside blue), so transcription errors stand out at a glance. The
  transcription uses Rune's own font, not the scanned book's face, so matching
  glyphs still carry small shape fringes; the mode is per overlay session and
  also hides the selection highlight. The button's visibility is the only persisted
  part; diff mode itself is per overlay session.

- `#106` tree routing: node-backed lines are installed as glyph lines
  (`fromScreenText = true`), with an approximate per-character box split.

The tap lookup is cached by its 20-character window, so revisiting a character
(or its neighbours) on the same page answers without another database pass. The
cache is dropped at the start of a new overlay and after a bookmark toggle.

Remaining old UI: none. The separate manual-lookup screen is a Rune app screen
too; `DictionaryResultView` is no longer reached and is kept only as the
behavioural reference for the card content.

Known gaps / next (see ADR 0002/0003 for the shared-core/shared-UI target):

- the shared overlay session state machine and shared `jpdict-ui` Rune UI
  crate are replacing the per-host Kotlin/Rust state and rendering copies;
- exact `#106` paragraph row layout (the Rune path currently splits a node's
  boxes across the union rect);
- gamepad/volume navigation and double-tap zoom parity;
- the share host re-runs OCR after a rotate (the old refit reused kept results).

Rune MIT attribution is in the licence bundle: the generator scans both
`nav_graph_core/Cargo.lock` and `rune_overlay/Cargo.lock`, and the shared
licence tree (including `notices/rune.txt`) is mirrored to PC.

Verified on the Android 15 x86_64 emulator (1080x2400, 420 dpi): full-screen
overlay appearing immediately on activation, glyph taps, lookup cards, the
alternatives panel with the character crop, panning at fit, the manual field
opening the IME above the panel with typed text retained, back-layer close,
share-image display, rotate + re-OCR, the lookup-cache unit tests, and the
R8/release build. The Pixel 7a was offline for this work; the software-rendered
emulator paints a state update only after a few seconds, which is why the
emulator checks wait before judging a panel.

[glyph overlay](glyphs.png) · [lookup cards](lookup.png) ·
[alternatives](alternatives.png)

## Host pin and surface ownership

The cdylib builds against Rune `dev` at `da556304` (445 commits past
`10309b04`). Every `dev.rune` Kotlin file is vendored from that exact checkout: Rune registers its JNI table in `JNI_OnLoad`, so `RuneView.kt` must
match the Rust rev or `RegisterNatives` fails as a whole. Re-copy
`crates/rune/android/src/main/java/dev/rune/*.kt` from the pinned checkout when
the pin moves; `RuneView` now pulls in `RuneCredentials`, `RuneMediaPlayer` and
`RuneSpellChecker`, which need their own files. Rune dropped its vendored
accesskit forks, so the app patches only wgpu, wgpu-hal, naga, winit, sctk-adwaita
and parley_engine (Rune added a patched `wgpu` fork at `da556304`).

The overlay's JNI state pushes ask for a frame (`tx.wake_after(Duration::ZERO)`) because an
animated commit that no window input caused otherwise waits for the next input before its
frames run, and the glyph boxes mount whole (`instant_entrances`) rather than fading in on
every push.

Rune's Android host dispatches surface events to whichever host is current, not
to the `RuneView` that owns the `Surface`. The app-side mitigation is
`RuneSurfaceEpoch`'s preempt listener: the moment `begin()` hands the slot to a
new host, the preempted screen cancels its frame and removes its
`SurfaceHolder` callback, so the framework's later `surfaceDestroyed` cannot
detach the new host's surface. This bit the share host when the app screen's
surface was destroyed under it; the upstream fix is to reject a callback whose
view is not the host's bridge.

## Translucency

Rune `aa6d3c49` implements `WindowOptions::transparent` for Android
([anomalyco/rune#3036](https://github.com/anomalyco/rune/issues/3036),
fixed by #3044): the runtime clears to transparent black and switches the
`RuneView` surface holder to `PixelFormat.TRANSLUCENT`. The overlay requests it
with `App::window_options(WindowOptions { transparent: true, .. })`, so the live
app composites through the real surface.

There is no `View.alpha` workaround on the share host, which stays opaque. The
accessibility host still reveals with a gate: the transparent surface can clear
black for the frame before the first scene, so the `RuneView` is added
`INVISIBLE`/`alpha = 0` and revealed two animation frames after the screenshot
upload. The host calls `nativeReset()` before creating the new `RuneView` so the
process-wide screenshot/state statics cannot flash the previous session.

## Dictionary panel placement

The lookup/alternatives sheet is 42% of the image height (max 440 pt), down from
52%. It opens on the side away from the pressed character: the press point is
captured on the glyph's down, and the first frame that shows a panel decides
top-or-bottom from it (or from the character box for a non-pointer open). The
side is then held while the panel stays open, so a later lookup result cannot
make the sheet jump; it animates in with a 28 pt offset plus opacity. The
neighbour strip follows the panel (above it at the bottom, below it at the top),
and its selected chip is scrolled to the strip's centre by offset, since
`Tx::scroll_center_in` only names direct rows and these chips live in one row.

## Activation latency

The press path no longer encodes or decodes a PNG. `Bitmap.copyPixelsToBuffer`
fills a direct `ByteBuffer` with RGBA and `nativeSetImageRgba` hands it to
`Pixels::set`; on the emulator this cut the image step from 181 ms (138 ms PNG
encode + 14 ms upload/decode + reveal) to 35–70 ms. The Rune host is also built
while `takeScreenshot` is in flight, so its ~10–30 ms overlaps the capture, and
the cdylib is dlopened on a service connect rather than on the first press. A
live activation has no post delay; only the fresh bind keeps its 300 ms
window-server wait. Emulator numbers for a fresh bind: ~410 ms total, of which
300 ms is that wait; the live path is ~110–150 ms.
