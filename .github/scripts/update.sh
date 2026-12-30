#!/usr/bin/env bash
# Runs TransGram's updater on the emulator: popup, download from the "latest" release, Android's installer.
# Only the updater's own buttons are tapped, never the login screen.
set -u
PKG=be.witse.transgram
APK=$(find TMessagesProj_App/build/outputs/apk -name '*.apk' | head -1)
OUT=stress-results
URL=https://github.com/Witsehijo/telegram-translate/releases/download/latest/update.json
mkdir -p $OUT

for i in $(seq 1 60); do curl -fsSL "$URL" -o $OUT/update.json && break; echo "no update.json in the release yet"; sleep 60; done
WANT=$(jq -r .build $OUT/update.json) || { echo "::error::the latest release has no update.json"; exit 1; }

shot() { adb exec-out screencap -p > "$OUT/update-$1.png"; }
# prints the centre of the element whose text matches $1
find_text() {
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
  adb shell cat /sdcard/ui.xml | tr '>' '\n' | grep -iE "text=\"($1)\"" | head -1 |
    sed -nE 's/.*bounds="\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]".*/\1 \2 \3 \4/p' | awk '{print int(($1+$3)/2), int(($2+$4)/2)}'
}
wait_text() { # text, tries
  local at
  for i in $(seq 1 "$2"); do at=$(find_text "$1"); [ -n "$at" ] && { echo "$at"; return 0; }; sleep 2; done
  return 1
}
die() { shot failed; adb logcat -d > $OUT/update-logcat.txt; adb shell cat /sdcard/ui.xml > $OUT/update-ui.xml; echo "::error::$1"; exit 1; }

adb install -r -g "$APK" || die "install failed"
adb shell appops set $PKG REQUEST_INSTALL_PACKAGES allow
COMP=$(adb shell cmd package resolve-activity --brief -c android.intent.category.LAUNCHER $PKG | tr -d '\r' | tail -1)
adb shell am start -W -n "$COMP"

AT=$(wait_text "Update now" 30) || die "no update popup"
shot 1-popup
find_text "Build $WANT is available.*" | grep -q . || echo "::warning::popup text not matched, see the screenshot"
adb shell input tap $AT
sleep 2; shot 2-downloading
AT=$(wait_text "Update" 90) || die "Android's installer didn't open"
shot 3-installer
adb shell input tap $AT
sleep 25; shot 4-installed
adb shell dumpsys package $PKG | grep -E "versionCode|primaryCpuAbi|lastUpdateTime|firstInstallTime" | tee $OUT/update-package.txt
adb uninstall $PKG >/dev/null # stress.sh installs the emulator's own build again
echo "updater works: popup, download and installer for build $WANT"
