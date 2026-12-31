#!/usr/bin/env bash
# 校验三内核 ABI 分包 APK：
#   - 每个 APK 只包含一个 ABI 的原生库目录（arm64-v8a / armeabi-v7a / x86 / x86_64），不做 universal；
#   - 该 ABI 的 .so 集合包含三个内核 AAR 在该 ABI 下的全部 .so（三内核都打进）；
#     非内核依赖自带的 .so 允许存在，但内核 AAR 的 .so 不允许错放到别的 ABI；
#   - apksigner verify 通过；
#   - 每个构建类型（debug/release）恰好各有 4 个 ABI APK；
#   - 输出每个 APK 的体积与内核 .so，并写入 app/build/outputs/apk-sizes.txt。
#
# 用法：scripts/verify-apk-abis.sh [apk-root]（默认 app/build/outputs/apk；可同时含 debug/release）
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
APK_ROOT="${1:-$ROOT/app/build/outputs/apk}"
ABIS=(arm64-v8a armeabi-v7a x86 x86_64)
AARS=("$ROOT/app/libs/libbox.aar" "$ROOT/app/libs/libmihomo.aar" "$ROOT/app/libs/libxray.aar")
SIZES_FILE="$ROOT/app/build/outputs/apk-sizes.txt"

fail() { echo "::error::$*" >&2; exit 1; }

command -v unzip >/dev/null 2>&1 || fail "unzip not found"
[ -d "$APK_ROOT" ] || fail "APK 输出目录不存在: $APK_ROOT"

