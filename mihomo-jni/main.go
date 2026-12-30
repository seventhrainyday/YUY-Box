// YUY-Box Mihomo JNI wrapper (package main, built with -buildmode=c-shared).
//
// Kotlin contract (implemented by the C line, package com.yuybox.app.engine.mihomo):
//
//   object MihomoNative {
//       init { System.loadLibrary("mihomo") }
//       external fun start(configYaml: String, tunFd: Int, homeDir: String,
//                          controllerAddr: String, secret: String, epoch: Long): String?
//       external fun stop(): String?
//       external fun version(): String
//   }
//
//   start/stop return null on success, or a non-null error message on failure.
//   version returns the embedded mihomo version ("v1.19.36").
//
// JNI C symbols (jni.c):
//   Java_com_yuybox_app_engine_mihomo_MihomoNative_start
//   Java_com_yuybox_app_engine_mihomo_MihomoNative_stop
//   Java_com_yuybox_app_engine_mihomo_MihomoNative_version
//
// TUN file-descriptor convention (important, keep in sync with the YAML generator):
//   Whenever TUN should be used, the generated config MUST contain a top-level
//   `tun:` block with `file-descriptor: 0` as placeholder (the literal token
//   `__YUYBOX_TUN_FD__` is also accepted as the value). When tunFd > 0 this
//   wrapper overwrites `tun.file-descriptor` with the real fd (and appends the
//   key if the tun block exists but the key is missing). When the YAML has no
//   `tun:` block, or tunFd <= 0, no fd is injected.
//   With `cmfa` build tag, sing-tun wraps the supplied fd and does NOT configure
//   routes/interfaces itself: Android VpnService owns routes and per-app lists.
//   Recommended tun block: enable: true, stack: mixed, auto-route: false,
//   auto-detect-interface: false, dns-hijack: [any:53].
//
// Security:
//   controllerAddr must be a loopback host with a non-zero port
//   (127.0.0.1:PORT or [::1]:PORT) and secret must be non-empty. Controller /
//   secret / external-ui keys present in the YAML are stripped before parsing;
//   the values from JNI are applied through hub options, so the YAML can never
//   expose the API on 0.0.0.0 or with an empty secret.
//
// Lifecycle:
//   start() stops any previous instance first, then parses and applies config.
//   stop() closes the controller API, every proxy listener (HTTP/SOCKS/mixed/
//   redir/tproxy/ShadowSocks/Vmess/TUIC), new-style inbound listeners, tunnel
//   listeners, the DNS server and TUN, then resets the TUN configuration cache
//   so a later start() with the same config/fd still recreates the TUN listener.
//   After closing, stop() waits until the controller and all proxy ports stop
//   accepting TCP connections; if a port is still occupied it logs and returns
//   an error (never silently reports success). Calls are serialized with a mutex.
//   start() also verifies that every configured HTTP/SOCKS/mixed port can really
//   be bound (before hub.Parse) and is really listening after hub.Parse, so a
//   failed bind (e.g. port already in use) is returned as an error instead of
//   being only written to mihomo's log.
//   start() is synchronous and may block while rule/proxy providers are
//   initialized, so Kotlin must call it off the main thread.
//
// Build notes:
//   The module is built against the pinned mihomo v1.19.36 source by
//   scripts/build-mihomo.sh (local `replace github.com/metacubex/mihomo=<src>`
//   is added in the build copy; the repo go.mod keeps `require ... v1.19.36`).
//   Tags: with_gvisor,cmfa. Ldflags set constant.Version=v1.19.36 and
//   -checklinkname=0 (mihomo v1.19.36 uses //go:linkname).

package main

/*
#include <stdlib.h>
*/
import "C"

import (
	"errors"
	"fmt"
	"log"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
	"unicode/utf8"

	"go.yaml.in/yaml/v3"

	mihomoC "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/dns"
	"github.com/metacubex/mihomo/hub"
	"github.com/metacubex/mihomo/hub/executor"
	"github.com/metacubex/mihomo/hub/route"
	"github.com/metacubex/mihomo/listener"
	LC "github.com/metacubex/mihomo/listener/config"
	"github.com/metacubex/mihomo/listener/inbound"
	"github.com/metacubex/mihomo/tunnel"
)

