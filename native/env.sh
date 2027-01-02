# Sourced by the build-*.sh scripts after they set root. The NDK version and the API levels are set here and nowhere else.
ndk=28.2.13676358
api=29
# What goes into the addon Bridge.
api_link=30
sdk=${ANDROID_HOME:-$HOME/Library/Android/sdk}
bin=$(ls -d "$sdk"/ndk/$ndk/toolchains/llvm/prebuilt/*/bin | head -1)
# For devices with 16 KB pages; a linker option.
pages=-Wl,-z,max-page-size=16384
# No paths of this machine in the programs: they name its owner.
paths="--remap-path-prefix=$HOME/.cargo=/cargo --remap-path-prefix=$HOME/.rustup=/rustup --remap-path-prefix=$root=/larchik"

# rust_env TARGET_DIR API: cargo for Android, building into build/TARGET_DIR.
rust_env() {
  # Homebrew's Rust comes first in PATH and has no Android library.
  PATH="$HOME/.rustup/toolchains/stable-aarch64-apple-darwin/bin:$PATH"
  export PATH CARGO_TARGET_DIR="$root/build/$1"
  export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$bin/aarch64-linux-android$2-clang"
  export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=$pages $paths"
}
