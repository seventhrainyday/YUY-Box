//go:build cmfa

package main

import (
	"context"
	"crypto/tls"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"sync/atomic"
	"testing"
	"time"

	N "github.com/metacubex/mihomo/common/net"
	"github.com/metacubex/mihomo/component/fakeip"
	"github.com/metacubex/mihomo/component/resolver"
	"github.com/metacubex/mihomo/component/sniffer"
	"github.com/metacubex/mihomo/config"
	M "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/dns"
	"github.com/metacubex/mihomo/tunnel"
	D "github.com/miekg/dns"
)

// Use the pinned resolver with a real UDP upstream. A negative response
// includes a cacheable SOA so it cannot accidentally pass as a TTL-zero test.
func localAddressDNS(t *testing.T, answer func(D.Question, net.Addr, uint16) (net.IP, bool)) *dns.Resolver {
	t.Helper()
	conn := udpSink(t)
	server := &D.Server{PacketConn: conn, Handler: D.HandlerFunc(func(w D.ResponseWriter, req *D.Msg) {
		q := req.Question[0]
		ip, reply := answer(q, w.RemoteAddr(), req.Id)
		if !reply {
			return
		}
		m := new(D.Msg).SetReply(req)
		header := D.RR_Header{Name: q.Name, Rrtype: q.Qtype, Class: D.ClassINET, Ttl: 120}
		switch {
		case ip == nil:
			header.Rrtype = D.TypeSOA
			m.Ns = []D.RR{&D.SOA{Hdr: header, Ns: "ns.example.com.", Mbox: "dns.example.com.", Minttl: 120}}
		case q.Qtype == D.TypeA:
			m.Answer = []D.RR{&D.A{Hdr: header, A: ip}}
		case q.Qtype == D.TypeAAAA:
			m.Answer = []D.RR{&D.AAAA{Hdr: header, AAAA: ip}}
		}
		_ = w.WriteMsg(m)
	})}
	ready := make(chan struct{})
	server.NotifyStartedFunc = func() { close(ready) }
	go func() { _ = server.ActivateAndServe() }()
	select {
	case <-ready:
	case <-time.After(3 * time.Second):
		t.Fatal("DNS server did not start")
	}
	t.Cleanup(func() { _ = server.Shutdown() })
	return dns.NewResolver(dns.Config{IPv6: true, IPv6Timeout: 20, DirectServer: []dns.NameServer{{Net: "udp", Addr: conn.LocalAddr().String()}}}).DirectResolver
}

func TestAppRouteFakeIPDNSRecovery(t *testing.T) {
	var v4, v6 atomic.Int32
	var first atomic.Value
	r := localAddressDNS(t, func(q D.Question, peer net.Addr, id uint16) (net.IP, bool) {
		if q.Qtype == D.TypeAAAA {
			v6.Add(1)
			return nil, true
		}
		key := fmt.Sprintf("%s/%d", peer, id)
		if v4.Add(1) == 1 {
			first.Store(key)
			return nil, false // drop the first A datagram
		}
		if first.Load() != key {
			t.Error("retransmission changed DNS connection or ID")
		}
		return net.IPv4(127, 0, 0, 1), true
	})
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	results := make(chan error, 6)
	for i := 0; i < cap(results); i++ {
		go func() {
			ips, err := r.LookupIP(ctx, "cdn.example.com")
			if err == nil && (len(ips) != 1 || ips[0].String() != "127.0.0.1") {
				err = fmt.Errorf("unexpected A results: %v", ips)
			}
			results <- err
		}()
	}
	for i := 0; i < cap(results); i++ {
		if err := <-results; err != nil {
			t.Error(err)
		}
	}
	if v4.Load() != 2 || v6.Load() == 0 {
		t.Fatalf("expected one shared retry plus AAAA, got %d A / %d AAAA", v4.Load(), v6.Load())
	}
}

