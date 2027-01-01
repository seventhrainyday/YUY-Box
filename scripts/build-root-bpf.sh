#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/root-native-common.sh"
for pair in 'arm64-v8a aarch64-linux-android26' 'armeabi-v7a armv7a-linux-androideabi26' 'x86 i686-linux-android26' 'x86_64 x86_64-linux-android26'; do
    read -r abi target <<< "$pair"
    mkdir -p "$ROOT/app/src/main/jniLibs/$abi"
    "$NDK_BIN/$target-clang" -std=c11 -D_GNU_SOURCE -O2 -fPIE -pie \
        -Wall -Wextra -Werror -Wl,-z,max-page-size=16384 \
        "$ROOT/scripts/root-ebpf/root_bpf.c" -o "$ROOT/app/src/main/jniLibs/$abi/libyuyroot_bpf.so"
done
