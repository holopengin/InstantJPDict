# 0003 — Shared Rune UI, theme and host seams

Status: accepted · 2026-12-17

## Context

Both hosts render Rune UI: the Android app's OCR overlay and app screens run
inside `librune_overlay.so`, and the PC app links Rune directly. Duplicating
the overlay, lookup cards, alternatives, neighbour strip, app panels and
theming in two crates produced styling drift and parity gaps (pitch line,
rich entry cards, ruby rendering, source tints, loading states, panel
placement, exact glyph colours, licence attribution). Rune is pinned to a
pre-release `dev` revision; its Kotlin bindings must match the Rust pin
exactly, and Rune ships zero vendored crates so downstream workspaces carry no
`[patch.crates-io]` entries.

## Decision

**One shared UI crate, `jpdict-ui`, in the PC workspace owns the Rune UI for
both platforms; hosts provide only Rune runtime/surface and platform-I/O
seams.**

1. **`jpdict-ui` composition.** The crate depends on `jpdict-core`
   (`default-features = false`) and the pinned Rune revision, and is free of
   `jni`, `winit`, `rfd`, `zbus`, filesystem, database and network code. It
   owns:
   - the visual system: mobile-derived theme tokens, colours, radii,
     typography and component styles (light/dark app surfaces, always-dark
     overlay), with glyph colours fixed to the mobile values (`#FF7777` OCR,
     `#FFA500` tree text, `#FFFF00` highlight, pure red diff)
   - shared widgets (buttons, switches, radios, sliders, chips, cards,
     sections, text fields, progress, modals, toasts, disclosure, FAB)
   - the lookup entry renderer: headword/reading/ruby, pitch line, tags,
     sense groups, examples, tables, citations, deinflection, bookmark/copy
   - the overlay composition: glyph world/hit testing, diff view, lookup
     and alternatives sheets/columns, neighbour strip, status/progress/toast,
     manual-correction field and panel placement seam styles
   - the generic app-screen node renderer and models used by home/settings,
     catalog, manager, bookmarks, licences, gamepad, debug and manual lookup;
     platform hosts build the node trees over shared data/settings and inject
     platform-specific rows (moving the builders into Rust remains a
     follow-up)
2. **Shared data and state.** All displayed state comes from `jpdict-core`
   (ADR 0002): the shared overlay session state machine owns lookup/selection/
   panels/cache/navigation updates; hosts translate input events into core
   actions and apply core effects. Pure screen-text layout and glyph fitting
   live in the core, not in per-platform Kotlin/Rust builders.
3. **Host seams stay thin and platform-owned.**
   - **Android:** `rune_overlay` is the JNI/Rune host cdylib. It owns
     RuneView/surface lifecycle, the surface-epoch preempt guard, translucency
     and screenshot upload (`Rgba` pixels, not PNG), IME insets/safe area,
     Android keycodes, CameraX/accessibility/Share capture and MediaProjection
     image delivery. `nav_graph_core` exposes the core data/state API through
     UniFFI; the vendored `dev.rune.*` Kotlin bindings must match the Rune rev.
   - **PC:** the `instantjpdict` binary owns KWin/ScreenShot2 capture, window
     creation/options, drag-and-drop, `rfd` pickers, desktop key mapping,
     hotkeys and child-process glue. It links `jpdict-ui` and
     `jpdict-core` directly and drives them through the same shared models
     and actions.
   - Platform-only rows (camera FAB, accessibility enable/denial note,
     Android intents) are injected into shared app-screen builders by the
     host.
4. **Shared canonical fonts and attribution.** Both hosts register the
   canonical mirrored Noto Sans JP / Noto Serif JP faces from `fonts/` (no
   platform font fallback); the shared licence bundle attributes Rune (MIT),
   its bundled OFL fonts and its complete transitive closure, plus the shared
   fonts and dictionary data. The mobile licence tree is mirrored to PC, and
   the Rune pin and zero-patch rule are verified by `tools/check_rune_pin.sh`.

## Consequences

- UI fixes and screen work land once in `jpdict-ui`; Android consumes the
  crate through `rune_overlay` at the pinned PC rev, PC links it in the
  workspace. Hosts only implement the seams they actually differ on.
- The Rune revision in the PC root `Cargo.toml` and `jpdict-ui/Cargo.toml`
  and Android `rune_overlay/Cargo.toml`, the required empty
  `[patch.crates-io]` set, and the vendored `dev.rune.*` Kotlin files must
  move together; a drift fails `tools/check_rune_pin.sh`.
- Legacy per-platform overlay/dialog/result builders and duplicated theme
  constants are removed as their shared implementations replace them; they
  are not kept as fallbacks.
- Adding a platform capability that needs shared presentation (e.g. a new
  panel) adds it to `jpdict-ui` and the core action/effect surface, not to a
  platform-specific view.
