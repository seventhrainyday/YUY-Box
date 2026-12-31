// Copied into the pinned sing-box route package by build-libbox.sh.
package route

import (
	"context"
	"net"
	"sync"
	"time"

	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing/common"
	"github.com/sagernet/sing/common/bufio"
	N "github.com/sagernet/sing/common/network"
)

const proxyTLSFirstResponseTimeout = 15 * time.Second

// VLESS DialContext returns an early connection: transport establishment does
// not prove that the peer has resolved or reached the requested destination.
// Only a sniffed TLS flow has an obligatory, prompt server first flight. Do not
// impose this deadline on HTTP request processing, idle preconnects, DIRECT,
// arbitrary TCP protocols, UDP or a connection that has received any payload.
func (m *ConnectionManager) guardProxyTLSResponse(ctx context.Context, this N.Dialer, inbound, remote net.Conn, metadata adapter.InboundContext, onClose N.CloseHandlerFunc) (net.Conn, N.CloseHandlerFunc) {
	exit, ok := this.(adapter.Outbound)
	if !ok || exit.Type() != C.TypeVLESS || metadata.InboundType != C.TypeTun ||
		metadata.Network != N.NetworkTCP || metadata.Protocol != C.ProtocolTLS || metadata.SniffError != nil {
		return remote, onClose
	}
	kind := "ip"
	if metadata.Destination.IsDomain() {
		kind = "domain"
	}
	// Unlike the upstream pre/post-dial messages, each stage has a distinct
	// body. Connection-ID replay deduplication must not erase progress evidence.
	m.logger.InfoContext(ctx, "[proxy-stage] stage=transport outcome=ready outbound=", exit.Tag(), " destination=", kind)
	guard := &proxyTLSResponseGuard{
		report: func(stage, outcome string) {
			if outcome == "timeout" {
				m.logger.ErrorContext(ctx, "[proxy-stage] stage=", stage, " outcome=timeout outbound=", exit.Tag(),
					" destination=", kind, " budgetMs=", proxyTLSFirstResponseTimeout.Milliseconds(),
					" TLS first response timed out after sending client payload; proxy transport was ready")
			} else {
				m.logger.InfoContext(ctx, "[proxy-stage] stage=", stage, " outcome=", outcome, " outbound=", exit.Tag(), " destination=", kind)
			}
		},
		close: func() { common.Close(remote, inbound) },
	}
	// Counter callbacks also run on sing's unwrapped/vectorised copy paths.
	// Wrapping Read alone would miss traffic when the copy loop unwraps it.
	guarded := bufio.NewCounterConn(remote, []N.CountFunc{guard.downloaded}, []N.CountFunc{guard.uploaded})
	return guarded, func(err error) {
		guard.stop()
		if onClose != nil {
			onClose(err)
		}
	}
}

type proxyTLSResponseGuard struct {
	mu       sync.Mutex
	timer    *time.Timer
	complete bool
	report   func(stage, outcome string)
	close    func()
}

func (g *proxyTLSResponseGuard) uploaded(n int64) {
	if n <= 0 {
		return
	}
	g.mu.Lock()
	if g.complete || g.timer != nil {
		g.mu.Unlock()
		return
	}
	g.timer = time.AfterFunc(proxyTLSFirstResponseTimeout, g.timeout)
	g.mu.Unlock()
	g.report("tls-client-payload", "sent")
}

func (g *proxyTLSResponseGuard) downloaded(n int64) {
	if n > 0 && g.stop() {
		// This proves response bytes, not TLS authentication or HTTP success.
		g.report("tls-first-response", "received")
	}
}

func (g *proxyTLSResponseGuard) stop() bool {
	g.mu.Lock()
	defer g.mu.Unlock()
	if g.complete {
		return false
	}
	g.complete = true
	if g.timer != nil {
		g.timer.Stop()
		g.timer = nil
	}
	return true
}

func (g *proxyTLSResponseGuard) timeout() {
	if !g.stop() {
		return
	}
	g.report("tls-first-response", "timeout")
	// Close both directions so the browser receives a failure immediately.
	// Never retry on another node, rewrite the route or fall back to DIRECT.
	g.close()
}
