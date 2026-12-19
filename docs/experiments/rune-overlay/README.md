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

Both overlay hosts and the app screens are Rune. `OcrAccessibilityService`,
`ShareImageActivity`, `MainActivity` and `ManualLookupActivity` create
`dev.rune.RuneView`; every visible pixel and gesture is rendered by the shared
`jpdict-ui` crate. Kotlin is a thin platform host: capture, IME/insets, Android
keycodes, preview crops and the Rune surface lifecycle.

```
capture/share → OCR (#106 route)
             → shared OverlaySession (nav_graph_core UniFFI)
             → ViewSnapshot JSON + PNG screenshot → rune_overlay (JNI)
             → jpdict-ui draws screenshot, glyphs, cards, panels
             → action queue → host → session effects → lookup/core
```

Data, settings, lookup/formatting, gloss search, bookmarks, catalogue
verification, the overlay state machine and pure geometry/screen-text layout
all live in `jpdict-core` (PC repo) and are exposed to Android through
`nav_graph_core`'s UniFFI API. Room, the Kotlin importer/gloss/bookmark
implementations, the old SharedPreferences schema and the legacy native
result/dialog views are deleted. Both hosts register the canonical sans/serif
fonts from the shared `fonts/` assets and use the shared licence bundle
(including Rune MIT and transitive notices).

Implemented through the shared core/UI:

- full-screen screenshot with per-character glyph boxes (`ScreenTextPlan`
  per-char boxes/ink fit via shared exports), exact OCR/tree/highlight colours,
  diff view (opt-in `Settings -> Overlay diff button`), vertical text forms and
  per-glyph press targets;
- shared lookup session with filtered-window LRU(24) cache, two-phase
  prepare/apply lookup, redirects/deinflection/kanji pass and bookmark state;
  rich entry cards with headword/ruby, pitch line, tags, senses, examples,
  tables and citations;
- alternatives panel with preview crop, source tint, shared OOV/variant/LM
  candidates and manual correction; neighbour strip with long-press copy menu
  and card headword copy;
- double-tap zoom (shared math + setting), gamepad navigation/confirm/back/
  scroll with layout swap and repeat delay/rate, hardware key handling;
- share activity refits boxes and panel anchor on device turn/container resize
  without re-OCR; explicit rotate re-OCR keeps a loading state;
- app screens (home, settings, catalog, dictionary manager, bookmarks,
  licences, gamepad, debug, manual JP/EN lookup) driven by shared
  `CoreDatabase`/`SettingsStore` and the shared `jpdict-ui` app node renderer;
  serif/sans face setting applies to overlay and app UI; bookmarks show saved
  state and export via shared CSV helpers.

Known follow-ups / seams:

- dictionary manager rename uses a small native `AlertDialog` edit field
  because the shared app renderer has no text-field node yet;
- manual-lookup result cards in the app node tree summarize structured
  definition nodes (the overlay uses the full rich entry renderer);
- app-screen node builders remain in Kotlin over the shared renderer/theme;
- indeterminate OCR progress renders as a static indeterminate bar;
- the software-rendered emulator was not rerun for this migration (host JVM
  suite, Rust core/UI tests and the R8 release build were verified).

Rune MIT attribution is in the licence bundle: the generator scans both
`nav_graph_core/Cargo.lock` and `rune_overlay/Cargo.lock`, and the shared
licence tree (including `notices/rune.txt`) is mirrored to PC.

[glyph overlay](glyphs.png) · [lookup cards](lookup.png) ·
[alternatives](alternatives.png)

## Host pin and surface ownership

`nav_graph_core` and `rune_overlay` pin the PC repo's `jpdict-core`/`jpdict-ui`
at commit `b6b0af6` (shared core + UI surface); bump the rev when a PC change
lands. Both run on Rune `dev` at `8fba5ae` (1877 commits past `da556304`). Every `dev.rune` Kotlin file is vendored from that exact checkout: Rune registers its JNI table in `JNI_OnLoad`, so `RuneView.kt` must
match the Rust rev or `RegisterNatives` fails as a whole. Re-copy
`crates/rune/android/src/main/java/dev/rune/*.kt` from the pinned checkout when
the pin moves; `RuneView` pulls in `RuneClipboard`, `RuneCredentials`,
`RuneMediaPlayer`, `RuneSpellChecker`, `RuneInputConnection`,
`RuneSelectionOverlay`, `RuneDisplayFeatures`, `RuneUserPresence`,
`RuneAppWidget`, `RuneHlsEngine` and `RuneSplash`, which need their own files.
Rune `8fba5ae` ships zero vendored crates and requires no `[patch.crates-io]`
entries in downstream workspaces, so neither the PC nor the mobile manifest
carries patches (the old wgpu/winit/sctk-adwaita/parley_engine/wgpu-hal/naga
forks are gone), and both workspaces pin Rust `1.99.1` via
`rust-toolchain.toml` for Rune's workspace-inheritance manifest.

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
