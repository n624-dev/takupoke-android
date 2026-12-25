#!/usr/bin/env bash
# Takes the screenshots of every variant on the running emulator and prints them to the log.
# SCREENSHOT_VARIANTS: list of (phone|small|tablet)-(light|dark)-(ja|en)[-large]
# SCREENSHOT_SCENES: optional regular expression; only scenes with a matching name are taken.
set -euo pipefail
app=jp.n624.takupoke.android
device=/data/local/tmp/takupoke-screenshots
output="$RUNNER_TEMP/takupoke-screenshots"
variants=${SCREENSHOT_VARIANTS:-phone-light-ja}
scenes=${SCREENSHOT_SCENES:-.}
for variant in $variants; do
  [[ "$variant" =~ ^(phone|small|tablet)-(light|dark)-(ja|en)(-large)?$ ]] || { echo "Unknown variant: $variant" >&2; exit 1; }
done
# The value is passed through the device shell.
[[ "$scenes" =~ ^[a-z0-9.\|*-]+$ ]] || { echo 'Unsupported characters in the scene filter' >&2; exit 1; }

api=$(adb shell getprop ro.build.version.sdk | tr -d '\r')
language=
set_language() {
  local tag=ja-JP
  [[ "$1" == en ]] && tag=en-US
  if (( api >= 33 )); then
    adb shell cmd locale set-app-locales "$app" --user 0 --locales "$tag"
  elif [[ "$language" != "$tag" ]]; then
    # Android 12 and older have no language per app: change the device language and restart the system.
    adb root
    adb wait-for-device
    adb shell "setprop persist.sys.locale $tag; setprop sys.boot_completed 0; stop; start"
    timeout 240 bash -c 'until [[ "$(adb shell getprop sys.boot_completed | tr -d "\r")" == 1 ]]; do sleep 2; done'
    sleep 10
  fi
  language=$tag
}

./gradlew :app:installDebug :app:installDebugAndroidTest --no-daemon --no-build-cache --console=plain -Dorg.gradle.jvmargs=-Xmx4g
adb shell settings put global hide_error_dialogs 1
adb shell "rm -rf $device; mkdir -p $device"
mkdir -p "$output"
failed=0
for variant in $variants; do
  IFS=- read -r size theme lang large <<< "$variant"
  echo "::group::$variant"
  set_language "$lang"
  case "$size" in
    phone) adb shell wm size 720x1560; adb shell wm density 280;;
    small) adb shell wm size 720x1280; adb shell wm density 320;;
    tablet) adb shell wm size 1280x800; adb shell wm density 160;;
  esac
  if [[ "$theme" == dark ]]; then adb shell cmd uimode night yes; else adb shell cmd uimode night no; fi
  if [[ "$large" == large ]]; then adb shell settings put system font_scale 2.0; else adb shell settings put system font_scale 1.0; fi
  # Every variant starts at the same time of the made-up school day.
  bash scripts/set-test-clock.sh
  sleep 3
  result="$RUNNER_TEMP/screenshots-$variant.txt"
  timeout 1200 adb shell am instrument -w -r \
    -e package "$app.shots" -e takupokeScreenshots true \
    -e screenshotVariant "$variant" -e screenshotScenes "'$scenes'" \
    "$app.test/$app.OfflineRunner" < /dev/null > "$result" || true
  # The summary line exists only when the whole run ended normally.
  if ! grep -qE '^OK \(' "$result"; then
    failed=1
    echo "Failed scenes of $variant:"
    grep -vE '^INSTRUMENTATION_STATUS(_CODE)?: (numtests|current|id|stream|class|test)=|^INSTRUMENTATION_STATUS_CODE' "$result" | head -c 60000
    adb logcat -d -b crash | tail -n 60
  fi
  echo '::endgroup::'
done
# Pictures of the scenes that worked are printed even when others failed.
adb pull -q "$device/." "$output" 2>/dev/null || adb pull "$device/." "$output"
adb shell rm -rf "$device"
node scripts/screenshot-transfer.mjs encode "$output"
exit "$failed"
