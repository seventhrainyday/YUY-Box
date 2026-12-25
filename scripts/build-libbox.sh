#!/usr/bin/env bash
# Reproducible sing-box libbox AAR build for YUY-Box.
# Usage: scripts/build-libbox.sh [--platform android/arm64,android/arm,android/amd64]
# Requirements: go >= 1.26, Android SDK with platforms;android-24, build-tools, NDK 28.0.13004108,
#               JDK 17, gomobile/gobind github.com/sagernet/gomobile@v0.1.13, Android platform-tools.
# On x86_64 hosts the official flow works unchanged. On arm64 Linux hosts the NDK ships only
# x86_64 binaries; YUY-Box's build used a patched gomobile ("prebuilt/linux-aarch64" wrapper using
# the host's native clang-19 against the NDK sysroot). See docs/BUILDING.md.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SING_BOX_TAG="${SING_BOX_TAG:-v1.14.11}"
WORK="${WORK:-${TMPDIR:-/tmp}/yuybox-libbox-build}"
PLATFORM_ARG=()
if [ "${1:-}" = "--platform" ] && [ -n "${2:-}" ]; then PLATFORM_ARG=(-platform "$2"); shift 2; fi
mkdir -p "$WORK"
if [ ! -d "$WORK/sing-box/.git" ]; then
  git clone --depth 1 --branch "$SING_BOX_TAG" https://github.com/SagerNet/sing-box.git "$WORK/sing-box"
fi
cd "$WORK/sing-box"
git checkout -q "$SING_BOX_TAG"
export PATH="/usr/local/go/bin:${GOPATH:-$HOME/go}/bin:$PATH"
export GOPATH="${GOPATH:-$HOME/go}"
export ANDROID_HOME="${ANDROID_HOME:-/root/android-sdk}"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-17-openjdk-arm64}"
rm -rf build
go run ./cmd/internal/build_libbox -target android "${PLATFORM_ARG[@]}"
mkdir -p "$ROOT/app/libs"
# The upstream script emits libbox.aar (API 24) and libbox-legacy.aar (API 21, unused by YUY-Box).
cp libbox.aar "$ROOT/app/libs/libbox.aar"
echo "Built $(ls -lh "$ROOT/app/libs/libbox.aar" | awk '{print $5}') from $(git describe --tags --always)"
