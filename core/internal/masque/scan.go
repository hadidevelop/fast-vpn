package masque

import (
	"context"
	"math/rand/v2"
	"net/netip"
	"slices"
	"sync"
	"time"
)

// The gateways Cloudflare answers MASQUE on. HTTP/2 listens on .2 and
// HTTP/3 on .1 by default; the scanner tries other addresses and ports of
// the same ranges.
var (
	rangesV4 = []netip.Prefix{netip.MustParsePrefix("162.159.198.0/24"), netip.MustParsePrefix("162.159.199.0/24")}
	rangeV6  = netip.MustParsePrefix("2606:4700:103::/48")
	ports    = []uint16{443, 500, 1701, 4500, 4443, 8443, 8095}

	defaultH3V4 = netip.MustParseAddrPort("162.159.198.1:443")
	defaultH2V4 = netip.MustParseAddrPort("162.159.198.2:443")
	defaultH3V6 = netip.MustParseAddrPort("[2606:4700:103::1]:443")
	defaultH2V6 = netip.MustParseAddrPort("[2606:4700:103::2]:443")
)

// InRange reports whether ap is one of Cloudflare's MASQUE gateways.
func InRange(ap netip.AddrPort) bool {
	a := ap.Addr().Unmap()
	if a.Is6() {
		return rangeV6.Contains(a)
	}
	for _, p := range rangesV4 {
		if p.Contains(a) {
			return true
		}
	}
	return false
}

// Candidates are up to n gateways for an attempt: first (in order, those
// of the right family), the default one, then random ones of the ranges.
func Candidates(a Attempt, n int, rnd *rand.Rand, first ...string) []netip.AddrPort {
	if rnd == nil {
		rnd = rand.New(rand.NewPCG(uint64(time.Now().UnixNano()), 7))
	}
	var out []netip.AddrPort
	seen := map[netip.AddrPort]bool{}
	add := func(ap netip.AddrPort) {
		if len(out) >= n || seen[ap] || !ap.IsValid() {
			return
		}
		if ap.Addr().Unmap().Is6() != a.IPv6 {
			return
		}
		seen[ap] = true
		out = append(out, ap)
	}
	for _, s := range first {
		if ap, err := netip.ParseAddrPort(s); err == nil {
			add(netip.AddrPortFrom(ap.Addr().Unmap(), ap.Port()))
		}
	}
	switch {
	case a.HTTP2 && a.IPv6:
		add(defaultH2V6)
		add(defaultH3V6)
	case a.HTTP2:
		add(defaultH2V4)
		add(defaultH3V4)
	case a.IPv6:
		add(defaultH3V6)
		add(defaultH2V6)
	default:
		add(defaultH3V4)
		add(defaultH2V4)
	}
	for tries := 0; len(out) < n && tries < n*20; tries++ {
		port := ports[rnd.IntN(len(ports))]
		if tries%3 == 0 {
			port = 443
		}
		if a.IPv6 {
			b := rangeV6.Addr().As16()
			// A low host part in the first /64, as the gateways use.
			b[14], b[15] = byte(rnd.IntN(4)), byte(1+rnd.IntN(254))
			add(netip.AddrPortFrom(netip.AddrFrom16(b), port))
			continue
		}
		p := rangesV4[rnd.IntN(len(rangesV4))]
		b := p.Addr().As4()
		b[3] = byte(1 + rnd.IntN(254))
		add(netip.AddrPortFrom(netip.AddrFrom4(b), port))
	}
	return out
}

// Result is one gateway's test: the time to connect and carry a request
// through the tunnel, or why it failed.
type Result struct {
	Endpoint string `json:"endpoint"`
	HTTP2    bool   `json:"http2"`
	PingMS   int64  `json:"ping_ms"`
	Error    string `json:"error,omitempty"`
}

// ProbeFunc connects to ep and carries real traffic; it returns how long
// that took.
type ProbeFunc func(ctx context.Context, ep netip.AddrPort) (time.Duration, error)

// Scan probes the candidates, parallel at a time, each within per, and
// returns every result, the working ones first and fastest first. It
// stops early once enough of them (stopAfter, 0 for all) worked.
func Scan(ctx context.Context, a Attempt, cands []netip.AddrPort, parallel int, per time.Duration, stopAfter int, probe ProbeFunc) []Result {
	if parallel < 1 {
		parallel = 1
	}
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	var (
		mu  sync.Mutex
		out []Result
		ok  int
		wg  sync.WaitGroup
	)
	sem := make(chan struct{}, parallel)
	for _, ep := range cands {
		select {
		case sem <- struct{}{}:
		case <-ctx.Done():
		}
		if ctx.Err() != nil {
			break
		}
		wg.Add(1)
		go func(ep netip.AddrPort) {
			defer wg.Done()
			defer func() { <-sem }()
			pctx, pcancel := context.WithTimeout(ctx, per)
			d, err := probe(pctx, ep)
			pcancel()
			r := Result{Endpoint: ep.String(), HTTP2: a.HTTP2}
			if err != nil {
				r.PingMS, r.Error = -1, err.Error()
			} else {
				r.PingMS = max(d.Milliseconds(), 1)
			}
			mu.Lock()
			out = append(out, r)
			if err == nil {
				ok++
				if stopAfter > 0 && ok >= stopAfter {
					cancel()
				}
			}
			mu.Unlock()
		}(ep)
	}
	wg.Wait()
	Rank(out)
	return out
}

// Rank sorts results: working ones by time, then failed ones.
func Rank(r []Result) {
	slices.SortStableFunc(r, func(x, y Result) int {
		xo, yo := x.PingMS > 0, y.PingMS > 0
		switch {
		case xo && !yo:
			return -1
		case !xo && yo:
			return 1
		case xo && yo:
			return int(x.PingMS - y.PingMS)
		}
		return 0
	})
}

// Best is the fastest working endpoint, or "".
func Best(r []Result) string {
	for _, x := range r {
		if x.PingMS > 0 {
			return x.Endpoint
		}
	}
	return ""
}
