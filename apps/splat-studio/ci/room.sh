#!/bin/bash
# Opens the room screen in the running emulator, which has no ARCore: it must say so and stay open.
# Needs start-brush.sh first.
set -u
app=io.b8z.splatstudio
adb shell pm grant $app android.permission.CAMERA
adb shell am force-stop $app
adb logcat -c
adb shell am start -W -n $app/.RoomActivity
sleep 8
adb exec-out screencap -p > emulator/room.png
adb logcat -d > emulator/room-logcat.txt
if [ -z "$(adb shell pidof $app)" ] || grep -q 'FATAL EXCEPTION' emulator/room-logcat.txt; then
    grep -A25 -E 'FATAL|UnsatisfiedLink' emulator/room-logcat.txt | head -60
    echo "::error::The room screen closed"
    exit 1
fi
echo "The room screen stayed open"
