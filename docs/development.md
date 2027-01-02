# How Larchik is made

[Back to the front page](../README.md) · [По-русски](development.ru.md)

## Parts

| Part | Where | What it does |
|---|---|---|
| Rust core | `core/` | reads 7z, ZIP and tar, creates 7z and ZIP |
| 7-Zip 26.07 | `third_party/7zip`, changed by `native/patches` | reads everything else, RAR included |
| PDF and SVG | `pdf/` | reads, combines and stamps pages, draws SVG with resvg |
| Sending | `link/` | the work with the network in Rust, one for all systems |
| Addons | `bridge/`, `safe/`, `Addons.kt`, `Link.kt` | sending and the engine of the safe, each an APK of its own |
| The app | `app/` | Kotlin and Jetpack Compose: screens, encodings, files, work in the background |

Both cores are separate programs, so an archive that breaks one does not take the app down. The Rust core makes no links and writes nothing outside the target folder.

## Building

You need the Android SDK with the NDK named in `native/env.sh`, JDK 25, and Rust from rustup with the `aarch64-linux-android` target. The scripts are written for a Mac with Apple silicon.

```bash
git clone --recurse-submodules https://github.com/samoilovda/larchik && cd larchik
```
```bash
native/build-7zz.sh && native/build-core.sh && native/build-docs.sh && native/build-link.sh && native/build-safe.sh && ./gradlew assembleRelease
```

The APK is signed with your debug key, so it does not install over the one from the releases.

GitHub repeats these checks on every pull request, apart from those with a phone: `.github/workflows/check.yml`. After a build `python3 tests/gate.py` sees that no test was skipped, that there is no `INTERNET` permission and that the APK is under 10 MB.

Tests: `tests/core/run.sh` checks the Rust core against 7-Zip both ways, with damaged archives among others; `./gradlew testDebugUnitTest` checks the rest, using the Mac’s `zip` and `compress` for desktop ZIP and tar.Z samples. Known limits are listed in the [Russian guide](guide.ru.md#известные-ограничения).
