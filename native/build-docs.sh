#!/bin/sh
# Android only installs the PDF program alongside the libraries if it has a library name.
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
. "$root/native/env.sh"
rust_env rust-docs "$api"
cd "$root/pdf"
cargo build --offline --release --locked --target aarch64-linux-android
mkdir -p "$root/app/src/main/jniLibs/arm64-v8a"
cp "$CARGO_TARGET_DIR/aarch64-linux-android/release/larchik-docs" "$root/app/src/main/jniLibs/arm64-v8a/libdocs.so"
ls -l "$root/app/src/main/jniLibs/arm64-v8a/libdocs.so"
