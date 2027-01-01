#!/usr/bin/env bash
# CI only. Install a fresh split on a disposable 32-bit emulator, then run each
# Go runtime in its own process. Never re-sign the app or give the helper its key.
set -euo pipefail
[[ "$GITHUB_ACTIONS" == true && "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
[[ "$(adb shell getprop ro.product.cpu.abi | tr -d '\r')" == x86 ]]
[[ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" == 26 ]]
case "$1" in
    release) package=com.yuybox.app ;;
    debug) package=com.yuybox.app.debug ;;
    *) exit 2 ;;
esac
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
apk="app/build/outputs/apk/$1/app-x86-$1.apk"
adb install -t "$apk"
# Confirm Android accepts an in-place install of the signed split as well.
adb install -r -t "$apk"
installed=$(adb shell pm path "$package" | tr -d '\r')
[[ "$installed" == package:/data/app/*/base.apk ]]
digest=$(sha256sum "$apk" | cut -d' ' -f1)
[[ "$(adb exec-out cat "${installed#package:}" | sha256sum | cut -d' ' -f1)" == "$digest" ]]
printf 'commit=%s\n%s  %s\n' "$GITHUB_SHA" "$digest" "$(basename "$apk")" > "$work/smoke.txt"

sdk="$ANDROID_HOME/build-tools/37.0.0"
platform=$(find "$ANDROID_HOME/platforms" -name android.jar | sort -V | tail -1)
mkdir "$work/classes"
javac --release 8 -cp "$platform" -d "$work/classes" scripts/x86-smoke/KernelSmoke.java
"$sdk/d8" --lib "$platform" --min-api 26 --output "$work" "$work/classes/com/yuybox/smoke/KernelSmoke.class"
"$sdk/aapt2" link -I "$platform" --manifest scripts/x86-smoke/AndroidManifest.xml -o "$work/helper.apk"
(cd "$work" && zip -q helper.apk classes.dex)
export SMOKE_PASS
SMOKE_PASS=$(openssl rand -hex 24)
keytool -genkeypair -keystore "$work/helper.p12" -storetype PKCS12 -storepass:env SMOKE_PASS \
    -alias smoke -keyalg RSA -keysize 2048 -validity 2 -dname 'CN=YUY x86 CI' -noprompt
"$sdk/apksigner" sign --ks "$work/helper.p12" --ks-pass env:SMOKE_PASS "$work/helper.apk"
unset SMOKE_PASS
adb install -t "$work/helper.apk"
for engine in sing-box mihomo xray; do
    adb shell am force-stop com.yuybox.smoke
    timeout 90 adb shell am instrument -w -r -e type "$1" -e engine "$engine" \
        com.yuybox.smoke/.KernelSmoke | tr -d '\r' | tee "$work/result.txt"
    grep -Fxq 'INSTRUMENTATION_CODE: -1' "$work/result.txt"
    grep -E "^INSTRUMENTATION_RESULT: runtime=api=26 abi=x86 bits=32 engine=$engine version=v?[0-9]+[.][0-9]+[.][0-9]+$" \
        "$work/result.txt" | sed 's/^INSTRUMENTATION_RESULT: runtime=//' >> "$work/smoke.txt"
done
cp "$work/smoke.txt" x86-smoke.txt
head -n 2 "$work/smoke.txt" > "$work/root.txt"
echo 'overwrite-install=success' >> "$work/root.txt"
for executable in libyuyroot.so libyuyroot_mihomo.so libyuyroot_xray.so libyuyroot_bridge.so libyuyroot_bpf.so; do
    adb shell am force-stop com.yuybox.smoke
    timeout 90 adb shell am instrument -w -r -e type "$1" -e executable "$executable" \
        com.yuybox.smoke/.KernelSmoke | tr -d '\r' | tee "$work/result.txt"
    grep -Fxq 'INSTRUMENTATION_CODE: -1' "$work/result.txt"
    grep -E '^INSTRUMENTATION_RESULT: rootRuntime=ROOT_NATIVE_LOADED abi=x86 executable=[a-z0-9_.]+ sha256=[a-f0-9]{64} version=[0-9.]+$' \
        "$work/result.txt" | sed 's/^INSTRUMENTATION_RESULT: rootRuntime=//' >> "$work/root.txt"
done
cp "$work/root.txt" root-native-smoke.txt
