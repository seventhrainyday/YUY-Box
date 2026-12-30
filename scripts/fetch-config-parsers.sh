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
fetch https://github.com/SagerNet/sing-box/releases/download/v1.14.12/sing-box-1.14.12-linux-amd64.tar.gz sing-box.tar.gz 46c37c49897680f296d2af2b142ddc02fce6f9db139ffbf51b61389f6c22be2a
fetch https://github.com/MetaCubeX/mihomo/releases/download/v1.19.36/mihomo-linux-amd64-compatible-v1.19.36.gz mihomo.gz fd5dffb1d8b3a9428fc63b42dc31c7620165cb46a76e0fe313eb1d41ef4d0f69
fetch https://github.com/XTLS/Xray-core/releases/download/v26.12.22/Xray-linux-64.zip xray.zip 70d9c5eaee8950b117c1a00ee118ae1e65d3bfd4217c7447a4b37b0cb9d7d34e
tar -xzf "$destination/sing-box.tar.gz" -C "$destination" --strip-components=1 sing-box-1.14.12-linux-amd64/sing-box
gzip -dc "$destination/mihomo.gz" > "$destination/mihomo"
unzip -qo "$destination/xray.zip" xray -d "$destination"
chmod +x "$destination/sing-box" "$destination/mihomo" "$destination/xray"
