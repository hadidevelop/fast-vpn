package mobile

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"path/filepath"
	"strconv"
	"strings"
	"sync/atomic"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/logx"
	"github.com/armanlife/arman-vpn-client/core/internal/masque"
	"github.com/armanlife/arman-vpn-client/core/internal/netstack"
	"github.com/armanlife/arman-vpn-client/core/internal/psiphon"
	"github.com/armanlife/arman-vpn-client/core/internal/service"
	"github.com/armanlife/arman-vpn-client/core/internal/socks"
	"github.com/armanlife/arman-vpn-client/core/internal/tor"
	"github.com/armanlife/arman-vpn-client/core/internal/wgwarp"
	"github.com/armanlife/arman-vpn-client/core/internal/xray"
)

// A mode chain carries the traffic through two or more modes in a row.
// Hops are listed from the outermost (the one that talks to the phone's
// network) to the innermost (the one the apps' connections leave from).
// Each hop reaches its own servers through the hop before it: a helper
// program (Xray, Psiphon, Tor) and the Firefox engine through a loopback
// SOCKS5 proxy with a random login, the others (MASQUE over HTTP/2, SSH,
// dnstt over DoH/DoT) through the previous hop's dialer directly. WARP's
// WireGuard needs UDP, so it can only follow MASQUE, whose tunnel carries
// it. Direct has no server and only makes sense first.
//
// Every hop adds a round trip, so a chain is slower than one mode alone;
// the app offers it as an option and keeps single modes as the default.

// ModeChain is the session mode of a chain (a stream mode).
const ModeChain = "chain"

// chainHop is one hop as the app sends it. An Xray hop may name its own
// config (Xray.Pick), so a chain can hold several Xray hops; the other
// modes take their settings from the request and appear once.
type chainHop struct {
	Mode string   `json:"mode"`
	Xray *xrayReq `json:"xray,omitempty"`
}

// chainReq is the request's chain: Hops, or the older form Outer (one
// outer hop in front of the request's mode).
type chainReq struct {
	Outer string     `json:"outer,omitempty"`
	Hops  []chainHop `json:"hops,omitempty"`
}

// Outer hops of the older two-slot form.
const (
	OuterMasque  = "masque"
	OuterWarp    = "warp"
	OuterPsiphon = "psiphon"
	OuterTor     = "tor"
)

// chainMax is the most hops a chain may have.
const chainMax = 5

// chainModes are the modes a chain can use.
var chainModes = map[string]bool{
	ModeMasque: true, ModeWarp: true, ModeXray: true, ModePsiphon: true, ModeTor: true,
	ModeDnstt: true, ModeSSH: true, ModeDirect: true, ModeFirefox: true, ModeAwg: true,
}

// chainHopTime is how long each hop may take to connect.
var chainHopTime = map[string]time.Duration{
	ModeMasque:  45 * time.Second,
	ModeWarp:    45 * time.Second,
	ModeXray:    xrayTime,
	ModePsiphon: psiphonTime,
	ModeTor:     torTime,
	ModeDnstt:   dnsttTime,
	ModeSSH:     sshTime,
	ModeDirect:  directTime,
	ModeAwg:     awgTime + 15*time.Second,
	ModeFirefox: 60 * time.Second,
}

// hops is the chain as a list; mode is the request's mode, the inner hop
// of the older form.
func (c *chainReq) hops(mode string) []chainHop {
	if c == nil {
		return nil
	}
	if len(c.Hops) > 0 {
		return c.Hops
	}
	if c.Outer != "" {
		return []chainHop{{Mode: c.Outer}, {Mode: mode}}
	}
	return nil
}

