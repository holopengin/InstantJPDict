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
- tap a glyph to look up, per-glyph press targets;
- pan (drag/two-finger wheel) and pinch zoom;
- results cards with headword, reading, tags, senses, examples, dictionary,
  deinflection, bookmark, copy and close;
- neighbour character strip and alternative-character grid;
- manual correction text field and Apply;
- back button that closes one layer, Escape/arrow keys, status and toasts;
- `#106` tree routing: node-backed lines are installed as glyph lines
  (`fromScreenText = true`), with an approximate per-character box split.

Remaining old UI: none in the overlay or share-image hosts.
`DictionaryResultView` is still the renderer for the separate manual-lookup
screen, which is not an overlay host.

Known gaps / next:

- exact `#106` paragraph row layout (the Rune path currently splits a node's
  boxes across the union rect);
- gamepad/volume navigation and double-tap zoom parity;
- IME/manual-input device check (the field is present and the window is
  focusable, but typed input was not exercised);
- the share host re-runs OCR after a rotate (the old refit reused kept results);
- Rune MIT attribution in the licence bundle.

Verified on the Android 15 x86_64 emulator (1080x2400, 420 dpi): full-screen
overlay, glyph taps, lookup cards, alternative replacement, back-layer close,
share-image display, rotate + re-OCR, and the R8/release build. The Pixel 7a was
offline for this work.

[glyph overlay](glyphs.png) · [lookup cards](lookup.png) ·
[alternatives](alternatives.png)

## Translucency

The Rune Android surface is opaque today; `WindowOptions::transparent` is
ignored by the Android host, so a `RuneView` cannot clear to transparent black
and composite over the live app. We filed
[anomalyco/rune#3036](https://github.com/anomalyco/rune/issues/3036) for that.

Until it lands, the accessibility host keeps the `RuneView` invisible until the
screenshot PNG has been uploaded, then reveals it at `view.alpha = 0.82` with a
`TRANSLUCENT` holder format. That avoids the black flash/solid screen; it is a
layer alpha, so the panel and glyphs fade with the screenshot rather than the
surface being truly transparent. The share activity reveals its view the same
way at alpha 1.
