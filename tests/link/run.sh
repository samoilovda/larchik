#!/bin/sh
# Checks the program that sends files between devices, on this Mac and on loopback only: its own tests, then two and three
# programs together, and a stranger that breaks the rules. Needs Python 3 and nothing else. Names of tests may follow.
set -eu
root=$(cd "$(dirname "$0")/../.." && pwd)
PATH="$HOME/.rustup/toolchains/stable-aarch64-apple-darwin/bin:$PATH"
# Apart from build/rust-link: the switch for tests must not get into what is shipped.
export PATH CARGO_TARGET_DIR="$root/build/rust-link-test"
cd "$root/link"
cargo test -q --locked --features test
# As on Windows, where files are found by their paths each time.
cargo test -q --locked --features test,plain store::
cargo build --release -q --locked --features test
# As the addon on Android has it. tests/link/host.py loads it.
cargo rustc --release -q --locked --features test --lib --crate-type cdylib
exec python3 -B "$root/tests/link/run.py" "$CARGO_TARGET_DIR/release/larchik-link" "$root/build/link-test" "$@"
