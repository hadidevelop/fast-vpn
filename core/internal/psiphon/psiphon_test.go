package psiphon

import (
	"context"
	"encoding/json"
	"errors"
	"net"
	"os"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/socks"
)

func TestConfigHasNoLocalProxy(t *testing.T) {
	c := &Client{Dir: t.TempDir()}
	b, err := c.configJSON(Options{Region: "DE", Upstream: "u:p@127.0.0.1:1080"})
	if err != nil {
		t.Fatal(err)
	}
	var m map[string]any
	if err := json.Unmarshal(b, &m); err != nil {
		t.Fatal(err)
	}
	if m["DisableLocalSocksProxy"] != true || m["DisableLocalHTTPProxy"] != true {
		t.Fatalf("a local proxy is on: %s", b)
	}
	if _, ok := m["LocalSocksProxyPort"]; ok {
		t.Fatalf("a SOCKS port is set: %s", b)
	}
	if m["UpstreamProxyURL"] != "socks5://u:p@127.0.0.1:1080" || m["EgressRegion"] != "DE" {
		t.Fatalf("bad config: %s", b)
	}
}

func TestNotices(t *testing.T) {
	c := &Client{upCh: make(chan struct{}, 1)}
	c.onNotice([]byte(`{"noticeType":"ConnectedServerRegion","data":{"serverRegion":"NL"}}`))
	c.onNotice([]byte(`{"noticeType":"Tunnels","data":{"count":1}}`))
	c.onNotice([]byte(`{"noticeType":"Tunnels","data":{"count":0}}`))
	c.onNotice([]byte(`{"noticeType":"Tunnels","data":{"count":1}}`)) // no panic on a second "up"
	if c.Region() != "NL" {
		t.Fatalf("region %q", c.Region())
	}
	select {
	case <-c.upCh:
	default:
		t.Fatal("no up signal")
	}
}

func TestDialWithoutTunnel(t *testing.T) {
	c := &Client{}
	if _, err := c.Dial(context.Background(), "example.com:443"); !errors.Is(err, ErrNotConnected) {
		t.Fatalf("err = %v", err)
	}
	c.Stop() // stopping a client that never ran is fine
}

// Start that runs out of time lets go of tunnel-core's globals, so a
// second Start can run (one tunnel-core per process).
func TestStartTimesOutAndRestarts(t *testing.T) {
	for i := 0; i < 2; i++ {
		c := &Client{Dir: t.TempDir()}
		ctx, cancel := context.WithTimeout(context.Background(), 1500*time.Millisecond)
		err := c.Start(ctx, Options{Upstream: "127.0.0.1:9"})
		cancel()
		if err == nil {
			c.Stop()
			t.Fatal("connected through a dead upstream")
		}
		if c.Running() {
			t.Fatal("still running after a failed start")
		}
	}
}

// TestLive connects for real (FASTVPN_PSIPHON_LIVE=1) and fetches a page
// through the tunnel with no local port.
func TestLive(t *testing.T) {
	if os.Getenv("FASTVPN_PSIPHON_LIVE") == "" {
		t.Skip("set FASTVPN_PSIPHON_LIVE=1")
	}
	c := &Client{Dir: t.TempDir()}
	ctx, cancel := context.WithTimeout(context.Background(), 150*time.Second)
	defer cancel()
	if err := c.Start(ctx, Options{}); err != nil {
		t.Fatal(err)
	}
	defer c.Stop()
	conn, err := c.Dial(ctx, "example.com:80")
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	_, _ = conn.Write([]byte("HEAD / HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n"))
	b := make([]byte, 64)
	n, _ := conn.Read(b)
	if !strings.HasPrefix(string(b[:n]), "HTTP/1.1") {
		t.Fatalf("reply %q", b[:n])
	}
	t.Logf("region %s, reply %q", c.Region(), b[:n])
}

// TestLiveUpstream connects for real through a SOCKS5 upstream with a
// login, as Psiphon does as the inner mode of a chain.
func TestLiveUpstream(t *testing.T) {
	if os.Getenv("FASTVPN_PSIPHON_LIVE") == "" {
		t.Skip("set FASTVPN_PSIPHON_LIVE=1")
	}
	var used atomic.Int32
	up, err := socks.Serve(func(ctx context.Context, target string) (net.Conn, error) {
		used.Add(1)
		var d net.Dialer
		return d.DialContext(ctx, "tcp", target)
	})
	if err != nil {
		t.Fatal(err)
	}
	defer up.Close()
	c := &Client{Dir: t.TempDir()}
	ctx, cancel := context.WithTimeout(context.Background(), 150*time.Second)
	defer cancel()
	if err := c.Start(ctx, Options{Upstream: up.User + ":" + up.Pass + "@" + up.Addr()}); err != nil {
		t.Fatal(err)
	}
	defer c.Stop()
	if used.Load() == 0 {
		t.Fatal("the upstream was not used")
	}
	conn, err := c.Dial(ctx, "example.com:80")
	if err != nil {
		t.Fatal(err)
	}
	conn.Close()
}
