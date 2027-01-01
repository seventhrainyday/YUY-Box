#!/usr/bin/env bash
# Shared, pinned Android executable build support. Sourced by build-root-*.sh.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ROOT_NATIVE_WORK="${RUNNER_TEMP:?GitHub Actions runner required}/yuy-root-native"
NDK_BIN="${ANDROID_NDK_HOME:?NDK required}/toolchains/llvm/prebuilt/linux-x86_64/bin"
ROOT_NATIVE_ABIS='arm64-v8a armeabi-v7a x86 x86_64'
mkdir -p "$ROOT_NATIVE_WORK"

root_fetch() {
    local component="$1" repository="$2" tag="$3" commit="$4"
    ROOT_SOURCE="$ROOT_NATIVE_WORK/$component"
    mkdir -p "$ROOT_SOURCE"
    git -C "$ROOT_SOURCE" init -q
    git -C "$ROOT_SOURCE" fetch --depth 1 "$repository" "refs/tags/$tag"
    [ "$(git -C "$ROOT_SOURCE" rev-parse 'FETCH_HEAD^{commit}')" = "$commit" ]
    git -C "$ROOT_SOURCE" checkout --detach --force "$commit"
    # The directory is private to this disposable component build. Never reuse stale patches.
    git -C "$ROOT_SOURCE" clean -ffd
}

root_go_build() {
    local package="$1" output="$2" tags="$3" flags="$4"
    local abi arch target
    export CGO_ENABLED=1 GOOS=android GOMAXPROCS=3 GOGC=100 GOMEMLIMIT=4GiB
    export CGO_LDFLAGS="${CGO_LDFLAGS:-} -Wl,-z,max-page-size=16384"
    for abi in $ROOT_NATIVE_ABIS; do
        case "$abi" in
            arm64-v8a) arch=arm64; target=aarch64-linux-android26;;
            armeabi-v7a) arch=arm; target=armv7a-linux-androideabi26;;
            x86) arch=386; target=i686-linux-android26;;
            x86_64) arch=amd64; target=x86_64-linux-android26;;
        esac
        mkdir -p "$ROOT/app/src/main/jniLibs/$abi"
        (
            cd "$ROOT_SOURCE"
            GOARCH="$arch" GOARM=7 CC="$NDK_BIN/$target-clang" CXX="$NDK_BIN/$target-clang++" \
              go build -p 3 -trimpath -buildvcs=false -buildmode=pie -tags "$tags" \
              -ldflags "$flags -checklinkname=0 -s -w -buildid=" \
              -o "$ROOT/app/src/main/jniLibs/$abi/$output" "$package"
        )
        test -x "$ROOT/app/src/main/jniLibs/$abi/$output"
    done
}
