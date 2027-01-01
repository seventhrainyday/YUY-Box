#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/root-native-common.sh"
PIN=cb0b20ee851d7fd68a903756b0c6ae3cd6486349
root_fetch xray https://github.com/XTLS/Xray-core.git v26.12.22 "$PIN"
# Root TUN uses the separately supervised SOCKS bridge; no borrowed VPN fd.
root_go_build ./main libyuyroot_xray.so '' ''
