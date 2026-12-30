package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"net"
	"os"
	"sync/atomic"
	"testing"

	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/features/dns"
	"github.com/xtls/xray-core/infra/conf/serial"
	"golang.org/x/net/dns/dnsmessage"
)

// Each upstream has a distinct socket. Return NODATA on the first query for
// empty.* and a usable answer on retry, all within the default negative TTL.
func dnsPeer(t *testing.T, tag string, count *atomic.Int32) int {
	t.Helper()
	conn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { conn.Close() })
	go func() {
		var packet [1500]byte
		seen := make(map[dnsmessage.Question]bool)
		for {
			n, src, err := conn.ReadFromUDP(packet[:])
			if err != nil {
				return
			}
			count.Add(1)
			var msg dnsmessage.Message
			if err := msg.Unpack(packet[:n]); err != nil || len(msg.Questions) != 1 {
				t.Errorf("unexpected DNS query: %v", err)
				return
			}
			q := msg.Questions[0]
			name := q.Name.String()
			want := map[string]string{"empty.test.": "dns-remote", "empty.lan.": "dns-lan", "example.com.": "dns-direct"}
			if want[name] != tag {
				t.Errorf("%s reached %s, want %s", name, tag, want[name])
			}
			msg.Response = true
			if seen[q] || name == "example.com." {
				var body dnsmessage.ResourceBody = &dnsmessage.AResource{A: [4]byte{192, 0, 2, 1}}
				if q.Type == dnsmessage.TypeAAAA {
					body = &dnsmessage.AAAAResource{AAAA: [16]byte{0x20, 1, 0xd, 0xb8, 15: 1}}
				}
				msg.Answers = []dnsmessage.Resource{{Header: dnsmessage.ResourceHeader{Name: q.Name, Class: q.Class, TTL: 60}, Body: body}}
			}
			seen[q] = true
			b, err := msg.Pack()
			if err != nil {
				t.Error(err)
				return
			}
			if _, err := conn.WriteToUDP(b, src); err != nil {
				return
			}
		}
	}()
	return conn.LocalAddr().(*net.UDPAddr).Port
}

// Load the generator's DNS policy verbatim except for the transport endpoints.
// Only the test peers are reachable, via a local freedom outbound.
func TestAndroidDNS(t *testing.T) {
	for _, golden := range []string{"chain-two-hop", "fakeip-dns"} {
		t.Run(golden, func(t *testing.T) {
			raw, err := os.ReadFile("testdata/" + golden + ".json")
			if err != nil {
				t.Fatal(err)
			}
			var sample map[string]any
			if err := json.Unmarshal(raw, &sample); err != nil {
				t.Fatal(err)
			}
			var lan, remote, direct atomic.Int32
			peers := map[string]*atomic.Int32{"dns-lan": &lan, "dns-remote": &remote, "dns-direct": &direct}
			for _, item := range sample["dns"].(map[string]any)["servers"].([]any) {
				s := item.(map[string]any)
				if s["address"] != "fakedns" {
					s["address"] = "127.0.0.1"
					tag := s["tag"].(string)
					if peers[tag] == nil {
						t.Fatalf("unexpected DNS peer %q", tag)
					}
					s["port"] = dnsPeer(t, tag, peers[tag])
				}
			}
			cfg := map[string]any{
				"dns": sample["dns"], "fakeDns": sample["fakeDns"],
				"outbounds": []any{map[string]string{"tag": "test", "protocol": "freedom"}},
				"routing":   map[string]any{"rules": []any{map[string]string{"type": "field", "network": "udp", "outboundTag": "test"}}},
			}
			data, err := json.Marshal(cfg)
			if err != nil {
				t.Fatal(err)
			}
			config, err := serial.LoadJSONConfig(bytes.NewReader(data))
			if err != nil {
				t.Fatal(err)
			}
			inst, err := core.New(config)
			if err != nil {
				t.Fatal(err)
			}
			defer inst.Close()
			if err := inst.Start(); err != nil {
				t.Fatal(err)
			}
			client := inst.GetFeature(dns.ClientType()).(dns.Client)
			// Check the cached answer after the other queries: the pinned core
			// publishes a successful answer just before its cache write.
			for _, phase := range []string{"retry", "cache"} {
				for _, name := range []string{"empty.test", "empty.lan"} {
					for _, opt := range []dns.IPOption{{IPv4Enable: true}, {IPv6Enable: true}} {
						if phase == "retry" {
							if ips, _, err := client.LookupIP(name, opt); !errors.Is(err, dns.ErrEmptyResponse) || len(ips) != 0 {
								t.Fatalf("%s: expected empty response without fallback, got %v, %v", name, ips, err)
							}
						}
						if ips, _, err := client.LookupIP(name, opt); err != nil || len(ips) != 1 || (ips[0].To4() != nil) != opt.IPv4Enable {
							t.Fatalf("%s %s: %v, %v", name, phase, ips, err)
						}
					}
				}
			}
			if remote.Load() != 4 || lan.Load() != 4 || direct.Load() != 0 {
				t.Fatalf("want only two requests per family and resolver, got remote=%d LAN=%d direct=%d", remote.Load(), lan.Load(), direct.Load())
			}
			if golden == "fakeip-dns" {
				opt := dns.IPOption{IPv4Enable: true, FakeEnable: true}
				_, pool, _ := net.ParseCIDR("198.18.0.0/15")
				if ips, _, err := client.LookupIP("fake.test", opt); err != nil || len(ips) != 1 || !pool.Contains(ips[0]) {
					t.Fatalf("expected FakeIP, got %v, %v", ips, err)
				}
				if ips, _, err := client.LookupIP("example.com", opt); err != nil || len(ips) != 1 || direct.Load() != 1 || remote.Load() != 4 || lan.Load() != 4 {
					t.Fatalf("bootstrap must only query direct DNS, got %v, %v", ips, err)
				}
			}
		})
	}
}
