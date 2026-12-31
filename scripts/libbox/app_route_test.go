package route

import (
	"bytes"
	"context"
	"crypto/tls"
	"errors"
	"net"
	"net/netip"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/urltest"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/protocol/group"
	"github.com/sagernet/sing-box/protocol/socks"
	R "github.com/sagernet/sing-box/route/rule"
	"github.com/sagernet/sing/common/bufio"
	"github.com/sagernet/sing/common/json"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
)

// Host tests use a deterministic Android owner and recording outbounds. The
// platform searcher, JSON decoder, router, rule matching and log writer are real.
type appTestPlatform struct {
	adapter.PlatformInterface
	owner   *adapter.ConnectionOwner
	request *adapter.FindConnectionOwnerRequest
}

func (p *appTestPlatform) UsePlatformConnectionOwnerFinder() bool { return true }
func (p *appTestPlatform) FindConnectionOwner(req *adapter.FindConnectionOwnerRequest) (*adapter.ConnectionOwner, error) {
	p.request = req
	return p.owner, nil
}

type appTestDNS struct{ adapter.DNSRouter }

func (appTestDNS) LookupReverseMapping(netip.Addr) (string, bool) { return "", false }

type appTestTransports struct {
	adapter.DNSTransportManager
	fakeIP adapter.FakeIPTransport
}

func (t appTestTransports) FakeIP() adapter.FakeIPTransport { return t.fakeIP }

type fakeIPTransport struct {
	adapter.FakeIPTransport
	store adapter.FakeIPStore
}

func (t fakeIPTransport) Store() adapter.FakeIPStore { return t.store }

type fakeIPMapping struct {
	adapter.FakeIPStore
	domain string
}

func (s fakeIPMapping) Contains(netip.Addr) bool         { return true }
func (s fakeIPMapping) Lookup(netip.Addr) (string, bool) { return s.domain, s.domain != "" }

type appTestExits struct {
	adapter.OutboundManager
	members map[string]adapter.Outbound
	sent    []string
	last    adapter.InboundContext
	udpNAT  *fakeIPNATPacketConn
	ipOnly  bool
}

func (o *appTestExits) Outbound(tag string) (adapter.Outbound, bool) {
	if member, ok := o.members[tag]; ok {
		return member, true
	}
	switch tag {
	case "direct", "p_selected", "p_default":
		return &appTestExit{tag: tag, exits: o}, true
	}
	return nil, false
}
func (o *appTestExits) Default() adapter.Outbound {
	outbound, _ := o.Outbound("p_default")
	return outbound
}

type appTestExit struct {
	adapter.Outbound
	tag   string
	exits *appTestExits
}

func (o *appTestExit) Tag() string { return o.tag }
func (o *appTestExit) Type() string {
	if o.tag == "direct" {
		return C.TypeDirect
	}
	return C.TypeVLESS
}
func (o *appTestExit) CanRouteAppDomain(string) bool { return !o.exits.ipOnly }
func (o *appTestExit) Network() []string             { return []string{N.NetworkTCP, N.NetworkUDP} }
func (o *appTestExit) NewConnection(_ context.Context, conn net.Conn, metadata adapter.InboundContext, _ N.CloseHandlerFunc) {
	defer conn.Close()
	o.exits.last = metadata
	o.exits.sent = append(o.exits.sent, o.tag)
}
func (o *appTestExit) NewPacketConnection(_ context.Context, conn N.PacketConn, metadata adapter.InboundContext, _ N.CloseHandlerFunc) {
	o.exits.udpNAT, _ = conn.(*fakeIPNATPacketConn)
	o.exits.last = metadata
	o.exits.sent = append(o.exits.sent, o.tag)
}

type appTestFixture struct {
	r        *Router
	platform appTestPlatform
	exits    appTestExits
	logs     bytes.Buffer
	meta     adapter.InboundContext
}

