#!/usr/bin/env python3
"""Generate the Rust half of the bundled-licence bundle (#70).

Two Rust shared libraries ship inside the APK:

  lib/arm64-v8a/libnav_graph_core.so   nav_graph_core  (jpdict-core UniFFI shim)
  lib/arm64-v8a/librune_overlay.so     rune_overlay    (Rune overlay host + Rune)

The crates they link carry their own licences, and most of them
(MIT / Apache-2.0 / MPL-2.0) require their notice and licence text to travel
with the binary. This script enumerates them from the pinned lockfiles and
copies each crate's own licence file out of the crate as Cargo published it —
so the text is the crate's, not a canonical template someone re-typed.

The Rune dependency graph is one git checkout (`github.com/anomalyco/rune`,
including its patched wgpu/winit/naga/parley forks) plus its crates.io
transitive closure. Rune's workspace crates publish no per-crate licence file,
so they fall back to the repository-root `LICENSE`; Rune's repository-root
`THIRD_PARTY_NOTICES.md` (bundled fonts/assets) is copied once for the `rune`
row. A crate that publishes no file at all falls back to the canonical texts in
`licenses/texts/` — MIT/Apache/MPL only, never a guess at another licence; an
unrecognised licence with no file is a hard error.

Outputs (both committed; the build only reads them):

  app/licenses/rust.tsv                                index rows for :app:generateLicenseIndex
  app/src/main/assets/licenses/texts/rust/*            the licence texts themselves

Texts are content-deduplicated: a file byte-identical to one already shipped (or
to a canonical text already in texts/) is referenced rather than copied again, so
the Apache-2.0 template lands in the APK once instead of forty times.

Regenerate:

    python3 tools/gen_rust_license_bundle.py

Requires `cargo` on PATH (the lockfiles and the registry/git sources they
already downloaded are enough; --locked refuses to drift from Cargo.lock).
"""

from __future__ import annotations

import hashlib
import json
import os
import re
import subprocess
import sys
from collections import Counter
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
ASSETS = REPO / "app/src/main/assets"
LICENSE_TEXTS = ASSETS / "licenses/texts"
RUST_TEXTS = LICENSE_TEXTS / "rust"
RUST_TSV = REPO / "app/licenses/rust.tsv"
TARGET = "aarch64-linux-android"

# Root crate directory | root package name | shared library the closure builds into
# | lockfile label (relative to the repo root).
CLOSURES = [
    ("nav_graph_core", "nav_graph_core", "lib/arm64-v8a/libnav_graph_core.so",
     "nav_graph_core/Cargo.lock"),
    ("rune_overlay", "rune_overlay", "lib/arm64-v8a/librune_overlay.so",
     "rune_overlay/Cargo.lock"),
]

RUNE_GIT = "git+https://github.com/anomalyco/rune"

# Crates whose published source carries no licence file. Canonical texts in
# licenses/texts/ cover the SPDX tokens below; anything not listed here and
# missing a licence file is a hard error: shipping a crate with no notice is
# the failure this tool exists to prevent.
TOKEN_FALLBACK = {
    "MIT": "licenses/texts/mit.txt",
    "Apache-2.0": "licenses/texts/apache-2.0.txt",
    "MPL-2.0": "licenses/texts/mpl-2.0.txt",
    "OFL-1.1": "licenses/texts/ofl-1.1.txt",
    "Unicode-3.0": "licenses/texts/unicode-licence-v3.txt",
}

# Per-package notices (already shipped under assets/licenses/notices/).
PACKAGE_NOTICES = {
    "rune": "licenses/notices/rune.txt",
}

LICENSE_FILE_RE = re.compile(r"^(LICEN[CS]E|COPYING|NOTICE)", re.IGNORECASE)
# Inside a crate's `assets/`/`licenses/` folder the file name may carry a
# prefix (Rune's `Inter-LICENSE.txt`, `IBMPlexMono-LICENSE.txt`).
ASSET_LICENSE_FILE_RE = re.compile(r"(LICEN[CS]E|COPYING|NOTICE|OFL)", re.IGNORECASE)

