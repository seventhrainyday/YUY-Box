#!/usr/bin/env bash
# 构建后断言：三个内核 AAR 都存在，且每个 AAR 都含 arm64-v8a / armeabi-v7a / x86 / x86_64 的 .so。
# AAR 内原生库标准布局为 jni/<abi>/*.so（同时兼容 lib/<abi>/*.so）。
# 任一缺失/为空/缺 ABI 都直接失败；CI 不允许跳过或使用占位二进制。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ABIS=(arm64-v8a armeabi-v7a x86 x86_64)
AARS=(
  "app/libs/libbox.aar:sing-box"
  "app/libs/libmihomo.aar:Mihomo"
  "app/libs/libxray.aar:Xray"
)

fail() { echo "::error::$*" >&2; exit 1; }

command -v unzip >/dev/null 2>&1 || fail "unzip not found"

for entry in "${AARS[@]}"; do
  rel="${entry%%:*}"
  name="${entry##*:}"
  aar="$ROOT/$rel"
  [ -s "$aar" ] || fail "$name AAR 缺失或为空: $rel（先运行对应的 scripts/build-*.sh；CI 中不允许跳过）"
  listing="$(unzip -Z1 "$aar")" || fail "$name AAR 无法读取: $rel"
  echo "=== $name ($rel, $(du -h "$aar" | awk '{print $1}'))"
  for abi in "${ABIS[@]}"; do
    so="$(printf '%s\n' "$listing" | grep -E "^(jni|lib)/${abi}/[^/]+\.so$" \
      | sed -E "s#^(jni|lib)/${abi}/##" | sort -u || true)"
    [ -n "$so" ] || fail "$name AAR $rel 缺少 ABI $abi 的 .so"
    printf '%s\n' "$so" | sed "s/^/  $abi: /"
  done
done

echo "Kernel AAR assertions passed: all three AARs contain arm64-v8a / armeabi-v7a / x86 / x86_64 .so"
