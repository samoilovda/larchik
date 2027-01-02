#!/bin/sh
# Builds the official 7-Zip console program (7zz, all formats) for Android as lib7zz.so.
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
. "$root/native/env.sh"
out="$root/native/build/arm64"
cd "$root/third_party/7zip"
for patch in "$root"/native/patches/*.patch; do git apply --reverse --check "$patch" 2>/dev/null || git apply "$patch"; done
mkdir -p "$out" "$root/app/src/main/jniLibs/arm64-v8a"
cd "$root/third_party/7zip/CPP/7zip/Bundles/Alone2"
make -j"$(getconf _NPROCESSORS_ONLN)" -f ../../cmpl_clang_arm64.mak O="$out" \
  CC="$bin/aarch64-linux-android$api-clang" CXX="$bin/aarch64-linux-android$api-clang++" \
  CFLAGS_WARN_WALL="-Wall -Wextra" LIB2="-ldl" \
  LDFLAGS_STATIC="-static-libstdc++ $pages -s" > "$out/build.log" 2>&1 || { tail -30 "$out/build.log"; exit 1; }
"$bin/llvm-strip" -o "$root/app/src/main/jniLibs/arm64-v8a/lib7zz.so" "$out/7zz"
ls -l "$root/app/src/main/jniLibs/arm64-v8a/lib7zz.so"
