package tor

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"golang.org/x/net/proxy"

	"github.com/armanlife/arman-vpn-client/core/internal/logx"
	"github.com/armanlife/arman-vpn-client/core/internal/proc"
)

// RunArg is the first argument that makes the core's executable run tor
// itself (RunMain) instead of the core.
const RunArg = "tor-run"

// Config is what one Tor session uses.
type Config struct {
	// Bridges, all of one transport; none means a direct connection (or
	// through Upstream).
	Bridges []Bridge
	// Upstream is a SOCKS5 proxy tor reaches the network through (Tor
	// inside MASQUE): host:port on loopback.
	Upstream string
	// UpstreamUser and UpstreamPass log in to Upstream.
	UpstreamUser, UpstreamPass string
	// Extra serves transports of the core's own (dnstt).
	Extra map[string]ExtraDial
	// Stall gives up when bootstrap makes no progress for this long.
	Stall time.Duration
}

// Client runs tor in a child process.
type Client struct {
	// Dir holds tor's state; its cache makes later starts faster.
	Dir string

	mu       sync.Mutex
	cmd      *exec.Cmd
	exited   chan struct{}
	ctl      *control
	pts      *ptServer
	socks    string
	progress atomic.Int32
	summary  atomic.Value // string
	trans    atomic.Value // string
}

// Available reports whether tor can run here.
func Available() bool { return libPath() != "" }

// Start runs tor with cfg and waits until it has bootstrapped, ctx ends,
// or it stalls. A running tor is stopped first.
func (c *Client) Start(ctx context.Context, cfg Config) error {
	c.Stop()
	if !Available() {
		return errors.New("Tor is not in this build")
	}
	exe, err := os.Executable()
	if err != nil {
		return err
	}
	dir, _ := filepath.Abs(c.Dir)
	data := filepath.Join(dir, "data")
	if err := os.MkdirAll(data, 0o700); err != nil {
		return err
	}
	portFile := filepath.Join(dir, "control.port")
	cookie := filepath.Join(dir, "control.cookie")
	_ = os.Remove(portFile)

	var names []string
	for _, b := range cfg.Bridges {
		names = append(names, b.Transport)
	}
	transport := "direct"
	if len(names) > 0 {
		transport = names[0]
	} else if cfg.Upstream != "" {
		transport = "upstream"
	}
	c.trans.Store(transport)
	pts, err := startPT(dir, names, cfg.Extra)
	if err != nil {
		return err
	}
	// Tor's SOCKS port is a unix socket in a private folder: other apps on
	// the phone (other users) cannot reach it, as they could a loopback
	// TCP port, so nothing but the core can go through Tor.
	sockPath := socketPath(dir)
	torrc := filepath.Join(dir, "torrc")
	if err := os.WriteFile(torrc, []byte(buildTorrcWith(data, portFile, cookie, os.Getpid(), cfg, pts.addr, sockPath)), 0o600); err != nil {
		pts.close()
		return err
	}
	cmd := proc.Command(exe, RunArg, "-f", torrc)
	// Tor's own signal handling in the child; Go's preemption signals stay out of its way.
	cmd.Env = append(os.Environ(), "GODEBUG=asyncpreemptoff=1")
	out, _ := cmd.StdoutPipe()
	cmd.Stderr = cmd.Stdout
	if err := cmd.Start(); err != nil {
		pts.close()
		return fmt.Errorf("starting tor: %w", err)
	}
	exited := make(chan struct{})
	go func() {
		sc := bufio.NewScanner(out)
		for sc.Scan() {
			l := sc.Text()
			if strings.Contains(l, "[warn]") || strings.Contains(l, "[err]") || strings.Contains(l, "Bootstrapped") {
				logx.Info("tor: %s", l)
			}
		}
		_ = cmd.Wait()
		close(exited)
	}()
	c.mu.Lock()
	c.cmd, c.exited, c.pts = cmd, exited, pts
	c.mu.Unlock()
	c.progress.Store(0)
	c.summary.Store("starting")

	fail := func(err error) error {
		c.Stop()
		return err
	}
	// Wait for the control port.
	var ctl *control
	for ctl == nil {
		select {
		case <-ctx.Done():
			return fail(ctx.Err())
		case <-exited:
			return fail(errors.New("tor stopped at start"))
		case <-time.After(200 * time.Millisecond):
		}
		raw, err := os.ReadFile(portFile)
		if err != nil {
			continue
		}
		addr := strings.TrimSpace(strings.TrimPrefix(strings.TrimSpace(string(raw)), "PORT="))
		ck, err := os.ReadFile(cookie)
		if err != nil {
			continue
		}
		if ctl, err = dialControl(addr, ck); err != nil {
			return fail(err)
		}
	}
	c.mu.Lock()
	c.ctl = ctl
	c.mu.Unlock()
	socks, err := ctl.socksAddr()
	if err != nil {
		return fail(err)
	}
	stall := cfg.Stall
	if stall <= 0 {
		stall = 60 * time.Second
	}
	last, lastAt := -1, time.Now()
	for {
		p, s, err := ctl.bootstrap()
		if err != nil {
			return fail(err)
		}
		c.progress.Store(int32(p))
		c.summary.Store(s)
		if p >= 100 {
			break
		}
		if p != last {
			last, lastAt = p, time.Now()
		} else if time.Since(lastAt) > stall {
			return fail(fmt.Errorf("Tor stalled at %d%% (%s) over %s", p, s, transport))
		}
		select {
		case <-ctx.Done():
			return fail(fmt.Errorf("Tor reached only %d%% (%s) over %s", p, s, transport))
		case <-exited:
			return fail(errors.New("tor stopped"))
		case <-time.After(time.Second):
		}
	}
	c.mu.Lock()
	c.socks = socks
	c.mu.Unlock()
	logx.Info("tor: bootstrapped transport=%s socks=%s", transport, socks)
	return nil
}

