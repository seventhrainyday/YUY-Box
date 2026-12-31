#!/usr/bin/env bash
# YUY-Box Mihomo JNI 构建入口（本机 / CI 都可用）：
#   从 MetaCubeX/mihomo 钉版源码构建四 ABI 的 libmihomo.so，并打包为
#   app/libs/libmihomo.aar（AndroidManifest.xml + jni/<abi>/libmihomo.so + 空 classes.jar）。
#
# 概要：
#   1. clone/fetch 钉版 tag 到 WORK，校验 commit（v1.19.36 钉死 d3dadabf36a8bc9b957f3b023e2b41d47cc17cd0）；
#   2. 复制 mihomo-jni/ 到 WORK/wrapper，加本地 replace 指向校验过的源码，go mod tidy；
#   3. 用 NDK clang（linux-aarch64 或 linux-x86_64 prebuilt）+ JDK jni.h 头文件，
#      CGO_ENABLED=1 GOOS=android 交叉编译 -buildmode=c-shared；
#   4. tags=with_gvisor,cmfa，ldflags 注入 constant.Version=v1.19.36。
#
# 依赖（脚本只探测，不写死本机路径）：
#   - Go >= 1.27（固定 Xray 互通测试依赖）
#   - Android NDK 28（ANDROID_NDK_HOME 可显式指定；否则探测 ANDROID_HOME/ndk/28.0.13004108 等）
#   - JDK 的 jni.h（JAVA17_HOME / JAVA_HOME，其次探测 /usr/lib/jvm/*）
#
# 可选环境变量：
#   MIHOMO_TAG      默认 v1.19.36（版本号 ldflags 固定为 v1.19.36）
#   MIHOMO_REPO     mihomo git 仓库地址，默认 https://github.com/MetaCubeX/mihomo.git
#   MIHOMO_COMMIT   期望 commit；v1.19.36 默认钉死
#   TARGETS         默认 "arm64-v8a armeabi-v7a x86 x86_64"（逗号或空格分隔）
#   ANDROID_API     NDK API level，默认 24（minSdk 24）
#   WORK            构建目录，默认 ${TMPDIR:-/tmp}/yuybox-mihomo-build
#   OUT_AAR         输出路径，默认 <repo>/app/libs/libmihomo.aar
#   JAVA17_HOME     JDK 路径（含 include/jni.h）
#   GO_BUILD_P      go build -p，默认 1（1 vCPU/小内存容器）
#   GOGC/GOMEMLIMIT 默认 40 / 1100MiB（容器 1.5GB 内存）
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MIHOMO_TAG="${MIHOMO_TAG:-v1.19.36}"
MIHOMO_REPO="${MIHOMO_REPO:-https://github.com/MetaCubeX/mihomo.git}"
TARGETS="${TARGETS:-arm64-v8a armeabi-v7a x86 x86_64}"
TARGETS="${TARGETS//,/ }"
ANDROID_API="${ANDROID_API:-24}"
GO_BUILD_P="${GO_BUILD_P:-1}"
WORK="${WORK:-${TMPDIR:-/tmp}/yuybox-mihomo-build}"
OUT_AAR="${OUT_AAR:-$ROOT/app/libs/libmihomo.aar}"
MIHOMO_V1_19_36_COMMIT="d3dadabf36a8bc9b957f3b023e2b41d47cc17cd0"

die() { echo "error: $*" >&2; exit 1; }
log() { echo "==> $*"; }

[ -n "${TARGETS// /}" ] || die "TARGETS is empty"
for abi in $TARGETS; do
  case "$abi" in
    arm64-v8a|armeabi-v7a|x86|x86_64) ;;
    *) die "unsupported ABI in TARGETS: $abi (supported: arm64-v8a armeabi-v7a x86 x86_64)" ;;
  esac
done

# 禁止把预编译二进制混进 wrapper 源码目录。
if [ -n "$(find "$ROOT/mihomo-jni" -type f \( -name '*.so' -o -name '*.a' -o -name '*.o' \) -print -quit 2>/dev/null)" ]; then
  die "prebuilt binaries found in $ROOT/mihomo-jni; only source files are allowed"
fi

