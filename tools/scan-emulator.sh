#!/usr/bin/env bash
set -euo pipefail
bash gradlew installDebug installDebugAndroidTest
adb shell am instrument -w -r -e class app.bookscanner.processing.BookDeviceTest \
  app.bookscanner.test/androidx.test.runner.AndroidJUnitRunner | tee /tmp/instrumentation.log
grep -Eq 'OK \([0-9]+ tests?\)' /tmp/instrumentation.log
mkdir -p samples
for page in input ORIGINAL0 ORIGINAL1 COLOR0 COLOR1 BW0 BW1 GRAY0 GRAY1; do
  adb exec-out run-as app.bookscanner cat "files/samples/$page.png" > "samples/$page.png"
  test -s "samples/$page.png"
done
