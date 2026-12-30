package main

import (
	"bytes"
	"encoding/json"
	"os"
	"testing"

	"github.com/xtls/xray-core/app/proxyman"
	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/infra/conf/serial"
	"github.com/xtls/xray-core/proxy/vless"
	"github.com/xtls/xray-core/proxy/vless/outbound"
	"github.com/xtls/xray-core/transport/internet/reality"
)

func parsedOutbound(t *testing.T, golden, tag string) (*core.OutboundHandlerConfig, *proxyman.SenderConfig) {
	t.Helper()
	raw, err := os.ReadFile("testdata/" + golden + ".json")
	if err != nil {
		t.Fatal(err)
	}
	cfg, err := serial.LoadJSONConfig(bytes.NewReader(raw))
	if err != nil {
		t.Fatal(err)
	}
	for _, handler := range cfg.Outbound {
		if handler.Tag == tag {
			sender, err := handler.SenderSettings.GetInstance()
			if err != nil {
				t.Fatal(err)
			}
			return handler, sender.(*proxyman.SenderConfig)
		}
	}
	t.Fatalf("missing %s outbound", tag)
	return nil, nil
}

// Check the fields that actually reach the core, including ones that a
// successful JSON parse alone cannot prove were consumed.
func TestAndroidKernelSettings(t *testing.T) {
	_, hop := parsedOutbound(t, "chain-two-hop", "c_chainmain_1")
	if hop.GetStreamSettings().GetSocketSettings().GetDialerProxy() != "c_chainmain_0" {
		t.Fatal("chain exit lost its dialerProxy")
	}
	handler, sender := parsedOutbound(t, "xhttp-vless-encryption", "p_realityvision1")
	security := sender.GetStreamSettings().GetSecuritySettings()
	if len(security) != 1 {
		t.Fatal("missing REALITY settings")
	}
	settings, err := security[0].GetInstance()
	if err != nil {
		t.Fatal(err)
	}
	r, ok := settings.(*reality.Config)
	if !ok || len(r.PublicKey) != 32 || r.Fingerprint != "chrome" || len(r.ShortId) != 8 || r.ShortId[0] != 1 || r.ShortId[1] != 0x23 {
		t.Fatal("REALITY parameters lost or changed")
	}
	proxy, err := handler.ProxySettings.GetInstance()
	if err != nil {
		t.Fatal(err)
	}
	account, err := proxy.(*outbound.Config).GetVnext().GetUser().GetAccount().GetInstance()
	if err != nil {
		t.Fatal(err)
	}
	user := account.(*vless.Account)
	if user.Flow != "xtls-rprx-vision" || user.Seconds != 1 || user.Encryption == "" || user.Encryption == "none" {
		t.Fatal("VLESS vision or ML-KEM 0-RTT settings lost")
	}
}

// v26.12.22 replaced the feature registry with instance fields. Exercise
// the actual manager and the same Start/QueryStats/Stop path as JNI.
func TestAndroidKernelStats(t *testing.T) {
	if Version() != "26.12.22" {
		t.Fatalf("unexpected Xray version %q", Version())
	}
	const cfg = `{
        "stats": {},
        "policy":{"system":{"statsOutboundUplink":true,"statsOutboundDownlink":true}},
        "outbounds":[{"tag":"direct","protocol":"freedom"}],
        "routing":{"rules":[{"type":"field","network":"tcp,udp","outboundTag":"direct"}]}
    }`
	if err := Start(cfg, 0, t.TempDir(), 0); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = Stop() })
	for direction, count := range map[string]int64{"uplink": 7, "downlink": 23} {
		counter := instance.Stats.GetCounter("outbound>>>direct>>>traffic>>>" + direction)
		if counter == nil {
			t.Fatalf("missing outbound counter %s", direction)
		}
		counter.Add(count)
	}
	var traffic map[string]outboundTraffic
	if err := json.Unmarshal([]byte(QueryStats()), &traffic); err != nil {
		t.Fatal(err)
	}
	if len(traffic) != 1 || traffic["direct"] != (outboundTraffic{Uplink: 7, Downlink: 23}) {
		t.Fatalf("incorrect counters: %v", traffic)
	}
	if err := Stop(); err != nil || QueryStats() != "{}" {
		t.Fatalf("stale counters after stop: err=%v stats=%s", err, QueryStats())
	}
}