func newAppTest(t *testing.T, rules, network string) *appTestFixture {
	t.Helper()
	f := &appTestFixture{}
	f.meta = adapter.InboundContext{InboundType: C.TypeTun, Inbound: "tun-in", Network: network,
		Source: M.ParseSocksaddr("192.0.2.1:12345"), Destination: M.ParseSocksaddr("198.51.100.2:443")}
	f.platform.owner = &adapter.ConnectionOwner{UserId: 10123, AndroidPackageNames: []string{"com.example.app"}}
	factory, err := log.New(log.Options{Context: t.Context(), BaseTime: time.Now(), DefaultWriter: &f.logs,
		Options: option.LogOptions{Level: "info", DisableColor: true}})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { factory.Close() })
	if err := factory.Start(); err != nil {
		t.Fatal(err)
	}
	var parsed []option.Rule
	if err := json.Unmarshal([]byte("["+rules+"]"), &parsed); err != nil {
		t.Fatal(err)
	}
	f.r = &Router{ctx: t.Context(), logger: factory.NewLogger("router"), dns: appTestDNS{},
		dnsTransport: appTestTransports{}, processSearcher: newPlatformSearcher(&f.platform), outbound: &f.exits}
	if err := f.r.Initialize(parsed, nil); err != nil {
		t.Fatal(err)
	}
	return f
}

func (f *appTestFixture) route(t *testing.T) error {
	t.Helper()
	if f.meta.Network == N.NetworkTCP {
		conn, peer := net.Pipe()
		defer conn.Close()
		defer peer.Close()
		return f.r.routeConnection(t.Context(), conn, f.meta, nil)
	}
	conn, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	return f.r.routePacketConnection(t.Context(), bufio.NewPacketConn(conn), f.meta, nil)
}

func TestYuyAppRoute(t *testing.T) {
	for network, protocol := range map[string]int32{N.NetworkTCP: 6, N.NetworkUDP: 17} {
		for _, tc := range []struct{ rule, kind, target string }{
			{`{"package_name":"com.example.app","outbound":"p_selected"}`, "PACKAGE", "p_selected"},
			{`{"package_name":"com.example.app","outbound":"direct"}`, "PACKAGE", "direct"},
			{`{"package_name":"com.example.app","action":"reject"}`, "PACKAGE", "block"},
			{`{"user_id":[10123],"outbound":"p_selected"}`, "UID", "p_selected"},
		} {
			t.Run(network+"/"+tc.kind+"/"+tc.target, func(t *testing.T) {
				f := newAppTest(t, tc.rule, network)
				if err := f.r.ValidateRuleActions(); err != nil {
					t.Fatal(err)
				}
				err := f.route(t)
				if tc.target == "block" {
					if !R.IsRejected(err) || len(f.exits.sent) != 0 {
						t.Fatalf("not blocked: %v %v", err, f.exits.sent)
					}
				} else if err != nil || strings.Join(f.exits.sent, ",") != tc.target {
					t.Fatalf("wrong exit: %v %v", err, f.exits.sent)
				}
				want := adapter.FindConnectionOwnerRequest{IpProtocol: protocol, SourceAddress: "192.0.2.1", SourcePort: 12345,
					DestinationAddress: "198.51.100.2", DestinationPort: 443}
				if f.platform.request == nil || *f.platform.request != want {
					t.Fatalf("owner lookup: %+v", f.platform.request)
				}
				if !strings.Contains(f.logs.String(), "[app-route] engine=sing-box package=com.example.app uid=10123 rule="+tc.kind+"[0] outbound="+tc.target+" network="+network) {
					t.Fatal(f.logs.String())
				}
				t.Log(strings.TrimSpace(f.logs.String()))
				// Reuse the tuple immediately with an unrelated app. Never reuse an old owner.
				f.platform.owner = &adapter.ConnectionOwner{UserId: 10124, AndroidPackageNames: []string{"com.example.other"}}
				f.logs.Reset()
				f.exits.sent = nil
				if err := f.route(t); err != nil || strings.Join(f.exits.sent, ",") != "p_default" || !strings.Contains(f.logs.String(), "package=com.example.other uid=10124 rule=Match outbound=p_default") || strings.Contains(f.logs.String(), "rule="+tc.kind) {
					t.Fatalf("unrelated app: %v %v %s", err, f.exits.sent, f.logs.String())
				}
				t.Log(strings.TrimSpace(f.logs.String()))
			})
		}
	}
}

