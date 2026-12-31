package main

import (
	"encoding/base64"
	"fmt"
	"net"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/metacubex/mihomo/config"
	M "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/listener"
	"github.com/metacubex/mihomo/listener/inbound"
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
// already occupied: mihomo's ReCreateMixed only logs the bind error. The
// pre-parse check must be a real bind probe, not a TCP connect/dial (dialing an
// occupied port succeeds even when mihomo failed to bind it).
func TestVerifyConfiguredProxyPortsBindProbeDetectsBusyPort(t *testing.T) {
	occupied, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen: %v", err)
	}
	port := occupied.Addr().(*net.TCPAddr).Port

	config := []byte(fmt.Sprintf("mixed-port: %d\n", port))
	err = verifyConfiguredProxyPorts(config)
	if err == nil {
		t.Fatal("verifyConfiguredProxyPorts returned nil for an occupied port; real bind probe must reject it")
	}
	if !strings.Contains(err.Error(), "mixed listener cannot bind") ||
		!strings.Contains(err.Error(), fmt.Sprintf("127.0.0.1:%d", port)) {
		t.Fatalf("error does not clearly identify the busy port: %v", err)
	}
	if closeErr := occupied.Close(); closeErr != nil {
		t.Fatalf("close occupied listener: %v", closeErr)
	}
	if err := verifyConfiguredProxyPorts(config); err != nil {
		t.Fatalf("released port should be bindable: %v", err)
	}

	if err := verifyConfiguredProxyPorts([]byte("mode: rule\n")); err != nil {
		t.Fatalf("config without proxy ports should pass: %v", err)
	}
}

func TestConfiguredListenAddrFollowsAllowLanAndBindAddress(t *testing.T) {
	cases := []struct {
		name string
		yaml string
		want string
	}{
		{
			name: "loopback by default",
			yaml: "mixed-port: 2080\n",
			want: "127.0.0.1:2080",
		},
		{
			name: "allow-lan wildcard",
			yaml: "allow-lan: true\nmixed-port: 2080\n",
			want: ":2080",
		},
		{
			name: "allow-lan star bind-address",
			yaml: "allow-lan: true\nbind-address: \"*\"\nmixed-port: 2080\n",
			want: ":2080",
		},
		{
			name: "allow-lan specific bind-address",
			yaml: "allow-lan: true\nbind-address: 192.0.2.10\nmixed-port: 2080\n",
			want: "192.0.2.10:2080",
		},
		{
			name: "bind-address ignored without allow-lan",
			yaml: "allow-lan: false\nbind-address: 192.0.2.10\nmixed-port: 2080\n",
			want: "127.0.0.1:2080",
		},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if got := configuredListenAddr([]byte(tc.yaml), 2080); got != tc.want {
				t.Fatalf("configuredListenAddr() = %q, want %q", got, tc.want)
			}
		})
	}
}

// After a successful bind preflight, hub.Parse must actually create the
// listeners; a missing listener is still surfaced as an error.
func TestWaitConfiguredProxyPortsListeningDetectsMissingListener(t *testing.T) {
	origAllowLan := listener.AllowLan()
	origBind := listener.BindAddress()
	t.Cleanup(func() {
		listener.SetAllowLan(origAllowLan)
		listener.SetBindAddress(origBind)
	})
	listener.SetAllowLan(false)
	listener.SetBindAddress("127.0.0.1")
	listener.ReCreateMixed(0, tunnel.Tunnel)
	t.Cleanup(func() {
		listener.ReCreateMixed(0, tunnel.Tunnel)
	})

	port := freeLoopbackPort(t)
	config := []byte(fmt.Sprintf("mixed-port: %d\n", port))
	err := waitConfiguredProxyPortsListening(config, 150*time.Millisecond)
	if err == nil {
		t.Fatal("waitConfiguredProxyPortsListening returned nil for a port that is not listening")
	}
	if !strings.Contains(err.Error(), "mixed listener not listening") ||
		!strings.Contains(err.Error(), fmt.Sprintf("127.0.0.1:%d", port)) {
		t.Fatalf("error does not clearly identify the missing listener: %v", err)
	}

	listener.ReCreateMixed(port, tunnel.Tunnel)
	if got := listener.GetPorts().MixedPort; got != port {
		t.Fatalf("mixed listener did not register: want port %d, got %d", port, got)
	}
	if err := waitConfiguredProxyPortsListening(config, time.Second); err != nil {
		t.Fatalf("listening port should pass post-start check: %v", err)
	}
}

