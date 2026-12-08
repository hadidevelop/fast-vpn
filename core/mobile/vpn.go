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
	"github.com/armanlife/arman-vpn-client/core/internal/masque"
	"github.com/armanlife/arman-vpn-client/core/internal/netstack"
	"github.com/armanlife/arman-vpn-client/core/internal/service"
	"github.com/armanlife/arman-vpn-client/core/internal/tun"
	"github.com/armanlife/arman-vpn-client/core/internal/wgwarp"
)

// The phone's VPN: Android's TUN file descriptor goes into the gVisor stack
// (internal/netstack) in this process, and each flow goes to Mozilla's proxy
// through the daemon (Firefox mode) or through WARP's WireGuard tunnel (WARP
// mode, or over MASQUE in MASQUE mode). Auto tries MASQUE, then WARP, then
// Firefox. The app passes the descriptor over a Unix socket (fdpass.go).

// Modes.
const (
	ModeFirefox = "firefox"
	ModeWarp    = "warp"
	ModeMasque  = "masque"
	ModeAuto    = "auto"
)

// How long each step may take to connect.
const (
	warpConnectTime   = 90 * time.Second
	masqueConnectTime = 80 * time.Second
	autoMasqueTime    = 55 * time.Second
	autoWarpTime      = 35 * time.Second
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

var (
	masqueOnce   sync.Once
	masqueEngine *masque.Engine
)

// masqueFor is the MASQUE engine, its identity in the data folder.
func masqueFor(dir string) *masque.Engine {
	masqueOnce.Do(func() {
		masqueEngine = &masque.Engine{Dir: filepath.Join(dir, "masque"), Small: netstack.SmallDevice()}
	})
	return masqueEngine
}

// tunnelDialer is a WARP or MASQUE tunnel.
type tunnelDialer interface {
	DialTCP(ctx context.Context, dst netip.AddrPort) (net.Conn, error)
	DialUDP(dst netip.AddrPort) (net.Conn, error)
}

type vpnSession struct {
	mode    string
	auto    bool
	fd      int
	file    *os.File
	stack   *netstack.Stack
	traffic netstack.Traffic
	fake    *tun.FakeDNS
	warp    *wgwarp.Engine
	masque  *masque.Engine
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

// StartVPN runs the VPN on fd (which it then owns) in mode.
func StartVPN(fd int, mtu int, mode string) error {
	return startVPN(fd, tunRequest{Mode: mode, MTU: mtu, Firefox: true})
}

// startVPN runs the VPN as the app asked. In WARP, MASQUE and Auto it
// returns once a tunnel is connected or every way failed; in Firefox mode
// once the stack runs (the proxy connects on the first flow).
func startVPN(fd int, req tunRequest) error {
	mode, mtu := req.Mode, req.MTU
	if !netstack.Available {
		_ = closeFD(fd)
		return errors.New("this build has no TUN stack (with_gvisor)")
	}
	switch mode {
	case ModeWarp, ModeMasque, ModeAuto:
	default:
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
	if req.Masque != nil {
		if err := masqueFor(runDir).SetOptions(*req.Masque); err != nil {
			cancel()
			_ = s.file.Close()
			return err
		}
	}
	if err := s.connect(d, req.Firefox); err != nil {
		cancel()
		_ = s.file.Close()
		return err
	}
	var h netstack.Handler = &tunnelHandler{s: s}
	if s.mode == ModeFirefox {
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
		s.closeTunnels()
		_ = s.file.Close()
		return err
	}
	s.stack = st
	vpnMu.Lock()
	vpnCur = s
	vpnMu.Unlock()
	go s.monitor()
	logx.Info("VPN started mode=%s auto=%t mtu=%d", s.mode, s.auto, mtu)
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
	s.closeTunnels()
	_ = s.file.Close()
	logx.Info("VPN stopped mode=%s", s.mode)
}

// connect brings up the session's path. Auto tries MASQUE (HTTP/2 on
// IPv6, HTTP/2 on IPv4 with another name, HTTP/3), then WARP over
// WireGuard, then Firefox when an account is there, and keeps the first
// that works as the session's mode.
func (s *vpnSession) connect(d *service.Daemon, firefox bool) error {
	switch s.mode {
	case ModeWarp:
		return s.connectWarp(warpConnectTime)
	case ModeMasque:
		return s.connectMasque(masqueConnectTime, nil)
	case ModeAuto:
		s.auto = true
		h2, h3 := masque.AutoAttempts(masqueFor(runDir).Options().SNI)
		errM := s.connectMasque(autoMasqueTime, append(h2, h3...))
		if errM == nil {
			s.mode = ModeMasque
			return nil
		}
		if s.ctx.Err() != nil {
			return errM
		}
		errW := s.connectWarp(autoWarpTime)
		if errW == nil {
			s.mode = ModeWarp
			return nil
		}
		if !firefox || s.ctx.Err() != nil {
			return fmt.Errorf("MASQUE: %v; WARP: %v", errM, errW)
		}
		logx.Info("VPN auto: MASQUE and WARP failed, using Firefox")
		s.mode = ModeFirefox
	}
	s.fake = tun.NewMobileFakeDNS()
	d.Connect()
	return nil
}

func (s *vpnSession) connectWarp(limit time.Duration) error {
	e := warpFor(runDir)
	ctx, cancel := context.WithTimeout(s.ctx, limit)
	defer cancel()
	if err := e.Connect(ctx); err != nil {
		return err
	}
	s.warp = e
	return nil
}

func (s *vpnSession) connectMasque(limit time.Duration, attempts []masque.Attempt) error {
	e := masqueFor(runDir)
	ctx, cancel := context.WithTimeout(s.ctx, limit)
	defer cancel()
	var err error
	if attempts != nil {
		err = e.ConnectWith(ctx, attempts)
	} else {
		err = e.Connect(ctx)
	}
	if err != nil {
		e.Close()
		return err
	}
	s.masque = e
	return nil
}

func (s *vpnSession) closeTunnels() {
	if s.warp != nil {
		s.warp.Close()
	}
	if s.masque != nil {
		s.masque.Close()
	}
}

// tunnel is the connected WARP or MASQUE tunnel, or nil.
func (s *vpnSession) tunnel() tunnelDialer {
	switch {
	case s.mode == ModeWarp && s.warp != nil:
		if t := s.warp.Tunnel(); t != nil {
			return t
		}
	case s.mode == ModeMasque && s.masque != nil:
		if t := s.masque.Tunnel(); t != nil {
			return t
		}
	}
	return nil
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
	case ModeMasque:
		ctx, cancel := context.WithTimeout(s.ctx, masqueConnectTime)
		defer cancel()
		if err := s.masque.Connect(ctx); err != nil {
			s.setState(StateReconnecting, err.Error())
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
	case ModeWarp, ModeMasque:
		t := s.tunnel()
		if t == nil {
			return 0, errTunnelDown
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
	Auto      bool   `json:"auto,omitempty"`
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
		Mode: s.mode, Auto: s.auto, State: st, Error: msg, PingMS: s.ping.Load(),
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

// tunnelHandler carries flows through WARP or MASQUE; DNS goes through
// the tunnel as UDP.
type tunnelHandler struct{ s *vpnSession }

var errTunnelDown = errors.New("the tunnel is not connected")

func (h *tunnelHandler) DialTCP(ctx context.Context, _, dst netip.AddrPort) (net.Conn, error) {
	t := h.s.tunnel()
	if t == nil {
		return nil, errTunnelDown
	}
	return t.DialTCP(ctx, dst)
}

func (h *tunnelHandler) DialUDP(_ context.Context, _, dst netip.AddrPort) (netstack.PacketConn, error) {
	t := h.s.tunnel()
	if t == nil {
		return nil, errTunnelDown
	}
	c, err := t.DialUDP(dst)
	if err != nil {
		return nil, err
	}
	return connPacket{c}, nil
}

func (h *tunnelHandler) DNS([]byte) ([]byte, error) { return nil, netstack.ErrNoDNS }

type connPacket struct{ net.Conn }

func (c connPacket) ReadPacket(p []byte) (int, error) { return c.Read(p) }
func (c connPacket) WritePacket(p []byte) error {
	_, err := c.Write(p)
	return err
}

// tunnelResolver looks names up through the session's tunnel, for shared
// connections.
func tunnelResolver(s *vpnSession) *net.Resolver {
	return &net.Resolver{
		PreferGo: true,
		Dial: func(ctx context.Context, _, _ string) (net.Conn, error) {
			t := s.tunnel()
			if t == nil {
				return nil, errTunnelDown
			}
			return t.DialUDP(netip.MustParseAddrPort("1.1.1.1:53"))
		},
	}
}

// dialTunnel connects to host:port through the session's tunnel, looking
// the name up there.
func dialTunnel(ctx context.Context, s *vpnSession, target string) (net.Conn, error) {
	t := s.tunnel()
	if t == nil {
		return nil, errTunnelDown
	}
	host, port, err := net.SplitHostPort(target)
	if err != nil {
		return nil, err
	}
	ap, err := netip.ParseAddrPort(target)
	if err != nil {
		addrs, err := tunnelResolver(s).LookupNetIP(ctx, "ip4", host)
		if err != nil || len(addrs) == 0 {
			return nil, fmt.Errorf("looking up %s through the tunnel failed", host)
		}
		ap, err = netip.ParseAddrPort(net.JoinHostPort(addrs[0].String(), port))
		if err != nil {
			return nil, err
		}
	}
	return t.DialTCP(ctx, ap)
}
