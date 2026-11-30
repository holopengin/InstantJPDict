# Rune overlay spike

Branch: `experiment/rune-overlay`, based on `e9b389d` (`v1.0.0-rc16`). No RC is
cut from this branch.

Install identity (temporary): `com.holopengin.instantjpdict.rune`, version
`1.0.0-rc16-rune`, label **InstantJPDict Rune**. The release build on this
branch always uses that id and label — even if it is tagged or built with
`-Ptagged` — so it installs beside the rc16 release and cannot update it. The
debug build is `com.holopengin.instantjpdict.rune.debug` / **InstantJPDict Rune
Debug**. Enable the accessibility service once for the new id. Set
`runeExperiment = false` in `app/build.gradle.kts` to restore the normal
tagged/dev identity logic.

The goal was to replace the accessibility overlay's Android results panel with
a Rune-rendered one, keep the service as the owner of OCR/dictionary state, and
find out whether `dev.rune.RuneView` can live in the service's
`TYPE_ACCESSIBILITY_OVERLAY` window.

## What is in the branch

- `rune_overlay/` — a `cdylib` pinned to Rune `353829be7e704f6df380a6159103a0918a080690`,
  with the eight-crate `[patch.crates-io]` table copied from InstantJPDictPC.
  It uses `rune::android_main!`, renders the word/entry/close panel, and exposes
  two JNI functions (`nativeSetPanel`, `nativeTakeCloseRequest`).
- `RuneOverlayHost.kt` — adds `dev.rune.RuneView` to the service's
  `WindowManager` window. The window is bottom-anchored, 420 dp tall (capped at
  62% of the display), `FLAG_NOT_FOCUSABLE`, and uses the accessibility-service
  context. It falls back to `OcrOverlayView` if the library or window fails.
- `OcrAccessibilityService` — `RUNE_OVERLAY_ENABLED` selects the Rune path. The
  service still captures the screen, runs `recognizePage`, installs the lines
  into `OcrOverlayStateController`, looks up the first Japanese run, and sends
  the surface word plus up to four entry summaries over JNI. Rune never opens
  the database or the OCR engine.
- `app/proguard-rules.pro` — keeps `dev.rune.**`; Rune resolves `RuneView`'s
  methods by name from JNI.
- `rune_overlay/build_rune_overlay.sh` — rebuilds the arm64 `.so`, asserts 16 KB
  LOAD alignment, strips, and copies it to `jniLibs`.

- `app/build.gradle.kts` — the temporary `.rune` install identity (see above)
  and `-PemulatorAbi=x86_64` for local emulator runs. Release builds pass no
  emulator property and still ship `arm64-v8a` only.

## What worked (Android 15 / API 35 emulator, 1080x2400, 420 dpi)

| Check | Result |
| --- | --- |
| Window token / hosting | `TYPE_ACCESSIBILITY_OVERLAY` from the service context hosts `RuneView`; no `BadTokenException`, no Activity needed. `mHasSurface=true`. |
| SurfaceView | Rune's surface renders in the overlay. Window frame is `fillx1102` at `gravity=BOTTOM` in portrait and `fillx669` in landscape. |
| Data bridge | Real OCR → dictionary lookup → JNI → Rune. The panel showed `日本語 [にほんご] — Japanese language ... (Test JMdict)` and `日本 [にほん] — Japan ...`. Rune rendered the Japanese via Android system-font fallback. |
| Taps | The Rune close target removes the window (`overlay closed (rune close target)`). |
| Touch pass-through | Tapping the app's `EN → JP` control above the panel switched the app; the panel stayed. The window is only the panel rectangle. |
| Input focus | With `FLAG_NOT_FOCUSABLE`, `mCurrentFocus` stayed on `ManualLookupActivity` before and after showing the panel. |
| Layout | Portrait 420 dp / 1102 px; landscape capped at 669 px (62% of 1080). Long entries wrap (`.wrap()`), so text no longer runs off the right edge. |
| Lifecycle | Show → close → show recreated the window; rotation closes it (`overlay closed (rotation)`); no duplicate windows. |
| Service restart | `am force-stop` + rebind recreated the process, service and overlay without a crash. |
| A11y tree | `RuneView` exposes a virtual tree: 4 children, text nodes `isScreenReaderFocusable=true` with `ACTION_ACCESSIBILITY_FOCUS`; the close button exposes `ACTION_CLICK` and `ACTION_ACCESSIBILITY_FOCUS`. |
| TalkBack, window level | With `FLAG_NOT_FOCUSABLE`, TalkBack stays in the app window. With a focusable window (`flags=0`), the overlay becomes active and TalkBack's accessibility-focused window switches to it. |
| Packaging | arm64 `.so` is 23 MB stripped; release APK is 68 MB (rc16 was ~38 MB). Every LOAD segment is 0x4000-aligned. |

