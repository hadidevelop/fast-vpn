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
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/logx"
	"github.com/armanlife/arman-vpn-client/core/internal/masque"
	"github.com/armanlife/arman-vpn-client/core/internal/netstack"
	"github.com/armanlife/arman-vpn-client/core/internal/psiphon"
	"github.com/armanlife/arman-vpn-client/core/internal/service"
	"github.com/armanlife/arman-vpn-client/core/internal/tor"
	"github.com/armanlife/arman-vpn-client/core/internal/tun"
	"github.com/armanlife/arman-vpn-client/core/internal/wgwarp"
	"github.com/armanlife/arman-vpn-client/core/internal/xray"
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

// How long each step may take to connect. In Auto each MASQUE attempt
// has its own share (autoMasqueBudget), so a slow first way cannot use up
// the time of the others.
const (
	warpConnectTime   = 90 * time.Second
	masqueConnectTime = 80 * time.Second
	autoMasqueTime    = 95 * time.Second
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
	mode string
	// asked is the mode the app asked for; it never changes, so it can be
	// read while the session connects (Auto sets mode and auto then).
	asked   string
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

	pathMu sync.Mutex
	path   streamPath   // stream modes
	redo   func() error // reconnects the stream path
	step   atomic.Value // string: what Auto tries now
	won    atomic.Value // string: the Auto step that connected

	// names caches what shared devices looked up through the tunnel
	// (sharedial.go).
	names nameCache

	state   atomic.Value // string
	errText atomic.Value // string
	ping    atomic.Int64
	down    atomic.Int64
	up      atomic.Int64
}

