#!/usr/bin/env bash
# Sets the emulator to Wednesday, 14 October 2026, 10:05 in Japan, a school day in the second half year.
# The made-up test data follows the device date; the fixed date keeps weekends out of the results.
# A freshly started emulator can still take the real time once, so the date has to hold for a while.
set -euo pipefail
adb shell settings put global auto_time 0
for attempt in 1 2 3 4 5 6; do
  adb shell su 0 date -u 101401052026.00
  adb shell su 0 am broadcast -a android.intent.action.TIME_SET >/dev/null
  held=yes
  for check in 1 2 3 4 5; do
    sleep 3
    if [ "$(adb shell date -u +%F | tr -d '\r')" != 2026-10-14 ]; then held=no; break; fi
  done
  if [ "$held" = yes ]; then adb shell date; exit 0; fi
  echo "The emulator went back to the real time (attempt $attempt)"
done
echo 'The emulator does not keep the test date' >&2
exit 1