// chainCheck reports why a chain cannot run, or nil.
func chainCheck(hops []chainHop, req tunRequest) error {
	if len(hops) < 2 {
		return errors.New("a chain needs at least two modes")
	}
	if len(hops) > chainMax {
		return fmt.Errorf("a chain may have at most %d modes", chainMax)
	}
	seen := map[string]bool{}
	for i, h := range hops {
		m := h.Mode
		if !chainModes[m] {
			return fmt.Errorf("%q cannot be part of a chain", m)
		}
		// Xray may come more than once, each hop with its own config.
		if seen[m] && m != ModeXray {
			return fmt.Errorf("%s is twice in the chain", m)
		}
		seen[m] = true
		switch m {
		case ModeDirect:
			if i > 0 {
				return errors.New("Direct can only be the first mode of a chain")
			}
		case ModeWarp:
			if i > 0 && hops[i-1].Mode != ModeMasque {
				return errors.New("WARP needs UDP: it can be first, or right after MASQUE")
			}
		case ModeDnstt:
			if req.Dnstt == nil || !req.Dnstt.Configured() {
				return errors.New("dnstt is not set up")
			}
			if i > 0 && !req.Dnstt.Chainable() {
				return errors.New("dnstt after another mode needs a DoH (https://) or DoT (tls://) resolver")
			}
		case ModeSSH:
			if req.SSH == nil || !req.SSH.Configured() {
				return errors.New("SSH is not set up")
			}
		case ModeAwg:
			if _, err := req.Awg.config(); err != nil {
				return err
			}
			if i > 0 && hops[i-1].Mode != ModeMasque && hops[i-1].Mode != ModeWarp {
				return errors.New("AmneziaWG needs UDP: it can be first, or right after MASQUE or WARP")
			}
		}
	}
	return nil
}

// chainTime is how long the whole chain may take to connect.
func chainTime(hops []chainHop) time.Duration {
	var t time.Duration
	for _, h := range hops {
		t += chainHopTime[h.Mode]
	}
	if t > 8*time.Minute {
		t = 8 * time.Minute
	}
	return t
}

// chainOK reports whether inner can go through outer (the older form).
func chainOK(inner, outer string) bool {
	if inner == ModeFirefox || inner == ModeAuto || outer == ModeAuto || inner == outer {
		return false
	}
	return chainCheck([]chainHop{{Mode: outer}, {Mode: inner}}, tunRequest{}) == nil && streamMode(inner)
}

// hopConn is one connected hop.
type hopConn struct {
	name string
	dial socks.DialFunc
	// udp opens UDP flows (MASQUE and WARP tunnels), nil otherwise.
	udp wgwarp.DialUDPFunc
	// udpTo opens a UDP flow to host:port, a name looked up through the
	// hop itself; nil when the hop carries no UDP.
	udpTo func(ctx context.Context, target string) (net.Conn, error)
	close func()
}

// tunnelDial connects to host:port through a WARP or MASQUE tunnel,
// looking a name up first (the tunnel takes addresses only). The name is
// asked of Cloudflare's resolver through the tunnel itself (DNS over TCP
// inside the encrypted tunnel), never of the phone's network: the ISP
// does not see which server the inner mode goes to.
func tunnelDial(ctx context.Context, t tunnelDialer, target string) (net.Conn, error) {
	if t == nil {
		return nil, errTunnelDown
	}
	host, portText, err := net.SplitHostPort(target)
	if err != nil {
		return nil, err
	}
	port, err := strconv.ParseUint(portText, 10, 16)
	if err != nil || port == 0 {
		return nil, fmt.Errorf("bad port %q", portText)
	}
	if ip, err := netip.ParseAddr(host); err == nil {
		return t.DialTCP(ctx, netip.AddrPortFrom(ip.Unmap(), uint16(port)))
	}
	addrs, err := chainResolver(t).LookupNetIP(ctx, "ip", host)
	if err != nil {
		return nil, err
	}
	var last error = errors.New("no address for " + host)
	for i, a := range addrs {
		if i == 3 {
			break
		}
		c, err := t.DialTCP(ctx, netip.AddrPortFrom(a.Unmap(), uint16(port)))
		if err == nil {
			return c, nil
		}
		last = err
	}
	return nil, last
}

