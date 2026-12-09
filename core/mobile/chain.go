package mobile

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"path/filepath"
	"strconv"
	"sync/atomic"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/masque"
	"github.com/armanlife/arman-vpn-client/core/internal/psiphon"
	"github.com/armanlife/arman-vpn-client/core/internal/socks"
	"github.com/armanlife/arman-vpn-client/core/internal/tor"
	"github.com/armanlife/arman-vpn-client/core/internal/xray"
)

// chainReq carries one stream mode (the inner hop: Xray, Psiphon or Tor)
// through another mode (the outer hop: MASQUE, WARP, Psiphon or Tor). The
// inner program reaches its servers through a loopback SOCKS5 proxy with
// a random login, which dials through the outer hop. Firefox mode is in
// neither slot.
type chainReq struct {
	Outer string `json:"outer"`
}

// Outer hops.
const (
	OuterMasque  = "masque"
	OuterWarp    = "warp"
	OuterPsiphon = "psiphon"
	OuterTor     = "tor"
)

// chainAllowed lists the outer hops each inner mode can go through.
var chainAllowed = map[string][]string{
	ModeXray:    {OuterMasque, OuterWarp, OuterPsiphon, OuterTor},
	ModePsiphon: {OuterMasque, OuterWarp, OuterTor},
	ModeTor:     {OuterMasque, OuterWarp},
}

// chainOuterTime is what the outer hop adds to the inner mode's time.
var chainOuterTime = map[string]time.Duration{
	OuterMasque:  45 * time.Second,
	OuterWarp:    45 * time.Second,
	OuterPsiphon: psiphonTime,
	OuterTor:     torTime,
}

// chainOK reports whether inner can go through outer.
func chainOK(inner, outer string) bool {
	for _, o := range chainAllowed[inner] {
		if o == outer {
			return true
		}
	}
	return false
}

// chainUDP lists the outer hops that carry UDP for the inner mode (UDP
// ASSOCIATE on the chain's SOCKS5 proxy): MASQUE and WARP are IP tunnels.
// Psiphon and Tor carry TCP streams only, so Xray configs over QUIC, mKCP
// or XHTTP-H3 cannot go through them.
var chainUDP = map[string]bool{OuterMasque: true, OuterWarp: true}

// outerHop is a connected outer mode.
type outerHop struct {
	name string
	dial socks.DialFunc
	// dialUDP is nil for an outer hop without UDP.
	dialUDP socks.UDPDialFunc
	close   func()
}

