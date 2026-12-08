package masque

import (
	"bufio"
	"context"
	"crypto/ecdsa"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	connectip "github.com/Diniboy1123/connect-ip-go"
	"github.com/quic-go/quic-go"
	"github.com/quic-go/quic-go/http3"
	"github.com/yosida95/uritemplate/v3"
	"golang.org/x/net/http2"

	"github.com/armanlife/arman-vpn-client/core/internal/ipstack"
	"github.com/armanlife/arman-vpn-client/core/internal/logx"
)

// MTU of the tunnel's packets, as WARP's own client uses.
const MTU = 1280

// connectURI is the CONNECT-IP target WARP's gateways expect.
const connectURI = "https://cloudflareaccess.com"

var template = uritemplate.MustNew(connectURI)

// session is one CONNECT-IP connection.
type session struct {
	ip     *connectip.Conn
	closer func()
}

func (s *session) close() {
	_ = s.ip.Close()
	if s.closer != nil {
		s.closer()
	}
}

// DialTCPFunc opens the TCP connection HTTP/2 runs on; nil dials directly.
type DialTCPFunc func(ctx context.Context, addr netip.AddrPort) (net.Conn, error)

func tlsConfig(id *Identity, sni string, h2 bool) (*tls.Config, error) {
	key, err := id.privateKey()
	if err != nil {
		return nil, err
	}
	peer, err := id.peerKey()
	if err != nil {
		return nil, err
	}
	cert, err := clientCert(key)
	if err != nil {
		return nil, err
	}
	proto := http3.NextProtoH3
	if h2 {
		proto = "h2"
	}
	return &tls.Config{
		Certificates: []tls.Certificate{{Certificate: cert, PrivateKey: key}},
		ServerName:   sni,
		NextProtos:   []string{proto},
		// The name is not the gateway's, so the chain is not checked; the
		// gateway's key is pinned instead.
		InsecureSkipVerify: true,
		VerifyPeerCertificate: func(raw [][]byte, _ [][]*x509.Certificate) error {
			if len(raw) == 0 {
				return errors.New("MASQUE: the gateway sent no certificate")
			}
			c, err := x509.ParseCertificate(raw[0])
			if err != nil {
				return err
			}
			k, ok := c.PublicKey.(*ecdsa.PublicKey)
			if !ok || !k.Equal(peer) {
				return errors.New("MASQUE: the gateway's key is not WARP's")
			}
			return nil
		},
	}, nil
}

// dialSession opens a CONNECT-IP session to ep the attempt's way.
func dialSession(ctx context.Context, id *Identity, ep netip.AddrPort, a Attempt, dialTCP DialTCPFunc) (*session, error) {
	cfg, err := tlsConfig(id, a.SNI, a.HTTP2)
	if err != nil {
		return nil, err
	}
	headers := http.Header{"User-Agent": []string{""}}
	// The session lives on after ctx (which bounds only the dial): the
	// request stream is tied to the context it was opened with.
	sctx, scancel := context.WithCancel(context.Background())
	stop := context.AfterFunc(ctx, scancel)
	var s *session
	if a.HTTP2 {
		s, err = dialH2(sctx, cfg, ep, headers, dialTCP)
	} else {
		s, err = dialH3(sctx, cfg, ep, headers)
	}
	if !stop() || err != nil {
		scancel()
		if err == nil {
			s.close()
			err = ctx.Err()
		}
		return nil, err
	}
	closer := s.closer
	s.closer = func() {
		if closer != nil {
			closer()
		}
		scancel()
	}
	return s, nil
}

func dialH2(ctx context.Context, cfg *tls.Config, ep netip.AddrPort, headers http.Header, dialTCP DialTCPFunc) (*session, error) {
	if dialTCP == nil {
		dialTCP = func(ctx context.Context, addr netip.AddrPort) (net.Conn, error) {
			var d net.Dialer
			return d.DialContext(ctx, "tcp", addr.String())
		}
	}
	tr := &http2.Transport{
		ReadIdleTimeout: 25 * time.Second,
		PingTimeout:     10 * time.Second,
		DialTLSContext: func(ctx context.Context, _, _ string, _ *tls.Config) (net.Conn, error) {
			c, err := dialTCP(ctx, ep)
			if err != nil {
				return nil, err
			}
			tc := tls.Client(c, cfg)
			if err := tc.HandshakeContext(ctx); err != nil {
				_ = c.Close()
				return nil, err
			}
			return tc, nil
		},
	}
	h := headers.Clone()
	h.Set("cf-connect-proto", "cf-connect-ip")
	h.Set("pq-enabled", "false")
	ip, rsp, err := connectip.DialH2(ctx, &http.Client{Transport: tr}, template, h)
	if err != nil {
		tr.CloseIdleConnections()
		return nil, explain(err)
	}
	if rsp != nil && rsp.StatusCode != http.StatusOK {
		_ = ip.Close()
		tr.CloseIdleConnections()
		return nil, fmt.Errorf("MASQUE: the gateway answered %s", rsp.Status)
	}
	return &session{ip: ip, closer: tr.CloseIdleConnections}, nil
}

