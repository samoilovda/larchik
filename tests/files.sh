# Files on the phone: moving with merging, copying, renaming, trash, properties. Only in archiver-test/fm.
cd "$(dirname "$0")/.."; S=${S:-$(mktemp -d)}; echo "Pictures: $S"; : "${ANDROID_SERIAL:?which phone?}"; A=~/Library/Android/sdk/platform-tools/adb; U=tests/ui.sh; P=icu.samoilov.archiver; R=/sdcard/Download/archiver-test/fm
snap() { $U shot $S/$1.png; sips -Z 760 $S/$1.png >/dev/null; }
go() { $U open "All files" Download archiver-test fm "$@"; }
wipe() { $A shell input keyevent 123; for i in $(seq 1 14); do $A shell input keyevent 67; done; }
$A shell cmd locale set-app-locales $P --locales en
echo "== merge"; go; $U long a; $U tap Move || exit; $U tap b || exit; $U tap "Move here" || exit; sleep 1; $U texts; snap h1; $U tap "Make them one"; sleep 2; $A shell "cd $R; find a b | sort | tr '\n' ' '; cat b/a/1.txt b/a/2.txt 'b/a/2 (2).txt'"
echo "== rename"; go; $U long n6.txt; $U last "More actions"; sleep 1; snap h2; $U tap Rename || exit; sleep 1; wipe; $A shell input text n5.txt; $U tap OK; sleep 1; $U texts; snap h3; $U tap OK; $U long n6.txt; $U last "More actions"; $U tap Rename; sleep 1; wipe; $A shell input text renamed.txt; $U tap OK; sleep 1; $A shell ls $R | tr '\n' ' '
echo; echo "== new folder"; go; $U tap "More actions"; $U tap "New folder"; sleep 1; $A shell input text made; $U tap OK; sleep 1; $U texts; $A shell ls -d $R/made
echo "== trash"; go; $U long n2.txt; $U tap "To trash"; sleep 1; go; $U long deep; $U tap "To trash"; sleep 1; $U tap "More actions"; $U tap Trash; sleep 2; $U texts; snap h4; $U tap deep; $U tap "Restore*"; sleep 2; $U texts; $U tap n2.txt; $U tap "More actions"; $U tap "Delete forever*"; sleep 1; $U texts; $U last "Delete forever"; sleep 2; $U texts; $A shell "ls $R/deep; ls -a /sdcard/.larchik-trash | wc -l"
echo "== properties"; go; $U long IMG_1.jpg; $U last "More actions"; $U tap Properties; sleep 1; $U tap "Count SHA-256"; sleep 2; $U texts; $A shell sha256sum $R/IMG_1.jpg | cut -c1-64; snap h5; $U tap OK
$A logcat -d -b crash | grep -c samoilov
cd $S; ffmpeg -v error -y -i h1.png -i h2.png -i h3.png -i h4.png -i h5.png -filter_complex hstack=5 hh.png
