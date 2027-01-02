#!/bin/sh
# The engine of the safe on the storage Android shares between apps, which differs from a Mac's in locks, modes and inodes.
# Usage: ANDROID_SERIAL=... tests/core/safe-android.sh [KILLS]. Works in /data/local/tmp and Download/archiver-test/safe only.
set -eu
root=$(cd "$(dirname "$0")/../.." && pwd)
adb=${ANDROID_HOME:-$HOME/Library/Android/sdk}/platform-tools/adb
"$adb" push "$root/safe/src/main/jniLibs/arm64-v8a/libsafe.so" /data/local/tmp/larchik-safe > /dev/null
"$adb" shell "KILLS=${1:-60} sh" <<'IN'
cd /data/local/tmp; chmod 755 larchik-safe
d=/sdcard/Download/archiver-test/safe; rm -rf $d; mkdir -p $d/in/sub; s=$d/t.larchik
run() { c=$1; shift; ./larchik-safe safe-$c "$@"; }
key() { sed -n 's/^K	//p'; }
i=0; while [ $i -lt 30 ]; do head -c 300000 /dev/urandom > $d/in/$i.bin; i=$((i+1)); done; echo text > $d/in/sub/a.txt
k=$(echo word | run create $s 65536 3 | key); [ ${#k} = 64 ] || { echo "FAIL create"; exit 1; }
printf '%s\n\n%s\n' $k $d/in | run add $s > /dev/null || echo "FAIL add $?"
printf '%s\n%s\n%s\n' $k in $d/in | run snapshot $s | grep -c ^N > /dev/null || echo "FAIL snapshot"
rm $d/in/3.bin; echo more >> $d/in/sub/a.txt
printf '%s\n%s\n%s\n' $k in $d/in | run snapshot $s > /dev/null || echo "FAIL snapshot 2"
echo "changes: $(echo $k | run diff $s 1 2 | tr '\t' ' ' | tr '\n' ';')"
mkdir $d/out; printf '%s\nin\tin\n' $k | run extract $s $d/out 0 > /dev/null || echo "FAIL extract"
for f in $d/in/*.bin; do cmp $f $d/out/in/${f##*/} || echo FAIL; done
printf 'word\nother\n' | run password $s all > $d/p || echo "FAIL password $(cat $d/p)"; k=$(key < $d/p)
echo word | run open $s > /dev/null && echo "FAIL old password"
echo $k | run compact $s > /dev/null || echo "FAIL compact"
# Two at once: one of them has to be turned away, and neither may spoil the safe.
head -c 60000000 /dev/urandom > $d/big
(printf '%s\n\n%s\n' $k $d/big | run add $s > $d/1; echo $? > $d/1c) & (printf '%s\n\n%s\n' $k $d/big | run add $s > $d/2; echo $? > $d/2c) & wait
echo "two at once: $(cat $d/1c) $(cat $d/2c)"
# Code 1 with nothing but W: a spare copy was cut short, and the next change mends it. Nothing is lost.
state() {
  c=0; echo $k | run verify $s > $d/v 2>&1 || c=$?
  [ $c = 0 ] && return 0
  if [ $c = 1 ] && ! grep -q ^X $d/v; then worn=$((worn+1)); return 0; fi
  echo "code $c: $(grep -v ^P $d/v | head -3)"; return 1
}
worn=0
state || echo "FAIL after two"
n=0; bad=0; cut=0
while [ $n -lt $KILLS ]; do
  case $((n % 3)) in
    0) printf '%s\n\n%s\n' $k $d/in | run add $s > /dev/null 2>&1 & ;;
    1) printf '%s\n%s\n%s\n' $k in $d/in | run snapshot $s > /dev/null 2>&1 & ;;
    2) echo $k | run compact $s > /dev/null 2>&1 & ;;
  esac
  sleep 0.0$((RANDOM % 90 + 10)); pkill -9 larchik-safe && cut=$((cut+1)); wait
  state || { bad=$((bad+1)); echo "FAIL after kill $n"; }
  n=$((n+1))
done
echo $k | run trim $s > /dev/null || echo "FAIL trim"
echo "kills: $n, in the middle $cut, spare copy cut short $worn, bad $bad, left beside: $(ls -A $d | grep -c '^\.')"
cd /; rm -rf $d; rm -f /data/local/tmp/larchik-safe /data/local/tmp/safe.lock
IN
