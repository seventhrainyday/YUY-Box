package route

import (
	"context"
	"crypto/tls"
	"io"
	"net"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-vmess/vless"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

// Carry the router's actual destination in a real VLESS request. A recording
// metadata fixture alone cannot prove what the peer receives on the wire.
type responseTestVLESS struct {
	adapter.Outbound
	client *vless.Client
	stream net.Conn
}

func (*responseTestVLESS) Tag() string                   { return "p_selected" }
func (*responseTestVLESS) Type() string                  { return C.TypeVLESS }
func (*responseTestVLESS) Network() []string             { return []string{N.NetworkTCP} }
func (*responseTestVLESS) CanRouteAppDomain(string) bool { return true }
func (d *responseTestVLESS) DialContext(_ context.Context, _ string, dest M.Socksaddr) (net.Conn, error) {
	return d.client.DialEarlyConn(d.stream, dest)
}

func responseFixture(t *testing.T, sniff bool) (*appTestFixture, net.Conn, net.Conn) {
	t.Helper()
	rules := `{"package_name":"com.example.app","outbound":"p_selected"}`
	if sniff {
		rules = `{"action":"sniff","timeout":"2s"},` + rules
	}
	f := newAppTest(t, rules, N.NetworkTCP)
	if !sniff {
		f.meta.Protocol, f.meta.SniffedHost = C.ProtocolTLS, "cdn.example.org"
	}
	f.r.connection = NewConnectionManager(t.Context(), f.r.logger)
	client, err := vless.NewClient("fixture", "", log.NewNOPFactory().Logger())
	if err != nil {
		t.Fatal(err)
	}
	local, remote := net.Pipe()
	f.exits.members = map[string]adapter.Outbound{"p_selected": &responseTestVLESS{client: client, stream: local}}
	t.Cleanup(func() { local.Close(); remote.Close() })
	in, browser := net.Pipe()
	t.Cleanup(func() { in.Close(); browser.Close() })
	go func() {
		if err := f.r.routeConnection(t.Context(), in, f.meta, nil); err != nil {
			t.Error("route failed:", err)
		}
	}()
	return f, browser, remote
}

func TestYuyAppRouteVLESSNoTLSResponse(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		f, browser, peer := responseFixture(t, true)
		// The real browser TLS ClientHello is sniffed and sent through VLESS.
		clientDone := make(chan error, 1)
		go func() {
			clientDone <- tls.Client(browser, &tls.Config{ServerName: "cdn.example.org"}).HandshakeContext(t.Context())
		}()
		req, err := vless.ReadRequest(peer)
		if err != nil || req.Destination != M.ParseSocksaddr("cdn.example.org:443") {
			t.Fatal("VLESS peer did not receive the sniffed domain", err)
		}
		payload := make([]byte, 8192)
		if n, err := peer.Read(payload); err != nil || n == 0 || payload[0] != 22 {
			t.Fatal("peer did not receive the TLS ClientHello", err)
		}
		synctest.Wait()
		start := time.Now()
		time.Sleep(16 * time.Second)
		synctest.Wait()
		select {
		case err := <-clientDone:
			if err == nil {
				t.Fatal("unresponsive proxy must never report TLS success")
			}
		default:
			t.Error("browser still waits after the first-response budget")
		}
		for _, stage := range []string{"stage=transport outcome=ready", "stage=tls-client-payload outcome=sent", "stage=tls-first-response outcome=timeout"} {
			if !strings.Contains(f.logs.String(), stage) {
				t.Error("missing distinct transport evidence:", stage)
			}
		}
		if strings.Contains(f.logs.String(), "outcome=received") || time.Since(start) != 16*time.Second {
			t.Error("false response evidence or unexpected budget")
		}
		// The guard must not expose the destination or try another outbound.
		if strings.Contains(f.logs.String(), "cdn.example.org") || strings.Contains(f.logs.String(), "outbound=direct") {
			t.Error("response diagnostics exposed a target or fell back to DIRECT")
		}
	})
}

