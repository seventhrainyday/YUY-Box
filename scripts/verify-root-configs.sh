#!/usr/bin/env bash
# Parse every supported root runtime with the pinned native kernels.
set -euo pipefail
cd "$(dirname "$0")/.."
directory=core-config/build/root-runtime-configs
report=root-runtime-parser-results.txt
revision=$(git rev-parse HEAD)
[[ "${GITHUB_SHA:-$revision}" == "$revision" ]]
rm -f "$report"
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
args=()
records=("commit=$revision")
for engine in singbox mihomo xray; do
  extension=json
  [[ "$engine" != mihomo ]] || extension=yaml
  for mode in tproxy tun ebpf tun2socks bpf2socks redirect; do
    [[ "$engine:$mode" != xray:ebpf ]] || continue
    config="$directory/$engine-$mode.$extension"
    [[ -s "$config" && ! -L "$config" ]]
    args+=("--$engine" "$config")
    digest=$(sha256sum "$config" | cut -d ' ' -f1)
    records+=("ROOT_RUNTIME_PARSER_CONFIRMED engine=$engine mode=$mode file=$config sha256=$digest")
  done
done
[[ $(find "$directory" -type f | wc -l) -eq 17 ]]
[[ -z $(find "$directory" -type l -print -quit) ]]
bash scripts/validate-kernel-configs.sh "${args[@]}" --require-all --require-pinned-versions --report "$scratch/native.txt"
printf '%s\n' "${records[@]}" > "$scratch/report"
mv "$scratch/report" "$report"
echo 'ROOT_RUNTIME_PARSERS_CONFIRMED: 17 supported combinations'
