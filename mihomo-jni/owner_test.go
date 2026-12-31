//go:build cmfa

package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"os"
	"testing"
	"time"

	"github.com/metacubex/gvisor/pkg/tcpip/link/channel"
	"github.com/metacubex/gvisor/pkg/tcpip/stack"
	"github.com/metacubex/mihomo/config"
	M "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/hub/executor"
	"github.com/metacubex/mihomo/listener"
	LC "github.com/metacubex/mihomo/listener/config"
	"github.com/metacubex/mihomo/transport/socks5"
	"github.com/metacubex/mihomo/tunnel"
	tun "github.com/metacubex/sing-tun"
)

func TestAppRouteGVisorDetach(t *testing.T) {
	endpoint := channel.New(1, 1500, "")
	defer endpoint.Close()
	filter := &tun.LinkEndpointFilter{LinkEndpoint: endpoint}
	filter.Attach(struct{ stack.NetworkDispatcher }{})
	if !endpoint.IsAttached() {
		t.Fatal("TUN endpoint was never attached")
	}
	filter.Attach(nil)
	if endpoint.IsAttached() {
		t.Fatal("gVisor kept its TUN reader attached across reload")
	}
}

func TestAppRouteAndroidTunAddress(t *testing.T) {
	for _, mode := range []string{"fake-ip", "redir-host"} {
		for _, stack := range []string{"mixed", "system", "gvisor"} {
			raw := fmt.Sprintf("dns: {enable: true, nameserver: [127.0.0.1], enhanced-mode: %s, fake-ip-range: 198.18.0.0/15}\n"+
				"tun: {enable: true, stack: %s, auto-route: false, auto-detect-interface: false, file-descriptor: 0}\n", mode, stack)
			patched, requested, err := prepareConfig([]byte(raw), 77)
			if err != nil || !requested {
				t.Fatalf("TUN not requested: %v", err)
			}
			cfg, err := config.Parse(patched)
			if err != nil {
				t.Fatal(err)
			}
			tun := &cfg.General.Tun
			pool := cfg.DNS.FakeIPRange
			if len(tun.Inet4Address) != 1 || !pool.Contains(tun.Inet4Address[0].Addr()) {
				t.Fatalf("expected pinned parser to use the fake-IP pool, got %v", tun.Inet4Address)
			}
			if err := configureAndroidTun(tun, true, 77); err != nil {
				t.Fatal(err)
			}
			if len(tun.Inet4Address) != 1 || tun.Inet4Address[0].String() != "172.19.0.1/30" || cfg.DNS.FakeIPRange != pool || tun.FileDescriptor != 77 {
				t.Fatalf("%s %s: wrong TUN address, fd or fake-IP range", mode, stack)
			}
			if configureAndroidTun(tun, true, 0) == nil || configureAndroidTun(tun, true, 78) == nil || configureAndroidTun(tun, false, 77) == nil {
				t.Fatal("accepted mismatched TUN")
			}
		}
	}
	var disabled LC.Tun
	if err := configureAndroidTun(&disabled, false, 0); err != nil || len(disabled.Inet4Address) != 0 || len(disabled.Inet6Address) != 0 {
		t.Fatal("changed proxy-only TUN")
	}
}