func TestYuyAppRoutePackageLogLabel(t *testing.T) {
	if packageLogLabel(nil) != "<unknown>" || packageLogLabel([]string{""}) != "<unknown>" ||
		packageLogLabel([]string{"com.example.app"}) != "com.example.app" {
		t.Fatal("incorrect package attribution")
	}
	packages := make([]string, 64)
	for i := range packages {
		packages[i] = "com.example.shared"
	}
	if packageLogLabel(packages) != "<shared> count=64" || packages[63] != "com.example.shared" {
		t.Fatal("log summary must not enumerate packages or truncate routing inputs")
	}
}

func TestYuyAppRouteSharedUID(t *testing.T) {
	f := newAppTest(t, `{"user_id":[10123],"outbound":"p_selected"}`, N.NetworkTCP)
	f.platform.owner.AndroidPackageNames = []string{"com.example.one", "com.example.two"}
	if err := f.route(t); err != nil || !strings.Contains(f.logs.String(), "package=<shared> uid=10123 rule=UID[0] outbound=p_selected") {
		t.Fatalf("shared UID: %v %s", err, f.logs.String())
	}
}

func TestYuyFakeIPStaleMapping(t *testing.T) {
	for _, network := range []string{N.NetworkTCP, N.NetworkUDP} {
		f := newAppTest(t, `{"package_name":"com.example.app","outbound":"direct"}`, network)
		f.meta.Destination = M.ParseSocksaddr("198.18.0.10:443")
		store := &fakeIPMapping{}
		f.r.dnsTransport = appTestTransports{fakeIP: fakeIPTransport{store: store}}
		if f.r.PreMatch(f.meta, nil).Action != adapter.PreMatchReject || f.route(t) != errMissingFakeIP || len(f.exits.sent) != 0 {
			t.Fatalf("%s stale FakeIP must be rejected before app routes", network)
		}
		if !strings.Contains(f.logs.String(), "missing fakeip record in persistent cache") || strings.Contains(f.logs.String(), f.meta.Destination.Addr.String()) {
			t.Fatal("missing or unsafe stale mapping diagnostic")
		}
		store.domain = "recovered.example.org"
		metadata := f.meta
		if err := f.r.prepareMatchMetadata(t.Context(), &metadata); err != nil || !metadata.FakeIP || metadata.Destination.Fqdn != store.domain {
			t.Fatalf("%s valid mapping not restored: %v", network, err)
		}
		if err := f.route(t); err != nil || strings.Join(f.exits.sent, ",") != "direct" {
			t.Fatalf("%s valid mapping failed to match the app rule: %v", network, err)
		}
	}
}

// 1.14.12 canonicalizes the host for rule matching. A restored mixed-case
// FQDN should still hit the first rule, without changing the owner lookup.
func TestYuyFakeIPDomainRuleBeforePackage(t *testing.T) {
	for _, network := range []string{N.NetworkTCP, N.NetworkUDP} {
		f := newAppTest(t, `{"domain_suffix":"example.org","outbound":"p_selected"},
			{"package_name":"com.example.app","outbound":"direct"}`, network)
		f.meta.Destination = M.ParseSocksaddr("198.18.0.10:443")
		store := &fakeIPMapping{domain: "Video.Example.ORG."}
		f.r.dnsTransport = appTestTransports{fakeIP: fakeIPTransport{store: store}}
		if err := f.route(t); err != nil || strings.Join(f.exits.sent, ",") != "p_selected" ||
			!strings.Contains(f.logs.String(), "rule=Other outbound=p_selected") {
			t.Fatalf("%s did not match restored FQDN: %v %s", network, err, f.logs.String())
		}
		if f.platform.request == nil || f.platform.request.DestinationAddress != "198.18.0.10" {
			t.Fatal("owner lookup must use the original FakeIP")
		}
		store.domain = "NotExample.ORG."
		f.logs.Reset()
		if err := f.route(t); err != nil || strings.Join(f.exits.sent, ",") != "p_selected,direct" ||
			!strings.Contains(f.logs.String(), "rule=PACKAGE[1] outbound=direct") {
			t.Fatalf("%s suffix crossed a label boundary: %v %s", network, err, f.logs.String())
		}
	}
}

