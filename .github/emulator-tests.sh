#!/usr/bin/env bash
# 在已经开机的模拟器上跑投屏全流程和更新包核对。车机和手机车联都是替身程序。
set -uo pipefail
out=emulator-results; mkdir -p "$out"
R=androidx.test.runner.AndroidJUnitRunner; APP=io.github.hamzacarlink.app
adb shell settings put global hidden_api_policy 1
adb shell settings put global window_animation_scale 0
adb push up /data/local/tmp/ >/dev/null; adb shell chmod -R 755 /data/local/tmp/up
install() { adb install -r -g "$1" | tail -1; }
install app/build/outputs/apk/debug/app-debug.apk
install app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
install fakecarwith/build/outputs/apk/carwith/debug/fakecarwith-carwith-debug.apk
install fakecarwith/build/outputs/apk/maps/debug/fakecarwith-maps-debug.apk
failed=0
run() {
  adb shell am force-stop com.miui.carlink; adb shell am force-stop $APP; adb logcat -c
  local log="$out/${1//[#.]/-}.txt"
  adb shell am instrument -w -e class "dev.caraalink.$1" $APP.test/$R > "$log"
  if grep -q "^OK (" "$log"; then
    echo "通过  $1"
  else
    echo "失败  $1"; grep -vE "^\s*at (android|java|androidx|org.junit|sun|com.android)" "$log" | head -25
    adb logcat -d > "$out/${1//[#.]/-}.logcat.txt"; failed=1
  fi
}
run UpdaterTest
for class in CarPathTest IccoaPathTest AndroidAutoPathTest WiredServiceTest; do
  for t in $(grep -A2 "@Test" "app/src/androidTest/kotlin/dev/caraalink/$class.kt" | grep -oE "fun [A-Za-z0-9]+" | cut -c5-); do run "$class#$t"; done
done 2>&1 | tee "$out/summary.txt"
grep -q "^失败" "$out/summary.txt" && failed=1
adb uninstall $APP.test >/dev/null; adb uninstall $APP >/dev/null
install app/build/outputs/apk/release/app-release.apk
python3 .github/release-smoke.py | tee -a "$out/summary.txt"; [ "${PIPESTATUS[0]}" = 0 ] || failed=1
python3 .github/release-smoke.py apps | tee -a "$out/summary.txt"; [ "${PIPESTATUS[0]}" = 0 ] || failed=1
exit $failed