func TestAppRouteAndroidTunIPv6(t *testing.T) {
	want := netip.MustParsePrefix("fdfe:dcba:9876::1/126")
	reserved := netip.MustParsePrefix("fc00::/18")
	for _, stack := range []string{"mixed", "system", "gvisor"} {
		for _, tc := range []struct {
			mode          string
			ipv6, dnsIPv6 bool
		}{
			{"fake-ip", true, true},
			{"fake-ip", true, false},
			{"redir-host", true, true},
			{"redir-host", false, false},
		} {
			name := fmt.Sprintf("%s/%s/ipv6=%t/dns6=%t", stack, tc.mode, tc.ipv6, tc.dnsIPv6)
			t.Run(name, func(t *testing.T) {
				raw := fmt.Sprintf("ipv6: %t\ndns: {enable: true, nameserver: [127.0.0.1], ipv6: %t, enhanced-mode: %s, fake-ip-range: 198.18.0.0/15, fake-ip-range6: 'fc00::/18'}\n"+
					"tun: {enable: true, stack: %s, auto-route: false, auto-detect-interface: false, file-descriptor: 0}\n", tc.ipv6, tc.dnsIPv6, tc.mode, stack)
				patched, requested, err := prepareConfig([]byte(raw), 77)
				if err != nil || !requested {
					t.Fatalf("TUN not requested: %v", err)
				}
				parsed, err := config.UnmarshalRawConfig(patched)
				if err != nil {
					t.Fatal(err)
				}
				if len(parsed.Tun.Inet6Address) != 1 || parsed.Tun.Inet6Address[0] != want {
					t.Fatalf("pinned Mihomo IPv6 default changed: %v", parsed.Tun.Inet6Address)
				}
				cfg, err := config.ParseRawConfig(parsed)
				if err != nil {
					t.Fatal(err)
				}
				tun := &cfg.General.Tun
				// parseTun may clear the list based on the machine running the test.
				// Also exercise a conflicting address independently of its interfaces.
				for _, input := range [][]netip.Prefix{tun.Inet6Address, nil, {netip.MustParsePrefix("fc00::1/126")}} {
					tun.Inet6Address = input
					if err := configureAndroidTun(tun, requested, 77); err != nil {
						t.Fatal(err)
					}
					if len(tun.Inet6Address) != 1 || tun.Inet6Address[0] != want || reserved.Overlaps(tun.Inet6Address[0]) {
						t.Fatalf("unexpected TUN IPv6 address: %v", tun.Inet6Address)
					}
					if cfg.General.IPv6 != tc.ipv6 || cfg.DNS.IPv6 != tc.dnsIPv6 || !androidTunActive(*tun, 77) {
						t.Fatal("TUN binding changed IPv6 policy, DNS or fd")
					}
				}
				if androidTunActive(*tun, 78) {
					t.Fatal("accepted wrong listener fd")
				}
				tun.Inet6Address = []netip.Prefix{reserved}
				if androidTunActive(*tun, 77) {
					t.Fatal("accepted a listener on the reserved IPv6 range")
				}
			})
		}
	}
}

func TestAppRouteAndroidTunStartError(t *testing.T) {
	listener.ReCreateTun(LC.Tun{Enable: true, DNSHijack: []string{"invalid"}}, tunnel.Tunnel)
	if listener.AndroidTunError() == nil || listener.GetTunConf().Enable {
		t.Fatal("TUN startup failure was hidden")
	}
	listener.ReCreateTun(LC.Tun{}, tunnel.Tunnel)
	if listener.AndroidTunError() != nil {
		t.Fatal("stale listener error survived teardown")
	}
}

// Exercise actual CMFA TUN dispatch and outbound I/O. Only Android's owner
// lookup is injected. Distinct loopback listeners return distinct markers, so
// a wrong default route cannot pass by emitting the expected rule name.
func routeEndpoint(t *testing.T, marker string, proxy bool) netip.AddrPort {
	t.Helper()
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = ln.Close() })
	go func() {
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			_ = conn.SetDeadline(time.Now().Add(3 * time.Second))
			if proxy {
				if _, cmd, _, err := socks5.ServerHandshake(conn, nil); err != nil || cmd != socks5.CmdConnect {
					_ = conn.Close()
					continue
				}
			}
			_, _ = io.WriteString(conn, marker)
			_ = conn.Close()
		}
	}()
	return ln.Addr().(*net.TCPAddr).AddrPort()
}

