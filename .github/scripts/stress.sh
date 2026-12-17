#!/usr/bin/env bash
# Stress test for TransGram on GitHub's Android emulator.
# Networking is switched OFF first: random taps on the login screen must never send login codes to real phone numbers.
set -u
PKG=be.witse.transgram
APK=$(find TMessagesProj_App/build/outputs/apk -name '*.apk' | head -1)
OUT=stress-results
mkdir -p $OUT
fail=0

adb shell svc wifi disable; adb shell svc data disable; adb shell cmd connectivity airplane-mode enable 2>/dev/null || true
sleep 3
if adb shell ping -c 1 -W 2 8.8.8.8 >/dev/null 2>&1; then echo "::error::emulator still online, refusing to run monkey"; exit 1; fi

adb install -r -g "$APK" || { echo "::error::install failed"; exit 1; }
adb logcat -c
# the launcher entry is an activity-alias; implicit "am start" can't resolve it, so look up the component
COMP=$(adb shell cmd package resolve-activity --brief -c android.intent.category.LAUNCHER $PKG | tr -d '\r' | tail -1)
echo "launcher component: $COMP"
case "$COMP" in */*) ;; *) echo "::error::no launcher activity found"; exit 1;; esac

echo "== cold starts"
for i in 1 2 3 4 5; do
  adb shell am force-stop $PKG
  adb shell am start -W -n "$COMP" | tee -a $OUT/startup.txt
  sleep 2
done

echo "== rotation and background/foreground"
for i in $(seq 1 10); do
  adb shell settings put system accelerometer_rotation 0
  adb shell settings put system user_rotation $((i % 2))
  sleep 1
  adb shell input keyevent KEYCODE_HOME; sleep 1
  adb shell am start -n "$COMP" >/dev/null; sleep 1
done
adb shell settings put system user_rotation 0

echo "== monkey: 3 rounds x 4000 random events"
for seed in 11 22 33; do
  adb shell monkey -p $PKG -s $seed --throttle 40 --pct-syskeys 0 --pct-appswitch 5 --ignore-security-exceptions -v 4000 > $OUT/monkey-$seed.txt 2>&1
  echo "seed $seed: $(grep -E 'Events injected|Monkey finished|aborted' $OUT/monkey-$seed.txt | tr '\n' ' ')"
  grep -E "CRASH|ANR|Monkey aborted" $OUT/monkey-$seed.txt && fail=1
  adb shell pidof $PKG >/dev/null || echo "app not running after seed $seed"
done

echo "== memory"
adb shell dumpsys meminfo $PKG | tee $OUT/meminfo.txt | head -40

adb logcat -d > $OUT/logcat.txt
if grep -n -A30 "FATAL EXCEPTION" $OUT/logcat.txt | grep -B2 -A30 "Process: $PKG" > $OUT/crashes.txt; then
  echo "::error::TransGram crashed during the stress test"; cat $OUT/crashes.txt; fail=1
fi
if grep -q "ANR in $PKG" $OUT/logcat.txt; then echo "::error::TransGram froze (ANR)"; grep -A20 "ANR in $PKG" $OUT/logcat.txt; fail=1; fi
grep -E "ThisTime|TotalTime" $OUT/startup.txt
exit $fail
