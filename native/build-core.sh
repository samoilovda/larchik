#!/bin/sh
# Builds the Rust core (7z, ZIP, tar) for Android as libcore.so: a program, named so that Android installs it.
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
sdk=${ANDROID_HOME:-$HOME/Library/Android/sdk}
bin=$(ls -d "$sdk"/ndk/28.2.13676358/toolchains/llvm/prebuilt/*/bin | head -1)
# Homebrew's Rust comes first in PATH and has no Android library.
PATH="$HOME/.rustup/toolchains/stable-aarch64-apple-darwin/bin:$PATH"
export PATH CARGO_TARGET_DIR="$root/build/rust"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$bin/aarch64-linux-android29-clang"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"
cd "$root/core"
cargo build --release --locked --target aarch64-linux-android
mkdir -p "$root/app/src/main/jniLibs/arm64-v8a"
cp "$CARGO_TARGET_DIR/aarch64-linux-android/release/archiver-core" "$root/app/src/main/jniLibs/arm64-v8a/libcore.so"
ls -l "$root/app/src/main/jniLibs/arm64-v8a/libcore.so"