// maxUnixPath is the longest path a unix socket address takes (sun_path
// is 108 bytes with its NUL).
const maxUnixPath = 100

// socketPath makes dir/sock (0700, ours alone) and names tor's SOCKS
// socket in it; "" when that is not possible (the path is too long or
// the folder cannot be made private), and tor then listens on loopback.
func socketPath(dir string) string {
	sd := filepath.Join(dir, "sock")
	p := filepath.Join(sd, "socks")
	if len(p) > maxUnixPath {
		return ""
	}
	if err := os.MkdirAll(sd, 0o700); err != nil {
		return ""
	}
	if err := os.Chmod(sd, 0o700); err != nil {
		return ""
	}
	_ = os.Remove(p)
	return p
}

// buildTorrc writes tor's configuration with a loopback SOCKS port.
func buildTorrc(data, portFile, cookie string, owner int, cfg Config, pts map[string]string) string {
	return buildTorrcWith(data, portFile, cookie, owner, cfg, pts, "")
}

// buildTorrcWith writes tor's configuration; socket, when set, is the
// unix socket tor's SOCKS port listens on instead of loopback TCP.
func buildTorrcWith(data, portFile, cookie string, owner int, cfg Config, pts map[string]string, socket string) string {
	var b strings.Builder
	line := func(format string, args ...any) { fmt.Fprintf(&b, format+"\n", args...) }
	line("DataDirectory %s", data)
	if socket != "" {
		line("SocksPort unix:%s", strconv.Quote(socket))
	} else {
		line("SocksPort 127.0.0.1:auto")
	}
	line("ControlPort 127.0.0.1:auto")
	line("ControlPortWriteToFile %s", portFile)
	line("CookieAuthentication 1")
	line("CookieAuthFile %s", cookie)
	line("__OwningControllerProcess %d", owner)
	line("ClientOnly 1")
	line("AvoidDiskWrites 1")
	line("Log notice stdout")
	line("SafeLogging 1")
	line("ClientUseIPv6 1")
	if len(cfg.Bridges) > 0 {
		line("UseBridges 1")
		done := map[string]bool{}
		for _, br := range cfg.Bridges {
			if !done[br.Transport] {
				done[br.Transport] = true
				line("ClientTransportPlugin %s socks5 %s", br.Transport, pts[br.Transport])
			}
			line("Bridge %s", br.Line)
		}
	} else if cfg.Upstream != "" {
		line("Socks5Proxy %s", cfg.Upstream)
		if cfg.UpstreamUser != "" {
			line("Socks5ProxyUsername %s", cfg.UpstreamUser)
			line("Socks5ProxyPassword %s", cfg.UpstreamPass)
		}
	}
	return b.String()
}

// SocksAddr is tor's SOCKS listener once bootstrapped, or "".
func (c *Client) SocksAddr() string {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.socks
}

// Progress is the bootstrap progress, its summary and the transport.
func (c *Client) Progress() (int, string, string) {
	s, _ := c.summary.Load().(string)
	t, _ := c.trans.Load().(string)
	return int(c.progress.Load()), s, t
}

// Running reports a tor process that has not exited.
func (c *Client) Running() bool {
	c.mu.Lock()
	ch := c.exited
	c.mu.Unlock()
	if ch == nil {
		return false
	}
	select {
	case <-ch:
		return false
	default:
		return true
	}
}

