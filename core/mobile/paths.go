package mobile

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/http"
	"net/netip"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/awg"
	"github.com/armanlife/arman-vpn-client/core/internal/dnstt"
	"github.com/armanlife/arman-vpn-client/core/internal/logx"
	"github.com/armanlife/arman-vpn-client/core/internal/masque"
	"github.com/armanlife/arman-vpn-client/core/internal/netstack"
	"github.com/armanlife/arman-vpn-client/core/internal/psiphon"
	"github.com/armanlife/arman-vpn-client/core/internal/socks"
	"github.com/armanlife/arman-vpn-client/core/internal/sshtun"
	"github.com/armanlife/arman-vpn-client/core/internal/tor"
	"github.com/armanlife/arman-vpn-client/core/internal/tun"
	"github.com/armanlife/arman-vpn-client/core/internal/xray"
)

// Modes whose flows go as TCP streams to host:port (names resolved at the
// far end): Tor, Xray, Psiphon, dnstt and SSH. DNS is answered with fake
// addresses as in Firefox mode; UDP other than DNS is refused, so apps
// fall back to TCP.
const (
	ModeTor     = "tor"
	ModeXray    = "xray"
	ModePsiphon = "psiphon"
	ModeDnstt   = "dnstt"
	ModeSSH     = "ssh"
	ModeAwg     = "awg"
	// ModeDirect has no server: Xray sends each connection straight out
	// with its TLS ClientHello fragmented and names resolved over HTTPS
	// (xray.DirectConfig; t.me/patt_channel_x/226). The phone keeps its
	// own address; sites blocked by address or sanctions stay closed.
	ModeDirect = "direct"
)

func streamMode(m string) bool {
	switch m {
	case ModeTor, ModeXray, ModePsiphon, ModeDnstt, ModeSSH, ModeDirect, ModeAwg, ModeChain:
		return true
	}
	return false
}

// streamPath is the connected path of a stream mode.
type streamPath interface {
	Dial(ctx context.Context, target string) (net.Conn, error)
	Close()
	// Via names the path for the app (transport, config, region).
	Via() string
}

// torReq are the Tor settings the app sends.
type torReq struct {
	tor.Options
	// OverMasque runs Tor through a MASQUE tunnel.
	OverMasque bool `json:"over_masque"`
}

// xrayReq are the Xray configs the app sends: links or outbound JSON.
type xrayReq struct {
	Configs []string `json:"configs"`
	// Pick is the one config to use; empty tests them and takes the best.
	Pick string `json:"pick"`
	// Fragment fragments the TLS ClientHello of every config that sets no
	// masks of its own (xray.ApplyFragment), with this variant ("a", "b");
	// empty leaves the configs as they are.
	Fragment string `json:"fragment,omitempty"`
}

// directReq are Direct mode's settings.
type directReq struct {
	// Variant is the fragment variant, "a" (default) or "b".
	Variant string `json:"variant"`
}

// Time each step may take, in its own mode and in Auto.
const (
	torTime          = 240 * time.Second
	torStepTime      = 120 * time.Second
	xrayTime         = 60 * time.Second
	psiphonTime      = 120 * time.Second
	dnsttTime        = 45 * time.Second
	directTime       = 30 * time.Second
	sshTime          = 40 * time.Second
	awgTime          = 30 * time.Second
	autoXrayTime     = 45 * time.Second
	autoPsiphonTime  = 75 * time.Second
	autoTorMasque    = 90 * time.Second
	autoTorTime      = 150 * time.Second
	autoDnsttTime    = 30 * time.Second
	autoSSHTime      = 30 * time.Second
	xrayTestEach     = 8 * time.Second
	xrayTestMax      = 24
	autoMasqueBudget = 18 * time.Second
)

// torPath is Tor, maybe through MASQUE.
type torPath struct {
	c        *tor.Client
	upstream *socks.Server
}

