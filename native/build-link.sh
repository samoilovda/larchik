#!/bin/sh
# Builds the program that sends files between devices: for Android as liblink.so, and for this Mac in build/rust-link/release.
# What it does is in docs/link.md.
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
sdk=${ANDROID_HOME:-$HOME/Library/Android/sdk}
bin=$(ls -d "$sdk"/ndk/28.2.13676358/toolchains/llvm/prebuilt/*/bin | head -1)
# Homebrew's Rust comes first in PATH and has no Android library.
PATH="$HOME/.rustup/toolchains/stable-aarch64-apple-darwin/bin:$PATH"
export PATH CARGO_TARGET_DIR="$root/build/rust-link"
# No paths of this machine in the program.
paths="--remap-path-prefix=$HOME/.cargo=/cargo --remap-path-prefix=$HOME/.rustup=/rustup --remap-path-prefix=$root=/larchik"
# Equal functions once, the addresses to be filled in packed (Android 11 reads that), and no tables for unwinding, which
# a program that stops at a panic does not need: a tenth less together.
small="-C link-arg=-Wl,--icf=all -C link-arg=-Wl,--pack-dyn-relocs=relr -C force-unwind-tables=no"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$bin/aarch64-linux-android30-clang"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384 $small $paths"
export CARGO_TARGET_AARCH64_APPLE_DARWIN_RUSTFLAGS="$paths"
# ring has parts in C and assembler.
export CC_aarch64_linux_android="$bin/aarch64-linux-android30-clang" AR_aarch64_linux_android="$bin/llvm-ar"
cd "$root/link"
cargo build --release --locked --target aarch64-linux-android
cargo build --release --locked
mkdir -p "$root/app/src/main/jniLibs/arm64-v8a"
cp "$CARGO_TARGET_DIR/aarch64-linux-android/release/larchik-link" "$root/app/src/main/jniLibs/arm64-v8a/liblink.so"
ls -l "$root/app/src/main/jniLibs/arm64-v8a/liblink.so" "$CARGO_TARGET_DIR/release/larchik-link"
