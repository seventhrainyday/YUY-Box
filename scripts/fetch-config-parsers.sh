#!/usr/bin/env bash
# Reviewed upstream release archives, used only by CI for native configuration parsing.
set -euo pipefail
destination="${1:?parser destination required}"
mkdir -p "$destination"
fetch() {
  local url="$1" name="$2" digest="$3"
  curl --fail --location --retry 3 --output "$destination/$name" "$url"
  printf '%s  %s\n' "$digest" "$destination/$name" | sha256sum --check --strict
}
fetch https://github.com/SagerNet/sing-box/releases/download/v1.14.11/sing-box-1.14.11-linux-amd64.tar.gz sing-box.tar.gz 4ee312005becc6cdb9315508f42238d2908eac62cde895d2000aa278ec7feeec
fetch https://github.com/MetaCubeX/mihomo/releases/download/v1.19.0/mihomo-linux-amd64-compatible-v1.19.0.gz mihomo.gz be743f8c04b8af8911086618fa2ca9c52bed414658266d1ba8e2ab78ad4e7b60
fetch https://github.com/XTLS/Xray-core/releases/download/v26.9.30/Xray-linux-64.zip xray.zip f851110beaff16e78d643f0ccfd9524b4a44dfd59bae3e34bb52bba378f7690e
tar -xzf "$destination/sing-box.tar.gz" -C "$destination" --strip-components=1 sing-box-1.14.11-linux-amd64/sing-box
gzip -dc "$destination/mihomo.gz" > "$destination/mihomo"
unzip -qo "$destination/xray.zip" xray -d "$destination"
chmod +x "$destination/sing-box" "$destination/mihomo" "$destination/xray"
