package main

import (
	"fmt"
	"net"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/metacubex/mihomo/listener"
	"github.com/metacubex/mihomo/tunnel"
)

// freeLoopbackPort reserves and immediately releases a free TCP port on
// 127.0.0.1. The tiny race between release and use is acceptable for tests.
func freeLoopbackPort(t *testing.T) int {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("reserve loopback port: %v", err)
	}
	port := ln.Addr().(*net.TCPAddr).Port
	if err := ln.Close(); err != nil {
		t.Fatalf("release reserved port: %v", err)
	}
	return port
}

func containsPort(ports []int, want int) bool {
	for _, port := range ports {
		if port == want {
			return true
		}
	}
	return false
}

// 1.0.12 #2: stopping Mihomo must close the mixed listener (2080) and the port
// must be immediately bindable again (NekoBox / next engine can use it).
func TestCloseProxyListenersReleasesMixedPort(t *testing.T) {
	listener.SetAllowLan(false)
	listener.SetBindAddress("127.0.0.1")
	listener.ReCreateMixed(0, tunnel.Tunnel)
	t.Cleanup(func() {
		listener.ReCreateMixed(0, tunnel.Tunnel)
	})

	port := freeLoopbackPort(t)
	listener.ReCreateMixed(port, tunnel.Tunnel)
	if got := listener.GetPorts().MixedPort; got != port {
		t.Fatalf("mixed listener did not start: want port %d, got %d", port, got)
	}
	addr := net.JoinHostPort("127.0.0.1", strconv.Itoa(port))
	if err := waitTCPListening(addr, time.Second); err != nil {
		t.Fatalf("mixed listener %s not reachable before teardown: %v", addr, err)
	}
	if active := activeProxyPorts(); !containsPort(active, port) {
		t.Fatalf("activeProxyPorts() = %v, missing mixed port %d", active, port)
	}

	closeProxyListeners()

	if err := waitTCPClosed(addr, time.Second); err != nil {
		t.Fatalf("mixed listener still accepting connections after teardown: %v", err)
	}
	ln, err := net.Listen("tcp", addr)
	if err != nil {
		t.Fatalf("port %s still not bindable after teardown: %v", addr, err)
	}
	_ = ln.Close()
}

// waitTCPClosed must report (not swallow) a port that keeps accepting TCP
// connections; the wrapper turns this into a stop() error.
func TestWaitTCPClosedReportsStillListeningPort(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen: %v", err)
	}
	defer ln.Close()

	if err := waitTCPClosed(ln.Addr().String(), 150*time.Millisecond); err == nil {
		t.Fatal("waitTCPClosed returned nil for a still-listening port")
	}
}

func TestConfiguredProxyPorts(t *testing.T) {
	specs := configuredProxyPorts([]byte("mixed-port: 2080\nport: 7890\nsocks-port: 1080\n"))
	got := make(map[string]int, len(specs))
	for _, spec := range specs {
		got[spec.name] = spec.port
	}
	want := map[string]int{"mixed": 2080, "HTTP": 7890, "SOCKS": 1080}
	if len(got) != len(want) {
		t.Fatalf("configuredProxyPorts() = %v, want %v", got, want)
	}
	for name, port := range want {
		if got[name] != port {
			t.Fatalf("configuredProxyPorts()[%q] = %d, want %d", name, got[name], port)
		}
	}

	if specs := configuredProxyPorts([]byte("mode: rule\nproxies: []\n")); len(specs) != 0 {
		t.Fatalf("configuredProxyPorts() without ports = %v, want empty", specs)
	}
	if specs := configuredProxyPorts([]byte("mixed-port: 0\nport: 99999\n")); len(specs) != 0 {
		t.Fatalf("configuredProxyPorts() with invalid ports = %v, want empty", specs)
	}
}

func TestLocalListenDialAddr(t *testing.T) {
	origAllowLan := listener.AllowLan()
	origBind := listener.BindAddress()
	t.Cleanup(func() {
		listener.SetAllowLan(origAllowLan)
		listener.SetBindAddress(origBind)
	})

	listener.SetAllowLan(false)
	listener.SetBindAddress("192.168.1.10")
	if got := localListenDialAddr(2080); got != "127.0.0.1:2080" {
		t.Fatalf("loopback mode dial addr = %q, want 127.0.0.1:2080", got)
	}

	listener.SetAllowLan(true)
	listener.SetBindAddress("*")
	if got := localListenDialAddr(2080); got != "127.0.0.1:2080" {
		t.Fatalf("wildcard dial addr = %q, want 127.0.0.1:2080", got)
	}

	listener.SetAllowLan(true)
	listener.SetBindAddress("192.168.1.10")
	if got := localListenDialAddr(2080); got != "192.168.1.10:2080" {
		t.Fatalf("specific bind dial addr = %q, want 192.168.1.10:2080", got)
	}
}

// start() must fail (not silently succeed) when a configured mixed-port is
// already occupied: mihomo's ReCreateMixed only logs the bind error.
func TestVerifyConfiguredProxyPortsDetectsBusyPort(t *testing.T) {
	origAllowLan := listener.AllowLan()
	origBind := listener.BindAddress()
	t.Cleanup(func() {
		listener.SetAllowLan(origAllowLan)
		listener.SetBindAddress(origBind)
	})
	listener.SetAllowLan(false)
	listener.SetBindAddress("127.0.0.1")

	occupied, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen: %v", err)
	}
	defer occupied.Close()
	port := occupied.Addr().(*net.TCPAddr).Port

	config := []byte(fmt.Sprintf("mixed-port: %d\n", port))
	if err := verifyConfiguredProxyPorts(config, 200*time.Millisecond); err != nil {
		t.Fatalf("reachable (occupied) port should pass the listening check: %v", err)
	}

	// A configured port with nothing listening is what a failed bind looks like.
	_ = occupied.Close()
	err = verifyConfiguredProxyPorts(config, 200*time.Millisecond)
	if err == nil {
		t.Fatal("verifyConfiguredProxyPorts returned nil for a port that is not listening")
	}
	if !strings.Contains(err.Error(), "mixed listener not listening") ||
		!strings.Contains(err.Error(), fmt.Sprintf("127.0.0.1:%d", port)) {
		t.Fatalf("error does not clearly identify the port: %v", err)
	}

	if err := verifyConfiguredProxyPorts([]byte("mode: rule\n"), time.Second); err != nil {
		t.Fatalf("config without proxy ports should pass: %v", err)
	}
}
