#!/usr/bin/env bash
# 采集 APK 事实数据（版本/ABI/体积/SHA-256/签名证书），供覆盖安装与三内核打包验收作为证据。
#
# 用法：
#   scripts/acceptance/apk-inventory.sh <apk> [<apk> ...]
#
# 可选环境变量（找不到时对应字段明确写 SKIP，不猜、不伪造）：
#   AAPT2_BIN / AAPT_BIN      aapt2/aapt 可执行文件
#   APKSIGNER_BIN             apksigner 可执行文件
#   ANDROID_HOME / ANDROID_SDK_ROOT   用于自动查找 build-tools/*/aapt2、apksigner
#
# 用法示例（真机取证前）：
#   scripts/acceptance/apk-inventory.sh app/build/outputs/apk/release/*.apk \
#     | tee evidence/<run-id>/apk-inventory.txt
set -u

if [ $# -eq 0 ]; then
  sed -n '2,14p' "$0" | sed 's/^# \{0,1\}//'
  exit 2
fi

ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"

find_tool() {
  local name="$1" override="$2"
  if [ -n "$override" ]; then
    printf '%s\n' "$override"
    return 0
  fi
  if [ -n "$ANDROID_HOME" ] && [ -d "$ANDROID_HOME/build-tools" ]; then
    local candidate
    candidate="$(ls -1d "$ANDROID_HOME"/build-tools/*/"$name" 2>/dev/null | sort -V | tail -n 1)"
    if [ -n "$candidate" ] && [ -x "$candidate" ]; then
      printf '%s\n' "$candidate"
    fi
  fi
}

AAPT2_BIN="$(find_tool aapt2 "${AAPT2_BIN:-}")"
AAPT_BIN="$(find_tool aapt "${AAPT_BIN:-}")"
APKSIGNER_BIN="$(find_tool apksigner "${APKSIGNER_BIN:-}")"

for apk in "$@"; do
  printf '=== APK ===\n'
  printf 'path: %s\n' "$apk"
  if [ ! -f "$apk" ]; then
    printf 'SKIP: 文件不存在\n\n'
    continue
  fi
  bytes="$(wc -c < "$apk" | tr -d ' ')"
  printf 'size_bytes: %s\n' "$bytes"
  printf 'size_mib: %s\n' "$(awk -v b="$bytes" 'BEGIN { printf "%.2f", b / 1048576 }')"
  if command -v sha256sum >/dev/null 2>&1; then
    printf 'sha256: %s\n' "$(sha256sum "$apk" | awk '{print $1}')"
  else
    printf 'sha256: SKIP (sha256sum 不存在)\n'
  fi

  badging_tool=""
  if [ -n "$AAPT2_BIN" ] && [ -x "$AAPT2_BIN" ]; then badging_tool="$AAPT2_BIN"; fi
  if [ -z "$badging_tool" ] && [ -n "$AAPT_BIN" ] && [ -x "$AAPT_BIN" ]; then badging_tool="$AAPT_BIN"; fi
  if [ -n "$badging_tool" ]; then
    printf 'package: %s\n' "$("$badging_tool" dump badging "$apk" 2>/dev/null | grep -m1 '^package:' || true)"
  else
    printf 'package: SKIP (aapt2/aapt 不可用)\n'
  fi

  if command -v unzip >/dev/null 2>&1; then
    abis="$(unzip -l "$apk" 2>/dev/null | grep -o 'lib/[^/]*/' | sort -u | tr '\n' ' ')"
    printf 'abis: %s\n' "${abis:-none}"
  else
    printf 'abis: SKIP (unzip 不可用)\n'
  fi

  if [ -n "$APKSIGNER_BIN" ] && [ -x "$APKSIGNER_BIN" ]; then
    printf 'signature: %s\n' "$("$APKSIGNER_BIN" verify --print-certs "$apk" 2>&1 | grep -E 'Verifies|SHA-256' | tr '\n' ';' || true)"
  else
    printf 'signature: SKIP (apksigner 不可用)\n'
  fi
  printf '\n'
done
