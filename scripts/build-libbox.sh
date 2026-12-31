#!/usr/bin/env bash
# YUY-Box 唯一的内核构建入口（CI 与本机都用它）：
# 从 SagerNet/sing-box v1.14.12 源码用 gomobile 构建四 ABI（arm64-v8a / armeabi-v7a / x86 / x86_64）
# 的 app/libs/libbox.aar。
#
# 依赖（脚本只做探测，不写死本机路径）：
#   - Go >= 1.26、gomobile/gobind github.com/sagernet/gomobile@v0.1.13
#   - Android SDK：platforms;android-24、build-tools、platform-tools
#   - Android NDK 28.0.13004108（可用 ANDROID_NDK_HOME 显式指定）
#   - JDK 17（gobind 需要；若当前 JAVA_HOME 不是 17，用 JAVA17_HOME 指定）
#
# 可选环境变量：
#   SING_BOX_TAG    只接受已验证补丁的 v1.14.12
#   TARGETS         默认 android/arm64,android/arm,android/386,android/amd64
#   WORK            构建目录，默认 ${TMPDIR:-/tmp}/yuybox-libbox-build
#   OUT_AAR         输出路径，默认 <repo>/app/libs/libbox.aar
#   JAVA17_HOME     JDK 17 的 JAVA_HOME（默认探测 /usr/lib/jvm/*17* 或当前 JAVA_HOME）
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SING_BOX_TAG="${SING_BOX_TAG:-v1.14.12}"
SING_BOX_COMMIT="68c269c0f816ab3740a29f8531ba544e56694506"
[ "$SING_BOX_TAG" = v1.14.12 ] || { echo "error: unsupported sing-box tag for Android patches" >&2; exit 1; }
TARGETS="${TARGETS:-android/arm64,android/arm,android/386,android/amd64}"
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
git init -q "$WORK/sing-box"
cd "$WORK/sing-box"
git fetch --depth 1 https://github.com/SagerNet/sing-box.git "refs/tags/$SING_BOX_TAG"

