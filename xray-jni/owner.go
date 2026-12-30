package main

/*
#include <stdlib.h>
int xrayLookupUid(long long generation, int protocol, char *src, int src_port, char *dst, int dst_port);
void xrayReportRoute(long long generation, int uid, char *rule, char *outbound);
*/
import "C"

import (
	"context"
	"errors"
	"strconv"
	"strings"
	"unsafe"

	"github.com/xtls/xray-core/app/router"
	"github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/serial"
	"github.com/xtls/xray-core/common/session"
	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/proxy/tun"
)

// Use the config as parsed by the actual kernel. Unrelated configs (including
// mixed-only) do not pay for IPC or change UDP session semantics.
func ownerContext(config *core.Config, fd int, guard *session.AndroidOwnerGuard) (context.Context, error) {
	ctx := context.Background()
	enabled := false
	for _, app := range config.App {
		if app.Type != serial.GetMessageType(&router.Config{}) {
			continue
		}
		value, err := app.GetInstance()
		if err != nil {
			return nil, err
		}
		for _, rule := range value.(*router.Config).Rule {
			if !strings.HasPrefix(rule.RuleTag, "yuy-app-") && len(rule.UserEmail) == 0 {
				continue
			}
			if !strings.HasPrefix(rule.RuleTag, "yuy-app-") || len(rule.UserEmail) == 0 ||
				len(rule.InboundTag) != 1 || rule.InboundTag[0] != "tun-in" {
				return nil, errors.New("xray: invalid Android TUN owner rule")
			}
			for _, user := range rule.UserEmail {
				uid, err := strconv.ParseInt(strings.TrimPrefix(user, "yuy-uid-"), 10, 32)
				if err != nil || uid <= 0 || user != "yuy-uid-"+strconv.FormatInt(uid, 10) {
					return nil, errors.New("xray: invalid Android UID label")
				}
			}
			if rule.GetBalancingTag() == "" {
				exists := false
				for _, out := range config.Outbound {
					if out.Tag != "" && out.Tag == rule.GetTag() {
						exists = true
						break
					}
				}
				if !exists {
					return nil, errors.New("xray: missing Android app rule outbound")
				}
			}
			enabled = true
		}
	}
	if !enabled {
		return ctx, nil
	}
	if fd <= 0 || guard == nil || guard.Lookup == nil || guard.Report == nil {
		return nil, errors.New("xray: Android app routing requires an active TUN and owner callback")
	}
	for _, in := range config.Inbound {
		if in.Tag == "tun-in" && in.ProxySettings.GetType() == serial.GetMessageType(&tun.Config{}) {
			return context.WithValue(ctx, session.AndroidOwnerKey{}, guard), nil
		}
	}
	return nil, errors.New("xray: Android app routing requires the tun-in TUN inbound")
}

func jniOwnerGuard(generation int64) *session.AndroidOwnerGuard {
	if generation <= 0 {
		return nil
	}
	return &session.AndroidOwnerGuard{
		Lookup: func(src, dst net.Destination) int {
			if src.Network != dst.Network || src.Address == nil || dst.Address == nil ||
				!src.Address.Family().IsIP() || !dst.Address.Family().IsIP() {
				return -1
			}
			var protocol C.int
			switch src.Network {
			case net.Network_TCP:
				protocol = 6
			case net.Network_UDP:
				protocol = 17
			default:
				return -1
			}
			source := C.CString(src.Address.IP().String())
			destination := C.CString(dst.Address.IP().String())
			defer C.free(unsafe.Pointer(source))
			defer C.free(unsafe.Pointer(destination))
			return int(C.xrayLookupUid(C.longlong(generation), protocol, source, C.int(src.Port), destination, C.int(dst.Port)))
		},
		Report: func(uid int, rule, outbound string) {
			name := C.CString(jniSafeText(rule))
			tag := C.CString(jniSafeText(outbound))
			defer C.free(unsafe.Pointer(name))
			defer C.free(unsafe.Pointer(tag))
			C.xrayReportRoute(C.longlong(generation), C.int(uid), name, tag)
		},
	}
}
