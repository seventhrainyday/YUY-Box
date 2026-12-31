package main

import (
	"context"
	"fmt"
	"io"
	"net"
	"strings"
	"testing"
	"time"

	"github.com/xtls/xray-core/common"
	"github.com/xtls/xray-core/common/buf"
	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/session"
	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/infra/conf/serial"
	"github.com/xtls/xray-core/proxy/tun"
)

// A loopback peer returns its unique marker only after receiving the payload.
// The two proxy peers also require a real SOCKS5 CONNECT handshake from Xray.
func ownerEndpoint(t *testing.T, marker string) int {
	t.Helper()
	listener, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { listener.Close() })
	go func() {
		for {
			c, err := listener.Accept()
			if err != nil {
				return
			}
			func() {
				defer c.Close()
				c.SetDeadline(time.Now().Add(4 * time.Second))
				b := make([]byte, 10)
				if marker != "direct" {
					if _, err := io.ReadFull(c, b[:3]); err != nil || b[0] != 5 || b[2] != 0 {
						return
					}
					c.Write([]byte{5, 0})
					if _, err := io.ReadFull(c, b); err != nil || b[1] != 1 || b[3] != 1 {
						return
					}
					b[1] = 0
					c.Write(b)
				}
				if _, err := io.ReadFull(c, b[:4]); err == nil && string(b[:4]) == "ping" {
					io.WriteString(c, marker)
				}
			}()
		}
	}()
	return listener.Addr().(*net.TCPAddr).Port
}

type tunFlow struct{ net.Conn }

func (tunFlow) RemoteAddr() net.Addr {
	return &net.TCPAddr{IP: net.IPv4(192, 0, 2, 9), Port: 42001}
}

const ownerConfig = `{
    "inbounds":[{"tag":"tun-in","protocol":"tun","settings":{"name":"testtun"}}],
    "outbounds":[
        {"tag":"p_default","protocol":"socks","settings":{"address":"127.0.0.1","port":%d}},
        {"tag":"p_selected","protocol":"socks","settings":{"address":"127.0.0.1","port":%d}},
        {"tag":"direct","protocol":"freedom"},
        {"tag":"block","protocol":"blackhole"}
    ],
    "routing":{"rules":[
        {"type":"field","ruleTag":"yuy-app-PACKAGE-0","inboundTag":["tun-in"],"user":["yuy-uid-10123"],"outboundTag":"%s"},
        {"type":"field","network":"tcp,udp","outboundTag":"p_default"}
    ]}
}`

