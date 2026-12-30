#!/usr/bin/env bash
# YUY-Box 三内核配置外部校验：用官方二进制真实解析生成的示例配置。
#
# 用法：
#   scripts/validate-kernel-configs.sh [选项]
#
#   --singbox <file>        指定 sing-box JSON（可重复）
#   --mihomo <file>         指定 Mihomo YAML（可重复）
#   --xray <file>           指定 Xray JSON（可重复）
#   --dir <dir>             示例配置目录，默认 core-config/build/kernel-config-samples
#   --golden                自动读取 core-config/src/test/resources/golden 下的
#                           旧 sing-box golden（根目录 *.json）与 singbox/mihomo/xray 子目录
#   --singbox-bin <path>    覆盖 sing-box 可执行文件（或环境变量 SINGBOX_BIN）
#   --mihomo-bin <path>     覆盖 mihomo 可执行文件（或环境变量 MIHOMO_BIN）
#   --xray-bin <path>       覆盖 xray 可执行文件（或环境变量 XRAY_BIN）
#   --require-all           缺少任一所需内核二进制即失败（否则明确 SKIP 并退出码 2）
#   --require-pinned-versions  版本与钉版不一致即失败（默认只记录 MISMATCH 警告）
#   --report <file>         把完整报告另存为文本（适合放入证据目录）
#   -h|--help
#
# 示例：
#   # 1) 由测试导出示例配置（需要 C/D/A 生成器已合并）：
#   YUYBOX_DUMP_KERNEL_CONFIGS=1 ./gradlew :core-config:test --tests '*EngineGoldenTest*'
#   SINGBOX_BIN=/tmp/sing-box-1.14.12/sing-box \
#   MIHOMO_BIN=/tmp/mihomo-v1.19.36/mihomo \
#   XRAY_BIN=/tmp/xray-v26.12.22/xray \
#     scripts/validate-kernel-configs.sh --report evidence/kernel-config-validate.txt
#
#   # 2) 直接校验 golden 文件（先运行 YUYBOX_UPDATE_GOLDEN=1 生成）：
#   scripts/validate-kernel-configs.sh --golden
#
# 退出码：0=本次发现的配置全部 PASS 且无跳过；1=有 FAIL（含 --require-* 触发）；2=没有可校验项或存在 SKIP/部分校验。
# 本脚本只调用官方二进制做解析校验，不替代真机连通性验收，也不会把 SKIP 记成 PASS。
set -u

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SAMPLES_DIR="${YUYBOX_CONFIG_SAMPLES_DIR:-$ROOT/core-config/build/kernel-config-samples}"
# 离线 geodata 使用仓库内固定的兼容性样本，不随解析器更新。
# Mihomo 用 -d 指向含 geosite.dat/geoip.dat 的临时 home（geodata-mode:true），
# Xray 用 XRAY_LOCATION_ASSET 指向同一资产目录，避免校验时触发网络下载或误报缺失。
GEO_ASSET_DIR="${YUYBOX_GEO_ASSET_DIR:-$ROOT/app/src/main/assets/geodata}"
MIHOMO_VALIDATE_HOME="${YUYBOX_VALIDATE_MIHOMO_HOME:-$ROOT/core-config/build/validate-mihomo-home}"
SINGBOX_EXPECTED="${SINGBOX_EXPECTED:-1.14.12}"
MIHOMO_EXPECTED="${MIHOMO_EXPECTED:-v1.19.36}"
XRAY_EXPECTED="${XRAY_EXPECTED:-v26.12.22}"

MODE="samples"
AUTO_MODE=0
EXPLICIT_COUNT=0
REQUIRE_ALL=0
REQUIRE_PINNED=0
REPORT=""

SINGBOX_BIN="${SINGBOX_BIN:-}"
MIHOMO_BIN="${MIHOMO_BIN:-}"
XRAY_BIN="${XRAY_BIN:-}"
SINGBOX_BIN_REQUESTED="$SINGBOX_BIN"
MIHOMO_BIN_REQUESTED="$MIHOMO_BIN"
XRAY_BIN_REQUESTED="$XRAY_BIN"

declare -a SINGBOX_FILES=()
declare -a MIHOMO_FILES=()
declare -a XRAY_FILES=()

PASS=0
FAIL=0
SKIP=0
VERSION_MISMATCH=0

usage() {
  sed -n '2,33p' "$0" | sed 's/^# \{0,1\}//'
}