func TestYuyAppRouteVLESSResponseDisarmsBudget(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		f, browser, peer := responseFixture(t, false)
		go browser.Write([]byte("client-hello"))
		if _, err := vless.ReadRequest(peer); err != nil {
			t.Fatal(err)
		}
		payload := make([]byte, len("client-hello"))
		if _, err := io.ReadFull(peer, payload); err != nil {
			t.Fatal(err)
		}
		time.Sleep(14 * time.Second)
		readDone := make(chan byte, 1)
		go func() {
			var reply [1]byte
			if _, err := io.ReadFull(browser, reply[:]); err == nil {
				readDone <- reply[0]
			}
		}()
		if _, err := peer.Write([]byte{0, 0, 22}); err != nil {
			t.Fatal(err)
		}
		if <-readDone != 22 {
			t.Fatal("response bytes changed")
		}
		time.Sleep(3 * time.Minute)
		go browser.Write([]byte("still-live"))
		if _, err := io.ReadFull(peer, make([]byte, len("still-live"))); err != nil {
			t.Fatal("first-response budget terminated an established flow", err)
		}
		synctest.Wait()
		if strings.Count(f.logs.String(), "stage=tls-first-response outcome=received") != 1 || strings.Contains(f.logs.String(), "outcome=timeout") {
			t.Error("response must disarm the timer exactly once")
		}
	})
}

func TestYuyAppRouteVLESSClientCloseDisarmsBudget(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		f, browser, peer := responseFixture(t, false)
		go browser.Write([]byte("client-hello"))
		if _, err := vless.ReadRequest(peer); err != nil {
			t.Fatal(err)
		}
		if _, err := io.ReadFull(peer, make([]byte, len("client-hello"))); err != nil {
			t.Fatal(err)
		}
		browser.Close()
		synctest.Wait()
		time.Sleep(time.Minute)
		synctest.Wait()
		if strings.Contains(f.logs.String(), "outcome=timeout") {
			t.Error("client close left a timer or fabricated a remote timeout")
		}
	})
}

func TestYuyAppRouteVLESSHeaderIsNotTLSResponse(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		f, browser, peer := responseFixture(t, false)
		go browser.Write([]byte("client-hello"))
		if _, err := vless.ReadRequest(peer); err != nil {
			t.Fatal(err)
		}
		if _, err := io.ReadFull(peer, make([]byte, len("client-hello"))); err != nil {
			t.Fatal(err)
		}
		readDone := make(chan error, 1)
		go func() { _, err := browser.Read(make([]byte, 1)); readDone <- err }()
		// A VLESS response header is a proxy acknowledgement, not target data.
		if _, err := peer.Write([]byte{0, 0}); err != nil {
			t.Fatal(err)
		}
		time.Sleep(16 * time.Second)
		synctest.Wait()
		select {
		case err := <-readDone:
			if err == nil {
				t.Error("proxy header became application payload")
			}
		default:
			t.Error("proxy acknowledgement incorrectly disarmed response budget")
		}
		if !strings.Contains(f.logs.String(), "outcome=timeout") || strings.Contains(f.logs.String(), "outcome=received") {
			t.Error("proxy header was mistaken for target data")
		}
	})
}

func TestYuyAppRouteVLESSIdleConnectionHasNoResponseDeadline(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		f, browser, _ := responseFixture(t, false)
		time.Sleep(time.Minute)
		synctest.Wait()
		if strings.Contains(f.logs.String(), "outcome=timeout") || strings.Contains(f.logs.String(), "outcome=sent") {
			t.Error("idle preconnect was treated as a sent ClientHello")
		}
		browser.Close()
	})
}

func TestYuyAppRouteTLSResponseGuardScope(t *testing.T) {
	base := adapter.InboundContext{InboundType: C.TypeTun, Network: N.NetworkTCP, Protocol: C.ProtocolTLS}
	for _, change := range []func(*adapter.InboundContext){
		func(m *adapter.InboundContext) { m.InboundType = C.TypeHTTP },
		func(m *adapter.InboundContext) { m.Network = N.NetworkUDP },
		func(m *adapter.InboundContext) { m.Protocol = C.ProtocolHTTP },
		func(m *adapter.InboundContext) { m.Protocol = "" },
		func(m *adapter.InboundContext) { m.SniffError = io.EOF },
		nil,
	} {
		meta := base
		var exit adapter.Outbound = &responseTestVLESS{}
		if change != nil {
			change(&meta)
		} else {
			exit = &appTestExit{tag: "direct"}
		}
		inbound, remote := net.Pipe()
		manager := NewConnectionManager(t.Context(), log.NewNOPFactory().Logger())
		guarded, closeFn := manager.guardProxyTLSResponse(t.Context(), exit, inbound, remote, meta, nil)
		inbound.Close()
		remote.Close()
		if guarded != remote || closeFn != nil {
			t.Error("response deadline escaped the sniffed VLESS TUN TLS scope")
		}
	}
}
