package reality_test

import (
	"context"
	"crypto/ecdh"
	"crypto/rand"
	"encoding/base64"
	"io"
	"log"
	"net"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/metacubex/mihomo/adapter/outbound"
	client "github.com/metacubex/mihomo/component/tls"
	server "github.com/xtls/reality"
)

// Use Xray's pinned server library, a disposable TLS target and ephemeral keys.
// The server requires the final X25519MLKEM768 share before the optional X25519 share.
func TestAndroidRealityPeer(t *testing.T) {
	target := httptest.NewUnstartedServer(nil)
	target.Config.ErrorLog = log.New(io.Discard, "", 0) // Expected probe failures on the local test certificate.
	target.StartTLS()
	defer target.Close()
	key, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	const sni = "example.com"
	cfg := &server.Config{
		Type: "tcp", Dest: target.Listener.Addr().String(), DialContext: (&net.Dialer{Timeout: 3 * time.Second}).DialContext,
		ServerNames: map[string]bool{sni: true}, PrivateKey: key.Bytes(),
		ShortIds: map[[8]byte]bool{{0, 0x23, 0xab}: true}, SessionTicketsDisabled: true,
	}
	server.DetectPostHandshakeRecordsLens(cfg)
	for _, tc := range []struct {
		name, sid string
		ok        bool
	}{{"valid", "0023Ab", true}, {"wrong_short_id", "0023ac", false}} {
		t.Run(tc.name, func(t *testing.T) {
			opts := outbound.RealityOptions{PublicKey: base64.RawURLEncoding.EncodeToString(key.PublicKey().Bytes()), ShortID: tc.sid, SupportX25519MLKEM768: true}
			rc, err := opts.Parse()
			if err != nil {
				t.Fatal(err)
			}
			ln, err := net.Listen("tcp", "127.0.0.1:0")
			if err != nil {
				t.Fatal(err)
			}
			defer ln.Close()
			ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
			defer cancel()
			done := make(chan error, 1)
			go func() {
				conn, err := ln.Accept()
				if err != nil {
					done <- err
					return
				}
				defer conn.Close()
				_ = conn.SetDeadline(time.Now().Add(14 * time.Second))
				peer, err := server.Server(ctx, conn, cfg)
				if err == nil {
					_, err = io.WriteString(peer, "authenticated")
				}
				done <- err
			}()
			raw, err := net.DialTimeout("tcp", ln.Addr().String(), 3*time.Second)
			if err != nil {
				t.Fatal(err)
			}
			defer raw.Close()
			_ = raw.SetDeadline(time.Now().Add(14 * time.Second))
			fp, supported := client.GetFingerprint("chrome")
			if !supported || !rc.SupportX25519MLKEM768 {
				t.Fatal("Mihomo REALITY Chrome hybrid fingerprint unavailable")
			}
			conn, err := client.GetRealityConn(ctx, raw, fp, sni, rc)
			if !tc.ok {
				if err == nil || conn != nil {
					t.Fatal("accepted mismatched short id")
				}
				_ = raw.Close()
			} else {
				if err != nil {
					t.Fatal(err)
				}
				defer conn.Close()
				buf := make([]byte, len("authenticated"))
				if _, err := io.ReadFull(conn, buf); err != nil || string(buf) != "authenticated" {
					t.Fatalf("peer proof: %v", err)
				}
			}
			select {
			case err := <-done:
				if (err == nil) != tc.ok {
					t.Fatalf("unexpected REALITY peer outcome: %v", err)
				}
			case <-ctx.Done():
				t.Fatal(ctx.Err())
			}
		})
	}
}
