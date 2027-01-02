#!/bin/sh
# Drives the app over adb by the words on its buttons and pictures. Needs ANDROID_SERIAL. tap TEXT | last TEXT (the lowest such button) | long TEXT | texts | shot FILE | open FOLDER...
A=~/Library/Android/sdk/platform-tools/adb; P=icu.samoilov.archiver
dump() { $A shell uiautomator dump /data/local/tmp/ui.xml >/dev/null 2>&1; $A exec-out cat /data/local/tmp/ui.xml; }
at() { dump | python3 -c "
import sys,re,html
want=sys.argv[1]
for m in re.finditer(r'<node [^>]*>',sys.stdin.read()):
    n=m.group(0)
    if ' package=\"$P\"' not in n: continue  # not ours to tap
    t=html.unescape(re.search(r' text=\"([^\"]*)\"',n).group(1))
    d=html.unescape(re.search(r' content-desc=\"([^\"]*)\"',n).group(1))
    if want in (t,d) or (want.endswith('*') and t.startswith(want[:-1])):
        a=list(map(int,re.search(r'bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]',n).groups())); print((a[0]+a[2])//2,(a[1]+a[3])//2)
" "$1" | if [ "${2:-}" = last ]; then tail -1; else head -1; fi; }
# The first screen lists the owner's own archives: neither printed nor pictured. It is known by its two buttons.
home() { dump | grep -qE ' text="(Compress files|Сжать файлы|Comprimir)"'; }
case $1 in
texts) home && { echo "[first screen]"; exit 0; }; dump | python3 -c "import sys,re,html;print(' | '.join(html.unescape(t) for t in re.findall(r' text=\"([^\"]+)\"[^>]* package=\"$P\"',sys.stdin.read())))";;
tap|last|long) i=0; while [ $i -lt 9 ]; do xy=$(at "$2" "$1"); [ -n "$xy" ] && break; dump | grep -q " package=\"$P\"" || { echo "another app is on the screen"; exit 1; }; [ $i -lt 2 ] && { sleep 1; i=$((i+1)); continue; }; $A shell input swipe 500 1700 500 900 300; i=$((i+1)); done
  [ -z "$xy" ] && { echo "NOT FOUND $2"; exit 1; }
  if [ "$1" != long ]; then $A shell input tap $xy; else $A shell input swipe $xy $xy 700; fi; sleep 1;;
shot) home && { echo "first screen, no picture"; exit 1; }; $A exec-out screencap -p > "$2";;
open) shift; $A shell am force-stop $P; $A shell am start -n $P/.MainActivity >/dev/null; $A shell input keyevent 224; sleep 2; for f in "$@"; do sh "$0" tap "$f" || exit 1; done;;
esac
