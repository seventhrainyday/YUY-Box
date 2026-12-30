#!/usr/bin/env bash
# A maintenance run can generate candidates but cannot publish a release.
set -euo pipefail
if [[ "${1:-}" != false || "${2:-}" != false ]]; then
  echo 'ERROR: release requires normal validation; dependency/golden maintenance is not release evidence' >&2
  exit 1
fi