func TestAppRoutePrivateListenerOnlyAllowsConnectTCP443ToReachRules(t *testing.T) {
	// RouteProbeSourceTest checks that the generator emits these guards in this order.
	// Use distinct built-in targets to tell the mixed override, user rule and fallback apart.
	cfg, err := config.Parse([]byte(`mode: rule
rules:
  - "AND,((IN-NAME,route-probe),(NOT,((AND,((IN-TYPE,HTTPS),(NETWORK,tcp),(DST-PORT,443)))))),REJECT"
  - "AND,((IN-TYPE,HTTP/HTTPS/SOCKS),(NOT,((IN-NAME,route-probe)))),GLOBAL"
  - "IN-TYPE,HTTP/HTTPS/SOCKS,DIRECT"
  - "MATCH,REJECT-DROP"
`))
	if err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		name    string
		typ     M.Type
		network M.NetWork
		port    uint16
		want    string
	}{
		{"route-probe", M.HTTP, M.TCP, 80, "REJECT"},
		{"route-probe", M.HTTP, M.TCP, 443, "REJECT"},
		{"route-probe", M.SOCKS5, M.TCP, 443, "REJECT"},
		{"route-probe", M.HTTPS, M.TCP, 442, "REJECT"},
		{"route-probe", M.HTTPS, M.TCP, 444, "REJECT"},
		{"route-probe", M.HTTPS, M.UDP, 443, "REJECT"},
		{"route-probe", M.HTTPS, M.TCP, 443, "DIRECT"},
		{"mixed", M.HTTP, M.TCP, 443, "GLOBAL"},
		{"mixed", M.HTTPS, M.TCP, 443, "GLOBAL"},
		{"mixed", M.SOCKS5, M.UDP, 53, "GLOBAL"},
		{"tun", M.TUN, M.TCP, 80, "REJECT-DROP"},
	} {
		meta := &M.Metadata{InName: tc.name, Type: tc.typ, NetWork: tc.network, DstPort: tc.port}
		var got string
		for _, rule := range cfg.Rules {
			if match, target := rule.Match(meta, M.RuleMatchHelper{}); match {
				got = target
				break
			}
		}
		if got != tc.want {
			t.Errorf("%s %s %s/%d: got %q, want %q", tc.name, tc.typ, tc.network, tc.port, got, tc.want)
		}
	}
}

// Capture the real HTTP listener's metadata without opening any outbound connection.
type probeCapture struct {
	M.Tunnel
	seen chan *M.Metadata
}

func (p probeCapture) HandleTCPConn(conn net.Conn, meta *M.Metadata) {
	defer conn.Close()
	p.seen <- meta
}

func TestAppRoutePrivateListenerRequiresAuthAndActualBind(t *testing.T) {
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	makeListener := func(host string, users inbound.AuthUsers) *inbound.HTTP {
		t.Helper()
		p, err := inbound.NewHTTP(&inbound.HTTPOption{
			BaseOption: inbound.BaseOption{NameStr: "route-probe", Listen: host, Port: strconv.Itoa(ln.Addr().(*net.TCPAddr).Port)},
			Users:      users,
		})
		if err != nil {
			t.Fatal(err)
		}
		return p
	}
	users := inbound.AuthUsers{{Username: "yuy-probe", Password: strings.Repeat("a", 64)}}
	if validateProbeListener(nil) != nil || validateProbeListener(makeListener("127.0.0.1", nil)) == nil ||
		validateProbeListener(makeListener("0.0.0.0", users)) == nil {
		t.Fatal("private probe policy accepted an unsafe listener or rejected disabled probes")
	}
	probe := makeListener("127.0.0.1", users)
	if err := validateProbeListener(probe); err != nil {
		t.Fatal(err)
	}
	if err := probe.Listen(tunnel.Tunnel); err == nil || verifyProbeBinding(probe) == nil {
		t.Fatal("accepted an occupied probe port")
	}
	if err := ln.Close(); err != nil {
		t.Fatal(err)
	}
	capture := probeCapture{seen: make(chan *M.Metadata, 2)}
	if err := probe.Listen(capture); err != nil {
		t.Fatal(err)
	}
	defer probe.Close()
	if err := verifyProbeBinding(probe); err != nil {
		t.Fatal(err)
	}
	// IN-TYPE,HTTPS identifies CONNECT in this pinned listener, even before the
	// client's TLS handshake. Plain HTTP to port 443 must remain distinguishable.
	auth := base64.StdEncoding.EncodeToString([]byte(users[0].Username + ":" + users[0].Password))
	for _, tc := range []struct {
		request string
		want    M.Type
	}{
		{"GET http://unit.example:443/", M.HTTP},
		{"CONNECT unit.example:443", M.HTTPS},
	} {
		client, err := net.DialTimeout("tcp4", probe.Address(), 2*time.Second)
		if err != nil {
			t.Fatal(err)
		}
		defer client.Close()
		if _, err := fmt.Fprintf(client, "%s HTTP/1.1\r\nHost: unit.example:443\r\nProxy-Authorization: Basic %s\r\n\r\n", tc.request, auth); err != nil {
			t.Fatal(err)
		}
		select {
		case meta := <-capture.seen:
			if meta.InName != "route-probe" || meta.Type != tc.want || meta.NetWork != M.TCP || meta.DstPort != 443 {
				t.Errorf("%s classified as %s %s %s/%d", tc.request, meta.InName, meta.Type, meta.NetWork, meta.DstPort)
			}
		case <-time.After(2 * time.Second):
			t.Fatalf("listener did not classify %s", tc.request)
		}
	}
}
