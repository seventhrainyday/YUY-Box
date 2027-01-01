#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/root-native-common.sh"
PIN=d3dadabf36a8bc9b957f3b023e2b41d47cc17cd0
root_fetch mihomo https://github.com/MetaCubeX/mihomo.git v1.19.36 "$PIN"
# Standalone root CLI owns its TUN; it does not use the JNI/cmfa fd handoff.
root_go_build . libyuyroot_mihomo.so with_gvisor \
    '-X github.com/metacubex/mihomo/constant.Version=v1.19.36'
