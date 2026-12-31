package tun

import (
	"context"
	"testing"
	"time"

	"github.com/xtls/xray-core/common/buf"
	"github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/session"
)

func TestAndroidKernelTunIPv6Admission(t *testing.T) {
	for _, tc := range []struct {
		name, src, dst string
		disabled, drop bool
	}{
		{"disabled", "[2001:db8::1]:42100", "[2001:db8::2]:443", true, true},
		{"enabled", "[2001:db8::1]:42100", "[2001:db8::2]:443", false, false},
		{"ipv4-dns", "192.0.2.1:42100", "192.0.2.2:53", true, false},
		{"ipv4-fakedns", "192.0.2.1:42100", "198.18.0.2:443", true, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			p, l := newPeer(t, tc.src, tc.dst)
			ctx := context.WithValue(t.Context(), AndroidBlockIPv6Key{}, tc.disabled)
			ipStack, err := NewStack(ctx, StackOptions{Tun: l, MTU: testMTU}, &Handler{})
			if err != nil {
				t.Fatal(err)
			}
			s := ipStack.(*stack)
			defer s.Close()
			// Input is synchronous up to the TCP SYN-ACK and UDP flow registration.
			s.udp.handleConnection = func(net.Conn, net.Destination) {}
			s.Input(p.bytes(p.seq, tcpSyn, nil, nil))
			s.Input(udpPacket(p.src, p.dst, []byte{1}))
			s.Input(ping(p.src.Addr(), p.dst.Addr()))
			if tc.drop {
				if len(s.conns) != 0 || len(s.udp.udpConns) != 0 || len(p.sent) != 0 {
					t.Fatal("disabled IPv6 reached the transport stack before sniffing")
				}
			} else if len(s.conns) != 1 || len(s.udp.udpConns) != 1 || len(p.sent) < 2 {
				t.Fatal("allowed TCP, UDP or ICMP packet did not reach the transport stack")
			}
		})
	}
}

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
		Report: func(_ int, rule, outbound string, domain bool) {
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
