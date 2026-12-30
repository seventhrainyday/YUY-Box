// Copied into the pinned sing-box dns/transport/fakeip package by build-libbox.sh.
package fakeip

import (
	"net/netip"
	"os"
	"path/filepath"
	"testing"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/experimental/cachefile"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/service"
	"github.com/sagernet/sing/service/filemanager"
)

// A reload creates fresh services in the same private working directory. Use
// real bbolt transactions and the same close order as libbox.
func openYuyFakeIP(t *testing.T, dir string, ipv6, dnsCache bool) (*Store, *adapter.Scope) {
	t.Helper()
	ctx := filemanager.WithDefault(t.Context(), dir, "", os.Getuid(), os.Getgid())
	logger := log.NewNOPFactory().Logger()
	scope := adapter.NewScope(ctx, logger)
	t.Cleanup(func() { _ = scope.Close() })
	cache := cachefile.New(ctx, logger, option.CacheFileOptions{
		Enabled: true, StoreFakeIP: true, StoreDNS: dnsCache, Path: filepath.Join(dir, "cache.db"),
	})
	service.MustRegister[adapter.CacheFile](ctx, cache)
	if err := scope.Start(cache.Name(), cache, adapter.StartStateInitialize); err != nil {
		t.Fatal(err)
	}
	info, err := os.Stat(filepath.Join(dir, "cache.db"))
	if err != nil || info.Mode().Perm() != 0o600 {
		t.Fatalf("expected a private cache file, got %v: %v", info, err)
	}
	var v6 netip.Prefix
	if ipv6 {
		v6 = netip.MustParsePrefix("fc00::/18")
	}
	store, err := NewStore(ctx, logger, netip.MustParsePrefix("198.18.0.0/15"), v6)
	if err != nil {
		t.Fatal(err)
	}
	if err = store.Start(); err != nil {
		t.Fatal(err)
	}
	return store, scope
}

func TestYuyFakeIPReload(t *testing.T) {
	dir := t.TempDir()
	var first4, first6 netip.Addr
	for i, dual := range []bool{false, false, true, false, true} {
		store, scope := openYuyFakeIP(t, dir, dual, i%2 == 0)
		check := func(domain string, ipv6 bool, first *netip.Addr) {
			t.Helper()
			if first.IsValid() {
				if domainFound, ok := store.Lookup(*first); !ok || domainFound != domain {
					t.Fatalf("reload %d lost previous mapping for %s", i, domain)
				}
			}
			addr, err := store.Create(domain, ipv6)
			if err != nil || !addr.IsValid() || !store.Contains(addr) || first.IsValid() && addr != *first {
				t.Fatalf("reload %d failed to recover address for %s: %v", i, domain, err)
			}
			*first = addr
		}
		check("v4.example.org", false, &first4)
		if dual {
			check("v6.example.org", true, &first6)
		} else if first6.IsValid() {
			if _, ok := store.Lookup(first6); ok || store.Contains(first6) {
				t.Fatal("disabled IPv6 mapping still accessible")
			}
			if addr, err := store.Create("v6.example.org", true); err == nil || addr.IsValid() {
				t.Fatal("disabled IPv6 mapping was reissued")
			}
			if addr, err := store.Create("second.example.org", false); err != nil || addr == first4 {
				t.Fatalf("IPv4 reservation failed while IPv6 disabled: %v", err)
			}
		}
		// Simulate a process exit before Store.Close saved the latest cursors.
		if i != 3 {
			if err := store.Close(); err != nil {
				t.Fatal(err)
			}
		}
		if err := scope.Close(); err != nil {
			t.Fatal(err)
		}
		if i == 0 {
			// The next start must also tighten older files without replacing them.
			if err := os.Chmod(filepath.Join(dir, "cache.db"), 0o640); err != nil {
				t.Fatal(err)
			}
		}
	}
}

func TestYuyFakeIPWriteFailure(t *testing.T) {
	store, scope := openYuyFakeIP(t, t.TempDir(), false, false)
	// Prime the reservation, then fail the mapping write, not the reservation.
	if _, err := store.Create("first.example.org", false); err != nil {
		t.Fatal(err)
	}
	if err := scope.Close(); err != nil {
		t.Fatal(err)
	}
	if addr, err := store.Create("second.example.org", false); err == nil || addr.IsValid() {
		t.Fatal("returned a synthetic address without committing its mapping")
	}
}

func TestYuyFakeIPRequiresCache(t *testing.T) {
	logger := log.NewNOPFactory().Logger()
	for _, withCache := range []bool{false, true} {
		ctx := t.Context()
		if withCache {
			ctx = service.ContextWith[adapter.CacheFile](ctx, cachefile.New(ctx, logger, option.CacheFileOptions{Enabled: true}))
		}
		store, err := NewStore(ctx, logger, netip.MustParsePrefix("198.18.0.0/15"), netip.Prefix{})
		if err != nil {
			t.Fatal(err)
		}
		if err = store.Start(); err == nil {
			t.Fatal("silently accepted memory-only FakeIP")
		}
	}
}

func TestYuyFakeIPUnavailableCache(t *testing.T) {
	logger := log.NewNOPFactory().Logger()
	cache := cachefile.New(t.Context(), logger, option.CacheFileOptions{
		Enabled: true, StoreFakeIP: true, Path: t.TempDir(), // Directory, not a writable file.
	})
	scope := adapter.NewScope(t.Context(), logger)
	defer scope.Close()
	if err := scope.Start(cache.Name(), cache, adapter.StartStateInitialize); err == nil {
		t.Fatal("accepted an unusable cache file")
	}
}