# 只在已核对的源码快照中挂入 TUN 归属守卫、拨测入口和 FakeIP 持久化修复，复用 WORK 时不会叠加补丁。
# 补丁与此提交逐行对应，变更版本时须同步核查 HTTP 入口、普通路由、PreMatch 与缓存生命周期。
[ "$(git rev-parse 'FETCH_HEAD^{commit}')" = "$SING_BOX_COMMIT" ] || { echo "unexpected sing-box revision for Android app routing" >&2; exit 1; }
SOURCE="$(mktemp -d "$WORK/libbox-source.XXXXXX")"
trap 'rm -rf "$SOURCE"' EXIT
git archive "$SING_BOX_COMMIT" | tar -x -C "$SOURCE"
cd "$SOURCE"
# 零上下文补丁依赖精确行号。校验归档内的目标文件，再在隔离目录中应用。
sha256sum --check --strict <<'EOF'
70f4c3f7ceda5cfdbb20e55266ea8731a9dacc0b86a17031677a032f07a532e2  route/route.go
18ef5107d34d3ebbca613aa13f62be528f40bff41d5d34265c0b6d06ae61b2d5  common/urltest/urltest.go
b50989d7dab59ef49f33a75ae549315c7865a54f910bad8d2b18a8d0ca5fa7a5  route/conn.go
fa8c969a46e342818962b2c5afaa7ade725459fbb7d021fd792666ce4430c539  route/process_cache.go
fa5ed106caee563f8e2306e4443fe9fa7500737e5f5f384e652679627dd6f6a9  route/router.go
51234d8f85c872022c1ce11f168e9544e033405d228e4a092b907ac3219c4c1b  adapter/inbound.go
6467523070f3bdc90f79c04522c119faa2b032e0a1a4578879e1c40e92cbbdf7  common/sniff/http.go
b4f4f26f084ef9bd8e430e6605e3c89ea3cade5d9fdf92e812cc0b53e289e4af  common/sniff/tls.go
7f85c819e3360ad0d87f6ff9d02c2dbc3292c07c4cb5855d3e6bd53d0c20b4cc  common/sniff/quic.go
7567857030ca9aa5aebb598d4938538e4b39754bd619373ff163364fff64f2f0  protocol/socks/outbound.go
a765a95df507f8e86499af379cc6ea53649f093df55076b805e62761a1e6fc21  protocol/vmess/outbound.go
b7f1ceca66e48365b1ef201def8fe5fd0fcf7eada69294f0ccc41d3713b68306  protocol/vless/outbound.go
83f3fb6813e40a137dac7a3c58f42d807e4fc8e5447964f50a57625f2d80199e  protocol/http/inbound.go
d78007cc49fc589f07ec423bb15193ea2ea4773c8847836c2c17208883ab0eaa  dns/transport/fakeip/store.go
0eb4b295f973a4898c7593aaa95ad91af7433b28006f960c640b52d306bf621e  experimental/cachefile/cache.go
ce1f12e28602b977d6eba528c744bb67f51a86d53bf84cbafcd501322cdd3572  daemon/instance.go
EOF
git init -q
git apply --unidiff-zero --whitespace=error "$ROOT/scripts/libbox/routes.patch"
git apply --unidiff-zero --whitespace=error "$ROOT/scripts/libbox/quic.patch"
git apply --unidiff-zero --whitespace=error "$ROOT/scripts/libbox/packages.patch"
git apply --unidiff-zero --whitespace=error "$ROOT/scripts/libbox/route-probe.patch"
git apply --unidiff-zero --whitespace=error "$ROOT/scripts/libbox/fakeip.patch"
git apply --unidiff-zero --whitespace=error "$ROOT/scripts/libbox/health.patch"
git apply --unidiff-zero --whitespace=error "$ROOT/scripts/libbox/first-response.patch"
git apply --unidiff-zero --whitespace=error "$ROOT/scripts/libbox/reload.patch"
cp "$ROOT/scripts/libbox/app_route.go" "$ROOT/scripts/libbox/app_route_test.go" route/
cp "$ROOT/scripts/libbox/first_response.go" "$ROOT/scripts/libbox/first_response_test.go" route/
cp "$ROOT/scripts/libbox/fakeip_cache_test.go" dns/transport/fakeip/
cp "$ROOT/scripts/libbox/health_probe.go" experimental/libbox/
cp "$ROOT/scripts/libbox/route_probe_test.go" daemon/
cp "$ROOT/scripts/libbox/reload_generation_test.go" route/
cp "$ROOT/scripts/libbox/reload_order_test.go" daemon/
CGO_ENABLED=0 go test -count=1 -v -run '^TestYuy(AppRoute|FakeIP|Reload)' ./route ./dns/transport/fakeip
# The daemon tests instantiate the same libbox CommandServer as Android.
# Its upstream oomprofile package links runtime/pprof internals.
CGO_ENABLED=0 go test -count=1 -v -ldflags='-checklinkname=0' -run '^TestYuy(RouteProbe|Reload)' ./daemon

# --- gomobile bind（四 ABI） ---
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
  -ldflags "-X github.com/sagernet/sing-box/constant.Version=${SING_BOX_TAG#v} -X runtime.godebugDefault=multipathtcp=0,tlssha1=1 -checklinkname=0 -s -w -buildid=" \
  -tags 'with_gvisor,with_quic,with_wireguard,with_utls,with_naive_outbound,with_clash_api,with_usbip,with_openvpn,with_openconnect,http2legacy,badlinkname,tfogo_checklinkname0,with_tailscale,ts_omit_logtail,ts_omit_ssh,ts_omit_drive,ts_omit_taildrop,ts_omit_webclient,ts_omit_doctor,ts_omit_capture,ts_omit_kube,ts_omit_aws,ts_omit_synology,ts_omit_bird' \
  ./experimental/libbox
echo "Built $(ls -lh "$OUT_AAR" | awk '{print $5}') from sing-box $SING_BOX_TAG ($TARGETS)"
