//go:build cmfa

package main

import (
	"crypto/tls"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"testing"
	"time"

	N "github.com/metacubex/mihomo/common/net"
	"github.com/metacubex/mihomo/component/resolver"
	"github.com/metacubex/mihomo/component/sniffer"
	"github.com/metacubex/mihomo/config"
	M "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/transport/socks5"
	"github.com/metacubex/mihomo/tunnel"
)

// A real IP from the local resolver enters the TUN. Verify the target on
// the SOCKS wire, not just the rule log or the sniffer's intermediate result.
func TestAppRouteProxyDomain(t *testing.T) {
	web := httptest.NewTLSServer(nil)
	defer web.Close()
	dst := web.Listener.Addr().(*net.TCPAddr).AddrPort()
	clientTLS := web.Client().Transport.(*http.Transport).TLSClientConfig.Clone()
	clientTLS.ServerName = "cdn.example.com"
	oldHosts := resolver.DefaultHosts
	defer func() {
		currentRoute.Store(nil)
		tunnel.OnSuspend()
		tunnel.UpdateSniffer(nil)
		resolver.DefaultHosts = oldHosts
	}()
	for _, tc := range []struct {
		name, rule, tag                            string
		cached, disabled, domain, noHosts, delayed bool
	}{
		{name: "local hosts", rule: "UID,10123,p_selected", tag: "p_selected", domain: true},
		{name: "shared IP cache", rule: "UID,10123,p_selected", tag: "p_selected", domain: true, cached: true},
		{name: "cold browser", rule: "UID,10123,p_selected", tag: "p_selected", domain: true, cached: true, noHosts: true, delayed: true},
		{name: "proxy member", rule: "UID,10123,g_proxy", tag: "p_selected", domain: true},
		{name: "inverted UID", rule: "NOT,((UID,10124)),p_selected", tag: "p_selected", domain: true},
		{name: "sniffer disabled", rule: "UID,10123,p_selected", tag: "p_selected", disabled: true},
		{name: "other app", rule: "UID,10124,REJECT", tag: "p_selected", cached: true},
		{name: "direct", rule: "UID,10123,DIRECT", tag: "DIRECT"},
		{name: "direct member", rule: "UID,10123,g_direct", tag: "DIRECT", cached: true, noHosts: true},
		{name: "reject", rule: "UID,10123,REJECT", tag: "REJECT", cached: true},
		{name: "earlier rule", rule: "DOMAIN,cdn.example.com,REJECT\n  - UID,10123,p_selected", tag: "REJECT", cached: true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			ln, err := net.Listen("tcp4", "127.0.0.1:0")
			if err != nil {
				t.Fatal(err)
			}
			defer ln.Close()
			peer := make(chan string, 1)
			go func() {
				c, err := ln.Accept()
				if err != nil {
					return
				}
				defer c.Close()
				_ = c.SetDeadline(time.Now().Add(3 * time.Second))
				addr, cmd, _, err := socks5.ServerHandshake(c, nil)
				if err != nil || cmd != socks5.CmdConnect {
					return
				}
				peer <- addr.String()
				_ = tls.Server(c, web.TLS).Handshake()
			}()
			hosts := ""
			if !tc.noHosts {
				hosts = fmt.Sprintf("hosts: {cdn.example.com: %s}\n", dst.Addr())
			}
			raw := fmt.Sprintf("mode: rule\nfind-process-mode: always\n"+hosts+
				"sniffer: {enable: %t, override-destination: true, sniff: {TLS: {ports: [%d]}}}\n"+
				"proxies:\n  - {name: p_selected, type: socks5, server: 127.0.0.1, port: %d}\n"+
				"proxy-groups:\n  - {name: g_proxy, type: select, proxies: [p_selected, DIRECT]}\n"+
				"  - {name: g_direct, type: select, proxies: [DIRECT, p_selected]}\n"+
				"rules:\n  - %s\n  - MATCH,p_selected\n", !tc.disabled, dst.Port(), ln.Addr().(*net.TCPAddr).Port, tc.rule)
			cfg, err := config.Parse([]byte(raw))
			if err != nil {
				t.Fatal(err)
			}
			resolver.DefaultHosts = resolver.NewHosts(cfg.Hosts)
			s, err := makeRouteSession(cfg, true, 17)
			if err != nil {
				t.Fatal(err)
			}
			s.lookup = func(_ uint64, _ int, _, remote netip.AddrPort) int {
				if remote != dst {
					t.Error("owner did not receive the original IP")
				}
				return 10123
			}
			decision := make(chan string, 1)
			s.report = func(_ uint64, _ int, _ string, tag string, failure int, domain bool) {
				decision <- fmt.Sprintf("%s %d %t", tag, failure, domain)
			}
			currentRoute.Store(s)
			sd, err := sniffer.NewDispatcher(cfg.Sniffer)
			if err != nil {
				t.Fatal(err)
			}
			m := &M.Metadata{Type: M.TUN, NetWork: M.TCP, SrcIP: netip.MustParseAddr("172.19.0.1"), SrcPort: 41234, DstIP: dst.Addr(), DstPort: dst.Port()}
			original := m.Clone()
			cacheHit := func() bool {
				a, b := net.Pipe()
				defer a.Close()
				defer b.Close()
				flow := original.Clone()
				sd.TCPSniff(N.NewBufferedConn(N.NewCachedConn(a, []byte("invalid"))), flow)
				return flow.SniffCacheHit
			}
			if tc.cached {
				for i := 0; i < 6; i++ {
					cacheHit()
				}
			}
			tunnel.UpdateSniffer(sd)
			tunnel.UpdateProxies(cfg.Proxies, cfg.Providers)
			tunnel.UpdateRules(cfg.Rules, cfg.SubRules, cfg.RuleProviders)
			tunnel.SetFindProcessMode(cfg.General.FindProcessMode)
			tunnel.OnRunning()
			local, remote := net.Pipe()
			done := make(chan struct{})
			go func() { defer close(done); tunnel.Tunnel.HandleTCPConn(remote, m) }()
			_ = local.SetDeadline(time.Now().Add(5 * time.Second))
			if tc.delayed {
				time.Sleep(400 * time.Millisecond) // Later than the 200 ms speculative peek.
			}
			err = tls.Client(local, clientTLS).Handshake()
			local.Close()
			if (err != nil) != (tc.tag == "REJECT") {
				t.Fatalf("unexpected TLS result: %v", err)
			}
			select {
			case <-done:
			case <-time.After(4 * time.Second):
				t.Fatal("dispatch did not complete")
			}
			if m.SniffCacheHit != tc.cached {
				t.Fatal("wrong sniffer cache precondition")
			}
			if tc.cached && !cacheHit() {
				t.Fatal("a per-flow retry cleared the shared skip cache")
			}
			if len(decision) != 1 || <-decision != fmt.Sprintf("%s 0 %t", tc.tag, tc.domain) {
				t.Fatal("incorrect decision or domain evidence")
			}
			if tc.tag == "p_selected" {
				want := dst.String()
				if tc.domain {
					want = fmt.Sprintf("cdn.example.com:%d", dst.Port())
				}
				if len(peer) != 1 || <-peer != want {
					t.Fatalf("expected SOCKS target %s", want)
				}
			} else if len(peer) != 0 {
				t.Fatal("unexpected proxy connection")
			}
		})
	}
}
