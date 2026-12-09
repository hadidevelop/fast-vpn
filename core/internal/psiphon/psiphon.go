// Package psiphon runs psiphon-tunnel-core as a library inside the core
// (no separate program) and dials through its controller directly. There
// is no local SOCKS or HTTP proxy port: nothing else on the phone can use
// the tunnel, and there is no loopback port to find.
package psiphon

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	ppsiphon "github.com/Psiphon-Labs/psiphon-tunnel-core/psiphon"

	"github.com/armanlife/arman-vpn-client/core/internal/logx"
)

// The public network settings psiphon-tunnel-core's own console client
// samples use.
const (
	propagationChannel = "FFFFFFFFFFFFFFFF"
	sponsor            = "FFFFFFFFFFFFFFFF"
	serverListURL      = "https://s3.amazonaws.com//psiphon/web/mjr4-p23r-puwl/server_list_compressed"
	serverListKey      = "MIICIDANBgkqhkiG9w0BAQEFAAOCAg0AMIICCAKCAgEAt7Ls+/39r+T6zNW7GiVpJfzq/xvL9SBH" +
		"5rIFnk0RXYEYavax3WS6HOD35eTAqn8AniOwiH+DOkvgSKF2caqk/y1dfq47Pdymtwzp9ikpB1C5" +
		"OfAysXzBiwVJlCdajBKvBZDerV1cMvRzCKvKwRmvDmHgphQQ7WfXIGbRbmmk6opMBh3roE42Kcot" +
		"LFtqp0RRwLtcBRNtCdsrVsjiI1Lqz/lH+T61sGjSjQ3CHMuZYSQJZo/KrvzgQXpkaCTdbObxHqb6" +
		"/+i1qaVOfEsvjoiyzTxJADvSytVtcTjijhPEV6XskJVHE1Zgl+7rATr/pDQkw6DPCNBS1+Y6fy7G" +
		"stZALQXwEDN/qhQI9kWkHijT8ns+i1vGg00Mk/6J75arLhqcodWsdeG/M/moWgqQAnlZAGVtJI1O" +
		"geF5fsPpXu4kctOfuZlGjVZXQNW34aOzm8r8S0eVZitPlbhcPiR4gT/aSMz/wd8lZlzZYsje/Jr8" +
		"u/YtlwjjreZrGRmG8KMOzukV3lLmMppXFMvl4bxv6YFEmIuTsOhbLTwFgh7KYNjodLj/LsqRVfwz" +
		"31PgWQFTEPICV7GCvgVlPRxnofqKSjgTWI4mxDhBpVcATvaoBl1L/6WLbFvBsoAUBItWwctO2xal" +
		"KxF5szhGm8lccoc5MZr8kfE0uxMgsxz4er68iCID+rsCAQM="
)

// Available reports whether Psiphon is in this build: it is part of the
// core itself.
func Available() bool { return true }

// psiphon-tunnel-core keeps global state (its notice writer and data
// store), so only one Client runs at a time.
var running sync.Mutex

// Client is one running Psiphon.
type Client struct {
	Dir string

	mu         sync.Mutex
	controller *ppsiphon.Controller
	cancel     context.CancelFunc
	done       chan struct{}
	tunnels    atomic.Int32
	region     atomic.Value // string
	lastErr    atomic.Value // string
	upCh       chan struct{}
	held       bool
}

// Options are the user's Psiphon settings.
type Options struct {
	// Region is an exit country code, or "" for the best.
	Region string `json:"region"`
	// Upstream is a SOCKS5 proxy Psiphon reaches its network through, as
	// user:pass@host:port or host:port.
	Upstream string `json:"-"`
}

// configJSON is the tunnel-core config: no local proxies at all.
func (c *Client) configJSON(o Options) ([]byte, error) {
	m := map[string]any{
		"PropagationChannelId":               propagationChannel,
		"SponsorId":                          sponsor,
		"ClientPlatform":                     "Android",
		"ClientVersion":                      "1",
		"RemoteServerListURLs":               []any{map[string]any{"URL": base64.StdEncoding.EncodeToString([]byte(serverListURL)), "OnlyAfterAttempts": 0, "SkipVerify": false}},
		"RemoteServerListSignaturePublicKey": serverListKey,
		"DataRootDirectory":                  filepath.Join(c.Dir, "data"),
		"DisableLocalSocksProxy":             true,
		"DisableLocalHTTPProxy":              true,
		"EmitDiagnosticNotices":              false,
		"DNSResolverAlternateServers":        []string{"1.1.1.1", "8.8.8.8", "9.9.9.9"},
		"EgressRegion":                       o.Region,
	}
	if o.Upstream != "" {
		m["UpstreamProxyURL"] = "socks5://" + o.Upstream
	}
	return json.Marshal(m)
}

type notice struct {
	Type string         `json:"noticeType"`
	Data map[string]any `json:"data"`
}

// onNotice reads tunnel-core's notices: tunnel count, region, errors.
func (c *Client) onNotice(line []byte) {
	var n notice
	if json.Unmarshal(line, &n) != nil {
		return
	}
	switch n.Type {
	case "Tunnels":
		if f, ok := n.Data["count"].(float64); ok {
			c.tunnels.Store(int32(f))
			if f > 0 {
				select {
				case c.upCh <- struct{}{}:
				default:
				}
			}
		}
	case "ConnectedServerRegion":
		if r, ok := n.Data["serverRegion"].(string); ok {
			c.region.Store(r)
		}
	case "ActiveTunnel":
		if r, ok := n.Data["region"].(string); ok && r != "" {
			c.region.Store(r)
		}
	case "Error":
		if m, ok := n.Data["message"].(string); ok && m != "" {
			c.lastErr.Store(m)
		}
	}
}

