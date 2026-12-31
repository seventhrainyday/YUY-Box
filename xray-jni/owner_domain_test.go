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

// Inspect the destination sent on the wire to a loopback proxy, or the TLS
// record delivered to the original loopback listener for freedom.
func TestAndroidOwnerDomainOnWire(t *testing.T) {
	const host = "cdn.example.org"
	const ip = "192.0.2.11"
	const app = "yuy-app-PACKAGE-0"
	for _, tc := range []struct {
		name, rule, member, want                           string
		uid                                                int
		delayed, http, disabled, routeOnly, fake, balanced bool
		firstRule                                          string
	}{
		{name: "warm-browser", uid: 10123, rule: app, member: "p_selected", want: host},
		{name: "cold-browser", uid: 10123, rule: app, member: "p_selected", delayed: true, want: host},
		{name: "cold-http", uid: 10123, rule: app, member: "p_selected", delayed: true, http: true, want: host},
		{name: "url-test-fallback", uid: 10123, rule: app, member: "p_selected$", balanced: true, want: host},
		{name: "url-test-other-member", uid: 10123, rule: app, member: "member$", balanced: true, delayed: true, want: host},
		{name: "url-test-direct", uid: 10123, rule: app, member: "direct", balanced: true, want: "127.0.0.1"},
		{name: "direct", uid: 10123, rule: app, member: "direct", want: "127.0.0.1"},
		{name: "unmatched", uid: 10124, member: "p_default", want: ip},
		{name: "unmatched-cold", uid: 10124, member: "p_default", delayed: true, want: ip},
		{name: "no-app-rules", member: "p_default", want: host},
		{name: "disabled", uid: 10123, rule: app, member: "p_selected", disabled: true, want: ip},
		{name: "route-only", uid: 10123, rule: app, member: "p_selected", routeOnly: true, want: ip},
		{name: "fake-dns-wins-over-sni", uid: 10124, member: "p_default", fake: true, want: "mapped.example.org"},
		{name: "domain-rule-still-matches", uid: 10123, rule: "first", member: "p_default", firstRule: `"domain":["full:cdn.example.org"]`, want: ip},
		{name: "ip-rule-still-matches", uid: 10123, rule: "first", member: "p_default", firstRule: `"ip":["192.0.2.11/32"]`, want: ip},
	} {
		t.Run(tc.name, func(t *testing.T) {
			proxy, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)})
			if err != nil {
				t.Fatal(err)
			}
			defer proxy.Close()
			port := proxy.Addr().(*net.TCPAddr).Port
			dest := xnet.TCPDestination(xnet.ParseAddress(ip), 443)
			// Only the expected member reaches this listener. A mix-up with the
			// other group member cannot pass on the strength of a route log.
			other := ownerEndpoint(t, "unexpected")
			defaultPort, selectedPort := other, port
			if tc.member == "p_default" || tc.member == "member$" {
				defaultPort, selectedPort = port, other
			} else if tc.member == "direct" {
				selectedPort = other
			}
			text := fmt.Sprintf(ownerConfig, defaultPort, selectedPort, "p_selected")
			if tc.uid == 0 {
				text = strings.Replace(text, `"ruleTag":"yuy-app-PACKAGE-0","inboundTag":["tun-in"],"user":["yuy-uid-10123"]`, `"inboundTag":["other"]`, 1)
			}
			if tc.http {
				dest.Port = 80
			}
			if tc.member == "direct" {
				dest = xnet.DestinationFromAddr(proxy.Addr())
				if !tc.balanced {
					text = fmt.Sprintf(ownerConfig, other, other, "direct")
				}
			}
			if tc.balanced {
				text = strings.Replace(text, `"tag":"p_selected"`, `"tag":"p_selected$"`, 1)
				text = strings.Replace(text, `"tag":"p_default"`, `"tag":"member$"`, 1)
				text = strings.Replace(text, `"outboundTag":"p_selected"`, `"balancerTag":"g_auto"`, 1)
				text = strings.Replace(text, `"outboundTag":"p_default"`, `"outboundTag":"member$"`, 1)
				text = strings.Replace(text, `"routing":{`, `"observatory":{"subjectSelector":["p_selected$","member$","direct"]},
					"routing":{"balancers":[{"tag":"g_auto","selector":["p_selected$","member$","direct"],
					"strategy":{"type":"leastPing"},"fallbackTag":"p_selected$"}],`, 1)
			}
			if tc.firstRule != "" {
				text = strings.Replace(text, `"rules":[`, `"rules":[{"type":"field","ruleTag":"first","outboundTag":"p_default",`+tc.firstRule+"},", 1)
			}
			if tc.fake {
				text = strings.Replace(text, `"inbounds":`, `"fakedns":{"ipPool":"198.18.0.0/15","poolSize":64},"inbounds":`, 1)
			}
			if !tc.disabled {
				text = strings.Replace(text, `"protocol":"tun"`, fmt.Sprintf(`"protocol":"tun","sniffing":{"enabled":true,"destOverride":["fakedns","http","tls","quic"],"routeOnly":%t}`, tc.routeOnly), 1)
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
					if uid != tc.uid || rule != tc.rule || outbound != tc.member {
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
			if tc.balanced && tc.member != "p_selected$" {
				if err := inst.Router.SetOverrideTarget("g_auto", tc.member); err != nil {
					t.Fatal(err)
				}
			}
			if tc.fake {
				if err := inst.FakeDNS.(interface{ Start() error }).Start(); err != nil {
					t.Fatal(err)
				}
				dest.Address = inst.FakeDNS.GetFakeIPForDomain(tc.want)[0]
			}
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
			if tc.http {
				go io.WriteString(client, "GET / HTTP/1.1\r\nHost: "+host+"\r\n\r\n")
			} else {
				go tls.Client(client, &tls.Config{ServerName: host}).Handshake()
			}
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
			got := dest.Address.String()
			if tc.member != "direct" {
				if string(read(3)) != "\x05\x01\x00" {
					t.Fatal("SOCKS greeting")
				}
				conn.Write([]byte{5, 0})
				req := read(4)
				switch req[3] {
				case 1:
					got = net.IP(read(4)).String()
				case 3:
					got = string(read(int(read(1)[0])))
				default:
					t.Fatalf("unexpected address type %d", req[3])
				}
				if binary.BigEndian.Uint16(read(2)) != uint16(dest.Port) {
					t.Fatal("SOCKS CONNECT port changed")
				}
				conn.Write([]byte{5, 0, 0, 1, 127, 0, 0, 1, 0, 0})
			}
			if got != tc.want {
				t.Fatalf("destination %s, want %s", got, tc.want)
			}
			if first := read(1)[0]; tc.http && first != 'G' || !tc.http && first != 0x16 {
				t.Fatal("lost stream prefix")
			}
			conn.Close()
			client.Close()
			select {
			case <-done:
			case <-time.After(5 * time.Second):
				t.Fatal("TUN did not close")
			}
			if tc.uid == 0 {
				if len(reports) != 0 {
					t.Fatal("unguarded TUN reported an app route")
				}
			} else if len(reports) != 1 || <-reports != (net.ParseIP(got) == nil) {
				t.Fatal("destination evidence disagrees with peer")
			}
		})
	}
}
