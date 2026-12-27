// YUY-Box Mihomo JNI wrapper (package main, built with -buildmode=c-shared).
//
// Kotlin contract (implemented by the C line, package com.yuybox.app.engine.mihomo):
//
//   object MihomoNative {
//       init { System.loadLibrary("mihomo") }
//       external fun start(configYaml: String, tunFd: Int, homeDir: String,
//                          controllerAddr: String, secret: String): String?
//       external fun stop(): String?
//       external fun version(): String
//   }
//
//   start/stop return null on success, or a non-null error message on failure.
//   version returns the embedded mihomo version ("v1.19.0").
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
//   stop() closes the controller API, shuts down listeners/TUN and resets the
//   TUN configuration cache so a later start() with the same config/fd still
//   recreates the TUN listener. Calls are serialized with a mutex.
//   start() is synchronous and may block while rule/proxy providers are
//   initialized, so Kotlin must call it off the main thread.
//
// Build notes:
//   The module is built against the pinned mihomo v1.19.0 source by
//   scripts/build-mihomo.sh (local `replace github.com/metacubex/mihomo=<src>`
//   is added in the build copy; the repo go.mod keeps `require ... v1.19.0`).
//   Tags: with_gvisor,cmfa. Ldflags set constant.Version=v1.19.0 and
//   -checklinkname=0 (mihomo v1.19.0 uses //go:linkname).

package main

/*
#include <stdlib.h>
*/
import "C"

import (
	"errors"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
	"unicode/utf8"

	"gopkg.in/yaml.v3"

	mihomoC "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/hub"
	"github.com/metacubex/mihomo/hub/executor"
	"github.com/metacubex/mihomo/hub/route"
	"github.com/metacubex/mihomo/listener"
	LC "github.com/metacubex/mihomo/listener/config"
	"github.com/metacubex/mihomo/tunnel"
)

var (
	lifecycleMu          sync.Mutex
	running              bool
	activeControllerAddr string
)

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
func GoMihomoStart(configYaml *C.char, tunFd C.int, homeDir *C.char, controllerAddr *C.char, secret *C.char) *C.char {
	if configYaml == nil || homeDir == nil || controllerAddr == nil || secret == nil {
		return cError("nil string argument")
	}
	var err error
	func() {
		defer func() {
			if r := recover(); r != nil {
				lifecycleMu.Lock()
				if running || activeControllerAddr != "" {
					teardownLocked()
				}
				lifecycleMu.Unlock()
				err = fmt.Errorf("mihomo start panic: %v", r)
			}
		}()
		err = goStart(
			fromModifiedUTF8(C.GoString(configYaml)),
			int(tunFd),
			fromModifiedUTF8(C.GoString(homeDir)),
			fromModifiedUTF8(C.GoString(controllerAddr)),
			fromModifiedUTF8(C.GoString(secret)),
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
		teardownLocked()
	}
	return nil
}

//export GoMihomoVersion
func GoMihomoVersion() *C.char {
	return C.CString(mihomoC.Version)
}

func goStart(configYAML string, tunFD int, homeDir, controllerAddr, secret string) error {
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

	if running {
		teardownLocked()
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
		_ = syscall.CloseOnExec(dupFD)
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
	if err := hub.Parse(patched, options...); err != nil {
		// teardownLocked may already close the dup via sing-tun's TUN listener; do not double-close.
		teardownLocked()
		return fmt.Errorf("mihomo config error: %w", err)
	}

	if tunRequested {
		if got := listener.GetTunConf(); !got.Enable {
			teardownLocked()
			return errors.New("mihomo TUN listener failed to start (check tun.file-descriptor / tun config)")
		}
	} else {
		// No TUN requested: nothing else owns the duplicated fd.
		closeDupOnFailure()
	}

	if err := waitTCPListening(controllerAddr, 2*time.Second); err != nil {
		teardownLocked()
		return fmt.Errorf("mihomo external controller not listening at %s: %w", controllerAddr, err)
	}
	return nil
}

// teardownLocked must be called with lifecycleMu held.
func teardownLocked() {
	// Re-create the route server with an empty config: this closes the existing
	// controller HTTP/TLS/unix/pipe servers. Wait until the port is released so
	// a subsequent start() cannot race with the old server's close goroutine.
	route.ReCreateServer(&route.Config{})
	if activeControllerAddr != "" {
		waitTCPClosed(activeControllerAddr, 2*time.Second)
		activeControllerAddr = ""
	}
	executor.Shutdown()
	// executor.Shutdown() closes the TUN listener but leaves listener.LastTunConf
	// set; reset it so a restart with an identical tun config still creates a
	// new TUN listener.
	listener.ReCreateTun(LC.Tun{}, tunnel.Tunnel)
	running = false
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

func waitTCPClosed(addr string, timeout time.Duration) {
	deadline := time.Now().Add(timeout)
	for {
		conn, err := net.DialTimeout("tcp", addr, 200*time.Millisecond)
		if err != nil {
			return
		}
		_ = conn.Close()
		if time.Now().After(deadline) {
			return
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
