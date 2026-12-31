package main

import (
	"bytes"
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

// Both SOCKS clients must speak on the same stream. The first connects to
// the configured exit, only the second may see the app's sniffed target.
func TestAndroidOwnerDialerProxy(t *testing.T) {
	const host = "cdn.example.org"
	dest := xnet.TCPDestination(xnet.ParseAddress("192.0.2.11"), 443)
	for _, tc := range []struct {
		name, rule string
		uid        int
		delayed    bool
	}{
		{"app", "yuy-app-PACKAGE-0", 10123, false},
		{"app-delayed", "yuy-app-PACKAGE-0", 10123, true},
		{"same-chain-unmatched", "", 10124, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			first, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)})
			if err != nil {
				t.Fatal(err)
			}
			defer first.Close()
			exitPort := ownerEndpoint(t, "unexpected-bypass")
			text := fmt.Sprintf(ownerConfig, first.Addr().(*net.TCPAddr).Port, exitPort, "p_selected")
			text = strings.NewReplacer(
				`"protocol":"tun"`, `"protocol":"tun","sniffing":{"enabled":true,"destOverride":["tls"]}`,
				`"tag":"p_selected"`, `"tag":"p_selected","streamSettings":{"sockopt":{"dialerProxy":"p_default"}}`,
				`"outboundTag":"p_default"`, `"outboundTag":"p_selected"`,
			).Replace(text)
			cfg, err := serial.LoadJSONConfig(strings.NewReader(text))
			if err != nil {
				t.Fatal(err)
			}
			reports := make(chan bool, 2)
			ctx, err := ownerContext(cfg, 1, &session.AndroidOwnerGuard{
				Lookup: func(_, dst xnet.Destination) int {
					if dst != dest {
						t.Error("owner lookup lost original destination")
					}
					return tc.uid
				},
				Report: func(uid int, rule, outbound string, domain bool) {
					if uid != tc.uid || rule != tc.rule || outbound != "p_selected" {
						t.Errorf("unexpected route uid=%d rule=%q outbound=%q", uid, rule, outbound)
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
			app, stream := net.Pipe()
			defer app.Close()
			deadline := time.Now().Add(5 * time.Second)
			app.SetDeadline(deadline)
			first.SetDeadline(deadline)
			done := make(chan struct{})
			go func() {
				defer close(done)
				handler.Proxy.(*tun.Handler).HandleConnection(tunFlow{stream}, dest)
			}()
			if tc.delayed {
				time.Sleep(400 * time.Millisecond)
			}
			go tls.Client(app, &tls.Config{ServerName: host}).Handshake()
			conn, err := first.Accept()
			if err != nil {
				t.Fatal(err)
			}
			defer conn.Close()
			conn.SetDeadline(deadline)
			connect := func(hop string, addr []byte, port uint16) {
				t.Helper()
				request := binary.BigEndian.AppendUint16(append([]byte{5, 1, 0}, addr...), port)
				for _, exchange := range []struct{ want, reply []byte }{
					{[]byte{5, 1, 0}, []byte{5, 0}},
					{request, []byte{5, 0, 0, 1, 127, 0, 0, 1, 0, 0}},
				} {
					got := make([]byte, len(exchange.want))
					if _, err := io.ReadFull(conn, got); err != nil || !bytes.Equal(got, exchange.want) {
						t.Fatalf("%s SOCKS got %x, want %x, err=%v", hop, got, exchange.want, err)
					}
					if _, err := conn.Write(exchange.reply); err != nil {
						t.Fatal(err)
					}
				}
			}
			connect("first", []byte{1, 127, 0, 0, 1}, uint16(exitPort))
			target := append([]byte{1}, dest.Address.IP().To4()...)
			if tc.rule != "" {
				target = append([]byte{3, byte(len(host))}, host...)
			}
			connect("exit", target, uint16(dest.Port))
			// Stop after decoding the ClientHello. No server certificate is needed.
			var sni string
			server := tls.Server(conn, &tls.Config{GetConfigForClient: func(info *tls.ClientHelloInfo) (*tls.Config, error) {
				sni = info.ServerName
				return nil, io.EOF
			}})
			if err := server.Handshake(); sni != host {
				t.Fatalf("exit received SNI %q, want %q, err=%v", sni, host, err)
			}
			conn.Close()
			app.Close()
			select {
			case <-done:
			case <-time.After(5 * time.Second):
				t.Fatal("TUN did not close")
			}
			if len(reports) != 1 || <-reports != (tc.rule != "") {
				t.Fatal("chain destination evidence disagrees with exit")
			}
		})
	}
}