func TestAppRouteCMFA(t *testing.T) {
	selected := routeEndpoint(t, "p_selected", true)
	fallback := routeEndpoint(t, "p_default", true)
	dst := routeEndpoint(t, "DIRECT", false)
	src := netip.MustParseAddrPort("172.19.0.1:41234")
	t.Cleanup(func() { currentRoute.Store(nil); tunnel.OnSuspend() })
	for i, tc := range []struct {
		uid                int
		target, rule, want string
	}{
		{10123, "p_selected", "UID[1]", "p_selected"},
		{10125, "p_selected", "UID[0]", "p_selected"},
		{10124, "p_selected", "Match", "p_default"},
		{10123, "DIRECT", "UID[1]", "DIRECT"},
		{10123, "REJECT", "UID[1]", "REJECT"},
		{-1, "p_selected", "OWNER_UNAVAILABLE", "REJECT"},
	} {
		raw := fmt.Sprintf("mode: rule\nfind-process-mode: always\nproxies:\n"+
			"  - {name: p_selected, type: socks5, server: 127.0.0.1, port: %d}\n"+
			"  - {name: p_default, type: socks5, server: 127.0.0.1, port: %d}\n"+
			"rules:\n  - UID,10125,p_selected\n  - UID,10123,%s\n  - MATCH,p_default\n", selected.Port(), fallback.Port(), tc.target)
		cfg, err := config.Parse([]byte(raw))
		if err != nil {
			t.Fatal(err)
		}
		if _, err := makeRouteSession(cfg, false, 1); err == nil {
			t.Fatal("accepted UID rule without TUN")
		}
		if _, err := makeRouteSession(cfg, true, 0); err == nil {
			t.Fatal("accepted UID rule without host")
		}
		s, err := makeRouteSession(cfg, true, uint64(i+1))
		if err != nil {
			t.Fatal(err)
		}
		s.lookup = func(epoch uint64, proto int, local, remote netip.AddrPort) int {
			if local != src || remote != dst || proto != 6 || s.epoch != epoch {
				t.Error("unexpected TUN tuple")
				return -1
			}
			return tc.uid
		}
		observed := make(chan string, 2)
		s.report = func(epoch uint64, uid int, rule, tag string, failure int, domain bool) {
			if failure != 0 || domain {
				t.Error("spurious dial failure or domain claim")
			}
			observed <- fmt.Sprintf("[app-route] mihomo uid=%d rule=%s outbound=%s", uid, rule, tag)
		}
		currentRoute.Store(s)
		tunnel.UpdateProxies(cfg.Proxies, cfg.Providers)
		tunnel.UpdateRules(cfg.Rules, cfg.SubRules, cfg.RuleProviders)
		tunnel.SetFindProcessMode(cfg.General.FindProcessMode)
		tunnel.OnRunning()
		local, remote := net.Pipe()
		done := make(chan struct{})
		go func() {
			defer close(done)
			tunnel.Tunnel.HandleTCPConn(remote, &M.Metadata{
				Type: M.TUN, NetWork: M.TCP, SrcIP: src.Addr(), SrcPort: src.Port(), DstIP: dst.Addr(), DstPort: dst.Port(),
			})
		}()
		_ = local.SetDeadline(time.Now().Add(5 * time.Second))
		data, err := io.ReadAll(local)
		_ = local.Close()
		if err != nil {
			t.Fatal(err)
		}
		if tc.want == "REJECT" && len(data) > 0 || tc.want != "REJECT" && string(data) != tc.want {
			t.Fatalf("uid=%d got response %q, want %s", tc.uid, data, tc.want)
		}
		select {
		case <-done:
		case <-time.After(3 * time.Second):
			t.Fatal("dispatch did not close")
		}
		select {
		case log := <-observed:
			t.Logf("%s response=%q", log, data)
			if log != fmt.Sprintf("[app-route] mihomo uid=%d rule=%s outbound=%s", tc.uid, tc.rule, tc.want) {
				t.Fatalf("unexpected log: %s", log)
			}
		default:
			t.Error("no route log")
		}
	}
}

