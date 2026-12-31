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

	"github.com/metacubex/mihomo/component/fakeip"
	"github.com/metacubex/mihomo/component/resolver"
	"github.com/metacubex/mihomo/component/sniffer"
	"github.com/metacubex/mihomo/config"
	M "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/dns"
	"github.com/metacubex/mihomo/transport/socks5"
	"github.com/metacubex/mihomo/tunnel"
	quic "github.com/metacubex/quic-go"
	mux "github.com/metacubex/sing-mux"
	"github.com/metacubex/sing-shadowsocks/shadowaead"
	vmess "github.com/metacubex/sing-vmess"
	"github.com/metacubex/sing/common/buf"
	"github.com/metacubex/sing/common/bufio"
	"github.com/metacubex/sing/common/logger"
	"github.com/metacubex/sing/common/metadata"
	"github.com/metacubex/sing/common/network"
	"github.com/metacubex/sing/common/uot"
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

// The protocol servers decode the actual loopback traffic. Check both the
// stream destination and the datagram, since these can be encoded separately.
type quicPeer struct {
	tag, want string
	initial   []byte
	result    chan error
}

func (p quicPeer) NewError(_ context.Context, err error) { p.result <- err }

func (p quicPeer) NewConnection(ctx context.Context, conn net.Conn, m metadata.Metadata) error {
	switch m.Destination {
	case mux.Destination:
		if p.tag != "p_smux" {
			return fmt.Errorf("unexpected mux stream for %s", p.tag)
		}
		p.tag = "inner"
		server, err := mux.NewService(mux.ServiceOptions{
			Handler: p, Logger: logger.NOP(),
			NewStreamContext: func(ctx context.Context, _ net.Conn) context.Context { return ctx },
		})
		if err != nil {
			return err
		}
		return server.NewConnection(ctx, conn, m)
	case uot.RequestDestination(uot.Version):
		request, err := uot.ReadRequest(conn)
		if err != nil {
			return err
		}
		if p.tag != "p_uot" || request.IsConnect {
			return fmt.Errorf("unexpected UoT request for %s", p.tag)
		}
		p.tag = "inner"
		m.Destination = request.Destination
		return p.NewPacketConnection(ctx, uot.NewConn(conn, *request), m)
	case uot.RequestDestination(uot.LegacyVersion):
		if p.tag != "p_legacy" {
			return fmt.Errorf("unexpected legacy UoT request for %s", p.tag)
		}
		// Version 1 carries the destination only in the datagram.
		return p.NewPacketConnection(ctx, uot.NewConn(conn, uot.Request{}), m)
	default:
		return fmt.Errorf("unexpected stream to %s", m.Destination)
	}
}

func (p quicPeer) NewPacketConnection(_ context.Context, conn network.PacketConn, m metadata.Metadata) error {
	if p.tag == "p_smux" || p.tag == "p_uot" || (p.tag != "p_legacy" && m.Destination.String() != p.want) {
		p.result <- fmt.Errorf("unexpected %s packet connection to %s, want %s", p.tag, m.Destination, p.want)
		return nil
	}
	packet := buf.NewPacket()
	defer packet.Release()
	addr, err := conn.ReadPacket(packet)
	if err != nil || addr.String() != p.want || !bytes.Equal(packet.Bytes(), p.initial) {
		p.result <- fmt.Errorf("unexpected QUIC packet to %s, want %s: %v", addr, p.want, err)
		return nil
	}
	// Simulate a remote DNS result different from the device's address.
	source := metadata.ParseSocksaddrHostPort("192.0.2.77", addr.Port)
	_, err = bufio.WritePacketBuffer(conn, buf.As([]byte("answer")), source)
	p.result <- err
	return nil
}

