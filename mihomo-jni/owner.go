package main

/*
#include <stdlib.h>
int lookupUid(long long epoch, int protocol, char *src, int sport, char *dst, int dport);
void reportRoute(long long epoch, int uid, char *rule, char *outbound, int failure, int domain);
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
	epoch     uint64
	required  bool
	blockIPv6 bool
	// Key by the exact compiled rule passed back by tunnel.match. Matching
	// on payload or outbound alone would conflate duplicates and inversions.
	appRules map[M.Rule]string
	lookup   func(uint64, int, netip.AddrPort, netip.AddrPort) int
	report   func(uint64, int, string, string, int, bool)
}

var currentRoute atomic.Pointer[routeSession]

func init() {
	process.DefaultPackageNameResolver = findAndroidOwner
	tunnel.AppRouteCurrent = func(epoch uint64) bool {
		s := currentRoute.Load()
		return s != nil && s.epoch == epoch
	}
	tunnel.AppRouteResult = reportAndroidRoute
	tunnel.AppRouteNeedsOwner = needsOwner
}

// v1.19.36 wraps each top-level rule for statistics and no longer exposes
// ShouldFindProcess. Inspect the actual operands, never a formatted payload
// which can contain arbitrary domain or regular expression text.
func children(rule M.Rule) []M.Rule {
	if wrapper, ok := rule.(M.RuleWrapper); ok {
		rule = wrapper.Unwrap()
	}
	if logic, ok := rule.(interface{ Children() []M.Rule }); ok {
		return logic.Children()
	}
	return nil
}

func needsOwner(rule M.Rule) bool {
	switch rule.RuleType() {
	case M.Uid, M.ProcessName, M.ProcessPath, M.ProcessNameRegex, M.ProcessPathRegex, M.ProcessNameWildcard, M.ProcessPathWildcard:
		return true
	case M.AND, M.OR, M.NOT, M.SubRules:
		for _, child := range children(rule) {
			if needsOwner(child) {
				return true
			}
		}
	}
	return false
}

func supportedUIDRule(rule M.Rule) bool {
	if rule.RuleType() == M.Uid {
		return true
	}
	args := children(rule)
	if rule.RuleType() != M.NOT || len(args) != 1 {
		return false
	}
	if args[0].RuleType() == M.Uid {
		return true
	}
	if args[0].RuleType() != M.OR {
		return false
	}
	uids := children(args[0])
	for _, uid := range uids {
		if uid.RuleType() != M.Uid {
			return false
		}
	}
	return len(uids) > 0
}

func makeRouteSession(cfg *config.Config, hasTun bool, epoch uint64) (*routeSession, error) {
	s := &routeSession{epoch: epoch, lookup: lookupUid, report: reportRoute, blockIPv6: hasTun && !cfg.General.IPv6}
	for index, rule := range cfg.Rules {
		if !needsOwner(rule) {
			continue
		}
		if !features.CMFA || epoch == 0 || !hasTun || cfg.General.Mode != tunnel.Rule || cfg.General.FindProcessMode != process.FindProcessAlways {
			return nil, errors.New("Mihomo app rules require Android socket owner, TUN and find-process-mode: always")
		}
		// A process-name rule has no safe fallback when the Android host only
		// returns a UID. The generator emits UID or NOT(UID / OR(UID...)).
		if !supportedUIDRule(rule) {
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
	// TUN metadata still has the original IPs here. After sniffing an SNI
	// the destination can be a domain and no longer match IP-CIDR6,::/0.
	if s.blockIPv6 && (m.SrcIP.Is6() || m.DstIP.Is6()) {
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
		s.report(s.epoch, -1, "OWNER_UNAVAILABLE", "REJECT", 0, false)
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
		if label, ok := s.appRules[rule]; ok {
			name = label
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
	s.report(s.epoch, int(m.Uid), name, outbound, failure, m.AppDomain)
}

func lookupUid(epoch uint64, protocol int, src, dst netip.AddrPort) int {
	local, remote := C.CString(src.Addr().String()), C.CString(dst.Addr().String())
	defer C.free(unsafe.Pointer(local))
	defer C.free(unsafe.Pointer(remote))
	return int(C.lookupUid(C.longlong(epoch), C.int(protocol), local, C.int(src.Port()), remote, C.int(dst.Port())))
}

func reportRoute(epoch uint64, uid int, rule, outbound string, failure int, domain bool) {
	name, tag := C.CString(rule), cError(outbound)
	defer C.free(unsafe.Pointer(name))
	defer C.free(unsafe.Pointer(tag))
	var isDomain C.int
	if domain {
		isDomain = 1
	}
	C.reportRoute(C.longlong(epoch), C.int(uid), name, tag, C.int(failure), isDomain)
}
