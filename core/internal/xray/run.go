package xray

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"os"
	"os/exec"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/logx"
	"github.com/armanlife/arman-vpn-client/core/internal/proc"
	"github.com/armanlife/arman-vpn-client/core/internal/socks"
)

// ErrRefused: Xray exited at start, which it does when a config is wrong.
var ErrRefused = errors.New("Xray refused the config")

// Binary is Xray's executable as the app ships it.
const Binary = "libxray.so"

// Available reports whether Xray is in this build.
func Available() bool { return path() != "" }

func path() string {
	if p := proc.Beside(Binary); p != "" {
		return p
	}
	if p, err := exec.LookPath("xray"); err == nil {
		return p
	}
	return ""
}

// Instance is one running Xray with a SOCKS5 port per config.
type Instance struct {
	cmd    *exec.Cmd
	exited chan struct{}
	Ports  []int
	once   sync.Once
	// user and pass log in to the inbounds: a loopback port is open to
	// every app on the phone, so the inbounds ask for a random login.
	user, pass string
}

// Upstream is a SOCKS5 proxy (with a login) every config dials its server
// through: another mode as the outer hop of a chain.
type Upstream struct {
	Addr, User, Pass string
}

// RunOptions change how Xray runs.
type RunOptions struct {
	// Upstream, when set, carries the connections to the servers.
	Upstream *Upstream
	// Direct runs Direct mode (DirectConfig): names are resolved by DNS
	// over HTTPS, its connection fragmented with this variant.
	Direct FragmentVariant
}

// sanitize drops what an imported outbound could use to leave the tunnel
// or reach another outbound by tag: its own proxy chain and dialer proxy.
func sanitize(o map[string]any) {
	delete(o, "proxySettings")
	if ss, ok := o["streamSettings"].(map[string]any); ok {
		if so, ok := ss["sockopt"].(map[string]any); ok {
			delete(so, "dialerProxy")
			delete(so, "interface")
		}
		// Xray 26 refuses to start at all with "allowInsecure" (removed in
		// favour of pinnedPeerCertSha256): an imported outbound that still
		// has it is run with the certificate checked instead.
		if t, ok := ss["tlsSettings"].(map[string]any); ok {
			delete(t, "allowInsecure")
		}
	}
}

// resolve puts the server's address in place of its name, looked up
// here: Xray's own lookups use a resolver Android does not have. The
// name stays as the TLS name and HTTP host when the link set none.
//
// With remote set (a chain's upstream carries the connection) the name is
// left alone: the upstream resolves it through the outer hop, so the
// phone's own DNS never sees which server is used.
func resolve(ctx context.Context, c Config, remote bool) map[string]any {
	var o map[string]any
	b, _ := json.Marshal(c.Outbound)
	_ = json.Unmarshal(b, &o)
	if _, err := netip.ParseAddr(c.Address); err == nil || remote {
		return o
	}
	lctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	addrs, err := net.DefaultResolver.LookupNetIP(lctx, "ip", c.Address)
	if err != nil || len(addrs) == 0 {
		return o
	}
	ip := addrs[0]
	for _, a := range addrs {
		if a.Is4() || a.Is4In6() {
			ip = a.Unmap()
			break
		}
	}
	if st, ok := o["settings"].(map[string]any); ok {
		for _, key := range []string{"vnext", "servers"} {
			if arr, ok := st[key].([]any); ok && len(arr) > 0 {
				if s, ok := arr[0].(map[string]any); ok {
					s["address"] = ip.String()
				}
			}
		}
	}
	if ss, ok := o["streamSettings"].(map[string]any); ok {
		for _, k := range []string{"tlsSettings", "realitySettings"} {
			if t, ok := ss[k].(map[string]any); ok {
				if n, _ := t["serverName"].(string); n == "" {
					t["serverName"] = c.Address
				}
			}
		}
		for _, k := range []string{"wsSettings", "httpupgradeSettings", "xhttpSettings"} {
			if t, ok := ss[k].(map[string]any); ok {
				if h, _ := t["host"].(string); h == "" {
					t["host"] = c.Address
				}
			}
		}
	}
	return o
}

