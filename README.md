# Larchik

An archiver and file manager for Android that reads old file names. [По-русски](README.ru.md)

![A Russian archive with names in DOS 866, saving it with readable names, file actions, and the light theme](docs/screens.png)

- **Names in old encodings read right.** Russian, Chinese, Japanese, Korean and some fifteen other languages are recognised from the names themselves; you can also choose by a live example.
- **Saves such an archive with readable names**: a new ZIP beside the old one that any phone or computer reads.
- **Opens** 7z, ZIP, tar (gz, bz2, xz, zst, lzma), RAR, ISO, CAB, ARJ, LZH and more, also in pieces and with passwords. **Creates** 7z and ZIP, also in pieces and encrypted.
- **Installs apps** from APK, APKS (bundletool and SAI), XAPK and unencrypted APKM. Tap a file to check the package, version and size, or open it as an archive. Larchik picks the base APK, features and matching processor, screen and language files. Ambiguous sets and encrypted APKM files cannot be installed.
- **Finds files and folders** by part of a name or a pattern like `*.pdf`. Extract the matches directly, including the contents of matching folders, or pick just a few. The app shows how much space they need. When extracting without subfolders, it uses folder names to tell files apart, such as `January — bill.pdf` and `February — bill.pdf`.
- **Opens a set of pieces shared together** in any order (`.001`, `.part1.rar`, `.rar` with `.r00`, or `.zip` with `.z01`). It names missing pieces when a later one is present. Use **Compress** in the archive menu to pack the pieces instead. Mixed files open the creation dialog.
- **Recent archives** shows the 40 latest archives. **Share** and **To trash** include matching pieces. If that adds files, you see both counts before you confirm. Sharing more than 100 files at once sends nothing.
- **Search inside several archives** from Recent archives or All files. Results appear by archive. Tap a match to locate it and go back to the same results. Skipped archives are listed with reasons and you can retry a locked listing with a password. Searching reads names, so use **Test archive** to check the data.
- **Test archive** is also available right after creation, including for encrypted and split archives. If a source disappears or changes size while being packed, creation fails. Partial extraction keeps good files and shows the first errors. A nested archive’s password is remembered while its parent is open.
- **Shows** pictures (SVG and SVGZ too), PDF and texts itself, in old encodings too, and saves such texts in UTF-8.
- **Files**: move, copy, rename, search, sorting folders by size, comparing checksums, a trash that keeps things for 30 days, extracted archives too. Merging folders never replaces a file. Moving and renaming can be undone while the folder stays open; merging cannot. When files go to another storage, the original is deleted only after the copy has been checked.
- **Select files** in the folder menu shows checkboxes. **Select all** is on the toolbar and **Select the others** is in its menu. Use **To trash** to keep files for 30 days, then **Restore** to get them back. **Delete forever** skips the trash.
- **Two panes** appear in windows at least 700 dp wide. The toolbar remembers your choice of one or two panes. Each pane keeps its folder, search, selection and scroll position. A check mark shows the active pane, which stays visible in a narrow window. Drag the border between the panes to change their width; a double tap makes them equal.
- **Turn the screen with the rotation locked**: turn the device, and a button offers to turn Larchik after it.
- **Press, hold and drag** a file or a selection into the other pane or onto a folder row. Choose Move or Copy after dropping. Dragging from an archive extracts just those files and folders. The toolbar arrows send a selection straight to the other pane. Both paths stay visible, and the buttons name the destination when space allows. Dropping onto a folder row also works in a single pane.
- **Drag between apps** in split screen to copy files. Larchik grants read access only to the files you drag out. Folders, archive entries and large selections (over 100 files or too many bytes in their addresses) stay in Larchik.
- **Select photos while viewing** to extract or compress them together. Phone searches show 500 more results at a time. Select all applies to the results on screen.
- **Gallery and player updates** run in the background after file changes. Android may take a while to catch up. Hidden folders and the trash stay out of the gallery.
- **Without full storage access**, open one archive or choose files to compress. The result goes to Downloads.
- **No internet permission.**

