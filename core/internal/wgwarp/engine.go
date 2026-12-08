package wgwarp

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"sync"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/logx"
)

// Engine keeps the device's identity and one tunnel to the fastest WARP
// endpoint it found.
type Engine struct {
	// Dir holds the identity.
	Dir string
	// Small keeps the tunnel's buffers small (32-bit phones).
	Small bool
	// Dial is used for the WARP API; nil uses the system's.
	Dial func(ctx context.Context, network, addr string) (net.Conn, error)

	mu      sync.Mutex
	id      *Identity
	tun     *Tunnel
	results []Result
	scanned time.Time
	fixed   string
	lastErr string
}

// Status is what the app shows of WARP.
type Status struct {
	Available   bool     `json:"available"`
	Registered  bool     `json:"registered"`
	Connected   bool     `json:"connected"`
	Endpoint    string   `json:"endpoint,omitempty"`
	PingMS      int64    `json:"ping_ms,omitempty"`
	Plus        bool     `json:"plus"`
	AccountType string   `json:"account_type,omitempty"`
	Fixed       string   `json:"fixed_endpoint,omitempty"`
	Error       string   `json:"error,omitempty"`
	Endpoints   []Result `json:"endpoints,omitempty"`
	ScannedAt   string   `json:"scanned_at,omitempty"`
}

// scanSize is how many endpoints a scan tries, and scanParallel how many
// at once.
const (
	scanSize     = 40
	scanParallel = 10
	upTimeout    = 8 * time.Second
	// rescanAfter: an older scan is repeated before connecting.
	rescanAfter = 30 * time.Minute
)

func (e *Engine) client() *Client { return NewClient(e.Dial) }

// identity loads or registers the device's identity.
func (e *Engine) identity(ctx context.Context) (*Identity, error) {
	e.mu.Lock()
	id := e.id
	e.mu.Unlock()
	if id != nil {
		return id, nil
	}
	id, err := LoadIdentity(e.Dir)
	if err != nil {
		id, err = e.client().Register(ctx)
		if err != nil {
			return nil, err
		}
		if err := id.Save(e.Dir); err != nil {
			return nil, err
		}
		logx.Info("WARP: registered a new device type=%s", id.AccountType)
	}
	e.mu.Lock()
	e.id = id
	e.mu.Unlock()
	return id, nil
}

// Scan pings a fresh set of endpoints and keeps the result.
func (e *Engine) Scan(ctx context.Context) ([]Result, error) {
	id, err := e.identity(ctx)
	if err != nil {
		return nil, err
	}
	e.mu.Lock()
	first := []string{e.fixed, id.Endpoint}
	e.mu.Unlock()
	res := Scan(ctx, id, Candidates(scanSize, first...), scanParallel)
	e.mu.Lock()
	e.results, e.scanned = res, time.Now()
	e.mu.Unlock()
	ok := 0
	for _, r := range res {
		if r.PingMS > 0 {
			ok++
		}
	}
	logx.Info("WARP: scanned endpoints=%d answered=%d", len(res), ok)
	return res, nil
}

// Use fixes the endpoint to connect to; "" goes back to the fastest.
func (e *Engine) Use(endpoint string) error {
	if endpoint != "" {
		if _, err := netip.ParseAddrPort(endpoint); err != nil {
			return errors.New("WARP: the endpoint must be address:port")
		}
	}
	e.mu.Lock()
	e.fixed = endpoint
	e.mu.Unlock()
	return nil
}

// Connect opens the tunnel: the fixed endpoint, or the fastest ones of a
// scan in turn until one completes a handshake.
func (e *Engine) Connect(ctx context.Context) error {
	id, err := e.identity(ctx)
	if err != nil {
		e.setErr(err)
		return err
	}
	e.mu.Lock()
	fixed, results, scanned := e.fixed, e.results, e.scanned
	e.mu.Unlock()
	var order []string
	if fixed != "" {
		order = append(order, fixed)
	} else {
		if time.Since(scanned) > rescanAfter || !anyAnswered(results) {
			if results, err = e.Scan(ctx); err != nil {
				e.setErr(err)
				return err
			}
		}
		for _, r := range results {
			if r.PingMS > 0 {
				order = append(order, r.Endpoint)
			}
		}
		if len(order) > 5 {
			order = order[:5]
		}
	}
	if len(order) == 0 {
		err := errors.New("WARP: no endpoint answered; the network may block WARP")
		e.setErr(err)
		return err
	}
	var lastErr error
	for _, s := range order {
		ep, err := netip.ParseAddrPort(s)
		if err != nil {
			continue
		}
		t, err := Open(id, ep, e.Small)
		if err != nil {
			lastErr = err
			continue
		}
		wait, cancel := context.WithTimeout(ctx, upTimeout)
		err = t.WaitUp(wait)
		cancel()
		if err != nil {
			t.Close()
			lastErr = fmt.Errorf("%s: %w", s, err)
			continue
		}
		e.mu.Lock()
		old := e.tun
		e.tun, e.lastErr = t, ""
		if id.Endpoint != s {
			id.Endpoint = s
			_ = id.Save(e.Dir)
		}
		e.mu.Unlock()
		if old != nil {
			old.Close()
		}
		logx.Info("WARP: connected endpoint=%s", s)
		return nil
	}
	e.setErr(lastErr)
	return lastErr
}