func (p *torPath) Dial(ctx context.Context, t string) (net.Conn, error) { return p.c.Dial(ctx, t) }
func (p *torPath) Close() {
	p.c.Stop()
	if p.upstream != nil {
		p.upstream.Close()
	}
}
func (p *torPath) Via() string {
	_, _, t := p.c.Progress()
	if p.upstream != nil {
		return "masque"
	}
	return t
}

type xrayPath struct {
	in   *xray.Instance
	name string
}

func (p *xrayPath) Dial(ctx context.Context, t string) (net.Conn, error) { return p.in.Dial(ctx, 0, t) }
func (p *xrayPath) Close()                                               { p.in.Stop() }
func (p *xrayPath) Via() string                                          { return p.name }

type psiphonPath struct{ c *psiphon.Client }

func (p *psiphonPath) Dial(ctx context.Context, t string) (net.Conn, error) { return p.c.Dial(ctx, t) }
func (p *psiphonPath) Close()                                               { p.c.Stop() }
func (p *psiphonPath) Via() string                                          { return p.c.Region() }

type dnsttPath struct {
	c      *dnstt.Client
	domain string
}

func (p *dnsttPath) Dial(ctx context.Context, t string) (net.Conn, error) { return p.c.Dial(ctx, t) }
func (p *dnsttPath) Close()                                               { p.c.Close() }
func (p *dnsttPath) Via() string                                          { return p.domain }

type sshPath struct {
	c    *sshtun.Client
	host string
}

func (p *sshPath) Dial(ctx context.Context, t string) (net.Conn, error) { return p.c.Dial(ctx, t) }
func (p *sshPath) Close()                                               { p.c.Close() }
func (p *sshPath) Via() string                                          { return p.host }

// check fetches the probe page through a new path.
func checkPath(ctx context.Context, p streamPath) error {
	cctx, cancel := context.WithTimeout(ctx, 20*time.Second)
	defer cancel()
	_, err := xray.Probe(cctx, p.Dial)
	return err
}

// fetchedBridges are the bridge lines last fetched from Tor's distribution.
func fetchedBridges() []string {
	b, err := os.ReadFile(filepath.Join(runDir, "tor", "fetched.txt"))
	if err != nil {
		return nil
	}
	var out []string
	for _, l := range strings.Split(string(b), "\n") {
		if l = strings.TrimSpace(l); l != "" {
			out = append(out, l)
		}
	}
	return out
}

// openTor connects Tor with o: each transport of its plan in turn, or
// through MASQUE.
func (s *vpnSession) openTor(ctx context.Context, o torReq) (streamPath, error) {
	if !tor.Available() {
		return nil, errors.New("Tor is not in this build")
	}
	c := &tor.Client{Dir: filepath.Join(runDir, "tor")}
	if o.OverMasque {
		e := masqueFor(runDir)
		if e.Tunnel() == nil {
			mctx, cancel := context.WithTimeout(ctx, 40*time.Second)
			h2, h3 := masque.AutoAttempts(e.Options().SNI)
			err := e.ConnectEach(mctx, append(h2, h3...), 12*time.Second)
			cancel()
			if err != nil {
				return nil, fmt.Errorf("MASQUE for Tor: %w", err)
			}
		}
		s.masque = e
		// The upstream asks for a random login: a loopback port is open to
		// every app on the phone.
		ln, err := socks.Serve(func(ctx context.Context, target string) (net.Conn, error) {
			return dialMasque(ctx, e, target)
		})
		if err != nil {
			return nil, err
		}
		if err := c.Start(ctx, tor.Config{Upstream: ln.Addr(), UpstreamUser: ln.User, UpstreamPass: ln.Pass, Stall: 60 * time.Second}); err != nil {
			ln.Close()
			e.Close()
			s.masque = nil
			return nil, fmt.Errorf("Tor over MASQUE: %w", err)
		}
		return &torPath{c: c, upstream: ln}, nil
	}
	plan := tor.Plan(o.Options, fetchedBridges())
	if len(plan) == 0 {
		return nil, errors.New("Tor: no bridges")
	}
	var errs []string
	for i, bs := range plan {
		if ctx.Err() != nil {
			break
		}
		// Each transport gets a fair share of what is left.
		left := time.Until(deadlineOr(ctx, time.Now().Add(torTime)))
		sctx, cancel := context.WithTimeout(ctx, left/time.Duration(len(plan)-i))
		err := c.Start(sctx, tor.Config{Bridges: bs, Stall: 50 * time.Second})
		cancel()
		if err == nil {
			return &torPath{c: c}, nil
		}
		errs = append(errs, bs[0].Transport+": "+err.Error())
		logx.Info("tor: %s failed err=%s", bs[0].Transport, logx.Err(err))
	}
	if len(errs) == 0 {
		return nil, ctx.Err()
	}
	return nil, errors.New("Tor: " + strings.Join(errs, "; "))
}

