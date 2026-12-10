#!/bin/bash
# Emulator smoke test: install, share a link into the app, wait for the file in Download/BlueWhale.
set -x
APK=$(ls ${APK_DIR:-android/app/build/outputs/apk/release}/*x86_64*.apk | head -1)
adb install -r -g "$APK" || exit 1
PKG=com.brucetools.bluewhale
mkdir -p shots
share() {  # $1 = text to share
  adb shell am start -W -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT "\"$1\"" -n $PKG/.MainActivity
}
wait_files() {  # $1 = expected count, $2 = seconds
  for i in $(seq 1 $2); do
    n=$(adb shell "ls /sdcard/Download/BlueWhale 2>/dev/null | wc -l" | tr -d '\r ')
    [ "${n:-0}" -ge "$1" ] && return 0
    sleep 1
  done
  return 1
}
adb shell am start -W -n $PKG/.MainActivity; sleep 20
adb exec-out screencap -p > shots/01_launch.png
share "看看这个 https://www.w3schools.com/html/mov_bbb.mp4 很好玩"
if wait_files 1 240; then echo "DIRECT_MP4_OK"; else echo "DIRECT_MP4_FAIL"; fi
adb exec-out screencap -p > shots/02_after_direct.png
adb shell ls -la /sdcard/Download/BlueWhale
# Real sites (GitHub's datacenter IPs are often blocked; results are informational)
share "https://www.bilibili.com/video/BV1uk1izJEkg?t=83.4"
wait_files 2 300 && echo "BILI_OK" || echo "BILI_FAIL"
share "https://www.tiktok.com/@scout2015/video/6718335390845095173"
wait_files 3 240 && echo "TIKTOK_OK" || echo "TIKTOK_FAIL"
adb exec-out screencap -p > shots/03_final.png
adb shell ls -la /sdcard/Download/BlueWhale
adb logcat -d -s BlueWhale:* BlueWhale-Bili:* BlueWhale-Stats:* AndroidRuntime:E YoutubeDL:* | tail -300 > shots/logcat.txt
grep -E "BlueWhale-(Bili|Stats)|AndroidRuntime" shots/logcat.txt | tail -40
adb shell "run-as $PKG cat files/tasks.json" > shots/tasks.json
cat shots/tasks.json | head -c 3000
grep -q DIRECT_MP4_OK <(adb shell "ls /sdcard/Download/BlueWhale" ; echo) ; true
n=$(adb shell "ls /sdcard/Download/BlueWhale 2>/dev/null | wc -l" | tr -d '\r ')
[ "${n:-0}" -ge 1 ]
