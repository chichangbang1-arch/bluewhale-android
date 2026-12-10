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
# App 内更新：本机起一个假的新版本清单（versionCode 999，安装包就是当前这个 APK），让 App 自动下载、核对、打开安装界面
UPD=$(mktemp -d); cp "$APK" $UPD/test.apk
SIZE=$(stat -c%s $UPD/test.apk); SHA=$(sha256sum $UPD/test.apk | cut -d' ' -f1)
ENTRY="{\"url\":\"http://127.0.0.1:8765/test.apk\",\"sha256\":\"$SHA\",\"size\":$SIZE}"
echo "{\"version\":\"9.9.9\",\"versionCode\":999,\"notes_zh\":\"CI 更新测试\",\"apks\":{\"x86_64\":$ENTRY,\"universal\":$ENTRY}}" > $UPD/latest-android.json
cat $UPD/latest-android.json
python3 -m http.server 8765 --directory "$UPD" >/dev/null 2>&1 </dev/null &
HTTP_PID=$!
trap 'kill $HTTP_PID 2>/dev/null || true' EXIT
sleep 2
adb reverse tcp:8765 tcp:8765
adb shell appops set $PKG REQUEST_INSTALL_PACKAGES allow
adb shell am start -n $PKG/.MainActivity --es bw_update_url http://127.0.0.1:8765/latest-android.json --ez bw_update_auto true
for i in $(seq 1 90); do adb logcat -d -s BlueWhale-Update:* | grep -q "installer opened\|verify failed\|need unknown" && break; sleep 1; done
sleep 3
adb exec-out screencap -p > shots/04_update_installer.png
adb logcat -d -s BlueWhale-Update:* | tail -20
adb logcat -d -s BlueWhale-Update:* | grep -q "VERIFIED" && echo "UPDATE_VERIFY_OK" || echo "UPDATE_VERIFY_FAIL"
adb logcat -d -s BlueWhale-Update:* | grep -q "installer opened" && echo "UPDATE_INSTALLER_OK" || echo "UPDATE_INSTALLER_FAIL"
adb logcat -d -s BlueWhale:* BlueWhale-Bili:* BlueWhale-Stats:* BlueWhale-Update:* AndroidRuntime:E YoutubeDL:* | tail -300 > shots/logcat.txt
grep -E "BlueWhale-(Bili|Stats|Update)|AndroidRuntime" shots/logcat.txt | tail -40
adb shell "run-as $PKG cat files/tasks.json" > shots/tasks.json
cat shots/tasks.json | head -c 3000
grep -q DIRECT_MP4_OK <(adb shell "ls /sdcard/Download/BlueWhale" ; echo) ; true
n=$(adb shell "ls /sdcard/Download/BlueWhale 2>/dev/null | wc -l" | tr -d '\r ')
[ "${n:-0}" -ge 1 ]