func deadlineOr(ctx context.Context, d time.Time) time.Time {
	if dl, ok := ctx.Deadline(); ok {
		return dl
	}
	return d
}

// dialMasque connects to host:port through the MASQUE tunnel.
func dialMasque(ctx context.Context, e *masque.Engine, target string) (net.Conn, error) {
	t := e.Tunnel()
	if t == nil {
		return nil, errTunnelDown
	}
	ap, err := netip.ParseAddrPort(target)
	if err != nil {
		return nil, fmt.Errorf("MASQUE upstream needs an address, got %s", target)
	}
	return t.DialTCP(ctx, ap)
}

// xrayConfigs reads the app's configs, the picked one alone when set.
func xrayConfigs(r xrayReq) []xray.Config {
	out := xrayConfigsAsIs(r)
	if r.Fragment != "" {
		v := xray.ParseFragmentVariant(r.Fragment)
		for i := range out {
			xray.ApplyFragment(&out[i], v)
		}
	}
	return out
}

func xrayConfigsAsIs(r xrayReq) []xray.Config {
	if r.Pick != "" {
		if c, err := xray.Parse(r.Pick); err == nil {
			return []xray.Config{c}
		}
	}
	var out []xray.Config
	seen := map[string]bool{}
	for _, l := range r.Configs {
		if seen[l] {
			continue
		}
		seen[l] = true
		if c, err := xray.Parse(l); err == nil {
			out = append(out, c)
		}
	}
	return out
}

func xrayDir() string { return filepath.Join(runDir, "xray") }

func openXray(ctx context.Context, r xrayReq) (streamPath, error) {
	return openXrayWith(ctx, r, xray.RunOptions{})
}

func openXrayWith(ctx context.Context, r xrayReq, opt xray.RunOptions) (streamPath, error) {
	if !xray.Available() {
		return nil, errors.New("Xray is not in this build")
	}
	cs := xrayConfigs(r)
	if len(cs) == 0 {
		return nil, errors.New("Xray: no usable config; add one or a subscription")
	}
	if len(cs) > 1 {
		if len(cs) > xrayTestMax {
			cs = cs[:xrayTestMax]
		}
		res, err := xray.TestWith(ctx, xrayDir(), cs, xrayTestEach, opt)
		if err != nil {
			return nil, err
		}
		var best []xray.Config
		for _, t := range res {
			if t.MS > 0 && len(best) < 1 {
				best = append(best, cs[t.Index])
			}
		}
		if len(best) == 0 {
			return nil, fmt.Errorf("Xray: none of %d configs carried traffic", len(cs))
		}
		cs = best
	}
	in, err := xray.StartWith(ctx, xrayDir(), cs[:1], opt)
	if err != nil {
		return nil, err
	}
	p := &xrayPath{in: in, name: cs[0].Name}
	if err := checkPath(ctx, p); err != nil {
		p.Close()
		return nil, fmt.Errorf("Xray %s: %w", cs[0].Name, err)
	}
	return p, nil
}

