package route

import (
    "fmt"
    "os"
    "strings"
    "sync"
)

var yuyEvidenceMutex sync.Mutex

// Only fixed channel IDs and generated outbound tags. Never destination, rule text or native errors.
func yuyRootEvidence(inbound, network string, index int, outbound string) {
    if !strings.HasPrefix(inbound, "root-") || !yuySafeTag(inbound) || !yuySafeTag(outbound) {
        return
    }
    if network != "tcp" && network != "udp" { return }
    path := os.Getenv("YUY_ROOT_EVENTS")
    if path == "" { return }
    yuyEvidenceMutex.Lock()
    defer yuyEvidenceMutex.Unlock()
    file, err := os.OpenFile(path, os.O_WRONLY|os.O_APPEND, 0600)
    if err != nil { return }
    defer file.Close()
    stat, err := file.Stat()
    if err != nil || stat.Size() >= 65536 { return }
    fmt.Fprintf(file, "ROOT_ROUTE inbound=%s network=%s rule=%d outbound=%s\n", inbound, network, index, outbound)
}

func yuySafeTag(value string) bool {
    if value == "" || len(value) > 96 { return false }
    for _, c := range value {
        if !((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '_') { return false }
    }
    return true
}
