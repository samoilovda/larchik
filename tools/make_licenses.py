"""Collects the licences the app shows. Usage: make_licenses.py   Needs the submodule and `cargo fetch`.

Writes app/src/main/assets/licenses.txt: "=== title" lines, each followed by its text.
"""
import json, os, re, subprocess
from pathlib import Path

root = Path(__file__).resolve().parent.parent
env = dict(os.environ, PATH=f"{Path.home()}/.rustup/toolchains/stable-aarch64-apple-darwin/bin:" + os.environ["PATH"])
cargo = lambda *a: subprocess.run(["cargo", *a, "--manifest-path", str(root / "core/Cargo.toml")], env=env, capture_output=True, text=True, check=True).stdout
used = {tuple(l.split()[:2]) for l in cargo("tree", "-e", "normal", "--target", "aarch64-linux-android", "--prefix", "none").splitlines() if l.strip()}
packages = [p for p in json.loads(cargo("metadata", "--format-version", "1"))["packages"] if (p["name"], "v" + p["version"]) in used and p["source"]]


def read(path): return path.read_text("utf-8-sig", "replace").replace("\r\n", "\n").strip()


def licence(package):
    """The shortest one: a choice of licences is ours to make."""
    files = [f for f in sorted(Path(package["manifest_path"]).parent.iterdir()) if re.match(r"(?i)(licen[sc]e|copying)", f.name) and f.is_file()]
    if not files: raise SystemExit(f"no licence text: {package['name']} {package['license']}")
    if " AND " in (package["license"] or ""): return "\n\n".join(map(read, files))
    return min(map(read, files), key=len)


doc = root / "third_party/7zip/DOC"
apache = max((read(f) for p in packages for f in Path(p["manifest_path"]).parent.glob("LICENSE-APACHE*")), key=len)
sections = [
    ("Larchik", "Source code: https://github.com/samoilovda/larchik\n\n" + read(root / "LICENSE")),
    ("7-Zip 26.07", "Copyright (C) 1999-2026 Igor Pavlov. Source code: https://www.7-zip.org\n"
     "Larchik runs it as a separate program, changed so that the app can choose the encoding of file names. The changes and the way to build it are in native/ of the source code of Larchik.\n\n"
     + "\n\n".join(read(doc / f) for f in ("License.txt", "unRarLicense.txt", "copying.txt"))),
    ("Letter frequencies: wordfreq", "Counted from the data of wordfreq by Robyn Speer, https://github.com/rspeer/wordfreq\n"
     "The data and the counts made from it are under CC BY-SA 4.0: https://creativecommons.org/licenses/by-sa/4.0/"),
    ("Kotlin, coroutines, AndroidX, Jetpack Compose, Material Icons", apache),
]
same = {}
for p in packages: same.setdefault(licence(p), []).append(f"{p['name']} {p['version']}")
sections += sorted((", ".join(names), text) for text, names in same.items())
sections.append(("Rust standard library", "Copyright (c) The Rust Project Contributors. MIT OR Apache-2.0, the text of the latter is above."))
out = root / "app/src/main/assets/licenses.txt"
out.parent.mkdir(exist_ok=True)
out.write_text("".join(f"=== {title}\n{text}\n" for title, text in sections))
print(len(packages), "crates,", len(sections), "sections,", out.stat().st_size, "bytes")
