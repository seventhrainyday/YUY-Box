package route

import (
	"context"
	"net"
	"sync"
	"sync/atomic"
	"testing"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/log"
)

// A successful dial can race with cancellation before scope cleanup is reached.
// Closing only the current list would let that old socket outlive its TUN.
func TestYuyReloadCanceledGenerationRejectsLateSockets(t *testing.T) {
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	manager := NewConnectionManager(ctx, log.NewNOPFactory().Logger())
	cancel()
	tcp := &yuyGenerationConn{}
	udp := &yuyGenerationPacketConn{}
	manager.TrackConn(tcp)
	manager.TrackPacketConn(udp)
	if !tcp.closed.Load() || !udp.closed.Load() || manager.Count() != 0 {
		t.Fatal("canceled generation accepted late TCP/UDP before scope cleanup")
	}
}

func TestYuyReloadConcurrentLateSockets(t *testing.T) {
	logger := log.NewNOPFactory().Logger()
	manager := NewConnectionManager(t.Context(), logger)
	scope := adapter.NewScope(t.Context(), logger)
	if err := scope.Start("connection", manager, adapter.StartStateInitialize); err != nil {
		t.Fatal(err)
	}
	var ready, done sync.WaitGroup
	const count = 64
	tcp := make([]yuyGenerationConn, count)
	udp := make([]yuyGenerationPacketConn, count)
	ready.Add(1)
	done.Add(count + 1)
	for i := range count {
		go func() {
			defer done.Done()
			ready.Wait()
			manager.TrackConn(&tcp[i])
			manager.TrackPacketConn(&udp[i])
		}()
	}
	go func() {
		defer done.Done()
		ready.Wait()
		if err := scope.Close(); err != nil {
			t.Error(err)
		}
	}()
	ready.Done()
	done.Wait()
	for i := range count {
		if !tcp[i].closed.Load() || !udp[i].closed.Load() {
			t.Fatal("concurrent dial escaped retired generation")
		}
	}
	if manager.Count() != 0 {
		t.Fatal("retired generation retained concurrent sockets")
	}
}

type yuyGenerationConn struct {
	net.Conn
	closed atomic.Bool
}

func (c *yuyGenerationConn) Close() error { c.closed.Store(true); return nil }

type yuyGenerationPacketConn struct {
	net.PacketConn
	closed atomic.Bool
}

func (c *yuyGenerationPacketConn) Close() error { c.closed.Store(true); return nil }

func TestYuyReloadGenerationLateSockets(t *testing.T) {
	logger := log.NewNOPFactory().Logger()
	manager := NewConnectionManager(t.Context(), logger)
	scope := adapter.NewScope(t.Context(), logger)
	if err := scope.Start("connection", manager, adapter.StartStateInitialize); err != nil {
		t.Fatal(err)
	}
	tcp := &yuyGenerationConn{}
	udp := &yuyGenerationPacketConn{}
	manager.TrackConn(tcp)
	manager.TrackPacketConn(udp)
	if err := scope.Close(); err != nil {
		t.Fatal(err)
	}
	if !tcp.closed.Load() || !udp.closed.Load() || manager.Count() != 0 {
		t.Fatal("retired generation retained old TCP/UDP")
	}
	lateTCP := &yuyGenerationConn{}
	lateUDP := &yuyGenerationPacketConn{}
	manager.TrackConn(lateTCP)
	manager.TrackPacketConn(lateUDP)
	if !lateTCP.closed.Load() || !lateUDP.closed.Load() || manager.Count() != 0 {
		t.Fatal("retired generation accepted sockets returned by an in-flight dial")
	}
}

func TestYuyReloadCloseAllRemainsReusable(t *testing.T) {
	logger := log.NewNOPFactory().Logger()
	manager := NewConnectionManager(t.Context(), logger)
	scope := adapter.NewScope(t.Context(), logger)
	if err := scope.Start("connection", manager, adapter.StartStateInitialize); err != nil {
		t.Fatal(err)
	}
	first := &yuyGenerationConn{}
	manager.TrackConn(first)
	manager.CloseAll()
	second := &yuyGenerationConn{}
	manager.TrackConn(second)
	if !first.closed.Load() || second.closed.Load() || manager.Count() != 1 {
		t.Fatal("interactive close-all permanently retired a live generation")
	}
	if err := scope.Close(); err != nil {
		t.Fatal(err)
	}
	if !second.closed.Load() {
		t.Fatal("final close missed replacement connection")
	}
}
