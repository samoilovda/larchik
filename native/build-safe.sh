#!/bin/sh
# Builds the engine of the addon "Safe" for Android as libsafe.so: the Rust core with the feature "safe".
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
. "$root/native/env.sh"
rust_env rust-safe "$api"
cd "$root/core"
cargo build --release --locked --features safe --target aarch64-linux-android
mkdir -p "$root/safe/src/main/jniLibs/arm64-v8a"
cp "$CARGO_TARGET_DIR/aarch64-linux-android/release/archiver-core" "$root/safe/src/main/jniLibs/arm64-v8a/libsafe.so"
ls -l "$root/safe/src/main/jniLibs/arm64-v8a/libsafe.so"
