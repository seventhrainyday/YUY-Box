#!/usr/bin/env bash
# YUY-Box Xray 内核构建入口（CI 与本机都用它）：
#   从 XTLS/Xray-core 钉版源码（v26.12.22）交叉编译四 ABI 的
#   app/libs/libxray.aar（AndroidManifest.xml + jni/<abi>/libxray.so）。
#
# xray-jni/ 是 Go module（module yuybox/xray-jni，go 1.27）+ 最小 Go 封装 + JNI C shim
# （main.go / jni.c）。脚本把 xray-jni/ 复制到临时 module，生成带 replace（指向钉版
# Xray 源码 clone）的 go.mod，并用 -buildmode=c-shared 产出 libxray.so。
# 不引入 tun2socks：Xray v26.12.22 原生 TUN inbound 读取环境变量 xray.tun.fd。
#
# 依赖（脚本只探测，不写死本机路径）：
#   - Go（go1.27 由 GOTOOLCHAIN=auto 自动下载；本机已有 go1.27 也行）
#   - Android SDK（ANDROID_HOME，或仓库 local.properties 的 sdk.dir）
#   - Android NDK 28（ANDROID_NDK_HOME 显式指定，或 $ANDROID_HOME/ndk/28*）
#   - JDK include 中的 jni.h（JAVA17_HOME 优先；找不到时回退到 NDK sysroot 的 jni.h）
#   - git、jar 或 zip、GNU sha256sum
#
# 可选环境变量：
#   XRAY_TAG      默认 v26.12.22（F 线 CI 版本断言读取本变量）
#   TARGETS       默认 arm64-v8a,armeabi-v7a,x86,x86_64（逗号分隔，可覆盖，如只构建 arm64-v8a）
#   ANDROID_API   默认 24（minSdk 26 的 App 可加载）
#   WORK          构建目录，默认 ${TMPDIR:-/tmp}/yuybox-xray-build
#   OUT_AAR       输出路径，默认 <repo>/app/libs/libxray.aar
#   XRAY_SRC      已检出的钉版 Xray 源码目录（可选；不设则 clone/fetch 到 $WORK/xray-core）
#   XRAY_REPO     clone URL，默认 https://github.com/XTLS/Xray-core.git
#   JAVA17_HOME   JDK 17 的 JAVA_HOME
#   GOGC / GOMEMLIMIT 等 Go 内存参数原样继承（1 vCPU/1.5GB 容器可设 GOMEMLIMIT=1GiB）
#
# 产物不含预编译二进制：每次从钉版源码编译的四个 ABI .so 打进单独 AAR。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
XRAY_TAG="${XRAY_TAG:-v26.12.22}"
TARGETS="${TARGETS:-arm64-v8a,armeabi-v7a,x86,x86_64}"
ANDROID_API="${ANDROID_API:-24}"
WORK="${WORK:-${TMPDIR:-/tmp}/yuybox-xray-build}"
OUT_AAR="${OUT_AAR:-$ROOT/app/libs/libxray.aar}"
XRAY_REPO="${XRAY_REPO:-https://github.com/XTLS/Xray-core.git}"

fail() { echo "error: $*" >&2; exit 1; }
log() { echo "[build-xray] $*"; }

[ "$XRAY_TAG" = v26.12.22 ] || fail "unverified Xray tag: $XRAY_TAG"
[ -n "$WORK" ] && [ "$WORK" != "/" ] || fail "invalid WORK directory: '$WORK'"
[ -d "$ROOT/xray-jni" ] || fail "missing wrapper module: $ROOT/xray-jni"
command -v git >/dev/null 2>&1 || fail "git not found"
mkdir -p "$WORK"
WORK="$(cd "$WORK" && pwd)"

# --- Go ---
export PATH="/usr/local/go/bin:${GOPATH:-$HOME/go}/bin:$PATH"
export GOPATH="${GOPATH:-$HOME/go}"
command -v go >/dev/null 2>&1 || fail "go not found (install Go; go.mod requires 1.27, GOTOOLCHAIN=auto fetches it)"
# 强制自动切换工具链：本机 go1.26 会自动下载并运行 go1.27.x。
export GOTOOLCHAIN=auto
log "using $(go version)"