# --- Go ---
find_go() {
  local c
  if command -v go >/dev/null 2>&1; then
    return 0
  fi
  for c in /usr/local/go/bin/go /opt/go/bin/go "$HOME/go/bin/go" "$HOME/.local/go/bin/go" "$HOME/sdk/go"*/bin/go; do
    if [ -x "$c" ]; then
      PATH="$(dirname "$c"):$PATH"
      export PATH
      return 0
    fi
  done
  return 1
}
find_go || die "go not found (install Go >= 1.27 or add it to PATH)"
GO_VERSION="$(go version | awk '{print $3}')"
GO_VER_NUM="${GO_VERSION#go}"
GO_MAJOR="${GO_VER_NUM%%.*}"
GO_MINOR="${GO_VER_NUM#*.}"
GO_MINOR="${GO_MINOR%%.*}"
GO_MINOR="${GO_MINOR%%[!0-9]*}"
case "$GO_MAJOR" in ''|*[!0-9]*) die "cannot parse go version: $GO_VERSION" ;; esac
case "$GO_MINOR" in ''|*[!0-9]*) GO_MINOR=0 ;; esac
if [ "$GO_MAJOR" -lt 1 ] || { [ "$GO_MAJOR" -eq 1 ] && [ "$GO_MINOR" -lt 27 ]; }; then
  die "Go >= 1.27 required, found $GO_VERSION"
fi
log "Go: $GO_VERSION ($(command -v go))"
export GOGC="${GOGC:-40}"
export GOMEMLIMIT="${GOMEMLIMIT:-1100MiB}"
export GOTOOLCHAIN="${GOTOOLCHAIN:-local}"
export GOFLAGS="${GOFLAGS:--mod=mod}"

