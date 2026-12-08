package mobile

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"os"
	"path/filepath"
	"sync"
	"sync/atomic"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/logx"
	"github.com/armanlife/arman-vpn-client/core/internal/netstack"
	"github.com/armanlife/arman-vpn-client/core/internal/service"
	"github.com/armanlife/arman-vpn-client/core/internal/tun"
	"github.com/armanlife/arman-vpn-client/core/internal/wgwarp"
)

// The phone's VPN: Android's TUN file descriptor goes into the gVisor stack
// (internal/netstack) in this process, and each flow goes to Mozilla's proxy
// through the daemon (Firefox mode) or through WARP's WireGuard tunnel (WARP
// mode). The app passes the descriptor over a Unix socket (fdpass.go).

// Modes.
const (
	ModeFirefox = "firefox"
	ModeWarp    = "warp"
)

// VPN states.
const (
	StateOff          = "off"
	StateConnecting   = "connecting"
	StateConnected    = "connected"
	StateReconnecting = "reconnecting"
	StateFailed       = "failed"
)

// probeEvery spaces the checks of a running VPN; probeFails failed checks
// in a row reconnect it.
const (
	probeEvery = 20 * time.Second
	probeFails = 3
)

var (
	warpOnce   sync.Once
	warpEngine *wgwarp.Engine
)

// warpFor is the WARP engine, its identity in the data folder.
func warpFor(dir string) *wgwarp.Engine {
	warpOnce.Do(func() {
		warpEngine = &wgwarp.Engine{Dir: filepath.Join(dir, "warp-wg"), Small: netstack.SmallDevice()}
	})
	return warpEngine
}

type vpnSession struct {
	mode    string
	fd      int
	file    *os.File
	stack   *netstack.Stack
	traffic netstack.Traffic
	fake    *tun.FakeDNS
	warp    *wgwarp.Engine
	ctx     context.Context
	cancel  context.CancelFunc
	started time.Time

	state   atomic.Value // string
	errText atomic.Value // string
	ping    atomic.Int64
	down    atomic.Int64
	up      atomic.Int64
}

var (
	vpnMu  sync.Mutex
	vpnCur *vpnSession
)

func (s *vpnSession) setState(state, msg string) {
	s.state.Store(state)
	s.errText.Store(msg)
}

func (s *vpnSession) stateText() (string, string) {
	st, _ := s.state.Load().(string)
	msg, _ := s.errText.Load().(string)
	return st, msg
}

func daemon() *service.Daemon {
	mu.Lock()
	defer mu.Unlock()
	return running
}

// StartVPN runs the VPN on fd (which it then owns) in mode. In WARP mode
// it returns once WARP is connected or failed; in Firefox mode once the
// stack runs (the proxy connects on the first flow).
func StartVPN(fd int, mtu int, mode string) error {
	if !netstack.Available {
		_ = closeFD(fd)
		return errors.New("this build has no TUN stack (with_gvisor)")
	}
	if mode != ModeWarp {
		mode = ModeFirefox
	}
	d := daemon()
	if d == nil {
		_ = closeFD(fd)
		return errors.New("the core does not run")
	}
	StopVPN()
	ctx, cancel := context.WithCancel(context.Background())
	s := &vpnSession{mode: mode, fd: fd, ctx: ctx, cancel: cancel, started: time.Now()}
	s.file = os.NewFile(uintptr(fd), "tun")
	s.setState(StateConnecting, "")
	var h netstack.Handler
	switch mode {
	case ModeWarp:
		s.warp = warpFor(runDir)
		cctx, ccancel := context.WithTimeout(ctx, 90*time.Second)
		err := s.warp.Connect(cctx)
		ccancel()
		if err != nil {
			cancel()
			_ = s.file.Close()
			return err
		}
		h = &warpHandler{s: s}
	default:
		s.fake = tun.NewMobileFakeDNS()
		d.Connect()
		h = &firefoxHandler{s: s}
	}
	if mtu <= 0 {
		mtu = 1500
	}
	st, err := netstack.Start(netstack.Options{
		FD:      fd,
		MTU:     mtu,
		Handler: h,
		Small:   netstack.SmallDevice(),
		Traffic: &s.traffic,
	})
	if err != nil {
		cancel()
		if s.warp != nil {
			s.warp.Close()
		}
		_ = s.file.Close()
		return err
	}
	s.stack = st
	vpnMu.Lock()
	vpnCur = s
	vpnMu.Unlock()
	go s.monitor()
	logx.Info("VPN started mode=%s mtu=%d", mode, mtu)
	return nil
}

