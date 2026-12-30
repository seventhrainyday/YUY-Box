#!/usr/bin/env bash
set -euo pipefail

# Run while the emulator is still alive. run-as reads only this debug app's internal files.
package_name="${1:-com.yuybox.app.debug}"
output_dir="${2:-appearance-screenshots}"
[[ "$package_name" =~ ^[a-zA-Z0-9_.]+$ ]] || exit 1
mkdir -p "$output_dir"
adb exec-out run-as "$package_name" cat files/appearance-screenshots/manifest.txt > "$output_dir/manifest.txt"
count=0
declare -A seen=()
while IFS= read -r filename; do
  [[ "$filename" =~ ^[a-z0-9-]+[.]png$ ]] || { echo 'Invalid screenshot filename' >&2; exit 1; }
  [[ -z "${seen[$filename]:-}" ]] || { echo 'Duplicate screenshot filename' >&2; exit 1; }
  seen["$filename"]=1
  adb exec-out run-as "$package_name" cat "files/appearance-screenshots/$filename" > "$output_dir/$filename"
  signature=$(od -An -tx1 -N8 "$output_dir/$filename" | tr -d ' \n')
  [[ "$signature" == '89504e470d0a1a0a' ]] || { echo 'Invalid screenshot PNG' >&2; exit 1; }
  count=$((count + 1))
done < "$output_dir/manifest.txt"
[[ "$count" -eq 12 ]] || { echo "Expected 12 screenshots, got $count" >&2; exit 1; }
printf '%s\n' "${GITHUB_SHA:-local-unbound}" > "$output_dir/commit.txt"
echo "Collected $count component screenshots"
