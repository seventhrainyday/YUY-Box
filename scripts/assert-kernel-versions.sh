#!/usr/bin/env bash
# 三内核版本一致性断言（CI 与本地共用，失败即 exit 1）：
#   - scripts/build-{libbox,mihomo,xray}.sh 存在且顶部钉版变量与期望版本一致
#   - app/build.gradle.kts 的 BuildConfig.LIBBOX_VERSION / MIHOMO_VERSION / XRAY_VERSION 一致
#   - core-model 的 KERNEL_VERSION / MIHOMO_VERSION / XRAY_VERSION 一致
# 可选环境变量 BUILD_CONFIG_JAVA 指向生成的 BuildConfig.java 时，额外校验构建产物中的版本字段。
#
# C/D 线脚本约定（变量名以行首精确匹配）：
#   scripts/build-libbox.sh 中的 SING_BOX_TAG
#   scripts/build-mihomo.sh 中的 MIHOMO_TAG
#   scripts/build-xray.sh   中的 XRAY_TAG
# 取值可为 v1.19.36 或 1.19.36，也支持 VAR="${VAR:-v1.19.36}" 写法；断言前统一去掉前导 v。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

fail() { echo "::error::$*" >&2; exit 1; }

# 期望版本（与 BuildConfig / core-model 常量 / 脚本钉版一致）。
LIBBOX_VERSION="1.14.12"
MIHOMO_VERSION="1.19.36"
XRAY_VERSION="26.12.22"

extract_tag() {
  local file="$1" var="$2" line value
  [ -f "$file" ] || fail "缺少内核构建脚本: $file"
  line="$(grep -E "^${var}=" "$file" | head -1 || true)"
  [ -n "$line" ] || fail "$file 缺少行首钉版变量 $var=..."
  value="${line#*=}"
  value="${value%\"}"
  value="${value#\"}"
  if [[ "$value" == *':-'* ]]; then
    value="${value#*:-}"
    value="${value%\"}"
    value="${value%\}}"
  fi
  printf '%s' "${value#v}"
}

check_script() {
  local file="$1" var="$2" expected="$3" actual
  actual="$(extract_tag "$file" "$var")"
  [ "$actual" = "$expected" ] || fail "$file 的 $var=$actual 与期望版本 $expected 不一致"
  echo "ok: $file $var=$actual"
}

check_script scripts/build-libbox.sh SING_BOX_TAG "$LIBBOX_VERSION"
check_script scripts/build-mihomo.sh MIHOMO_TAG "$MIHOMO_VERSION"
check_script scripts/build-xray.sh XRAY_TAG "$XRAY_VERSION"

check_gradle() {
  local field="$1" expected="$2"
  grep -Fq "buildConfigField(\"String\", \"$field\", \"\\\"$expected\\\"\")" app/build.gradle.kts \
    || fail "app/build.gradle.kts 缺少 buildConfigField(\"String\", \"$field\", \"\\\"$expected\\\"\")"
  echo "ok: app/build.gradle.kts $field=$expected"
}
check_gradle LIBBOX_VERSION "$LIBBOX_VERSION"
check_gradle MIHOMO_VERSION "$MIHOMO_VERSION"
check_gradle XRAY_VERSION "$XRAY_VERSION"

grep -Fq "const val KERNEL_VERSION: String = \"$LIBBOX_VERSION\"" core-model/src/main/kotlin/com/yuybox/core/model/Protocols.kt \
  || fail "core-model KERNEL_VERSION 与 $LIBBOX_VERSION 不一致"
grep -Fq "const val MIHOMO_VERSION: String = \"$MIHOMO_VERSION\"" core-model/src/main/kotlin/com/yuybox/core/model/Protocols.kt \
  || fail "core-model MIHOMO_VERSION 与 $MIHOMO_VERSION 不一致"
grep -Fq "const val XRAY_VERSION: String = \"$XRAY_VERSION\"" core-model/src/main/kotlin/com/yuybox/core/model/Protocols.kt \
  || fail "core-model XRAY_VERSION 与 $XRAY_VERSION 不一致"
echo "ok: core-model 版本常量"

# 可选：校验 Gradle 生成的 BuildConfig.java（CI 在打包后调用）。
if [ -n "${BUILD_CONFIG_JAVA:-}" ]; then
  [ -f "$BUILD_CONFIG_JAVA" ] || fail "BUILD_CONFIG_JAVA 不存在: $BUILD_CONFIG_JAVA"
  check_generated() {
    local field="$1" expected="$2"
    grep -Fq "String $field = \"$expected\";" "$BUILD_CONFIG_JAVA" \
      || fail "$BUILD_CONFIG_JAVA 的 $field 不是 $expected"
    echo "ok: $BUILD_CONFIG_JAVA $field=$expected"
  }
  check_generated LIBBOX_VERSION "$LIBBOX_VERSION"
  check_generated MIHOMO_VERSION "$MIHOMO_VERSION"
  check_generated XRAY_VERSION "$XRAY_VERSION"
fi

echo "Kernel version assertions passed: sing-box=$LIBBOX_VERSION, Mihomo=$MIHOMO_VERSION, Xray=$XRAY_VERSION"
