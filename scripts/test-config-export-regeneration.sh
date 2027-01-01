#!/usr/bin/env bash
# Exercise the real Gradle task after its parser inputs have been removed.
set -euo pipefail
cd "$(dirname "$0")/.."
if [[ "${YUYBOX_DUMP_KERNEL_CONFIGS:-}" != 1 || "${YUYBOX_UPDATE_GOLDEN:-0}" != 0 ]]; then
  echo 'ERROR: regeneration regression requires configuration export and read-only goldens' >&2
  exit 1
fi
scratch="$(mktemp -d)"
trap 'rm -rf "$scratch"' EXIT
sample_dirs=(core-config/build/native-parser-configs core-config/build/kernel-config-samples core-config/build/root-tproxy-configs core-config/build/root-runtime-configs)
manifest() {
  local directory
  for directory in "${sample_dirs[@]}"; do
    test -d "$directory"
  done
  find "${sample_dirs[@]}" -type f -print0 | LC_ALL=C sort -z | xargs -0 -r sha256sum
}
manifest > "$scratch/before"
test -s "$scratch/before"
rm -rf "${sample_dirs[@]}" core-config/build/native-parser-work
./gradlew --no-daemon --console=plain --build-cache :core-config:test | tee "$scratch/gradle.log"
if ! grep -Fxq '> Task :core-config:test' "$scratch/gradle.log"; then
  echo 'ERROR: configuration export did not execute the test task' >&2
  exit 1
fi
manifest > "$scratch/after"
diff -u "$scratch/before" "$scratch/after"
echo 'Configuration export regenerated identical parser and golden samples with the build cache enabled'
