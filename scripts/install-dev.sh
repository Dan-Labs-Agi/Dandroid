#!/bin/sh
# Build the debug app, install it over the existing one and keep Dandroid Controls (Dev) switched on.
set -e
cd "$(dirname "$0")/.."
./gradlew -q :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
service=com.dandroid.debug/com.dandroid.skydive.SkydiveWindows
enabled=$(adb shell settings get secure enabled_accessibility_services | tr -d '\r')
case ":$enabled:" in
  *":$service:"*) ;;
  ":null:"|"::") adb shell settings put secure enabled_accessibility_services "$service" ;;
  *) adb shell settings put secure enabled_accessibility_services "$enabled:$service" ;;
esac
adb shell settings put secure accessibility_enabled 1
adb shell am start -n com.dandroid.debug/com.dandroid.MainActivity