// openDirect runs Direct mode and checks it reaches the probe page.
func openDirect(ctx context.Context, r directReq) (streamPath, error) {
	if !xray.Available() {
		return nil, errors.New("Xray is not in this build")
	}
	v := xray.ParseFragmentVariant(r.Variant)
	in, err := xray.StartWith(ctx, xrayDir(), []xray.Config{xray.DirectConfig(v)}, xray.RunOptions{Direct: v})
	if err != nil {
		return nil, err
	}
	p := &xrayPath{in: in, name: "direct-" + string(v)}
	if err := checkPath(ctx, p); err != nil {
		p.Close()
		return nil, fmt.Errorf("Direct: %w", err)
	}
	return p, nil
}

func openPsiphon(ctx context.Context, o psiphon.Options) (streamPath, error) {
	if !psiphon.Available() {
		return nil, errors.New("Psiphon is not in this build")
	}
	c := &psiphon.Client{Dir: filepath.Join(runDir, "psiphon")}
	if err := c.Start(ctx, o); err != nil {
		return nil, err
	}
	return &psiphonPath{c: c}, nil
}

// openDnstt tries each of the resolver plans in turn (dnstt.Options.Plans),
// giving each a fair share of the time left, and keeps the first that
// carries a test stream.
func openDnstt(ctx context.Context, o dnstt.Options) (streamPath, error) {
	plans := o.Plans()
	if len(plans) == 0 {
		return nil, errors.New("dnstt after another mode needs a DoH (https://) or DoT (tls://) resolver")
	}
	var firstErr error
	for i, p := range plans {
		share := dnsttTime / time.Duration(len(plans))
		if dl, ok := ctx.Deadline(); ok {
			left := time.Until(dl)
			if left < 3*time.Second {
				break
			}
			share = left / time.Duration(len(plans)-i)
		}
		if share < dnsttTryMin {
			share = dnsttTryMin
		}
		tctx, cancel := context.WithTimeout(ctx, share)
		path, err := openDnsttOnce(tctx, p)
		cancel()
		if err == nil {
			if i > 0 {
				logx.Info("dnstt: connected through resolver %d of %d", i+1, len(plans))
			}
			return path, nil
		}
		logx.Info("dnstt: resolver plan %d of %d failed: %v", i+1, len(plans), err)
		if firstErr == nil {
			firstErr = err
		}
		if ctx.Err() != nil {
			break
		}
	}
	if firstErr == nil {
		firstErr = errors.New("dnstt: no resolver answered")
	}
	return nil, firstErr
}

// dnsttTryMin is the least time one resolver gets before the next is tried.
const dnsttTryMin = 8 * time.Second

func openDnsttOnce(ctx context.Context, o dnstt.Options) (streamPath, error) {
	c := &dnstt.Client{}
	if err := c.Connect(ctx, o); err != nil {
		return nil, err
	}
	p := &dnsttPath{c: c, domain: o.Domain}
	if err := checkPath(ctx, p); err != nil {
		p.Close()
		return nil, fmt.Errorf("dnstt: %w", err)
	}
	return p, nil
}

func openSSH(ctx context.Context, o sshtun.Options) (streamPath, error) {
	c := &sshtun.Client{}
	if err := c.Connect(ctx, o); err != nil {
		return nil, err
	}
	p := &sshPath{c: c, host: o.Host}
	if err := checkPath(ctx, p); err != nil {
		p.Close()
		return nil, fmt.Errorf("SSH: %w", err)
	}
	return p, nil
}