// Dial connects to target (host:port; tor resolves names) through Tor.
func (c *Client) Dial(ctx context.Context, target string) (net.Conn, error) {
	addr := c.SocksAddr()
	if addr == "" || !c.Running() {
		return nil, errors.New("Tor is not connected")
	}
	network, at := socksNetwork(addr)
	d, err := proxy.SOCKS5(network, at, nil, &net.Dialer{Timeout: 30 * time.Second})
	if err != nil {
		return nil, err
	}
	if cd, ok := d.(proxy.ContextDialer); ok {
		return cd.DialContext(ctx, "tcp", target)
	}
	return d.Dial("tcp", target)
}

// Stop ends tor and the transports.
func (c *Client) Stop() {
	c.mu.Lock()
	cmd, exited, ctl, pts := c.cmd, c.exited, c.ctl, c.pts
	c.cmd, c.exited, c.ctl, c.pts, c.socks = nil, nil, nil, nil, ""
	c.mu.Unlock()
	if ctl != nil {
		_, _ = ctl.cmd("SIGNAL HALT")
		ctl.close()
	}
	if cmd != nil && cmd.Process != nil {
		select {
		case <-exited:
		case <-time.After(3 * time.Second):
			_ = cmd.Process.Kill()
			<-exited
		}
	}
	if pts != nil {
		pts.close()
	}
}

// ServeUpstream serves a loopback SOCKS5 proxy (no login, CONNECT only)
// whose connections dial opens; tor uses it as Socks5Proxy.
func ServeUpstream(dial func(ctx context.Context, target string) (net.Conn, error)) (net.Listener, error) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return nil, err
	}
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go serveSOCKS(c, dial)
		}
	}()
	return ln, nil
}

func serveSOCKS(c net.Conn, dial func(ctx context.Context, target string) (net.Conn, error)) {
	defer c.Close()
	_ = c.SetDeadline(time.Now().Add(10 * time.Second))
	target, err := socksHandshake(c)
	if err != nil {
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	remote, err := dial(ctx, target)
	cancel()
	if err != nil {
		_, _ = c.Write([]byte{5, 4, 0, 1, 0, 0, 0, 0, 0, 0})
		return
	}
	defer remote.Close()
	if _, err := c.Write([]byte{5, 0, 0, 1, 0, 0, 0, 0, 0, 0}); err != nil {
		return
	}
	_ = c.SetDeadline(time.Time{})
	pipe(c, remote)
}

// socksHandshake reads a SOCKS5 greeting (no login) and CONNECT request.
func socksHandshake(rw io.ReadWriter) (string, error) {
	var h [2]byte
	if _, err := io.ReadFull(rw, h[:]); err != nil || h[0] != 5 {
		return "", errors.New("not SOCKS5")
	}
	methods := make([]byte, h[1])
	if _, err := io.ReadFull(rw, methods); err != nil {
		return "", err
	}
	if _, err := rw.Write([]byte{5, 0}); err != nil {
		return "", err
	}
	var req [4]byte
	if _, err := io.ReadFull(rw, req[:]); err != nil {
		return "", err
	}
	if req[0] != 5 || req[1] != 1 {
		_, _ = rw.Write([]byte{5, 7, 0, 1, 0, 0, 0, 0, 0, 0})
		return "", errors.New("only CONNECT")
	}
	var host string
	switch req[3] {
	case 1:
		var a [4]byte
		if _, err := io.ReadFull(rw, a[:]); err != nil {
			return "", err
		}
		host = net.IP(a[:]).String()
	case 4:
		var a [16]byte
		if _, err := io.ReadFull(rw, a[:]); err != nil {
			return "", err
		}
		host = net.IP(a[:]).String()
	case 3:
		var n [1]byte
		if _, err := io.ReadFull(rw, n[:]); err != nil {
			return "", err
		}
		name := make([]byte, n[0])
		if _, err := io.ReadFull(rw, name); err != nil {
			return "", err
		}
		host = string(name)
	default:
		return "", errors.New("bad address type")
	}
	var p [2]byte
	if _, err := io.ReadFull(rw, p[:]); err != nil {
		return "", err
	}
	return net.JoinHostPort(host, fmt.Sprint(int(p[0])<<8|int(p[1]))), nil
}

// socksNetwork splits tor's listener as GETINFO names it: "unix:/path" is
// a unix socket, anything else a TCP address.
func socksNetwork(addr string) (string, string) {
	if p, ok := strings.CutPrefix(addr, "unix:"); ok {
		return "unix", strings.Trim(p, "\"")
	}
	return "tcp", addr
}