func TestYuyAppRouteFailClosed(t *testing.T) {
	for _, network := range []string{N.NetworkTCP, N.NetworkUDP} {
		f := newAppTest(t, `{"package_name":"com.example.app","invert":true,"outbound":"direct"}`, network)
		for _, owner := range []*adapter.ConnectionOwner{nil, {UserId: -1}, {UserId: 0}, {UserId: 10123}} {
			f.platform.owner = owner
			if f.r.PreMatch(f.meta, nil).Action != adapter.PreMatchReject || f.route(t) != errAppOwner || len(f.exits.sent) != 0 {
				t.Fatalf("%s invalid owner passed: %+v", network, owner)
			}
		}
		if !strings.Contains(f.logs.String(), "owner unavailable") || strings.Contains(f.logs.String(), "outbound=") {
			t.Fatal(f.logs.String())
		}
		f = newAppTest(t, `{"user_id":10123,"action":"reject"}`, network)
		if f.r.PreMatch(f.meta, nil).Action != adapter.PreMatchReject || !strings.Contains(f.logs.String(), "uid=10123 rule=UID[0] outbound=block") {
			t.Fatal(f.logs.String())
		}
	}
	f := newAppTest(t, `{"user_id":10123,"outbound":"absent"}`, N.NetworkTCP)
	if f.r.ValidateRuleActions() == nil || f.route(t) == nil || len(f.exits.sent) != 0 || strings.Contains(f.logs.String(), "[app-route]") {
		t.Fatal("missing outbound accepted or logged as a hit")
	}
	f = newAppTest(t, `{"port":443,"outbound":"direct"},{"user_id":10123,"outbound":"p_selected"}`, N.NetworkTCP)
	if f.route(t) != nil || strings.Join(f.exits.sent, ",") != "direct" || !strings.Contains(f.logs.String(), "rule=Other outbound=direct") {
		t.Fatal("wrong priority or false app hit")
	}
	f = newAppTest(t, `{"user_id":1010123,"outbound":"p_selected"}`, N.NetworkTCP)
	if f.route(t) != nil || strings.Join(f.exits.sent, ",") != "p_default" {
		t.Fatal("incorrect work profile match")
	}
	f.platform.owner = &adapter.ConnectionOwner{UserId: 1010123}
	if f.route(t) != nil || strings.Join(f.exits.sent, ",") != "p_default,p_selected" {
		t.Fatal("full Android UID did not match")
	}
}

func TestYuyAppRouteNoGuardForOtherRoutes(t *testing.T) {
	f := newAppTest(t, `{"port":443,"outbound":"direct"}`, N.NetworkTCP)
	f.r.processSearcher = nil
	if err := f.route(t); err != nil || strings.Join(f.exits.sent, ",") != "direct" || f.platform.request != nil || strings.Contains(f.logs.String(), "[app-route]") {
		t.Fatal("no-app configuration required an owner", err)
	}
	f = newAppTest(t, `{"user_id":10123,"outbound":"p_selected"}`, N.NetworkTCP)
	f.r.processSearcher = nil
	if err := f.route(t); err != errAppOwner || len(f.exits.sent) != 0 {
		t.Fatal("missing finder must block TUN", err)
	}
	f.meta.InboundType = C.TypeMixed
	if err := f.route(t); err != nil || strings.Join(f.exits.sent, ",") != "p_default" {
		t.Fatal("TUN guard leaked into other inbounds", err)
	}
}