func dialH3(ctx context.Context, cfg *tls.Config, ep netip.AddrPort, headers http.Header) (*session, error) {
	laddr := &net.UDPAddr{IP: net.IPv4zero}
	if ep.Addr().Is6() && !ep.Addr().Is4In6() {
		laddr = &net.UDPAddr{IP: net.IPv6zero}
	}
	udp, err := net.ListenUDP("udp", laddr)
	if err != nil {
		return nil, err
	}
	// Without 20-byte connection IDs the gateway sometimes closes the
	// connection with PROTOCOL_VIOLATION.
	qt := &quic.Transport{Conn: udp, ConnectionIDLength: 20}
	qc, err := qt.Dial(ctx, net.UDPAddrFromAddrPort(ep), cfg, &quic.Config{
		EnableDatagrams: true,
		KeepAlivePeriod: 25 * time.Second,
		MaxIdleTimeout:  60 * time.Second,
	})
	if err != nil {
		_ = udp.Close()
		return nil, explain(err)
	}
	tr := &http3.Transport{
		EnableDatagrams: true,
		// SETTINGS_H3_DATAGRAM_00, which WARP's own client still sends.
		AdditionalSettings: map[uint64]uint64{0x276: 1},
		DisableCompression: true,
	}
	ip, rsp, err := connectip.Dial(ctx, tr.NewClientConn(qc), template, "cf-connect-ip", headers, true)
	closeAll := func() {
		_ = tr.Close()
		_ = qc.CloseWithError(0, "")
		_ = udp.Close()
	}
	if err != nil {
		closeAll()
		return nil, explain(err)
	}
	if rsp != nil && rsp.StatusCode != http.StatusOK {
		_ = ip.Close()
		closeAll()
		return nil, fmt.Errorf("MASQUE: the gateway answered %s", rsp.Status)
	}
	return &session{ip: ip, closer: closeAll}, nil
}

func explain(err error) error {
	if strings.Contains(err.Error(), "access denied") {
		return errors.New("MASQUE: the gateway refused this device's key")
	}
	return fmt.Errorf("MASQUE: %w", err)
}

// Tunnel is a running MASQUE tunnel: the session, reopened when it drops,
// and the stack the core dials through.
type Tunnel struct {
	id       *Identity
	endpoint netip.AddrPort
	attempt  Attempt
	dialTCP  DialTCPFunc
	stack    *ipstack.Stack
	ctx      context.Context
	cancel   context.CancelFunc

	mu      sync.Mutex
	cur     *session
	changed chan struct{} // closed and replaced when cur changes
	lastErr string
	since   atomic.Int64
}

// Open connects to ep and starts the tunnel; it fails if the first
// session cannot be opened.
func Open(ctx context.Context, id *Identity, ep netip.AddrPort, a Attempt, small bool, dialTCP DialTCPFunc) (*Tunnel, error) {
	if !ipstack.Available {
		return nil, ipstack.ErrNoStack
	}
	addrs := id.Addresses()
	if len(addrs) == 0 {
		return nil, errors.New("MASQUE: the identity has no address")
	}
	s, err := dialSession(ctx, id, ep, a, dialTCP)
	if err != nil {
		return nil, err
	}
	st, err := ipstack.New(addrs, MTU, small)
	if err != nil {
		s.close()
		return nil, err
	}
	tctx, cancel := context.WithCancel(context.Background())
	t := &Tunnel{id: id, endpoint: ep, attempt: a, dialTCP: dialTCP, stack: st, ctx: tctx, cancel: cancel, changed: make(chan struct{})}
	t.setSession(s)
	go t.outbound()
	go t.supervise()
	return t, nil
}

func (t *Tunnel) setSession(s *session) {
	t.mu.Lock()
	old := t.cur
	t.cur = s
	close(t.changed)
	t.changed = make(chan struct{})
	if s != nil {
		t.since.Store(time.Now().Unix())
	}
	t.mu.Unlock()
	if old != nil && old != s {
		old.close()
	}
}

func (t *Tunnel) session() (*session, chan struct{}) {
	t.mu.Lock()
	defer t.mu.Unlock()
	return t.cur, t.changed
}

