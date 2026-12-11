package masque

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"sync"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/ipstack"
	"github.com/armanlife/arman-vpn-client/core/internal/logx"
)

// Engine keeps the MASQUE identity and one tunnel.
type Engine struct {
	// Dir holds the identity.
	Dir string
	// Small keeps buffers small (32-bit phones).
	Small bool
	// Dial is used for the WARP API; nil uses the system's.
	Dial func(ctx context.Context, network, addr string) (net.Conn, error)
	// DialTCP, when set, carries the HTTP/2 connection through another hop
	// (a chain); gateways are then not scanned.
	DialTCP DialTCPFunc

	mu      sync.Mutex
	id      *Identity
	tun     *Tunnel
	results []Result
	scanned time.Time
	opts    Options
	lastErr string
}

// Status is what the app shows of MASQUE.
type Status struct {
	Available   bool     `json:"available"`
	Registered  bool     `json:"registered"`
	Connected   bool     `json:"connected"`
	Endpoint    string   `json:"endpoint,omitempty"`
	Transport   string   `json:"transport,omitempty"`
	SNI         string   `json:"sni,omitempty"`
	Plus        bool     `json:"plus"`
	Error       string   `json:"error,omitempty"`
	Options     Options  `json:"options"`
	SNIs        []string `json:"snis"`
	Endpoints   []Result `json:"endpoints,omitempty"`
	ScannedAt   string   `json:"scanned_at,omitempty"`
	AccountType string   `json:"account_type,omitempty"`
}

const (
	quickTimeout = 10 * time.Second
	probeTimeout = 9 * time.Second
	scanSize     = 16
	scanParallel = 4
)

// SetOptions keeps the user's settings for the next connect.
func (e *Engine) SetOptions(o Options) error {
	o, err := o.Normalize()
	if err != nil {
		return err
	}
	e.mu.Lock()
	e.opts = o
	e.mu.Unlock()
	return nil
}

// Options are the settings in use.
func (e *Engine) Options() Options {
	e.mu.Lock()
	defer e.mu.Unlock()
	o, _ := e.opts.Normalize()
	return o
}

func (e *Engine) identity(ctx context.Context) (*Identity, error) {
	e.mu.Lock()
	id := e.id
	e.mu.Unlock()
	if id != nil {
		return id, nil
	}
	id, err := LoadIdentity(e.Dir)
	if err != nil {
		id, err = NewClient(e.Dial).Register(ctx)
		if err != nil {
			return nil, err
		}
		if err := id.Save(e.Dir); err != nil {
			return nil, err
		}
		logx.Info("MASQUE: registered a new device type=%s", id.AccountType)
	}
	e.mu.Lock()
	e.id = id
	e.mu.Unlock()
	return id, nil
}

// open connects one gateway the attempt's way and checks real traffic.
func (e *Engine) open(ctx context.Context, id *Identity, ep netip.AddrPort, a Attempt) (*Tunnel, time.Duration, error) {
	t, err := Open(ctx, id, ep, a, e.Small, e.DialTCP)
	if err != nil {
		return nil, 0, err
	}
	d, err := Check(ctx, t.DialTCP)
	if err != nil {
		t.Close()
		return nil, 0, fmt.Errorf("MASQUE: the tunnel opened but carried nothing: %w", err)
	}
	return t, d, nil
}

// Connect opens the tunnel with the saved options' attempts.
func (e *Engine) Connect(ctx context.Context) error {
	return e.ConnectWith(ctx, Attempts(e.Options()))
}

// ConnectWith tries the attempts in order. For each one the gateway that
// worked last and the default gateways go first; when they fail, a scan
// of the ranges picks one.
func (e *Engine) ConnectWith(ctx context.Context, attempts []Attempt) error {
	return e.ConnectEach(ctx, attempts, 0)
}

// ConnectEach is ConnectWith with at most per for each attempt (0: no
// limit), so that a slow first way cannot use up the time of the others.
func (e *Engine) ConnectEach(ctx context.Context, attempts []Attempt, per time.Duration) error {
	if !ipstack.Available {
		return ipstack.ErrNoStack
	}
	id, err := e.identity(ctx)
	if err != nil {
		e.setErr(err)
		return err
	}
	opts := e.Options()
	// What worked last goes first when it is among the attempts.
	if id.LastAttempt != nil {
		for i, a := range attempts {
			if a == *id.LastAttempt && i > 0 {
				attempts = append([]Attempt{a}, append(attempts[:i:i], attempts[i+1:]...)...)
				break
			}
		}
	}
	var lastErr error
	for _, a := range attempts {
		if ctx.Err() != nil {
			break
		}
		if per > 0 {
			actx, cancel := context.WithTimeout(ctx, per)
			ok, err := e.try(actx, id, opts, a)
			cancel()
			if ok {
				return nil
			}
			if err != nil {
				lastErr = err
			}
			continue
		}
		ok, err := e.try(ctx, id, opts, a)
		if ok {
			return nil
		}
		if err != nil {
			lastErr = err
		}
	}
	if lastErr == nil {
		lastErr = errors.New("MASQUE: no gateway answered; the network may block it")
	}
	e.setErr(lastErr)
	return lastErr
}

