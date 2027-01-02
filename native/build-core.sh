#!/bin/sh
# Builds the Rust core (7z, ZIP, tar) for Android as libcore.so: a program, named so that Android installs it.
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
. "$root/native/env.sh"
rust_env rust "$api"
cd "$root/core"
cargo build --release --locked --target aarch64-linux-android
mkdir -p "$root/app/src/main/jniLibs/arm64-v8a"
cp "$CARGO_TARGET_DIR/aarch64-linux-android/release/archiver-core" "$root/app/src/main/jniLibs/arm64-v8a/libcore.so"
ls -l "$root/app/src/main/jniLibs/arm64-v8a/libcore.so"
