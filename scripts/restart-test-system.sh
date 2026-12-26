#!/usr/bin/env bash
# Restarts the Android system of the emulator once.
# On Android 10 it can start before the emulator has passed on the memory limit. Every app then gets 16 MB, not 512 MB.
set -euo pipefail
[ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" = 29 ] || exit 0
limit=$(adb shell getprop dalvik.vm.heapsize | tr -d '\r')
[ -n "$limit" ] || { echo 'The emulator has no memory limit for apps' >&2; exit 1; }
adb shell su 0 stop
adb shell su 0 setprop sys.boot_completed 0
adb shell su 0 start
for attempt in $(seq 60); do
  sleep 3
  if [ "$(adb shell getprop sys.boot_completed | tr -d '\r')" = 1 ] && adb shell pm path android >/dev/null 2>&1; then
    adb shell input keyevent 82
    echo "The Android system started again with a limit of $limit"
    exit 0
  fi
done
echo 'The Android system did not start again' >&2
exit 1