var (
	lifecycleMu          sync.Mutex
	running              bool
	activeControllerAddr string
	activeProbeAddr      string
)

// listenerCloseTimeout bounds how long teardown waits for a listener port to
// stop accepting TCP connections after it has been closed.
const listenerCloseTimeout = 2 * time.Second

// Keys stripped from the user YAML: the wrapper owns the controller API.
var strippedYAMLKeys = map[string]struct{}{
	"external-controller":      {},
	"external-controller-tls":  {},
	"external-controller-unix": {},
	"external-controller-pipe": {},
	"secret":                   {},
	"external-ui":              {},
}

//export GoMihomoStart
func GoMihomoStart(configYaml *C.char, tunFd C.int, homeDir *C.char, controllerAddr *C.char, secret *C.char, epoch C.longlong) *C.char {
	if configYaml == nil || homeDir == nil || controllerAddr == nil || secret == nil {
		return cError("nil string argument")
	}
	var err error
	func() {
		defer func() {
			if r := recover(); r != nil {
				var teardownErr error
				lifecycleMu.Lock()
				if running || activeControllerAddr != "" {
					teardownErr = teardownLocked()
				} else {
					running = false
				}
				lifecycleMu.Unlock()
				err = withTeardownError(fmt.Errorf("mihomo start panic: %v", r), teardownErr)
			}
		}()
		err = goStart(
			fromModifiedUTF8(C.GoString(configYaml)),
			int(tunFd),
			fromModifiedUTF8(C.GoString(homeDir)),
			fromModifiedUTF8(C.GoString(controllerAddr)),
			fromModifiedUTF8(C.GoString(secret)),
			uint64(epoch),
		)
	}()
	if err != nil {
		return cError(err.Error())
	}
	return nil
}

//export GoMihomoStop
func GoMihomoStop() (ret *C.char) {
	defer func() {
		if r := recover(); r != nil {
			ret = cError(fmt.Sprintf("mihomo stop panic: %v", r))
		}
	}()
	lifecycleMu.Lock()
	defer lifecycleMu.Unlock()
	// Idempotent: only tear down when this wrapper actually started an instance.
	// Repeated Stop calls (Kotlin stop + close + service teardown) must be no-ops;
	// calling executor.Shutdown / route.ReCreateServer twice on a torn-down hub is unsafe.
	if running || activeControllerAddr != "" {
		if err := teardownLocked(); err != nil {
			return cError(err.Error())
		}
	}
	return nil
}

//export GoMihomoVersion
func GoMihomoVersion() *C.char {
	return C.CString(mihomoC.Version)
}

