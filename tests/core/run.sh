#!/bin/sh
# Checks the Rust core on this Mac: its own tests, then against 7-Zip built from the same sources as the app's.
# rescue.py checks recovery data and carving on damaged files.
set -eu
root=$(cd "$(dirname "$0")/../.." && pwd)
PATH="$HOME/.rustup/toolchains/stable-aarch64-apple-darwin/bin:$PATH"
export PATH CARGO_TARGET_DIR="$root/build/rust"
cd "$root/core"
# On their own lines: in an && list a failure does not stop the script, and an old build gets tested.
cargo test -q
cargo build --release -q
# The engine of the addon "Safe" is the same program built with other commands.
CARGO_TARGET_DIR="$root/build/rust-safe" cargo test -q --features safe safe::
CARGO_TARGET_DIR="$root/build/rust-safe" cargo build --release -q --features safe
if [ ! -x "$root/build/7zz-mac/7zz" ]; then
  mkdir -p "$root/build/7zz-mac"
  make -C "$root/third_party/7zip/CPP/7zip/Bundles/Alone2" -j8 -f ../../cmpl_mac_arm64.mak O="$root/build/7zz-mac" > "$root/build/7zz-mac/build.log" 2>&1
fi
python3 "$root/tests/core/compare.py" "$CARGO_TARGET_DIR/release/archiver-core" "$root/build/7zz-mac/7zz" "$root/build/compare"
python3 "$root/tests/core/revise.py" "$CARGO_TARGET_DIR/release/archiver-core" "$root/build/7zz-mac/7zz" "$root/build/compare"
python3 "$root/tests/core/grep.py" "$CARGO_TARGET_DIR/release/archiver-core" "$root/build/7zz-mac/7zz" "$root/build/compare"
python3 "$root/tests/core/rescue.py" "$CARGO_TARGET_DIR/release/archiver-core" "$root/build/compare"
python3 "$root/tests/core/safe.py" "$root/build/rust-safe/release/archiver-core" "$root/build/compare"
