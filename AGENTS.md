# AGENTS.md

## Agent skills

### Issue tracker

GitHub Issues via `gh` CLI. See `docs/agents/issue-tracker.md`.

### Triage labels

Default canonical labels (`needs-triage`, `needs-info`, `ready-for-agent`, `ready-for-human`, `wontfix`). See `docs/agents/triage-labels.md`.

### Domain docs

Single-context (one `CONTEXT.md` + `docs/adr/` at repo root). See `docs/agents/domain.md`.

## Builds delivered to the maintainer

**Default: the release build.**

```
./gradlew :app:assembleRelease
# -> app/build/outputs/apk/release/app-release.apk
```

It is R8-minified + resource-shrunk, native debug symbols stripped
(`keepDebugSymbols` is off unless `-PkeepNativeDebugSymbols` is passed), and
signed with the maintainer's release key when
`~/.config/instantjpdict/keystore.properties` exists (keystore at
`~/keys/instantjpdict-release.p12`; the password manager holds the backup and
password). Without that file the build falls back to the debug key and warns
on the console — never hand a fallback build to testers as a release. The
debug→release signing switch was one-way: installs signed with the old debug
key needed one uninstall/reinstall. Verify any artifact with
`~/android-sdk/build-tools/36.0.0/apksigner verify --print-certs <apk>`.
Expected size ~38 MB. Give the maintainer a bare, short URL named by the short
commit hash (no markdown link), e.g.
`http://100.112.14.102:8001/<short-sha>.apk`.

**Release tags come from master.** Bump `versionName`/`versionCode` in a commit
on master, tag that commit (`vX.Y.Z-rcN`), and push both. Every release tag must
be an ancestor of master, so a master build installs over the latest release
instead of being a version downgrade. `release/*` branches are optional; if one
is cut, merge it back into master so the tagged commit lands in master's
history. Version bumps happen only with tags — between tags master keeps the
last released version.

**Untagged commits build as a dev app.** `HEAD` without an exact tag assembles
as `com.holopengin.instantjpdict.dev` with a `-dev` version suffix and an
"InstantJPDict Dev" label, so a test build installs alongside a normal install
instead of colliding with it (separate signature and data; the accessibility
service has to be enabled for each). Only a tagged commit builds as
`com.holopengin.instantjpdict`. `-Pdev` / `-Ptagged` pin the decision and skip
the git check; the check runs again at execution time, so a stale configuration
cache cannot ship the wrong id. Debug builds are always `.debug`. The static
camera shortcut is generated per variant from `app/shortcuts.xml.template` — an
`<intent>` takes only a literal package, so it cannot be shared across ids.

Build a debug or benchmark variant only when there is a real reason (native
symbol triage, a benchmark run, or a bug that only reproduces outside R8), and
say why when you deliver it. See #90 for the size history behind this choice.

## Shared Rust core, assets and conformance corpus

`app/src/main/cpp/{ppocr_ncnn_core,kana_size_core}.{h,cpp}`, the
`PP-OCRv6_small_ncnn/` and `kana_size/` models, the shared pipeline assets,
the canonical overlay fonts (`assets/fonts/*.ttf`), the bundled pitch
dictionary (`assets/dictionaries/`) and the `assets/licenses/` tree are
mirrored byte-for-byte into InstantJPDictPC. The check script lives in the PC
repo (`tools/sync_ppocr_core.sh`), and the PreCommit hook here calls it when
a sibling checkout exists; it also checks the shared Rune pin and zero-patch
rule (`tools/check_rune_pin.sh`) and verifies the PC → mobile conformance copy.

```
cd /path/to/InstantJPDictPC
tools/sync_ppocr_core.sh --check /path/to/InstantJPDict
```

The mobile repo is the source of truth for the native cores, models, fonts,
pitch dictionary and shared licence tree; the PC repo is the source of truth
for `jpdict-core`, the shared Rune UI crate `jpdict-ui`, the Rune revision
(pinned in `rune_overlay/Cargo.toml` at the same rev as the PC root and
`jpdict-ui` `Cargo.toml`, with no `[patch.crates-io]` entries because Rune
ships zero vendored crates), and the shared conformance corpus
(`tests/conformance/cases` + `images`, mirrored into
`app/src/test/resources/conformance/` with `PIN.txt`). Land native-core/asset
changes here first; PC conformance changes are copied here by
`sync_ppocr_core.sh --update`. `nav_graph_core/Cargo.toml`/`Cargo.lock` pin
`jpdict-core` to a PC git rev — bump it after a PC core change lands.

## Shim bindings (generated)

`app/src/main/java/uniffi/nav_graph_core/nav_graph_core.kt` is generated from the
`nav_graph_core` crate. After regenerating it, run
`tools/patch_uniffi_string_sanitise.py`: it re-applies the #106 lone-surrogate
sanitiser in `FfiConverterString.toUtf8`. Without it, one malformed app string
(an accessibility node's text, or a slice of one) crashes any Rust call that
takes a string. The script is idempotent and is the only owner of that patch.
