package mobile

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"strconv"
	"sync/atomic"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/service"
)

// POST /api/mobile/speedtest runs a short speed test through the VPN:
// latency, then a download and an upload against Cloudflare's speed test
// endpoints, each capped in bytes and time so it stays light on a slow
// phone and a metered line. The app is left out of its own VPN, so the
// test runs here, where connections go through the tunnel (dialShared).
// Without a connected VPN it is an error: the point is the tunnel's speed.
var (
	speedDownURL = "https://speed.cloudflare.com/__down?bytes="
	speedUpURL   = "https://speed.cloudflare.com/__up"
	speedDial    = func(ctx context.Context, addr string) (net.Conn, error) {
		return dialShared(ctx, addr, "speedtest")
	}
	speedTransport = func() *http.Transport { return http.DefaultTransport.(*http.Transport).Clone() }
)

const (
	speedDownBytes = 25 << 20
	speedUpBytes   = 8 << 20
	speedDownTime  = 10 * time.Second
	speedUpTime    = 8 * time.Second
	speedPings     = 3
)

// SpeedResult is what the app shows.
type SpeedResult struct {
	OK       bool    `json:"ok"`
	Error    string  `json:"error,omitempty"`
	PingMS   int64   `json:"ping_ms"`
	DownMbps float64 `json:"down_mbps"`
	UpMbps   float64 `json:"up_mbps"`
	DownMB   float64 `json:"down_mb"`
	UpMB     float64 `json:"up_mb"`
}

var speedRunning atomic.Bool

func speedClient() *http.Client {
	tr := speedTransport()
	tr.Proxy = nil
	tr.DialContext = func(ctx context.Context, _, addr string) (net.Conn, error) { return speedDial(ctx, addr) }
	tr.ResponseHeaderTimeout = 15 * time.Second
	tr.DisableCompression = true
	return &http.Client{Transport: tr}
}

func mbps(bytes int64, d time.Duration) float64 {
	if d <= 0 {
		return 0
	}
	v := float64(bytes) * 8 / d.Seconds() / 1e6
	return float64(int64(v*10+0.5)) / 10
}

// speedPing is the best of a few small requests (time to the first byte),
// on one kept connection after the first.
func speedPing(ctx context.Context, c *http.Client) (int64, error) {
	best := int64(-1)
	var last error
	for i := 0; i <= speedPings; i++ {
		start := time.Now()
		req, _ := http.NewRequestWithContext(ctx, "GET", speedDownURL+"0", nil)
		res, err := c.Do(req)
		if err != nil {
			last = err
			continue
		}
		_, _ = io.Copy(io.Discard, res.Body)
		res.Body.Close()
		ms := time.Since(start).Milliseconds()
		// The first one also opens the connection (TLS through the tunnel).
		if i > 0 && (best < 0 || ms < best) {
			best = ms
		}
	}
	if best < 0 {
		if last == nil {
			last = errors.New("no answer")
		}
		return 0, last
	}
	return max(best, 1), nil
}

func speedDown(ctx context.Context, c *http.Client) (int64, time.Duration, error) {
	ctx, cancel := context.WithTimeout(ctx, speedDownTime)
	defer cancel()
	req, _ := http.NewRequestWithContext(ctx, "GET", speedDownURL+strconv.Itoa(speedDownBytes), nil)
	start := time.Now()
	res, err := c.Do(req)
	if err != nil {
		return 0, 0, err
	}
	defer res.Body.Close()
	if res.StatusCode != http.StatusOK {
		return 0, 0, fmt.Errorf("download: HTTP %d", res.StatusCode)
	}
	n, err := io.Copy(io.Discard, res.Body)
	d := time.Since(start)
	// Running out of time is the end of the sample, not a failure.
	if err != nil && n == 0 {
		return 0, 0, err
	}
	return n, d, nil
}

// countingZeros is an upload body of n zero bytes that counts what was read.
type countingZeros struct {
	left int64
	read *atomic.Int64
}

func (z *countingZeros) Read(p []byte) (int, error) {
	if z.left <= 0 {
		return 0, io.EOF
	}
	if int64(len(p)) > z.left {
		p = p[:z.left]
	}
	clear(p)
	z.left -= int64(len(p))
	z.read.Add(int64(len(p)))
	return len(p), nil
}

func speedUp(ctx context.Context, c *http.Client) (int64, time.Duration, error) {
	ctx, cancel := context.WithTimeout(ctx, speedUpTime)
	defer cancel()
	var sent atomic.Int64
	req, _ := http.NewRequestWithContext(ctx, "POST", speedUpURL, &countingZeros{left: speedUpBytes, read: &sent})
	req.ContentLength = speedUpBytes
	req.Header.Set("Content-Type", "application/octet-stream")
	start := time.Now()
	res, err := c.Do(req)
	d := time.Since(start)
	if res != nil {
		_, _ = io.Copy(io.Discard, res.Body)
		res.Body.Close()
	}
	n := sent.Load()
	if err != nil && (n < 256<<10 || !errors.Is(ctx.Err(), context.DeadlineExceeded)) {
		return 0, 0, err
	}
	return n, d, nil
}

// SpeedTest runs the whole test.
func SpeedTest(ctx context.Context) SpeedResult {
	if currentVPN() == nil {
		return SpeedResult{Error: errNoVPN.Error()}
	}
	return speedTest(ctx)
}

func speedTest(ctx context.Context) SpeedResult {
	if !speedRunning.CompareAndSwap(false, true) {
		return SpeedResult{Error: "a speed test is already running"}
	}
	defer speedRunning.Store(false)
	c := speedClient()
	defer c.CloseIdleConnections()
	ping, err := speedPing(ctx, c)
	if err != nil {
		return SpeedResult{Error: "latency: " + oneLine(err.Error(), 160)}
	}
	r := SpeedResult{OK: true, PingMS: ping}
	dn, dd, err := speedDown(ctx, c)
	if err != nil {
		return SpeedResult{PingMS: ping, Error: "download: " + oneLine(err.Error(), 160)}
	}
	r.DownMbps, r.DownMB = mbps(dn, dd), float64(dn*10/(1<<20))/10
	un, ud, err := speedUp(ctx, c)
	if err != nil {
		r.OK = false
		r.Error = "upload: " + oneLine(err.Error(), 160)
		return r
	}
	r.UpMbps, r.UpMB = mbps(un, ud), float64(un*10/(1<<20))/10
	return r
}

func handleSpeedTest(w http.ResponseWriter, r *http.Request) {
	ctx, cancel := context.WithTimeout(r.Context(), 60*time.Second)
	defer cancel()
	service.WriteJSON(w, http.StatusOK, SpeedTest(ctx))
}