while [ $# -gt 0 ]; do
  case "$1" in
    --singbox)
      [ $# -ge 2 ] || { echo "--singbox 需要配置文件路径" >&2; exit 2; }
      SINGBOX_FILES+=("$2"); EXPLICIT_COUNT=$((EXPLICIT_COUNT + 1)); shift 2 ;;
    --mihomo)
      [ $# -ge 2 ] || { echo "--mihomo 需要配置文件路径" >&2; exit 2; }
      MIHOMO_FILES+=("$2"); EXPLICIT_COUNT=$((EXPLICIT_COUNT + 1)); shift 2 ;;
    --xray)
      [ $# -ge 2 ] || { echo "--xray 需要配置文件路径" >&2; exit 2; }
      XRAY_FILES+=("$2"); EXPLICIT_COUNT=$((EXPLICIT_COUNT + 1)); shift 2 ;;
    --dir)
      [ $# -ge 2 ] || { echo "--dir 需要目录路径" >&2; exit 2; }
      SAMPLES_DIR="$2"; MODE="samples"; shift 2 ;;
    --golden)
      MODE="golden"; shift ;;
    --singbox-bin)
      [ $# -ge 2 ] || { echo "--singbox-bin 需要路径" >&2; exit 2; }
      SINGBOX_BIN="$2"; SINGBOX_BIN_REQUESTED="$2"; shift 2 ;;
    --mihomo-bin)
      [ $# -ge 2 ] || { echo "--mihomo-bin 需要路径" >&2; exit 2; }
      MIHOMO_BIN="$2"; MIHOMO_BIN_REQUESTED="$2"; shift 2 ;;
    --xray-bin)
      [ $# -ge 2 ] || { echo "--xray-bin 需要路径" >&2; exit 2; }
      XRAY_BIN="$2"; XRAY_BIN_REQUESTED="$2"; shift 2 ;;
    --require-all) REQUIRE_ALL=1; shift ;;
    --require-pinned-versions) REQUIRE_PINNED=1; shift ;;
    --report)
      [ $# -ge 2 ] || { echo "--report 需要文件路径" >&2; exit 2; }
      REPORT="$2"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "未知参数：$1" >&2; usage >&2; exit 2 ;;
  esac
done

append_glob() {
  local engine="$1" dir="$2" ext="$3" f
  [ -d "$dir" ] || return 0
  for f in "$dir"/*."$ext"; do
    [ -f "$f" ] || continue
    case "$engine" in
      singbox) SINGBOX_FILES+=("$f") ;;
      mihomo) MIHOMO_FILES+=("$f") ;;
      xray) XRAY_FILES+=("$f") ;;
    esac
  done
}

if [ "$EXPLICIT_COUNT" -eq 0 ]; then
  AUTO_MODE=1
  if [ "$MODE" = "golden" ]; then
    GOLDEN_DIR="$ROOT/core-config/src/test/resources/golden"
    append_glob singbox "$GOLDEN_DIR" json
    append_glob singbox "$GOLDEN_DIR/singbox" json
    append_glob mihomo "$GOLDEN_DIR/mihomo" yaml
    append_glob xray "$GOLDEN_DIR/xray" json
  else
    append_glob singbox "$SAMPLES_DIR/singbox" json
    append_glob mihomo "$SAMPLES_DIR/mihomo" yaml
    append_glob xray "$SAMPLES_DIR/xray" json
  fi
fi

find_bin() {
  local configured="$1" fallback="$2"
  if [ -n "$configured" ]; then
    printf '%s\n' "$configured"
  elif command -v "$fallback" >/dev/null 2>&1; then
    command -v "$fallback"
  fi
}

SINGBOX_BIN="$(find_bin "$SINGBOX_BIN" sing-box)"
MIHOMO_BIN="$(find_bin "$MIHOMO_BIN" mihomo)"
XRAY_BIN="$(find_bin "$XRAY_BIN" xray)"

TMP_REPORT="$(mktemp "${TMPDIR:-/tmp}/yuybox-kernel-validate.XXXXXX")"
trap 'rm -f "$TMP_REPORT"' EXIT

record() {
  printf '%s\n' "$1"
  printf '%s\n' "$1" >> "$TMP_REPORT"
}

sha_of() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" 2>/dev/null | awk '{print $1}'
  else
    printf 'sha256-unavailable'
  fi
}

run_with_timeout() {
  if command -v timeout >/dev/null 2>&1; then
    timeout 180 "$@"
  else
    "$@"
  fi
}

version_line() {
  local engine="$1" bin="$2"
  case "$engine" in
    singbox) run_with_timeout "$bin" version 2>&1 | head -n 1 | tr -d '\r' ;;
    mihomo) run_with_timeout "$bin" -v 2>&1 | head -n 1 | tr -d '\r' ;;
    xray) run_with_timeout "$bin" version 2>&1 | head -n 1 | tr -d '\r' ;;
  esac
}

process_engine() {
  local engine="$1" bin="$2" requested="$3" expected="$4"
  shift 4
  local -a files=("$@")
  local count=${#files[@]}
  local env_name
  case "$engine" in
    singbox) env_name="SINGBOX_BIN" ;;
    mihomo) env_name="MIHOMO_BIN" ;;
    xray) env_name="XRAY_BIN" ;;
  esac

  if [ "$count" -eq 0 ]; then
    if [ "$AUTO_MODE" -eq 1 ]; then
      record "SKIP $engine — 未找到待校验配置（samples 目录：$SAMPLES_DIR；或使用 --golden）"
      SKIP=$((SKIP + 1))
    fi
    return 0
  fi

  if [ -z "$bin" ] || [ ! -x "$bin" ]; then
    local why="${requested:-$env_name 未设置，且 PATH 中没有 $engine}"
    record "SKIP $engine — 官方二进制不可用（$why）；$count 个配置未校验"
    SKIP=$((SKIP + count))
    if [ "$REQUIRE_ALL" -eq 1 ]; then
      FAIL=$((FAIL + count))
      record "FAIL $engine — --require-all 要求官方二进制必须存在"
    fi
    return 0
  fi

  local version expected_nov
  version="$(version_line "$engine" "$bin")"
  expected_nov="${expected#v}"
  # Compare the version token exactly. RCs and longer patch numbers share a prefix.
  local actual
  case "$engine" in
    singbox|mihomo) actual="$(awk '{print $3}' <<<"$version")" ;;
    xray) actual="$(awk '{print $2}' <<<"$version")" ;;
  esac
  if [ "${actual#v}" = "$expected_nov" ]; then
    record "VERSION $engine OK expected=$expected actual=${version:-<无输出>} bin=$bin"
  else
    VERSION_MISMATCH=$((VERSION_MISMATCH + 1))
    record "VERSION $engine MISMATCH expected=$expected actual=${version:-<无输出>} bin=$bin"
    if [ "$REQUIRE_PINNED" -eq 1 ]; then
      FAIL=$((FAIL + count))
      record "FAIL $engine — --require-pinned-versions 要求钉版一致"
      return 0
    fi
  fi

  local f out rc hash
  local -a cmd=()
  for f in "${files[@]}"; do
    if [ ! -f "$f" ]; then
      FAIL=$((FAIL + 1))
      record "FAIL $engine file=$f — 文件不存在"
      continue
    fi
    case "$engine" in
      singbox) cmd=("$bin" check -c "$f") ;;
      mihomo) cmd=("$bin" -t -d "$MIHOMO_VALIDATE_HOME" -f "$f") ;;
      xray) cmd=(env XRAY_LOCATION_ASSET="$GEO_ASSET_DIR" "$bin" run -test -c "$f") ;;
    esac
    out="$(run_with_timeout "${cmd[@]}" 2>&1)"
    rc=$?
    hash="$(sha_of "$f")"
    if [ "$rc" -eq 0 ]; then
      PASS=$((PASS + 1))
      record "PASS $engine file=$f sha256=$hash"
    else
      FAIL=$((FAIL + 1))
      record "FAIL $engine file=$f sha256=$hash exit=$rc"
      if [ -n "$out" ]; then
        printf '%s\n' "$out" | tail -n 20 | while IFS= read -r line; do
          record "  | $line"
        done
      fi
    fi
  done
}

record "YUY-Box 三内核配置外部校验（只做解析校验，不是真机连通性验收）"
record "commit=$(git -C "$ROOT" rev-parse --verify HEAD 2>/dev/null || printf 'unknown')"
record "time=$(date -u +%Y-%m-%dT%H:%M:%SZ) mode=$MODE root=$ROOT"
record "pinned: sing-box=$SINGBOX_EXPECTED mihomo=$MIHOMO_EXPECTED xray=$XRAY_EXPECTED"
record "samples_dir=$SAMPLES_DIR"
record "geodata: $GEO_ASSET_DIR (bundled offline geodata)"
record ""

mkdir -p "$MIHOMO_VALIDATE_HOME"
if [ -f "$GEO_ASSET_DIR/geosite.dat" ] && [ -f "$GEO_ASSET_DIR/geoip.dat" ]; then
  cp -f "$GEO_ASSET_DIR/geosite.dat" "$MIHOMO_VALIDATE_HOME/geosite.dat"
  cp -f "$GEO_ASSET_DIR/geoip.dat" "$MIHOMO_VALIDATE_HOME/geoip.dat"
else
  record "WARN geodata assets missing at $GEO_ASSET_DIR (Mihomo geodata rules may fail)"
fi

process_engine singbox "$SINGBOX_BIN" "$SINGBOX_BIN_REQUESTED" "$SINGBOX_EXPECTED" "${SINGBOX_FILES[@]}"
process_engine mihomo "$MIHOMO_BIN" "$MIHOMO_BIN_REQUESTED" "$MIHOMO_EXPECTED" "${MIHOMO_FILES[@]}"
process_engine xray "$XRAY_BIN" "$XRAY_BIN_REQUESTED" "$XRAY_EXPECTED" "${XRAY_FILES[@]}"

record ""
record "SUMMARY pass=$PASS fail=$FAIL skip=$SKIP version_mismatch=$VERSION_MISMATCH require_all=$REQUIRE_ALL require_pinned=$REQUIRE_PINNED"

if [ -n "$REPORT" ]; then
  mkdir -p "$(dirname "$REPORT")"
  cp "$TMP_REPORT" "$REPORT"
  printf 'report: %s\n' "$REPORT"
fi

if [ "$FAIL" -gt 0 ]; then
  exit 1
fi
if [ "$PASS" -eq 0 ] || [ "$SKIP" -gt 0 ]; then
  exit 2
fi
exit 0