func goStart(configYAML string, tunFD int, homeDir, controllerAddr, secret string, epoch uint64) error {
	if strings.TrimSpace(configYAML) == "" {
		return errors.New("configYaml is empty")
	}
	if strings.TrimSpace(homeDir) == "" {
		return errors.New("homeDir is empty")
	}
	if strings.TrimSpace(secret) == "" {
		return errors.New("secret is empty")
	}
	if tunFD < 0 {
		return fmt.Errorf("tunFd must be >= 0, got %d", tunFD)
	}
	if err := validateControllerAddr(controllerAddr); err != nil {
		return err
	}

	lifecycleMu.Lock()
	defer lifecycleMu.Unlock()

	if running || activeControllerAddr != "" {
		if err := teardownLocked(); err != nil {
			return fmt.Errorf("mihomo previous instance teardown failed: %w", err)
		}
	}

	absHome, err := filepath.Abs(homeDir)
	if err != nil {
		return fmt.Errorf("resolve homeDir: %w", err)
	}
	if err := os.MkdirAll(absHome, 0o700); err != nil {
		return fmt.Errorf("create homeDir: %w", err)
	}
	mihomoC.SetHomeDir(absHome)
	mihomoC.SetConfig(filepath.Join(absHome, "config.yaml"))

	// Duplicate the TUN fd before handing it to sing-tun: sing-tun wraps the fd in os.NewFile and
	// closes it in NativeTun.Close(); Android VpnService/ParcelFileDescriptor also owns and closes
	// the original fd. Passing the same fd directly caused double-close / native crash on stop
	// (1.0.5 real-device report). The dup'ed fd is closed by sing-tun; the original stays valid for
	// the Kotlin host to close exactly once.
	ownsTunFD := false
	if tunFD > 0 {
		dupFD, dupErr := syscall.Dup(tunFD)
		if dupErr != nil {
			return fmt.Errorf("dup tun fd %d: %w", tunFD, dupErr)
		}
		syscall.CloseOnExec(dupFD)
		tunFD = dupFD
		ownsTunFD = true
	}
	closeDupOnFailure := func() {
		if ownsTunFD {
			_ = syscall.Close(tunFD)
			ownsTunFD = false
		}
	}
	patched, tunRequested, err := prepareConfig([]byte(configYAML), tunFD)
	if err != nil {
		closeDupOnFailure()
		return fmt.Errorf("prepare config: %w", err)
	}
	// mihomo's ReCreateHTTP/Socks/Mixed only log bind failures and keep going.
	// Probe with a real bind BEFORE hub.Parse so an already-occupied port (e.g.
	// the old engine still holding the previous port, or another app on a newly
	// configured port) fails start() instead of being hidden in kernel logs.
	// The post-start listening check below still verifies mihomo itself bound
	// the port after a successful preflight.
	if err := verifyConfiguredProxyPorts(patched); err != nil {
		closeDupOnFailure()
		return err
	}

	options := []hub.Option{
		hub.WithExternalController(controllerAddr),
		hub.WithSecret(secret),
		hub.WithExternalControllerUnix(""),
		hub.WithExternalControllerPipe(""),
		hub.WithExternalUI(""),
	}
	// Mark the instance as owned before Parse/ApplyConfig so a panic inside
	// mihomo can still be torn down by the recover handler.
	activeControllerAddr = controllerAddr
	running = true
	// Split hub.Parse into its parse / option / apply phases so a malformed
	// owner policy fails before any TUN listener can start reading packets.
	cfg, err := executor.ParseWithBytes(patched)
	if err != nil {
		closeDupOnFailure()
		return withTeardownError(fmt.Errorf("mihomo config error: %w", err), teardownLocked())
	}
	for _, option := range options {
		option(cfg)
	}
	if err := configureAndroidTun(&cfg.General.Tun, tunRequested, tunFD); err != nil {
		closeDupOnFailure()
		return withTeardownError(err, teardownLocked())
	}
	session, err := makeRouteSession(cfg, tunRequested && tunFD > 0, epoch)
	if err != nil {
		closeDupOnFailure()
		return withTeardownError(err, teardownLocked())
	}
	probe := cfg.Listeners["route-probe"]
	if err := validateProbeListener(probe); err != nil {
		closeDupOnFailure()
		return withTeardownError(err, teardownLocked())
	}
	currentRoute.Store(session)
	hub.ApplyConfig(cfg)
	// PatchInboundListeners logs bind failures and continues. A TCP connect alone
	// could succeed against an unrelated process that took the requested port.
	if probe != nil {
		if err := verifyProbeBinding(probe); err != nil {
			return withTeardownError(err, teardownLocked())
		}
		activeProbeAddr = probe.Address()
	}

	if tunRequested {
		if !androidTunActive(listener.GetTunConf(), tunFD) {
			cause := listener.AndroidTunError()
			if cause == nil {
				cause = errors.New("active listener does not match the Android TUN descriptor and addresses")
			}
			return withTeardownError(
				fmt.Errorf("mihomo TUN listener failed to start: %w", cause),
				teardownLocked(),
			)
		}
	} else {
		// No TUN requested: nothing else owns the duplicated fd.
		closeDupOnFailure()
	}

	if err := waitTCPListening(controllerAddr, 2*time.Second); err != nil {
		return withTeardownError(
			fmt.Errorf("mihomo external controller not listening at %s: %w", controllerAddr, err),
			teardownLocked(),
		)
	}
	// The real bind probe above ran before hub.Parse. Now verify the listeners
	// mihomo was supposed to create really accept TCP (a bind failure during
	// Parse is only logged by mihomo), and surface any failure to Kotlin.
	if err := waitConfiguredProxyPortsListening(patched, listenerCloseTimeout); err != nil {
		return withTeardownError(err, teardownLocked())
	}
	return nil
}