// openStream connects a stream mode within limit and keeps it as the
// session's path; redo reconnects it the same way.
func (s *vpnSession) openStream(mode string, req tunRequest, limit time.Duration, overMasque bool) error {
	// A chain: this mode carried through another (never in Auto).
	hops := req.Chain.hops(mode)
	chained := !s.auto && len(hops) > 0
	open := func(ctx context.Context) (streamPath, error) {
		if chained {
			return s.openChainHops(ctx, hops, req)
		}
		switch mode {
		case ModeTor:
			o := torReq{}
			if req.Tor != nil {
				o = *req.Tor
			}
			if s.auto {
				o.OverMasque = overMasque
				o.Options = tor.Options{Transport: "", Bridges: o.Bridges}
			}
			return s.openTor(ctx, o)
		case ModeXray:
			r := xrayReq{}
			if req.Xray != nil {
				r = *req.Xray
			}
			if s.auto {
				r.Pick = ""
			}
			return openXray(ctx, r)
		case ModeDirect:
			o := directReq{}
			if req.Direct != nil {
				o = *req.Direct
			}
			return openDirect(ctx, o)
		case ModePsiphon:
			o := psiphon.Options{}
			if req.Psiphon != nil {
				o = *req.Psiphon
			}
			return openPsiphon(ctx, o)
		case ModeDnstt:
			if req.Dnstt == nil {
				return nil, errors.New("dnstt is not set up")
			}
			return openDnstt(ctx, *req.Dnstt)
		case ModeSSH:
			if req.SSH == nil {
				return nil, errors.New("SSH is not set up")
			}
			return openSSH(ctx, *req.SSH)
		case ModeAwg:
			c, err := req.Awg.config()
			if err != nil {
				return nil, err
			}
			return openAwg(ctx, c, nil)
		}
		return nil, fmt.Errorf("unknown mode %s", mode)
	}
	ctx, cancel := context.WithTimeout(s.ctx, limit)
	defer cancel()
	p, err := open(ctx)
	if err != nil {
		return err
	}
	s.path = p
	s.fake = tun.NewMobileFakeDNS()
	s.redo = func() error {
		ctx, cancel := context.WithTimeout(s.ctx, limit)
		defer cancel()
		if chained {
			// A chain's hops keep data folders and engines of their own:
			// the old one goes first.
			if old := s.setPath(nil); old != nil {
				old.Close()
			}
		}
		np, err := open(ctx)
		if err != nil {
			return err
		}
		old := s.setPath(np)
		if old != nil {
			old.Close()
		}
		return nil
	}
	return nil
}

func (s *vpnSession) currentPath() streamPath {
	s.pathMu.Lock()
	defer s.pathMu.Unlock()
	return s.path
}

func (s *vpnSession) setPath(p streamPath) streamPath {
	s.pathMu.Lock()
	defer s.pathMu.Unlock()
	old := s.path
	s.path = p
	return old
}

// streamHandler carries flows through the session's stream path.
type streamHandler struct{ s *vpnSession }

var errNoUDP = errors.New("this mode carries no UDP")

func (h *streamHandler) DialTCP(ctx context.Context, _, dst netip.AddrPort) (net.Conn, error) {
	target, ok := h.s.fake.Target(dst)
	if !ok {
		return nil, errForgotten
	}
	p := h.s.currentPath()
	if p == nil {
		return nil, errTunnelDown
	}
	dctx, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()
	return p.Dial(dctx, target)
}

// DialUDP carries UDP only when the path does (a chain ending in MASQUE or
// WARP); the other stream modes refuse it and apps fall back to TCP.
func (h *streamHandler) DialUDP(ctx context.Context, _, dst netip.AddrPort) (netstack.PacketConn, error) {
	up, ok := h.s.currentPath().(udpPath)
	if !ok || !up.CarriesUDP() {
		return nil, errNoUDP
	}
	target, ok := h.s.fake.Target(dst)
	if !ok {
		return nil, errForgotten
	}
	dctx, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()
	c, err := up.DialUDP(dctx, target)
	if err != nil {
		return nil, err
	}
	return connPacket{c}, nil
}

func (h *streamHandler) DNS(q []byte) ([]byte, error) { return h.s.fake.Answer(q) }

// pathClient is an HTTP client that goes through the running VPN's path
// or tunnel when there is one, else directly.
func pathClient() *http.Client {
	tr := http.DefaultTransport.(*http.Transport).Clone()
	tr.Proxy = nil
	if s := currentVPN(); s != nil {
		tr.DialContext = func(ctx context.Context, _, addr string) (net.Conn, error) {
			if p := s.currentPath(); p != nil {
				return p.Dial(ctx, addr)
			}
			if s.tunnel() != nil {
				return dialTunnel(ctx, s, addr)
			}
			return (&net.Dialer{Timeout: 15 * time.Second}).DialContext(ctx, "tcp", addr)
		}
	}
	return &http.Client{Transport: tr, Timeout: 60 * time.Second}
}

