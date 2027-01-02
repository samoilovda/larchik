# Licences

Larchik's own code is under the [MIT licence](LICENSE). These parts are not:

| Part | Where | Licence |
|---|---|---|
| 7-Zip 26.07 by Igor Pavlov | `third_party/7zip`, a submodule of [ip7z/7zip](https://github.com/ip7z/7zip) | GNU LGPL 2.1 or later; some files BSD |
| Its RAR decoder, from unRAR by Alexander Roshal | the same | GNU LGPL with the unRAR restriction, see below |
| Changes to 7-Zip, made in December 2026 | `native/patches` | GNU LGPL 2.1 or later, as 7-Zip itself |
| Letter frequencies and sample file names, counted from [wordfreq](https://github.com/rspeer/wordfreq) by Robyn Speer | `app/src/main/resources/names.models`, `app/src/test/resources/names.tsv` | CC BY-SA 4.0 |
| [lopdf](https://github.com/J-F-Liu/lopdf) 0.48, used by the separate PDF program | `pdf/Cargo.lock` | MIT |
| [resvg and usvg](https://github.com/linebender/resvg) 0.51, used by the same program to draw SVG | `pdf/Cargo.lock` | Apache 2.0 or MIT |
| [ring](https://github.com/briansmith/ring) 0.17, with parts of BoringSSL, and [rustls](https://github.com/rustls/rustls) 0.23, used by the program that sends files between devices | `link/Cargo.lock` | ISC, Apache 2.0; MIT |
| Other Rust crates, Kotlin, AndroidX, Jetpack Compose, Material Icons | fetched when building | MIT, Apache 2.0, BSD, zlib and the like |

The full texts are in [licenses.txt](app/src/main/assets/licenses.txt), and the app shows them under "About". Those of the addon Safe are in [its own file](safe/src/main/assets/licenses.txt) inside its APK.

**The unRAR restriction.** The code of the RAR decoder may not be used to develop a RAR (WinRAR) compatible archiver. Larchik only unpacks RAR.

**7-Zip in the APK** is a separate program, `lib7zz.so`, which the app starts as any program is started; it is not linked with the app. Its complete source is the submodule plus the patches, and `native/build-7zz.sh` builds it, so you can change it and put your own in its place.
