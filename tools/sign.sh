#!/bin/sh
# Signs the built APK with the release key. Usage: tools/sign.sh OUT.apk
# The key is a file outside the project, its password is in the macOS keychain (service "larchik-release").
# Lose either, and no update can be installed over the app any more.
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
key=${LARCHIK_KEY:-$HOME/.android/larchik-release.p12}
tools=$(ls -d "${ANDROID_HOME:-$HOME/Library/Android/sdk}"/build-tools/* | tail -1)
PASS=$(security find-generic-password -s larchik-release -w); export PASS
"$tools/apksigner" sign --ks "$key" --ks-key-alias larchik --ks-pass env:PASS --out "$1" "$root/app/build/outputs/apk/release/app-release.apk"
"$tools/apksigner" verify --print-certs "$1" | grep -E 'DN|SHA-256'
