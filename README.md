<div align="center">

<img src="docs/img/icon.svg" width="112" alt="">

# Larchik

**Archives, files, books and music on Android, in one app without internet access.**<br>It opens the old archives whose file names other apps turn into gibberish.

<a href="https://github.com/samoilovda/larchik/releases/download/v0.2.1/larchik-0.2.1.apk"><img src="https://img.shields.io/badge/Download_the_APK-B04524?style=for-the-badge&logo=android&logoColor=white" alt="Download the APK" height="44"></a>

Android 11 or newer, 64-bit ARM · about 9 MB · free, no ads · [all versions](https://github.com/samoilovda/larchik/releases) · [for Mac, as source](https://github.com/samoilovda/larchik-mac) · [по-русски](README.ru.md)

</div>

<p align="center">
  <img src="docs/img/en-files.png" width="24%" alt="A folder with the sizes of files and folders">
  <img src="docs/img/en-archive.png" width="24%" alt="An old Russian archive with its names read right">
  <img src="docs/img/en-book.png" width="24%" alt="A book in the dark theme">
  <img src="docs/img/en-tools.png" width="24%" alt="The tools">
</p>

## How to install

1. **On the phone, tap [Download the APK](https://github.com/samoilovda/larchik/releases/download/v0.2.1/larchik-0.2.1.apk)** and open the file when it has loaded.
2. **Allow the installation.** The first time Android says that the browser may not install apps: tap **Settings**, turn on **Allow from this source** and go back.
3. **Tap Install.** If Play Protect does not know the app, look under **More details** for a way to go on.
4. **Open Larchik and allow access to files.** You can do without it: then it opens one archive at a time.

**Updates.** Install the new APK over the old one: settings stay. Larchik has no internet access, so it cannot tell you about a new version. [Obtainium](https://github.com/ImranR98/Obtainium) can: give it `https://github.com/samoilovda/larchik` and turn on pre-releases.

**Which file?** `larchik-….apk` is the app. `larchik-bridge` (sending over Wi-Fi) and `larchik-safe` (encrypted storage) are [addons](docs/guide.md#addons), only if you need them.

<details>
<summary>Check that the file is genuine</summary>

The SHA-256 of every file is in the notes of its release. The signing certificate has the SHA-256

`4849fee2fdf6621160eda7f5f9545454c741aca310f370d5d597dfe2c714d4a3`

</details>

## What it does

| | |
|---|---|
| **Archives** | Opens 7z, ZIP, RAR, tar, ISO, CAB and more, in pieces and with passwords too. Creates 7z and ZIP. Recognises old encodings and saves a copy with readable names. |
| **Files** | Two panes, drag and drop, sizes of folders in the list, search, undo, a trash for 30 days. |
| **Reading** | EPUB, FB2, DOCX, XLSX, PDF, pictures, SVG, texts in any encoding. Remembers your place. |
| **Music and video** | The whole folder at random, artists and albums, crossfade, equalizer, sleep timer. |
| **PDF** | Scan, join, reorder and sign pages. |
| **Tools** | What takes room, duplicates, search inside files, comparing documents, X-ray of a suspicious file, repair of damaged ones. |
| **Installing apps** | APK, APKS, XAPK. |

Everything in detail: **[the guide](docs/guide.md)**. In English, Russian and Spanish.

## Is it safe?

- **No internet permission.** Your files have no way out of the app. Sending over Wi-Fi is a separate addon that you install yourself.
- **Nothing is lost silently.** Merging never replaces a file, deleted files wait in the trash, and a move to a memory card deletes the original only after the copy has been checked.
- **Open source.** The code is here, under MIT.

> Larchik is young. It has been tried on a Poco F5, a Poco F8 Pro, a MatePad Air and in emulators of Android 11 and 16. Keep copies of what matters.

Something went wrong? [Write about it](https://github.com/samoilovda/larchik/issues/new/choose): which phone, which Android, what you did.

## For developers

How it is made, building and tests: [docs/development.md](docs/development.md). How to help: [CONTRIBUTING.md](CONTRIBUTING.md).

## Licence

[MIT](LICENSE) for Larchik's own code. 7-Zip is under the GNU LGPL, and its RAR decoder also under the unRAR restriction: **it may not be used to develop a RAR (WinRAR) compatible archiver**. Letter frequencies are under CC BY-SA 4.0. Details in [THIRD_PARTY.md](THIRD_PARTY.md).
