#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/root-native-common.sh"
PIN=68c269c0f816ab3740a29f8531ba544e56694506
root_fetch singbox https://github.com/SagerNet/sing-box.git v1.14.12 "$PIN"
cd "$ROOT_SOURCE"
python3 "$ROOT/scripts/root-singbox/patch.py"
cp "$ROOT/scripts/root-singbox/evidence.go" "$ROOT_SOURCE/route/yuy_root_evidence.go"
cp "$ROOT/scripts/root-singbox/evidence_test.go" "$ROOT_SOURCE/route/yuy_root_evidence_test.go"
CGO_ENABLED=0 go test -p 3 -count=1 -run '^TestYuyRootEvidence$' ./route
root_go_build ./cmd/sing-box libyuyroot.so \
    'with_quic,with_wireguard,with_utls,with_clash_api,badlinkname,tfogo_checklinkname0' \
    '-X github.com/sagernet/sing-box/constant.Version=1.14.12'