# --- JDK（只需要 jni.h / jni_md.h，get 到哪个 JDK 都行，JAVA17_HOME 优先）---
find_java_home() {
  local c
  for c in "${JAVA17_HOME:-}" "${JAVA_HOME:-}"; do
    if [ -n "$c" ] && [ -f "$c/include/jni.h" ] && [ -f "$c/include/linux/jni_md.h" ]; then
      printf '%s\n' "$c"
      return 0
    fi
  done
  for c in /usr/lib/jvm/*17* /usr/lib/jvm/*21* /usr/lib/jvm/java-* /opt/java/* /opt/jdk* "$HOME/.jdks"/* "$HOME/android-studio/jbr" "$HOME/Android/Studio/jbr"; do
    if [ -f "$c/include/jni.h" ] && [ -f "$c/include/linux/jni_md.h" ]; then
      printf '%s\n' "$c"
      return 0
    fi
  done
  return 1
}
JAVA_INCLUDE_HOME="$(find_java_home)" || die "JDK with include/jni.h not found; set JAVA17_HOME or JAVA_HOME"
log "JDK (jni.h): $JAVA_INCLUDE_HOME"

JAR_BIN="$JAVA_INCLUDE_HOME/bin/jar"
if [ ! -x "$JAR_BIN" ]; then
  JAR_BIN="$(command -v jar || true)"
fi
[ -n "$JAR_BIN" ] && [ -x "$JAR_BIN" ] || die "jar not found (a JDK is required to package the AAR)"

# --- Android SDK / NDK ---
if [ -z "${ANDROID_HOME:-}" ]; then
  for c in "$HOME/Android/Sdk" /usr/local/lib/android/sdk /opt/android-sdk /root/android-sdk /android-sdk; do
    if [ -d "$c" ]; then
      ANDROID_HOME="$c"
      break
    fi
  done
fi
find_ndk() {
  local c
  for c in "${ANDROID_NDK_HOME:-}" "${ANDROID_NDK_ROOT:-}" \
    "${ANDROID_HOME:-/nonexistent}/ndk/28.0.13004108" "${ANDROID_HOME:-/nonexistent}/ndk/28"* \
    /root/android-sdk/ndk/28.0.13004108 /root/android-sdk/ndk/28* \
    "$HOME/Android/Sdk/ndk/28.0.13004108" "$HOME/Android/Sdk/ndk/28"* \
    /opt/android-sdk/ndk/28.0.13004108 /opt/android-sdk/ndk/28* \
    /usr/local/lib/android/sdk/ndk/28.0.13004108 /usr/local/lib/android/sdk/ndk/28*; do
    if [ -n "$c" ] && [ -d "$c/toolchains/llvm/prebuilt" ]; then
      printf '%s\n' "$c"
      return 0
    fi
  done
  return 1
}
ANDROID_NDK_HOME="$(find_ndk)" || die "Android NDK 28 not found; set ANDROID_NDK_HOME"
log "NDK: $ANDROID_NDK_HOME"
if [ -n "${ANDROID_HOME:-}" ]; then log "Android SDK: $ANDROID_HOME"; fi

NDK_TOOLCHAIN=""
for host_tag in linux-aarch64 linux-x86_64; do
  candidate="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$host_tag"
  if [ -x "$candidate/bin/llvm-ar" ] && [ -d "$candidate/sysroot" ]; then
    NDK_TOOLCHAIN="$candidate"
    break
  fi
done
[ -n "$NDK_TOOLCHAIN" ] || die "NDK LLVM prebuilt (linux-aarch64 or linux-x86_64) not found under $ANDROID_NDK_HOME"
log "NDK toolchain: $NDK_TOOLCHAIN"

# --- 绝对路径化 WORK / OUT_AAR ---
mkdir -p "$WORK"
WORK="$(cd "$WORK" && pwd)"
mkdir -p "$(dirname "$OUT_AAR")"
OUT_AAR="$(cd "$(dirname "$OUT_AAR")" && pwd)/$(basename "$OUT_AAR")"
rm -f "$OUT_AAR"

# --- mihomo 钉版源码 ---
SRC="$WORK/mihomo-src"
mkdir -p "$WORK"
if [ ! -d "$SRC/.git" ]; then
  rm -rf "$SRC"
  git init -q "$SRC"
  git -C "$SRC" remote add origin "$MIHOMO_REPO"
fi
git -C "$SRC" remote set-url origin "$MIHOMO_REPO"
log "fetching mihomo $MIHOMO_TAG"
git -C "$SRC" fetch --depth 1 --force origin "refs/tags/$MIHOMO_TAG"
git -C "$SRC" checkout -q --force --detach FETCH_HEAD
ACTUAL_COMMIT="$(git -C "$SRC" rev-parse HEAD)"
EXPECTED_COMMIT="${MIHOMO_COMMIT:-}"
[ "$MIHOMO_TAG" = v1.19.36 ] || die "Android owner patch requires pinned v1.19.36"
[ "$ACTUAL_COMMIT" = "$MIHOMO_V1_19_36_COMMIT" ] || die "unexpected mihomo source commit: $ACTUAL_COMMIT"
[ -z "$EXPECTED_COMMIT" ] || [ "$ACTUAL_COMMIT" = "$EXPECTED_COMMIT" ] || die "MIHOMO_COMMIT mismatch"
log "mihomo source: $MIHOMO_TAG -> $ACTUAL_COMMIT"
# Hash every tracked file with its relative path, in Git index order, before
# and after the zero-context patches. Reject extra files in a reused checkout.
source_digest() (
  cd "$SRC"
  git ls-files -z | xargs -0 sha256sum | sha256sum | cut -d ' ' -f1
)
[ -z "$(git -C "$SRC" ls-files --others)" ] || die "unexpected files in mihomo checkout"
[ "$(source_digest)" = 4a6e79af5c76a4eddbaf9554bd58d4f038d76f489db37297539a062b47a3d097 ] || die "mihomo source checksum mismatch"
git -C "$SRC" apply --unidiff-zero "$ROOT/mihomo-jni/android-owner.patch"
git -C "$SRC" apply --unidiff-zero "$ROOT/mihomo-jni/reality-compat.patch"
git -C "$SRC" apply --unidiff-zero "$ROOT/mihomo-jni/dial-failure.patch"
git -C "$SRC" apply --unidiff-zero --whitespace=error "$ROOT/mihomo-jni/route-probe.patch"
git -C "$SRC" apply --unidiff-zero --whitespace=error "$ROOT/mihomo-jni/app-destination.patch"
git -C "$SRC" apply --unidiff-zero --whitespace=error "$ROOT/mihomo-jni/fakeip-dns.patch"
git -C "$SRC" apply --unidiff-zero --whitespace=error "$ROOT/mihomo-jni/health.patch"

[ "$(source_digest)" = b435f280b08aea2f9f926624738a1a6dde99b2b146bb45967a1c1149c53a9dd4 ] || die "patched mihomo checksum mismatch"

# --- 复制 wrapper 到 WORK，并把 mihomo 模块指向校验过的源码 ---
BUILD_DIR="$WORK/wrapper"
rm -rf "$BUILD_DIR"
mkdir -p "$BUILD_DIR"
cp -R "$ROOT/mihomo-jni/." "$BUILD_DIR/"
cp "$SRC/go.sum" "$BUILD_DIR/go.sum"
(
  cd "$BUILD_DIR"
  go mod edit -replace="github.com/metacubex/mihomo=$SRC"
  log "go mod tidy"
  go mod tidy || die "go mod tidy failed"
  [ "$(go list -m -f '{{.Version}} {{.Sum}}' github.com/metacubex/utls)" = 'v1.9.0-alpha.1 h1:0tE4Pi5eoGnhEvS+ZZvVhEpZh5Ugo2nDQM+69g4SFaM=' ] || die "unexpected upstream uTLS module"
  # v0.4.30 already forwards Attach(nil). TestAppRouteGVisorDetach checks it.
  [ "$(go list -m -f '{{.Version}} {{.Sum}}' github.com/metacubex/sing-tun)" = 'v0.4.30 h1:I2uduvwspsREhnEJ3PAOZKE/tIYgwy2TN/ipPWTBjNA=' ] || die "unexpected sing-tun module"
) || die "go mod tidy failed"

# Exercise the same patched cmfa dispatch before building any ABI. Only the
# Android owner is substituted; the tests verify real TCP/UDP loopback I/O.
(
  cd "$BUILD_DIR"
  log "testing CMFA TUN app routing on the host"
  CGO_ENABLED=1 CGO_CFLAGS="-I$JAVA_INCLUDE_HOME/include -I$JAVA_INCLUDE_HOME/include/linux" \
    go test -count=1 -p "$GO_BUILD_P" -v -tags 'with_gvisor,cmfa' \
      -ldflags '-checklinkname=0' -run '^TestAppRoute' .
) || die "Mihomo app routing tests failed"

# Exercise the patched client against the same REALITY server as pinned Xray.
# Keep all peer-only dependencies out of the Android module graph.
(
  set -e
  cd "$BUILD_DIR"
  cp go.mod interop.mod
  cp go.sum interop.sum
  go mod edit -modfile=interop.mod -go=1.27 -require=github.com/xtls/reality@v0.0.0-20261108101329-4bb46b2afd8b
  cat >>interop.sum <<'SUM'
github.com/xtls/reality v0.0.0-20261108101329-4bb46b2afd8b h1:fAn11r21QiUY2oAGwENWb5ummjhWwMcs2WzkbjDMh+k=
github.com/xtls/reality v0.0.0-20261108101329-4bb46b2afd8b/go.mod h1:ptlSkJ8k/7IDauNH0SA96JPOo+nYGLTv2Y3UMpwvAsY=
SUM
  go test -mod=mod -modfile=interop.mod -count=1 -p "$GO_BUILD_P" -ldflags '-checklinkname=0' -v testdata/reality_test.go
)

# --- AAR staging ---
STAGE="$WORK/aar-stage"
SO_ROOT="$WORK/out"
rm -rf "$STAGE" "$SO_ROOT"
mkdir -p "$STAGE/jni" "$SO_ROOT" "$STAGE/empty-classes"
cat > "$STAGE/AndroidManifest.xml" <<'MANIFEST'
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="com.yuybox.engine.mihomo">
    <uses-sdk android:minSdkVersion="24" />
</manifest>
MANIFEST
"$JAR_BIN" cf "$STAGE/classes.jar" -C "$STAGE/empty-classes" .
rm -rf "$STAGE/empty-classes"

# --- 逐 ABI 交叉编译（串行，控制内存） ---
for abi in $TARGETS; do
  case "$abi" in
    arm64-v8a)
      goarch=arm64
      goarm=""
      clang="aarch64-linux-android${ANDROID_API}-clang"
      ;;
    armeabi-v7a)
      goarch=arm
      goarm="7"
      clang="armv7a-linux-androideabi${ANDROID_API}-clang"
      ;;
    x86)
      goarch=386
      goarm=""
      clang="i686-linux-android${ANDROID_API}-clang"
      ;;
    x86_64)
      goarch=amd64
      goarm=""
      clang="x86_64-linux-android${ANDROID_API}-clang"
      ;;
  esac
  cc="$NDK_TOOLCHAIN/bin/$clang"
  [ -x "$cc" ] || die "NDK compiler not found: $cc"
  mkdir -p "$SO_ROOT/$abi"
  env_args=(
    "CGO_ENABLED=1"
    "GOOS=android"
    "GOARCH=$goarch"
    "CC=$cc"
    "CXX=${cc}++"
    "CGO_CFLAGS=-O2 -fPIC -I$JAVA_INCLUDE_HOME/include -I$JAVA_INCLUDE_HOME/include/linux"
    "CGO_LDFLAGS="
  )
  if [ -n "$goarm" ]; then
    env_args+=("GOARM=$goarm")
  fi
  log "building libmihomo.so for $abi (GOOS=android GOARCH=$goarch${goarm:+ GOARM=$goarm})"
  (
    cd "$BUILD_DIR"
    env "${env_args[@]}" go build \
      -buildmode=c-shared \
      -trimpath \
      -buildvcs=false \
      -tags 'with_gvisor,cmfa' \
      -ldflags '-X github.com/metacubex/mihomo/constant.Version=v1.19.36 -checklinkname=0 -s -w -buildid=' \
      -p "$GO_BUILD_P" \
      -o "$SO_ROOT/$abi/libmihomo.so" \
      .
  ) || die "go build failed for $abi"
  [ -s "$SO_ROOT/$abi/libmihomo.so" ] || die "missing $SO_ROOT/$abi/libmihomo.so"
  rm -f "$SO_ROOT/$abi/libmihomo.h"
  mkdir -p "$STAGE/jni/$abi"
  cp "$SO_ROOT/$abi/libmihomo.so" "$STAGE/jni/$abi/libmihomo.so"

  # 校验 JNI 符号已导出（防止 cgo 链接省略 jni.c 符号）。
  nm="$NDK_TOOLCHAIN/bin/llvm-nm"
  if [ -x "$nm" ]; then
    symbols="$("$nm" -D --defined-only "$SO_ROOT/$abi/libmihomo.so" 2>/dev/null || true)"
    for sym in \
      JNI_OnLoad \
      Java_com_yuybox_app_engine_mihomo_MihomoNative_start \
      Java_com_yuybox_app_engine_mihomo_MihomoNative_stop \
      Java_com_yuybox_app_engine_mihomo_MihomoNative_version; do
      case "$symbols" in
        *"$sym"*) ;;
        *) die "JNI symbol $sym not exported in $abi libmihomo.so" ;;
      esac
    done
  fi
done

# --- 打包 AAR ---
log "packing $OUT_AAR"
"$JAR_BIN" cfM "$OUT_AAR" \
  -C "$STAGE" AndroidManifest.xml \
  -C "$STAGE" classes.jar \
  -C "$STAGE" jni
[ -s "$OUT_AAR" ] || die "failed to create $OUT_AAR"

AAR_LIST="$("$JAR_BIN" tf "$OUT_AAR")"
case "$AAR_LIST" in
  *AndroidManifest.xml*) ;;
  *) die "AAR missing AndroidManifest.xml" ;;
esac
for abi in $TARGETS; do
  case "$AAR_LIST" in
    *"jni/$abi/libmihomo.so"*) ;;
    *) die "AAR missing jni/$abi/libmihomo.so" ;;
  esac
done

# --- SHA256 / 体积 ---
sha256_of() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print $1}'
  else
    die "sha256sum/shasum not found"
  fi
}
size_of() {
  if stat -c '%s' "$1" >/dev/null 2>&1; then
    stat -c '%s' "$1"
  else
    wc -c < "$1" | tr -d ' '
  fi
}
human_size() {
  awk -v bytes="$1" 'BEGIN {
    split("B KiB MiB GiB", units, " ");
    i = 1;
    while (bytes >= 1024 && i < 4) { bytes = bytes / 1024; i++ }
    printf "%.1f %s", bytes, units[i]
  }'
}

echo
log "Mihomo $MIHOMO_TAG ($ACTUAL_COMMIT) built"
for abi in $TARGETS; do
  so="$STAGE/jni/$abi/libmihomo.so"
  bytes="$(size_of "$so")"
  printf '  %-56s %10s bytes (%s)\n' "jni/$abi/libmihomo.so" "$bytes" "$(human_size "$bytes")"
  printf '  sha256 %s\n' "$(sha256_of "$so")"
done
aar_bytes="$(size_of "$OUT_AAR")"
printf '  %-56s %10s bytes (%s)\n' "$OUT_AAR" "$aar_bytes" "$(human_size "$aar_bytes")"
printf '  sha256 %s\n' "$(sha256_of "$OUT_AAR")"
echo "Done: $OUT_AAR"
