#!/usr/bin/env bash
# 更新随 APK 打包的离线 geodata（Xray v26.9.30 官方 release 的 geosite.dat/geoip.dat）。
# 来源固定为 Xray-core v26.9.30 官方 Linux-64 压缩包，并校验文件 SHA-256；
# 生成器/引擎侧不再运行时在线下载，离线可用优先。
# 用法：bash scripts/fetch-geodata.sh
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TAG="v26.9.30"
URL="https://github.com/XTLS/Xray-core/releases/download/${TAG}/Xray-linux-64.zip"
EXPECT_GEOSITE="51211fde21696bbde05d1102f47f586261e98987a3cae23f7dd1cd742c62c2d2"
EXPECT_GEOIP="3cf2236c19063c1c80803368cca5ff589c5033129fdf9ba154230c689b81fc2a"
OUT="$ROOT/app/src/main/assets/geodata"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
curl -fsSL -o "$TMP/xray.zip" "$URL"
unzip -qo "$TMP/xray.zip" geosite.dat geoip.dat -d "$TMP"
sha256sum -c - <<SHA
$EXPECT_GEOSITE  $TMP/geosite.dat
$EXPECT_GEOIP  $TMP/geoip.dat
SHA
mkdir -p "$OUT"
install -m 0644 "$TMP/geosite.dat" "$OUT/geosite.dat"
install -m 0644 "$TMP/geoip.dat" "$OUT/geoip.dat"
echo "geodata updated: $OUT/geosite.dat $OUT/geoip.dat (Xray $TAG)"
