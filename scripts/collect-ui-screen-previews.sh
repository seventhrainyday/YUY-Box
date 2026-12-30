#!/usr/bin/env bash
set -euo pipefail
# Read only fixed preview files from this disposable debug app.
mkdir -p ui-screen-previews
for screen in home-dark home-light nodes-light routing-light mine-light mine-middle-light mine-data-dark theme-picker-light nodes-light-fixture routing-light-fixture \
  routing-diagnostics-light routing-templates-light routing-categories-transparent-dark; do
  preview="ui-screen-previews/$screen.png"
  adb exec-out run-as com.yuybox.app.debug cat "files/ui-screen-previews/$screen.png" > "$preview"
  signature=$(od -An -tx1 -N8 "$preview" | tr -d ' \n')
  [[ "$signature" == '89504e470d0a1a0a' ]] || { echo "Invalid screen preview PNG: $screen" >&2; exit 1; }
done
