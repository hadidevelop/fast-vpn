package dnstt

import (
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"net"
	"net/http"
	"strings"
	"sync"
	"time"

	"github.com/xtaci/kcp-go/v5"
	"github.com/xtaci/smux"
	"www.bamsoftware.com/git/dnstt.git/dns"
	"www.bamsoftware.com/git/dnstt.git/noise"
	"www.bamsoftware.com/git/dnstt.git/turbotunnel"

	"github.com/armanlife/arman-vpn-client/core/internal/socks"
)

// Options are the user's dnstt settings: their own dnstt-server, which
// passes each stream to a SOCKS5 proxy on the server side.
type Options struct {
	// Domain is the tunnel's zone (t.example.com).
	Domain string `json:"domain"`
	// PubKey is the server's public key in hex.
	PubKey string `json:"pubkey"`
	// Resolver: udp://ip:53, https://.../dns-query or tls://host:853.
	Resolver string `json:"resolver"`
	// SocksUser and SocksPass log in to the server's SOCKS5 proxy.
	SocksUser string `json:"socks_user,omitempty"`
	SocksPass string `json:"socks_pass,omitempty"`
	// Resolvers are more resolvers, tried after Resolver when it fails,
	// and spread over at once when Parallel is set (plain UDP only).
	Resolvers []string `json:"resolvers,omitempty"`
	Parallel  bool     `json:"parallel,omitempty"`
	// MTU, when set below what the domain allows, keeps queries shorter:
	// some resolvers drop long names.
	MTU int `json:"mtu,omitempty"`
	// Dial, when set, reaches an https:// or tls:// resolver through
	// another hop (a chain). A udp:// resolver cannot go through one.
	Dial func(ctx context.Context, target string) (net.Conn, error) `json:"-"`

	multi bool
}

// Chainable reports whether a resolver can be reached through another hop.
func (o Options) Chainable() bool {
	for _, r := range append([]string{o.Resolver}, o.Resolvers...) {
		r = strings.TrimSpace(r)
		if strings.HasPrefix(r, "https://") || strings.HasPrefix(r, "tls://") {
			return true
		}
	}
	return false
}

// DefaultResolver is used when the user gives none.
const DefaultResolver = "udp://8.8.8.8:53"

// Configured reports whether a server is set.
func (o Options) Configured() bool { return o.Domain != "" && o.PubKey != "" }

func dnsNameCapacity(domain dns.Name) int {
	capacity := 255 - 1
	for _, label := range domain {
		capacity -= len(label) + 1
	}
	capacity = capacity * 63 / 64
	return capacity * 5 / 8
}

// Client is one dnstt session.
type Client struct {
	mu    sync.Mutex
	sess  *smux.Session
	kconn *kcp.UDPSession
	pconn net.PacketConn
	opts  Options
}

func transport(resolver string, dial func(ctx context.Context, target string) (net.Conn, error)) (net.Addr, net.PacketConn, error) {
	if resolver == "" {
		resolver = DefaultResolver
	}
	switch {
	case strings.HasPrefix(resolver, "https://"):
		rt := http.DefaultTransport.(*http.Transport).Clone()
		rt.Proxy = nil
		if dial != nil {
			rt.DialContext = func(ctx context.Context, _, addr string) (net.Conn, error) { return dial(ctx, addr) }
		}
		pc, err := NewHTTPPacketConn(rt, resolver, 32)
		return turbotunnel.DummyAddr{}, pc, err
	case strings.HasPrefix(resolver, "tls://"):
		addr := strings.TrimPrefix(resolver, "tls://")
		if _, _, err := net.SplitHostPort(addr); err != nil {
			addr = net.JoinHostPort(addr, "853")
		}
		dialTLS := (&tls.Dialer{}).DialContext
		if dial != nil {
			host, _, _ := net.SplitHostPort(addr)
			dialTLS = func(ctx context.Context, _, a string) (net.Conn, error) {
				c, err := dial(ctx, a)
				if err != nil {
					return nil, err
				}
				tc := tls.Client(c, &tls.Config{ServerName: host})
				if err := tc.HandshakeContext(ctx); err != nil {
					c.Close()
					return nil, err
				}
				return tc, nil
			}
		}
		pc, err := NewTLSPacketConn(addr, dialTLS)
		return turbotunnel.DummyAddr{}, pc, err
	default:
		if dial != nil {
			return nil, nil, errors.New("dnstt: a udp:// resolver cannot go through another hop; use https:// or tls://")
		}
		addr := strings.TrimPrefix(resolver, "udp://")
		if _, _, err := net.SplitHostPort(addr); err != nil {
			addr = net.JoinHostPort(addr, "53")
		}
		ra, err := net.ResolveUDPAddr("udp", addr)
		if err != nil {
			return nil, nil, err
		}
		pc, err := net.ListenUDP("udp", nil)
		return ra, pc, err
	}
}

