# 0002 — Shared Rust core boundary between Android and PC

Status: accepted · 2026-12-17 (supersedes the 2026-11-07 boundary decision)

## Context

InstantJPDict (Android) and InstantJPDictPC (desktop, Rune) are two hosts of
one Japanese OCR and lookup pipeline. The earlier boundary kept the native
OCR kernels and assets mirrored mobile → PC while leaving the pure pipeline
and state in two independent implementations; that split drifted (stale
copies, divergent char-placement/reading-order/gap logic, and a conformance
corpus behind PC). The hosts still differ where the platform differs:
capture, accessibility/window hosting, input and IME, and image presentation.

## Decision

**`jpdict-core` is the single implementation of the UI-free pipeline, data
model, state and settings. Platform hosts keep only I/O and presentation
seams.** The old three-layer split is replaced by:

1. **Shared core (`jpdict-core`, PC repo).** The pure Rust algorithm and data
   surface lives in one crate: OCR pre/post-processing, rotated geometry,
   reading order, char boxes/char placement, CTC decode, kana-size correction,
   blank-gap detection, furigana/ruby rules, OOV candidates, nav-graph
   construction, pitch/ruby formatting, lookup/deinflection and dictionary
   formatting, gloss search and bookmarks; the SQLite data layer (Yomitan
   import, catalog, bookmarks);
   app settings; bundled-asset install rules; the shared overlay session
   state machine, pure screen-text layout and share-refit/double-tap/gamepad/
   copy-target helpers. The crate has no UI, capture,
   Rune or platform types. Its C++ `native` feature binds the shared PP-OCRv6
   and kana ncnn kernels; its `db`/`download` features own the dictionary
   store and verified catalog downloads.
2. **Thin platform shells.** Android's `nav_graph_core` crate exposes the
   shared surface through UniFFI (`nav_graph_core.kt`, sanitised by
   `tools/patch_uniffi_string_sanitise.py`); its `rune_overlay` cdylib hosts
   the shared Rune UI and JNI lifecycle. The PC binary consumes `jpdict-core`
   and `jpdict-ui` directly. Both hosts own bitmap capture/decode, window or
   accessibility-service lifecycle, input/IME handling, clipboard/file
   pickers and Rune surface integration — the code that is genuinely bound to
   the platform and cheap to keep thin.
3. **One shared Rune UI.** `jpdict-ui` (ADR 0003) owns the overlay, lookup
   panels, alternatives, neighbour strip, app screens and theme for both
   hosts. Hosts inject only window/surface and platform-I/O seams.

### Source-of-truth and enforcement

- **Native cores, models and shared assets: mobile → PC.** The C++
  `{ppocr_ncnn,kana_size}_core.{h,cpp}`, PP-OCRv6/kana models, shared
  pipeline data, canonical overlay fonts (`fonts/`), the bundled pitch zip
  (`assets/dictionaries/`), and the mobile licence/notice tree are mirrored
  byte-for-byte by `tools/sync_ppocr_core.sh --check` (PC repo), run by both
  pre-commit hooks and both `shared-ocr-sync` workflows. PC-only licence
  extras are preserved; mobile files must match.
- **Conformance corpus: PC → mobile.** `tests/conformance/cases/*.json` and
  `tests/conformance/images/*` are the single corpus; `--update` mirrors them
  into the Android test resources and rewrites `PIN.txt` (case/image counts
  and hashes plus the PC source commit). The Android runner reads the copied
  cases; Android-manual kinds are listed explicitly in the runner, never
  silently skipped.
- **`jpdict-core` and published PC changes: PC → mobile.** Android pins
  `jpdict-core` by git rev in `nav_graph_core/Cargo.toml` and
  `Cargo.lock`; a PC change lands, then the pin is bumped and the shim and
  bindings are regenerated.
- **Rune revision and zero-patch rule: shared.** The PC root `Cargo.toml`,
  `jpdict-ui/Cargo.toml` and Android `rune_overlay/Cargo.toml` must pin the
  same `anomalyco/rune` rev. Rune ships zero vendored crates and requires no
  `[patch.crates-io]` entries in downstream workspaces, so all manifests keep
  the patch set empty; `tools/check_rune_pin.sh` enforces this inside the sync
  check.
- **One corpus, one shared docs tree.** The pipeline invariants under
  `docs/pipeline/` and the conformance format/tolerances live in the PC repo;
  Android keeps its conformance README pointing at the generated `PIN.txt`
  and does not fork the prose.

## Consequences

- A pipeline or data/state bug is fixed once in `jpdict-core` and reaches
  both hosts after the Android pin bump — no parallel Kotlin/Rust copies to
  drift. Parity bugs add a case to the PC conformance corpus; the mobile copy
  is refreshed by the sync script.
- A native-core, model, font, pitch, or shared-asset change must land in the
  Android repo first; the PC mirror and its CI fail until it does. A
  `jpdict-core` change must land in PC first, then its rev pin is bumped in
  Android.
- Platform shells stay deliberately small: Android keeps CameraX/accessibility
  capture, JNI lifecycle, IME insets and keycodes; PC keeps KWin/ScreenShot2
  capture, windowing, file dialogs and desktop key mapping. Both consume the
  same `jpdict-ui` rendering and `jpdict-core` state.
- No shared repo or git submodule is introduced: the two-way mirrors and pin
  checks are enforced automatically by pre-commit hooks and CI.
- The Rune `dev` revision is never rewritten while pre-release; both
  manifests move together and its vendored Kotlin bindings and licence/notice
  bundle are refreshed with the rev.