// tunnelUDP opens a UDP flow to host:port through a WARP or MASQUE
// tunnel, a name looked up through the tunnel as in tunnelDial.
func tunnelUDP(ctx context.Context, t tunnelDialer, target string) (net.Conn, error) {
	if t == nil {
		return nil, errTunnelDown
	}
	host, portText, err := net.SplitHostPort(target)
	if err != nil {
		return nil, err
	}
	port, err := strconv.ParseUint(portText, 10, 16)
	if err != nil || port == 0 {
		return nil, fmt.Errorf("bad port %q", portText)
	}
	if ip, err := netip.ParseAddr(host); err == nil {
		return t.DialUDP(netip.AddrPortFrom(ip.Unmap(), uint16(port)))
	}
	addrs, err := chainResolver(t).LookupNetIP(ctx, "ip", host)
	if err != nil {
		return nil, err
	}
	if len(addrs) == 0 {
		return nil, errors.New("no address for " + host)
	}
	// IPv4 first: the tunnels' IPv6 is not always routed.
	pick := addrs[0]
	for _, a := range addrs {
		if a.Unmap().Is4() {
			pick = a
			break
		}
	}
	return t.DialUDP(netip.AddrPortFrom(pick.Unmap(), uint16(port)))
}

// tunnelHop wraps a MASQUE or WARP tunnel getter as a hop.
func tunnelHop(name string, get func() tunnelDialer, closeFn func()) *hopConn {
	return &hopConn{
		name: name,
		dial: func(ctx context.Context, t string) (net.Conn, error) { return tunnelDial(ctx, get(), t) },
		udp: func(dst netip.AddrPort) (net.Conn, error) {
			t := get()
			if t == nil {
				return nil, errTunnelDown
			}
			return t.DialUDP(dst)
		},
		udpTo: func(ctx context.Context, target string) (net.Conn, error) { return tunnelUDP(ctx, get(), target) },
		close: closeFn,
	}
}

// pathHop wraps a stream path as a hop.
func pathHop(name string, p streamPath) *hopConn {
	return &hopConn{name: name, dial: p.Dial, close: p.Close}
}

// hopXray is the Xray request of one hop: the request's own (its chosen
// config, or the best of its list), with the hop's config in its place when
// the hop names one.
func hopXray(req tunRequest, h chainHop) xrayReq {
	r := xrayReq{}
	if req.Xray != nil {
		r = *req.Xray
	}
	if h.Xray != nil {
		if len(h.Xray.Configs) > 0 {
			r.Configs = h.Xray.Configs
		}
		if h.Xray.Pick != "" {
			r.Pick = h.Xray.Pick
		}
	}
	return r
}

// hopResolver looks names up with Cloudflare's resolver reached through
// hop (DNS over TCP), never through the phone's network.
func hopResolver(hop *hopConn) *net.Resolver {
	return &net.Resolver{
		PreferGo: true,
		Dial: func(ctx context.Context, _, _ string) (net.Conn, error) {
			i := int(chainDNSNext.Add(1)-1) % len(tunnelDNS)
			c, err := hop.dial(ctx, tunnelDNS[i].String())
			if err != nil {
				return nil, err
			}
			return streamOnly{c}, nil
		},
	}
}