Screenshots and the filtered log are beside this file:
[portrait](portrait.png), [pass-through](passthrough.png),
[landscape](landscape.png), [service restart / no match](restart.png),
[TalkBack on the old focusable overlay](talkback-old-overlay.png),
[logcat](logcat.txt).

## What did not work, and the gaps

1. **TalkBack vs. no focus theft is a direct trade-off.** A
   `TYPE_ACCESSIBILITY_OVERLAY` window that is `FLAG_NOT_FOCUSABLE` is not the
   active window, and TalkBack's traversal did not enter it even though
   `RuneView` returned a valid node tree. Making the window focusable moved
   TalkBack's a11y focus into it, but `mCurrentFocus` moved to the overlay too —
   the app underneath lost input focus. The old `OcrOverlayView` is focusable
   and has the same behaviour (the TalkBack screenshot shows its green root
   border). There is no window flag combination in this spike that gives
   TalkBack reachability and keeps input focus with the app.

2. **The Rune close button is not `screenReaderFocusable`.** Rune's
   `RuneView.applyNodeFlags` only applies the flags for `TextView`, `View` and
   `ImageView`; a `Button` is skipped. The node still has `ACTION_CLICK` and
   `ACTION_ACCESSIBILITY_FOCUS`, but TalkBack's grouping can skip it. This is a
   Rune-side fix (include `android.widget.Button`, or set the flag from
   `nativeA11yNodeFlags` for every node).

3. **A11y tree sync can lag the first frame.** The 1.5 s dump after a show had
   4 children in portrait, but `children=0` after a rotation or a fresh service
   start; the nodes appeared later. TalkBack may query before Rune's adapter has
   pushed its first tree.

4. **IME / selection was not exercised.** The panel has no text input. Rune's
   `InputConnection`, composing region and selection handle code paths were not
   reached. A focusable window would be needed for the IME, which brings back
   the focus-theft problem above; `FLAG_NOT_FOCUSABLE` means Rune's text fields
   cannot take the IME in this host.

5. **The Android screen-text (#106) route is not in the Rune path.** This spike
   installs `recognizePage` lines directly. The tree route, glyph overlay and
   tap-to-select behaviour remain in `OcrOverlayView`; only the results panel is
   replaced. The word is chosen automatically (first Japanese run), because the
   Rune panel has no glyph-tap UI yet.

6. **Attribution.** Rune is MIT and the five `dev.rune` Kotlin files are copied
   from the Rune checkout. The license bundle still needs a Rune notice and the
   Rust closure entry before this leaves the experiment branch.

7. **Not verified on the Pixel 7a.** The device was unreachable for the whole
   run (`192.168.3.34` did not answer, port `36635` refused, and the tailnet
   node had been offline for two days). Per the request, the checks above were
   run on an x86_64 Android 15 emulator instead. Hardware checks still needed:
   the same touch/close/focus test over another app, TalkBack with the real
   Pixel build, a real service restart, and the actual OCR/dictionary data.

## Commands used for the emulator run

```sh
# x86_64 build (emulator only; the arm64 .so is committed)
./gradlew :app:assembleDebug -PemulatorAbi=x86_64 \
  -x buildNavGraphCore -x verifyJniLibAlignment

# enable the service, then toggle once more to make the second connect the capture
adb shell settings put secure enabled_accessibility_services \
  com.holopengin.instantjpdict.debug/com.holopengin.instantjpdict.OcrAccessibilityService
adb shell settings delete secure enabled_accessibility_services
adb shell settings put secure enabled_accessibility_services \
  com.holopengin.instantjpdict.debug/com.holopengin.instantjpdict.OcrAccessibilityService
```

The first connect after an install is deliberately not an activation in the
service; the toggle above produces the second connect that captures.

## Recommendation

The window/SurfaceView/JNI shape is feasible and worth keeping for the next
round. The blocker is not Rune's renderer: it is the focus model. Decide first
whether the overlay must be TalkBack-reachable. If it must, a focusable window
(and the focus/IME consequences) is the only path this spike found; if it must
not steal focus, the panel stays non-focusable and TalkBack cannot reach it
through the normal traversal.
