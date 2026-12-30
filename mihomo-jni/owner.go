package main

/*
#include <stdlib.h>
int lookupUid(long long epoch, int protocol, char *src, int sport, char *dst, int dport);
void reportRoute(long long epoch, int uid, char *rule, char *outbound, int failure);
*/
import "C"

import (
	"errors"
	"net/netip"
	"strconv"
	"strings"
	"sync/atomic"
	"unsafe"

	"github.com/metacubex/mihomo/component/process"
	"github.com/metacubex/mihomo/config"
	M "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/constant/features"
	"github.com/metacubex/mihomo/tunnel"
)

// The callbacks are fixed at init, only the session changes. No lifecycle lock
// is taken by a flow (the TUN listener may be joining it during shutdown).
type routeSession struct {
	epoch    uint64
	required bool
	// Key by the exact compiled rule passed back by tunnel.match. Matching
	// on payload or outbound alone would conflate duplicates and inversions.
	appRules map[M.Rule]string
	lookup   func(uint64, int, netip.AddrPort, netip.AddrPort) int
	report   func(uint64, int, string, string, int)
}

var currentRoute atomic.Pointer[routeSession]

func init() {
	process.DefaultPackageNameResolver = findAndroidOwner
	tunnel.AppRouteCurrent = func(epoch uint64) bool {
		s := currentRoute.Load()
		return s != nil && s.epoch == epoch
	}
	tunnel.AppRouteResult = reportAndroidRoute
}

func makeRouteSession(cfg *config.Config, hasTun bool, epoch uint64) (*routeSession, error) {
	s := &routeSession{epoch: epoch, lookup: lookupUid, report: reportRoute}
	for index, rule := range cfg.Rules {
		if !rule.ShouldFindProcess() {
			continue
		}
		if !features.CMFA || epoch == 0 || !hasTun || cfg.General.Mode != tunnel.Rule || !cfg.General.FindProcessMode.Always() {
			return nil, errors.New("Mihomo app rules require Android socket owner, TUN and find-process-mode: always")
		}
		// A process-name rule has no safe fallback when the Android host only
		// returns a UID. The generator emits UID or NOT(UID / OR(UID...)).
		if rule.RuleType() != M.Uid && (rule.RuleType() != M.NOT || !strings.Contains(rule.Payload(), "Uid,") || strings.Contains(rule.Payload(), "Process")) {
			return nil, errors.New("Android app rule requires an exact UID mapping")
		}
		if s.appRules == nil {
			s.appRules = make(map[M.Rule]string)
		}
		kind := "UID"
		if rule.RuleType() == M.NOT {
			kind = "NOT-UID"
		}
		s.appRules[rule] = kind + "[" + strconv.Itoa(index) + "]"
		s.required = true
	}
	return s, nil
}

func findAndroidOwner(m *M.Metadata) (string, error) {
	s := currentRoute.Load()
	if s == nil || m.Type != M.TUN {
		return "", process.ErrNotFound
	}
	m.OwnerSession = s.epoch
	if !s.required {
		return "", nil
	}
	protocol := 0
	switch m.NetWork {
	case M.TCP:
		protocol = 6
	case M.UDP:
		protocol = 17
	}
	// listener/sing/sing.go sets both endpoints from the original IP packet.
	// Do not substitute sniffed hosts or the upstream address of a fake IP.
	src, dst := m.SourceAddrPort(), m.AddrPort()
	uid := -1
	if protocol != 0 && src.IsValid() && dst.IsValid() && src.Port() != 0 && dst.Port() != 0 {
		uid = s.lookup(s.epoch, protocol, src, dst)
	}
	if uid <= 0 || currentRoute.Load() != s {
		s.report(s.epoch, -1, "OWNER_UNAVAILABLE", "REJECT", 0)
		return "", process.ErrNotFound
	}
	// The CMFA resolver itself must populate Uid. Android PACKAGE rules are
	// compiled to UID too, never approximate a process name from the tuple.
	m.Uid = uint32(uid)
	return "", nil
}

func reportAndroidRoute(m *M.Metadata, rule M.Rule, outbound string, dialErr error) {
	s := currentRoute.Load()
	if s == nil || !s.required || m.OwnerSession != s.epoch {
		return
	}
	name := "NO_MATCH"
	if rule != nil {
		name = rule.RuleType().String()
		if rule.ShouldFindProcess() {
			if label, ok := s.appRules[rule]; ok {
				name = label
			}
		}
	}
	if outbound == "" {
		name, outbound = name+":OUTBOUND_UNAVAILABLE", "REJECT"
	}
	// Pass only fixed categories to Android, never a raw error containing endpoints.
	failure := 0
	if dialErr != nil {
		failure = 1
		if strings.HasSuffix(dialErr.Error(), "REALITY authentication failed") {
			failure = 2
		}
	}
	s.report(s.epoch, int(m.Uid), name, outbound, failure)
}

func lookupUid(epoch uint64, protocol int, src, dst netip.AddrPort) int {
	local, remote := C.CString(src.Addr().String()), C.CString(dst.Addr().String())
	defer C.free(unsafe.Pointer(local))
	defer C.free(unsafe.Pointer(remote))
	return int(C.lookupUid(C.longlong(epoch), C.int(protocol), local, C.int(src.Port()), remote, C.int(dst.Port())))
}

func reportRoute(epoch uint64, uid int, rule, outbound string, failure int) {
	name, tag := C.CString(rule), cError(outbound)
	defer C.free(unsafe.Pointer(name))
	defer C.free(unsafe.Pointer(tag))
	C.reportRoute(C.longlong(epoch), C.int(uid), name, tag, C.int(failure))
}
