# Rune overlay rewrite

Branch: `experiment/rune-overlay`, based on `e9b389d` (`v1.0.0-rc16`). No RC is
cut from this branch.

Install identity (temporary): `com.holopengin.instantjpdict.rune`, version
`1.0.0-rc16-rune`, label **InstantJPDict Rune**. Debug is
`com.holopengin.instantjpdict.rune.debug` / **InstantJPDict Rune Debug**. Both
install beside the rc16 release; enable the accessibility service once for the
new id. Set `runeExperiment = false` in `app/build.gradle.kts` to restore the
normal tagged/dev identity logic.

## Current state

The **accessibility overlay is Rune-only**. `OcrAccessibilityService` no longer
creates `OcrOverlayView`; the fallback path has been removed. A full-screen
`dev.rune.RuneView` owns the accessibility-overlay window, the screenshot,
recognised glyphs, gestures and the dictionary/alternatives panels. Kotlin still
owns OCR, the dictionary and `OcrOverlayStateController`.

```
capture → OCR / #106 route → controller
        → JSON UI state + PNG screenshot → rune_overlay (Rust)
        → Rune draws screenshot, glyphs, cards, alternatives
        → action queue → service → lookup/close/bookmark/copy/replace
```

Implemented in Rune:

- full-screen screenshot background with the recognised glyph overlay at the
  per-character boxes (red for OCR, orange for tree text, yellow selection);
- tap a glyph to look up, per-glyph press targets;
- pan (drag/two-finger wheel) and pinch zoom;
- results cards with headword, reading, tags, senses, examples, dictionary,
  deinflection, bookmark, copy and close;
- neighbour character strip and alternative-character grid;
- manual correction text field and Apply;
- back button that closes one layer, Escape/arrow keys, status and toasts;
- `#106` tree routing: node-backed lines are installed as glyph lines
  (`fromScreenText = true`), with an approximate per-character box split.

Still on the old UI (not the accessibility overlay):

- `ShareImageActivity` still hosts `OcrOverlayView`; its rotate/refit/share
  chrome and host profile have not been ported. `OcrOverlayView` and
  `LineOverlayView` therefore remain in the tree, but the accessibility overlay
  no longer references them.
- `DictionaryResultView` remains the renderer for the separate manual-lookup
  screen; the overlay uses the Rune-native cards.

Known gaps / next:

- port `ShareImageActivity` to a Rune activity host, then delete
  `OcrOverlayView`/`LineOverlayView`;
- exact `#106` paragraph row layout (the Rune path currently splits a node's
  boxes across the union rect);
- gamepad/volume navigation and double-tap zoom parity;
- IME/manual-input device check (the field is present and the window is
  focusable, but typed input was not exercised);
- Rune MIT attribution in the licence bundle.

Verified on the Android 15 x86_64 emulator (1080x2400, 420 dpi): full-screen
overlay, glyph taps, lookup cards, alternative replacement, back-layer close,
and the R8/release build. The Pixel 7a was offline for this work.

[glyph overlay](glyphs.png) · [lookup cards](lookup.png) ·
[alternatives](alternatives.png)
