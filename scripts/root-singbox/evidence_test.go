package route

import (
    "os"
    "path/filepath"
    "strings"
    "testing"
)

func TestYuyRootEvidence(t *testing.T) {
    path := filepath.Join(t.TempDir(), "events")
    if err := os.WriteFile(path, nil, 0600); err != nil { t.Fatal(err) }
    t.Setenv("YUY_ROOT_EVENTS", path)
    yuyRootEvidence("root-uid-10123", "tcp", 3, "p_example")
    yuyRootEvidence("tun-in", "tcp", 3, "p_example")
    yuyRootEvidence("root-uid-10123", "udp", 4, "contains.destination.example.com")
    yuyRootEvidence("root-uid-10123", "icmp", 4, "direct")
    content, err := os.ReadFile(path)
    if err != nil { t.Fatal(err) }
    if string(content) != "ROOT_ROUTE inbound=root-uid-10123 network=tcp rule=3 outbound=p_example\n" { t.Fatal("unsafe or missing evidence") }
    if err := os.WriteFile(path, []byte(strings.Repeat("x", 65536)), 0600); err != nil { t.Fatal(err) }
    yuyRootEvidence("root-default", "udp", -1, "direct")
    stat, _ := os.Stat(path)
    if stat.Size() != 65536 { t.Fatal("evidence bound exceeded") }
}