// Feed actual ClientHello / Host bytes through sniff and the rule engine. The
// application has a real CDN address, exactly as with DNS geosite-cn -> direct.
func TestYuyAppRouteSniffedProxyTarget(t *testing.T) {
	const pkg = `{"package_name":"com.example.app","outbound":"p_selected"}`
	for _, tc := range []struct {
		name, rule, host, outbound string
		http, domain               bool
	}{
		{"tls-package", pkg, "iplark.com", "p_selected", false, true},
		{"http-uid", `{"user_id":10123,"outbound":"p_selected"}`, "CDN.Example.org.:8443", "p_selected", true, true},
		{"direct", `{"package_name":"com.example.app","outbound":"direct"}`, "iplark.com", "direct", false, false},
		{"reject", `{"package_name":"com.example.app","action":"reject"}`, "iplark.com", "block", false, false},
		{"other-application", `{"user_id":10124,"outbound":"p_selected"}`, "iplark.com", "p_default", false, false},
		{"earlier-ip-rule", `{"ip_cidr":"198.51.100.0/24","outbound":"p_default"},` + pkg, "iplark.com", "p_default", false, false},
		{"no-sni", pkg, "198.51.100.2", "p_selected", false, false},
		{"control-host", pkg, "v1.mux.cool", "p_selected", true, false},
		{"invalid-host", pkg, "bad..example.org", "p_selected", true, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			f := newAppTest(t, `{"action":"sniff","timeout":"2s"},`+tc.rule, N.NetworkTCP)
			f.meta.Domain = "stale-reverse.example.org"
			f.meta.DestinationAddresses = []netip.Addr{f.meta.Destination.Addr}
			conn, peer := net.Pipe()
			defer conn.Close()
			defer peer.Close()
			done := make(chan struct{})
			go func() {
				defer close(done)
				peer.SetDeadline(time.Now().Add(3 * time.Second))
				if tc.http {
					peer.Write([]byte("GET / HTTP/1.1\r\nHost: " + tc.host + "\r\n\r\n"))
				} else {
					// The recording outbound closes the pipe after the first flight.
					_ = tls.Client(peer, &tls.Config{ServerName: tc.host}).HandshakeContext(t.Context())
				}
			}()
			err := f.r.routeConnection(t.Context(), conn, f.meta, nil)
			conn.Close()
			<-done
			if f.platform.request == nil || f.platform.request.DestinationAddress != f.meta.Destination.AddrString() {
				t.Fatal("socket lookup did not use original IP")
			}
			if tc.outbound == "block" {
				if !R.IsRejected(err) || len(f.exits.sent) != 0 {
					t.Fatal("reject sent traffic")
				}
				return
			}
			if err != nil || strings.Join(f.exits.sent, ",") != tc.outbound {
				t.Fatalf("wrong exit: %v %v", err, f.exits.sent)
			}
			m := f.exits.last
			if m.Protocol != C.ProtocolTLS && m.Protocol != C.ProtocolHTTP {
				t.Fatal("payload was not sniffed")
			}
			kind := "ip"
			if tc.domain {
				kind = "domain"
				want := "iplark.com"
				if tc.http {
					want = "cdn.example.org"
				}
				if m.Destination != (M.Socksaddr{Fqdn: want, Port: f.meta.Destination.Port}) ||
					m.RouteOriginalDestination != f.meta.Destination || len(m.DestinationAddresses) != 0 {
					t.Fatal("proxy retained the CDN IP, used the Host port or lost the original address")
				}
			} else if m.Destination != f.meta.Destination || m.RouteOriginalDestination.IsValid() {
				t.Fatal("unexpected address override")
			}
			if !strings.Contains(f.logs.String(), " destination="+kind) || strings.Contains(f.logs.String(), tc.host) {
				t.Fatal("app-route must only record the destination kind")
			}
		})
	}
}

type appTestMemberSwitch struct {
	adapter.ConnectionTracker
	update func()
}

func (s *appTestMemberSwitch) RoutedConnection(_ context.Context, conn net.Conn, _ adapter.InboundContext, _ adapter.Rule, _ adapter.Outbound) net.Conn {
	s.update()
	return conn
}

func (s *appTestMemberSwitch) RoutedPacketConnection(_ context.Context, conn N.PacketConn, _ adapter.InboundContext, _ adapter.Rule, _ adapter.Outbound) N.PacketConn {
	s.update()
	return conn
}

type appTestDialRecorder struct {
	adapter.ConnectionManager
	exits *appTestExits
}

func (d *appTestDialRecorder) NewConnection(_ context.Context, dialer N.Dialer, conn net.Conn, metadata adapter.InboundContext, onClose N.CloseHandlerFunc) {
	defer conn.Close()
	d.exits.last = metadata
	d.exits.sent = append(d.exits.sent, dialer.(adapter.Outbound).Tag())
	if onClose != nil {
		onClose(nil)
	}
}

func (d *appTestDialRecorder) NewPacketConnection(_ context.Context, dialer N.Dialer, conn N.PacketConn, metadata adapter.InboundContext, onClose N.CloseHandlerFunc) {
	d.exits.udpNAT, _ = conn.(*fakeIPNATPacketConn)
	d.exits.last = metadata
	d.exits.sent = append(d.exits.sent, dialer.(adapter.Outbound).Tag())
	if onClose != nil {
		onClose(nil)
	}
}