// openHop connects one hop, through prev when it is not the first.
func (s *vpnSession) openHop(ctx context.Context, h chainHop, req tunRequest, prev *hopConn) (*hopConn, error) {
	var up *socks.Server
	// upstream is a loopback SOCKS5 proxy into prev, for helper programs.
	upstream := func(user string) (*socks.Server, error) {
		if prev == nil {
			return nil, nil
		}
		var err error
		if user != "" {
			_, pass := socks.RandomLogin()
			up, err = socks.ServeLogin(prev.dial, user, pass)
		} else {
			up, err = socks.Serve(prev.dial)
		}
		return up, err
	}
	withUp := func(hc *hopConn, err error) (*hopConn, error) {
		if err != nil {
			if up != nil {
				up.Close()
			}
			return nil, err
		}
		if up != nil {
			inner := hc.close
			hc.close = func() {
				inner()
				up.Close()
			}
		}
		return hc, nil
	}

	switch h.Mode {
	case ModeMasque:
		if prev == nil {
			e := masqueFor(runDir)
			if e.Tunnel() == nil {
				mctx, cancel := context.WithTimeout(ctx, 40*time.Second)
				h2, h3 := masque.AutoAttempts(e.Options().SNI)
				err := e.ConnectEach(mctx, append(h2, h3...), 12*time.Second)
				cancel()
				if err != nil {
					e.Close()
					return nil, fmt.Errorf("MASQUE: %w", err)
				}
			}
			return tunnelHop("MASQUE", func() tunnelDialer { return tunnelOf(e.Tunnel()) }, e.Close), nil
		}
		// HTTP/2 through the previous hop; HTTP/3 would need UDP.
		e := &masque.Engine{
			Dir:   filepath.Join(runDir, "masque"),
			Small: netstack.SmallDevice(),
			Dial:  func(ctx context.Context, _, addr string) (net.Conn, error) { return prev.dial(ctx, addr) },
			DialTCP: func(ctx context.Context, addr netip.AddrPort) (net.Conn, error) {
				return prev.dial(ctx, addr.String())
			},
		}
		_ = e.SetOptions(masqueFor(runDir).Options())
		h2, _ := masque.AutoAttempts(e.Options().SNI)
		var v4 []masque.Attempt
		for _, a := range h2 {
			if !a.IPv6 {
				v4 = append(v4, a)
			}
		}
		mctx, cancel := context.WithTimeout(ctx, 45*time.Second)
		err := e.ConnectEach(mctx, v4, 15*time.Second)
		cancel()
		if err != nil {
			e.Close()
			return nil, fmt.Errorf("MASQUE: %w", err)
		}
		return tunnelHop("MASQUE", func() tunnelDialer { return tunnelOf(e.Tunnel()) }, e.Close), nil

	case ModeWarp:
		if prev == nil {
			e := warpFor(runDir)
			if e.Tunnel() == nil {
				wctx, cancel := context.WithTimeout(ctx, warpConnectTime)
				err := e.Connect(wctx)
				cancel()
				if err != nil {
					e.Close()
					return nil, fmt.Errorf("WARP: %w", err)
				}
			}
			return tunnelHop("WARP", func() tunnelDialer { return warpTunnelOf(e.Tunnel()) }, e.Close), nil
		}
		if prev.udp == nil {
			return nil, errors.New("WARP needs UDP from the mode before it")
		}
		e := &wgwarp.Engine{
			Dir:   filepath.Join(runDir, "warp-wg"),
			Small: netstack.SmallDevice(),
			Dial:  func(ctx context.Context, _, addr string) (net.Conn, error) { return prev.dial(ctx, addr) },
		}
		wctx, cancel := context.WithTimeout(ctx, 45*time.Second)
		err := e.ConnectOver(wctx, prev.udp)
		cancel()
		if err != nil {
			e.Close()
			return nil, fmt.Errorf("WARP: %w", err)
		}
		return tunnelHop("WARP", func() tunnelDialer { return warpTunnelOf(e.Tunnel()) }, e.Close), nil

	case ModeXray:
		r := hopXray(req, h)
		if _, err := upstream(""); err != nil {
			return nil, err
		}
		opt := xray.RunOptions{}
		if up != nil {
			opt.Upstream = &xray.Upstream{Addr: up.Addr(), User: up.User, Pass: up.Pass}
		}
		p, err := openXrayWith(ctx, r, opt)
		if err != nil {
			return withUp(nil, fmt.Errorf("Xray: %w", err))
		}
		return withUp(pathHop("Xray "+p.Via(), p), nil)

	case ModePsiphon:
		o := psiphon.Options{}
		if req.Psiphon != nil {
			o = *req.Psiphon
		}
		o.Upstream = ""
		if _, err := upstream(""); err != nil {
			return nil, err
		}
		if up != nil {
			o.Upstream = up.User + ":" + up.Pass + "@" + up.Addr()
		}
		p, err := openPsiphon(ctx, o)
		if err != nil {
			return withUp(nil, fmt.Errorf("Psiphon: %w", err))
		}
		return withUp(pathHop("Psiphon", p), nil)

	case ModeTor:
		if prev == nil {
			o := torReq{}
			if req.Tor != nil {
				o = *req.Tor
			}
			o.OverMasque = false
			p, err := s.openTor(ctx, o)
			if err != nil {
				return nil, fmt.Errorf("Tor: %w", err)
			}
			return pathHop("Tor", p), nil
		}
		if !tor.Available() {
			return nil, errors.New("Tor is not in this build")
		}
		if _, err := upstream(""); err != nil {
			return nil, err
		}
		c := &tor.Client{Dir: filepath.Join(runDir, "tor")}
		err := c.Start(ctx, tor.Config{Upstream: up.Addr(), UpstreamUser: up.User, UpstreamPass: up.Pass, Stall: 60 * time.Second})
		if err != nil {
			return withUp(nil, fmt.Errorf("Tor: %w", err))
		}
		return withUp(pathHop("Tor", &torPath{c: c}), nil)

	case ModeDnstt:
		o := *req.Dnstt
		if prev != nil {
			o.Dial = prev.dial
		}
		p, err := openDnstt(ctx, o)
		if err != nil {
			return nil, err
		}
		return pathHop("dnstt", p), nil

	case ModeSSH:
		o := *req.SSH
		if prev != nil {
			o.Dial = prev.dial
		}
		p, err := openSSH(ctx, o)
		if err != nil {
			return nil, err
		}
		return pathHop("SSH", p), nil

	case ModeAwg:
		c, err := req.Awg.config()
		if err != nil {
			return nil, err
		}
		if prev != nil && prev.udp == nil {
			return nil, errors.New("AmneziaWG needs UDP from the mode before it")
		}
		p, err := openAwg(ctx, c, prev)
		if err != nil {
			return nil, err
		}
		return tunnelHop("AmneziaWG", func() tunnelDialer { return p.t }, p.Close), nil

	case ModeDirect:
		o := directReq{}
		if req.Direct != nil {
			o = *req.Direct
		}
		p, err := openDirect(ctx, o)
		if err != nil {
			return nil, err
		}
		return pathHop("Direct", p), nil

	case ModeFirefox:
		return s.openFirefoxHop(ctx, prev)
	}
	return nil, fmt.Errorf("%q cannot be part of a chain", h.Mode)
}