func (p quicPeer) check(t *testing.T, conn net.Conn, relay *net.UDPConn) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	t.Cleanup(cancel)
	var server network.TCPConnectionHandler
	if p.tag == "p_ss" || p.tag == "p_uot" || p.tag == "p_legacy" {
		ss, err := shadowaead.NewService("aes-128-gcm", nil, "test", 3, p)
		if err != nil {
			t.Fatal(err)
		}
		if p.tag == "p_ss" {
			_ = relay.SetDeadline(time.Now().Add(3 * time.Second))
			pc := bufio.NewPacketConn(relay)
			packet := buf.NewPacket()
			src, err := pc.ReadPacket(packet)
			if err != nil {
				packet.Release()
				t.Fatal(err)
			}
			if err = ss.NewPacket(ctx, pc, packet, metadata.Metadata{Source: src}); err != nil {
				packet.Release()
				t.Fatal(err)
			}
		} else {
			server = ss
		}
	} else {
		vm := vmess.NewService[string](p)
		defer vm.Close()
		if err := vm.UpdateUsers([]string{"test"}, []string{"test"}, []int{0}); err != nil {
			t.Fatal(err)
		}
		server = vm
	}
	if server != nil {
		// XUDP and smux continue reading until the underlying stream closes.
		go func() {
			if err := server.NewConnection(ctx, conn, metadata.Metadata{}); err != nil {
				p.result <- err
			}
		}()
	}
	select {
	case err := <-p.result:
		if err != nil {
			t.Fatal(err)
		}
	case <-ctx.Done():
		t.Fatal("no decoded QUIC packet")
	}
}