// StopVPN stops the VPN and closes its descriptor.
func StopVPN() {
	vpnMu.Lock()
	s := vpnCur
	vpnCur = nil
	vpnMu.Unlock()
	if s == nil {
		return
	}
	s.cancel()
	if s.stack != nil {
		s.stack.Close()
	}
	if s.warp != nil {
		s.warp.Close()
	}
	_ = s.file.Close()
	logx.Info("VPN stopped mode=%s", s.mode)
}

func currentVPN() *vpnSession {
	vpnMu.Lock()
	defer vpnMu.Unlock()
	return vpnCur
}

// monitor measures the speed each second and checks the path, reconnecting
// after probeFails failures in a row.
func (s *vpnSession) monitor() {
	tick := time.NewTicker(time.Second)
	defer tick.Stop()
	var lastUp, lastDown int64
	nextProbe := time.Now()
	fails := 0
	for {
		select {
		case <-s.ctx.Done():
			return
		case <-tick.C:
		}
		up, down := s.traffic.Up.Load(), s.traffic.Down.Load()
		s.up.Store(up - lastUp)
		s.down.Store(down - lastDown)
		lastUp, lastDown = up, down
		if time.Now().Before(nextProbe) {
			continue
		}
		ms, err := s.probe()
		if err == nil {
			fails = 0
			s.ping.Store(ms)
			s.setState(StateConnected, "")
			nextProbe = time.Now().Add(probeEvery)
			continue
		}
		fails++
		s.ping.Store(-1)
		nextProbe = time.Now().Add(5 * time.Second)
		if st, _ := s.stateText(); st == StateConnecting && time.Since(s.started) < time.Minute {
			continue
		}
		if fails < probeFails {
			continue
		}
		fails = 0
		s.setState(StateReconnecting, err.Error())
		logx.Warn("VPN: the path failed %d checks; reconnecting mode=%s err=%s", probeFails, s.mode, logx.Err(err))
		s.reconnect()
	}
}

func (s *vpnSession) reconnect() {
	switch s.mode {
	case ModeWarp:
		ctx, cancel := context.WithTimeout(s.ctx, 90*time.Second)
		defer cancel()
		if _, err := s.warp.Scan(ctx); err == nil {
			if err := s.warp.Connect(ctx); err != nil {
				s.setState(StateReconnecting, err.Error())
			}
		}
	default:
		if d := daemon(); d != nil {
			if !d.IsOn() {
				d.Connect()
			} else {
				d.RetryNow()
			}
		}
	}
}

// The check: Cloudflare's resolver answers plain HTTP with a short page.
const (
	probeHost = "one.one.one.one"
	probeAddr = "1.1.1.1:80"
	probePath = "/cdn-cgi/trace"
)

// probe fetches a small page over the VPN's own path and returns how long
// it took.
func (s *vpnSession) probe() (int64, error) {
	ctx, cancel := context.WithTimeout(s.ctx, 10*time.Second)
	defer cancel()
	start := time.Now()
	var c net.Conn
	var err error
	switch s.mode {
	case ModeWarp:
		t := s.warp.Tunnel()
		if t == nil {
			return 0, errors.New("WARP is not connected")
		}
		c, err = t.DialTCP(ctx, netip.MustParseAddrPort(probeAddr))
	default:
		d := daemon()
		if d == nil {
			return 0, errors.New("the core does not run")
		}
		c, err = d.DialTunnel(net.JoinHostPort(probeHost, "80"), "probe")
	}
	if err != nil {
		return 0, err
	}
	defer c.Close()
	if dl, ok := ctx.Deadline(); ok {
		_ = c.SetDeadline(dl)
	}
	if _, err := fmt.Fprintf(c, "GET %s HTTP/1.1\r\nHost: %s\r\nUser-Agent: curl/8.5.0\r\nConnection: close\r\n\r\n", probePath, probeHost); err != nil {
		return 0, err
	}
	resp, err := http.ReadResponse(bufio.NewReader(c), nil)
	if err != nil {
		return 0, err
	}
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
	resp.Body.Close()
	// Any answer proves the path; port 80 there redirects to HTTPS.
	if resp.StatusCode >= 500 {
		return 0, fmt.Errorf("check page answered %d", resp.StatusCode)
	}
	return max(time.Since(start).Milliseconds(), 1), nil
}