HEADER = """\
# Rust crates compiled into lib/arm64-v8a/libnav_graph_core.so and
# lib/arm64-v8a/librune_overlay.so — GENERATED.
#
# Regenerate with:  python3 tools/gen_rust_license_bundle.py
# Consumed by :app:generateLicenseIndex; the licence texts live under
# app/src/main/assets/licenses/texts/rust/. See docs/licenses.md.
#
# Columns: name | licence | version | licence text file(s) | notice file | provenance
#
# Iteration order is name/version-sorted so regeneration is byte-deterministic.
"""


def cargo_metadata(crate_dir: Path) -> dict:
    cmd = [
        "cargo", "metadata", "--locked", "--format-version", "1",
        "--filter-platform", TARGET,
    ]
    proc = subprocess.run(
        cmd, cwd=crate_dir, capture_output=True, text=True,
        env={**os.environ, "CARGO_NET_OFFLINE": os.environ.get("CARGO_NET_OFFLINE", "0")},
    )
    if proc.returncode != 0:
        sys.exit(f"cargo metadata failed in {crate_dir}:\n{proc.stderr}")
    return json.loads(proc.stdout)


def is_first_party(pkg: dict) -> bool:
    """This project's own crates carry the repo LICENSE, not a third-party notice.

    `jpdict_core` may arrive as a path dependency (side-by-side checkout) or as
    a git dependency pinned to the public InstantJPDictPC repo.
    """
    source = pkg.get("source") or ""
    return not source or source.startswith(
        "git+https://github.com/holopengin/InstantJPDictPC"
    )


def runtime_closure(meta: dict, root_name: str) -> list[dict]:
    """Crates reachable from the root package through `normal` dependencies.

    Build-only and dev-only edges are excluded: they do not contribute code to
    the shared object. (uniffi's `cli` feature does pull its bindgen chain in as
    normal deps for the crate's own `uniffi-bindgen` binary; those are listed too,
    which errs towards attributing more rather than less.)
    """
    by_id = {p["id"]: p for p in meta["packages"]}
    nodes = {n["id"]: n for n in meta["resolve"]["nodes"]}
    roots = [i for i in nodes if root_name in i]
    if len(roots) != 1:
        sys.exit(f"expected exactly one root node matching {root_name!r}, found {roots}")

    seen: set[str] = set()

    def walk(node_id: str) -> None:
        for dep in nodes[node_id]["deps"]:
            if not any(k["kind"] in (None, "normal") for k in dep["dep_kinds"]):
                continue
            if dep["pkg"] not in seen:
                seen.add(dep["pkg"])
                walk(dep["pkg"])

    walk(roots[0])
    crates = [by_id[i] for i in seen if not is_first_party(by_id[i])]
    crates.sort(key=lambda p: (p["name"], p["version"]))
    return crates


def git_root(pkg: dict) -> Path | None:
    """Repository root of a git dependency (nearest ancestor with `.git`)."""
    if not (pkg.get("source") or "").startswith("git+"):
        return None
    d = Path(pkg["manifest_path"]).parent
    for anc in (d, *d.parents):
        if (anc / ".git").exists():
            return anc
    return None


