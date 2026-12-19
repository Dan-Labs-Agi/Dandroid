#!/bin/sh
# Time Sico steps on the phone for one engine setting. Usage: scripts/bench.sh <variant> [edge] [runs]
# Variants are listed in app/src/androidTest/java/com/dandroid/SicoBenchmark.kt.
export MSYS_NO_PATHCONV=1
pkg=com.dandroid.debug
adb shell am force-stop $pkg
adb logcat -G 16M; adb logcat -c
adb shell am instrument -w -e class com.dandroid.SicoBenchmark -e variant "$1" -e edge "${2:-640}" -e runs "${3:-3}" \
  $pkg.test/androidx.test.runner.AndroidJUnitRunner | grep -vE "^\s+at |^$" | head -20
adb logcat -d -s SicoBench:I DandroidAgent:I | grep -E "RESULT|run [0-9]|loaded|failed|Error"
adb shell dumpsys thermalservice | grep -m1 "Thermal Status"
