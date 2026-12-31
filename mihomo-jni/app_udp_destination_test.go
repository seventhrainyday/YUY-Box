//go:build cmfa

package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"fmt"
	"io"
	"net"
	"net/netip"
	"testing"
	"time"

	"github.com/metacubex/mihomo/component/resolver"
	"github.com/metacubex/mihomo/component/sniffer"
	"github.com/metacubex/mihomo/config"
	M "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/transport/socks5"
	"github.com/metacubex/mihomo/tunnel"
	quic "github.com/metacubex/quic-go"
	vmess "github.com/metacubex/sing-vmess"
	"github.com/metacubex/tls"
)

func (p switchOnDial) ListenPacketContext(ctx context.Context, m *M.Metadata) (M.PacketConn, error) {
	p.Adapter().(interface{ ForceSet(string) }).ForceSet(p.next)
	return p.Proxy.ListenPacketContext(ctx, m)
}

type quicPacket struct {
	routePacket
	data  []byte
	reply chan string
}

func (p quicPacket) Data() []byte { return p.data }
func (p quicPacket) WriteBack(b []byte, addr net.Addr) (int, error) {
	p.reply <- addr.String() + " " + string(b)
	return len(b), nil
}

func udpSink(t *testing.T) *net.UDPConn {
	t.Helper()
	conn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { conn.Close() })
	return conn
}

// Use a real client Initial with a small, single-datagram ClientHello.
func initialPacket(t *testing.T) []byte {
	listener := udpSink(t)
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	go func() {
		_, _ = quic.DialAddr(ctx, listener.LocalAddr().String(), &tls.Config{ServerName: "cdn.example.com", NextProtos: []string{"h3"}, CurvePreferences: []tls.CurveID{tls.X25519}}, nil)
	}()
	buf := make([]byte, 2048)
	_ = listener.SetReadDeadline(time.Now().Add(3 * time.Second))
	n, _, err := listener.ReadFromUDP(buf)
	if err != nil {
		t.Fatal(err)
	}
	return buf[:n]
}

// SOCKS5 returns the address associated with the control connection.
type associateConn struct {
	net.Conn
	addr net.Addr
}

func (c associateConn) LocalAddr() net.Addr { return c.addr }

func checkXUDP(t *testing.T, conn net.Conn, want string, payload []byte) {
	t.Helper()
	var header [21]byte // VLESS version, synthetic user, addons length, MUX command, XUDP frame length
	if _, err := io.ReadFull(conn, header[:]); err != nil || header[17] != 0 || header[18] != 3 {
		t.Fatalf("VLESS MUX header: %v", err)
	}
	frame := make([]byte, int(binary.BigEndian.Uint16(header[19:])))
	if _, err := io.ReadFull(conn, frame); err != nil || len(frame) < 5 || frame[2] != 1 || frame[4] != vmess.NetworkUDP {
		t.Fatalf("XUDP frame: %v", err)
	}
	addr, err := vmess.AddressSerializer.ReadAddrPort(bytes.NewReader(frame[5:]))
	if err != nil || addr.String() != want {
		t.Fatalf("XUDP destination %v, want %s: %v", addr, want, err)
	}
	data := make([]byte, 2+len(payload))
	if _, err := io.ReadFull(conn, data); err != nil || int(binary.BigEndian.Uint16(data)) != len(payload) || !bytes.Equal(data[2:], payload) {
		t.Fatalf("XUDP payload: %v", err)
	}
}

