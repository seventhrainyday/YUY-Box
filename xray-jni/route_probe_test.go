package main

import (
	"bufio"
	"crypto/tls"
	"encoding/base64"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"
)

// Split the first TLS record across reads, leaving the ClientHello intact.
type splitProbeHello struct{ net.Conn }

func (c splitProbeHello) Write(p []byte) (int, error) {
	if len(p) < 4 || p[0] != 0x16 {
		return c.Conn.Write(p)
	}
	n, err := c.Conn.Write(p[:3])
	if err != nil {
		return n, err
	}
	time.Sleep(20 * time.Millisecond)
	m, err := c.Conn.Write(p[n:])
	return n + m, err
}

// An intentionally permissive route lets the sink observe any traffic which
// passed the HTTP inbound, with global sniffing disabled.
func TestAndroidKernelRouteProbeTLS(t *testing.T) {
	var accepted atomic.Int32
	sink := httptest.NewUnstartedServer(http.NotFoundHandler())
	sink.Config.ConnState = func(_ net.Conn, state http.ConnState) {
		if state == http.StateNew {
			accepted.Add(1)
		}
	}
	sink.StartTLS()
	defer sink.Close()
	// The private health identity must reach the chosen node even when
	// the ordinary rule probe uses a different, earlier user route.
	health := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer health.Close()
	reserved, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	addr := reserved.Addr().(*net.TCPAddr)
	if err := reserved.Close(); err != nil {
		t.Fatal(err)
	}
	cfg := fmt.Sprintf(`{"log":{"loglevel":"none"},
      "inbounds":[{"protocol":"http","tag":"route-probe","listen":"127.0.0.1",
        "port":%d,"settings":{"accounts":[{"user":"yuy-probe","pass":"unused"},{"user":"yuy-health","pass":"test-only"}]}}],
      "outbounds":[{"tag":"sink","protocol":"freedom","settings":{"redirect":"%s"}},
        {"tag":"node","protocol":"freedom","settings":{"redirect":"%s"}}],
      "routing":{"rules":[
        {"type":"field","inboundTag":["route-probe"],"user":["yuy-health"],"outboundTag":"node"},
        {"type":"field","network":"tcp","outboundTag":"sink"}]}}`,
		addr.Port, sink.Listener.Addr(), health.Listener.Addr())
	if err := Start(cfg, 0, t.TempDir(), 0); err != nil {
		t.Fatal(err)
	}
	defer Stop()
	for _, tc := range []struct {
		name, method, payload, serverName string
		port                              int
	}{
		{"plain-443", "GET http://127.0.0.1:443/", "", "", 443},
		{"absolute-https", "GET https://127.0.0.1:443/", "", "", 443},
		{"non-443", "CONNECT 127.0.0.1:444", "", "", 444},
		{"plain-in-tunnel", "CONNECT 127.0.0.1:443", "GET / HTTP/1.1\r\nHost: example.com\r\n\r\n", "", 443},
		{"unknown", "CONNECT 127.0.0.1:443", "unrecognized transport", "", 443},
		{"stalled-hello", "CONNECT 127.0.0.1:443", "\x16\x03", "", 443},
		{"tls", "CONNECT 127.0.0.1:443", "", "example.com", 443},
		{"node-health", "CONNECT 127.0.0.1:443", "", "example.com", 443},
		{"tls-no-sni", "CONNECT 127.0.0.1:443", "", "127.0.0.1", 443},
	} {
		t.Run(tc.name, func(t *testing.T) {
			before := accepted.Load()
			conn, err := net.DialTimeout("tcp4", addr.String(), 2*time.Second)
			if err != nil {
				t.Fatal(err)
			}
			defer conn.Close()
			if err := conn.SetDeadline(time.Now().Add(4 * time.Second)); err != nil {
				t.Fatal(err)
			}
			credentials := "yuy-probe:unused"
			wantStatus, wantCount := http.StatusNotFound, before+1
			if tc.name == "node-health" {
				credentials = "yuy-health:test-only"
				wantStatus, wantCount = http.StatusNoContent, before
			}
			auth := base64.StdEncoding.EncodeToString([]byte(credentials))
			if _, err := fmt.Fprintf(conn, "%s HTTP/1.1\r\nHost: 127.0.0.1:%d\r\nProxy-Authorization: Basic %s\r\n\r\n", tc.method, tc.port, auth); err != nil {
				t.Fatal(err)
			}
			if tc.payload != "" || tc.serverName != "" {
				resp, err := http.ReadResponse(bufio.NewReader(conn), &http.Request{Method: http.MethodConnect})
				if err != nil || resp.StatusCode != http.StatusOK {
					t.Fatalf("CONNECT failed: %v", err)
				}
			}
			if tc.serverName != "" {
				cfg := sink.Client().Transport.(*http.Transport).TLSClientConfig.Clone()
				cfg.ServerName = tc.serverName
				tunnel := tls.Client(splitProbeHello{conn}, cfg)
				if err := tunnel.Handshake(); err != nil {
					t.Fatal(err)
				}
				if _, err := fmt.Fprint(tunnel, "GET / HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n"); err != nil {
					t.Fatal(err)
				}
				resp, err := http.ReadResponse(bufio.NewReader(tunnel), nil)
				if err != nil {
					t.Fatal(err)
				}
				defer resp.Body.Close()
				if resp.StatusCode != wantStatus || accepted.Load() != wantCount {
					t.Fatal("HTTPS request did not reach the expected outbound")
				}
				return
			}
			if tc.payload != "" {
				if _, err := conn.Write([]byte(tc.payload)); err != nil {
					t.Fatal(err)
				}
			}
			_, err = conn.Read(make([]byte, 1))
			if fail, ok := err.(net.Error); err == nil || (ok && fail.Timeout()) || accepted.Load() != before {
				t.Fatal("invalid probe reached the sink or was not closed")
			}
		})
	}
}
