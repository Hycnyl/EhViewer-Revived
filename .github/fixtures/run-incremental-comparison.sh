#!/usr/bin/env bash
set -euo pipefail
adb shell cmd connectivity airplane-mode enable
adb shell svc wifi disable
adb shell svc data disable
result="$RUNNER_TEMP/incremental-evidence"
mkdir -p "$result"
: > "$result/timings.txt"
: > "$result/interruptions.txt"
test_package="$PACKAGE_NAME.test"
runner="$test_package/androidx.test.runner.AndroidJUnitRunner"
for build in baseline candidate; do
  adb uninstall "$test_package" || true
  adb uninstall "$PACKAGE_NAME" || true
  adb install "$RUNNER_TEMP/apks/$build/app.apk"
  adb install "$RUNNER_TEMP/apks/$build/test.apk"
  adb logcat -c
  adb shell am instrument -w -r -e class "$TEST_CLASS" -e iterations 4 -e measurementBuild "$build" "$runner" | tee "$result/$build.txt"
  grep -F 'OK (1 test)' "$result/$build.txt"
  adb logcat -d -s IncrementalIoMeasurement:I >> "$result/timings.txt"
  if [[ "$build" == baseline ]]; then
    adb shell am instrument -w -r -e class com.hippo.ehviewer.spider.LegacyInterruptedCopyProbe "$runner" | tee "$result/legacy.txt"
    grep -F 'OK (1 test)' "$result/legacy.txt"
    adb logcat -d -s LegacyInterruptedCopy:I >> "$result/interruptions.txt"
  else
    stop_class=com.hippo.ehviewer.spider.IncrementalForceStopProbe
    adb shell am instrument -w -r -e class "$stop_class#stopBetweenStagingAndPublish" "$runner" > "$result/stop.txt" 2>&1 &
    instrumentation=$!
    ready=0
    for _ in $(seq 1 60); do
      adb logcat -d -s IncrementalForceStop:I > "$result/force-boundary.txt"
      if grep -Fq READY_TO_KILL "$result/force-boundary.txt"; then ready=1; break; fi
      sleep 1
    done
    if [[ "$ready" != 1 ]]; then
      adb shell am force-stop "$PACKAGE_NAME"
      wait "$instrumentation" || true
      cat "$result/stop.txt"
      exit 1
    fi
    adb shell am force-stop "$PACKAGE_NAME"
    wait "$instrumentation" || true
    adb shell am instrument -w -r -e class "$stop_class#retryAfterProcessDeath" "$runner" | tee "$result/retry.txt"
    grep -F 'OK (1 test)' "$result/retry.txt"
    adb logcat -d -s IncrementalForceStop:I >> "$result/interruptions.txt"
  fi
done