// configJSON is a full Xray config: inbound i on ports[i] goes out by
// outbound i.
func configJSON(ctx context.Context, cs []Config, ports []int, user, pass string, opt RunOptions) ([]byte, error) {
	var inbounds, outbounds, rules []any
	outs := make([]map[string]any, len(cs))
	var wg sync.WaitGroup
	for i := range cs {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			outs[i] = resolve(ctx, cs[i], opt.Upstream != nil)
		}(i)
	}
	wg.Wait()
	for i := range cs {
		in, out := fmt.Sprintf("in%d", i), fmt.Sprintf("out%d", i)
		inbounds = append(inbounds, map[string]any{
			"tag": in, "listen": "127.0.0.1", "port": ports[i], "protocol": "socks",
			"settings": map[string]any{
				"auth": "password", "udp": false,
				"accounts": []any{map[string]any{"user": user, "pass": pass}},
			},
		})
		o := outs[i]
		sanitize(o)
		o["tag"] = out
		if opt.Upstream != nil {
			ss, _ := o["streamSettings"].(map[string]any)
			if ss == nil {
				ss = map[string]any{}
				o["streamSettings"] = ss
			}
			so, _ := ss["sockopt"].(map[string]any)
			if so == nil {
				so = map[string]any{}
				ss["sockopt"] = so
			}
			so["dialerProxy"] = "chain-up"
		}
		outbounds = append(outbounds, o)
		rules = append(rules, map[string]any{"type": "field", "inboundTag": []string{in}, "outboundTag": out})
	}
	if u := opt.Upstream; u != nil {
		host, portText, err := net.SplitHostPort(u.Addr)
		if err != nil {
			return nil, err
		}
		port, _ := strconv.Atoi(portText)
		outbounds = append(outbounds, map[string]any{
			"tag": "chain-up", "protocol": "socks",
			"settings": map[string]any{"servers": []any{map[string]any{
				"address": host, "port": port,
				"users": []any{map[string]any{"user": u.User, "pass": u.Pass}},
			}}},
		})
	}
	outbounds = append(outbounds, map[string]any{"tag": "block", "protocol": "blackhole"})
	var dns any = map[string]any{"servers": []string{"1.1.1.1", "8.8.8.8"}}
	if opt.Direct != "" {
		dns = directDNS()
		outbounds = append(outbounds, directDNSOutbound(opt.Direct))
		rules = append([]any{map[string]any{"type": "field", "inboundTag": []string{directDNSTag}, "outboundTag": "direct-dns-out"}}, rules...)
	}
	return json.Marshal(map[string]any{
		"log":       map[string]any{"loglevel": "warning"},
		"dns":       dns,
		"inbounds":  inbounds,
		"outbounds": outbounds,
		"routing":   map[string]any{"domainStrategy": "AsIs", "rules": rules},
	})
}

// Start runs Xray for cs with its files in dir.
func Start(ctx context.Context, dir string, cs []Config) (*Instance, error) {
	return StartWith(ctx, dir, cs, RunOptions{})
}

// StartWith runs Xray for cs with its files in dir, as opt says.
func StartWith(ctx context.Context, dir string, cs []Config, opt RunOptions) (*Instance, error) {
	bin := path()
	if bin == "" {
		return nil, errors.New("Xray is not in this build")
	}
	if len(cs) == 0 {
		return nil, errors.New("Xray: no config")
	}
	ports, err := proc.FreePorts(len(cs))
	if err != nil {
		return nil, err
	}
	user, pass := socks.RandomLogin()
	cfg, err := configJSON(ctx, cs, ports, user, pass, opt)
	if err != nil {
		return nil, err
	}
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return nil, err
	}
	file := filepath.Join(dir, fmt.Sprintf("xray-%d.json", ports[0]))
	if err := os.WriteFile(file, cfg, 0o600); err != nil {
		return nil, err
	}
	cmd := proc.Command(bin, "run", "-c", file)
	cmd.Env = append(os.Environ(), "XRAY_LOCATION_ASSET="+dir)
	out, _ := cmd.StdoutPipe()
	cmd.Stderr = cmd.Stdout
	if err := cmd.Start(); err != nil {
		_ = os.Remove(file)
		return nil, fmt.Errorf("starting Xray: %w", err)
	}
	in := &Instance{cmd: cmd, exited: make(chan struct{}), Ports: ports, user: user, pass: pass}
	var tail []string
	var mu sync.Mutex
	go func() {
		proc.Lines(bufio.NewReader(out), func(l string) {
			mu.Lock()
			if len(tail) >= 5 {
				tail = tail[1:]
			}
			tail = append(tail, l)
			mu.Unlock()
			if strings.Contains(l, "[Error]") || strings.Contains(l, "Failed") {
				logx.Debug("xray: %s", l)
			}
		})
		_ = cmd.Wait()
		_ = os.Remove(file)
		close(in.exited)
	}()
	if !proc.WaitPort(ports[len(ports)-1], 8*time.Second, in.exited) {
		exited := !in.Running()
		in.Stop()
		mu.Lock()
		msg := strings.Join(tail, " | ")
		mu.Unlock()
		if msg == "" {
			msg = "it did not start"
		}
		if exited {
			// Xray refused the config (one bad outbound is enough).
			return nil, fmt.Errorf("Xray: %s: %w", msg, ErrRefused)
		}
		return nil, fmt.Errorf("Xray: %s", msg)
	}
	return in, nil
}

// Running reports whether Xray has not exited.
func (in *Instance) Running() bool {
	select {
	case <-in.exited:
		return false
	default:
		return true
	}
}

// Stop ends Xray.
func (in *Instance) Stop() {
	in.once.Do(func() {
		if in.cmd.Process != nil {
			_ = in.cmd.Process.Kill()
		}
	})
	select {
	case <-in.exited:
	case <-time.After(3 * time.Second):
	}
}