**[Download the APK](https://github.com/samoilovda/larchik/releases)**, about 9 MB. Android 11 or newer, arm64. The interface is available in English, Russian and Spanish. On Android 13 or later you can choose the app language in Settings.

Installation uses `REQUEST_INSTALL_PACKAGES` so Larchik can ask Android to install files you choose. The first time, allow this source in Android settings. Android asks you to confirm each installation. Larchik keeps the original file. `QUERY_ALL_PACKAGES` tells which version is installed already, also for apps without an icon. With XAPK, the extra OBB files of a game go to its folder; on Android 11 and 12 Larchik asks for `WRITE_EXTERNAL_STORAGE` for this. Without it, Larchik says where they are in the archive.

The certificate it is signed with has the SHA-256 `4849fee2fdf6621160eda7f5f9545454c741aca310f370d5d597dfe2c714d4a3`.

> Larchik is young. It has been tried on a Poco F5, a Poco F8 Pro, a MatePad Air and in emulators of Android 11 and 16. Keep copies of what matters.

## Changed ZIP copies and comparisons

In a ZIP, choose **Make a changed copy**. Select entries to remove or put back. Add files to the current folder from the picker or the other pane. **Save the copy** leaves the original in place. Split, damaged and password-protected archives cannot be edited.

With two panes open, press **Ctrl+D** to compare folders or archives. The arrow points from the source to the destination. Swap the sides to reverse it. Only checked new and changed rows in the current filters are copied, and only into a folder. Previous versions go to the trash. Undo restores them beside the new files.

## Text, tables and checksums

Use **Ctrl+F** in text, **Enter** or **Shift+Enter** to move between matches and **Esc** to close search. CSV and TSV files open as tables. Choose a separator, tap a cell to read or copy it, or switch to text.

Select files and choose **Make a .sha256**. Open a `.sha256`, `.sha256sum` or `sha256sum.txt` file in its folder to check the files listed in it. Problems appear first.

## Books and office documents

Open EPUB, FB2 (also .fb2.zip), DOCX, ODT, Markdown or HTML from a folder, an archive or another app. Use the contents or **Ctrl+F** to move through a book. Tap the middle to hide the controls. **Appearance** applies to all books. Larchik remembers your place in the last 100 files, except in protected archives. The icon at the top adds a bookmark. Bookmarks are listed together with the contents.

Books and PDFs you are reading stand on the **Reading** shelf of the first screen, one tap away from the same place. Hold one to take it off the shelf. The file itself stays.

XLSX and ODS open with a tab for each sheet. Tap a cell to read or copy its full value. Old DOC and XLS files and books with copy protection need another app.

## Scans and PDF

In **All files**, choose **Scan a document** in the folder menu to use the phone’s camera app. Drag the corners or edges, choose a look and add more pages. You can also select photos and choose **Make a PDF**.

Open a PDF and choose **Pages** to reorder, turn, remove or extract pages and add photos or another PDF. Select several PDFs in a folder to join them. **Sign** adds a picture you draw, import or type. It has no electronic signature and is kept for reuse only if you ask. Changes go to a new file. Password-protected PDFs are unsupported.

A PDF scrolls as wide as the screen, or goes one page at a time. **How to show** crops the margins and puts two pages side by side when the screen is on its side. The contents with bookmarks and the night view are next to it. Larchik remembers your place. You can save a page as a PNG and print the document through Android’s own print window. Android 15 and later can also search the text.

## Folders in order

The button at the top switches between the list, the detailed list and a grid of photos. Keep a folder at hand with **Pin** in its menu.

**What takes room** in the folder menu counts folders and shows the largest files. **Find duplicates** compares files byte by byte. You mark the extra ones yourself, one of each group always stays, and the rest go to the trash. Select several files and choose **Rename** to change their names together: replace text, add to the beginning or the end, number them or use the date. The new names are shown before anything happens, and the old ones can be brought back from the same screen. If renaming is interrupted, Larchik brings the old names back at the next start.

## Tools

What is needed now and then is on the **Tools** screen, in the menu of a folder and of selected files.

- **X-ray** tells the format by the contents, not by the name, and points out what deserves a look: a program posing as a document, scripts in a PDF, macros, the place a photo was taken, the permissions and the signer of an APK. It is no antivirus: nothing found does not mean the file is safe.
- **Search inside files**: words in texts, Word, Excel and PowerPoint documents, books, and inside archives. PDFs are searched on Android 15 and newer. A match opens at its line.
- **Tidy up** proposes archives already unpacked beside them (size and CRC32 of every file are compared), APKs of installed apps, sets with a part missing and old unfinished downloads. Everything goes to the trash and comes back with one button.
- **Protect from damage** makes a `.par2` file beside. A damaged or lost file is restored from it into a new folder. Tap the `.par2` to check the files.
- **Save what is left** looks for familiar files in a broken archive or image by their contents.
- **Sum up the log** shows which errors repeat and, for two logs, what has changed.
- **What changed** compares two selected files word by word: DOCX, ODT, XLSX, ODS, CSV, books and texts. What was removed is struck out, what was added is highlighted, lines that are the same are folded. Only the text counts, in Word and Writer together with headers, footers, notes and comments. Appearance, pictures, formulas, automatic clause numbers and addresses of links are left out, and the screen says so. It warns when some letters could not be read or a document has corrections not yet accepted. The file changed earlier is taken as the old one, and the sides can be swapped.

**Make a parcel** in the menu of selected files removes the place and details from photos, writes a text across them, fits a size, and makes a PDF, a ZIP or a 7z with a password and in pieces. The settings can be kept as a recipe, without the password. Videos, RAW photos and documents keep their details, and the screen says so.

Other apps can take a file straight out of an archive: the system window for choosing files has a **Larchik** section. Files with a password are not shown there.

**HTML** in a parcel puts up to 40 MB of files into one page with a password. It opens in a browser, without Larchik and without a network. Send the password separately: whoever can change the page on its way can change its code too. An iPhone may only show a preview, without the field for the password.

**Go on reading on another device**, in the menu of a book on the shelf, carries pages and bookmarks over in a small file. The books are not in it: the other device knows them by name and size.

## Sending between devices

This takes the addon “Larchik Bridge”: Larchik itself has no way to the network. Files go over Wi-Fi straight to another phone or computer with Larchik or [LocalSend](https://localsend.org) open. Start to drag a file in a list, and the devices come up at the bottom: drop it on one. The same is under Tools for what is picked.

- **Other people's devices** always ask first, and so does this phone. What comes is in `Download/Larchik`.
- **Your own** can be paired once by six digits on both screens. After that they send without asking.
- The phone is seen while the screen Devices is open. To drag from any list, turn on “Stay in touch while Larchik is open” there.

What is and is not protected is in [docs/link.md](docs/link.md).

## Addons

They are separate APKs. Larchik accepts only those signed with its own key.

- **Larchik Bridge** (`bridge/`): sending over the local network. Only it has the internet permission, and it has no access to files: Larchik opens for it just what you send. It has no windows of its own.
- **Larchik Safe** (`safe/`): an encrypted `.larchik` file and snapshots of folders. The addon has no permissions, it is a program that Larchik runs. A later snapshot takes room only for what is new. The format is in [docs/safe-format.md](docs/safe-format.md). The safe is on trial: an independent review found no way to break it, but do not keep an only copy of anything in it. A forgotten password cannot be recovered.

## Sound, video and smaller photos

Open a recording or video in a folder, search results or an archive. Sound continues with the next track in the same folder, in list order. Press **Space** to pause or play, **← / →** to jump 10 seconds, **Ctrl+← / →** to change files and **Esc** to go back. Tap a video to show or hide the controls. Double-tap either side to jump 10 seconds. Larchik remembers your place in files longer than ten minutes, except in protected archives.

Music goes on with the screen off and behind other apps. The lock screen, the shade and headset buttons control it. It pauses when headphones come off or a call comes in. **Play the folder** in the folder menu queues everything in it, folders inside included. The player has shuffle, repeat and a sleep timer. The sound of a video also goes on in the background, unless you turn that off with the headphones icon.

**All music** on the home screen plays the `Music` folder with every folder inside at random, and goes on from where it was left. The queue opens as a list, searchable by title, artist and album. Beside the queue are the artists and the albums with their covers: tap one to hear only that, and “Play everything” brings the whole queue back. On a wide tablet screen the player and the queue stand side by side. A recording with no tags takes its artist from a name like “Artist - Title”. The handle on the right scrolls a long list fast. A separate **Music** icon for the home screen of the phone is turned on in the settings of Larchik. **Sound** sets a crossfade of up to 12 seconds and an equalizer. Every speaker and pair of headphones has its own equalizer setting, which turns on by itself.

The pencil above a picture crops it or paints over what others should not see. The covered part cannot be recovered from the new file, and details of the shot do not get into it. The original stays. Pictures can be printed too.

A long page is usually kept as several screenshots. Select them (up to 20) and choose **Join into one picture**: what repeats and the bars that stay in place are left out. Where nothing overlaps, the pictures stand one under another, and Larchik says so.

Select photos and choose **Lighter copies**. Pick a size and quality, then share the copies or save them in **Lighter** in the current folder. The originals stay untouched. Location and camera details are removed by default. Choose **As it is** to remove data from upright JPEGs without recompressing them.


## Keyboard and mouse

| Keys | Action |
|---|---|
| ↑ ↓, Home, End, Page Up, Page Down | Move through the list. Hold Shift to select a range. |
| Enter, keypad Enter, D-pad centre | Open the item under the cursor |
| Space, Ctrl+A | Toggle and move down, select all |
| Tab | Switch panes when both are visible |
| Ctrl+Shift+←, Ctrl+Shift+→ | Move the border between the panes |
| Backspace, Alt+↑ | Go up one level |
| F5 or Ctrl+Shift+C | Copy to the other pane, or extract from an archive |
| F6 or Ctrl+Shift+M | Move to the other pane |
| Ctrl+C, Ctrl+X, Ctrl+V | Copy, cut, paste |
| F2, Delete, Ctrl+Shift+N | Rename, move to trash, create a folder |
| Ctrl+Z | Undo a move or a rename, restore from the trash |
| Ctrl+F | Find. Press ↓ or Enter in the search field to go to the list. |
| Esc | Close the viewer or search, clear the selection, then cancel a pending copy or move |
| ← → in pictures | Previous or next picture |
| ← →, Home, End in a PDF | Previous, next, first or last page |
| ↑ ↓, Page Up, Page Down or Space in a PDF | Scroll a little or by a screen |

With nothing selected, actions use the item under the cursor. Right-click for actions, Ctrl+click to toggle an item, Shift+click to select a range.

## How it is made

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

Tests: `tests/core/run.sh` checks the Rust core against 7-Zip both ways, with damaged archives among others; `./gradlew testDebugUnitTest` checks the rest, using the Mac’s `zip` and `compress` for desktop ZIP and tar.Z samples. Known limits are listed in the [Russian README](README.ru.md#известные-ограничения).

## Licence

[MIT](LICENSE) for Larchik's own code. 7-Zip is under the GNU LGPL, and its RAR decoder also under the unRAR restriction: **it may not be used to develop a RAR (WinRAR) compatible archiver**. Letter frequencies are under CC BY-SA 4.0. Details in [THIRD_PARTY.md](THIRD_PARTY.md).
