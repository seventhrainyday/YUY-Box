#!/usr/bin/env bash
set -euo pipefail

# AGP normally uninstalls the app (including its internal PNGs) after connected tests.
# Keep it on this disposable emulator until run-as has exported the evidence.
./gradlew --no-daemon "$@" -Pandroid.testInstrumentationRunnerArguments.notClass=com.yuybox.app.service.AppRouteVpnTest -Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true :app:connectedDebugAndroidTest
bash scripts/collect-appearance-screenshots.sh

bash scripts/collect-ui-screen-previews.sh
