package main

import (
	"crypto/tls"
	"encoding/binary"
	"fmt"
	"io"
	"net"
	"strings"
	"testing"
	"time"

	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/session"
	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/infra/conf/serial"
	"github.com/xtls/xray-core/proxy/tun"
)

// Inspect the destination sent on the wire to a loopback proxy. The TUN
// always receives the real IP a direct DNS response would have supplied.
func TestAndroidOwnerDomainOnWire(t *testing.T) {
	const host = "cdn.example.org"
	const ip = "192.0.2.11"
	dest := xnet.TCPDestination(xnet.ParseAddress(ip), 443)
	for _, tc := range []struct {
		name           string
		uid            int
		sniff, delayed bool
		want           string
	}{
		{"warm-browser", 10123, true, false, host},
		{"cold-browser", 10123, true, true, host},
		{"unmatched", 10124, true, true, ip},
		{"disabled", 10123, false, false, ip},
	} {
		t.Run(tc.name, func(t *testing.T) {
			proxy, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)})
			if err != nil {
				t.Fatal(err)
			}
			defer proxy.Close()
			port := proxy.Addr().(*net.TCPAddr).Port
			text := fmt.Sprintf(ownerConfig, port, port, "p_selected")
			if tc.sniff {
				text = strings.Replace(text, `"protocol":"tun"`, `"protocol":"tun","sniffing":{"enabled":true,"destOverride":["fakedns","http","tls","quic"],"routeOnly":false}`, 1)
			}
			cfg, err := serial.LoadJSONConfig(strings.NewReader(text))
			if err != nil {
				t.Fatal(err)
			}
			reports := make(chan bool, 2)
			ctx, err := ownerContext(cfg, 1, &session.AndroidOwnerGuard{
				Lookup: func(_, dst xnet.Destination) int {
					if dst != dest {
						t.Error("UID lookup did not receive original IP")
					}
					return tc.uid
				},
				Report: func(uid int, rule, outbound string, domain bool) {
					if uid != tc.uid || (rule == "yuy-app-PACKAGE-0" && outbound == "p_selected") != (uid == 10123) {
						t.Errorf("unexpected route %s -> %s", rule, outbound)
					}
					reports <- domain
				},
			})
			if err != nil {
				t.Fatal(err)
			}
			inst, err := core.NewWithContext(ctx, cfg)
			if err != nil {
				t.Fatal(err)
			}
			defer inst.Close()
			handler, err := inst.Inbound.GetHandler(ctx, "tun-in")
			if err != nil {
				t.Fatal(err)
			}
			client, stream := net.Pipe()
			defer client.Close()
			deadline := time.Now().Add(5 * time.Second)
			client.SetDeadline(deadline)
			proxy.SetDeadline(deadline)
			done := make(chan struct{})
			go func() {
				defer close(done)
				handler.Proxy.(*tun.Handler).HandleConnection(tunFlow{stream}, dest)
			}()
			if tc.delayed {
				time.Sleep(400 * time.Millisecond)
			}
			go tls.Client(client, &tls.Config{ServerName: host}).Handshake()
			conn, err := proxy.Accept()
			if err != nil {
				t.Fatal(err)
			}
			defer conn.Close()
			conn.SetDeadline(deadline)
			read := func(n int) []byte {
				p := make([]byte, n)
				if _, err := io.ReadFull(conn, p); err != nil {
					t.Fatal(err)
				}
				return p
			}
			if string(read(3)) != "\x05\x01\x00" {
				t.Fatal("SOCKS greeting")
			}
			conn.Write([]byte{5, 0})
			req := read(4)
			var got string
			switch req[3] {
			case 1:
				got = net.IP(read(4)).String()
			case 3:
				got = string(read(int(read(1)[0])))
			default:
				t.Fatalf("unexpected address type %d", req[3])
			}
			if binary.BigEndian.Uint16(read(2)) != 443 || got != tc.want {
				t.Fatalf("SOCKS CONNECT %s, want %s", got, tc.want)
			}
			conn.Write([]byte{5, 0, 0, 1, 127, 0, 0, 1, 0, 0})
			if read(1)[0] != 0x16 {
				t.Fatal("lost TLS prefix")
			}
			conn.Close()
			client.Close()
			select {
			case <-done:
			case <-time.After(5 * time.Second):
				t.Fatal("TUN did not close")
			}
			if len(reports) != 1 || <-reports != (got == host) {
				t.Fatal("destination evidence disagrees with peer")
			}
		})
	}
}
