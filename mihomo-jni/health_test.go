package main

import (
	"crypto/rand"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"testing"
	"time"

	"github.com/metacubex/mihomo/adapter"
	"github.com/metacubex/mihomo/adapter/outbound"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/hub/route"
	"github.com/metacubex/mihomo/tunnel"
)

func TestAppRouteHealthTargetStatus(t *testing.T) {
	proxy := adapter.NewProxy(outbound.NewDirect())
	old, providers := tunnel.UpdateProxies(map[string]C.Proxy{"p_fixture": proxy}, nil)
	defer tunnel.UpdateProxies(old, providers)
	controller := fmt.Sprintf("127.0.0.1:%d", freeLoopbackPort(t))
	secret := rand.Text()
	route.ReCreateServer(&route.Config{Addr: controller, Secret: secret})
	defer func() {
		route.ReCreateServer(&route.Config{})
		if err := waitTCPClosed(controller, 2*time.Second); err != nil {
			t.Error(err)
		}
	}()
	if err := waitTCPListening(controller, 2*time.Second); err != nil {
		t.Fatal(err)
	}
	client := &http.Client{Timeout: 4 * time.Second, Transport: &http.Transport{DisableKeepAlives: true}}
	check := func(target string, health bool) (int, map[string]int) {
		t.Helper()
		path := "http://" + controller + "/proxies/p_fixture/delay?timeout=2000&url=" + url.QueryEscape(target)
		if health {
			path += "&yuy-health=1"
		}
		req, err := http.NewRequest(http.MethodGet, path, nil)
		if err != nil {
			t.Fatal(err)
		}
		req.Header.Set("Authorization", "Bearer "+secret)
		resp, err := client.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		var data map[string]int
		if resp.StatusCode == 200 {
			if err := json.NewDecoder(resp.Body).Decode(&data); err != nil {
				t.Fatal(err)
			}
		}
		return resp.StatusCode, data
	}
	for _, code := range []int{204, 301, 403, 407, 429, 503, 504} {
		target := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.Method != http.MethodHead {
				t.Error("expected HEAD")
			}
			w.WriteHeader(code)
		}))
		before := len(proxy.DelayHistory())
		status, reply := check(target.URL, true)
		if status != 200 || reply["targetStatus"] != code {
			t.Fatalf("HTTP %d returned %d: %v", code, status, reply)
		}
		if code < 400 {
			if reply["delay"] <= 0 || len(proxy.DelayHistory()) != before+1 {
				t.Fatal("successful sample not recorded")
			}
		} else if reply["delay"] != 0 || len(proxy.DelayHistory()) != before || len(proxy.DelayHistoryForTestUrl(target.URL)) != 0 {
			t.Fatalf("HTTP %d changed the node delay", code)
		}
		if code == 504 {
			ordinaryStatus, ordinary := check(target.URL, false)
			if ordinaryStatus != 200 || ordinary["delay"] <= 0 || len(ordinary) != 1 {
				t.Error("ordinary delay semantics changed")
			}
		}
		target.Close()
		if code == 504 {
			if status, _ := check(target.URL, true); status != 504 {
				t.Fatalf("transport failure returned %d", status)
			}
		}
	}
}
