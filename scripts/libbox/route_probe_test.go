package daemon_test

import (
	"context"
	"errors"
	"fmt"
	"net"
	"syscall"
	"testing"

	"github.com/sagernet/sing-box/daemon"
	"github.com/sagernet/sing-box/include"
)

// Exercise the actual service entry point used by libbox. A reachable port alone
// cannot prove that this session successfully bound the private HTTP inbound.
func TestYuyRouteProbeBindRequired(t *testing.T) {
	reserved, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal("could not reserve a loopback port")
	}
	defer reserved.Close()
	ctx := include.Context(context.Background())
	svc := daemon.NewStartedService(daemon.ServiceOptions{Context: ctx, LogMaxLines: 16})
	defer svc.Close()
	defer svc.CloseService()
	const previous = `{"log":{"disabled":true}}`
	cfg := fmt.Sprintf(`{"log":{"disabled":true},
		"inbounds":[{"type":"http","tag":"route-probe","listen":"127.0.0.1",
		"listen_port":%d,"users":[{"username":"fixture","password":"unused"}]}]}`, reserved.Addr().(*net.TCPAddr).Port)
	start := func(config string) error {
		return svc.StartOrReloadService(ctx, config, &daemon.OverrideOptions{})
	}
	for _, phase := range []string{"start", "reload"} {
		if phase == "reload" && (start(previous) != nil || svc.Instance() == nil) {
			t.Fatal("could not start the previous session")
		}
		if err := start(cfg); !errors.Is(err, syscall.EADDRINUSE) || svc.Instance() != nil {
			t.Fatalf("%s must reject an occupied probe listener without publishing an instance", phase)
		}
	}
	if reserved.Close() != nil || start(cfg) != nil || svc.Instance() == nil {
		t.Fatal("the same probe configuration must start after releasing the port")
	}
}