func newAppSOCKSGroup(t *testing.T, network string, tags []string) (*appTestFixture, *group.URLTest, *urltest.HistoryStorage) {
	t.Helper()
	f := newAppTest(t, `{"package_name":"com.example.app","outbound":"auto"}`, network)
	f.meta.SniffedHost = "cdn.example.org"
	f.meta.DestinationAddresses = []netip.Addr{f.meta.Destination.Addr}
	f.r.connection = &appTestDialRecorder{exits: &f.exits}
	f.exits.members = make(map[string]adapter.Outbound)
	history := urltest.NewHistoryStorage()
	ctx := service.ContextWithPtr(t.Context(), history)
	ctx = service.ContextWith[adapter.OutboundManager](ctx, &f.exits)
	for _, version := range []string{"4", "4a", "5"} {
		tag := "socks" + version
		member, err := socks.NewOutbound(ctx, f.r, f.r.logger, tag, option.SOCKSOutboundOptions{
			ServerOptions: option.ServerOptions{Server: "127.0.0.1", ServerPort: 1080}, Version: version,
		})
		if err != nil {
			t.Fatal(err)
		}
		f.exits.members[tag] = member
	}
	selector, err := group.NewURLTest(ctx, f.r, f.r.logger, "auto", option.URLTestOutboundOptions{Outbounds: tags})
	if err != nil {
		t.Fatal(err)
	}
	auto := selector.(*group.URLTest)
	f.exits.members["auto"] = auto
	// Start only the selector. No scheduled probes or external connections.
	if err := auto.Start(adapter.StartStateStart, nil); err != nil {
		t.Fatal(err)
	}
	return f, auto, history
}

// Use real SOCKS outbounds and the native URLTest selection algorithm. Change
// the winning member between resolving the route and dispatching the dial.
func TestYuyAppRouteURLTestSOCKS(t *testing.T) {
	tags := []string{"socks5", "direct", "socks4a", "socks4"}
	f, auto, history := newAppSOCKSGroup(t, N.NetworkTCP, tags)
	f.meta.Protocol = C.ProtocolTLS
	for i, tag := range tags {
		next := tags[(i+1)%len(tags)]
		f.r.trackers = []adapter.ConnectionTracker{&appTestMemberSwitch{update: func() {
			history.DeleteURLTestHistory(tag)
			history.StoreURLTestHistory(next, &adapter.URLTestHistory{Delay: 1})
			auto.PerformUpdateCheck()
		}}}
		f.exits.sent = nil
		if err := f.route(t); err != nil || strings.Join(f.exits.sent, ",") != tag || auto.Selected(N.NetworkTCP).Tag() != next {
			t.Fatalf("member change %s -> %s affected the current dial: %v %v", tag, next, err, f.exits.sent)
		}
		m := f.exits.last
		if tag == "direct" || tag == "socks4" {
			if m.Destination != f.meta.Destination || m.RouteOriginalDestination.IsValid() || len(m.DestinationAddresses) != 1 {
				t.Fatalf("%s must retain the original address", tag)
			}
		} else if m.Destination != M.ParseSocksaddr("cdn.example.org:443") || m.RouteOriginalDestination != f.meta.Destination || len(m.DestinationAddresses) != 0 {
			t.Fatalf("%s must use the sniffed domain", tag)
		}
	}
}