// Start runs Psiphon and waits until a tunnel is up or ctx ends. The
// tunnel outlives ctx; Stop ends it.
func (c *Client) Start(ctx context.Context, o Options) error {
	c.Stop()
	// Wait for any other Client to let go of tunnel-core's globals.
	got := make(chan struct{})
	go func() { running.Lock(); close(got) }()
	select {
	case <-got:
	case <-ctx.Done():
		go func() { <-got; running.Unlock() }()
		return errors.New("Psiphon is busy")
	}
	c.mu.Lock()
	c.held = true
	c.upCh = make(chan struct{}, 1)
	c.mu.Unlock()
	c.tunnels.Store(0)
	c.lastErr.Store("")

	if err := os.MkdirAll(filepath.Join(c.Dir, "data"), 0o700); err != nil {
		c.release()
		return err
	}
	cfgJSON, err := c.configJSON(o)
	if err != nil {
		c.release()
		return err
	}
	if err := ppsiphon.SetNoticeWriter(ppsiphon.NewNoticeReceiver(c.onNotice)); err != nil {
		c.release()
		return err
	}
	fail := func(msg string, err error) error {
		c.Stop()
		if err != nil {
			msg += ": " + err.Error()
		} else if e, _ := c.lastErr.Load().(string); e != "" {
			msg += ": " + e
		}
		if len(msg) > 200 {
			msg = msg[:200]
		}
		return errors.New(msg)
	}
	config, err := ppsiphon.LoadConfig(cfgJSON)
	if err != nil {
		return fail("Psiphon config", err)
	}
	if err := config.Commit(true); err != nil {
		return fail("Psiphon config", err)
	}
	if err := ppsiphon.OpenDataStore(config); err != nil {
		return fail("Psiphon data", err)
	}
	controller, err := ppsiphon.NewController(config)
	if err != nil {
		ppsiphon.CloseDataStore()
		return fail("Psiphon", err)
	}
	life, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	c.mu.Lock()
	c.controller, c.cancel, c.done = controller, cancel, done
	up := c.upCh
	c.mu.Unlock()
	go func() {
		defer close(done)
		controller.Run(life)
		ppsiphon.CloseDataStore()
	}()
	select {
	case <-up:
	case <-done:
		return fail("Psiphon stopped", nil)
	case <-ctx.Done():
		return fail("Psiphon found no server in time", nil)
	}
	logx.Info("psiphon: connected region=%s", c.Region())
	return nil
}

// release lets go of tunnel-core's globals.
func (c *Client) release() {
	c.mu.Lock()
	held := c.held
	c.held = false
	c.mu.Unlock()
	if !held {
		return
	}
	ppsiphon.ResetNoticeWriter()
	running.Unlock()
}

// Region is the exit country of the tunnel.
func (c *Client) Region() string {
	r, _ := c.region.Load().(string)
	return r
}

// Running reports a Psiphon whose controller has not stopped.
func (c *Client) Running() bool {
	c.mu.Lock()
	ch := c.done
	c.mu.Unlock()
	if ch == nil {
		return false
	}
	select {
	case <-ch:
		return false
	default:
		return true
	}
}

// ErrNotConnected means there is no running tunnel.
var ErrNotConnected = errors.New("Psiphon is not connected")

// Dial connects to target (host:port) through Psiphon's tunnel; the name
// is resolved at the Psiphon server.
func (c *Client) Dial(ctx context.Context, target string) (net.Conn, error) {
	c.mu.Lock()
	ctl := c.controller
	c.mu.Unlock()
	if ctl == nil || !c.Running() {
		return nil, ErrNotConnected
	}
	if _, _, err := net.SplitHostPort(target); err != nil {
		return nil, fmt.Errorf("bad target %q", target)
	}
	type result struct {
		c   net.Conn
		err error
	}
	ch := make(chan result, 1)
	go func() {
		conn, err := ctl.Dial(target, nil)
		ch <- result{conn, err}
	}()
	select {
	case r := <-ch:
		if r.err != nil {
			return nil, cleanErr(r.err)
		}
		return r.c, nil
	case <-ctx.Done():
		go func() {
			if r := <-ch; r.c != nil {
				_ = r.c.Close()
			}
		}()
		return nil, ctx.Err()
	}
}

// cleanErr drops tunnel-core's stack trace prefixes.
func cleanErr(err error) error {
	s := err.Error()
	if i := strings.LastIndex(s, ": "); i > 0 && len(s) > 160 {
		s = s[i+2:]
	}
	return errors.New("Psiphon: " + s)
}

// Stop ends Psiphon.
func (c *Client) Stop() {
	c.mu.Lock()
	cancel, done := c.cancel, c.done
	c.cancel, c.controller = nil, nil
	c.mu.Unlock()
	if cancel != nil {
		cancel()
		select {
		case <-done:
		case <-time.After(10 * time.Second):
			logx.Info("psiphon: slow to stop")
			<-done
		}
	}
	c.mu.Lock()
	c.done = nil
	c.mu.Unlock()
	c.release()
}