// These prefixes must match MihomoSession.buildTunRequest. v1.19.36 derives
// IPv4 from the fake-IP pool and can clear IPv6 during interface detection.
// Android still captures IPv6 when outbound IPv6 is disabled so the reject
// rule can handle it. Binding the interface must not enable AAAA or egress.
var (
	androidTunIPv4 = netip.MustParsePrefix("172.19.0.1/30")
	androidTunIPv6 = netip.MustParsePrefix("fdfe:dcba:9876::1/126")
)

func validateProbeListener(probe mihomoC.InboundListener) error {
	if probe == nil {
		return nil
	}
	config, ok := probe.Config().(*inbound.HTTPOption)
	host, port, err := net.SplitHostPort(probe.RawAddress())
	if !ok || err != nil || host != "127.0.0.1" || port == "0" || len(config.Users) != 1 ||
		config.Users[0].Username != "yuy-probe" || len(config.Users[0].Password) != 64 {
		return errors.New("invalid private route probe listener")
	}
	return nil
}

func verifyProbeBinding(probe mihomoC.InboundListener) error {
	if addr := probe.Address(); addr == "" || addr != probe.RawAddress() {
		return errors.New("private route probe listener failed to bind")
	}
	return nil
}

func configureAndroidTun(tun *LC.Tun, requested bool, fd int) error {
	if requested != tun.Enable || requested != (fd > 0) || tun.FileDescriptor != fd {
		return errors.New("mihomo: Android TUN configuration and descriptor disagree")
	}
	if requested {
		tun.Inet4Address = []netip.Prefix{androidTunIPv4}
		tun.Inet6Address = []netip.Prefix{androidTunIPv6}
	}
	return nil
}

func androidTunActive(tun LC.Tun, fd int) bool {
	return tun.Enable && fd > 0 && tun.FileDescriptor == fd &&
		len(tun.Inet4Address) == 1 && tun.Inet4Address[0] == androidTunIPv4 &&
		len(tun.Inet6Address) == 1 && tun.Inet6Address[0] == androidTunIPv6
}

// teardownLocked must be called with lifecycleMu held. It returns a non-nil
// error when any listener cannot be verified as closed. The wrapper still
// marks the instance as torn down (the hub is gone), but the error is returned
// so Kotlin can surface it; a later start() re-validates the configured ports
// and refuses to start silently if one is still occupied.
func teardownLocked() error {
	currentRoute.Store(nil)
	tunnel.OnSuspend()
	var problems []error
	controller := activeControllerAddr
	activeControllerAddr = ""

	// Re-create the route server with an empty config: this closes the existing
	// controller HTTP/TLS/unix/pipe servers. Wait until the port is released so
	// a subsequent start() cannot race with the old server's close goroutine.
	route.ReCreateServer(&route.Config{})
	if controller != "" {
		if err := waitTCPClosed(controller, listenerCloseTimeout); err != nil {
			problems = append(problems, fmt.Errorf("external controller %s: %w", controller, err))
			log.Printf("mihomo-jni: teardown: external controller still listening: %v", err)
		}
	}

	// Snapshot the classic proxy ports before closing the listeners: once
	// closed, mihomo drops its pointers and GetPorts() can no longer report
	// which ports this instance used.
	activePorts := activeProxyPorts()
	closeProxyListeners()
	if activeProbeAddr != "" {
		if err := waitTCPClosed(activeProbeAddr, listenerCloseTimeout); err != nil {
			problems = append(problems, errors.New("private route probe listener did not close"))
		}
		activeProbeAddr = ""
	}
	for _, port := range activePorts {
		addr := localListenDialAddr(port)
		if err := waitTCPClosed(addr, listenerCloseTimeout); err != nil {
			problems = append(problems, fmt.Errorf("proxy listener %s: %w", addr, err))
			log.Printf("mihomo-jni: teardown: proxy listener still accepting connections: %v", err)
		}
	}

	executor.Shutdown()
	// executor.Shutdown() closes the TUN listener but leaves listener.LastTunConf
	// set; reset it so a restart with an identical tun config still creates a
	// new TUN listener.
	listener.ReCreateTun(LC.Tun{}, tunnel.Tunnel)

	running = false
	if len(problems) > 0 {
		err := errors.Join(problems...)
		log.Printf("mihomo-jni: teardown incomplete (%d listener(s) still active): %v", len(problems), err)
		return fmt.Errorf("mihomo listeners not released: %w", err)
	}
	log.Printf(
		"mihomo-jni: teardown complete: controller=%s proxyPorts=%v",
		controller, activePorts,
	)
	return nil
}