// awgReq is the AmneziaWG config the app sends: the .conf as imported.
type awgReq struct {
	Conf string `json:"conf"`
}

func (r *awgReq) config() (*awg.Config, error) {
	if r == nil || strings.TrimSpace(r.Conf) == "" {
		return nil, errors.New("AmneziaWG is not set up")
	}
	c, err := awg.Parse(r.Conf)
	if err != nil {
		return nil, fmt.Errorf("AmneziaWG config: %w", err)
	}
	return c, nil
}

// awgPath is a connected AmneziaWG tunnel used as a stream mode: names are
// looked up through the tunnel (as in chains), and UDP goes through too.
type awgPath struct{ t *awg.Tunnel }

func (p *awgPath) Dial(ctx context.Context, t string) (net.Conn, error) {
	return tunnelDial(ctx, p.t, t)
}
func (p *awgPath) CarriesUDP() bool { return true }
func (p *awgPath) DialUDP(ctx context.Context, t string) (net.Conn, error) {
	return tunnelUDP(ctx, p.t, t)
}
func (p *awgPath) Close()      { p.t.Close() }
func (p *awgPath) Via() string { return p.t.Endpoint().String() }

// awgEndpoint looks up the config's server: through resolve when given
// (inside a chain, so the phone's network does not see the name), else
// with the system resolver.
func awgEndpoint(ctx context.Context, c *awg.Config, r *net.Resolver) (netip.AddrPort, error) {
	host, portText, err := net.SplitHostPort(c.Endpoint)
	if err != nil {
		return netip.AddrPort{}, err
	}
	port, err := strconv.ParseUint(portText, 10, 16)
	if err != nil || port == 0 {
		return netip.AddrPort{}, fmt.Errorf("bad port %q", portText)
	}
	if ip, err := netip.ParseAddr(host); err == nil {
		return netip.AddrPortFrom(ip.Unmap(), uint16(port)), nil
	}
	if r == nil {
		r = net.DefaultResolver
	}
	addrs, err := r.LookupNetIP(ctx, "ip", host)
	if err != nil {
		return netip.AddrPort{}, fmt.Errorf("AmneziaWG server %s: %w", host, err)
	}
	pick := netip.Addr{}
	for _, a := range addrs {
		if a.Unmap().Is4() {
			pick = a.Unmap()
			break
		}
	}
	if !pick.IsValid() && len(addrs) > 0 {
		pick = addrs[0].Unmap()
	}
	if !pick.IsValid() {
		return netip.AddrPort{}, errors.New("no address for " + host)
	}
	return netip.AddrPortFrom(pick, uint16(port)), nil
}

// openAwg connects an AmneziaWG tunnel, over the phone's network or, with
// over set, through another tunnel's UDP, and waits for the handshake.
func openAwg(ctx context.Context, c *awg.Config, over *hopConn) (*awgPath, error) {
	var r *net.Resolver
	if over != nil {
		r = hopResolver(over)
	}
	ep, err := awgEndpoint(ctx, c, r)
	if err != nil {
		return nil, err
	}
	var t *awg.Tunnel
	if over != nil {
		t, err = awg.OpenOver(c, ep, netstack.SmallDevice(), awg.DialUDPFunc(over.udp))
	} else {
		t, err = awg.Open(c, ep, netstack.SmallDevice())
	}
	if err != nil {
		return nil, err
	}
	if err := t.WaitUp(ctx); err != nil {
		t.Close()
		return nil, err
	}
	p := &awgPath{t: t}
	if err := checkPath(ctx, p); err != nil {
		p.Close()
		return nil, fmt.Errorf("AmneziaWG: %w", err)
	}
	return p, nil
}
