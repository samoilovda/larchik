#!/bin/sh
# Builds the engine of the addon "Safe" for Android as libsafe.so: the Rust core with the feature "safe".
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
sdk=${ANDROID_HOME:-$HOME/Library/Android/sdk}
bin=$(ls -d "$sdk"/ndk/28.2.13676358/toolchains/llvm/prebuilt/*/bin | head -1)
# Homebrew's Rust comes first in PATH and has no Android library.
PATH="$HOME/.rustup/toolchains/stable-aarch64-apple-darwin/bin:$PATH"
export PATH CARGO_TARGET_DIR="$root/build/rust-safe"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$bin/aarch64-linux-android29-clang"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"
cd "$root/core"
cargo build --release --locked --features safe --target aarch64-linux-android
mkdir -p "$root/safe/src/main/jniLibs/arm64-v8a"
cp "$CARGO_TARGET_DIR/aarch64-linux-android/release/archiver-core" "$root/safe/src/main/jniLibs/arm64-v8a/libsafe.so"
ls -l "$root/safe/src/main/jniLibs/arm64-v8a/libsafe.so"