func TestYuyAppRouteURLTestSOCKSUDP(t *testing.T) {
	// TCP probe results must never make a SOCKS4/4a server a UDP relay.
	f, auto, history := newAppSOCKSGroup(t, N.NetworkUDP, []string{"socks4", "socks4a", "socks5", "direct"})
	f.meta.Protocol = C.ProtocolQUIC
	history.StoreURLTestHistory("socks4a", &adapter.URLTestHistory{Delay: 1})
	auto.PerformUpdateCheck()
	if auto.Selected(N.NetworkTCP).Tag() != "socks4a" || auto.Selected(N.NetworkUDP).Tag() != "socks5" {
		t.Fatal("SOCKS group did not separate TCP and UDP capabilities")
	}
	f.r.trackers = []adapter.ConnectionTracker{&appTestMemberSwitch{update: func() {
		history.StoreURLTestHistory("direct", &adapter.URLTestHistory{Delay: 2})
		auto.PerformUpdateCheck()
	}}}
	if err := f.route(t); err != nil || strings.Join(f.exits.sent, ",") != "socks5" ||
		f.exits.last.Destination != M.ParseSocksaddr("cdn.example.org:443") || f.exits.udpNAT == nil {
		t.Fatalf("current QUIC flow must retain the chosen SOCKS5 relay and domain: %v %v", err, f.exits.sent)
	}
	if err := f.route(t); err != nil || strings.Join(f.exits.sent, ",") != "socks5,direct" ||
		f.exits.last.Destination != f.meta.Destination || f.exits.udpNAT != nil {
		t.Fatalf("new QUIC flow must use the new DIRECT member and original IP: %v %v", err, f.exits.sent)
	}
	f, _, _ = newAppSOCKSGroup(t, N.NetworkUDP, []string{"socks4", "socks4a"})
	if err := f.route(t); err == nil || !strings.Contains(err.Error(), "UDP is not supported by outbound: auto") ||
		len(f.exits.sent) != 0 || strings.Contains(f.logs.String(), "[app-route]") {
		t.Fatalf("TCP-only group must fail without a false app match or fallback: %v", err)
	}
}

func TestYuyAppRouteSOCKSUDPOptions(t *testing.T) {
	f := newAppTest(t, `{"user_id":10123,"outbound":"p_selected"}`, N.NetworkUDP)
	for _, tc := range []struct {
		version    string
		uot, valid bool
	}{
		{"4", false, false}, {"4a", false, false}, {"5", false, true},
		{"4", true, false}, {"4a", true, true}, {"5", true, true},
	} {
		member, err := socks.NewOutbound(t.Context(), f.r, f.r.logger, "exit", option.SOCKSOutboundOptions{
			ServerOptions: option.ServerOptions{Server: "127.0.0.1", ServerPort: 1080}, Version: tc.version,
			Network: N.NetworkUDP, UDPOverTCP: &option.UDPOverTCPOptions{Enabled: tc.uot},
		})
		if tc.valid != (err == nil) || tc.valid && strings.Join(member.Network(), ",") != N.NetworkUDP {
			t.Fatalf("SOCKS%s UDP over TCP=%v: %v", tc.version, tc.uot, err)
		}
	}
}

func TestYuyAppRouteQUICDestination(t *testing.T) {
	for _, ipOnly := range []bool{false, true} {
		f := newAppTest(t, `{"package_name":"com.example.app","outbound":"p_selected"}`, N.NetworkUDP)
		f.meta.Destination = M.ParseSocksaddr("[2001:db8::8]:443")
		f.meta.Protocol, f.meta.Domain, f.meta.SniffedHost = C.ProtocolQUIC, "iplark.com", "iplark.com"
		f.exits.ipOnly = ipOnly
		if err := f.route(t); err != nil {
			t.Fatal(err)
		}
		m, nat := f.exits.last, f.exits.udpNAT
		if ipOnly {
			if m.Destination != f.meta.Destination || nat != nil {
				t.Fatal("packetaddr requires IP")
			}
			continue
		}
		if m.Destination != M.ParseSocksaddr("iplark.com:443") || m.FakeIP || nat == nil ||
			nat.rewriteReadDestination(f.meta.Destination) != m.Destination ||
			nat.rewriteWriteDestination(M.ParseSocksaddr("[2001:db8::9]:443")) != f.meta.Destination {
			t.Fatal("QUIC must send the domain and map a different CDN reply back to the original TUN address")
		}
	}
}

type stalledAppDialer struct {
	*appTestExit
	ctx     context.Context
	succeed bool
	setup   time.Duration
}

func (d *stalledAppDialer) ListenPacket(ctx context.Context, dest M.Socksaddr) (net.PacketConn, error) {
	d.ctx = ctx
	if d.succeed {
		select {
		case <-time.After(d.setup):
		case <-ctx.Done():
			return nil, ctx.Err()
		}
		return &testQUICPacket{}, nil
	}
	<-ctx.Done()
	return nil, ctx.Err()
}
func (d *stalledAppDialer) DialContext(ctx context.Context, network string, dest M.Socksaddr) (net.Conn, error) {
	d.ctx = ctx
	<-ctx.Done()
	return nil, ctx.Err()
}

