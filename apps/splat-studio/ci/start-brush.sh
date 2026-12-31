#!/bin/bash
# Installs the app in the running emulator, opens Brush and sees whether it stays open.
set -u
mkdir -p emulator
adb root && adb wait-for-device
adb install -r apps/splat-studio/app/build/outputs/apk/release/*.apk || exit 1
adb logcat -c
adb shell am start -W -n io.b8z.splatstudio/.BrushActivity
alive=0
for _ in $(seq 10); do
    sleep 3
    pid="$(adb shell pidof io.b8z.splatstudio:brush)"
    [ -n "$pid" ] || { alive=0; break; }
    alive=$((alive + 1))
done
adb logcat -d > emulator/logcat.txt
adb exec-out screencap -p > emulator/brush.png
adb shell cat /data/data/io.b8z.splatstudio/files/brush_panic.txt /data/data/io.b8z.splatstudio/files/java_error.txt 2>/dev/null | tee emulator/errors.txt
grep -E 'FATAL|AndroidRuntime|UnsatisfiedLink|NoSuchMethod|Abort message|libc  *: Fatal|RustStdoutStderr|panicked' emulator/logcat.txt | head -60
[ "$alive" = 10 ] && echo "Brush stayed open for 30 s" || { echo "::error::Brush closed by itself"; exit 1; }