type routePacket struct {
	src  net.Addr
	done chan struct{}
}

func (p routePacket) LocalAddr() net.Addr                         { return p.src }
func (p routePacket) Data() []byte                                { return []byte("udp") }
func (p routePacket) Drop()                                       { close(p.done) }
func (p routePacket) WriteBack(b []byte, _ net.Addr) (int, error) { return len(b), nil }

// Reuse the very same UDP source port after switching owner and after a
// reload. The old DIRECT mapping must never carry a newly blocked packet.
func TestAppRouteUDP(t *testing.T) {
	sink, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer sink.Close()
	src, dst := netip.MustParseAddrPort("172.19.0.1:41235"), sink.LocalAddr().(*net.UDPAddr).AddrPort()
	const appRules = "UID,10123,p_selected\n  - MATCH,DIRECT"
	t.Cleanup(func() { currentRoute.Store(nil); tunnel.OnSuspend() })
	var lastEpoch uint64
	for _, tc := range []struct {
		uid              int
		epoch            uint64
		rules, rule, tag string
	}{
		{10124, 11, appRules, "Match", "DIRECT"},
		{10123, 11, appRules, "UID[0]:OUTBOUND_UNAVAILABLE", "REJECT"},
		{-1, 11, appRules, "OWNER_UNAVAILABLE", "REJECT"},
		{10124, 12, appRules, "Match", "DIRECT"},
		// Neither a TCP-only final proxy nor a prior matched rule can fall
		// through to DIRECT (implicit, or via a later application rule).
		{10124, 13, "UID,10123,REJECT\n  - MATCH,p_http", "Match:OUTBOUND_UNAVAILABLE", "REJECT"},
		{10124, 14, "IP-CIDR,127.0.0.0/8,p_http,no-resolve\n  - UID,10124,DIRECT", "IPCIDR:OUTBOUND_UNAVAILABLE", "REJECT"},
		{10124, 15, "UID,10123,DIRECT", "NO_MATCH:OUTBOUND_UNAVAILABLE", "REJECT"},
		{10124, 16, "UID,10123,DIRECT\n  - MATCH,PASS\n  - MATCH,DIRECT", "Match:OUTBOUND_UNAVAILABLE", "REJECT"},
		// Removing the app rule must not revive an older NAT entry.
		{0, 17, "MATCH,DIRECT", "", "DIRECT"},
		{10124, 18, "UID,10124,REJECT\n  - MATCH,DIRECT", "UID[0]", "REJECT"},
		{0, 19, "IP-CIDR,127.0.0.0/8,REJECT,no-resolve\n  - MATCH,DIRECT", "", "REJECT"},
	} {
		if lastEpoch != 0 && lastEpoch != tc.epoch {
			currentRoute.Store(nil)
			tunnel.OnSuspend()
			executor.Shutdown()
		}
		lastEpoch = tc.epoch
		cfg, err := config.Parse([]byte("mode: rule\nfind-process-mode: always\nproxies:\n" +
			"  - {name: p_selected, type: socks5, server: 127.0.0.1, port: 10080, udp: false}\n" +
			"  - {name: p_http, type: http, server: 127.0.0.1, port: 10080}\n" +
			"rules:\n  - " + tc.rules + "\n"))
		if err != nil {
			t.Fatal(err)
		}
		tunnel.UpdateProxies(cfg.Proxies, cfg.Providers)
		tunnel.UpdateRules(cfg.Rules, cfg.SubRules, cfg.RuleProviders)
		tunnel.SetFindProcessMode(cfg.General.FindProcessMode)
		tunnel.OnRunning()
		s, err := makeRouteSession(cfg, true, tc.epoch)
		if err != nil {
			t.Fatal(err)
		}
		s.lookup = func(epoch uint64, proto int, local, remote netip.AddrPort) int {
			if tc.uid == 0 || epoch != tc.epoch || proto != 17 || local != src || remote != dst {
				t.Error("bad UDP tuple")
				return -1
			}
			return tc.uid
		}
		observed := make(chan string, 1)
		s.report = func(epoch uint64, uid int, rule, tag string, failure int, domain bool) {
			if failure != 0 || domain {
				t.Error("spurious dial failure or domain claim")
			}
			observed <- fmt.Sprintf("[app-route] mihomo uid=%d rule=%s outbound=%s", uid, rule, tag)
		}
		currentRoute.Store(s)
		done := make(chan struct{})
		tunnel.Tunnel.HandleUDPPacket(routePacket{net.UDPAddrFromAddrPort(src), done}, &M.Metadata{
			Type: M.TUN, NetWork: M.UDP, SrcIP: src.Addr(), SrcPort: src.Port(), DstIP: dst.Addr(), DstPort: dst.Port(), RawDstAddr: net.UDPAddrFromAddrPort(dst),
		})
		select {
		case <-done:
		case <-time.After(3 * time.Second):
			t.Fatal("UDP dispatch did not finish")
		}
		if tc.rule != "" {
			select {
			case log := <-observed:
				if log != fmt.Sprintf("[app-route] mihomo uid=%d rule=%s outbound=%s", tc.uid, tc.rule, tc.tag) {
					t.Errorf("epoch=%d unexpected log %s", tc.epoch, log)
				}
				t.Logf("UDP session=%d %s", tc.epoch, log)
			default:
				t.Fatal("no route decision for new UDP owner or session")
			}
		}
		deadline := 3 * time.Second
		if tc.tag == "REJECT" {
			deadline = 100 * time.Millisecond
		}
		_ = sink.SetReadDeadline(time.Now().Add(deadline))
		var data [4]byte
		n, _, err := sink.ReadFromUDP(data[:])
		if tc.tag == "DIRECT" {
			if err != nil || string(data[:n]) != "udp" {
				t.Fatalf("expected UDP delivery: %v", err)
			}
		} else if !os.IsTimeout(err) {
			t.Errorf("epoch=%d unexpected UDP delivery to direct sink: data=%q err=%v", tc.epoch, data[:n], err)
		}
	}
}

