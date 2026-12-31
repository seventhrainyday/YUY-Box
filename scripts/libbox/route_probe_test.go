package daemon_test

import (
	"bufio"
	"context"
	"encoding/base64"
	"errors"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"github.com/sagernet/sing-box/common/urltest"
	"github.com/sagernet/sing-box/daemon"
	"github.com/sagernet/sing-box/experimental/libbox"
	"github.com/sagernet/sing-box/include"
	"github.com/sagernet/sing/service"
)

// Exercise the actual service entry point used by libbox. A reachable port alone
// cannot prove that this session successfully bound the private HTTP inbound.
func TestYuyRouteProbeBindRequired(t *testing.T) {
	reserved, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal("could not reserve a loopback port")
	}
	defer reserved.Close()
	ctx := include.Context(context.Background())
	svc := daemon.NewStartedService(daemon.ServiceOptions{Context: ctx, LogMaxLines: 16})
	defer svc.Close()
	defer svc.CloseService()
	const previous = `{"log":{"disabled":true}}`
	cfg := fmt.Sprintf(`{"log":{"disabled":true},
		"inbounds":[{"type":"http","tag":"route-probe","listen":"127.0.0.1",
		"listen_port":%d,"users":[{"username":"fixture","password":"unused"}]}]}`, reserved.Addr().(*net.TCPAddr).Port)
	start := func(config string) error {
		return svc.StartOrReloadService(ctx, config, &daemon.OverrideOptions{})
	}
	for _, phase := range []string{"start", "reload"} {
		if phase == "reload" && (start(previous) != nil || svc.Instance() == nil) {
			t.Fatal("could not start the previous session")
		}
		if err := start(cfg); !errors.Is(err, syscall.EADDRINUSE) || svc.Instance() != nil {
			t.Fatalf("%s must reject an occupied probe listener without publishing an instance", phase)
		}
	}
	if reserved.Close() != nil || start(cfg) != nil || svc.Instance() == nil {
		t.Fatal("the same probe configuration must start after releasing the port")
	}
}

// Keep the first two rules in sync with RouteProbeSourceTest. The sink sees
// every accepted connection, even when an invalid request fails TLS later.
func TestYuyRouteProbeTLS(t *testing.T) {
	var accepted atomic.Int32
	sink := httptest.NewUnstartedServer(http.NotFoundHandler())
	sink.Config.ConnState = func(_ net.Conn, state http.ConnState) {
		if state == http.StateNew {
			accepted.Add(1)
		}
	}
	sink.StartTLS()
	defer sink.Close()
	reserved, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	addr := reserved.Addr().(*net.TCPAddr)
	if err := reserved.Close(); err != nil {
		t.Fatal(err)
	}
	ctx := include.Context(context.Background())
	svc := daemon.NewStartedService(daemon.ServiceOptions{Context: ctx, LogMaxLines: 16})
	defer svc.Close()
	defer svc.CloseService()
	cfg := fmt.Sprintf(`{"log":{"disabled":true},
		"inbounds":[{"type":"http","tag":"route-probe","listen":"127.0.0.1",
		"listen_port":%d,"users":[{"username":"fixture","password":"unused"}]}],
		"outbounds":[{"type":"direct","tag":"sink"}],
		"route":{"rules":[
			{"inbound":"route-probe","network":"tcp","port":443,"action":"sniff","sniffer":"tls","timeout":"2s"},
			{"type":"logical","mode":"and","rules":[{"inbound":"route-probe"},{"network":"tcp","port":443,"protocol":"tls","invert":true}],"action":"reject"},
			{"action":"sniff"},
			{"inbound":"route-probe","action":"route","outbound":"sink","override_port":%d}
		]}}`, addr.Port, sink.Listener.Addr().(*net.TCPAddr).Port)
	if err := svc.StartOrReloadService(ctx, cfg, &daemon.OverrideOptions{}); err != nil {
		t.Fatal(err)
	}
	for _, request := range []string{"GET http://127.0.0.1:443/", "GET https://127.0.0.1:443/", "CONNECT 127.0.0.1:443"} {
		t.Run(request, func(t *testing.T) {
			conn, err := net.DialTimeout("tcp4", addr.String(), 2*time.Second)
			if err != nil {
				t.Fatal(err)
			}
			defer conn.Close()
			if err := conn.SetDeadline(time.Now().Add(4 * time.Second)); err != nil {
				t.Fatal(err)
			}
			auth := base64.StdEncoding.EncodeToString([]byte("fixture:unused"))
			if _, err := fmt.Fprintf(conn, "%s HTTP/1.1\r\nHost: 127.0.0.1:443\r\nProxy-Authorization: Basic %s\r\n\r\n", request, auth); err != nil {
				t.Fatal(err)
			}
			r := bufio.NewReader(conn)
			resp, err := http.ReadResponse(r, nil)
			if request == "CONNECT 127.0.0.1:443" {
				if err != nil || resp.StatusCode != http.StatusOK {
					t.Fatalf("CONNECT failed: %v", err)
				}
				if _, err := fmt.Fprint(conn, "GET / HTTP/1.1\r\nHost: unit.example\r\n\r\n"); err != nil {
					t.Fatal(err)
				}
				_, err = r.ReadByte()
			} else if err == nil && resp.StatusCode >= 400 {
				err = resp.Body.Close()
				if err == nil && accepted.Load() == 0 {
					return
				}
			}
			if fail, ok := err.(net.Error); err == nil || (ok && fail.Timeout()) || accepted.Load() != 0 {
				t.Fatal("plain probe reached the sink or was not rejected")
			}
		})
	}
	client := sink.Client()
	client.Timeout = 4 * time.Second
	client.Transport.(*http.Transport).Proxy = http.ProxyURL(&url.URL{
		Scheme: "http", Host: addr.String(), User: url.UserPassword("fixture", "unused"),
	})
	resp, err := client.Get("https://127.0.0.1/")
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusNotFound || accepted.Load() != 1 {
		t.Fatal("authenticated TLS tunnel did not reach the sink exactly once")
	}
}

