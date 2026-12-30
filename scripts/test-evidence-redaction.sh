#!/usr/bin/env bash
set -euo pipefail
CHECK="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/check-evidence-redaction.sh"
TEST_ROOT=$(mktemp -d)
trap 'rm -rf "$TEST_ROOT"' EXIT
mkdir -p "$TEST_ROOT/docs" "$TEST_ROOT/evidence" "$TEST_ROOT/app/src/main"
YUYBOX_REDACTION_ROOT="$TEST_ROOT" bash "$CHECK" >/dev/null

# Resolve the helper before changing to the evidence root, including relative invocation.
(cd "$(dirname "$CHECK")" && YUYBOX_REDACTION_ROOT="$TEST_ROOT" bash ./check-evidence-redaction.sh >/dev/null)

# NUL bytes and an image extension must not hide a log from the credential scan.
TEST_SECRET=synthetic-redaction-fixture
printf 'header\000Bearer %s\n' "$TEST_SECRET" > "$TEST_ROOT/evidence/disguised.png"
if YUYBOX_REDACTION_ROOT="$TEST_ROOT" bash "$CHECK" > "$TEST_ROOT/result" 2>&1; then
  echo 'ERROR: disguised credential was accepted' >&2
  exit 1
fi
if grep -q "$TEST_SECRET" "$TEST_ROOT/result"; then
  echo 'ERROR: scanner printed sensitive matched content' >&2
  exit 1
fi
rm "$TEST_ROOT/evidence/disguised.png"

# Production comments are scanned even with binary-looking names and NUL content.
printf '// %s %s PRIVATE KEY\000\n' 'BEGIN' 'OPENSSH' > "$TEST_ROOT/app/src/main/comment.dat"
if YUYBOX_REDACTION_ROOT="$TEST_ROOT" bash "$CHECK" >/dev/null 2>&1; then
  echo 'ERROR: private-key marker in a source comment was accepted' >&2
  exit 1
fi
rm "$TEST_ROOT/app/src/main/comment.dat"
YUYBOX_REDACTION_ROOT="$TEST_ROOT" bash "$CHECK" >/dev/null
echo 'evidence-redaction regressions: 5 passed'
