#!/bin/bash
# Installs one built variant on the emulator (never a phone) and waits for Dash Controls to bind again.
set -euo pipefail
cd "$(dirname "$0")/../.."
adb() { command "${ANDROID_HOME:-$HOME/Library/Android/sdk}/platform-tools/adb" -s emulator-5554 "$@"; }
adb shell am broadcast -n com.dandroid.debug/com.dash.GauntletReceiver --es stop 1 >/dev/null
adb install -r -g "build/gauntlet/apk/$1.apk" >/dev/null
for _ in $(seq 40); do
    adb shell dumpsys accessibility | grep -A3 "Bound services" | grep -q DashWindows && { sleep 3; echo "installed $1"; exit 0; }
    sleep 1
done
echo "Dash Controls did not bind after installing $1"; exit 1