func TestYuyRouteProbeHealthStatus(t *testing.T) {
	ctx := include.Context(context.Background())
	svc := daemon.NewStartedService(daemon.ServiceOptions{Context: ctx, LogMaxLines: 16})
	defer svc.Close()
	defer svc.CloseService()
	const config = `{"log":{"disabled":true},"outbounds":[{"type":"direct","tag":"p_fixture"}]}`
	if err := svc.StartOrReloadService(ctx, config, &daemon.OverrideOptions{}); err != nil {
		t.Fatal(err)
	}
	server := &libbox.CommandServer{StartedService: svc}
	history := service.PtrFromContext[urltest.HistoryStorage](svc.Instance().Context())
	for _, code := range []int{204, 301, 403, 407, 429, 500, 503} {
		target := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.Method != http.MethodHead {
				t.Error("expected HEAD")
			}
			w.WriteHeader(code)
		}))
		old := history.LoadURLTestHistory("p_fixture")
		result, err := server.ProbeHealth("p_fixture", target.URL, 2000)
		target.Close()
		if err != nil || result.Status != int32(code) {
			t.Fatalf("missing response for %d: %v", code, err)
		}
		next := history.LoadURLTestHistory("p_fixture")
		if code < 400 {
			if result.Delay <= 0 || next == nil || next == old || next.Delay != uint16(result.Delay) {
				t.Fatal("lost successful health check")
			}
		} else if result.Delay != 0 || next != old {
			t.Fatalf("target %d changed latency history", code)
		}
		if code == 503 {
			failed, err := server.ProbeHealth("p_fixture", target.URL, 2000)
			if err != nil || failed.Status != 0 || failed.Delay != 0 || history.LoadURLTestHistory("p_fixture") != nil {
				t.Fatal("closed endpoint must fail the transport")
			}
		}
	}
	if _, err := server.ProbeHealth("missing", "", 2000); err == nil {
		t.Fatal("unknown tag accepted")
	}
	if err := server.CloseService(); err != nil {
		t.Fatal(err)
	}
	if _, err := server.ProbeHealth("p_fixture", "", 2000); err == nil {
		t.Fatal("stopped service reported a node result")
	}
}
