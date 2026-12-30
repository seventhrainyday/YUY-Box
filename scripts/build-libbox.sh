#!/usr/bin/env bash
# YUY-Box 唯一的内核构建入口（CI 与本机都用它）：
# 从 SagerNet/sing-box v1.14.11 源码用 gomobile 构建三 ABI（arm64-v8a / armeabi-v7a / x86_64）
# 的 app/libs/libbox.aar。
#
# 依赖（脚本只做探测，不写死本机路径）：
#   - Go >= 1.26、gomobile/gobind github.com/sagernet/gomobile@v0.1.13
#   - Android SDK：platforms;android-24、build-tools、platform-tools
#   - Android NDK 28.0.13004108（可用 ANDROID_NDK_HOME 显式指定）
#   - JDK 17（gobind 需要；若当前 JAVA_HOME 不是 17，用 JAVA17_HOME 指定）
#
# 可选环境变量：
#   SING_BOX_TAG    默认 v1.14.11
#   TARGETS         默认 android/arm64,android/arm,android/amd64
#   WORK            构建目录，默认 ${TMPDIR:-/tmp}/yuybox-libbox-build
#   OUT_AAR         输出路径，默认 <repo>/app/libs/libbox.aar
#   JAVA17_HOME     JDK 17 的 JAVA_HOME（默认探测 /usr/lib/jvm/*17* 或当前 JAVA_HOME）
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SING_BOX_TAG="${SING_BOX_TAG:-v1.14.11}"
TARGETS="${TARGETS:-android/arm64,android/arm,android/amd64}"
WORK="${WORK:-${TMPDIR:-/tmp}/yuybox-libbox-build}"
OUT_AAR="${OUT_AAR:-$ROOT/app/libs/libbox.aar}"

# --- Go / gomobile ---
export PATH="/usr/local/go/bin:${GOPATH:-$HOME/go}/bin:$PATH"
export GOPATH="${GOPATH:-$HOME/go}"
command -v go >/dev/null || { echo "error: go not found (install Go >= 1.26)" >&2; exit 1; }
if ! command -v gomobile >/dev/null; then
  echo "installing gomobile/gobind..."
  go install github.com/sagernet/gomobile/cmd/gomobile@v0.1.13
  go install github.com/sagernet/gomobile/cmd/gobind@v0.1.13
fi
GOBIN_DIR="$(go env GOPATH)/bin"
export PATH="$GOBIN_DIR:$PATH"

# --- Android SDK（探测常见位置） ---
if [ -z "${ANDROID_HOME:-}" ]; then
  for candidate in "$HOME/Android/Sdk" /usr/local/lib/android/sdk /opt/android-sdk; do
    if [ -d "$candidate" ]; then ANDROID_HOME="$candidate"; break; fi
  done
fi
: "${ANDROID_HOME:?Android SDK not found; set ANDROID_HOME}"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
[ -d "$ANDROID_HOME/platforms/android-24" ] || { echo "error: missing platforms;android-24 in $ANDROID_HOME" >&2; exit 1; }

# --- NDK 28（gobind/libcronet 需要） ---
if [ -z "${ANDROID_NDK_HOME:-}" ]; then
  for candidate in "$ANDROID_HOME/ndk/28.0.13004108" "$ANDROID_HOME/ndk/28"*/; do
    candidate="${candidate%/}"
    if [ -d "$candidate/toolchains/llvm/prebuilt" ]; then ANDROID_NDK_HOME="$candidate"; break; fi
  done
fi
: "${ANDROID_NDK_HOME:?Android NDK 28 not found; set ANDROID_NDK_HOME}"
export ANDROID_NDK_HOME
export NDK_HOME="$ANDROID_NDK_HOME"

