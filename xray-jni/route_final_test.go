package main

import (
	"context"
	"encoding/json"
	"os"
	"testing"

	"github.com/xtls/xray-core/app/dns/types"
	"github.com/xtls/xray-core/app/router"
	routingSession "github.com/xtls/xray-core/app/router/session"
	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/session"
	"github.com/xtls/xray-core/infra/conf"
)

type routeLookup struct{ calls int }

func (d *routeLookup) LookupIP(_ context.Context, domain string, _ dns.IPOption) ([]xnet.IP, uint32, error) {
	d.calls++
	switch domain {
	case "private.test":
		return []xnet.IP{xnet.ParseIP("10.1.2.3")}, 60, nil
	case "other.test":
		return []xnet.IP{xnet.ParseIP("192.0.2.1")}, 60, nil
	case "empty.test":
		return nil, 0, dns.ErrEmptyResponse
	}
	return []xnet.IP{xnet.ParseIP("192.0.2.1"), xnet.ParseIP("203.0.113.7")}, 60, nil
}

// Exercise the actual generated chain rules and Xray router. Only DNS is stubbed.
func TestAndroidKernelFinalAfterIP(t *testing.T) {
	raw, err := os.ReadFile("testdata/chain-two-hop.json")
	if err != nil {
		t.Fatal(err)
	}
	var sample struct{ Routing conf.RouterConfig }
	if err := json.Unmarshal(raw, &sample); err != nil {
		t.Fatal(err)
	}
	const final = "c_chainmain_1"
	for _, tc := range []struct {
		name, inbound, target, want string
		lookups                     int
		skip, asIs                  bool
	}{
		{"cidr", "tun-in", "cidr.test", "direct", 1, false, false},
		{"lan", "tun-in", "private.test", "direct", 1, false, false},
		{"domain first", "tun-in", "example.com", final, 0, false, false},
		{"literal", "tun-in", "203.0.113.9", "direct", 0, false, false},
		{"unmatched IP", "tun-in", "192.0.2.1", final, 0, false, false},
		{"final", "tun-in", "other.test", final, 1, false, false},
		{"empty answer", "tun-in", "empty.test", final, 1, false, false},
		{"skip DNS", "tun-in", "cidr.test", final, 0, true, false},
		{"forced mixed", "mixed-in", "cidr.test", final, 0, false, false},
		{"DNS inbound", "dns-direct", "other.test", "direct", 0, false, false},
		{"AsIs", "tun-in", "cidr.test", final, 0, false, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			cfg, err := sample.Routing.Build()
			if err != nil {
				t.Fatal(err)
			}
			if cfg.DomainStrategy != router.Config_IpIfNonMatch {
				t.Fatal("missing IPIfNonMatch")
			}
			if tc.asIs {
				cfg.DomainStrategy = router.Config_AsIs
			}
			dns := new(routeLookup)
			r := new(router.Router)
			if err := r.Init(t.Context(), cfg, dns, nil, nil); err != nil {
				t.Fatal(err)
			}
			defer r.Close()
			route, err := r.PickRoute(&routingSession.Context{
				Ctx:      t.Context(),
				Inbound:  &session.Inbound{Tag: tc.inbound},
				Outbound: &session.Outbound{Target: xnet.TCPDestination(xnet.ParseAddress(tc.target), 443)},
				Content:  &session.Content{SkipDNSResolve: tc.skip},
			})
			if err != nil {
				t.Fatal(err)
			}
			if route.GetOutboundTag() != tc.want || dns.calls != tc.lookups {
				t.Fatalf("got %s after %d lookups, want %s after %d", route.GetOutboundTag(), dns.calls, tc.want, tc.lookups)
			}
		})
	}
}
