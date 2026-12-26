#!/bin/bash
# Boots the gauntlet emulator headless and prepares Dash for typed tasks sent from adb.
# Usage: scripts/gauntlet/emu.sh [up|stop]     (run from anywhere; "up" is the default)
# Every adb call names the emulator: a real phone may be attached and must never be touched.
set -euo pipefail
cd "$(dirname "$0")/../.."
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
export JAVA_HOME="${JAVA_HOME:-$PWD/.gradle/dan-qa/jdk/Contents/Home}"
PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$ANDROID_HOME/cmdline-tools/latest/bin:$PATH"
AVD=dash_gauntlet
SERIAL=emulator-5554
OUT=build/gauntlet
PIDFILE=$OUT/emulator.pid
APP=com.dandroid.debug
CONTROLS=$APP/com.dash.control.DashWindows
adb() { command adb -s "$SERIAL" "$@"; }

if [ "${1:-up}" = stop ]; then
    # Only the emulator this script started.
    [ -f "$PIDFILE" ] && kill "$(cat "$PIDFILE")" 2>/dev/null && echo "stopped $(cat "$PIDFILE")"
    rm -f "$PIDFILE"
    exit 0
fi

mkdir -p "$OUT"
if ! avdmanager list avd -c 2>/dev/null | grep -qx "$AVD"; then
    echo no | avdmanager create avd -n "$AVD" -k "system-images;android-35;google_apis;x86_64" -d pixel_6 >/dev/null
fi
if ! command adb devices | grep -q "^$SERIAL"; then
    nohup emulator -avd "$AVD" -port 5554 -no-window -no-audio -no-boot-anim -no-snapshot-save \
        -memory 3072 -gpu host >"$OUT/emulator.log" 2>&1 &
    echo $! >"$PIDFILE"
    echo "emulator pid $(cat "$PIDFILE")"
fi
command adb -s "$SERIAL" wait-for-device
until [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; do sleep 2; done
echo "booted"

# Dash ships arm64 libraries only; the x86_64 image runs them through its translator.
adb install -r -g app/build/outputs/apk/debug/app-debug.apk
adb install -r -g fixture/build/outputs/apk/debug/fixture-debug.apk

adb shell settings put global window_animation_scale 0
adb shell settings put global transition_animation_scale 0
adb shell settings put global animator_duration_scale 0
adb shell settings put secure show_ime_with_hard_keyboard 1
adb shell svc power stayon true
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
# A broadcast receiver may start the session's foreground service only from an exempt app.
adb shell cmd deviceidle whitelist +$APP >/dev/null
adb shell pm grant $APP android.permission.POST_NOTIFICATIONS
# Starting the process first lets Android bind Dash Controls as soon as it is enabled.
adb shell settings put secure enabled_accessibility_services "$CONTROLS"
adb shell settings put secure accessibility_enabled 1
for _ in $(seq 30); do
    adb shell dumpsys accessibility | grep -A3 "Bound services" | grep -q DashWindows && break
    sleep 1
done
adb shell dumpsys accessibility | grep -A3 "Bound services" | grep -q DashWindows \
    || { echo "Dash Controls did not bind"; exit 1; }
# A fresh boot keeps every core busy for minutes; app launches then outlast Dash's screen-read limit.
for _ in $(seq 40); do
    load=$(adb shell cat /proc/loadavg | cut -d. -f1)
    [ "$load" -lt 3 ] && break
    echo "waiting for the emulator to go quiet (load $load)"
    sleep 15
done
adb shell input keyevent KEYCODE_HOME
echo "ready: Dash Controls bound on $SERIAL"
