#!/usr/bin/env bash
# Only use on the disposable Android CI emulator. Never clear a user's app data.
set -euo pipefail
[[ "$GITHUB_ACTIONS" == true && "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
package=com.yuybox.app.debug
work=$(mktemp -d)
peers_pid=''
cleanup() {
    if [[ -n "$peers_pid" ]]; then kill "$peers_pid" 2>/dev/null || true; fi
    rm -rf "$work"
}
trap cleanup EXIT
sdk="$ANDROID_HOME/build-tools/37.0.0"
platform=$(find "$ANDROID_HOME/platforms" -name android.jar | sort -V | tail -1)
mkdir "$work/classes"
javac --release 8 -cp "$platform" -d "$work/classes" scripts/app-route/ProbeProvider.java
"$sdk/d8" --lib "$platform" --min-api 26 --output "$work" "$work/classes/com/yuybox/probe/ProbeProvider.class"
# The probes are independent APKs. AGP need not create ~/.android/debug.keystore.
export PROBE_STORE_PASS
PROBE_STORE_PASS=$(openssl rand -hex 24)
keytool -genkeypair -keystore "$work/probes.p12" -storetype PKCS12 -storepass:env PROBE_STORE_PASS \
    -alias probe -keyalg RSA -keysize 2048 -validity 2 -dname 'CN=YUY Emulator Probe' -noprompt
for suffix in selected control; do
    probe="com.yuybox.probe.$suffix"
    cat > "$work/AndroidManifest.xml" <<MANIFEST
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="$probe">
    <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="34" />
    <uses-permission android:name="android.permission.INTERNET" />
    <application android:testOnly="true">
        <provider android:name="com.yuybox.probe.ProbeProvider" android:authorities="$probe" android:exported="true" />
    </application>
</manifest>
MANIFEST
    "$sdk/aapt2" link -I "$platform" --manifest "$work/AndroidManifest.xml" -o "$work/$suffix.apk"
    (cd "$work" && zip -q "$suffix.apk" classes.dex)
    "$sdk/apksigner" sign --ks "$work/probes.p12" --ks-pass env:PROBE_STORE_PASS "$work/$suffix.apk"
    "$sdk/apksigner" verify "$work/$suffix.apk"
    adb install -t -r "$work/$suffix.apk"
done
unset PROBE_STORE_PASS
# AGP versions differ on whether they retain the test runner APK.
test_apk=$(find app/build/outputs/apk/androidTest/debug -name '*.apk' -print -quit)
adb install -t -r "$test_apk"
python3 scripts/app-route/peers.py "$work/ports" &
peers_pid=$!
for attempt in {1..50}; do [[ -s "$work/ports" ]] && break; sleep 0.1; done
read -r direct selected default < "$work/ports"
echo "commit=$GITHUB_SHA" > app-route.txt
failed=0
for engine in sing-box mihomo xray; do
    echo "Exercising $engine through Android VpnService"
    adb shell pm clear "$package" | grep -q Success
    adb shell appops set "$package" ACTIVATE_VPN allow
    if ! timeout 180 adb shell am instrument -w -r \
        -e class com.yuybox.app.service.AppRouteVpnTest -e engine "$engine" \
        -e direct "$direct" -e selected "$selected" -e default "$default" \
        "$package.test/androidx.test.runner.AndroidJUnitRunner" | tee "$work/$engine.log" ||
        ! grep -Fq 'OK (1 test)' "$work/$engine.log"; then
        echo "::error::$engine VPN test failed"
        failed=1
    fi
    adb exec-out run-as "$package" cat files/app-route.txt | tee -a app-route.txt || failed=1
done
exit "$failed"