# --- JDK 17（gobind 需要；优先 JAVA17_HOME，其次当前 JAVA_HOME，其次探测常见路径） ---
if [ -z "${JAVA17_HOME:-}" ]; then
  if [ -n "${JAVA_HOME:-}" ] && "$JAVA_HOME/bin/java" -version 2>&1 | grep -q '"17\.'; then
    JAVA17_HOME="$JAVA_HOME"
  else
    for candidate in "$HOME/.jdks"/*17* /usr/lib/jvm/*17* /usr/lib/jvm/java-17-*; do
      if [ -x "$candidate/bin/javac" ] && "$candidate/bin/java" -version 2>&1 | grep -q '"17\.'; then
        JAVA17_HOME="$candidate"; break
      fi
    done
  fi
fi
: "${JAVA17_HOME:?JDK 17 not found; set JAVA17_HOME}"
export JAVA_HOME="$JAVA17_HOME"
export PATH="$JAVA_HOME/bin:$PATH"

# --- sing-box 源码 ---
mkdir -p "$WORK"
WORK="$(cd "$WORK" && pwd)"
if [ ! -d "$WORK/sing-box/.git" ]; then
  git clone --depth 1 --branch "$SING_BOX_TAG" https://github.com/SagerNet/sing-box.git "$WORK/sing-box"
fi
cd "$WORK/sing-box"
git fetch --depth 1 origin "refs/tags/$SING_BOX_TAG" 2>/dev/null || true
git checkout -q "$SING_BOX_TAG"

# 只在已核对的源码快照中挂入 TUN 归属守卫和 FakeIP 持久化修复，复用 WORK 时不会叠加补丁。
# 两份补丁与此提交逐行对应，变更版本时须同步核查普通路由、PreMatch 与缓存生命周期。
SING_BOX_COMMIT="dd41fd809165ededc39f55d8017713cc7a223b30"
[ "$(git rev-parse HEAD)" = "$SING_BOX_COMMIT" ] || { echo "unexpected sing-box revision for Android app routing" >&2; exit 1; }
SOURCE="$(mktemp -d "$WORK/libbox-source.XXXXXX")"
trap 'rm -rf "$SOURCE"' EXIT
git archive "$SING_BOX_COMMIT" | tar -x -C "$SOURCE"
cd "$SOURCE"
git apply --unidiff-zero --whitespace=error "$ROOT/scripts/libbox/routes.patch"
git apply --unidiff-zero --whitespace=error "$ROOT/scripts/libbox/fakeip.patch"
cp "$ROOT/scripts/libbox/app_route.go" "$ROOT/scripts/libbox/app_route_test.go" route/
cp "$ROOT/scripts/libbox/fakeip_cache_test.go" dns/transport/fakeip/
CGO_ENABLED=0 go test -count=1 -v -run '^TestYuy(AppRoute|FakeIP)' ./route ./dns/transport/fakeip

# --- gomobile bind（三 ABI） ---
mkdir -p "$(dirname "$OUT_AAR")"
rm -f "$OUT_AAR"
gomobile bind \
  -o "$OUT_AAR" \
  -target "$TARGETS" \
  -androidapi 24 \
  -javapkg=io.nekohasekai \
  -libname=box \
  -trimpath \
  -buildvcs=false \
  -ldflags '-X github.com/sagernet/sing-box/constant.Version=1.14.11 -X runtime.godebugDefault=multipathtcp=0,tlssha1=1 -checklinkname=0 -s -w -buildid=' \
  -tags 'with_gvisor,with_quic,with_wireguard,with_utls,with_naive_outbound,with_clash_api,with_usbip,with_openvpn,with_openconnect,http2legacy,badlinkname,tfogo_checklinkname0,with_tailscale,ts_omit_logtail,ts_omit_ssh,ts_omit_drive,ts_omit_taildrop,ts_omit_webclient,ts_omit_doctor,ts_omit_capture,ts_omit_kube,ts_omit_aws,ts_omit_synology,ts_omit_bird' \
  ./experimental/libbox
echo "Built $(ls -lh "$OUT_AAR" | awk '{print $5}') from sing-box $SING_BOX_TAG ($TARGETS)"
