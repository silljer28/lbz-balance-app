#!/bin/bash
# Installs lbz-balance.apk on an emulator of the given Android API level and goes through what can be checked without
# Bluetooth: opening, showing a log, pressing Connect, and running out of sight. Leaves what it saw in start-check/.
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
adb shell pm grant $app android.permission.ACCESS_FINE_LOCATION
adb shell settings put secure location_mode 3

# Start with a saved adapter and two readings two minutes apart, so the screen has something to show and Connect
# goes straight to a run.
put() { adb shell "run-as $app sh -c 'mkdir -p $(dirname "$1") && cat > $1'"; }
echo "<map><string name=\"name\">vLinker MC-IOS</string></map>" | put shared_prefs/lbz.xml
now=$(adb shell date +%s | tr -d '\r')
put files/balance_log.csv <<CSV
$(( now - 150 ))000,-2.840,-2.950,2.380,5.590,0.000,2.530,-2.580,-2.280,8.984,680,5593,5633,44,connected
$(( now - 30 ))000,-1.560,-2.630,3.340,-1.250,1.030,3.610,-1.560,-1.060,7.563,681,5593,5633,44,connected
CSV

fail() { echo "::error::Android API $api: $1"; exit 1; }
# The text on screen, one item to a line, with where it sits.
screen() {
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null
  adb exec-out cat /sdcard/ui.xml > "$out/ui.xml"
  python3 - "$out/ui.xml" <<'PY'
import html, re, sys
for tag in re.findall(r'<node [^>]*>', open(sys.argv[1], encoding='utf-8').read()):
    text, bounds, on = (re.search(k + r'="([^"]*)"', tag).group(1) for k in ('text', 'bounds', 'enabled'))
    if text: print(bounds, '' if on == 'true' else '(off)', html.unescape(text))
PY
}
tap() {
  read -r x y < <(screen | grep -E "\] +$1\$" | sed -E 's/\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\].*/\1 \2 \3 \4/' | awk '{print int(($1+$3)/2), int(($2+$4)/2)}')
  adb shell input tap "$x" "$y"
}

adb logcat -c
adb shell am start -W -n $app/.MainActivity
sleep 8
echo "--- on opening"; screen | tee "$out/open.txt"
grep -q "2 min apart" "$out/open.txt" || fail "the jump list does not show the gap"
grep -q "8.98\|7.56 mm" "$out/open.txt" || fail "the fuel rate is not shown"
grep -q "(off) Stop" "$out/open.txt" || fail "Stop is not switched off"

tap Connect
sleep 5
echo "--- after Connect"; screen | tee "$out/connect.txt"
grep -qE "no Bluetooth|Bluetooth is off" "$out/connect.txt" || fail "Connect did not report the missing Bluetooth"
grep -q "(off) Connect" "$out/connect.txt" && fail "Connect is still switched off after the run ended"

# The run above was over at once. Hold the service up by itself, and leave the app, as a long run would.
adb root > /dev/null; sleep 3; adb wait-for-device
adb shell am startservice -n $app/.ReadingService
sleep 2
adb shell dumpsys activity services $app | grep -q "isForeground=true" || fail "the service is not in the foreground"
adb shell input keyevent KEYCODE_HOME
sleep 5
adb shell am startservice -n $app/.ReadingService -a stop
sleep 1
adb shell am stopservice -n $app/.ReadingService || true # Android 10 reports a stopped service as a failure

adb logcat -d > "$out/logcat.txt"
if grep -A20 "FATAL EXCEPTION" "$out/logcat.txt"; then fail "the app crashed"; fi
adb shell ps -A 2> /dev/null | grep -q $app || adb shell ps | grep -q $app || fail "the app is not running"
echo "The app opened, showed its log, took a Connect press, and kept running out of sight."
