#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ROOT_SOURCE="${RUNNER_TEMP:?GitHub Actions runner required}/yuy-root-singbox"
PIN=68c269c0f816ab3740a29f8531ba544e56694506
mkdir -p "$ROOT_SOURCE"
git -C "$ROOT_SOURCE" init -q
git -C "$ROOT_SOURCE" fetch --depth 1 https://github.com/SagerNet/sing-box.git refs/tags/v1.14.12
[ "$(git -C "$ROOT_SOURCE" rev-parse 'FETCH_HEAD^{commit}')" = "$PIN" ]
git -C "$ROOT_SOURCE" checkout --detach "$PIN"
NDK_BIN="${ANDROID_NDK_HOME:?NDK required}/toolchains/llvm/prebuilt/linux-x86_64/bin"
cd "$ROOT_SOURCE"
export CGO_ENABLED=1 GOOS=android GOMAXPROCS=3 GOGC=100 GOMEMLIMIT=4GiB
for pair in 'arm64-v8a arm64 aarch64-linux-android26' 'armeabi-v7a arm armv7a-linux-androideabi26' 'x86 386 i686-linux-android26' 'x86_64 amd64 x86_64-linux-android26'; do
    read -r abi arch target <<< "$pair"
    mkdir -p "$ROOT/app/src/main/jniLibs/$abi"
    GOARCH="$arch" GOARM=7 CC="$NDK_BIN/$target-clang" CXX="$NDK_BIN/$target-clang++" \
      go build -p 3 -trimpath -buildvcs=false \
      -tags 'with_quic,with_wireguard,with_utls,with_clash_api,badlinkname,tfogo_checklinkname0' \
      -ldflags "-X github.com/SagerNet/sing-box/constant.Version=1.14.12 -checklinkname=0 -s -w -buildid=" \
      -o "$ROOT/app/src/main/jniLibs/$abi/libyuyroot.so" ./cmd/sing-box
    test -x "$ROOT/app/src/main/jniLibs/$abi/libyuyroot.so"
done
