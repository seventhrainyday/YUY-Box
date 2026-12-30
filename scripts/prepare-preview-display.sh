#!/usr/bin/env bash
set -euo pipefail

# Preserve the Pixel 6 viewport (1080x2400 at 420 dpi) while allocating only
# 4/9 as many pixels per full-screen capture on the API 34 software renderer.
# Keep the other matrix entry at native resolution for comparison.
case ${1:?Expected Android API level required} in
    26) exit 0 ;;
    34) ;;
    *) exit 1 ;;
esac
[[ ${GITHUB_ACTIONS:-} == true && "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
adb shell wm size 720x1600
adb shell wm density 280
adb shell wm size | tr -d '\r' | grep -Fx 'Override size: 720x1600'
adb shell wm density | tr -d '\r' | grep -Fx 'Override density: 280'
