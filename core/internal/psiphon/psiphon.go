// Package psiphon runs psiphon-tunnel-core's console client (built from
// source and shipped beside the core as libpsiphon.so) and dials through
// its local SOCKS5 proxy.
package psiphon

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"sync"
	"sync/atomic"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/logx"
	"github.com/armanlife/arman-vpn-client/core/internal/proc"
	"github.com/armanlife/arman-vpn-client/core/internal/socks"
)

// Binary is the console client as the app ships it.
const Binary = "libpsiphon.so"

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

func path() string {
	if p := proc.Beside(Binary); p != "" {
		return p
	}
	if p, err := exec.LookPath("psiphon-tunnel-core"); err == nil {
		return p
	}
	return ""
}

// Available reports whether Psiphon is in this build.
func Available() bool { return path() != "" }

// Client is one running Psiphon.
type Client struct {
	Dir string

	mu     sync.Mutex
	cmd    *exec.Cmd
	exited chan struct{}
	socks  string
	region atomic.Value // string
}

// Options are the user's Psiphon settings.
type Options struct {
	// Region is an exit country code, or "" for the best.
	Region string `json:"region"`
	// Upstream is a SOCKS5 proxy Psiphon reaches its network through.
	Upstream string `json:"-"`
}

func (c *Client) config(port int, o Options) ([]byte, error) {
	m := map[string]any{
		"PropagationChannelId":               propagationChannel,
		"SponsorId":                          sponsor,
		"ClientPlatform":                     "Android",
		"ClientVersion":                      "1",
		"RemoteServerListURLs":               []any{map[string]any{"URL": base64.StdEncoding.EncodeToString([]byte(serverListURL)), "OnlyAfterAttempts": 0, "SkipVerify": false}},
		"RemoteServerListSignaturePublicKey": serverListKey,
		"DataRootDirectory":                  filepath.Join(c.Dir, "data"),
		"LocalSocksProxyPort":                port,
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
	Type string          `json:"noticeType"`
	Data json.RawMessage `json:"data"`
}

// Start runs Psiphon and waits until a tunnel is up or ctx ends.
func (c *Client) Start(ctx context.Context, o Options) error {
	c.Stop()
	bin := path()
	if bin == "" {
		return errors.New("Psiphon is not in this build")
	}
	if err := os.MkdirAll(filepath.Join(c.Dir, "data"), 0o700); err != nil {
		return err
	}
	ports, err := proc.FreePorts(1)
	if err != nil {
		return err
	}
	cfg, err := c.config(ports[0], o)
	if err != nil {
		return err
	}
	file := filepath.Join(c.Dir, "config.json")
	if err := os.WriteFile(file, cfg, 0o600); err != nil {
		return err
	}
	cmd := proc.Command(bin, "-config", file, "-dataRootDirectory", filepath.Join(c.Dir, "data"))
	errPipe, _ := cmd.StderrPipe()
	cmd.Stdout = nil
	if err := cmd.Start(); err != nil {
		return fmt.Errorf("starting Psiphon: %w", err)
	}
	exited := make(chan struct{})
	up := make(chan struct{}, 1)
	var lastErr atomic.Value
	go func() {
		proc.Lines(errPipe, func(l string) {
			var n notice
			if json.Unmarshal([]byte(l), &n) != nil {
				return
			}
			switch n.Type {
			case "Tunnels":
				var d struct {
					Count int `json:"count"`
				}
				if json.Unmarshal(n.Data, &d) == nil && d.Count > 0 {
					select {
					case up <- struct{}{}:
					default:
					}
				}
			case "ActiveTunnel":
				var d struct {
					Region string `json:"region"`
				}
				if json.Unmarshal(n.Data, &d) == nil {
					c.region.Store(d.Region)
				}
			case "Error":
				var d struct {
					Message string `json:"message"`
				}
				if json.Unmarshal(n.Data, &d) == nil && d.Message != "" {
					lastErr.Store(d.Message)
				}
			}
		})
		_ = cmd.Wait()
		close(exited)
	}()
	c.mu.Lock()
	c.cmd, c.exited = cmd, exited
	c.mu.Unlock()
	fail := func(msg string) error {
		c.Stop()
		if e, _ := lastErr.Load().(string); e != "" {
			if len(e) > 160 {
				e = e[:160]
			}
			msg += ": " + e
		}
		return errors.New(msg)
	}
	select {
	case <-up:
	case <-exited:
		return fail("Psiphon stopped")
	case <-ctx.Done():
		return fail("Psiphon found no server in time")
	}
	c.mu.Lock()
	c.socks = net.JoinHostPort("127.0.0.1", strconv.Itoa(ports[0]))
	c.mu.Unlock()
	r, _ := c.region.Load().(string)
	logx.Info("psiphon: connected region=%s", r)
	return nil
}

// Region is the exit country of the tunnel.
func (c *Client) Region() string {
	r, _ := c.region.Load().(string)
	return r
}

// Running reports a Psiphon that has not exited.
func (c *Client) Running() bool {
	c.mu.Lock()
	ch := c.exited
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

// Dial connects to target through Psiphon.
func (c *Client) Dial(ctx context.Context, target string) (net.Conn, error) {
	c.mu.Lock()
	addr := c.socks
	c.mu.Unlock()
	if addr == "" || !c.Running() {
		return nil, errors.New("Psiphon is not connected")
	}
	return socks.Dial(ctx, addr, target)
}

// Stop ends Psiphon.
func (c *Client) Stop() {
	c.mu.Lock()
	cmd, exited := c.cmd, c.exited
	c.cmd, c.exited, c.socks = nil, nil, ""
	c.mu.Unlock()
	if cmd == nil || cmd.Process == nil {
		return
	}
	_ = cmd.Process.Signal(os.Interrupt)
	select {
	case <-exited:
	case <-time.After(3 * time.Second):
		_ = cmd.Process.Kill()
		<-exited
	}
}
