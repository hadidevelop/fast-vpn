package mobile

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"strconv"
	"sync"
	"sync/atomic"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/logx"
	"github.com/armanlife/arman-vpn-client/core/internal/service"
	"github.com/armanlife/arman-vpn-client/core/internal/tun"
)

// Sharing (internal/share) carries each connection of another device the
// way the phone's own VPN carries its flows, in every mode:
//
//   - WARP and MASQUE: through the tunnel, the name looked up through the
//     tunnel too (Cloudflare's resolver, over UDP, then over TCP);
//   - Tor, Xray, Psiphon, dnstt and SSH: through the stream path, the name
//     resolved at the far end;
//   - Firefox: through the core's proxy to Mozilla, as the TUN's flows go.
//
// It follows the VPN session as it is now. While the VPN connects or
// reconnects (MASQUE and Auto may take a minute or more, and the app's
// reconnect loop stops and starts the session) a shared connection waits
// for it within its own time limit, instead of being sent to the Firefox
// proxy, which in every other mode does not run.

// errNoVPN: sharing carries nothing while the phone's VPN is off.
var errNoVPN = errors.New("the VPN is not connected")

// errFilterAddress: the device asked its own (filtering) DNS, which gave a
// block page's address; its name is not known here.
var errFilterAddress = errors.New("a filtering DNS's block-page address; ask the name through the proxy (socks5h)")

// vpnEndedAt is when the last VPN session stopped (Unix nanoseconds).
var vpnEndedAt atomic.Int64

// reconnectGap is how long after a session stopped a shared connection
// still waits for the next one: the app's reconnect loop pauses up to a
// minute between sessions.
const reconnectGap = 75 * time.Second

// sessionPoll is how often a waiting connection looks for the session.
var sessionPoll = 200 * time.Millisecond

// sharedSession returns the running VPN session, waiting within ctx while
// one connects or reconnects. It returns errNoVPN when the VPN is off.
func sharedSession(ctx context.Context) (*vpnSession, error) {
	for {
		vpnMu.Lock()
		cur, pending := vpnCur, vpnPending
		vpnMu.Unlock()
		if cur != nil {
			return cur, nil
		}
		if pending == nil {
			ended := vpnEndedAt.Load()
			if ended == 0 || time.Since(time.Unix(0, ended)) > reconnectGap {
				return nil, errNoVPN
			}
		}
		select {
		case <-ctx.Done():
			return nil, fmt.Errorf("the VPN is still connecting: %w", ctx.Err())
		case <-time.After(sessionPoll):
		}
	}
}

// dialShared carries a shared device's connection to target (host:port)
// the way the VPN's mode does.
func dialShared(ctx context.Context, target, client string) (net.Conn, error) {
	host, port, err := net.SplitHostPort(target)
	if err != nil {
		return nil, err
	}
	if ip, err := netip.ParseAddr(host); err == nil {
		if tun.IsVPNAddress(ip) {
			return nil, errors.New("the VPN's own address")
		}
		if tun.IsFilterAddress(ip) {
			return nil, errFilterAddress
		}
	}
	for {
		s, err := sharedSession(ctx)
		if err != nil {
			// No VPN session at all: the Firefox proxy may still run (the
			// app turned it on), as before.
			if errors.Is(err, errNoVPN) {
				if d := daemon(); d != nil {
					if c, derr := d.DialShared(target, client); derr == nil {
						return c, nil
					}
				}
			}
			return nil, err
		}
		c, err := dialSession(ctx, s, target, host, port, client)
		if err == nil || ctx.Err() != nil || !retryShared(err) {
			return c, err
		}
		// The session's tunnel or path is being replaced, or the Firefox
		// proxy restarts: wait a moment and take the session as it is then.
		select {
		case <-ctx.Done():
			return nil, err
		case <-time.After(4 * sessionPoll):
		}
	}
}

// retryShared reports whether a failed dial waits for the session to come
// back rather than failing the device's connection now.
func retryShared(err error) bool {
	return errors.Is(err, errTunnelDown) || service.IsEngineDown(err)
}

// dialSession dials target through session s.
func dialSession(ctx context.Context, s *vpnSession, target, host, port, client string) (net.Conn, error) {
	switch {
	case s.mode == ModeWarp || s.mode == ModeMasque:
		return dialTunnel(ctx, s, target)
	case streamMode(s.mode):
		p := s.currentPath()
		if p == nil {
			return nil, errTunnelDown
		}
		return p.Dial(ctx, fakeTarget(s, target, host, port))
	default:
		d := daemon()
		if d == nil {
			return nil, errors.New("the core does not run")
		}
		return d.DialShared(fakeTarget(s, target, host, port), client)
	}
}

// fakeTarget turns one of the session's fake DNS addresses (a device that
// asked the phone's VPN DNS) back into the name it stands for.
func fakeTarget(s *vpnSession, target, host, port string) string {
	if s.fake == nil {
		return target
	}
	ip, err := netip.ParseAddr(host)
	if err != nil || !tun.IsFake(ip) {
		return target
	}
	p, err := strconv.ParseUint(port, 10, 16)
	if err != nil {
		return target
	}
	if t, ok := s.fake.Target(netip.AddrPortFrom(ip, uint16(p))); ok {
		return t
	}
	return target
}

