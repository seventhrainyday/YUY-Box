//go:build cmfa

package main

import (
	"fmt"
	"io"
	"net"
	"net/netip"
	"os"
	"testing"
	"time"

	"github.com/metacubex/mihomo/config"
	M "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/listener"
	LC "github.com/metacubex/mihomo/listener/config"
	"github.com/metacubex/mihomo/transport/socks5"
	"github.com/metacubex/mihomo/tunnel"
)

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
			pool := tunnel.FakeIPRange()
			if len(tun.Inet4Address) != 1 || !pool.Contains(tun.Inet4Address[0].Addr()) {
				t.Fatalf("expected pinned parser to use the fake-IP pool, got %v", tun.Inet4Address)
			}
			if err := configureAndroidTun(tun, true, 77); err != nil {
				t.Fatal(err)
			}
			if len(tun.Inet4Address) != 1 || tun.Inet4Address[0].String() != "172.19.0.1/30" || tunnel.FakeIPRange() != pool || tun.FileDescriptor != 77 {
				t.Fatalf("%s %s: wrong TUN address, fd or fake-IP range", mode, stack)
			}
			if configureAndroidTun(tun, true, 0) == nil || configureAndroidTun(tun, true, 78) == nil || configureAndroidTun(tun, false, 77) == nil {
				t.Fatal("accepted mismatched TUN")
			}
		}
	}
	var disabled LC.Tun
	if err := configureAndroidTun(&disabled, false, 0); err != nil || len(disabled.Inet4Address) != 0 {
		t.Fatal("changed proxy-only TUN")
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
		s.report = func(epoch uint64, uid int, rule, tag string) {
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

type routePacket struct{ src net.Addr }

func (p routePacket) LocalAddr() net.Addr                         { return p.src }
func (p routePacket) Data() []byte                                { return []byte("udp") }
func (p routePacket) Drop()                                       {}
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
	cfg, err := config.Parse([]byte("mode: rule\nfind-process-mode: always\nproxies:\n" +
		"  - {name: p_selected, type: socks5, server: 127.0.0.1, port: 10080, udp: false}\n" +
		"rules:\n  - UID,10123,p_selected\n  - MATCH,DIRECT\n"))
	if err != nil {
		t.Fatal(err)
	}
	tunnel.UpdateProxies(cfg.Proxies, cfg.Providers)
	tunnel.UpdateRules(cfg.Rules, cfg.SubRules, cfg.RuleProviders)
	tunnel.SetFindProcessMode(cfg.General.FindProcessMode)
	tunnel.OnRunning()
	t.Cleanup(func() { currentRoute.Store(nil); tunnel.OnSuspend() })
	for _, tc := range []struct {
		uid       int
		epoch     uint64
		rule, tag string
	}{
		{10124, 11, "Match", "DIRECT"},
		{10123, 11, "UID[0]:OUTBOUND_UNAVAILABLE", "REJECT"},
		{-1, 11, "OWNER_UNAVAILABLE", "REJECT"},
		{10124, 12, "Match", "DIRECT"},
	} {
		s, err := makeRouteSession(cfg, true, tc.epoch)
		if err != nil {
			t.Fatal(err)
		}
		s.lookup = func(epoch uint64, proto int, local, remote netip.AddrPort) int {
			if epoch != tc.epoch || proto != 17 || local != src || remote != dst {
				t.Error("bad UDP tuple")
				return -1
			}
			return tc.uid
		}
		observed := make(chan string, 1)
		s.report = func(epoch uint64, uid int, rule, tag string) {
			observed <- fmt.Sprintf("[app-route] mihomo uid=%d rule=%s outbound=%s", uid, rule, tag)
		}
		currentRoute.Store(s)
		tunnel.Tunnel.HandleUDPPacket(routePacket{net.UDPAddrFromAddrPort(src)}, &M.Metadata{
			Type: M.TUN, NetWork: M.UDP, SrcIP: src.Addr(), SrcPort: src.Port(), DstIP: dst.Addr(), DstPort: dst.Port(), RawDstAddr: net.UDPAddrFromAddrPort(dst),
		})
		select {
		case log := <-observed:
			if log != fmt.Sprintf("[app-route] mihomo uid=%d rule=%s outbound=%s", tc.uid, tc.rule, tc.tag) {
				t.Fatalf("unexpected log %s", log)
			}
			t.Logf("UDP session=%d %s", tc.epoch, log)
		case <-time.After(3 * time.Second):
			t.Fatal("no route decision for new UDP owner or session")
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
			t.Fatalf("UDP packet reached old DIRECT mapping: %v", err)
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
