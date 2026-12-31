#!/bin/bash
# Trains the made-up scan in ./scan from the app's own buttons in the running emulator: the photos
# must be lined up, and Brush must still be training after a while. Needs start-brush.sh first.
# A software GPU is far too slow to finish a splat.
set -u
app=io.b8z.splatstudio
files=/sdcard/Android/data/$app/files
save() {
    adb logcat -d > emulator/train-logcat.txt
    adb exec-out screencap -p > emulator/train.png
    adb shell cat "$files/captures/room/transforms.json" > emulator/train-transforms.json 2>/dev/null
    adb shell cat /data/data/$app/files/brush_panic.txt /data/data/$app/files/java_error.txt 2>/dev/null | tee emulator/train-errors.txt
}
die() {
    save
    grep -E 'FATAL|AndroidRuntime|UnsatisfiedLink|Abort message|libc  *: Fatal|panicked' emulator/train-logcat.txt | head -40
    echo "::error::$1"
    exit 1
}
# Taps the first thing on screen whose text starts with $1; waits for it up to 60 s.
tap() {
    local at
    for _ in $(seq 20); do
        adb shell uiautomator dump /sdcard/ui.xml > /dev/null 2>&1
        at="$(adb shell cat /sdcard/ui.xml | python3 -c '
import re, sys
for text, box in re.findall(r"<node[^>]* text=\"([^\"]*)\"[^>]* bounds=\"([^\"]*)\"", sys.stdin.read()):
    if text.startswith(sys.argv[1]):
        a, b, c, d = map(int, re.findall(r"\d+", box))
        print((a + c) // 2, (b + d) // 2)
        break
' "$1")"
        # shellcheck disable=SC2086
        [ -n "$at" ] && { adb shell input tap $at; return 0; }
        sleep 3
    done
    die "no \"$1\" on screen"
}

adb shell am force-stop $app
adb shell am start -W -n $app/.StudioActivity
sleep 3
adb shell mkdir -p "$files/captures" && adb push scan "$files/captures/room" > /dev/null || die "could not copy the scan"
adb shell am force-stop $app
adb logcat -c
adb shell am start -W -n $app/.StudioActivity
tap Train
tap "Quick look"

for _ in $(seq 100); do
    adb shell cat "$files/captures/room/transforms.json" | grep -q '"aligned"' && break
    sleep 3
done
adb shell cat "$files/captures/room/transforms.json" | python3 -c '
import json, sys
t = json.load(sys.stdin)
a = t["splat_recorder"].get("aligned")
print("lined up:", a)
assert a and a["improved"] and a["light_matched"] and a["close_after"] > .9
assert t["ply_file_path"] == "init.ply" and all("light" in f and "arcore_matrix" in f for f in t["frames"])
' || die "the photos were not lined up"

for _ in $(seq 60); do
    adb logcat -d | grep -q 'Start training loop' && started=1 && break
    sleep 3
done
[ -n "${started:-}" ] || die "training did not start"
for _ in $(seq 30); do
    sleep 3
    [ -n "$(adb shell pidof $app:brush)" ] || die "Brush closed while training"
done
save
if grep -q 'Too many bindings of type StorageBuffers.*limit is 10' emulator/train-errors.txt; then
    # The emulator's own GPU, not Brush: its 28 outputs leave room for 10 buffers, and Brush needs 12.
    echo "::notice::The photos were lined up and Brush loaded them, but this emulator's GPU is too small to train on. See train-test.yml"
    exit 0
fi
[ -s emulator/train-errors.txt ] && die "Brush reported an error"
echo "Trained for 90 s without closing"