// activeProxyPorts returns the TCP ports of the classic inbound listeners
// currently owned by mihomo (HTTP, SOCKS, redir, TProxy, mixed). Ports that
// are not listening are omitted.
func activeProxyPorts() []int {
	ports := listener.GetPorts()
	if ports == nil {
		return nil
	}
	candidates := []int{ports.Port, ports.SocksPort, ports.RedirPort, ports.TProxyPort, ports.MixedPort}
	seen := make(map[int]struct{}, len(candidates))
	result := make([]int, 0, len(candidates))
	for _, port := range candidates {
		if port <= 0 || port > 65535 {
			continue
		}
		if _, ok := seen[port]; ok {
			continue
		}
		seen[port] = struct{}{}
		result = append(result, port)
	}
	return result
}

// closeProxyListeners closes every listener mihomo can create besides the
// external controller. It mirrors executor.updateListeners(force=true) with all
// ports zeroed, and also drops inbound/tunnel listeners, the DNS server and TUN.
func closeProxyListeners() {
	// Classic inbound listeners. ReCreateMixed(0) closes both the mixed TCP
	// listener and its UDP socket; the zero value of every other config makes
	// the ReCreate* helper close the existing listener and return.
	listener.ReCreateHTTP(0, tunnel.Tunnel)
	listener.ReCreateSocks(0, tunnel.Tunnel)
	listener.ReCreateRedir(0, tunnel.Tunnel)
	listener.ReCreateTProxy(0, tunnel.Tunnel)
	listener.ReCreateMixed(0, tunnel.Tunnel)
	listener.ReCreateShadowSocks("", tunnel.Tunnel)
	listener.ReCreateVmess("", tunnel.Tunnel)
	listener.ReCreateTuic(LC.TuicServer{}, tunnel.Tunnel)
	// Close new-style inbounds including the private HTTP listener.
	listener.PatchInboundListeners(map[string]mihomoC.InboundListener{}, tunnel.Tunnel, true)
	listener.PatchTunnel(nil, tunnel.Tunnel)
	// DNS server started by dns.listen (`dns.ReCreateServer("", nil, nil)`
	// shuts the existing server down).
	dns.ReCreateServer("", nil, nil)
}

// localListenDialAddr returns the address a locally running mihomo listener
// actually accepts connections on, using the same allow-lan / bind-address
// rules as mihomo's listener.genAddr.
func localListenDialAddr(port int) string {
	host := "127.0.0.1"
	if listener.AllowLan() {
		switch bind := strings.TrimSpace(listener.BindAddress()); bind {
		case "", "*", "0.0.0.0", "::":
			// Wildcard binds are reachable through loopback.
		default:
			host = bind
		}
	}
	return net.JoinHostPort(host, strconv.Itoa(port))
}

type proxyPortSpec struct {
	name string
	port int
}