var (
	vpnMu  sync.Mutex
	vpnCur *vpnSession
	// vpnPending is a session still connecting; StopVPN cancels it.
	vpnPending *vpnSession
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
	switch {
	case mode == ModeWarp, mode == ModeMasque, mode == ModeAuto, streamMode(mode):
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
	s := &vpnSession{mode: mode, asked: mode, fd: fd, ctx: ctx, cancel: cancel, started: time.Now()}
	s.file = os.NewFile(uintptr(fd), "tun")
	s.setState(StateConnecting, "")
	if req.Masque != nil {
		if err := masqueFor(runDir).SetOptions(*req.Masque); err != nil {
			cancel()
			_ = s.file.Close()
			return err
		}
	}
	vpnMu.Lock()
	vpnPending = s
	vpnMu.Unlock()
	err := s.connect(d, req)
	vpnMu.Lock()
	if vpnPending == s {
		vpnPending = nil
	}
	vpnMu.Unlock()
	if err == nil && ctx.Err() != nil {
		err = errors.New("stopped")
	}
	if err != nil {
		cancel()
		s.closeTunnels()
		_ = s.file.Close()
		return err
	}
	s.step.Store("")
	var h netstack.Handler = &tunnelHandler{s: s}
	switch {
	case s.mode == ModeFirefox:
		h = &firefoxHandler{s: s}
	case streamMode(s.mode):
		h = &streamHandler{s: s}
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
	if p := vpnPending; p != nil {
		vpnPending = nil
		p.cancel()
	}
	vpnMu.Unlock()
	if s == nil {
		return
	}
	vpnEndedAt.Store(time.Now().UnixNano())
	s.cancel()
	if s.stack != nil {
		s.stack.Close()
	}
	s.closeTunnels()
	_ = s.file.Close()
	logx.Info("VPN stopped mode=%s", s.mode)
}

// connect brings up the session's path. Auto tries MASQUE (HTTP/2 on
// IPv6, HTTP/2 on IPv4 with another name, HTTP/2 on IPv4 with the chosen
// name, HTTP/3), WARP over WireGuard, Xray (the best tested config),
// Psiphon, Tor over MASQUE, Tor with Snowflake or WebTunnel, dnstt and SSH
// when set up, then Firefox when an account is there, and keeps the
// first that works as the session's mode.
func (s *vpnSession) connect(d *service.Daemon, req tunRequest) error {
	switch {
	case s.mode == ModeWarp:
		return s.connectWarp(warpConnectTime)
	case s.mode == ModeMasque:
		return s.connectMasque(masqueConnectTime, nil, 0)
	case streamMode(s.mode):
		limits := map[string]time.Duration{ModeTor: torTime + 20*time.Second, ModeXray: xrayTime, ModePsiphon: psiphonTime, ModeDnstt: dnsttTime, ModeSSH: sshTime}
		over := req.Tor != nil && req.Tor.OverMasque
		limit := limits[s.mode]
		if req.Chain != nil && req.Chain.Outer != "" {
			if !chainOK(s.mode, req.Chain.Outer) {
				return fmt.Errorf("%s cannot go through %s", s.mode, req.Chain.Outer)
			}
			limit += chainOuterTime[req.Chain.Outer]
		}
		return s.openStream(s.mode, req, limit, over)
	case s.mode == ModeAuto:
		s.auto = true
		if err := s.connectAuto(req); err == nil || !req.Firefox || s.ctx.Err() != nil {
			return err
		}
		logx.Info("VPN auto: every tunnel failed, using Firefox")
		s.mode = ModeFirefox
	}
	s.fake = tun.NewMobileFakeDNS()
	d.Connect()
	return nil
}

// autoSkip makes Auto pass over steps (the smoke test checks the order).
var autoSkip = map[string]bool{}

type autoStep struct {
	name string
	mode string
	run  func() error
}

// autoSteps is Auto's order for this request.
func (s *vpnSession) autoSteps(req tunRequest) []autoStep {
	h2, h3 := masque.AutoAttempts(masqueFor(runDir).Options().SNI)
	steps := []autoStep{
		{"masque", ModeMasque, func() error { return s.connectMasque(autoMasqueTime, append(h2, h3...), autoMasqueBudget) }},
		{"warp", ModeWarp, func() error { return s.connectWarp(autoWarpTime) }},
	}
	if req.Xray != nil && len(req.Xray.Configs) > 0 && xray.Available() {
		steps = append(steps, autoStep{"xray", ModeXray, func() error { return s.openStream(ModeXray, req, autoXrayTime, false) }})
	}
	if psiphon.Available() {
		steps = append(steps, autoStep{"psiphon", ModePsiphon, func() error { return s.openStream(ModePsiphon, req, autoPsiphonTime, false) }})
	}
	if tor.Available() {
		steps = append(steps,
			autoStep{"tor-masque", ModeTor, func() error { return s.openStream(ModeTor, req, autoTorMasque, true) }},
			autoStep{"tor", ModeTor, func() error { return s.openStream(ModeTor, req, autoTorTime, false) }},
		)
	}
	if req.Dnstt != nil && req.Dnstt.Configured() {
		steps = append(steps, autoStep{"dnstt", ModeDnstt, func() error { return s.openStream(ModeDnstt, req, autoDnsttTime, false) }})
	}
	if req.SSH != nil && req.SSH.Configured() {
		steps = append(steps, autoStep{"ssh", ModeSSH, func() error { return s.openStream(ModeSSH, req, autoSSHTime, false) }})
	}
	return learnedOrder(steps, req.AutoFirst)
}

// learnedOrder puts the steps named in first (those that worked before
// on this network, best first) ahead of the rest, which keep their order.
// Unknown or repeated names are ignored; at most four are moved.
func learnedOrder(steps []autoStep, first []string) []autoStep {
	if len(first) == 0 {
		return steps
	}
	out := make([]autoStep, 0, len(steps))
	used := make([]bool, len(steps))
	moved := 0
	for _, name := range first {
		if moved == 4 {
			break
		}
		for i, st := range steps {
			if !used[i] && st.name == name {
				used[i] = true
				out = append(out, st)
				moved++
				break
			}
		}
	}
	for i, st := range steps {
		if !used[i] {
			out = append(out, st)
		}
	}
	return out
}

func (s *vpnSession) connectAuto(req tunRequest) error {
	var errs []string
	for _, st := range s.autoSteps(req) {
		if s.ctx.Err() != nil {
			return s.ctx.Err()
		}
		s.step.Store(st.name)
		start := time.Now()
		var err error
		if autoSkip[st.name] {
			err = errors.New("skipped")
		} else {
			err = st.run()
		}
		if err == nil {
			s.mode = st.mode
			s.won.Store(st.name)
			logx.Info("VPN auto: %s connected after %s", st.name, time.Since(start).Round(time.Second))
			return nil
		}
		logx.Info("VPN auto: %s failed after %s err=%s", st.name, time.Since(start).Round(time.Second), logx.Err(err))
		errs = append(errs, st.name+": "+oneLine(err.Error(), 140))
	}
	return errors.New(strings.Join(errs, "; "))
}

func oneLine(s string, n int) string {
	s = strings.ReplaceAll(s, "\n", " ")
	if len(s) > n {
		s = s[:n]
	}
	return s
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

func (s *vpnSession) connectMasque(limit time.Duration, attempts []masque.Attempt, per time.Duration) error {
	e := masqueFor(runDir)
	ctx, cancel := context.WithTimeout(s.ctx, limit)
	defer cancel()
	var err error
	if attempts != nil {
		err = e.ConnectEach(ctx, attempts, per)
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
	if p := s.setPath(nil); p != nil {
		p.Close()
	}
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
	case ModeTor, ModeXray, ModePsiphon, ModeDnstt, ModeSSH:
		if s.redo != nil {
			if err := s.redo(); err != nil {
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
	case ModeWarp, ModeMasque:
		t := s.tunnel()
		if t == nil {
			return 0, errTunnelDown
		}
		c, err = t.DialTCP(ctx, netip.MustParseAddrPort(probeAddr))
	case ModeTor, ModeXray, ModePsiphon, ModeDnstt, ModeSSH:
		p := s.currentPath()
		if p == nil {
			return 0, errTunnelDown
		}
		c, err = p.Dial(ctx, net.JoinHostPort(probeHost, "80"))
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
	// Via names the path of a stream mode (transport, config, region).
	Via string `json:"via,omitempty"`
	// Step is what Auto tries while connecting.
	Step string `json:"step,omitempty"`
	// AutoStep is the Auto step that connected (the app learns it per
	// network).
	AutoStep string `json:"auto_step,omitempty"`
}

// Status is the running VPN's state, or off.
func Status() VPNStatus {
	s := currentVPN()
	if s == nil {
		vpnMu.Lock()
		p := vpnPending
		vpnMu.Unlock()
		if p != nil {
			step, _ := p.step.Load().(string)
			// Only what does not change while it connects: Auto writes
			// mode and auto from its own goroutine.
			return VPNStatus{Mode: p.asked, Auto: p.asked == ModeAuto, State: StateConnecting, Step: step, Since: p.started.Unix()}
		}
		return VPNStatus{State: StateOff}
	}
	st, msg := s.stateText()
	via := ""
	if p := s.currentPath(); p != nil {
		via = p.Via()
	}
	won, _ := s.won.Load().(string)
	return VPNStatus{
		Via: via, AutoStep: won,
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