// try connects one attempt: the known gateways first, then a scan.
func (e *Engine) try(ctx context.Context, id *Identity, opts Options, a Attempt) (bool, error) {
	var lastErr error
	var first []string
	if opts.Endpoint != "" {
		first = []string{opts.Endpoint}
	} else {
		if id.LastAttempt != nil && *id.LastAttempt == a {
			first = append(first, id.LastEndpoint)
		}
		if a.IPv6 && id.EndpointV6 != "" {
			first = append(first, net.JoinHostPort(id.EndpointV6, "443"))
		} else if !a.IPv6 && id.EndpointV4 != "" && !a.HTTP2 {
			first = append(first, net.JoinHostPort(id.EndpointV4, "443"))
		}
	}
	quick := Candidates(a, 2, nil, first...)
	if opts.Endpoint != "" {
		quick = quick[:min(1, len(quick))]
	}
	for _, ep := range quick {
		qctx, cancel := context.WithTimeout(ctx, quickTimeout)
		t, _, err := e.open(qctx, id, ep, a)
		cancel()
		if err == nil {
			e.use(id, t)
			return true, nil
		}
		lastErr = fmt.Errorf("%s %s: %w", a, ep, err)
		logx.Info("MASQUE: try failed attempt=%s endpoint=%s err=%s", a, ep, logx.Err(err))
	}
	if opts.Endpoint != "" || e.DialTCP != nil {
		return false, lastErr
	}
	cands := Candidates(a, scanSize, nil, first...)
	if len(cands) > len(quick) {
		cands = cands[len(quick):]
	}
	res := e.scan(ctx, id, a, cands, 1)
	if best := Best(res); best != "" {
		ep := netip.MustParseAddrPort(best)
		qctx, cancel := context.WithTimeout(ctx, quickTimeout)
		t, _, err := e.open(qctx, id, ep, a)
		cancel()
		if err == nil {
			e.use(id, t)
			return true, nil
		}
		lastErr = fmt.Errorf("%s %s: %w", a, ep, err)
	} else if len(res) > 0 && res[0].Error != "" {
		lastErr = fmt.Errorf("%s: %s", a, res[0].Error)
	}
	return false, lastErr
}

func (e *Engine) use(id *Identity, t *Tunnel) {
	a := t.Attempt()
	e.mu.Lock()
	old := e.tun
	e.tun, e.lastErr = t, ""
	if id.LastEndpoint != t.Endpoint().String() || id.LastAttempt == nil || *id.LastAttempt != a {
		id.LastEndpoint, id.LastAttempt = t.Endpoint().String(), &a
		_ = id.Save(e.Dir)
	}
	e.mu.Unlock()
	if old != nil && old != t {
		old.Close()
	}
	logx.Info("MASQUE: connected attempt=%s endpoint=%s", a, t.Endpoint())
}

func (e *Engine) scan(ctx context.Context, id *Identity, a Attempt, cands []netip.AddrPort, stopAfter int) []Result {
	res := Scan(ctx, a, cands, scanParallel, probeTimeout, stopAfter, func(ctx context.Context, ep netip.AddrPort) (time.Duration, error) {
		t, d, err := e.open(ctx, id, ep, a)
		if err != nil {
			return 0, err
		}
		t.Close()
		return d, nil
	})
	ok := 0
	for _, r := range res {
		if r.PingMS > 0 {
			ok++
		}
	}
	logx.Info("MASQUE: scanned attempt=%s endpoints=%d working=%d", a, len(res), ok)
	return res
}

// Scan tests gateways the first way the options allow and keeps the
// result for the app.
func (e *Engine) Scan(ctx context.Context) ([]Result, error) {
	id, err := e.identity(ctx)
	if err != nil {
		return nil, err
	}
	attempts := Attempts(e.Options())
	if len(attempts) == 0 {
		return nil, errors.New("MASQUE: nothing to scan")
	}
	a := attempts[0]
	res := e.scan(ctx, id, a, Candidates(a, scanSize+8, nil, id.LastEndpoint), 0)
	e.mu.Lock()
	e.results, e.scanned = res, time.Now()
	e.mu.Unlock()
	return res, nil
}

func (e *Engine) setErr(err error) {
	e.mu.Lock()
	e.lastErr = err.Error()
	e.mu.Unlock()
	logx.Warn("MASQUE: %s", err)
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

// SetLicense applies a WARP+ license key to the MASQUE device.
func (e *Engine) SetLicense(ctx context.Context, key string) error {
	id, err := e.identity(ctx)
	if err != nil {
		return err
	}
	if key == "" || key == id.License {
		return nil
	}
	if err := NewClient(e.Dial).SetLicense(ctx, id, key); err != nil {
		return err
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	return id.Save(e.Dir)
}

// Status reports the engine's state.
func (e *Engine) Status() Status {
	o := e.Options()
	e.mu.Lock()
	defer e.mu.Unlock()
	s := Status{Available: ipstack.Available, Error: e.lastErr, Options: o, SNIs: AltSNIs, Endpoints: e.results}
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
		s.Connected = e.tun.Up()
		s.Endpoint = e.tun.Endpoint().String()
		a := e.tun.Attempt()
		s.Transport, s.SNI = "h3", a.SNI
		if a.HTTP2 {
			s.Transport = "h2"
		}
		if !s.Connected && s.Error == "" {
			s.Error = e.tun.LastError()
		}
	}
	return s
}
