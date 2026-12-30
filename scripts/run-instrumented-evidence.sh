#!/usr/bin/env bash
set -euo pipefail

# AGP normally uninstalls the app (including its internal PNGs) after connected tests.
# Keep it on this disposable emulator until run-as has exported the evidence.
./gradlew --no-daemon "$@" -Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true :app:connectedDebugAndroidTest
bash scripts/collect-appearance-screenshots.sh

# Full-screen empty/disconnected previews are separate from the fixed 12 component captures.
mkdir -p ui-screen-previews
for screen in home-dark home-light nodes-light routing-light theme-picker-light; do
  adb exec-out run-as com.yuybox.app.debug cat "files/ui-screen-previews/$screen.png" > "ui-screen-previews/$screen.png"
  test -s "ui-screen-previews/$screen.png"
done
