#!/usr/bin/env bash
# 归档前脱敏硬检查：evidence/docs/README 等文本中不得出现开发主机 IP:端口、SSH 提示或私钥。
# 任何命中即失败（退出码 1），用于 CI 与本地提交前检查。
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
PATTERNS=(
  'Permanently added'
  'sshpass[[:space:]]+-p'
  'ssh[[:space:]]+.*@[0-9]{1,3}(\.[0-9]{1,3}){3}'
  'BEGIN (RSA|OPENSSH|EC|DSA) PRIVATE KEY'
  '[0-9]{1,3}(\.[0-9]{1,3}){3}:[0-9]{2,5}'
)
TARGETS=(evidence docs README.md CHANGELOG.md ACCEPTANCE.md PROGRESS.md FEATURE_MATRIX.md)
fail=0
for pat in "${PATTERNS[@]}"; do
  # 测试代码/示例中的回环与私网文档地址、以及脱敏规则说明本身除外。
  hits=$(grep -rnE "$pat" "${TARGETS[@]}" 2>/dev/null | grep -vE '127\.0\.0\.1:[0-9]+|0\.0\.0\.0:[0-9]+|172\.19\.0\.|198\.51\.100\.' || true)
  if [ -n "$hits" ]; then
    echo "evidence-redaction: pattern '$pat' matched:" >&2
    echo "$hits" | head -20 >&2
    fail=1
  fi
done
if [ "$fail" -ne 0 ]; then
  echo "ERROR: 归档内容疑似包含开发主机地址/端口或凭据，请先脱敏。" >&2
  exit 1
fi
echo "evidence-redaction: OK"