var proxyPortKeys = []struct {
	key  string
	name string
}{
	{"port", "HTTP"},
	{"socks-port", "SOCKS"},
	{"mixed-port", "mixed"},
}

// configuredProxyPorts extracts the classic inbound ports requested by a YAML
// config after prepareConfig, so start() can verify they can be bound and are
// really listening.
func configuredProxyPorts(raw []byte) []proxyPortSpec {
	var doc yaml.Node
	if err := yaml.Unmarshal(raw, &doc); err != nil {
		return nil
	}
	if len(doc.Content) == 0 || doc.Content[0].Kind != yaml.MappingNode {
		return nil
	}
	root := doc.Content[0]
	specs := make([]proxyPortSpec, 0, len(proxyPortKeys))
	for _, item := range proxyPortKeys {
		value := strings.TrimSpace(mappingScalar(root, item.key))
		if value == "" {
			continue
		}
		port, err := strconv.Atoi(value)
		if err != nil || port <= 0 || port > 65535 {
			continue
		}
		specs = append(specs, proxyPortSpec{name: item.name, port: port})
	}
	return specs
}

// configuredBindHost returns the host mihomo's listener.genAddr would bind for
// the given config: loopback unless allow-lan is true, then "*"/empty means
// wildcard (all interfaces), otherwise the configured bind-address.
func configuredBindHost(raw []byte) string {
	var doc yaml.Node
	if err := yaml.Unmarshal(raw, &doc); err != nil {
		return "127.0.0.1"
	}
	if len(doc.Content) == 0 || doc.Content[0].Kind != yaml.MappingNode {
		return "127.0.0.1"
	}
	root := doc.Content[0]
	if !mappingBool(root, "allow-lan") {
		return "127.0.0.1"
	}
	bind := strings.TrimSpace(mappingScalar(root, "bind-address"))
	if bind == "" || bind == "*" {
		return ""
	}
	return bind
}

// configuredListenAddr returns the address a bind probe must use for a port
// from raw config. An empty host means wildcard, encoded as ":port".
func configuredListenAddr(raw []byte, port int) string {
	host := configuredBindHost(raw)
	if host == "" {
		return ":" + strconv.Itoa(port)
	}
	return net.JoinHostPort(host, strconv.Itoa(port))
}

// verifyConfiguredProxyPorts performs a REAL bind probe for every
// HTTP/SOCKS/mixed port requested by the config. mihomo only logs bind failures
// for these listeners, so this is what turns a busy port into a start error
// visible to Kotlin. It must run before hub.Parse: after mihomo has bound the
// ports itself, a bind probe would fail on mihomo's own listeners.
func verifyConfiguredProxyPorts(raw []byte) error {
	for _, spec := range configuredProxyPorts(raw) {
		addr := configuredListenAddr(raw, spec.port)
		ln, err := net.Listen("tcp", addr)
		if err != nil {
			return fmt.Errorf(
				"mihomo %s listener cannot bind %s (port may already be in use): %w",
				spec.name, addr, err,
			)
		}
		if err := ln.Close(); err != nil {
			return fmt.Errorf(
				"mihomo %s listener bind probe close failed at %s: %w",
				spec.name, addr, err,
			)
		}
	}
	return nil
}

// waitConfiguredProxyPortsListening verifies after hub.Parse that every
// configured HTTP/SOCKS/mixed port was registered by mihomo (bind succeeded)
// and is actually accepting TCP connections.
func waitConfiguredProxyPortsListening(raw []byte, timeout time.Duration) error {
	for _, spec := range configuredProxyPorts(raw) {
		addr := localListenDialAddr(spec.port)
		if !configuredProxyPortActive(spec) {
			return fmt.Errorf(
				"mihomo %s listener not listening at %s (bind failed; port may already be in use)",
				spec.name, addr,
			)
		}
		if err := waitTCPListening(addr, timeout); err != nil {
			return fmt.Errorf(
				"mihomo %s listener not listening at %s (port may already be in use): %w",
				spec.name, addr, err,
			)
		}
	}
	return nil
}