func anyAnswered(r []Result) bool {
	for _, x := range r {
		if x.PingMS > 0 {
			return true
		}
	}
	return false
}

func (e *Engine) setErr(err error) {
	if err == nil {
		return
	}
	e.mu.Lock()
	e.lastErr = err.Error()
	e.mu.Unlock()
	logx.Warn("WARP: %s", err)
}

// Healthy reports a tunnel whose last handshake is recent: WireGuard
// shakes hands every two minutes while packets flow, and keepalives keep
// them flowing.
func (e *Engine) Healthy() bool {
	e.mu.Lock()
	t := e.tun
	e.mu.Unlock()
	if t == nil {
		return false
	}
	last := t.LastHandshake()
	return !last.IsZero() && time.Since(last) < 3*time.Minute+30*time.Second
}

// Tunnel is the open tunnel, or nil.
func (e *Engine) Tunnel() *Tunnel {
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.tun
}

// Close ends the tunnel; the identity stays.
func (e *Engine) Close() {
	e.mu.Lock()
	t := e.tun
	e.tun = nil
	e.mu.Unlock()
	if t != nil {
		t.Close()
	}
}

// SetLicense applies a WARP+ license key to the device ("" keeps free).
func (e *Engine) SetLicense(ctx context.Context, key string) error {
	id, err := e.identity(ctx)
	if err != nil {
		return err
	}
	if key == "" {
		return nil
	}
	if err := e.client().SetLicense(ctx, id, key); err != nil {
		return err
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	return id.Save(e.Dir)
}

// Status reports the engine's state.
func (e *Engine) Status() Status {
	e.mu.Lock()
	defer e.mu.Unlock()
	s := Status{Available: Available, Fixed: e.fixed, Error: e.lastErr, Endpoints: e.results}
	if !e.scanned.IsZero() {
		s.ScannedAt = e.scanned.UTC().Format(time.RFC3339)
	}
	if e.id == nil {
		if id, err := LoadIdentity(e.Dir); err == nil {
			e.id = id
		}
	}
	if e.id != nil {
		s.Registered, s.Plus, s.AccountType = true, e.id.Plus(), e.id.AccountType
	}
	if e.tun != nil {
		s.Connected = !e.tun.LastHandshake().IsZero()
		s.Endpoint = e.tun.Endpoint().String()
		for _, r := range e.results {
			if r.Endpoint == s.Endpoint {
				s.PingMS = r.PingMS
			}
		}
	}
	return s
}

// ConnectOver opens the tunnel inside another one (WARP inside MASQUE):
// its handshakes travel through dial's flows, so the outer network never
// sees WireGuard. Endpoints are not scanned there; the fixed one, the one
// that worked last and a few others are tried in turn.
func (e *Engine) ConnectOver(ctx context.Context, dial DialUDPFunc) error {
	id, err := e.identity(ctx)
	if err != nil {
		e.setErr(err)
		return err
	}
	e.mu.Lock()
	fixed := e.fixed
	e.mu.Unlock()
	var lastErr error
	for _, ep := range Candidates(4, fixed, id.Endpoint) {
		if ctx.Err() != nil {
			break
		}
		t, err := OpenOver(id, ep, e.Small, dial)
		if err != nil {
			lastErr = err
			continue
		}
		wait, cancel := context.WithTimeout(ctx, upTimeout)
		err = t.WaitUp(wait)
		cancel()
		if err != nil {
			t.Close()
			lastErr = fmt.Errorf("%s: %w", ep, err)
			continue
		}
		e.mu.Lock()
		old := e.tun
		e.tun, e.lastErr = t, ""
		e.mu.Unlock()
		if old != nil {
			old.Close()
		}
		logx.Info("WARP: connected inside MASQUE endpoint=%s", ep)
		return nil
	}
	if lastErr == nil {
		lastErr = errors.New("WARP: no endpoint answered inside MASQUE")
	}
	e.setErr(lastErr)
	return lastErr
}