def license_files(pkg: dict) -> list[Path]:
    """Licence files published by the crate, in a deterministic order.

    Top-level files as before, plus a direct `assets/` or `licenses/` folder
    (Rune's crates ship bundled font licences there). Git dependencies whose
    own crate directory carries no file use the repository root (Rune's
    workspace crates all rely on the root MIT LICENSE).
    """
    d = Path(pkg["manifest_path"]).parent
    files: list[Path] = []
    if d.is_dir():
        files += sorted(
            p for p in d.iterdir() if p.is_file() and LICENSE_FILE_RE.match(p.name)
        )
        for sub in ("assets", "licenses"):
            sd = d / sub
            if sd.is_dir():
                files += sorted(
                    p for p in sd.iterdir()
                    if p.is_file() and ASSET_LICENSE_FILE_RE.search(p.name)
                )
    # Rune's own workspace crates ship no licence file beside their Cargo.toml
    # (only optionally `assets/` font licences); their licence is the
    # repository-root LICENSE. Vendored forks under `vendor/` carry their own.
    if not any(p.parent == d for p in files):
        root = git_root(pkg)
        if root is not None:
            for p in sorted(
                p for p in root.iterdir()
                if p.is_file() and LICENSE_FILE_RE.match(p.name)
            ):
                if p not in files:
                    files.append(p)
    return files


def fallback_refs(licence: str) -> list[str] | None:
    """Canonical texts for a no-file crate, or None if any licence is unknown.

    OR alternatives (`MIT OR Apache-2.0`, `MIT/Apache-2.0`) resolve to every
    recognised branch (attributing more, not less); AND expressions require
    every branch to resolve. An unresolvable token fails the run.
    """
    def resolve(expr: str, require_all: bool) -> list[str] | None:
        expr = expr.strip().strip("()")
        tokens = re.split(r"\s+(?:OR|AND)\s+|/", expr)
        refs: list[str] = []
        unknown: list[str] = []
        for tok in tokens:
            tok = tok.strip().strip("()")
            if tok in TOKEN_FALLBACK:
                refs.append(TOKEN_FALLBACK[tok])
            else:
                unknown.append(tok)
        if require_all and unknown:
            return None
        if not refs:
            return None
        return refs

    if " AND " in licence:
        refs: list[str] = []
        for part in licence.split(" AND "):
            got = resolve(part, require_all=True)
            if got is None:
                return None
            refs += got
        return list(dict.fromkeys(refs))
    return resolve(licence, require_all=False)


