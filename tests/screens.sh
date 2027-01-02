#!/bin/sh
# Pictures of the main screens, on a phone and a tablet, light and dark, to be looked at by eye after an update of the NDK,
# Android or Compose. Needs ANDROID_SERIAL of a running emulator: tests/screens.sh FOLDER [APK]
# Size, density, theme and the app's language are put back, and its own folder on the device is removed, after an error too.
# The app is left installed, with access to all files and notifications allowed. The first screen is never pictured.
set -eu
out=${1:?where to put the pictures}; mkdir -p "$out"; out=$(cd "$out" && pwd)
[ $# -lt 2 ] || apk=$(cd "$(dirname "$2")" && pwd)/$(basename "$2")
cd "$(dirname "$0")/.."
: "${ANDROID_SERIAL:?which emulator?}"; export ANDROID_SERIAL
apk=${apk:-app/build/outputs/apk/release/app-release.apk}
A=~/Library/Android/sdk/platform-tools/adb; U=tests/ui.sh; P=icu.samoilov.archiver
# It changes the screen of the whole device, so not on anybody's phone.
[ "$($A shell getprop ro.boot.qemu | tr -d '\r')" = 1 ] || { echo "$ANDROID_SERIAL is not a running emulator"; exit 1; }
$A install -r "$apk" >/dev/null || { echo "not installed; if the signature differs, uninstall $P on this emulator yourself"; exit 1; }

value() { $A shell "$@" | tr -d '\r'; }
size=$(value wm size | sed -n 's/^Override size: //p')
density=$(value wm density | sed -n 's/^Override density: //p')
night=$(value cmd uimode night | sed 's/.*: //')
locales=$(value cmd locale get-app-locales $P | sed 's/.*\[//; s/\].*//')
restore() {
  set +e
  $A shell am force-stop $P
  $A shell wm size ${size:-reset}
  $A shell wm density ${density:-reset}
  $A shell cmd uimode night $night >/dev/null
  $A shell "cmd locale set-app-locales $P --locales '$locales'"
  $A shell rm -rf /sdcard/Download/archiver-test/screens
}
trap restore EXIT
trap 'exit 1' HUP INT TERM

$A shell appops set $P MANAGE_EXTERNAL_STORAGE allow
$A shell pm grant $P android.permission.POST_NOTIFICATIONS
$A shell cmd locale set-app-locales $P --locales en
$A shell mkdir -p /sdcard/Download/archiver-test/screens
# The test files: text, PDF, silent sound and an archive.
python3 - <<'PY'
import os, subprocess, tempfile, wave, zipfile
def pdf(path):
    pages = 3
    objects = ['<< /Type /Catalog /Pages 2 0 R >>',
        '<< /Type /Pages /Count %d /Kids [%s] >>' % (pages, ' '.join('%d 0 R' % (4 + 2 * i) for i in range(pages))),
        '<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>']
    for i in range(pages):
        text = ''.join('BT /F 14 Tf 60 %d Td (Page %d, line %d. The quick brown fox jumps over the lazy dog.) Tj ET\n'
            % (780 - 24 * line, i + 1, line + 1) for line in range(30))
        objects.append('<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Resources << /Font << /F 3 0 R >> >> /Contents %d 0 R >>' % (5 + 2 * i))
        objects.append('<< /Length %d >>\nstream\n%sendstream' % (len(text), text))
    data, at = '%PDF-1.4\n', []
    for number, body in enumerate(objects, 1):
        at.append(len(data))
        data += '%d 0 obj\n%s\nendobj\n' % (number, body)
    table = len(data)
    data += 'xref\n0 %d\n0000000000 65535 f \n' % (len(at) + 1) + ''.join('%010d 00000 n \n' % a for a in at)
    data += 'trailer\n<< /Size %d /Root 1 0 R >>\nstartxref\n%d\n%%%%EOF\n' % (len(at) + 1, table)
    open(path, 'w').write(data)
with tempfile.TemporaryDirectory() as made:
    at = lambda name: os.path.join(made, name)
    pdf(at('book.pdf'))
    with open(at('notes.txt'), 'w', encoding='utf-8') as f:
        f.write('Notes for the screenshots\nЗаметки для снимков экрана\n\n' + 'A long line that has to wrap on a narrow screen. ' * 6 + '\n')
    with wave.open(at('silence.wav'), 'wb') as w:
        w.setparams((1, 2, 8000, 0, 'NONE', ''))
        w.writeframes(bytes(2 * 8000 * 90))
    with zipfile.ZipFile(at('photos.zip'), 'w') as z:
        for name in ['Отчёт за год.txt', 'readme.txt', 'Фото/Море.txt', 'Фото/Горы.txt']:
            z.writestr(name, 'test\n' * 20)
    with open(at('A rather long file name to see how the list cuts it, version 2 final.txt'), 'w') as f:
        f.write('test\n')
    for name in os.listdir(made):
        subprocess.run([os.path.expanduser('~/Library/Android/sdk/platform-tools/adb'), 'push', at(name),
            '/sdcard/Download/archiver-test/screens/' + name], check=True, capture_output=True)
PY

# Is there a button with this description?
has() { $A shell uiautomator dump /data/local/tmp/ui.xml >/dev/null; $A exec-out cat /data/local/tmp/ui.xml | grep -q " content-desc=\"$1\""; }
# On a low screen the button for one pane is in the menu.
one_pane() { has "Show one pane" || sh $U tap "More actions"; sh $U tap "Show one pane"; }
go() { sh $U open "All files" Download archiver-test screens; }
shot() { sleep 1; sh $U shot "$out/$look-$1.png"; echo "$look-$1.png"; }
# Wide screens only: two panes, and with "files" the same folder in one. The app remembers the choice, so it is put back.
panes() {
  go
  one=; if has "Show two panes"; then one=1; sh $U tap "Show two panes"; fi
  shot panes
  if [ "${1:-}" = files ]; then one_pane; shot files; [ -n "$one" ] || sh $U tap "Show two panes"
  elif [ -n "$one" ]; then one_pane; fi
}
screens() {
  go; shot files
  sh $U long notes.txt; shot selection
  go; sh $U tap photos.zip; shot archive
  go; sh $U tap notes.txt; shot text
  go; sh $U tap book.pdf; sleep 2; shot pdf
  go; sh $U tap "More actions"; sh $U tap Tools; shot tools
  go; sh $U tap silence.wav; sleep 1; shot player
  $A shell am force-stop $P
}
for theme in light dark; do
  if [ $theme = dark ]; then $A shell cmd uimode night yes >/dev/null; else $A shell cmd uimode night no >/dev/null; fi
  look=phone-$theme
  $A shell wm size 1080x2340; $A shell wm density 420; screens
  # A phone has room for two panes only lying on its side.
  $A shell wm size 2340x1080; panes
  look=tablet-$theme
  $A shell wm size 1840x2800; $A shell wm density 320; screens
  panes files
done
echo "Pictures: $out"