// Dial connects through config i.
func (in *Instance) Dial(ctx context.Context, i int, target string) (net.Conn, error) {
	if !in.Running() {
		return nil, errors.New("Xray stopped")
	}
	if i < 0 || i >= len(in.Ports) {
		return nil, errors.New("Xray: no such config")
	}
	return socks.DialAuth(ctx, net.JoinHostPort("127.0.0.1", strconv.Itoa(in.Ports[i])), target, in.user, in.pass)
}

// Result is one config's test.
type Result struct {
	Index int    `json:"index"`
	Name  string `json:"name"`
	MS    int64  `json:"ping_ms"`
	Error string `json:"error,omitempty"`
}

// The test fetches a small page through each config, so a config counts
// only when it carries real traffic.
const (
	testHost = "cp.cloudflare.com"
	testPath = "/generate_204"
)

// Probe fetches the test page through dial and returns how long it took.
func Probe(ctx context.Context, dial func(ctx context.Context, target string) (net.Conn, error)) (int64, error) {
	start := time.Now()
	c, err := dial(ctx, net.JoinHostPort(testHost, "80"))
	if err != nil {
		return 0, err
	}
	defer c.Close()
	if dl, ok := ctx.Deadline(); ok {
		_ = c.SetDeadline(dl)
	}
	if _, err := fmt.Fprintf(c, "GET %s HTTP/1.1\r\nHost: %s\r\nUser-Agent: curl/8.5.0\r\nConnection: close\r\n\r\n", testPath, testHost); err != nil {
		return 0, err
	}
	resp, err := http.ReadResponse(bufio.NewReader(c), nil)
	if err != nil {
		return 0, err
	}
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
	resp.Body.Close()
	if resp.StatusCode >= 400 {
		return 0, fmt.Errorf("the test page answered %d", resp.StatusCode)
	}
	return max(time.Since(start).Milliseconds(), 1), nil
}

// Test runs cs in one Xray and tests each in parallel, fastest first.
func Test(ctx context.Context, dir string, cs []Config, each time.Duration) ([]Result, error) {
	return TestWith(ctx, dir, cs, each, RunOptions{})
}

// TestWith is Test with Xray run as opt says.
func TestWith(ctx context.Context, dir string, cs []Config, each time.Duration, opt RunOptions) ([]Result, error) {
	in, err := StartWith(ctx, dir, cs, opt)
	if err != nil {
		return nil, err
	}
	defer in.Stop()
	res := make([]Result, len(cs))
	sem := make(chan struct{}, 16)
	var wg sync.WaitGroup
	for i := range cs {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			sem <- struct{}{}
			defer func() { <-sem }()
			r := Result{Index: i, Name: cs[i].Name}
			tctx, cancel := context.WithTimeout(ctx, each)
			defer cancel()
			ms, err := Probe(tctx, func(ctx context.Context, t string) (net.Conn, error) { return in.Dial(ctx, i, t) })
			if err != nil {
				r.MS, r.Error = -1, shortErr(err)
			} else {
				r.MS = ms
			}
			res[i] = r
		}(i)
	}
	wg.Wait()
	sort.SliceStable(res, func(a, b int) bool {
		if (res[a].MS > 0) != (res[b].MS > 0) {
			return res[a].MS > 0
		}
		return res[a].MS < res[b].MS
	})
	return res, nil
}

func shortErr(err error) string {
	s := err.Error()
	if errors.Is(err, context.DeadlineExceeded) || strings.Contains(s, "i/o timeout") {
		return "timeout"
	}
	if len(s) > 120 {
		s = s[:120]
	}
	return s
}

// errNotHTTPS refuses a subscription, or a redirect, that is not HTTPS.
var errNotHTTPS = errors.New("the subscription must be an https address")

// Fetch downloads a subscription over client: HTTPS only, redirects too.
func Fetch(ctx context.Context, client *http.Client, url string) ([]Config, int, error) {
	if !strings.HasPrefix(strings.ToLower(url), "https://") {
		return nil, 0, errNotHTTPS
	}
	c := *client
	c.CheckRedirect = func(r *http.Request, via []*http.Request) error {
		if r.URL.Scheme != "https" {
			return errNotHTTPS
		}
		if len(via) >= 5 {
			return errors.New("too many redirects")
		}
		return nil
	}
	client = &c
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, url, nil)
	if err != nil {
		return nil, 0, err
	}
	req.Header.Set("User-Agent", "v2rayNG/1.10")
	resp, err := client.Do(req)
	if err != nil {
		return nil, 0, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, 0, fmt.Errorf("the subscription answered %d", resp.StatusCode)
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, 4<<20))
	if err != nil {
		return nil, 0, err
	}
	cs, skipped := ParseList(string(body))
	if len(cs) == 0 {
		return nil, skipped, errors.New("the subscription has no usable config")
	}
	return cs, skipped, nil
}