def sha256_text(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def main() -> None:
    # Merge the two lockfile closures; a crate shared by both is one row.
    crates: dict[tuple[str, str, str], dict] = {}
    locks: dict[tuple[str, str, str], list[str]] = {}
    for crate_dir, root_name, _library, lock_label in CLOSURES:
        meta = cargo_metadata(REPO / crate_dir)
        for crate in runtime_closure(meta, root_name):
            key = (crate["name"], crate["version"], crate.get("source") or "")
            crates[key] = crate
            locks.setdefault(key, [])
            if lock_label not in locks[key]:
                locks[key].append(lock_label)

    # The licence index lists components by name and enforces uniqueness. The
    # two closures resolve a few crates at different versions (for example
    # bytes 1.12.1 in nav_graph_core and 1.12.2 in rune_overlay), so a
    # colliding name carries its version in the display name.
    name_counts = Counter(c["name"] for c in crates.values())

    # Canonical texts already shipped; a crate file identical to one of these is
    # referenced, not copied.
    shared: dict[str, str] = {}
    for path in sorted(LICENSE_TEXTS.glob("*.txt")):
        shared[sha256_text(path.read_text(encoding="utf-8", errors="replace"))] = \
            str(path.relative_to(ASSETS))

    written: list[Path] = []
    written_by_path: dict[Path, str] = {}
    rows: list[list[str]] = []
    problems: list[str] = []

    def store_text(dest: Path, text: str, digest: str) -> str:
        """Write `text` to `dest` unless an identical file is already there."""
        if dest in written_by_path and written_by_path[dest] != digest:
            raise AssertionError(f"text collision at {dest}")
        if dest not in written_by_path:
            dest.parent.mkdir(parents=True, exist_ok=True)
            dest.write_text(text, encoding="utf-8")
            written.append(dest)
            written_by_path[dest] = digest
            shared[digest] = str(dest.relative_to(ASSETS))
        return str(dest.relative_to(ASSETS))

    for key in sorted(crates):
        crate = crates[key]
        name, version = crate["name"], crate["version"]
        licence = crate.get("license") or "UNKNOWN"

        refs: list[str] = []
        files = license_files(crate)
        for lf in files:
            text = lf.read_text(encoding="utf-8", errors="replace")
            digest = sha256_text(text)
            if digest in shared:
                refs.append(shared[digest])
                continue
            dest_name = f"{name}-{lf.name}"
            if (crate.get("source") or "").startswith(RUNE_GIT):
                root = git_root(crate)
                if root is not None and lf.parent == root:
                    # One stable name for the Rune workspace-root LICENSE
                    # (components.tsv / notices reference `rune-LICENSE`).
                    dest_name = f"rune-{lf.name}"
            dest = RUST_TEXTS / dest_name
            if dest in written_by_path and written_by_path[dest] != digest:
                dest = RUST_TEXTS / f"{name}-{version}-{lf.name}"
            refs.append(store_text(dest, text, digest))

        # Rune's repository-root third-party notices travel once with the
        # `rune` row (bundled fonts/assets). Not a licence file, a notice.
        notice = PACKAGE_NOTICES.get(name, "-")
        if name == "rune":
            root = git_root(crate)
            third_party = root / "THIRD_PARTY_NOTICES.md" if root else None
            if third_party is not None and third_party.is_file():
                text = third_party.read_text(encoding="utf-8", errors="replace")
                digest = sha256_text(text)
                if digest not in shared:
                    dest = RUST_TEXTS / "rune-THIRD_PARTY_NOTICES.md"
                    refs.append(store_text(dest, text, digest))
                else:
                    refs.append(shared[digest])

        if not files:
            fallback = fallback_refs(licence)
            if fallback:
                refs.extend(fallback)
            else:
                problems.append(
                    f"{name}-{version} ({licence}): no licence file in the crate and no fallback"
                )

        # A crate labelled exactly Apache-2.0 ships the canonical Apache text
        # as well as its own copy (many crate copies trim the appendix), which
        # LicenseIndexTest enforces for every Apache-2.0 entry.
        if licence.strip() == "Apache-2.0" and \
                "licenses/texts/apache-2.0.txt" not in refs:
            refs.append("licenses/texts/apache-2.0.txt")

        if notice != "-" and not (ASSETS / notice).is_file():
            problems.append(f"{name}-{version}: notice file {notice} does not exist")

        lock_desc = " and ".join(locks[key])
        display_name = name if name_counts[name] == 1 else f"{name}@{version}"
        rows.append([
            display_name,
            licence,
            version,
            ",".join(dict.fromkeys(refs)) or "-",
            notice,
            f"cargo metadata --locked --filter-platform {TARGET} over {lock_desc}",
        ])

    if problems:
        sys.exit("refusing to write an incomplete bundle:\n  " + "\n  ".join(problems))

    # Remove texts that are no longer written (crates or files left the closure).
    keep = {p.resolve() for p in written}
    for stale in sorted(RUST_TEXTS.rglob("*")):
        if stale.is_file() and stale.resolve() not in keep:
            stale.unlink()

    lines = [HEADER]
    for r in rows:
        lines.append("\t".join(r) + "\n")
    RUST_TSV.write_text("".join(lines), encoding="utf-8")

    from_crate = sum(1 for r in rows if any(
        f.startswith("licenses/texts/rust/") for f in r[3].split(",")
    ))
    shared_refs = sum(1 for r in rows for f in r[3].split(",")
                      if not f.startswith("licenses/texts/rust/"))
    print(f"{len(rows)} crates in the closures; {len(written)} distinct licence texts copied "
          f"into {RUST_TEXTS.relative_to(REPO)}; index written to {RUST_TSV.relative_to(REPO)} "
          f"({RUST_TSV.stat().st_size} bytes)")
    print(f"  rows whose text includes the crate's own file : {from_crate}")
    print(f"  references to an already-shipped text         : {shared_refs}")


if __name__ == "__main__":
    main()
