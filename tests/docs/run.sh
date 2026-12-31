#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
PATH="$HOME/.rustup/toolchains/stable-aarch64-apple-darwin/bin:$PATH"
export PATH CARGO_TARGET_DIR="$PWD/build/rust-docs"
cargo test --offline --locked --manifest-path pdf/Cargo.toml -q
cargo build --offline --locked --release --manifest-path pdf/Cargo.toml -q
swiftc -module-cache-path "$PWD/build/docs-swift-cache" tests/docs/check.swift -o build/docs-check
python3 tests/docs/compare.py
native/build-docs.sh
lib=app/src/main/jniLibs/arm64-v8a/libdocs.so
printf 'libdocs.so gzip -9 bytes: '
gzip -9 -c "$lib" | wc -c
./gradlew testDebugUnitTest --tests '*.DocsTest' --tests '*.ScanTest' --offline -q