type testQUICPacket struct{ net.PacketConn }

func (*testQUICPacket) Close() error { return nil }

type testQUICInbound struct {
	N.PacketConn
	failure error
	onReady func()
}

func (*testQUICInbound) Close() error                       { return nil }
func (p *testQUICInbound) HandshakeFailure(err error) error { p.failure = err; return nil }
func (p *testQUICInbound) HandshakeSuccess() error {
	p.onReady()
	return net.ErrClosed // End this fixture before starting the packet copy loops.
}

func TestYuyAppRouteQUICDialBudget(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		m := NewConnectionManager(t.Context(), log.NewNOPFactory().Logger())
		meta := adapter.InboundContext{InboundType: C.TypeTun, Network: N.NetworkUDP, Protocol: C.ProtocolQUIC, Destination: M.ParseSocksaddr("cdn.example.org:443")}
		d := &stalledAppDialer{appTestExit: &appTestExit{tag: "p_selected"}}
		if m.quicDialBudget(d) != 2500*time.Millisecond {
			t.Fatal("cold start must allow a delayed handshake")
		}
		m.urlTestHistory = urltest.NewHistoryStorage()
		for _, tc := range []struct {
			tag       string
			delay     uint16
			age, want time.Duration
		}{
			{"other", 50, 0, 2500 * time.Millisecond},
			{d.tag, 0, 0, 2500 * time.Millisecond},
			{d.tag, 20, 6 * time.Minute, 2500 * time.Millisecond},
			{d.tag, 20, -time.Minute, 2500 * time.Millisecond},
			{d.tag, 65535, 0, 4 * time.Second},
			{d.tag, 200, 0, 1500 * time.Millisecond},
		} {
			m.urlTestHistory.StoreURLTestHistory(tc.tag, &adapter.URLTestHistory{Time: time.Now().Add(-tc.age), Delay: tc.delay})
			if got := m.quicDialBudget(d); got != tc.want {
				t.Fatalf("delay=%d age=%v budget=%v want=%v", tc.delay, tc.age, got, tc.want)
			}
		}
		for _, connect := range []bool{false, true} {
			meta.UDPConnect = connect
			in := &testQUICInbound{}
			d := &stalledAppDialer{appTestExit: &appTestExit{tag: "p_selected"}}
			closed := 0
			start := time.Now()
			m.NewPacketConnection(t.Context(), d, in, meta, func(error) { closed++ })
			if elapsed := time.Since(start); elapsed != 1500*time.Millisecond || !errors.Is(in.failure, context.DeadlineExceeded) || closed != 1 {
				t.Fatalf("no timely failure to TUN: elapsed=%v failure=%v closed=%d", elapsed, in.failure, closed)
			}
		}
		meta.UDPConnect = false
		// An otherwise healthy high-latency setup exceeds the old 1.5s limit.
		m.urlTestHistory.StoreURLTestHistory(d.tag, &adapter.URLTestHistory{Time: time.Now(), Delay: 1100})
		d.succeed, d.setup = true, 3*time.Second
		if got := m.quicDialBudget(d); got != 3300*time.Millisecond {
			t.Fatalf("wrong high-latency dial budget: %v", got)
		}
		ready := false
		in := &testQUICInbound{onReady: func() {
			time.Sleep(6 * time.Second)
			ready = d.ctx.Err() == nil
		}}
		m.NewPacketConnection(t.Context(), d, in, meta, nil)
		if !ready || d.ctx.Err() == nil {
			t.Fatal("healthy flow must stay live until close")
		}
		for _, change := range []func(*adapter.InboundContext){
			func(v *adapter.InboundContext) { v.Network = N.NetworkTCP },
			func(v *adapter.InboundContext) { v.InboundType = C.TypeSOCKS },
			func(v *adapter.InboundContext) { v.Protocol = "" },
			func(v *adapter.InboundContext) { v.Destination.Port = 8443 },
		} {
			other := meta
			change(&other)
			if isVLESSQUIC(d, other) {
				t.Fatal("unrelated flow received HTTP/3 dial deadline")
			}
		}
		d.tag = "direct"
		if isVLESSQUIC(d, meta) {
			t.Fatal("DIRECT must keep its own dial policy")
		}
	})
}