// Exercise the pinned TUN handler, dispatcher, matcher and outbound engines.
// The host-side fixture supplies the socket owner and an in-memory TUN TCP
// stream. No Android permission, public endpoint or local VPN is required.
func TestAndroidOwnerRoutes(t *testing.T) {
	dest := xnet.TCPDestination(xnet.LocalHostIP, xnet.Port(ownerEndpoint(t, "direct")))
	fallback := ownerEndpoint(t, "p_default")
	selected := ownerEndpoint(t, "p_selected")
	for _, tc := range []struct {
		uid                           int
		target, rule, outbound, reply string
	}{
		{10123, "p_selected", "yuy-app-PACKAGE-0", "p_selected", "p_selected"},
		{10123, "direct", "yuy-app-PACKAGE-0", "direct", "direct"},
		{10123, "block", "yuy-app-PACKAGE-0", "block", ""},
		{10124, "p_selected", "", "p_default", "p_default"},
		{-1, "direct", "owner-unavailable", "reject", ""},
	} {
		t.Run(fmt.Sprint(tc.uid, "_", tc.target), func(t *testing.T) {
			cfg, err := serial.LoadJSONConfig(strings.NewReader(fmt.Sprintf(ownerConfig, fallback, selected, tc.target)))
			if err != nil {
				t.Fatal(err)
			}
			reports := make(chan string, 2)
			ctx, err := ownerContext(cfg, 1, &session.AndroidOwnerGuard{
				Lookup: func(src, dst xnet.Destination) int {
					if src != xnet.DestinationFromAddr(tunFlow{}.RemoteAddr()) || dst != dest {
						t.Error("wrong original tuple")
						return -1
					}
					return tc.uid
				},
				Report: func(uid int, rule, outbound string, domain bool) {
					if uid != tc.uid || rule != tc.rule || outbound != tc.outbound {
						t.Errorf("unexpected route uid=%d rule=%s outbound=%s", uid, rule, outbound)
					}
					if rule == "" {
						rule = "other"
					}
					reports <- fmt.Sprintf("[app-route] Xray uid=%d rule=%s outbound=%s", uid, strings.TrimPrefix(rule, "yuy-app-"), outbound)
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
			app.SetDeadline(time.Now().Add(5 * time.Second))
			done := make(chan struct{})
			go func() {
				defer close(done)
				handler.Proxy.(*tun.Handler).HandleConnection(tunFlow{stream}, dest)
			}()
			app.Write([]byte("ping"))
			buf := make([]byte, max(1, len(tc.reply)))
			n, err := io.ReadFull(app, buf)
			if string(buf[:n]) != tc.reply || tc.reply == "" && err != io.EOF {
				t.Fatalf("actual peer %q, want %q, err=%v", buf[:n], tc.reply, err)
			}
			app.Close()
			select {
			case <-done:
			case <-time.After(5 * time.Second):
				t.Fatal("TUN connection did not close")
			}
			if len(reports) != 1 {
				t.Fatalf("got %d route events, want one", len(reports))
			}
			t.Logf("%s peer=%q", <-reports, buf[:n])
		})
	}
}

func TestAndroidOwnerRejectsMalformedRules(t *testing.T) {
	base := fmt.Sprintf(ownerConfig, 1081, 1082, "direct")
	for _, tc := range []struct{ from, to string }{
		{"yuy-uid-10123", "yuy-uid-0"},
		{"yuy-uid-10123", "regexp:.*"},
		{"[\"tun-in\"]", "[\"mixed-in\"]"},
		{"\"outboundTag\":\"direct\"", "\"outboundTag\":\"missing\""},
		{`"outboundTag":"direct"`, `"balancerTag":"missing"`},
		{"yuy-app-PACKAGE-0", "untagged"},
	} {
		cfg, err := serial.LoadJSONConfig(strings.NewReader(strings.Replace(base, tc.from, tc.to, 1)))
		if err != nil {
			t.Fatal(err)
		}
		if _, err := ownerContext(cfg, 1, jniOwnerGuard(1)); err == nil {
			t.Errorf("accepted %s", tc.to)
		}
	}
	cfg, err := serial.LoadJSONConfig(strings.NewReader(base))
	if err != nil {
		t.Fatal(err)
	}
	if _, err := ownerContext(cfg, 0, jniOwnerGuard(1)); err == nil {
		t.Error("accepted missing TUN")
	}
	if _, err := ownerContext(cfg, 1, nil); err == nil {
		t.Error("accepted missing callback")
	}
	if _, err := ownerContext(&core.Config{}, 0, nil); err != nil {
		t.Fatal("unguarded session requires callback")
	}
}

func TestAndroidOwnerTunDescriptor(t *testing.T) {
	cfg, err := serial.LoadJSONConfig(strings.NewReader(`{"inbounds":[{"tag":"tun-in","protocol":"tun","settings":{"name":"testtun"}}]}`))
	if err != nil {
		t.Fatal(err)
	}
	if _, err := ownerContext(cfg, 0, nil); err == nil {
		t.Fatal("unprotected TUN accepted descriptor zero")
	}
	if _, err := ownerContext(cfg, 1, nil); err != nil {
		t.Fatal(err)
	}
	cfg.Inbound = append(cfg.Inbound, cfg.Inbound[0])
	if _, err := ownerContext(cfg, 1, nil); err == nil {
		t.Fatal("accepted two readers of the same TUN fd")
	}
}

// Without a TUN reporter a failed PickRoute used to select the first outbound
// (freedom). Exercise the actual dispatcher and a reachable TCP/UDP destination.
func TestAndroidOwnerUnguardedDispatch(t *testing.T) {
	tcp := xnet.TCPDestination(xnet.LocalHostIP, xnet.Port(ownerEndpoint(t, "direct")))
	sink, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer sink.Close()
	udp := xnet.UDPDestination(xnet.LocalHostIP, xnet.Port(sink.LocalAddr().(*net.UDPAddr).Port))
	go func() {
		var data [16]byte
		for {
			n, peer, err := sink.ReadFromUDP(data[:])
			if err != nil {
				return
			}
			if string(data[:n]) == "ping" {
				sink.WriteToUDP([]byte("direct"), peer)
			}
		}
	}()
	for _, tc := range []struct {
		name, target string
		direct       bool
	}{
		{"explicit-direct", `"outboundTag":"direct"`, true},
		{"empty-balancer", `"balancerTag":"empty"`, false},
		{"missing-handler", `"outboundTag":"missing"`, false},
		{"no-match", `"outboundTag":"direct","inboundTag":["tun-in"]`, false},
	} {
		raw := `{"outbounds":[{"tag":"direct","protocol":"freedom"}],
			"routing":{"balancers":[{"tag":"empty","selector":["p_absent"]}],
			"rules":[{"type":"field","network":"tcp,udp",` + tc.target + `}]}}`
		cfg, err := serial.LoadJSONConfig(strings.NewReader(raw))
		if err != nil {
			t.Fatal(err)
		}
		inst, err := core.New(cfg)
		if err != nil {
			t.Fatal(err)
		}
		d := inst.Dispatcher
		for tag, dest := range map[string]xnet.Destination{"mixed-in": tcp, "dns-remote": udp, "dns-direct": tcp, "dns-lan": udp} {
			t.Run(tc.name+"/"+tag, func(t *testing.T) {
				ob := &session.Outbound{}
				ctx := session.ContextWithInbound(context.Background(), &session.Inbound{Tag: tag})
				ctx = session.ContextWithOutbounds(ctx, []*session.Outbound{ob})
				link, err := d.Dispatch(ctx, dest)
				if err != nil {
					t.Fatal(err)
				}
				defer common.Interrupt(link.Reader)
				defer common.Close(link.Writer)
				// A rejection can close the uplink before the first write.
				_ = link.Writer.WriteMultiBuffer(buf.MergeBytes(nil, []byte("ping")))
				data, err := link.Reader.(buf.TimeoutReader).ReadMultiBufferTimeout(3 * time.Second)
				defer buf.ReleaseMulti(data)
				if err == buf.ErrReadTimeout {
					t.Fatal("dispatch did not close or reply")
				}
				if tc.direct {
					if err != nil || data.String() != "direct" || ob.Tag != "direct" {
						t.Fatalf("explicit direct failed: tag=%q data=%q err=%v", ob.Tag, data.String(), err)
					}
				} else if err != io.EOF || !data.IsEmpty() || ob.Tag != "" {
					t.Fatalf("route failure escaped: tag=%q data=%q err=%v", ob.Tag, data.String(), err)
				}
			})
		}
		inst.Close()
	}
}

func TestAndroidOwnerTunIPv6Policy(t *testing.T) {
	for _, tc := range []struct {
		tag, outbound    string
		blocked, invalid bool
	}{
		{"yuy-block-ipv6", "block", true, false},
		{"user-rule", "block", false, false},
		{"yuy-block-ipv6", "direct", false, true},
	} {
		const input = `{
			"inbounds":[{"tag":"tun-in","protocol":"tun","settings":{"name":"testtun"}}],
			"routing":{"rules":[{"type":"field","ruleTag":"%s","ip":["::/0"],"outboundTag":"%s"}]}
		}`
		cfg, err := serial.LoadJSONConfig(strings.NewReader(fmt.Sprintf(input, tc.tag, tc.outbound)))
		if err != nil {
			t.Fatal(err)
		}
		ctx, err := ownerContext(cfg, 1, nil)
		if (err != nil) != tc.invalid {
			t.Fatalf("bad IPv6 policy validation for %s: %v", tc.tag, err)
		}
		if err == nil && (ctx.Value(tun.AndroidBlockIPv6Key{}) == true) != tc.blocked {
			t.Fatal("wrong TUN IPv6 policy")
		}
	}
}

func TestAndroidOwnerHealthRuleScope(t *testing.T) {
	const listener = `{"tag":"route-probe","protocol":"http","listen":"127.0.0.1","port":2081,"settings":{"accounts":[{"user":"yuy-health","pass":"test-only"}]}}`
	const health = `{"type":"field","inboundTag":["route-probe"],"user":["yuy-health"],"outboundTag":"p_selected"}`
	base := fmt.Sprintf(ownerConfig, 1081, 1082, "block")
	base = strings.Replace(base, `"inbounds":[`, `"inbounds":[`+listener+",", 1)
	check := func(text string, guard *session.AndroidOwnerGuard, valid bool) {
		t.Helper()
		cfg, err := serial.LoadJSONConfig(strings.NewReader(text))
		if err != nil {
			t.Fatal(err)
		}
		if _, err := ownerContext(cfg, 1, guard); (err == nil) != valid {
			t.Fatalf("owner validation expected valid=%t, got %v", valid, err)
		}
	}
	withHealth := strings.Replace(base, `"rules":[`, `"rules":[`+health+",", 1)
	check(withHealth, jniOwnerGuard(1), true)
	check(withHealth, nil, false)
	for _, tc := range []struct{ from, to string }{
		{`"user":"yuy-health"`, `"user":"other"`},
		{`["route-probe"]`, `["tun-in"]`},
		{`["route-probe"]`, `["route-probe","mixed-in"]`},
		{`["yuy-health"]`, `["yuy-health","yuy-probe"]`},
		{`["yuy-health"]`, `["yuy-uid-10123"]`},
		{`"inboundTag":["route-probe"]`, `"ruleTag":"yuy-app-PACKAGE-1","inboundTag":["route-probe"]`},
		{`"outboundTag":"p_selected"`, `"outboundTag":"missing"`},
		{`"outboundTag":"p_selected"`, `"balancerTag":"missing"`},
	} {
		changed := strings.Replace(withHealth, tc.from, tc.to, 1)
		if changed == withHealth {
			t.Fatal("missing test field")
		}
		check(changed, jniOwnerGuard(1), false)
	}
}
