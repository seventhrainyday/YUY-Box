package tun

import (
	"testing"
	"time"

	"github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/session"
)

func TestAndroidOwnerUDPReuse(t *testing.T) {
	src := net.UDPDestination(net.ParseAddress("2001:db8::2"), 42222)
	dst := net.UDPDestination(net.ParseAddress("2001:db8::3"), 443)
	uid := 10123
	var rejected int
	opened := make(chan *udpConn, 4)
	u := newUdpConnectionHandler(func(c net.Conn, _ net.Destination) { opened <- c.(*udpConn) }, nil)
	u.ownerGuard = &session.AndroidOwnerGuard{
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
	openFlow := func() *udpConn {
		t.Helper()
		u.HandlePacket(src, dst, []byte{1})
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
	u.HandlePacket(src, dst, []byte{2}) // same tuple and owner
	uid = -1
	u.HandlePacket(src, dst, []byte{3}) // must reject before cache hit
	uid = 10124
	second := openFlow()
	dst.Port++
	third := openFlow()
	if rejected != 1 || len(first.egress) != 2 || len(second.egress) != 1 || len(third.egress) != 1 {
		t.Fatal("cross-owner or cross-destination UDP traffic")
	}
}
