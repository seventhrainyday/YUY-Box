package tun

import (
	"testing"
	"time"

	"github.com/xtls/xray-core/common/buf"
	"github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/session"
)

func TestAndroidOwnerUDPReuse(t *testing.T) {
	src := net.UDPDestination(net.ParseAddress("2001:db8::2"), 42222)
	dst := net.UDPDestination(net.ParseAddress("2001:db8::3"), 443)
	uid := 10123
	var rejected int
	opened := make(chan *udpConn, 4)
	guard := &session.AndroidOwnerGuard{
		Lookup: func(s, d net.Destination) int {
			if src != s || dst != d {
				t.Fatal("wrong original UDP tuple")
			}
			return uid
		},
		Report: func(_ int, rule, outbound string) {
			if rule != "owner-unavailable" || outbound != "reject" {
				t.Fatalf("unexpected %s -> %s", rule, outbound)
			}
			rejected++
		},
	}
	// Verify registration through the real stack constructor, not just the UDP handler.
	ipStack, err := NewStack(t.Context(), StackOptions{}, &Handler{ownerGuard: guard})
	if err != nil {
		t.Fatal(err)
	}
	u := ipStack.(*stack).udp
	if u.ownerGuard != guard {
		t.Fatal("UDP bypasses owner checks")
	}
	u.handleConnection = func(c net.Conn, _ net.Destination) { opened <- c.(*udpConn) }
	t.Cleanup(u.closeAll)
	openFlow := func() *udpConn {
		t.Helper()
		u.HandlePacket(src, dst, buf.FromBytes([]byte{1}))
		select {
		case conn := <-opened:
			t.Cleanup(func() { conn.Close() })
			if conn.key.uid != uid || conn.dst != dst {
				t.Fatalf("incorrect owner or destination: %v", conn.key)
			}
			return conn
		case <-time.After(time.Second):
			t.Fatal("reused an unrelated UDP flow")
			return nil
		}
	}
	first := openFlow()
	u.HandlePacket(src, dst, buf.FromBytes([]byte{2})) // same tuple and owner
	uid = -1
	u.HandlePacket(src, dst, buf.FromBytes([]byte{3})) // must reject before cache hit
	uid = 10124
	second := openFlow()
	dst.Port++
	third := openFlow()
	u.closeAll()
	if rejected != 1 || len(u.udpConns) != 0 {
		t.Fatal("UDP rejection or flow shutdown failed")
	}
	for flow, want := range map[*udpConn][]byte{first: {1, 2}, second: {1}, third: {1}} {
		for _, data := range want {
			var packet [1]byte
			if n, err := flow.Read(packet[:]); err != nil || n != 1 || packet[0] != data {
				t.Fatalf("incorrect UDP payload for %v", flow.key)
			}
		}
		if _, ok := flow.queue.pop(); ok {
			t.Fatal("cross-owner or cross-destination UDP traffic")
		}
	}
}
