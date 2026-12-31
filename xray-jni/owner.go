package main

/*
#include <stdlib.h>
int xrayLookupUid(long long generation, int protocol, char *src, int src_port, char *dst, int dst_port);
void xrayReportRoute(long long generation, int uid, char *rule, char *outbound, int domain);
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
	"github.com/xtls/xray-core/proxy/http"
	"github.com/xtls/xray-core/proxy/hysteria"
	"github.com/xtls/xray-core/proxy/shadowsocks"
	"github.com/xtls/xray-core/proxy/shadowsocks_2022"
	"github.com/xtls/xray-core/proxy/socks"
	"github.com/xtls/xray-core/proxy/trojan"
	"github.com/xtls/xray-core/proxy/tun"
	vless "github.com/xtls/xray-core/proxy/vless/outbound"
	vmess "github.com/xtls/xray-core/proxy/vmess/outbound"
)

// Use the config as parsed by the actual kernel. Unrelated configs (including
// mixed-only) do not pay for IPC or change UDP session semantics.
func ownerContext(config *core.Config, fd int, guard *session.AndroidOwnerGuard) (context.Context, error) {
	ctx := context.Background()
	hasTun := false
	hasHealthAccount := false
	for _, in := range config.Inbound {
		if in.Tag == "route-probe" && in.ProxySettings.GetType() == serial.GetMessageType(&http.ServerConfig{}) {
			settings, err := in.ProxySettings.GetInstance()
			if err != nil {
				return nil, err
			}
			hasHealthAccount = settings.(*http.ServerConfig).Accounts["yuy-health"] != ""
		}
		if in.ProxySettings.GetType() != serial.GetMessageType(&tun.Config{}) {
			continue
		}
		// A TUN must never open descriptor zero, use another service's fd or
		// compete with a second reader for packets from the same VpnService.
		if fd <= 0 || hasTun || in.Tag != "tun-in" {
			return nil, errors.New("xray: expected one tun-in inbound and a valid Android TUN descriptor")
		}
		hasTun = true
	}
	enabled := false
	for _, app := range config.App {
		if app.Type != serial.GetMessageType(&router.Config{}) {
			continue
		}
		value, err := app.GetInstance()
		if err != nil {
			return nil, err
		}
		routes := value.(*router.Config)
		for _, rule := range routes.Rule {
			// Only the generator's reserved marker denotes a session-wide ban.
			// A user ::/0 rule can be conditional or follow an earlier allow.
			if hasTun && rule.RuleTag == "yuy-block-ipv6" {
				if rule.GetTag() != "block" {
					return nil, errors.New("xray: invalid Android IPv6 block rule")
				}
				ctx = context.WithValue(ctx, tun.AndroidBlockIPv6Key{}, true)
			}
			appRule := strings.HasPrefix(rule.RuleTag, "yuy-app-")
			if !appRule && len(rule.UserEmail) == 0 {
				continue
			}
			// HTTP authentication also uses UserEmail. Only the private health
			// account is independent of TUN ownership. Both routes need a valid exit.
			healthRule := hasHealthAccount && rule.RuleTag == "" &&
				len(rule.InboundTag) == 1 && rule.InboundTag[0] == "route-probe" &&
				len(rule.UserEmail) == 1 && rule.UserEmail[0] == "yuy-health"
			if !healthRule {
				if !appRule || len(rule.UserEmail) == 0 || len(rule.InboundTag) != 1 || rule.InboundTag[0] != "tun-in" {
					return nil, errors.New("xray: invalid Android TUN owner rule")
				}
				for _, user := range rule.UserEmail {
					uid, err := strconv.ParseInt(strings.TrimPrefix(user, "yuy-uid-"), 10, 32)
					if err != nil || uid <= 0 || user != "yuy-uid-"+strconv.FormatInt(uid, 10) {
						return nil, errors.New("xray: invalid Android UID label")
					}
				}
				enabled = true
			}
			if tag := rule.GetBalancingTag(); tag != "" {
				exists := false
				for _, balancer := range routes.BalancingRule {
					if balancer.Tag == tag {
						exists = true
						break
					}
				}
				if !exists {
					return nil, errors.New("xray: missing Android app rule balancer")
				}
			} else {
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
		}
	}
	if !enabled {
		return ctx, nil
	}
	if !hasTun || guard == nil || guard.Lookup == nil || guard.Report == nil {
		return nil, errors.New("xray: Android app routing requires an active TUN and owner callback")
	}
	// Build an immutable capability map for this instance. A URL_TEST rule
	// names a balancer, but the dispatcher receives its concrete member.
	// Freedom, blackhole, DNS and IP tunnels must keep the original target.
	bound := *guard
	bound.DomainOutbounds = make(map[string]bool)
	for _, out := range config.Outbound {
		switch out.ProxySettings.GetType() {
		case serial.GetMessageType(&vless.Config{}), serial.GetMessageType(&vmess.Config{}),
			serial.GetMessageType(&trojan.ClientConfig{}), serial.GetMessageType(&http.ClientConfig{}),
			serial.GetMessageType(&socks.ClientConfig{}), serial.GetMessageType(&hysteria.ClientConfig{}),
			serial.GetMessageType(&shadowsocks.ClientConfig{}), serial.GetMessageType(&shadowsocks_2022.ClientConfig{}):
			bound.DomainOutbounds[out.Tag] = true
		}
	}
	return context.WithValue(ctx, session.AndroidOwnerKey{}, &bound), nil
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
		Report: func(uid int, rule, outbound string, domain bool) {
			name := C.CString(jniSafeText(rule))
			tag := C.CString(jniSafeText(outbound))
			defer C.free(unsafe.Pointer(name))
			defer C.free(unsafe.Pointer(tag))
			var isDomain C.int
			if domain {
				isDomain = 1
			}
			C.xrayReportRoute(C.longlong(generation), C.int(uid), name, tag, isDomain)
		},
	}
}
