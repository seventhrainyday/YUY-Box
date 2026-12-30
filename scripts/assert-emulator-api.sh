#!/usr/bin/env bash
set -euo pipefail

# Bind each matrix artifact to the runtime actually reached, before running tests.
expected_api="${1:?Expected Android API level required}"
output="${2:?Device evidence path required}"
[[ "$expected_api" =~ ^[1-9][0-9]*$ ]] || { echo 'Invalid expected API level' >&2; exit 1; }
actual_api=$(adb shell getprop ro.build.version.sdk | tr -d '\r\n')
actual_abi=$(adb shell getprop ro.product.cpu.abi | tr -d '\r\n')
[[ "$actual_api" == "$expected_api" ]] || { echo "Expected API $expected_api, got $actual_api" >&2; exit 1; }
[[ "$actual_abi" == x86_64 ]] || { echo "Expected x86_64, got $actual_abi" >&2; exit 1; }
printf 'api=%s\nabi=%s\n' "$actual_api" "$actual_abi" > "$output"
