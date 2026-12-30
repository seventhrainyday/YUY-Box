#!/usr/bin/env bash
set -euo pipefail
collector="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/collect-appearance-screenshots.sh"
test_root=$(mktemp -d)
trap 'rm -rf "$test_root"' EXIT
mkdir -p "$test_root/bin" "$test_root/files/appearance-screenshots"
export SCREENSHOT_TEST_ROOT="$test_root"
cat > "$test_root/bin/adb" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
[[ "$1" == exec-out && "$2" == run-as && "$3" == com.yuybox.app.debug && "$4" == cat ]]
cat "$SCREENSHOT_TEST_ROOT/$5"
SH
chmod +x "$test_root/bin/adb"
export PATH="$test_root/bin:$PATH"
manifest="$test_root/files/appearance-screenshots/manifest.txt"
for index in {1..14}; do
  printf 'theme-%s.png\n' "$index" >> "$manifest"
  printf '\211PNG\r\n\032\nfixture' > "$test_root/files/appearance-screenshots/theme-$index.png"
done
GITHUB_SHA=synthetic-test-sha bash "$collector" com.yuybox.app.debug "$test_root/valid" >/dev/null
[[ "$(cat "$test_root/valid/commit.txt")" == synthetic-test-sha ]]
printf '../escape.png\n' > "$manifest"
if bash "$collector" com.yuybox.app.debug "$test_root/invalid-name" >/dev/null 2>&1; then exit 1; fi
printf 'theme-1.png\n' > "$manifest"
if bash "$collector" com.yuybox.app.debug "$test_root/incomplete" >/dev/null 2>&1; then exit 1; fi
printf 'not-an-image' > "$test_root/files/appearance-screenshots/theme-1.png"
if bash "$collector" com.yuybox.app.debug "$test_root/corrupt" >/dev/null 2>&1; then exit 1; fi
echo 'screenshot evidence regressions: 4 passed'
