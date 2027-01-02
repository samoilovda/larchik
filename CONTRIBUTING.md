# Helping Larchik

Можно писать по-русски. También en español.

**The most useful thing you can send is an archive that opens with wrong names.** Use the form [Wrong names in an archive](https://github.com/samoilovda/larchik/issues/new?template=names.yml). One small file from your country helps more than a hundred lines of code.

## Before you write code

Open an issue first if it is more than a fix. Larchik stays small, and not every good idea goes in.

These do not change:

- **No network in the app.** `INTERNET` belongs only to the addon Bridge. No analytics, no Google services, no new Android permissions.
- **An archive cannot hurt.** The Rust core never writes outside the folder it extracts to and never makes links.
- **`unsafe`** is allowed only in `core/src/time.rs`, `pdf/src/limit.rs` and `link/src/sys.rs`.
- **No file is lost.** A file is replaced or deleted only after a question. Folders are deleted with `File.sweep()`, because Kotlin's `deleteRecursively()` follows links.
- **Every text is in three languages:** `values`, `values-ru` and `values-es` in `app/src/main/res`. If you do not speak one of them, say so in the pull request.
- **The APK stays under 10 MB.**

## Building and testing

How to build is in [docs/development.md](docs/development.md). GitHub runs the same checks on every pull request:

| You changed | Run |
|---|---|
| `core/` | `tests/core/run.sh`, the last line is `ALL GOOD` |
| `link/` | `tests/link/run.sh` |
| `pdf/` | `tests/docs/run.sh` |
| the app | `./gradlew testDebugUnitTest lintDebug assembleRelease`, then `python3 tests/gate.py` |
| screens | try it on a phone or an emulator, and attach a picture |

Use only made-up files in tests and pictures. Your code goes under the [MIT licence](LICENSE).
