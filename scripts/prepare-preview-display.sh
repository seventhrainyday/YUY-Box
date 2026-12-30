#!/usr/bin/env bash
set -euo pipefail

# Pixel 6 viewport, 4/9 of the pixels. Configure the physical framebuffer before
# boot: a post-boot wm override leaves the native framebuffer at 1080x2400.
case ${1:?Expected Android API level required} in
    26) exit 0 ;;
    34) ;;
    *) exit 1 ;;
esac
[[ ${GITHUB_ACTIONS:-} == true ]]
case ${2:?Expected configure or verify} in
    configure)
        config="${ANDROID_AVD_HOME:-$HOME/.android/avd}/test.avd/config.ini"
        [[ -f "$config" && ! -L "$config" ]]
        sed -i -E '/^(hw\.lcd\.(width|height|density)|skin\.(name|path))[[:space:]]*=/d' "$config"
        printf '\nhw.lcd.width=720\nhw.lcd.height=1600\nhw.lcd.density=280\nskin.name=720x1600\nskin.path=720x1600\n' >> "$config"
        ;;
    verify)
        [[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
        [[ "$(adb shell wm size | tr -d '\r')" == 'Physical size: 720x1600' ]]
        [[ "$(adb shell wm density | tr -d '\r')" == 'Physical density: 280' ]]
        # Print only the active GLES renderer line, never the full list of surfaces.
        adb shell dumpsys SurfaceFlinger | tr -d '\r' | awk '/^[[:space:]]*GLES:/ && !seen++ {print}'
        echo 'Verified native 720x1600 display at 280 dpi'
        ;;
    *) exit 1 ;;
esac