func TestAppRouteRequiresExactUID(t *testing.T) {
	for _, tc := range []struct {
		rule  string
		valid bool
	}{
		{"UID,10123,DIRECT", true},
		{"NOT,((UID,10123)),DIRECT", true},
		{"NOT,((OR,((UID,10123),(UID,10124)))),DIRECT", true},
		{"PROCESS-NAME,com.example.app,DIRECT", false},
		{"NOT,((PROCESS-NAME,com.example.app)),DIRECT", false},
		{"NOT,((OR,((UID,10123),(DOMAIN,example.org)))),DIRECT", false},
		{"NOT,((OR,((UID,10123),(PROCESS-NAME,com.example.app)))),DIRECT", false},
	} {
		cfg, err := config.Parse([]byte("mode: rule\nfind-process-mode: always\nrules:\n  - " + tc.rule + "\n"))
		if err != nil {
			t.Fatal(err)
		}
		session, err := makeRouteSession(cfg, true, 1)
		if tc.valid && (err != nil || !session.required) || !tc.valid && err == nil {
			t.Fatalf("unexpected result for %s: %v", tc.rule, err)
		}
	}
}

type failedRealityProxy struct {
	M.Proxy
	attempts chan M.NetWork
}

func (p failedRealityProxy) DialContext(context.Context, *M.Metadata) (M.Conn, error) {
	p.attempts <- M.TCP
	return nil, errors.New("connect error: REALITY authentication failed")
}

func (p failedRealityProxy) ListenPacketContext(context.Context, *M.Metadata) (M.PacketConn, error) {
	p.attempts <- M.UDP
	return nil, errors.New("REALITY authentication failed")
}