// configuredProxyPortActive reports whether mihomo's listener registry contains
// the configured port. mihomo only records a port after the bind succeeded, so
// a busy port leaves the registry at 0 even though the kernel restart itself
// returned success.
func configuredProxyPortActive(spec proxyPortSpec) bool {
	ports := listener.GetPorts()
	if ports == nil {
		return false
	}
	switch spec.name {
	case "HTTP":
		return ports.Port == spec.port
	case "SOCKS":
		return ports.SocksPort == spec.port
	case "mixed":
		return ports.MixedPort == spec.port
	default:
		return false
	}
}

func mappingScalar(m *yaml.Node, key string) string {
	for i := 0; i+1 < len(m.Content); i += 2 {
		if m.Content[i].Kind == yaml.ScalarNode && m.Content[i].Value == key {
			v := m.Content[i+1]
			if v.Kind == yaml.ScalarNode {
				return v.Value
			}
			return ""
		}
	}
	return ""
}

func withTeardownError(primary, teardownErr error) error {
	if teardownErr == nil {
		return primary
	}
	if primary == nil {
		return teardownErr
	}
	return fmt.Errorf("%w; additionally, mihomo teardown failed: %v", primary, teardownErr)
}

func prepareConfig(raw []byte, tunFD int) ([]byte, bool, error) {
	var doc yaml.Node
	if err := yaml.Unmarshal(raw, &doc); err != nil {
		// Let hub.Parse report the YAML error to the caller.
		return raw, false, nil
	}
	if len(doc.Content) == 0 || doc.Content[0].Kind != yaml.MappingNode {
		return raw, false, nil
	}
	root := doc.Content[0]
	changed := false

	kept := make([]*yaml.Node, 0, len(root.Content))
	for i := 0; i+1 < len(root.Content); i += 2 {
		key := root.Content[i]
		val := root.Content[i+1]
		if key.Kind == yaml.ScalarNode {
			if _, drop := strippedYAMLKeys[key.Value]; drop {
				changed = true
				continue
			}
		}
		kept = append(kept, key, val)
	}
	root.Content = kept

	tunRequested := false
	for i := 0; i+1 < len(root.Content); i += 2 {
		key := root.Content[i]
		val := root.Content[i+1]
		if key.Kind != yaml.ScalarNode || key.Value != "tun" || val.Kind != yaml.MappingNode {
			continue
		}
		tunRequested = mappingBool(val, "enable")
		if tunFD > 0 {
			setMappingInt(val, "file-descriptor", tunFD)
			changed = true
		}
		break
	}

	if !changed {
		return raw, tunRequested, nil
	}
	out, err := yaml.Marshal(&doc)
	if err != nil {
		return nil, false, fmt.Errorf("marshal patched config: %w", err)
	}
	return out, tunRequested, nil
}

func mappingBool(m *yaml.Node, key string) bool {
	for i := 0; i+1 < len(m.Content); i += 2 {
		if m.Content[i].Kind == yaml.ScalarNode && m.Content[i].Value == key {
			v := m.Content[i+1]
			if v.Kind == yaml.ScalarNode {
				return strings.EqualFold(strings.TrimSpace(v.Value), "true")
			}
			return false
		}
	}
	return false
}

func setMappingInt(m *yaml.Node, key string, value int) {
	for i := 0; i+1 < len(m.Content); i += 2 {
		if m.Content[i].Kind == yaml.ScalarNode && m.Content[i].Value == key {
			m.Content[i+1] = &yaml.Node{Kind: yaml.ScalarNode, Tag: "!!int", Value: strconv.Itoa(value)}
			return
		}
	}
	m.Content = append(m.Content,
		&yaml.Node{Kind: yaml.ScalarNode, Tag: "!!str", Value: key},
		&yaml.Node{Kind: yaml.ScalarNode, Tag: "!!int", Value: strconv.Itoa(value)},
	)
}

