// Copied into the pinned sing-box route package by build-libbox.sh.
package route

import (
	"context"
	"errors"
	"strconv"
	"strings"
	"time"

	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/option"
	R "github.com/sagernet/sing-box/route/rule"
	"github.com/sagernet/sing-mux"
	"github.com/sagernet/sing-vmess"
	"github.com/sagernet/sing-vmess/packetaddr"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/common/uot"
)

var errAppOwner = errors.New("[app-route] engine=sing-box TUN owner unavailable, connection rejected")
var errMissingFakeIP = errors.New("missing fakeip record in persistent cache, connection rejected")

// The keys are the actual compiled rules, including their original order and
// inversion. Only rules installed in this Router can enable or report a match.
type appRouteGuard struct {
	rules          map[adapter.Rule]string
	requirePackage bool
}

func (g *appRouteGuard) register(index int, options option.Rule, compiled adapter.Rule) {
	rules := []option.Rule{options}
	kind := "UID"
	if hasRule(rules, func(rule option.DefaultRule) bool {
		return len(rule.PackageName) > 0 || len(rule.PackageNameRegex) > 0
	}) {
		g.requirePackage = true
		kind = "PACKAGE"
	} else if !hasRule(rules, func(rule option.DefaultRule) bool { return len(rule.UserID) > 0 }) {
		return
	}
	if g.rules == nil {
		g.rules = make(map[adapter.Rule]string)
	}
	g.rules[compiled] = kind + "[" + strconv.Itoa(index) + "]"
}

// Called before FakeIP restoration, sniffing, inversion or selection of a
// default outbound. Do not reuse the 200ms process cache across socket owners.
func (r *Router) prepareAppOwner(ctx context.Context, metadata *adapter.InboundContext) error {
	if r.appRoutes.rules == nil || metadata.InboundType != C.TypeTun {
		r.searchProcessInfo(ctx, metadata)
		return nil
	}
	if r.processSearcher == nil {
		return errAppOwner
	}
	destination := metadata.Destination
	if metadata.OriginDestination.IsValid() {
		destination = metadata.OriginDestination
	}
	owner, err := r.processSearcher.FindProcessInfo(ctx, metadata.Network, metadata.Source.AddrPort(), destination.AddrPort())
	if err != nil || owner == nil || owner.UserId <= 0 || (r.appRoutes.requirePackage && len(owner.AndroidPackageNames) == 0) {
		return errAppOwner
	}
	metadata.ProcessInfo = owner
	return nil
}

// Keep the address used for UID lookup and rule matching intact until both the
// winning rule and its final group member are known. A geosite-cn DNS answer
// can be a local CDN address which is unusable from the selected proxy.
func (r *Router) routeAppDestination(metadata *adapter.InboundContext, rule adapter.Rule, outbound adapter.Outbound) bool {
	if metadata.InboundType != C.TypeTun || metadata.ProcessInfo == nil || r.appRoutes.rules[rule] == "" ||
		!metadata.Destination.IsIP() || metadata.FakeIP || metadata.RouteOriginalDestination.IsValid() ||
		metadata.SniffedHost == "" || metadata.SniffError != nil {
		return false
	}
	switch outbound.Type() {
	case C.TypeVMess, C.TypeVLESS, C.TypeSOCKS:
		// packetaddr UDP and SOCKS4 require the original IP.
		proxy, ok := outbound.(interface{ CanRouteAppDomain(string) bool })
		if !ok || !proxy.CanRouteAppDomain(metadata.Network) {
			return false
		}
	case C.TypeHTTP, C.TypeTrojan, C.TypeShadowsocks, C.TypeHysteria, C.TypeHysteria2,
		C.TypeTUIC, C.TypeAnyTLS, C.TypeNaive, C.TypeSSH:
	default:
		return false // Direct, IP tunnels and unknown outbound types.
	}
	host := strings.ToLower(strings.TrimSuffix(metadata.SniffedHost, "."))
	if !M.IsDomainName(host) || !strings.Contains(host, ".") || strings.HasSuffix(host, ".") {
		return false
	}
	// Sniffed input must not turn a normal flow into a proxy control stream.
	switch host {
	case mux.Destination.Fqdn, vmess.MuxDestination.Fqdn, uot.MagicAddress, uot.LegacyMagicAddress, packetaddr.SeqPacketMagicAddress:
		return false
	}
	metadata.RouteOriginalDestination = metadata.Destination
	metadata.Destination = M.Socksaddr{Fqdn: host, Port: metadata.Destination.Port}
	metadata.DestinationAddresses = nil
	return true
}

// Shared UIDs can contain dozens of packages. Keep the complete list for
// rule matching, but never imply the first package owns the socket.
func packageLogLabel(packages []string) string {
	if len(packages) > 1 {
		return "<shared> count=" + strconv.Itoa(len(packages))
	}
	if len(packages) == 1 && packages[0] != "" {
		return packages[0]
	}
	return "<unknown>"
}

func (r *Router) logAppRoute(ctx context.Context, metadata *adapter.InboundContext, rule adapter.Rule, outbound string) {
	if r.appRoutes.rules == nil || metadata.InboundType != C.TypeTun || metadata.ProcessInfo == nil {
		return
	}
	name := "Match"
	var target string
	if rule != nil {
		name = r.appRoutes.rules[rule]
		if name == "" {
			name = "Other"
		}
		if action, ok := rule.Action().(*R.RuleActionRoute); ok && action.Outbound != outbound {
			target = " via=" + action.Outbound
		}
	}
	// Do not attribute a shared Android UID to the first package in the list.
	pkg := "<unknown>"
	if packages := metadata.ProcessInfo.AndroidPackageNames; len(packages) == 1 && packages[0] != "" {
		pkg = packages[0]
	} else if len(packages) > 1 {
		pkg = "<shared>"
	}
	destination := "ip"
	if metadata.Destination.IsDomain() {
		destination = "domain"
	}
	r.logger.InfoContext(ctx, "[app-route] engine=sing-box package=", pkg, " uid=", metadata.ProcessInfo.UserId,
		" rule=", name, " outbound=", outbound, target, " network=", metadata.Network, " destination=", destination)
}

// URL tests measure the entire request, not a single RTT. Use a recent
// successful measurement for the actual exit as a hint, with room for
// handshake variation. A cold or stale path gets a separate initial budget.
func (m *ConnectionManager) quicDialBudget(dialer N.Dialer) time.Duration {
	const cold = 2500 * time.Millisecond
	exit, ok := dialer.(adapter.Outbound)
	if !ok || exit.Tag() == "" {
		return cold
	}
	sample := m.urlTestHistory.LoadURLTestHistory(exit.Tag())
	if sample == nil || sample.Delay == 0 {
		return cold
	}
	if age := time.Since(sample.Time); age < 0 || age > 5*time.Minute {
		return cold
	}
	return min(4*time.Second, max(1500*time.Millisecond, 3*time.Duration(sample.Delay)*time.Millisecond))
}

func isVLESSQUIC(dialer N.Dialer, metadata adapter.InboundContext) bool {
	if metadata.InboundType != C.TypeTun || metadata.Network != N.NetworkUDP || metadata.Protocol != C.ProtocolQUIC || metadata.Destination.Port != 443 {
		return false
	}
	exit, ok := dialer.(adapter.Outbound)
	return ok && exit.Type() == C.TypeVLESS
}