func TestAppRouteFailedRealityDial(t *testing.T) {
	cfg, err := config.Parse([]byte("mode: rule\nfind-process-mode: always\nproxies:\n" +
		"  - {name: p_selected, type: socks5, server: 127.0.0.1, port: 10080, udp: true}\n" +
		"rules:\n  - UID,10123,p_selected\n  - MATCH,REJECT\n"))
	if err != nil {
		t.Fatal(err)
	}
	session, err := makeRouteSession(cfg, true, 41)
	if err != nil {
		t.Fatal(err)
	}
	attempts := make(chan M.NetWork, 20)
	cfg.Proxies["p_selected"] = failedRealityProxy{cfg.Proxies["p_selected"], attempts}
	session.lookup = func(uint64, int, netip.AddrPort, netip.AddrPort) int { return 10123 }
	reports := make(chan string, 20)
	session.report = func(epoch uint64, uid int, rule, tag string, failure int, domain bool) {
		reports <- fmt.Sprintf("%d %d %s %s %d", epoch, uid, rule, tag, failure)
	}
	t.Cleanup(func() { currentRoute.Store(nil); tunnel.OnSuspend() })
	currentRoute.Store(session)
	tunnel.UpdateProxies(cfg.Proxies, cfg.Providers)
	tunnel.UpdateRules(cfg.Rules, cfg.SubRules, cfg.RuleProviders)
	tunnel.SetFindProcessMode(cfg.General.FindProcessMode)
	tunnel.OnRunning()
	src, dst := netip.MustParseAddrPort("127.0.0.1:41234"), netip.MustParseAddrPort("127.0.0.2:443")
	for _, network := range []M.NetWork{M.TCP, M.UDP} {
		m := &M.Metadata{Type: M.TUN, NetWork: network, SrcIP: src.Addr(), SrcPort: src.Port(), DstIP: dst.Addr(), DstPort: dst.Port()}
		done := make(chan struct{})
		if network == M.TCP {
			local, remote := net.Pipe()
			defer local.Close()
			go func() { defer close(done); tunnel.Tunnel.HandleTCPConn(remote, m) }()
		} else {
			m.RawDstAddr = net.UDPAddrFromAddrPort(dst)
			tunnel.Tunnel.HandleUDPPacket(routePacket{net.UDPAddrFromAddrPort(src), done}, m)
		}
		select {
		case <-done:
		case <-time.After(3 * time.Second):
			t.Fatal("authentication was retried")
		}
		if len(attempts) != 1 || <-attempts != network {
			t.Fatalf("expected one %v dial", network)
		}
		if len(reports) != 1 || <-reports != "41 10123 UID[0] p_selected 2" {
			t.Fatalf("missing or incorrect failure for %v", network)
		}
	}
}

func TestAppRouteIPv6BeforeSniff(t *testing.T) {
	defer currentRoute.Store(currentRoute.Load())
	for _, enabled := range []bool{false, true} {
		cfg, err := config.Parse([]byte(fmt.Sprintf("ipv6: %t\ndns: {ipv6: false}\n", enabled)))
		if err != nil {
			t.Fatal(err)
		}
		s, err := makeRouteSession(cfg, true, 9)
		if err != nil {
			t.Fatal(err)
		}
		currentRoute.Store(s)
		for _, network := range []M.NetWork{M.TCP, M.UDP} {
			for _, addr := range []string{"2001:db8::2", "192.0.2.1"} {
				m := &M.Metadata{Type: M.TUN, NetWork: network, DstIP: netip.MustParseAddr(addr), DstPort: 443}
				_, err = findAndroidOwner(m)
				blocked := m.DstIP.Is6() && !enabled
				if (err != nil) != blocked || (m.OwnerSession == 0) != blocked {
					t.Fatalf("ipv6=%t network=%v address=%s: wrong admission", enabled, network, addr)
				}
			}
		}
	}
}
