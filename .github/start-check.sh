#!/bin/bash
# Installs lbz-balance.apk on an emulator of the given Android API level, opens it, presses Connect,
# and fails if the app is not still running. Leaves a screenshot and the device log in start-check/.
set -euo pipefail
api=$1
app=ca.silljer.lbzbalance
out=start-check
mkdir -p "$out"

echo 'KERNEL=="kvm", GROUP="kvm", MODE="0666", OPTIONS+="static_node=kvm"' | sudo tee /etc/udev/rules.d/99-kvm.rules
sudo udevadm control --reload-rules
sudo udevadm trigger --name-match=kvm

export PATH="$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH"
# avdmanager and the emulator do not agree on a default folder, so name one.
export ANDROID_AVD_HOME="$HOME/avd"
mkdir -p "$ANDROID_AVD_HOME"
image="system-images;android-$api;google_apis;x86"
yes | sdkmanager --install "$image" emulator platform-tools > /dev/null || true
echo no | avdmanager create avd --force --name head-unit --package "$image"
emulator -avd head-unit -no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader_indirect -skin 1024x600 > "$out/emulator.log" 2>&1 &
emulator=$!
trap 'kill $emulator 2> /dev/null || true' EXIT

for _ in $(seq 100); do
  [ "$(adb shell getprop sys.boot_completed 2> /dev/null | tr -d '\r')" = 1 ] && break
  kill -0 $emulator 2> /dev/null || break
  sleep 3
done
if [ "$(adb shell getprop sys.boot_completed 2> /dev/null | tr -d '\r')" != 1 ]; then
  echo "::error::The emulator did not start"
  tail -40 "$out/emulator.log"
  exit 1
fi
adb shell wm density 160
adb shell input keyevent 82

echo "Android $(adb shell getprop ro.build.version.release), API $(adb shell getprop ro.build.version.sdk)"
adb install lbz-balance.apk
adb shell pm grant $app android.permission.ACCESS_FINE_LOCATION || true
adb logcat -c
adb shell am start -W -n $app/.MainActivity
sleep 8
adb exec-out screencap -p > "$out/open.png"

# Press Connect by its label, wherever it sits on the screen.
adb shell uiautomator dump /sdcard/ui.xml > /dev/null
adb pull /sdcard/ui.xml "$out/ui.xml" > /dev/null
read -r x y < <(python3 - "$out/ui.xml" <<'PY'
import re, sys
b = re.search(r'text="Connect"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', open(sys.argv[1]).read())
x1, y1, x2, y2 = map(int, b.groups())
print((x1 + x2) // 2, (y1 + y2) // 2)
PY
)
adb shell input tap "$x" "$y"
sleep 5
adb exec-out screencap -p > "$out/connect.png"

adb logcat -d > "$out/logcat.txt"
if grep -A20 "FATAL EXCEPTION" "$out/logcat.txt"; then
  echo "::error::The app crashed on Android API $api"
  exit 1
fi
if [ -z "$(adb shell pidof $app || true)" ] && ! adb shell ps | grep -q $app; then
  echo "::error::The app is not running on Android API $api"
  exit 1
fi
echo "The app opened, took a Connect press and is still running."