// tunnelDialUDP opens a datagram path to host:port through a WARP or
// MASQUE tunnel; a name is looked up through the tunnel as in tunnelDial.
func tunnelDialUDP(ctx context.Context, t tunnelDialer, target string) (net.Conn, error) {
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
	ip, err := netip.ParseAddr(host)
	if err != nil {
		addrs, err := chainResolver(t).LookupNetIP(ctx, "ip", host)
		if err != nil {
			return nil, err
		}
		if len(addrs) == 0 {
			return nil, errors.New("no address for " + host)
		}
		ip = addrs[0]
		for _, a := range addrs {
			if a.Is4() || a.Is4In6() {
				ip = a
				break
			}
		}
	}
	return t.DialUDP(netip.AddrPortFrom(ip.Unmap(), uint16(port)))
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

// openOuter connects the outer hop.
func (s *vpnSession) openOuter(ctx context.Context, outer string, req tunRequest) (*outerHop, error) {
	switch outer {
	case OuterMasque:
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
		return &outerHop{
			name: "MASQUE",
			dial: func(ctx context.Context, t string) (net.Conn, error) {
				tn := e.Tunnel()
				if tn == nil {
					return nil, errTunnelDown
				}
				return tunnelDial(ctx, tn, t)
			},
			dialUDP: func(ctx context.Context, t string) (net.Conn, error) {
				tn := e.Tunnel()
				if tn == nil {
					return nil, errTunnelDown
				}
				return tunnelDialUDP(ctx, tn, t)
			},
			close: e.Close,
		}, nil
	case OuterWarp:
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
		return &outerHop{
			name: "WARP",
			dial: func(ctx context.Context, t string) (net.Conn, error) {
				tn := e.Tunnel()
				if tn == nil {
					return nil, errTunnelDown
				}
				return tunnelDial(ctx, tn, t)
			},
			dialUDP: func(ctx context.Context, t string) (net.Conn, error) {
				tn := e.Tunnel()
				if tn == nil {
					return nil, errTunnelDown
				}
				return tunnelDialUDP(ctx, tn, t)
			},
			close: e.Close,
		}, nil
	case OuterPsiphon:
		o := psiphon.Options{}
		if req.Psiphon != nil {
			o = *req.Psiphon
		}
		o.Upstream = ""
		p, err := openPsiphon(ctx, o)
		if err != nil {
			return nil, err
		}
		return &outerHop{name: "Psiphon", dial: p.Dial, close: p.Close}, nil
	case OuterTor:
		o := torReq{}
		if req.Tor != nil {
			o = *req.Tor
		}
		o.OverMasque = false
		p, err := s.openTor(ctx, o)
		if err != nil {
			return nil, err
		}
		return &outerHop{name: "Tor", dial: p.Dial, close: p.Close}, nil
	}
	return nil, fmt.Errorf("%q cannot be an outer hop", outer)
}

// chainPath is an inner stream path whose servers are reached through an
// outer hop.
type chainPath struct {
	inner streamPath
	up    *socks.Server
	outer *outerHop
}

func (p *chainPath) Dial(ctx context.Context, t string) (net.Conn, error) {
	return p.inner.Dial(ctx, t)
}
func (p *chainPath) Close() {
	p.inner.Close()
	p.up.Close()
	p.outer.close()
}
func (p *chainPath) Via() string { return p.inner.Via() + " ⟵ " + p.outer.name }

// openChain connects inner through outer.
func (s *vpnSession) openChain(ctx context.Context, inner, outer string, req tunRequest) (streamPath, error) {
	if !chainOK(inner, outer) {
		return nil, fmt.Errorf("%s cannot go through %s", inner, outer)
	}
	hop, err := s.openOuter(ctx, outer, req)
	if err != nil {
		return nil, err
	}
	up, err := socks.ServeUDP(hop.dial, hop.dialUDP)
	if err != nil {
		hop.close()
		return nil, err
	}
	fail := func(err error) (streamPath, error) {
		up.Close()
		hop.close()
		return nil, fmt.Errorf("%s through %s: %w", inner, hop.name, err)
	}
	var in streamPath
	switch inner {
	case ModeXray:
		r := xrayReq{}
		if req.Xray != nil {
			r = *req.Xray
		}
		in, err = openXrayWith(ctx, r, xray.RunOptions{Upstream: &xray.Upstream{Addr: up.Addr(), User: up.User, Pass: up.Pass}})
	case ModePsiphon:
		o := psiphon.Options{}
		if req.Psiphon != nil {
			o = *req.Psiphon
		}
		o.Upstream = up.User + ":" + up.Pass + "@" + up.Addr()
		in, err = openPsiphon(ctx, o)
	case ModeTor:
		if !tor.Available() {
			return fail(errors.New("Tor is not in this build"))
		}
		c := &tor.Client{Dir: filepath.Join(runDir, "tor")}
		err = c.Start(ctx, tor.Config{Upstream: up.Addr(), UpstreamUser: up.User, UpstreamPass: up.Pass, Stall: 60 * time.Second})
		if err == nil {
			in = &torPath{c: c}
		}
	}
	if err != nil {
		return fail(err)
	}
	p := &chainPath{inner: in, up: up, outer: hop}
	if err := checkPath(ctx, p); err != nil {
		p.Close()
		return nil, fmt.Errorf("%s through %s: %w", inner, hop.name, err)
	}
	return p, nil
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
