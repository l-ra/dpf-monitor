#!/usr/bin/env bash
set -euo pipefail

APK="$1"
PACKAGE="cz.dpf.monitor"
ACTIVITY="$PACKAGE/.MainActivity"

echo "Installing $APK"
adb install -r "$APK"

# Avoid blocking startup with permission dialogs in an emulator without BLE.
for p in android.permission.BLUETOOTH_CONNECT android.permission.BLUETOOTH_SCAN android.permission.POST_NOTIFICATIONS; do
  adb shell pm grant "$PACKAGE" "$p" || true
done

check_alive() {
  local label="$1"
  local pid
  pid=$(adb shell pidof "$PACKAGE" | tr -d '\r' || true)
  if [ -z "$pid" ]; then
    echo "::error::DPF Monitor died: $label"
    adb logcat -d -v time -s AndroidRuntime:E ActivityTaskManager:E | tail -n 180
    exit 1
  fi
  if adb logcat -d -v time -s AndroidRuntime:E | grep -q "Process: $PACKAGE,"; then
    echo "::error::DPF Monitor AndroidRuntime FATAL exception: $label"
    adb logcat -d -v time -s AndroidRuntime:E | tail -n 180
    exit 1
  fi
  echo "Startup OK ($label), pid=$pid"
}

adb logcat -c
adb shell am start -W -n "$ACTIVITY"
sleep 8
check_alive "cold start"

# The service is deliberately non-exported. ADB shell must not start it
# directly; its notification is exercised only through in-app/CDM flows.

# Open the Graphs tab to exercise view recreation.
size=$(adb shell wm size | head -1 | grep -oE '[0-9]+x[0-9]+' | tail -1)
w=$(printf '%s' "$size" | cut -d x -f1)
h=$(printf '%s' "$size" | cut -d x -f2)
if [ -n "$w" ] && [ -n "$h" ]; then
  adb shell input tap $((w * 3 / 4)) $((h - 110)) || true
  sleep 3
  check_alive "graphs tab"
fi

# The Android 15 emulator may leave Bluetooth RequestPermissionActivity
# above the app when first-run wizard asks to enable a nonexistent radio.
# Dismiss that system modal before measuring a clean second launch.
adb shell input keyevent KEYCODE_BACK || true
sleep 1
adb shell am force-stop "$PACKAGE"
adb shell am start -W -n "$ACTIVITY"
sleep 5
if [ -z "$(adb shell pidof "$PACKAGE" | tr -d '\r' || true)" ]; then
  echo "::warning::Bluetooth system dialog intercepted relaunch; dismissing and retrying once"
  adb shell input keyevent KEYCODE_BACK || true
  adb shell am start -W -n "$ACTIVITY"
  sleep 5
fi
check_alive "second launch"

# Include a real SQLite/ZIP instrumentation test: unlike JVM unit tests this
# catches an empty communication.txt or broken Android database export.
echo "Running Android instrumentation tests"
gradle --no-daemon :app:connectedDebugAndroidTest

echo "Android emulator startup smoke test passed"
