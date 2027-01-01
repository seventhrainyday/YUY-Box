#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/root-native-common.sh"
PIN=d9dca26c7ad0e494492244f0309e80ee583e739e
root_fetch bridge https://github.com/heiher/hev-socks5-tunnel.git 2.18.0 "$PIN"
git -C "$ROOT_SOURCE" submodule update --init --recursive --depth 1
# Submodules are pinned by the reviewed parent commit, never their branch tips.
if git -C "$ROOT_SOURCE" submodule status --recursive | grep -Eq '^[-+U]'; then
    echo 'root bridge submodule revision mismatch' >&2
    exit 1
fi
"$ANDROID_NDK_HOME/ndk-build" -C "$ROOT_SOURCE" \
    NDK_PROJECT_PATH=. APP_BUILD_SCRIPT=Android.mk NDK_APPLICATION_MK=Application.mk \
    APP_PLATFORM=android-26 APP_ABI="$ROOT_NATIVE_ABIS" \
    APP_MODULES=hev-socks5-tunnel-bin APP_PIE=true \
    NDK_OUT="$ROOT_NATIVE_WORK/bridge-obj" NDK_LIBS_OUT="$ROOT_NATIVE_WORK/bridge-libs" -j3
for abi in $ROOT_NATIVE_ABIS; do
    mkdir -p "$ROOT/app/src/main/jniLibs/$abi"
    install -m 755 "$ROOT_NATIVE_WORK/bridge-libs/$abi/hev-socks5-tunnel-bin" \
        "$ROOT/app/src/main/jniLibs/$abi/libyuyroot_bridge.so"
done
