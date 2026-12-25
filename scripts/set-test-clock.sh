#!/usr/bin/env bash
# Sets the emulator to Wednesday, 14 October 2026, 10:05 in Japan, a school day in the second half year.
# The made-up test data follows the device date; the fixed date keeps weekends out of the results.
set -euo pipefail
adb shell settings put global auto_time 0
adb shell su 0 date -u 101401052026.00
adb shell su 0 am broadcast -a android.intent.action.TIME_SET >/dev/null
adb shell date
[ "$(adb shell date -u +%F | tr -d '\r')" = 2026-10-14 ]
