#!/usr/bin/env bash
# 归档前脱敏硬检查：不得出现开发主机 IP:端口、SSH 提示或私钥。
# - 全仓文本：SSH 提示 / sshpass / ssh 到公网地址 / 私钥；
# - evidence 与文档：任何非回环/私网/公共 DNS 示例的公网 IPv4:端口（防止开发主机 IP+端口入库）。
# - evidence 与文档：Authorization 头值、Bearer 令牌、auth/uuid/token 等显式凭据值
#   （不扫测试源码：SubscriptionUpdatePolicyTest / ConfigRedactorTest 里的示例令牌是断言用，避免误报）。
# 任何命中即失败（退出码 1），用于 CI（含 fix/* 推送）与本地 pre-push 自查。
set -euo pipefail
ROOT="${YUYBOX_REDACTION_ROOT:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)}"
SCANNER="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/scan-evidence-credentials.py"
cd "$ROOT"
EXCLUDES=(
  --exclude-dir=.git --exclude-dir=build --exclude-dir=.gradle --exclude-dir=.idea
)
SELF='scripts/check-evidence-redaction.sh'
fail=0
for pat in 'Permanently added' 'sshpass[[:space:]]+-p' 'ssh[[:space:]]+[^ ]*@[0-9]{1,3}(\.[0-9]{1,3}){3}' 'BEGIN (RSA|OPENSSH|EC|DSA) PRIVATE KEY'; do
  hits=$(grep -rnaEo "${EXCLUDES[@]}" "$pat" . 2>/dev/null | grep -v "^\./$SELF:" || true)
  if [ -n "$hits" ]; then
    echo "evidence-redaction: pattern '$pat' matched:" >&2
    echo "$hits" | head -20 | sed -E 's/^([^:]+:[0-9]+):.*/\1: [redacted]/' >&2
    fail=1
  fi
done
# 文档/evidence 里的公网 IPv4:端口（排除回环/私网/测试保留段与公共 DNS 示例）。
DOC_TARGETS=(evidence docs README.md CHANGELOG.md ACCEPTANCE.md PROGRESS.md FEATURE_MATRIX.md)
ipport=$(grep -rnaEo '[0-9]{1,3}(\.[0-9]{1,3}){3}:[0-9]{2,5}' "${DOC_TARGETS[@]}" 2>/dev/null \
  | grep -vE '127\.0\.0\.1:|0\.0\.0\.0:|172\.19\.0\.|198\.51\.100\.|198\.18\.|10\.0\.0\.|192\.168\.|223\.5\.5\.5:|1\.1\.1\.1:|\[::1\]' || true)
if [ -n "$ipport" ]; then
  echo "evidence-redaction: public IPv4:port in evidence/docs:" >&2
  echo "$ipport" | head -20 | sed -E 's/^([^:]+:[0-9]+):.*/\1: [redacted]/' >&2
  fail=1
fi
# 文档/evidence 里的凭据泄漏：Authorization 头值、Bearer 令牌、auth/uuid/token 等显式参数值。
# 只查文档/evidence（测试代码里的示例令牌不能误报），脚本自身也不参与。
CRED_PATTERNS=(
  'Bearer[[:space:]]+[A-Za-z0-9._~+/=-]{8,}'
  'Authorization[[:space:]]*[:=][[:space:]]*(Bearer|Basic)[[:space:]]+[A-Za-z0-9._~+/=-]{8,}'
  '(^|[^A-Za-z0-9_])(access_token|api_key|apikey|password|passwd|secret|token|auth|uuid|key)=[A-Za-z0-9._~+/=-]{6,}'
)
for pat in "${CRED_PATTERNS[@]}"; do
  cred=$(grep -rnaEio -e "$pat" "${DOC_TARGETS[@]}" 2>/dev/null | grep -v "^\./$SELF:" || true)
  if [ -n "$cred" ]; then
    echo "evidence-redaction: credential pattern '$pat' matched in evidence/docs:" >&2
    echo "$cred" | head -20 | sed -E 's/^([^:]+:[0-9]+):.*/\1: [redacted]/' >&2
    fail=1
  fi
done
if ! python3 "$SCANNER" "${DOC_TARGETS[@]}"; then
  fail=1
fi
if [ "$fail" -ne 0 ]; then
  echo "ERROR: 仓库文本疑似包含开发主机地址/端口或凭据，请先脱敏。" >&2
  exit 1
fi
echo "evidence-redaction: OK"