// VPNStatus is the VPN's state for the app.
type VPNStatus struct {
	Mode      string `json:"mode"`
	State     string `json:"state"`
	Error     string `json:"error,omitempty"`
	PingMS    int64  `json:"ping_ms"`
	Down      int64  `json:"down"`
	Up        int64  `json:"up"`
	TotalDown int64  `json:"total_down"`
	TotalUp   int64  `json:"total_up"`
	Since     int64  `json:"since,omitempty"`
}

// Status is the running VPN's state, or off.
func Status() VPNStatus {
	s := currentVPN()
	if s == nil {
		return VPNStatus{State: StateOff}
	}
	st, msg := s.stateText()
	return VPNStatus{
		Mode: s.mode, State: st, Error: msg, PingMS: s.ping.Load(),
		Down: s.down.Load(), Up: s.up.Load(),
		TotalDown: s.traffic.Down.Load(), TotalUp: s.traffic.Up.Load(),
		Since: s.started.Unix(),
	}
}

// firefoxHandler carries flows to Mozilla's proxy through the daemon.
type firefoxHandler struct{ s *vpnSession }

var errForgotten = errors.New("a DNS answer from before the VPN restarted")

func (h *firefoxHandler) DialTCP(_ context.Context, src, dst netip.AddrPort) (net.Conn, error) {
	target, ok := h.s.fake.Target(dst)
	if !ok {
		return nil, errForgotten
	}
	d := daemon()
	if d == nil {
		return nil, errors.New("the core does not run")
	}
	return d.DialTunnel(target, src.Addr().String())
}

func (h *firefoxHandler) DialUDP(_ context.Context, src, dst netip.AddrPort) (netstack.PacketConn, error) {
	target, ok := h.s.fake.Target(dst)
	if !ok {
		return nil, errForgotten
	}
	d := daemon()
	if d == nil {
		return nil, errors.New("the core does not run")
	}
	return d.DialTunnelUDP(target, src.Addr().String())
}

func (h *firefoxHandler) DNS(q []byte) ([]byte, error) { return h.s.fake.Answer(q) }

// warpHandler carries flows through WARP; DNS goes through it as UDP.
type warpHandler struct{ s *vpnSession }

var errWarpDown = errors.New("WARP is not connected")

func (h *warpHandler) DialTCP(ctx context.Context, _, dst netip.AddrPort) (net.Conn, error) {
	t := h.s.warp.Tunnel()
	if t == nil {
		return nil, errWarpDown
	}
	return t.DialTCP(ctx, dst)
}

func (h *warpHandler) DialUDP(_ context.Context, _, dst netip.AddrPort) (netstack.PacketConn, error) {
	t := h.s.warp.Tunnel()
	if t == nil {
		return nil, errWarpDown
	}
	c, err := t.DialUDP(dst)
	if err != nil {
		return nil, err
	}
	return connPacket{c}, nil
}

func (h *warpHandler) DNS([]byte) ([]byte, error) { return nil, netstack.ErrNoDNS }

type connPacket struct{ net.Conn }

func (c connPacket) ReadPacket(p []byte) (int, error) { return c.Read(p) }
func (c connPacket) WritePacket(p []byte) error {
	_, err := c.Write(p)
	return err
}

// warpResolver looks names up through WARP, for shared connections.
func warpResolver(e *wgwarp.Engine) *net.Resolver {
	return &net.Resolver{
		PreferGo: true,
		Dial: func(ctx context.Context, _, _ string) (net.Conn, error) {
			t := e.Tunnel()
			if t == nil {
				return nil, errWarpDown
			}
			return t.DialUDP(netip.MustParseAddrPort("1.1.1.1:53"))
		},
	}
}

// dialWarp connects to host:port through WARP, looking the name up there.
func dialWarp(ctx context.Context, e *wgwarp.Engine, target string) (net.Conn, error) {
	t := e.Tunnel()
	if t == nil {
		return nil, errWarpDown
	}
	host, port, err := net.SplitHostPort(target)
	if err != nil {
		return nil, err
	}
	ap, err := netip.ParseAddrPort(target)
	if err != nil {
		addrs, err := warpResolver(e).LookupNetIP(ctx, "ip4", host)
		if err != nil || len(addrs) == 0 {
			return nil, fmt.Errorf("looking up %s through WARP failed", host)
		}
		ap, err = netip.ParseAddrPort(net.JoinHostPort(addrs[0].String(), port))
		if err != nil {
			return nil, err
		}
	}
	return t.DialTCP(ctx, ap)
}
