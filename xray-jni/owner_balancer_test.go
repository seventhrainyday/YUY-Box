package main

import (
	"context"
	"fmt"
	"io"
	"net"
	"strings"
	"testing"
	"time"

	"github.com/xtls/xray-core/app/proxyman/outbound"
	"github.com/xtls/xray-core/common/buf"
	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/session"
	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/infra/conf/serial"
	"github.com/xtls/xray-core/proxy/tun"
)

// Capture what each protocol would get after Xray's outbound Dispatch. This
// keeps the WireGuard device offline and does not require a remote peer.
type ownerMemberProbe struct{ flow *session.Outbound }

func (p *ownerMemberProbe) Process(ctx context.Context, _ *buf.Link) error {
	flows := session.OutboundsFromContext(ctx)
	p.flow = flows[len(flows)-1]
	return nil
}

func TestAndroidOwnerBalancerSwitch(t *testing.T) {
	// Deliberately give all members the same tag format. A name or a cached
	// capability of the fallback cannot identify the actual outbound protocol.
	const config = `{
		"inbounds":[{"tag":"tun-in","protocol":"tun","settings":{"name":"testtun"},
			"sniffing":{"enabled":true,"destOverride":["http"]}}],
		"outbounds":[
			{"tag":"p_a$","protocol":"socks","settings":{"address":"127.0.0.1","port":1080}},
			{"tag":"p_b$","protocol":"freedom"},
			{"tag":"p_c$","protocol":"wireguard","settings":{"noKernelTun":true,"secretKey":"%s",
				"peers":[{"publicKey":"%s","endpoint":"127.0.0.1:51820"}]}}
		],
		"observatory":{"subjectSelector":["p_"]},
		"routing":{"balancers":[{"tag":"g_auto","selector":["p_"],"strategy":{"type":"leastPing"},"fallbackTag":"p_a$"}],
			"rules":[{"type":"field","ruleTag":"yuy-app-PACKAGE-0","inboundTag":["tun-in"],"user":["yuy-uid-10123"],"balancerTag":"g_auto"}]}
	}`
	cfg, err := serial.LoadJSONConfig(strings.NewReader(fmt.Sprintf(config, strings.Repeat("01", 32), strings.Repeat("02", 32))))
	if err != nil {
		t.Fatal(err)
	}
	ip := xnet.TCPDestination(xnet.ParseAddress("192.0.2.11"), 80)
	domain := xnet.TCPDestination(xnet.ParseAddress("cdn.example.org"), 80)
	var member string
	var reported bool
	ctx, err := ownerContext(cfg, 1, &session.AndroidOwnerGuard{
		Lookup: func(_, dst xnet.Destination) int {
			if dst != ip {
				t.Errorf("owner lookup saw %v instead of %v", dst, ip)
			}
			return 10123
		},
		Report: func(uid int, rule, tag string, named bool) {
			if reported || uid != 10123 || rule != "yuy-app-PACKAGE-0" || tag != member || named != (tag == "p_a$") {
				t.Errorf("unexpected report for %s: %d %s %s domain=%t", member, uid, rule, tag, named)
			}
			reported = true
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
	probes := make(map[string]*ownerMemberProbe)
	for _, out := range cfg.Outbound {
		h := inst.Outbound.GetHandler(out.Tag).(*outbound.Handler)
		original := h.Proxy
		defer func() { h.Proxy = original }()
		probes[out.Tag] = &ownerMemberProbe{}
		h.Proxy = probes[out.Tag]
	}
	for _, member = range []string{"p_a$", "p_b$", "p_c$", "p_a$"} {
		if err := inst.Router.SetOverrideTarget("g_auto", member); err != nil {
			t.Fatal(err)
		}
		reported = false
		probe := probes[member]
		probe.flow = nil
		client, stream := net.Pipe()
		client.SetDeadline(time.Now().Add(5 * time.Second))
		go io.WriteString(client, "GET / HTTP/1.1\r\nHost: cdn.example.org\r\n\r\n")
		handler.Proxy.(*tun.Handler).HandleConnection(tunFlow{stream}, ip)
		client.Close()
		want := ip
		if member == "p_a$" {
			want = domain
		}
		flow := probe.flow
		if !reported || flow == nil || flow.Tag != member || flow.OriginalTarget != ip || flow.RouteTarget != domain || flow.Target != want {
			t.Fatalf("%s: reported=%t flow=%+v, want sniffed %v and dial %v", member, reported, flow, domain, want)
		}
	}
}
