package main

import (
	"fmt"
	"io"
	"net"
	"strings"
	"testing"
	"time"

	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/session"
	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/features/inbound"
	"github.com/xtls/xray-core/infra/conf/serial"
	"github.com/xtls/xray-core/proxy"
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
				Report: func(uid int, rule, outbound string) {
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
			handler, err := inst.GetFeature(inbound.ManagerType()).(inbound.Manager).GetHandler(ctx, "tun-in")
			if err != nil {
				t.Fatal(err)
			}
			app, stream := net.Pipe()
			defer app.Close()
			app.SetDeadline(time.Now().Add(5 * time.Second))
			done := make(chan struct{})
			go func() {
				defer close(done)
				handler.(proxy.GetInbound).GetInbound().(*tun.Handler).HandleConnection(tunFlow{stream}, dest)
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