// openFirefoxHop turns the Firefox engine on, through prev when set (the
// engine's upstream proxy, put back when the hop closes).
func (s *vpnSession) openFirefoxHop(ctx context.Context, prev *hopConn) (*hopConn, error) {
	d := daemon()
	if d == nil {
		return nil, errors.New("the core does not run")
	}
	var up *socks.Server
	if prev != nil {
		_, pass := socks.RandomLogin()
		user, _ := socks.RandomLogin()
		var err error
		up, err = socks.ServeLogin(prev.dial, service.ChainUserPrefix+user, pass)
		if err != nil {
			return nil, err
		}
		if err := d.SetChainUpstream(up.Addr(), up.User, up.Pass); err != nil {
			up.Close()
			return nil, fmt.Errorf("Firefox: %w", err)
		}
	}
	closeFn := func() {
		d.SetOn(false)
		if up != nil {
			d.ClearChainUpstream()
			up.Close()
		}
	}
	d.Connect()
	hc := &hopConn{
		name: "Firefox",
		dial: func(ctx context.Context, t string) (net.Conn, error) {
			type res struct {
				c   net.Conn
				err error
			}
			ch := make(chan res, 1)
			go func() {
				c, err := d.DialShared(t, "chain")
				ch <- res{c, err}
			}()
			select {
			case r := <-ch:
				return r.c, r.err
			case <-ctx.Done():
				go func() {
					if r := <-ch; r.c != nil {
						r.c.Close()
					}
				}()
				return nil, ctx.Err()
			}
		},
		close: closeFn,
	}
	// The engine needs a moment to sign its tunnel in; wait for one real
	// request to pass.
	var last error
	for ctx.Err() == nil {
		pctx, cancel := context.WithTimeout(ctx, 15*time.Second)
		_, err := xray.Probe(pctx, hc.dial)
		cancel()
		if err == nil {
			return hc, nil
		}
		last = err
		if !service.IsEngineDown(err) && !errors.Is(err, context.DeadlineExceeded) {
			logx.Info("chain: Firefox not ready yet err=%s", logx.Err(err))
		}
		select {
		case <-ctx.Done():
		case <-time.After(2 * time.Second):
		}
	}
	closeFn()
	if last == nil {
		last = ctx.Err()
	}
	return nil, fmt.Errorf("Firefox: %w", last)
}

// tunnelOf avoids a typed nil in the interface.
func tunnelOf(t *masque.Tunnel) tunnelDialer {
	if t == nil {
		return nil
	}
	return t
}