// outbound moves the stack's packets into the current session.
func (t *Tunnel) outbound() {
	buf := make([]byte, MTU+64)
	for {
		n := t.stack.ReadOutbound(t.ctx, buf)
		if n == 0 {
			if t.ctx.Err() != nil {
				return
			}
			continue
		}
		s, _ := t.session()
		if s == nil {
			continue
		}
		icmp, err := s.ip.WritePacket(buf[:n])
		if err != nil {
			continue
		}
		if len(icmp) > 0 {
			t.stack.Inject(icmp)
		}
	}
}

// supervise reads each session's packets into the stack and opens a new
// session when one ends.
func (t *Tunnel) supervise() {
	buf := make([]byte, 65536)
	pause := time.Second
	for t.ctx.Err() == nil {
		s, _ := t.session()
		if s == nil {
			rctx, cancel := context.WithTimeout(t.ctx, 20*time.Second)
			ns, err := dialSession(rctx, t.id, t.endpoint, t.attempt, t.dialTCP)
			cancel()
			if err != nil {
				t.mu.Lock()
				t.lastErr = err.Error()
				t.mu.Unlock()
				logx.Debug("MASQUE: reconnecting failed err=%s", logx.Err(err))
				select {
				case <-t.ctx.Done():
					return
				case <-time.After(pause):
				}
				pause = min(2*pause, 15*time.Second)
				continue
			}
			pause = time.Second
			t.setSession(ns)
			logx.Info("MASQUE: reconnected endpoint=%s", t.endpoint)
			continue
		}
		for {
			n, err := s.ip.ReadPacket(buf, true)
			if err != nil {
				if t.ctx.Err() != nil {
					return
				}
				var ce *connectip.CloseError
				if t.attempt.HTTP2 || errors.As(err, &ce) || errors.Is(err, net.ErrClosed) || errors.Is(err, io.EOF) {
					logx.Info("MASQUE: the session ended err=%s", logx.Err(err))
					t.mu.Lock()
					if t.cur == s {
						t.cur = nil
						t.lastErr = err.Error()
					}
					t.mu.Unlock()
					s.close()
					break
				}
				continue
			}
			t.stack.Inject(buf[:n])
		}
	}
}

// Endpoint is the gateway in use.
func (t *Tunnel) Endpoint() netip.AddrPort { return t.endpoint }

// Attempt is the way the tunnel connected.
func (t *Tunnel) Attempt() Attempt { return t.attempt }

// Up reports whether a session is open now.
func (t *Tunnel) Up() bool {
	s, _ := t.session()
	return s != nil
}

// LastError is why the last session ended or failed.
func (t *Tunnel) LastError() string {
	t.mu.Lock()
	defer t.mu.Unlock()
	return t.lastErr
}

// DialTCP connects to dst through the tunnel.
func (t *Tunnel) DialTCP(ctx context.Context, dst netip.AddrPort) (net.Conn, error) {
	return t.stack.DialTCP(ctx, dst)
}

// DialUDP opens a UDP flow to dst through the tunnel.
func (t *Tunnel) DialUDP(dst netip.AddrPort) (net.Conn, error) {
	return t.stack.DialUDP(dst)
}

// Redial ends the current session, so that a new one is opened at once
// (supervise), on the network the device has now; the tunnel and its
// stack stay, and so do the connections through it that survive the gap.
func (t *Tunnel) Redial() {
	if s, _ := t.session(); s != nil {
		s.close()
	}
}

// Close ends the tunnel.
func (t *Tunnel) Close() {
	t.cancel()
	t.setSession(nil)
	t.stack.Close()
}

// The check: Cloudflare's resolver answers plain HTTP with a short page.
var checkAddr = netip.MustParseAddrPort("1.1.1.1:80")

// Check fetches a small page through the tunnel and returns how long it
// took: it proves packets flow both ways, not just that a session opened.
func Check(ctx context.Context, dial func(ctx context.Context, dst netip.AddrPort) (net.Conn, error)) (time.Duration, error) {
	start := time.Now()
	c, err := dial(ctx, checkAddr)
	if err != nil {
		return 0, err
	}
	defer c.Close()
	if dl, ok := ctx.Deadline(); ok {
		_ = c.SetDeadline(dl)
	}
	if _, err := io.WriteString(c, "GET /cdn-cgi/trace HTTP/1.1\r\nHost: one.one.one.one\r\nUser-Agent: curl/8.5.0\r\nConnection: close\r\n\r\n"); err != nil {
		return 0, err
	}
	resp, err := http.ReadResponse(bufio.NewReader(c), nil)
	if err != nil {
		return 0, err
	}
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
	resp.Body.Close()
	if resp.StatusCode >= 500 {
		return 0, fmt.Errorf("check page answered %d", resp.StatusCode)
	}
	return time.Since(start), nil
}