# --- Android SDK（探测常见位置） ---
if [ -z "${ANDROID_HOME:-}" ] && [ -f "$ROOT/local.properties" ]; then
  sdk_dir="$(sed -n 's/^sdk\.dir=//p' "$ROOT/local.properties" | head -n 1)"
  if [ -n "$sdk_dir" ] && [ -d "$sdk_dir" ]; then
    ANDROID_HOME="$sdk_dir"
  fi
fi
if [ -z "${ANDROID_HOME:-}" ]; then
  for candidate in "$HOME/Android/Sdk" /root/android-sdk /usr/local/lib/android/sdk /opt/android-sdk; do
    if [ -d "$candidate" ]; then ANDROID_HOME="$candidate"; break; fi
  done
fi
[ -n "${ANDROID_HOME:-}" ] || fail "Android SDK not found; set ANDROID_HOME"
export ANDROID_HOME
export ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-$ANDROID_HOME}"
log "using Android SDK $ANDROID_HOME"

# --- NDK 28（按宿主选择 prebuilt/linux-x86_64 或 linux-aarch64） ---
case "$(uname -s)" in
  Linux) ;;
  *) fail "unsupported host $(uname -s); only Linux hosts are supported" ;;
esac
case "$(uname -m)" in
  x86_64|amd64) NDK_HOST_TAG="linux-x86_64" ;;
  aarch64|arm64) NDK_HOST_TAG="linux-aarch64" ;;
  *) fail "unsupported host arch $(uname -m) (need linux-x86_64 or linux-aarch64)" ;;
esac

ndk_ok() {
  [ -n "${1:-}" ] && [ -x "$1/toolchains/llvm/prebuilt/$NDK_HOST_TAG/bin/clang" ]
}
if [ -n "${ANDROID_NDK_HOME:-}" ] && ! ndk_ok "$ANDROID_NDK_HOME"; then
  log "ANDROID_NDK_HOME=$ANDROID_NDK_HOME has no prebuilt/$NDK_HOST_TAG clang; searching SDK ndk/"
  ANDROID_NDK_HOME=""
fi
if [ -z "${ANDROID_NDK_HOME:-}" ]; then
  for candidate in "${ANDROID_NDK_ROOT:-}" "${NDK_HOME:-}" \
      "$ANDROID_HOME/ndk/28.0.13004108" "$ANDROID_HOME"/ndk/28* "$ANDROID_HOME"/ndk/*; do
    if ndk_ok "$candidate"; then ANDROID_NDK_HOME="$candidate"; break; fi
  done
fi
ndk_ok "${ANDROID_NDK_HOME:-}" || fail "Android NDK 28 (prebuilt/$NDK_HOST_TAG) not found; set ANDROID_NDK_HOME"
export ANDROID_NDK_HOME
NDK_BIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$NDK_HOST_TAG/bin"
case "$ANDROID_NDK_HOME" in
  */ndk/28.*) ;;
  *) log "warning: $ANDROID_NDK_HOME is not an NDK 28 path; YUY-Box targets NDK 28.0.13004108" ;;
esac
log "using NDK $ANDROID_NDK_HOME"