func checkTUNReply(t *testing.T, reply <-chan string, dst netip.AddrPort) {
	t.Helper()
	select {
	case got := <-reply:
		if got != dst.String()+" answer" {
			t.Fatalf("wrong TUN reply %s", got)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("no TUN reply")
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
		name, tag, group, proxy, synthetic string
		disabled, other, domain            bool
		reject                             bool
	}{
		{name: "SOCKS", tag: "p_selected", domain: true},
		{name: "VLESS XUDP", tag: "p_xudp", domain: true},
		{name: "Shadowsocks UDP", tag: "p_ss", domain: true, proxy: "type: ss, cipher: aes-128-gcm, password: test"},
		{name: "Shadowsocks UoT v1", tag: "p_legacy", domain: true, proxy: "type: ss, cipher: aes-128-gcm, password: test, udp-over-tcp: true"},
		{name: "Shadowsocks UoT v2", tag: "p_uot", domain: true, proxy: "type: ss, cipher: aes-128-gcm, password: test, udp-over-tcp: true, udp-over-tcp-version: 2"},
		{name: "VMess UDP", tag: "p_vmess", domain: true, proxy: "type: vmess, uuid: test, alterId: 0, cipher: auto"},
		{name: "VMess XUDP", tag: "p_vmess_xudp", domain: true, proxy: "type: vmess, uuid: test, alterId: 0, cipher: auto, packet-encoding: xudp"},
		{name: "VMess smux", tag: "p_smux", domain: true, proxy: "type: vmess, uuid: test, alterId: 0, cipher: auto, smux: {enabled: true, protocol: smux}"},
		{name: "VMess packetaddr", tag: "p_packet", reject: true, proxy: "type: vmess, uuid: test, alterId: 0, cipher: auto, packet-encoding: packetaddr"},
		{name: "VLESS packetaddr", tag: "p_packet", reject: true, proxy: "type: vless, uuid: test, packet-encoding: packetaddr"},
		{name: "URL test to proxy", group: "g_url", tag: "p_selected", domain: true},
		{name: "fallback to direct", group: "g_fail", tag: "DIRECT"},
		{name: "no FakeIP mapping", tag: "DIRECT", synthetic: "198.18.1.23"},
		{name: "foreign FakeIP pool", tag: "DIRECT", synthetic: "2001:2::4"},
		{name: "disabled", tag: "p_selected", disabled: true},
		{name: "other UID", tag: "p_selected", other: true},
		{name: "fallback compatible", group: "g_fail", tag: "COMPATIBLE"},
		{name: "compatible without sniffer", group: "g_url", tag: "COMPATIBLE", disabled: true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			direct, relay := udpSink(t), udpSink(t)
			dst := direct.LocalAddr().(*net.UDPAddr).AddrPort()
			directAddr := dst.Addr()
			if tc.synthetic != "" {
				oldMapper := resolver.DefaultHostMapper
				defer func() { resolver.DefaultHostMapper = oldMapper }()
				pool, err := fakeip.New(fakeip.Options{IPNet: netip.MustParsePrefix("198.18.0.0/15"), Size: 8})
				if err != nil {
					t.Fatal(err)
				}
				resolver.DefaultHostMapper = dns.NewEnhancer(dns.EnhancerConfig{EnhancedMode: M.DNSFakeIP, FakeIPPool: pool})
				dst = netip.AddrPortFrom(netip.MustParseAddr(tc.synthetic), dst.Port())
			}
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
			var extra string
			if tc.proxy != "" {
				serverPort := port
				if tc.tag == "p_ss" {
					serverPort = relay.LocalAddr().(*net.UDPAddr).Port
				}
				extra = fmt.Sprintf("  - {name: %s, server: 127.0.0.1, port: %d, udp: true, %s}\n", tc.tag, serverPort, tc.proxy)
			}
			raw := fmt.Sprintf("mode: rule\nipv6: true\nfind-process-mode: always\nhosts: {cdn.example.com: %s}\n"+
				"sniffer: {enable: %t, override-destination: true, sniff: {QUIC: {ports: [%d]}}}\n"+
				"proxies:\n  - {name: p_selected, type: socks5, server: 127.0.0.1, port: %d, udp: true}\n"+
				"  - {name: p_xudp, type: vless, server: 127.0.0.1, port: %d, uuid: test, udp: true}\n%s"+
				"proxy-groups:\n  - {name: g_url, type: url-test, proxies: [DIRECT, p_selected, COMPATIBLE]}\n"+
				"  - {name: g_fail, type: fallback, proxies: [p_selected, DIRECT, COMPATIBLE]}\n"+
				"rules:\n  - UID,10123,%s\n  - MATCH,p_selected\n", directAddr, !tc.disabled, dst.Port(), port, port, extra, outbound)
			cfg, err := config.Parse([]byte(raw))
			if err != nil {
				t.Fatal(err)
			}
			// The VMess server accepts both forms, so check which one the client chose.
			if tc.tag == "p_vmess" || tc.tag == "p_vmess_xudp" {
				if cfg.Proxies[tc.tag].ProxyInfo().XUDP != (tc.tag == "p_vmess_xudp") {
					t.Fatal("unexpected VMess UDP encoding")
				}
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
			if tc.tag == "p_selected" || tc.tag == "p_xudp" || (tc.proxy != "" && tc.tag != "p_ss" && !tc.reject) {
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
			} else if tc.reject {
				want = tc.tag + " 1 true"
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
			if tc.reject {
				_ = ln.SetDeadline(time.Now().Add(100 * time.Millisecond))
				if c, err := ln.Accept(); err == nil {
					c.Close()
					t.Fatal("packetaddr dialed despite unsupported domain")
				} else if timeout, ok := err.(net.Error); !ok || !timeout.Timeout() {
					t.Fatal(err)
				}
			}
			if tc.tag == "DIRECT" || tc.tag == "COMPATIBLE" || tc.reject {
				_ = direct.SetReadDeadline(time.Now().Add(500 * time.Millisecond))
				n, peer, err := direct.ReadFromUDP(buf)
				if tc.tag == "DIRECT" {
					if err != nil || !bytes.Equal(buf[:n], initial) {
						t.Fatalf("direct UDP: %v", err)
					}
					if _, err := direct.WriteToUDP([]byte("answer"), peer); err != nil {
						t.Fatal(err)
					}
					checkTUNReply(t, reply, dst)
				} else if timeout, ok := err.(net.Error); !ok || !timeout.Timeout() {
					t.Fatal("rejected route leaked to direct")
				}
			} else if tc.proxy != "" {
				peer := quicPeer{tag: tc.tag, want: wantAddr, initial: initial, result: make(chan error, 2)}
				peer.check(t, conn, relay)
				checkTUNReply(t, reply, dst)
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
						checkTUNReply(t, reply, dst)
					}
				}
			}
		})
	}
}