func warpTunnelOf(t *wgwarp.Tunnel) tunnelDialer {
	if t == nil {
		return nil
	}
	return t
}

// chainPath is a connected chain: the last hop carries the connections.
type chainPath struct {
	hops []*hopConn
}

func (p *chainPath) Dial(ctx context.Context, t string) (net.Conn, error) {
	return p.hops[len(p.hops)-1].dial(ctx, t)
}

// udpPath is a stream path that also carries UDP flows.
type udpPath interface {
	CarriesUDP() bool
	DialUDP(ctx context.Context, target string) (net.Conn, error)
}

// CarriesUDP reports whether the innermost hop carries UDP: a chain that
// ends in MASQUE or WARP. Others carry TCP only (and DNS, answered by the
// session), and apps fall back to TCP as in the single stream modes.
func (p *chainPath) CarriesUDP() bool { return p.hops[len(p.hops)-1].udpTo != nil }

func (p *chainPath) DialUDP(ctx context.Context, t string) (net.Conn, error) {
	last := p.hops[len(p.hops)-1]
	if last.udpTo == nil {
		return nil, errNoUDP
	}
	return last.udpTo(ctx, t)
}

// Close closes the hops from the inside out.
func (p *chainPath) Close() {
	for i := len(p.hops) - 1; i >= 0; i-- {
		p.hops[i].close()
	}
}

// Via names the hops from the inside out: "Xray ⟵ MASQUE".
func (p *chainPath) Via() string {
	names := make([]string, 0, len(p.hops))
	for i := len(p.hops) - 1; i >= 0; i-- {
		names = append(names, p.hops[i].name)
	}
	return strings.Join(names, " ⟵ ")
}

// openChainHops connects the hops in order, each through the one before.
func (s *vpnSession) openChainHops(ctx context.Context, hops []chainHop, req tunRequest) (streamPath, error) {
	if err := chainCheck(hops, req); err != nil {
		return nil, err
	}
	p := &chainPath{}
	var prev *hopConn
	for i, h := range hops {
		s.step.Store(fmt.Sprintf("chain %d/%d %s", i+1, len(hops), h.Mode))
		hctx, cancel := context.WithTimeout(ctx, chainHopTime[h.Mode])
		hc, err := s.openHop(hctx, h, req, prev)
		cancel()
		if err != nil {
			p.Close()
			return nil, fmt.Errorf("chain hop %d (%s): %w", i+1, h.Mode, err)
		}
		logx.Info("chain: hop %d/%d up mode=%s", i+1, len(hops), h.Mode)
		p.hops = append(p.hops, hc)
		prev = hc
	}
	if err := checkPath(ctx, p); err != nil {
		p.Close()
		return nil, fmt.Errorf("chain %s: %w", p.Via(), err)
	}
	return p, nil
}

// openChain connects inner through outer (the older two-slot form).
func (s *vpnSession) openChain(ctx context.Context, inner, outer string, req tunRequest) (streamPath, error) {
	return s.openChainHops(ctx, []chainHop{{Mode: outer}, {Mode: inner}}, req)
}

// chainDNSNext picks the next of tunnelDNS for each attempt.
var chainDNSNext atomic.Uint32

// chainResolver looks names up through t (tunnelDNS: Cloudflare): Go's own resolver, each query
// sent over TCP to a resolver reached through the tunnel. The address the
// resolver would dial (from resolv.conf, which Android does not have) is
// ignored.
func chainResolver(t tunnelDialer) *net.Resolver {
	return &net.Resolver{
		PreferGo: true,
		Dial: func(ctx context.Context, _, _ string) (net.Conn, error) {
			i := int(chainDNSNext.Add(1)-1) % len(tunnelDNS)
			dctx, cancel := context.WithTimeout(ctx, 8*time.Second)
			defer cancel()
			c, err := t.DialTCP(dctx, tunnelDNS[i])
			if err != nil {
				return nil, err
			}
			// A stream, not a PacketConn: the resolver frames the
			// queries for TCP.
			return streamOnly{c}, nil
		},
	}
}

// streamOnly hides any PacketConn methods, so the resolver always speaks
// DNS over TCP on it.
type streamOnly struct{ net.Conn }