// Connect opens the session and checks it with one stream.
func (c *Client) Connect(ctx context.Context, o Options) error {
	c.Close()
	if !o.Configured() {
		return errors.New("dnstt is not set up")
	}
	domain, err := dns.ParseName(strings.TrimSuffix(strings.TrimSpace(o.Domain), "."))
	if err != nil {
		return fmt.Errorf("dnstt: bad domain: %w", err)
	}
	pubkey, err := noise.DecodeKey(strings.TrimSpace(o.PubKey))
	if err != nil {
		return fmt.Errorf("dnstt: bad public key: %w", err)
	}
	mtu := dnsNameCapacity(domain) - 8 - 1 - numPadding - 1
	if mtu < 80 {
		return fmt.Errorf("dnstt: the domain %s is too long", o.Domain)
	}
	if o.MTU >= 60 && o.MTU < mtu {
		mtu = o.MTU
	}
	var (
		remote net.Addr
		pc     net.PacketConn
	)
	if o.multi {
		pc, err = newMultiUDP(o.Resolvers)
		remote = turbotunnel.DummyAddr{}
	} else {
		remote, pc, err = transport(o.Resolver, o.Dial)
	}
	if err != nil {
		return fmt.Errorf("dnstt: resolver: %w", err)
	}
	pconn := NewDNSPacketConn(pc, remote, domain)
	kconn, err := kcp.NewConn2(remote, nil, 0, 0, pconn)
	if err != nil {
		pconn.Close()
		return err
	}
	kconn.SetStreamMode(true)
	kconn.SetNoDelay(0, 0, 0, 1)
	kconn.SetWindowSize(turbotunnel.QueueSize/2, turbotunnel.QueueSize/2)
	kconn.SetMtu(mtu)
	type hs struct {
		rw  any
		err error
	}
	done := make(chan hs, 1)
	go func() {
		rw, err := noise.NewClient(kconn, pubkey)
		done <- hs{rw, err}
	}()
	var r hs
	select {
	case r = <-done:
	case <-ctx.Done():
		kconn.Close()
		pconn.Close()
		return errors.New("dnstt: the server did not answer")
	}
	if r.err != nil {
		kconn.Close()
		pconn.Close()
		return fmt.Errorf("dnstt: %w", r.err)
	}
	cfg := smux.DefaultConfig()
	cfg.Version = 2
	cfg.KeepAliveTimeout = 2 * time.Minute
	cfg.MaxStreamBuffer = 1 << 20
	sess, err := smux.Client(r.rw.(interface {
		Read([]byte) (int, error)
		Write([]byte) (int, error)
		Close() error
	}), cfg)
	if err != nil {
		kconn.Close()
		pconn.Close()
		return err
	}
	c.mu.Lock()
	c.sess, c.kconn, c.pconn, c.opts = sess, kconn, pconn, o
	c.mu.Unlock()
	return nil
}

// Dial opens a stream and asks the server's SOCKS5 proxy for target.
func (c *Client) Dial(ctx context.Context, target string) (net.Conn, error) {
	c.mu.Lock()
	sess, o := c.sess, c.opts
	c.mu.Unlock()
	if sess == nil || sess.IsClosed() {
		return nil, errors.New("dnstt is not connected")
	}
	st, err := sess.OpenStream()
	if err != nil {
		return nil, err
	}
	conn := &streamConn{Stream: st}
	if dl, ok := ctx.Deadline(); ok {
		_ = conn.SetDeadline(dl)
	} else {
		_ = conn.SetDeadline(time.Now().Add(60 * time.Second))
	}
	if err := socks.Handshake(conn, target, o.SocksUser, o.SocksPass); err != nil {
		_ = conn.Close()
		return nil, err
	}
	_ = conn.SetDeadline(time.Time{})
	return conn, nil
}

// streamConn is a smux stream as a net.Conn.
type streamConn struct{ *smux.Stream }

func (s *streamConn) LocalAddr() net.Addr  { return turbotunnel.DummyAddr{} }
func (s *streamConn) RemoteAddr() net.Addr { return turbotunnel.DummyAddr{} }

// Close ends the session.
func (c *Client) Close() {
	c.mu.Lock()
	sess, k, p := c.sess, c.kconn, c.pconn
	c.sess, c.kconn, c.pconn = nil, nil, nil
	c.mu.Unlock()
	if sess != nil {
		_ = sess.Close()
	}
	if k != nil {
		_ = k.Close()
	}
	if p != nil {
		_ = p.Close()
	}
}