// Names through the tunnel: Cloudflare's resolvers, which WARP and MASQUE
// carry anyway (the VPN's own DNS servers in those modes).
var tunnelDNS = []netip.AddrPort{
	netip.MustParseAddrPort("1.1.1.1:53"),
	netip.MustParseAddrPort("1.0.0.1:53"),
}

const (
	// nameTTL is how long a looked-up name is kept; shared browsers open
	// many connections to the same few names.
	nameTTL = 5 * time.Minute
	// maxNames bounds the cache.
	maxNames = 512
	// udpLookupTime is the share of a lookup given to DNS over UDP before
	// it is asked over TCP: a lossy tunnel (MASQUE over HTTP/2 on a bad
	// network) may drop UDP for a while.
	udpLookupTime = 4 * time.Second
)

type cachedName struct {
	addrs []netip.Addr
	until time.Time
}

// nameCache keeps names looked up through one session's tunnel.
type nameCache struct {
	mu sync.Mutex
	m  map[string]cachedName
}

func (c *nameCache) get(host string) ([]netip.Addr, bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	e, ok := c.m[host]
	if !ok || time.Now().After(e.until) {
		return nil, false
	}
	return e.addrs, true
}

func (c *nameCache) put(host string, addrs []netip.Addr) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.m == nil || len(c.m) >= maxNames {
		c.m = make(map[string]cachedName)
	}
	c.m[host] = cachedName{addrs: addrs, until: time.Now().Add(nameTTL)}
}

// tunnelResolver asks Cloudflare's resolvers through the session's tunnel.
// With tcp it speaks DNS over TCP (Go's resolver frames a connection that
// is not a PacketConn as a stream).
func tunnelResolver(s *vpnSession, tcp bool) *net.Resolver {
	var next atomic.Uint32
	return &net.Resolver{
		PreferGo: true,
		Dial: func(ctx context.Context, _, _ string) (net.Conn, error) {
			t := s.tunnel()
			if t == nil {
				return nil, errTunnelDown
			}
			// Each try of the resolver goes to the next server.
			server := tunnelDNS[int(next.Add(1)-1)%len(tunnelDNS)]
			if tcp {
				return t.DialTCP(ctx, server)
			}
			return t.DialUDP(server)
		},
	}
}

// lookupTunnel resolves host through the session's tunnel: IPv4 first,
// over UDP and then over TCP, then IPv6.
func lookupTunnel(ctx context.Context, s *vpnSession, host string) ([]netip.Addr, error) {
	if addrs, ok := s.names.get(host); ok {
		return addrs, nil
	}
	var lastErr error
	for _, network := range []string{"ip4", "ip6"} {
		uctx, cancel := context.WithTimeout(ctx, udpLookupTime)
		addrs, err := tunnelResolver(s, false).LookupNetIP(uctx, network, host)
		cancel()
		if err != nil && ctx.Err() == nil && !isNotFound(err) {
			addrs, err = tunnelResolver(s, true).LookupNetIP(ctx, network, host)
		}
		if err == nil && len(addrs) > 0 {
			for i := range addrs {
				addrs[i] = addrs[i].Unmap()
			}
			s.names.put(host, addrs)
			return addrs, nil
		}
		if err != nil {
			lastErr = err
		}
		if ctx.Err() != nil {
			break
		}
	}
	if lastErr == nil {
		lastErr = errors.New("no address")
	}
	return nil, fmt.Errorf("looking up %s through the tunnel: %w", host, lastErr)
}

func isNotFound(err error) bool {
	var de *net.DNSError
	return errors.As(err, &de) && de.IsNotFound
}

// dialTunnel connects to host:port through the session's tunnel, looking
// the name up there; it tries the first two addresses.
func dialTunnel(ctx context.Context, s *vpnSession, target string) (net.Conn, error) {
	t := s.tunnel()
	if t == nil {
		return nil, errTunnelDown
	}
	host, port, err := net.SplitHostPort(target)
	if err != nil {
		return nil, err
	}
	if ap, err := netip.ParseAddrPort(target); err == nil {
		return t.DialTCP(ctx, netip.AddrPortFrom(ap.Addr().Unmap(), ap.Port()))
	}
	p, err := strconv.ParseUint(port, 10, 16)
	if err != nil {
		return nil, fmt.Errorf("bad port %q", port)
	}
	addrs, err := lookupTunnel(ctx, s, host)
	if err != nil {
		return nil, err
	}
	var lastErr error
	for i, a := range addrs {
		if i == 2 {
			break
		}
		c, err := t.DialTCP(ctx, netip.AddrPortFrom(a, uint16(p)))
		if err == nil {
			return c, nil
		}
		lastErr = err
		if ctx.Err() != nil {
			break
		}
	}
	return nil, lastErr
}

// vpnNetworkChanged tells the running session that the phone is on
// another network. MASQUE's session runs over one TCP or QUIC connection
// that belongs to the old network: left alone it would stall until the
// HTTP/2 ping or the QUIC idle timeout gives up (half a minute or more),
// and shared devices with it. Turning the hotspot on often is such a
// change: a phone with one Wi-Fi radio leaves its Wi-Fi for mobile data.
// WARP's WireGuard roams by itself, and the Firefox proxy has its own
// handling (Daemon.NetworkChanged).
func vpnNetworkChanged() {
	s := currentVPN()
	if s == nil || s.masque == nil {
		return
	}
	if t := s.masque.Tunnel(); t != nil {
		logx.Info("VPN: the network changed; MASQUE opens a new session mode=%s", s.mode)
		t.Redial()
	}
}