func validateControllerAddr(addr string) error {
	if strings.TrimSpace(addr) == "" {
		return errors.New("controllerAddr is empty")
	}
	host, port, err := net.SplitHostPort(addr)
	if err != nil {
		return fmt.Errorf("invalid controllerAddr %q: %w", addr, err)
	}
	p, err := strconv.Atoi(port)
	if err != nil || p < 1 || p > 65535 {
		return fmt.Errorf("invalid controller port in %q", addr)
	}
	if host == "localhost" {
		return nil
	}
	ip := net.ParseIP(host)
	if ip == nil || !ip.IsLoopback() {
		return fmt.Errorf("controllerAddr must be loopback (127.0.0.1 or ::1), got %q", addr)
	}
	return nil
}

func waitTCPListening(addr string, timeout time.Duration) error {
	deadline := time.Now().Add(timeout)
	var lastErr error
	for {
		conn, err := net.DialTimeout("tcp", addr, 200*time.Millisecond)
		if err == nil {
			_ = conn.Close()
			return nil
		}
		lastErr = err
		if time.Now().After(deadline) {
			return lastErr
		}
		time.Sleep(25 * time.Millisecond)
	}
}

// waitTCPClosed waits until nothing accepts TCP connections at addr. It
// returns an error (never just gives up silently) when the port is still
// occupied after timeout.
func waitTCPClosed(addr string, timeout time.Duration) error {
	deadline := time.Now().Add(timeout)
	for {
		conn, err := net.DialTimeout("tcp", addr, 200*time.Millisecond)
		if err != nil {
			return nil
		}
		_ = conn.Close()
		if time.Now().After(deadline) {
			return fmt.Errorf("TCP %s still accepting connections after %s", addr, timeout)
		}
		time.Sleep(25 * time.Millisecond)
	}
}

// fromModifiedUTF8 converts a JNI modified UTF-8 string (GetStringUTFChars) to
// standard UTF-8. JNI encodes supplementary characters as CESU-8 surrogate
// pairs and NUL as 0xC0 0x80; YAML text requires standard UTF-8.
func fromModifiedUTF8(s string) string {
	if utf8.ValidString(s) && !strings.ContainsRune(s, 0) {
		return s
	}
	var b strings.Builder
	b.Grow(len(s))
	for i := 0; i < len(s); {
		if s[i] == 0xC0 && i+1 < len(s) && s[i+1] == 0x80 {
			// Modified UTF-8 NUL: drop it (NUL is not valid in YAML text).
			i += 2
			continue
		}
		if i+5 < len(s) &&
			s[i] == 0xED && s[i+1] >= 0xA0 && s[i+1] <= 0xAF && s[i+2] >= 0x80 && s[i+2] <= 0xBF &&
			s[i+3] == 0xED && s[i+4] >= 0xB0 && s[i+4] <= 0xBF && s[i+5] >= 0x80 && s[i+5] <= 0xBF {
			hi := rune(s[i]&0x0F)<<12 | rune(s[i+1]&0x3F)<<6 | rune(s[i+2]&0x3F)
			lo := rune(s[i+3]&0x0F)<<12 | rune(s[i+4]&0x3F)<<6 | rune(s[i+5]&0x3F)
			b.WriteRune(0x10000 + (hi-0xD800)<<10 + (lo - 0xDC00))
			i += 6
			continue
		}
		r, size := utf8.DecodeRuneInString(s[i:])
		if r == utf8.RuneError && size == 1 {
			b.WriteRune(utf8.RuneError)
			i++
			continue
		}
		b.WriteRune(r)
		i += size
	}
	return b.String()
}

// cError returns a C string that is safe for JNI NewStringUTF (BMP only).
// The C side must free() the returned pointer.
func cError(msg string) *C.char {
	if msg == "" {
		msg = "unknown error"
	}
	var b strings.Builder
	for _, r := range msg {
		switch {
		case r == 0:
			// Drop NUL: C strings cannot carry it.
		case r > 0xFFFF:
			b.WriteByte('?')
		default:
			b.WriteRune(r)
		}
	}
	return C.CString(b.String())
}

func main() {}
