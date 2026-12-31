package daemon_test

import (
	"bufio"
	"context"
	"fmt"
	"io"
	"net"
	"net/netip"
	"path/filepath"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/inbound"
	"github.com/sagernet/sing-box/common/trafficcontrol"
	"github.com/sagernet/sing-box/daemon"
	"github.com/sagernet/sing-box/include"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing/service"
)

type yuyReloadOrderConn struct {
	net.Conn
	closed atomic.Bool
}

// Use the real Android command-service lifecycle, a browser-held FakeIP and
// live TCP streams. No timeout fallback, browser DNS refresh or IP service is
// involved: the same cached address must reach the newly selected route.
func TestYuyReloadRuleGlobalPreservesFakeIPAndReplacesStreams(t *testing.T) {
	ctx := include.Context(t.Context())
	svc := daemon.NewStartedService(daemon.ServiceOptions{Context: ctx, LogMaxLines: 16})
	t.Cleanup(func() {
		_ = svc.CloseService()
		svc.Close()
	})
	var ports []int
	for _, marker := range []byte{'R', 'G', 'D'} {
		listener, err := net.Listen("tcp4", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = listener.Close() })
		ports = append(ports, listener.Addr().(*net.TCPAddr).Port)
		go func() {
			for {
				conn, err := listener.Accept()
				if err != nil {
					return
				}
				go func() {
					defer conn.Close()
					// Wait for browser data so the native path completes its handshake.
					var payload [1]byte
					if _, err := io.ReadFull(conn, payload[:]); err != nil {
						return
					}
					_, _ = conn.Write([]byte{marker})
					_, _ = io.Copy(io.Discard, conn)
				}()
			}
		}()
	}
	reserved, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	address := reserved.Addr().String()
	port := reserved.Addr().(*net.TCPAddr).Port
	_ = reserved.Close()
	cache := filepath.Join(t.TempDir(), "cache.db")
	var old net.Conn
	var oldReader *bufio.Reader
	var fakeIP netip.Addr
	for _, mode := range []int{0, 1, 0, 1, 2, 0} {
		tag := []string{"p_rule", "p_global", "direct"}[mode]
		config := fmt.Sprintf(`{"log":{"disabled":true},
			"dns":{"servers":[{"type":"local","tag":"dns-local"},{"type":"fakeip","tag":"dns-fakeip","inet4_range":"198.18.0.0/15"}],"final":"dns-local"},
			"inbounds":[{"type":"mixed","tag":"browser","listen":"127.0.0.1","listen_port":%d}],
			"outbounds":[{"type":"direct","tag":"p_rule"},{"type":"direct","tag":"p_global"},{"type":"direct","tag":"direct"}],
			"route":{"rules":[{"domain":"browser.example","action":"route","outbound":%q,"override_address":"127.0.0.1","override_port":%d}],"final":%q},
			"experimental":{"cache_file":{"enabled":true,"path":%q,"store_fakeip":true,"store_dns":true}}}`, port, tag, ports[mode], tag, cache)
		if err := svc.StartOrReloadService(ctx, config, &daemon.OverrideOptions{}); err != nil {
			t.Fatal(err)
		}
		if old != nil {
			_ = old.SetReadDeadline(time.Now().Add(2 * time.Second))
			_, err := oldReader.ReadByte()
			if timeout, ok := err.(net.Error); err == nil || ok && timeout.Timeout() {
				t.Fatal("retired browser stream was not terminated", err)
			}
			_ = old.Close()
		}
		store := service.FromContext[adapter.DNSTransportManager](svc.Instance().Context()).FakeIP().Store()
		if fakeIP.IsValid() {
			if domain, found := store.Lookup(fakeIP); !found || domain != "browser.example" {
				t.Fatal("mode change lost the browser-held FakeIP mapping")
			}
		} else {
			fakeIP, err = store.Create("browser.example", false)
			if err != nil {
				t.Fatal(err)
			}
		}
		conn, err := net.DialTimeout("tcp4", address, 2*time.Second)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = conn.Close() })
		_ = conn.SetDeadline(time.Now().Add(2 * time.Second))
		_, err = fmt.Fprintf(conn, "CONNECT %s:443 HTTP/1.1\r\nHost: browser.example:443\r\n\r\n", fakeIP)
		if err != nil {
			t.Fatal(err)
		}
		reader := bufio.NewReader(conn)
		line, err := reader.ReadString('\n')
		if err != nil || line != "HTTP/1.1 200 Connection established\r\n" {
			t.Fatal("browser tunnel did not open", line, err)
		}
		for {
			line, err = reader.ReadString('\n')
			if err != nil {
				t.Fatal(err)
			}
			if line == "\r\n" {
				break
			}
		}
		_, _ = conn.Write([]byte{1})
		marker, err := reader.ReadByte()
		if err != nil || marker != []byte{'R', 'G', 'D'}[mode] {
			t.Fatal("cached FakeIP did not reach the new route", err)
		}
		_ = conn.SetDeadline(time.Time{})
		old, oldReader = conn, reader
	}
}

func (c *yuyReloadOrderConn) Close() error { c.closed.Store(true); return nil }

type yuyReloadOrderInbound struct {
	ctx         context.Context
	t           *testing.T
	tcp, source *yuyReloadOrderConn
}

func (*yuyReloadOrderInbound) Type() string { return "yuy-reload-order" }
func (*yuyReloadOrderInbound) Tag() string  { return "order" }
func (i *yuyReloadOrderInbound) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	switch stage {
	case adapter.StartStateInitialize:
		scope.Add(func() error {
			if !i.tcp.closed.Load() || !i.source.closed.Load() {
				i.t.Error("TUN destroyed before old outbound and browser sockets were closed")
			}
			return nil
		})
	case adapter.StartStateStarted:
		service.FromContext[adapter.ConnectionManager](i.ctx).TrackConn(i.tcp)
		outbound, _ := service.FromContext[adapter.OutboundManager](i.ctx).Outbound("direct")
		service.PtrFromContext[trafficcontrol.Manager](i.ctx).RoutedConnection(i.ctx, i.source, adapter.InboundContext{OutboundChain: []adapter.Outbound{outbound}}, nil, outbound)
	}
	return nil
}

func TestYuyReloadCloseSocketsBeforeTUN(t *testing.T) {
	ctx := include.Context(context.Background())
	registry := service.FromContext[adapter.InboundRegistry](ctx).(*inbound.Registry)
	inbound.Register[struct{}](registry, "yuy-reload-order", func(ctx context.Context, _ adapter.Router, _ log.ContextLogger, _ string, _ struct{}) (adapter.Inbound, error) {
		return &yuyReloadOrderInbound{ctx: ctx, t: t, tcp: &yuyReloadOrderConn{}, source: &yuyReloadOrderConn{}}, nil
	})
	svc := daemon.NewStartedService(daemon.ServiceOptions{Context: ctx, LogMaxLines: 16})
	defer svc.Close()
	defer svc.CloseService()
	const config = `{"log":{"disabled":true},"inbounds":[{"type":"yuy-reload-order"}],"outbounds":[{"type":"direct","tag":"direct"}]}`
	for range 2 {
		if err := svc.StartOrReloadService(ctx, config, &daemon.OverrideOptions{}); err != nil {
			t.Fatal(err)
		}
	}
	if err := svc.CloseService(); err != nil {
		t.Fatal(err)
	}
}
