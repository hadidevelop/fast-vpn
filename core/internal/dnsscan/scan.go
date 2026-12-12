// Package dnsscan finds DNS resolvers the phone's network reaches and,
// when a dnstt server is known, the ones that carry its tunnel.
package dnsscan

import (
	"context"
	"encoding/binary"
	"net"
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/dnstt"
)

// Tunnel states of a result.
const (
	TunnelOK       = "ok"
	TunnelFail     = "fail"
	TunnelUntested = "untested"
)

// Result is one resolver: MS is the time a plain query took (-1 when it
// got no answer), TunnelMS the dnstt poll (0 when not tried or failed).
type Result struct {
	Resolver string `json:"resolver"`
	IP       string `json:"ip"`
	MS       int64  `json:"ms"`
	Tunnel   string `json:"tunnel"`
	TunnelMS int64  `json:"tunnel_ms,omitempty"`
}

// Progress is how far a scan got.
type Progress struct {
	Done, OK, Tunnel, Total int
}

// Options of one scan.
type Options struct {
	// Targets are resolver addresses (see dnstt.NormalizeResolver).
	Targets []string
	// Domain is the dnstt server's zone; empty skips the tunnel test.
	Domain string
	// Name is what the plain query asks for.
	Name     string
	Parallel int
	// Timeout of the plain query and of the tunnel test.
	Timeout       time.Duration
	TunnelTimeout time.Duration
	// TunnelOnly drops resolvers whose tunnel test failed from the results.
	TunnelOnly bool
}

// DefaultName is asked of each resolver: a name every resolver in Iran
// answers.
const DefaultName = "www.google.com"

// Sort puts tunnel-capable resolvers first, then answering ones, each by
// time; the ones that did not answer go last.
func Sort(rs []Result) {
	rank := func(r Result) int {
		switch {
		case r.Tunnel == TunnelOK:
			return 0
		case r.MS >= 0 && r.Tunnel == TunnelUntested:
			return 1
		case r.MS >= 0:
			return 2
		}
		return 3
	}
	key := func(r Result) int64 {
		if r.Tunnel == TunnelOK && r.TunnelMS > 0 {
			return r.TunnelMS
		}
		return r.MS
	}
	sort.SliceStable(rs, func(i, j int) bool {
		a, b := rank(rs[i]), rank(rs[j])
		if a != b {
			return a < b
		}
		return key(rs[i]) < key(rs[j])
	})
}

// Scan probes every target, at most Parallel at a time. found gets each
// resolver that answered, progress is called after each probe. Closing
// ctx stops it; the answering resolvers come back sorted.
func Scan(ctx context.Context, o Options, found func(Result), progress func(Progress)) []Result {
	if o.Parallel <= 0 {
		o.Parallel = 32
	}
	if o.Timeout <= 0 {
		o.Timeout = 2500 * time.Millisecond
	}
	if o.TunnelTimeout <= 0 {
		o.TunnelTimeout = 5 * time.Second
	}
	if o.Name == "" {
		o.Name = DefaultName
	}
	total := len(o.Targets)
	jobs := make(chan string)
	var (
		mu       sync.Mutex
		out      []Result
		done, ok atomic.Int64
		tun      atomic.Int64
		wg       sync.WaitGroup
	)
	report := func() {
		if progress != nil {
			progress(Progress{Done: int(done.Load()), OK: int(ok.Load()), Tunnel: int(tun.Load()), Total: total})
		}
	}
	workers := o.Parallel
	if workers > total {
		workers = total
	}
	for i := 0; i < workers; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for t := range jobs {
				r := Probe(ctx, t, o)
				done.Add(1)
				keep := r.MS >= 0 || r.Tunnel == TunnelOK
				if o.TunnelOnly && o.Domain != "" && r.Tunnel != TunnelOK {
					keep = false
				}
				if keep && ctx.Err() == nil {
					ok.Add(1)
					if r.Tunnel == TunnelOK {
						tun.Add(1)
					}
					mu.Lock()
					out = append(out, r)
					mu.Unlock()
					if found != nil {
						found(r)
					}
				}
				report()
			}
		}()
	}
feed:
	for _, t := range o.Targets {
		select {
		case jobs <- t:
		case <-ctx.Done():
			break feed
		}
	}
	close(jobs)
	wg.Wait()
	Sort(out)
	return out
}

