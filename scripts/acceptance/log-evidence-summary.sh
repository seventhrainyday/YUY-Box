#!/usr/bin/env bash
# 对从真机导出的 YUY-Box 日志做只读计数，辅助人工核对“切内核会话重建、流量继续增长、日志不重复”。
#
# 用法：
#   scripts/acceptance/log-evidence-summary.sh <log.txt> [<log.txt> ...]
#
# 说明：
# - 只依赖 grep/awk/sort/head/tail/wc，不需要 adb/手机在线；
# - 计数是“包含该模式的行数”，不是精确事件次数；不同内核/版本日志措辞可能不同，
#   必须以导出日志原文为准逐条核对；
# - 脚本只做摘要，不判断验收通过（不计入 ACCEPTANCE.md 的任何状态）。
set -u

if [ $# -eq 0 ]; then
  sed -n '2,13p' "$0" | sed 's/^# \{0,1\}//'
  exit 2
fi

count() {
  local file="$1" pattern="$2"
  grep -Eic "$pattern" "$file" 2>/dev/null || true
}

for f in "$@"; do
  printf '=== LOG ===\n'
  printf 'path: %s\n' "$f"
  if [ ! -f "$f" ]; then
    printf 'SKIP: 文件不存在\n\n'
    continue
  fi
  printf 'lines: %s\n' "$(wc -l < "$f" | tr -d ' ')"
  printf 'first_line: %s\n' "$(head -n 1 "$f")"
  printf 'last_line: %s\n' "$(tail -n 1 "$f")"
  printf 'engine_mentions: sing-box=%s mihomo=%s xray=%s\n' \
    "$(count "$f" 'sing-box')" "$(count "$f" 'mihomo')" "$(count "$f" 'xray')"
  printf 'lifecycle_mentions: start=%s reload=%s stop/close=%s\n' \
    "$(count "$f" 'start')" "$(count "$f" 'reload')" "$(count "$f" 'stop|close|关闭')"
  printf 'tun_mentions: %s\n' "$(count "$f" 'tun')"
  printf 'outbound_mentions: %s\n' "$(count "$f" 'outbound')"
  printf 'inbound_mentions: %s\n' "$(count "$f" 'inbound|accepted')"
  printf 'per_app_mentions: %s\n' "$(count "$f" 'found package name|package|uid')"
  printf 'fakeip_mentions: %s\n' "$(count "$f" 'fakeip|fake-ip|198\.18\.')"
  printf 'dns_mentions: %s\n' "$(count "$f" 'dns')"
  printf 'engine_sample_lines:\n'
  grep -Ein 'sing-box|mihomo|xray' "$f" 2>/dev/null | head -n 8 | sed 's/^/  /' || true
  printf '\n'
done
printf 'NOTE: 计数仅为人工核对辅助；请结合导出日志原文、截图与 ACCEPTANCE.md 的逐项步骤判定。\n'