APKSIGNER="${APKSIGNER:-}"
if [ -z "$APKSIGNER" ]; then
  for candidate in \
    "${ANDROID_HOME:-}/build-tools/37.0.0/apksigner" \
    "${ANDROID_SDK_ROOT:-}/build-tools/37.0.0/apksigner" \
    "${ANDROID_HOME:-}"/build-tools/*/apksigner \
    "${ANDROID_SDK_ROOT:-}"/build-tools/*/apksigner \
    /usr/local/lib/android/sdk/build-tools/*/apksigner; do
    if [ -x "$candidate" ]; then APKSIGNER="$candidate"; break; fi
  done
fi
[ -n "$APKSIGNER" ] && [ -x "$APKSIGNER" ] || fail "apksigner not found; set ANDROID_HOME (build-tools 37.0.0) or APKSIGNER"

for aar in "${AARS[@]}"; do
  [ -s "$aar" ] || fail "缺少内核 AAR: $aar"
done

# 期望集合：ABI -> 三个 AAR 在该 ABI 下全部 .so 文件名（排序去重）。
declare -A EXPECTED=()
for abi in "${ABIS[@]}"; do EXPECTED["$abi"]=""; done
for aar in "${AARS[@]}"; do
  listing="$(unzip -Z1 "$aar")" || fail "无法读取 AAR: $aar"
  for abi in "${ABIS[@]}"; do
    names="$(printf '%s\n' "$listing" | grep -E "^(jni|lib)/${abi}/[^/]+\.so$" \
      | sed -E "s#^(jni|lib)/${abi}/##" || true)"
    [ -n "$names" ] || fail "$(basename "$aar") 缺少 $abi 的 .so"
    EXPECTED["$abi"]="${EXPECTED[$abi]}$names"$'\n'
  done
done
for abi in "${ABIS[@]}"; do
  EXPECTED["$abi"]="$(printf '%s\n' "${EXPECTED[$abi]}" | sed '/^$/d' | sort -u)"
done
ALL_EXPECTED="$(for abi in "${ABIS[@]}"; do printf '%s\n' "${EXPECTED[$abi]}"; done | sed '/^$/d' | sort -u)"

mapfile -t APKS < <(find "$APK_ROOT" -type f -name '*.apk' | sort)
[ "${#APKS[@]}" -gt 0 ] || fail "$APK_ROOT 下没有 APK"

mkdir -p "$(dirname "$SIZES_FILE")"
: > "$SIZES_FILE"
echo "APK ABI-split verification (root: $APK_ROOT)" | tee -a "$SIZES_FILE"
if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
  {
    echo "### 三内核 ABI 分包 APK"
    echo ""
    echo "| 构建 | ABI | 体积 | 字节 | APK |"
    echo "| --- | --- | --- | --- | --- |"
  } >> "$GITHUB_STEP_SUMMARY"
fi

declare -A SEEN=() # "build_type:abi" -> apk
TYPES=""
for apk in "${APKS[@]}"; do
  rel="${apk#"$ROOT"/}"
  build_type="$(basename "$(dirname "$apk")")"
  entries="$(unzip -Z1 "$apk")" || fail "无法读取 APK: $rel"
  libs="$(printf '%s\n' "$entries" | grep -E '^lib/[^/]+/[^/]+\.so$' || true)"
  [ -n "$libs" ] || fail "$rel 不包含任何 lib/<abi>/*.so"
  apk_abis="$(printf '%s\n' "$libs" | sed -E 's#^lib/([^/]+)/.*#\1#' | sort -u)"
  abi_count="$(printf '%s\n' "$apk_abis" | grep -c . || true)"
  [ "$abi_count" -eq 1 ] || fail "$rel 混入多个 ABI: $(printf '%s' "$apk_abis" | tr '\n' ' ')"
  abi="$apk_abis"
  [[ "$(basename "$apk")" == "app-$abi-$build_type.apk" ]] || fail "$rel 文件名与实际 ABI 不匹配: $abi"
  case " ${ABIS[*]} " in
    *" $abi "*) ;;
    *) fail "$rel 含未声明的 ABI: $abi" ;;
  esac

  actual="$(printf '%s\n' "$libs" | sed -E "s#^lib/${abi}/##" | sort -u)"
  missing="$(comm -23 <(printf '%s\n' "${EXPECTED[$abi]}") <(printf '%s\n' "$actual"))"
  extra="$(comm -13 <(printf '%s\n' "${EXPECTED[$abi]}") <(printf '%s\n' "$actual"))"
  [ -z "$missing" ] || fail "$rel ($abi) 缺少三个内核的 so: $(printf '%s' "$missing" | tr '\n' ' ')"
  if [ -n "$extra" ]; then
    kernel_extra="$(comm -12 <(printf '%s\n' "$ALL_EXPECTED") <(printf '%s\n' "$extra"))"
    [ -z "$kernel_extra" ] || fail "$rel ($abi) 含内核 AAR 的跨 ABI so: $(printf '%s' "$kernel_extra" | tr '\n' ' ')"
    echo "note: $rel ($abi) 含额外非内核 so（允许）: $(printf '%s' "$extra" | tr '\n' ' ')"
  fi

  if [ -n "${SEEN["$build_type:$abi"]:-}" ]; then
    fail "$build_type 构建存在多个 $abi APK: ${SEEN["$build_type:$abi"]} 与 $rel"
  fi
  SEEN["$build_type:$abi"]="$rel"
  case " $TYPES " in *" $build_type "*) ;; *) TYPES="$TYPES $build_type" ;; esac

  "$APKSIGNER" verify "$apk" || fail "apksigner verify 失败: $rel"
  python3 scripts/assert-build-identity.py --revision "${GITHUB_SHA:-$(git rev-parse HEAD)}" --apk "$apk"

  size_bytes="$(stat -c %s "$apk" 2>/dev/null || stat -f %z "$apk")"
  size_human="$(ls -lh "$apk" | awk '{print $5}')"
  {
    echo ""
    echo "=== $rel ($build_type, ABI=$abi)"
    echo "apk: $size_human ($size_bytes bytes)"
    echo "kernel .so: $(printf '%s\n' "$actual" | tr '\n' ' ')"
    unzip -l "$apk" | grep -E "lib/${abi}/.*\.so$" | sed 's/^/  /'
  } | tee -a "$SIZES_FILE"
  if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
    echo "| $build_type | $abi | $size_human | $size_bytes | \`$rel\` |" >> "$GITHUB_STEP_SUMMARY"
  fi
done

# 每个构建类型必须恰好覆盖四个 ABI。
for build_type in $TYPES; do
  for abi in "${ABIS[@]}"; do
    [ -n "${SEEN["$build_type:$abi"]:-}" ] || fail "$build_type 构建缺少 $abi APK（应生成 4 个 ABI 分包，不做 universal）"
  done
  echo "ok: $build_type 覆盖 ${ABIS[*]}" | tee -a "$SIZES_FILE"
done

echo "APK ABI-split verification passed; size report: $SIZES_FILE"