// Probe runs both tests on one resolver.
func Probe(ctx context.Context, target string, o Options) Result {
	res := dnstt.NormalizeResolver(target)
	r := Result{Resolver: res, IP: hostOf(res), MS: -1, Tunnel: TunnelUntested}
	if res == "" {
		r.Resolver = target
		return r
	}
	name := o.Name
	if name == "" {
		name = DefaultName
	}
	timeout := o.Timeout
	if timeout <= 0 {
		timeout = 2500 * time.Millisecond
	}
	q, err := dnstt.BasicQuery(name)
	if err == nil {
		cctx, cancel := context.WithTimeout(ctx, timeout)
		start := time.Now()
		resp, err := dnstt.Exchange(cctx, res, q)
		cancel()
		if err == nil && dnstt.BasicOK(resp) {
			r.MS = time.Since(start).Milliseconds()
			if r.MS == 0 {
				r.MS = 1
			}
		}
	}
	if o.Domain == "" || ctx.Err() != nil {
		return r
	}
	// A resolver that ignores the plain query may still pass the tunnel's
	// (some only forward what they do not answer themselves), so the
	// tunnel test runs either way, with a shorter wait for the silent ones.
	tt := o.TunnelTimeout
	if tt <= 0 {
		tt = 5 * time.Second
	}
	if r.MS < 0 && tt > 3*time.Second {
		tt = 3 * time.Second
	}
	cctx, cancel := context.WithTimeout(ctx, tt)
	d, err := dnstt.Probe(cctx, res, o.Domain)
	cancel()
	if err == nil {
		r.Tunnel = TunnelOK
		r.TunnelMS = d.Milliseconds()
	} else {
		r.Tunnel = TunnelFail
	}
	return r
}

func hostOf(res string) string {
	switch {
	case strings.HasPrefix(res, "udp://"):
		h, _, err := net.SplitHostPort(strings.TrimPrefix(res, "udp://"))
		if err == nil {
			return h
		}
	case strings.HasPrefix(res, "tls://"):
		h, _, err := net.SplitHostPort(strings.TrimPrefix(res, "tls://"))
		if err == nil {
			return h
		}
	case strings.HasPrefix(res, "https://"):
		h := strings.TrimPrefix(res, "https://")
		if i := strings.IndexAny(h, "/:"); i >= 0 {
			h = h[:i]
		}
		return h
	}
	return res
}

// Expand turns the user's lines (addresses, resolver URLs, CIDR ranges,
// and a.b.c.x or a.b.x patterns) into targets, at most limit, each once.
// A range wider than /20 takes its first 4096 addresses.
func Expand(lines []string, limit int) []string {
	if limit <= 0 {
		limit = 4096
	}
	seen := map[string]bool{}
	var out []string
	add := func(t string) bool {
		if len(out) >= limit {
			return false
		}
		n := dnstt.NormalizeResolver(t)
		if n == "" || seen[n] {
			return true
		}
		seen[n] = true
		out = append(out, n)
		return true
	}
	for _, raw := range lines {
		for _, l := range strings.FieldsFunc(raw, func(r rune) bool { return r == ',' || r == ' ' || r == '\n' || r == '\t' || r == ';' }) {
			l = strings.TrimSpace(l)
			if l == "" || strings.HasPrefix(l, "#") {
				continue
			}
			if c := wildcard(l); c != "" {
				l = c
			}
			if strings.Contains(l, "/") && !strings.Contains(l, "://") {
				_, nw, err := net.ParseCIDR(l)
				if err != nil || nw.IP.To4() == nil {
					continue
				}
				ones, _ := nw.Mask.Size()
				n := 1 << (32 - ones)
				if n > 4096 {
					n = 4096
				}
				base := binary.BigEndian.Uint32(nw.IP.To4())
				for i := 0; i < n; i++ {
					if ones <= 30 && (i == 0 || i == (1<<(32-ones))-1) {
						continue
					}
					var b [4]byte
					binary.BigEndian.PutUint32(b[:], base+uint32(i))
					if !add(net.IP(b[:]).String()) {
						return out
					}
				}
				continue
			}
			if !add(l) {
				return out
			}
		}
	}
	return out
}

// wildcard turns 2.188.21.x into 2.188.21.0/24 and 2.189.x into
// 2.189.0.0/16 (also with * or x.x).
func wildcard(s string) string {
	parts := strings.Split(s, ".")
	if len(parts) < 2 || len(parts) > 4 {
		return ""
	}
	fixed := 0
	for _, p := range parts {
		if p == "x" || p == "X" || p == "*" {
			break
		}
		fixed++
	}
	if fixed == len(parts) || fixed == 0 {
		return ""
	}
	for _, p := range parts[fixed:] {
		if p != "x" && p != "X" && p != "*" {
			return ""
		}
	}
	ip := make([]string, 4)
	for i := range ip {
		ip[i] = "0"
		if i < fixed {
			ip[i] = parts[i]
		}
	}
	if net.ParseIP(strings.Join(ip, ".")) == nil {
		return ""
	}
	return strings.Join(ip, ".") + "/" + strconv.Itoa(fixed*8)
}