func TestAppRouteFakeIPDNSFamilyChange(t *testing.T) {
	var v6 atomic.Int32
	r := localAddressDNS(t, func(q D.Question, _ net.Addr, _ uint16) (net.IP, bool) {
		if q.Qtype == D.TypeA || v6.Add(1) == 1 {
			return nil, true
		}
		time.Sleep(150 * time.Millisecond) // slower than the preference window
		return net.IPv6loopback, true
	})
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	if ips, err := r.LookupIPv6(ctx, "v6.example.com"); err == nil || len(ips) != 0 {
		t.Fatal("empty AAAA must not succeed")
	}
	ips, err := r.LookupIP(ctx, "v6.example.com")
	if err != nil || len(ips) != 1 || ips[0] != netip.IPv6Loopback() || v6.Load() != 2 {
		t.Fatalf("lost AAAA-only response: %v %v", ips, err)
	}
}

// Issue real TUN flows after switching to a fresh pool. Unmapped synthetic
// addresses must never become a DIRECT fallback, including the other core's
// IPv6 range and cases where the sniffer's negative cache would skip TLS.
func TestAppRouteFakeIPDirect(t *testing.T) {
	web := httptest.NewTLSServer(nil)
	defer web.Close()
	tlsConfig := web.Client().Transport.(*http.Transport).TLSClientConfig.Clone()
	tlsConfig.ServerName = "cdn.example.com"
	port := web.Listener.Addr().(*net.TCPAddr).AddrPort().Port()
	oldDirect, oldMapper, oldDisable := resolver.DirectHostResolver, resolver.DefaultHostMapper, resolver.DisableIPv6
	defer func() {
		currentRoute.Store(nil)
		tunnel.OnSuspend()
		tunnel.UpdateSniffer(nil)
		resolver.DirectHostResolver, resolver.DefaultHostMapper, resolver.DisableIPv6 = oldDirect, oldMapper, oldDisable
	}()
	resolver.DisableIPv6 = false
	pool, err := fakeip.New(fakeip.Options{IPNet: netip.MustParsePrefix("198.18.0.0/15"), Size: 8})
	if err != nil {
		t.Fatal(err)
	}
	activePool := dns.NewEnhancer(dns.EnhancerConfig{EnhancedMode: M.DNSFakeIP, FakeIPPool: pool})
	live := pool.Lookup(tlsConfig.ServerName)
	for _, tc := range []struct {
		name, ip                            string
		noSniff, noOverride, reject, mapped bool
		ordinary, redirHost                 bool
	}{
		{name: "ordinary without UID rules", ip: "198.18.1.20", ordinary: true},
		{name: "ordinary after disabling FakeIP", ip: "198.18.1.20", ordinary: true, redirHost: true},
		{name: "ordinary foreign IPv6 pool", ip: "2001:2::1", ordinary: true, redirHost: true},
		{name: "ordinary without sniffer", ip: "198.18.1.20", ordinary: true, redirHost: true, noSniff: true, reject: true},
		{name: "missing IPv4 mapping", ip: "198.18.1.20"},
		{name: "no active IPv6 pool", ip: "fc00::1234"},
		{name: "previous engine IPv6 pool", ip: "2001:2::1"},
		{name: "keep valid local mapping", ip: live.String(), noSniff: true, mapped: true},
		{name: "orphan without sniffer", ip: "198.18.1.20", noSniff: true, reject: true},
		{name: "orphan without override", ip: "198.18.1.20", noOverride: true, reject: true},
		{name: "foreign pool without override", ip: "2001:2::1", noOverride: true, reject: true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			var queries atomic.Int32
			resolver.DirectHostResolver = localAddressDNS(t, func(q D.Question, _ net.Addr, _ uint16) (net.IP, bool) {
				if q.Name != "cdn.example.com." {
					t.Errorf("unexpected name: %s", q.Name)
				}
				if q.Qtype == D.TypeAAAA {
					return nil, true
				}
				if queries.Add(1) == 1 && !tc.mapped {
					return nil, false
				}
				return net.IPv4(127, 0, 0, 1), true
			})
			resolver.DefaultHostMapper = activePool
			if tc.redirHost {
				resolver.DefaultHostMapper = dns.NewEnhancer(dns.EnhancerConfig{EnhancedMode: M.DNSMapping})
			}
			processMode, rules := "find-process-mode: always\n", "'UID,10123,DIRECT', 'MATCH,REJECT'"
			if tc.ordinary {
				processMode, rules = "", "'MATCH,DIRECT'"
			}
			raw := fmt.Sprintf("mode: rule\nipv6: true\n%s"+
				"sniffer: {enable: %t, override-destination: %t, sniff: {TLS: {ports: [%d]}}}\n"+
				"rules: [ 'IP-CIDR,198.18.0.0/15,REJECT,no-resolve', 'IP-CIDR6,fc00::/18,REJECT,no-resolve', 'IP-CIDR6,2001:2::/48,REJECT,no-resolve', %s ]\n", processMode, !tc.noSniff, !tc.noOverride, port, rules)
			cfg, err := config.Parse([]byte(raw))
			if err != nil {
				t.Fatal(err)
			}
			s, err := makeRouteSession(cfg, true, 19)
			if err != nil {
				t.Fatal(err)
			}
			dst := netip.AddrPortFrom(netip.MustParseAddr(tc.ip), port)
			s.lookup = func(_ uint64, _ int, _, remote netip.AddrPort) int {
				if tc.ordinary {
					t.Error("ordinary TUN flow unexpectedly requested a UID")
					return -1
				}
				if remote != dst {
					return -1
				}
				return 10123
			}
			decision := make(chan string, 1)
			s.report = func(_ uint64, _ int, _ string, tag string, _ int, _ bool) { decision <- tag }
			currentRoute.Store(s)
			sd, err := sniffer.NewDispatcher(cfg.Sniffer)
			if err != nil {
				t.Fatal(err)
			}
			m := &M.Metadata{Type: M.TUN, NetWork: M.TCP, SrcIP: netip.MustParseAddr("172.19.0.1"), SrcPort: 41237, DstIP: dst.Addr(), DstPort: port}
			// Seed the shared skip cache before the new Android session takes ownership.
			for i := 0; i < 6; i++ {
				a, b := net.Pipe()
				sd.TCPSniff(N.NewBufferedConn(N.NewCachedConn(a, []byte("invalid"))), m.Clone())
				a.Close()
				b.Close()
			}
			tunnel.UpdateSniffer(sd)
			tunnel.UpdateProxies(cfg.Proxies, cfg.Providers)
			tunnel.UpdateRules(cfg.Rules, cfg.SubRules, cfg.RuleProviders)
			tunnel.SetFindProcessMode(cfg.General.FindProcessMode)
			tunnel.OnRunning()
			local, remote := net.Pipe()
			done := make(chan struct{})
			go func() { defer close(done); tunnel.Tunnel.HandleTCPConn(remote, m) }()
			_ = local.SetDeadline(time.Now().Add(3 * time.Second))
			err = tls.Client(local, tlsConfig).Handshake()
			local.Close()
			select {
			case <-done:
			case <-time.After(4 * time.Second):
				t.Fatal("dispatch did not complete")
			}
			if tc.ordinary && (s.required || m.OwnerSession != s.epoch || m.Uid != 0 || len(decision) != 0) {
				t.Fatal("ordinary Android TUN needs the session epoch without owner lookup or an app rule")
			}
			if tc.reject {
				if err == nil || queries.Load() != 0 || len(decision) != 0 {
					t.Fatalf("orphan reached an outbound: %v, %d queries", err, queries.Load())
				}
				return
			}
			if err != nil || m.Host != tlsConfig.ServerName || m.DstIP.IsValid() || (!tc.ordinary && (len(decision) != 1 || <-decision != "DIRECT")) {
				t.Fatalf("expected DNS-backed DIRECT TLS: %v, host=%q, ip=%s", err, m.Host, m.DstIP)
			}
			want := int32(2)
			if tc.mapped {
				want = 1
			}
			if queries.Load() != want {
				t.Fatalf("unexpected A request count %d", queries.Load())
			}
		})
	}
}