# --- JDK include（jni.h） ---
java_include_ok() {
  [ -n "${1:-}" ] || return 1
  [ -f "$1/include/jni.h" ] && [ -f "$1/include/linux/jni_md.h" ]
}
JDK_HOME_FOR_INCLUDE=""
for candidate in "${JAVA17_HOME:-}" "${JAVA_HOME:-}" \
    "$HOME/.jdks"/*17* /usr/lib/jvm/*17* /usr/lib/jvm/java-17-*; do
  if java_include_ok "$candidate"; then JDK_HOME_FOR_INCLUDE="$candidate"; break; fi
done
if [ -z "$JDK_HOME_FOR_INCLUDE" ]; then
  for candidate in /usr/lib/jvm/* "$HOME/.jdks"/*; do
    if java_include_ok "$candidate"; then JDK_HOME_FOR_INCLUDE="$candidate"; break; fi
  done
fi
if [ -n "$JDK_HOME_FOR_INCLUDE" ]; then
  JAVA_INCLUDE="$JDK_HOME_FOR_INCLUDE/include"
  CGO_CFLAGS_VALUE="-O2 -g -fPIC -I$JAVA_INCLUDE -I$JAVA_INCLUDE/linux"
  log "using JDK include $JAVA_INCLUDE"
else
  CGO_CFLAGS_VALUE="-O2 -g -fPIC"
  log "warning: JDK include (jni.h) not found; falling back to NDK sysroot jni.h"
fi

# --- Xray 钉版源码 ---
if [ -n "${XRAY_SRC:-}" ]; then
  SRC_DIR="$XRAY_SRC"
  [ -f "$SRC_DIR/go.mod" ] || fail "XRAY_SRC=$SRC_DIR is not an Xray source tree (go.mod missing)"
  if [ -d "$SRC_DIR/.git" ]; then
    checked_out_tag="$(git -C "$SRC_DIR" describe --tags --exact-match 2>/dev/null || true)"
    if [ -n "$checked_out_tag" ] && [ "$checked_out_tag" != "$XRAY_TAG" ]; then
      fail "XRAY_SRC=$SRC_DIR is at $checked_out_tag, expected $XRAY_TAG"
    fi
  fi
  log "using pre-fetched Xray source: $SRC_DIR"
else
  SRC_DIR="$WORK/xray-core"
  if [ ! -d "$SRC_DIR/.git" ]; then
    rm -rf "$SRC_DIR"
    log "cloning Xray $XRAY_TAG from $XRAY_REPO"
    git clone --depth 1 --branch "$XRAY_TAG" "$XRAY_REPO" "$SRC_DIR"
  fi
  (
    cd "$SRC_DIR"
    git fetch --depth 1 origin "refs/tags/$XRAY_TAG" 2>/dev/null || true
    git checkout -q "$XRAY_TAG"
  ) || fail "failed to checkout Xray $XRAY_TAG"
  log "using Xray source: $SRC_DIR ($XRAY_TAG)"
fi
SRC_DIR="$(cd "$SRC_DIR" && pwd)"

# 仅修改独立副本。零上下文补丁必须和已核对的 v26.12.22 文件逐字节一致，
# 包括 XRAY_SRC 指向无 .git 的预取源码时。上游漂移就中止，不构建无 UID 守卫的库。
PATCHED_DIR="$(mktemp -d "$WORK/xray-owner.XXXXXXXX")"
trap 'rm -rf "$PATCHED_DIR"' EXIT
if [ -e "$SRC_DIR/.git" ]; then
  [ "$(git -C "$SRC_DIR" rev-parse HEAD)" = cb0b20ee851d7fd68a903756b0c6ae3cd6486349 ] || fail "unexpected Xray source revision"
  git -C "$SRC_DIR" archive HEAD | tar -xC "$PATCHED_DIR"
else
  cp -R "$SRC_DIR/." "$PATCHED_DIR/"
fi
SRC_DIR="$PATCHED_DIR"
(
  cd "$SRC_DIR"
  # Hash the complete source manifest, including go.mod, also for a pre-fetched tree.
  [ -z "$(find . ! -type d ! -type f -print -quit)" ] || fail "non-regular Xray source file"
  actual="$(find . -type f -print0 | LC_ALL=C sort -z | xargs -0 sha256sum | sha256sum | cut -d' ' -f1)"
  [ "$actual" = 4124e303e47570e68d8028e4a398a8122b50ab37ba6d7e0e787295df3a06ce70 ] || fail "unexpected Xray source SHA-256: $actual"
  sha256sum --check --strict <<'EOF'
eefaedb918979a5d30d413d34219fbc7450814f628a11f14607bdd341fcea685  app/dispatcher/default.go
b6dae60824cdf053ba6a45bc17a1893e0b3cb763092d203ca5b2ff18cd7876e3  app/dns/cache_controller.go
debf6a1b18d18bad553c4bfb00be236cd18cc6f88e8e76269de94820b13e5536  app/router/router.go
492996ca66191309061068f7148db7894611d2726dfa74a17c1e607f66876b95  common/session/session.go
56b859bc2bba1cdce3597f5d68682ad938b2e316b8c26f7016c7bbb071b35c9a  proxy/freedom/freedom.go
5157e25a70325043c04bc463503e4512bd351dbbbee36cdb1551f13bc494dcb7  proxy/http/server.go
507ee85c94db58cbd46b76b0140b063f65a4889f1bfef9ca559d439c7fdac389  proxy/tun/handler.go
e93b0a519657d244754405ed30e4342a5632dc084bb5fc915ec5672a4804ef6b  proxy/tun/stack.go
5cf8995d1f7002996844fe8e554fd85550d2ff428700014b23f2f10c486a2b5e  proxy/tun/tun_android.go
c24eae64a109472603630d9c51f0357f0c22601900f4980a9985aa0c79651714  proxy/tun/udp_fullcone.go
7dcd8dffff115cf8803a6b54da8d71faf1645cd15471eb5788c65db960ec2e62  transport/internet/dialer.go
EOF
  git init -q
  for patch in android-owner dns-cache freedom-dns route-final route-probe tun-fd; do
    git apply --unidiff-zero --whitespace=error "$ROOT/xray-jni/$patch.patch"
  done
  cp "$ROOT/xray-jni/testdata/owner_udp_test.go" proxy/tun/
)

# --- 临时 module：复制 wrapper，生成 go.mod（replace 指到源码）/go.sum ---
MODULE_DIR="$WORK/xray-jni-module"
rm -rf "$MODULE_DIR"
mkdir -p "$MODULE_DIR"
cp -R "$ROOT/xray-jni/." "$MODULE_DIR/"
echo "replace github.com/xtls/xray-core => $SRC_DIR" >> "$MODULE_DIR/go.mod"
cp "$SRC_DIR/go.sum" "$MODULE_DIR/go.sum"
cp "$ROOT"/core-config/src/test/resources/golden/xray/{chain-two-hop,fakeip-dns,xhttp-vless-encryption}.json "$MODULE_DIR/testdata/"

# 宿主回归走实际 TUN handler → 路由器 → SOCKS/直连/blackhole，回环端点独立确认指定出口。
if [ -n "$JDK_HOME_FOR_INCLUDE" ]; then
  (
    cd "$MODULE_DIR"
    CGO_ENABLED=1 CGO_CFLAGS="$CGO_CFLAGS_VALUE" go test -mod=mod -count=1 -ldflags=-checklinkname=0 \
      -v -run '^TestAndroid(Owner|DNS|Kernel)' . github.com/xtls/xray-core/proxy/tun
  )
elif [ "${CI:-}" = true ]; then
  fail "JDK headers required for Xray owner tests in CI"
else
  log "JDK headers absent, local host-side Xray owner tests unavailable"
fi

# --- 逐 ABI 构建 libxray.so ---
rm -f "$OUT_AAR"
mkdir -p "$(dirname "$OUT_AAR")"
STAGE_DIR="$WORK/libxray-aar"
rm -rf "$STAGE_DIR"
mkdir -p "$STAGE_DIR/jni"

IFS=',' read -r -a ABI_LIST <<< "$TARGETS"
[ "${#ABI_LIST[@]}" -gt 0 ] || fail "TARGETS is empty"

BUILT_ABIS=()
for raw_abi in "${ABI_LIST[@]}"; do
  abi="${raw_abi// /}"
  [ -n "$abi" ] || continue
  case "$abi" in
    arm64-v8a)
      goarch="arm64"; goarm=""; clang_prefix="aarch64-linux-android"
      ;;
    armeabi-v7a)
      goarch="arm"; goarm="7"; clang_prefix="armv7a-linux-androideabi"
      ;;
    x86)
      goarch="386"; goarm=""; clang_prefix="i686-linux-android"
      ;;
    x86_64)
      goarch="amd64"; goarm=""; clang_prefix="x86_64-linux-android"
      ;;
    *)
      fail "unsupported ABI '$abi' (supported: arm64-v8a, armeabi-v7a, x86, x86_64)"
      ;;
  esac
  cc_bin="$NDK_BIN/${clang_prefix}${ANDROID_API}-clang"
  [ -x "$cc_bin" ] || fail "NDK clang not found: $cc_bin (ANDROID_API=$ANDROID_API)"
  mkdir -p "$STAGE_DIR/jni/$abi"
  log "building jni/$abi/libxray.so (GOARCH=$goarch${goarm:+, GOARM=$goarm})"
  (
    cd "$MODULE_DIR"
    export GOOS=android
    export GOARCH="$goarch"
    export CGO_ENABLED=1
    export CC="$cc_bin"
    export CGO_CFLAGS="$CGO_CFLAGS_VALUE"
    export GOTOOLCHAIN=auto
    if [ -n "$goarm" ]; then export GOARM="$goarm"; else unset GOARM; fi
    go build \
      -mod=mod \
      -buildmode=c-shared \
      -trimpath \
      -buildvcs=false \
      -ldflags '-checklinkname=0 -s -w -buildid=' \
      -o "$STAGE_DIR/jni/$abi/libxray.so" \
      .
  ) || fail "go build failed for $abi"
  rm -f "$STAGE_DIR/jni/$abi/libxray.h"
  [ -s "$STAGE_DIR/jni/$abi/libxray.so" ] || fail "missing built library for $abi"
  BUILT_ABIS+=("$abi")
done
[ "${#BUILT_ABIS[@]}" -gt 0 ] || fail "no ABI built (TARGETS='$TARGETS')"

# --- 打包 AAR（AndroidManifest.xml + jni/<abi>/libxray.so；无 classes.jar，Kotlin 在 app 模块） ---
cat > "$STAGE_DIR/AndroidManifest.xml" <<'EOF'
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="com.yuybox.app.engine.xray">
    <uses-sdk android:minSdkVersion="24" />
</manifest>
EOF

TMP_AAR="$WORK/libxray.aar.tmp.$$"
rm -f "$TMP_AAR"
JAR_BIN=""
if [ -n "${JAVA17_HOME:-}" ] && [ -x "$JAVA17_HOME/bin/jar" ]; then
  JAR_BIN="$JAVA17_HOME/bin/jar"
elif [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/jar" ]; then
  JAR_BIN="$JAVA_HOME/bin/jar"
elif command -v jar >/dev/null 2>&1; then
  JAR_BIN="$(command -v jar)"
fi
if [ -n "$JAR_BIN" ]; then
  (cd "$STAGE_DIR" && "$JAR_BIN" cfM "$TMP_AAR" AndroidManifest.xml jni)
elif command -v zip >/dev/null 2>&1; then
  (cd "$STAGE_DIR" && zip -q -r "$TMP_AAR" AndroidManifest.xml jni)
else
  fail "neither jar nor zip found; cannot package AAR"
fi
[ -s "$TMP_AAR" ] || fail "failed to package AAR"
mv -f "$TMP_AAR" "$OUT_AAR"

if command -v unzip >/dev/null 2>&1; then
  AAR_LISTING="$(unzip -Z1 "$OUT_AAR")" || fail "cannot read $OUT_AAR"
  printf '%s\n' "$AAR_LISTING" | grep -qx "AndroidManifest.xml" \
    || fail "AAR is missing AndroidManifest.xml"
  for abi in "${BUILT_ABIS[@]}"; do
    printf '%s\n' "$AAR_LISTING" | grep -qx "jni/$abi/libxray.so" \
      || fail "AAR is missing jni/$abi/libxray.so"
  done
fi

if command -v sha256sum >/dev/null 2>&1; then
  SHA256="$(sha256sum "$OUT_AAR" | awk '{print $1}')"
elif command -v shasum >/dev/null 2>&1; then
  SHA256="$(shasum -a 256 "$OUT_AAR" | awk '{print $1}')"
else
  SHA256="unavailable"
fi
SIZE_HUMAN="$(du -h "$OUT_AAR" | awk '{print $1}')"
SIZE_BYTES="$(wc -c < "$OUT_AAR" | tr -d ' ')"
log "built $OUT_AAR"
log "  size: $SIZE_HUMAN ($SIZE_BYTES bytes)"
log "  sha256: $SHA256"
log "  source: Xray $XRAY_TAG; targets: $TARGETS"
for abi in "${BUILT_ABIS[@]}"; do
  log "  $abi: $(ls -lh "$STAGE_DIR/jni/$abi/libxray.so" | awk '{print $5}') jni/$abi/libxray.so"
done
echo "Built libxray.aar from Xray $XRAY_TAG ($TARGETS): $OUT_AAR"