func TestAppRouteQUICDomain(t *testing.T) {
	initial := initialPacket(t)
	oldHosts, oldDirect := resolver.DefaultHosts, resolver.DirectHostResolver
	resolver.DirectHostResolver = literalOnly{}
	defer func() {
		currentRoute.Store(nil)
		tunnel.OnSuspend()
		tunnel.UpdateSniffer(nil)
		resolver.DefaultHosts, resolver.DirectHostResolver = oldHosts, oldDirect
	}()
	for index, tc := range []struct {
		name, tag, group        string
		disabled, other, domain bool
	}{
		{name: "SOCKS", tag: "p_selected", domain: true},
		{name: "VLESS XUDP", tag: "p_xudp", domain: true},
		{name: "URL test to proxy", group: "g_url", tag: "p_selected", domain: true},
		{name: "fallback to direct", group: "g_fail", tag: "DIRECT"},
		{name: "disabled", tag: "p_selected", disabled: true},
		{name: "other UID", tag: "p_selected", other: true},
		{name: "fallback compatible", group: "g_fail", tag: "COMPATIBLE"},
		{name: "compatible without sniffer", group: "g_url", tag: "COMPATIBLE", disabled: true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			direct, relay := udpSink(t), udpSink(t)
			dst := direct.LocalAddr().(*net.UDPAddr).AddrPort()
			ln, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)})
			if err != nil {
				t.Fatal(err)
			}
			defer ln.Close()
			port := ln.Addr().(*net.TCPAddr).Port
			outbound := tc.tag
			if tc.group != "" {
				outbound = tc.group
			}
			raw := fmt.Sprintf("mode: rule\nfind-process-mode: always\nhosts: {cdn.example.com: %s}\n"+
				"sniffer: {enable: %t, override-destination: true, sniff: {QUIC: {ports: [%d]}}}\n"+
				"proxies:\n  - {name: p_selected, type: socks5, server: 127.0.0.1, port: %d, udp: true}\n"+
				"  - {name: p_xudp, type: vless, server: 127.0.0.1, port: %d, uuid: test, udp: true}\n"+
				"proxy-groups:\n  - {name: g_url, type: url-test, proxies: [DIRECT, p_selected, COMPATIBLE]}\n"+
				"  - {name: g_fail, type: fallback, proxies: [p_selected, DIRECT, COMPATIBLE]}\n"+
				"rules:\n  - UID,10123,%s\n  - MATCH,p_selected\n", dst.Addr(), !tc.disabled, dst.Port(), port, port, outbound)
			cfg, err := config.Parse([]byte(raw))
			if err != nil {
				t.Fatal(err)
			}
			resolver.DefaultHosts = resolver.NewHosts(cfg.Hosts)
			if tc.group != "" {
				cfg.Proxies[tc.group] = switchOnDial{cfg.Proxies[tc.group], tc.tag}
			}
			s, err := makeRouteSession(cfg, true, uint64(8100+index))
			if err != nil {
				t.Fatal(err)
			}
			src := netip.MustParseAddrPort("172.19.0.1:41238")
			s.lookup = func(_ uint64, protocol int, local, remote netip.AddrPort) int {
				if protocol != 17 || remote != dst || local != src {
					return -1
				}
				if tc.other {
					return 10124
				}
				return 10123
			}
			decision := make(chan string, 2)
			s.report = func(_ uint64, _ int, _ string, tag string, failure int, domain bool) {
				decision <- fmt.Sprintf("%s %d %t", tag, failure, domain)
			}
			currentRoute.Store(s)
			sd, err := sniffer.NewDispatcher(cfg.Sniffer)
			if err != nil {
				t.Fatal(err)
			}
			tunnel.UpdateSniffer(sd)
			tunnel.UpdateProxies(cfg.Proxies, cfg.Providers)
			tunnel.UpdateRules(cfg.Rules, cfg.SubRules, cfg.RuleProviders)
			tunnel.SetFindProcessMode(cfg.General.FindProcessMode)
			tunnel.OnRunning()
			reply := make(chan string, 2)
			send := func(data []byte) chan struct{} {
				done := make(chan struct{})
				tunnel.Tunnel.HandleUDPPacket(quicPacket{routePacket{net.UDPAddrFromAddrPort(src), done}, data, reply}, &M.Metadata{Type: M.TUN, NetWork: M.UDP, SrcIP: src.Addr(), SrcPort: src.Port(), DstIP: dst.Addr(), DstPort: dst.Port(), RawDstAddr: net.UDPAddrFromAddrPort(dst)})
				return done
			}
			done := send(initial)
			var conn net.Conn
			if tc.tag == "p_selected" || tc.tag == "p_xudp" {
				_ = ln.SetDeadline(time.Now().Add(3 * time.Second))
				conn, err = ln.Accept()
				if err != nil {
					t.Fatal(err)
				}
				defer conn.Close()
				_ = conn.SetDeadline(time.Now().Add(3 * time.Second))
				if tc.tag == "p_selected" {
					_, cmd, _, err := socks5.ServerHandshake(associateConn{conn, relay.LocalAddr()}, nil)
					if err != nil || cmd != socks5.CmdUDPAssociate {
						t.Fatalf("UDP associate: %v", err)
					}
				}
			}
			select {
			case <-done:
			case <-time.After(3 * time.Second):
				t.Fatal("UDP dispatch timed out")
			}
			want := fmt.Sprintf("%s 0 %t", tc.tag, tc.domain)
			if tc.tag == "COMPATIBLE" {
				want = tc.group + " 1 false"
			}
			if len(decision) != 1 {
				t.Fatal("missing or duplicate route decision")
			}
			if got := <-decision; got != want {
				t.Fatalf("route decision %s, want %s", got, want)
			}
			wantAddr := dst.String()
			if tc.domain {
				wantAddr = fmt.Sprintf("cdn.example.com:%d", dst.Port())
			}
			buf := make([]byte, 2048)
			if tc.tag == "DIRECT" || tc.tag == "COMPATIBLE" {
				_ = direct.SetReadDeadline(time.Now().Add(500 * time.Millisecond))
				n, _, err := direct.ReadFromUDP(buf)
				if tc.tag == "DIRECT" {
					if err != nil || !bytes.Equal(buf[:n], initial) {
						t.Fatalf("direct UDP: %v", err)
					}
				} else if timeout, ok := err.(net.Error); !ok || !timeout.Timeout() {
					t.Fatal("COMPATIBLE leaked to direct")
				}
			} else if tc.tag == "p_xudp" {
				checkXUDP(t, conn, wantAddr, initial)
			} else {
				for i, data := range [][]byte{initial, []byte("follow-up")} {
					if i > 0 {
						send(data)
					}
					_ = relay.SetReadDeadline(time.Now().Add(3 * time.Second))
					n, peer, err := relay.ReadFromUDP(buf)
					if err != nil {
						t.Fatal(err)
					}
					addr, payload, err := socks5.DecodeUDPPacket(buf[:n])
					if err != nil || addr.String() != wantAddr || !bytes.Equal(payload, data) {
						t.Fatalf("SOCKS target %s, want %s: %v", addr.String(), wantAddr, err)
					}
					if tc.domain {
						// The proxy resolved a different IP from the device.
						source := fmt.Sprintf("192.0.2.77:%d", dst.Port())
						if i > 0 {
							source = wantAddr // A relay may also echo the domain name.
						}
						packet, err := socks5.EncodeUDPPacket(socks5.ParseAddr(source), []byte("answer"))
						if err != nil {
							t.Fatal(err)
						}
						if _, err = relay.WriteToUDP(packet, peer); err != nil {
							t.Fatal(err)
						}
						select {
						case got := <-reply:
							if got != dst.String()+" answer" {
								t.Fatalf("wrong TUN reply %s", got)
							}
						case <-time.After(3 * time.Second):
							t.Fatal("no TUN reply")
						}
					}
				}
			}
		})
	}
}
