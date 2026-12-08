package wgwarp

import (
	"context"
	"math/rand/v2"
	"net"
	"net/netip"
	"sort"
	"sync"
	"time"
)

// WARP's WireGuard endpoints: Cloudflare answers on these networks and on
// many ports, and a network that blocks one pair often lets another through.
var (
	endpointNets = []netip.Prefix{
		netip.MustParsePrefix("162.159.192.0/24"),
		netip.MustParsePrefix("162.159.193.0/24"),
		netip.MustParsePrefix("162.159.195.0/24"),
		netip.MustParsePrefix("188.114.96.0/24"),
		netip.MustParsePrefix("188.114.97.0/24"),
		netip.MustParsePrefix("188.114.98.0/24"),
		netip.MustParsePrefix("188.114.99.0/24"),
	}
	endpointPorts = []uint16{
		2408, 500, 1701, 4500, 854, 859, 864, 878, 880, 890, 891, 894, 903, 908, 928, 934, 939, 942,
		943, 945, 946, 955, 968, 987, 988, 1002, 1010, 1014, 1018, 1070, 1074, 1180, 1387, 1843,
		2371, 2506, 3138, 3476, 3581, 3854, 4177, 4198, 4233, 5279, 5956, 7103, 7152, 7156, 7281,
		7559, 8319, 8742, 8854, 8886,
	}
	// defaultEndpoint is engage.cloudflareclient.com's usual address.
	defaultEndpoint = netip.MustParseAddrPort("162.159.192.1:2408")
)

// Result is one endpoint's real ping: the handshake's round trip.
type Result struct {
	Endpoint string `json:"endpoint"`
	PingMS   int64  `json:"ping_ms"`
	Error    string `json:"error,omitempty"`
}

// Candidates picks n endpoints to try: the default, those given first
// (the one that worked last), and random address and port pairs.
func Candidates(n int, first ...string) []netip.AddrPort {
	seen := map[netip.AddrPort]bool{}
	var out []netip.AddrPort
	add := func(ap netip.AddrPort) {
		if ap.IsValid() && !seen[ap] {
			seen[ap] = true
			out = append(out, ap)
		}
	}
	for _, f := range first {
		if ap, err := netip.ParseAddrPort(f); err == nil {
			add(ap)
		}
	}
	add(defaultEndpoint)
	for tries := 0; len(out) < n && tries < n*10; tries++ {
		p := endpointNets[rand.IntN(len(endpointNets))]
		a := p.Addr().As4()
		a[3] = byte(1 + rand.IntN(254))
		add(netip.AddrPortFrom(netip.AddrFrom4(a), endpointPorts[rand.IntN(len(endpointPorts))]))
	}
	return out
}

// probeTimeout bounds one handshake; probeTries is how many are sent.
const (
	probeTimeout = 1500 * time.Millisecond
	probeTries   = 2
)

// Ping measures one endpoint: the fastest of probeTries handshakes.
func Ping(ctx context.Context, id *Identity, ep netip.AddrPort) (time.Duration, error) {
	private, peer, err := id.keys()
	if err != nil {
		return 0, err
	}
	var best time.Duration
	var lastErr error
	for range probeTries {
		d, err := handshake(ctx, private, peer, id.Reserved(), ep)
		if err != nil {
			lastErr = err
			continue
		}
		if best == 0 || d < best {
			best = d
		}
	}
	if best == 0 {
		return 0, lastErr
	}
	return best, nil
}

func handshake(ctx context.Context, private, peer [32]byte, reserved [3]byte, ep netip.AddrPort) (time.Duration, error) {
	msg, sender, err := initiation(private, peer, reserved)
	if err != nil {
		return 0, err
	}
	var d net.Dialer
	c, err := d.DialContext(ctx, "udp", ep.String())
	if err != nil {
		return 0, err
	}
	defer c.Close()
	deadline := time.Now().Add(probeTimeout)
	if dl, ok := ctx.Deadline(); ok && dl.Before(deadline) {
		deadline = dl
	}
	_ = c.SetDeadline(deadline)
	start := time.Now()
	if _, err := c.Write(msg); err != nil {
		return 0, err
	}
	buf := make([]byte, 256)
	for {
		n, err := c.Read(buf)
		if err != nil {
			return 0, err
		}
		if isResponse(buf[:n], sender) == nil {
			return max(time.Since(start), time.Millisecond), nil
		}
	}
}

// Scan pings the endpoints, parallel at most at once, and returns them
// fastest first; those that did not answer come last.
func Scan(ctx context.Context, id *Identity, endpoints []netip.AddrPort, parallel int) []Result {
	results := make([]Result, len(endpoints))
	sem := make(chan struct{}, max(1, parallel))
	var wg sync.WaitGroup
	for i, ep := range endpoints {
		wg.Add(1)
		go func() {
			defer wg.Done()
			select {
			case sem <- struct{}{}:
			case <-ctx.Done():
				results[i] = Result{Endpoint: ep.String(), PingMS: -1, Error: ctx.Err().Error()}
				return
			}
			defer func() { <-sem }()
			d, err := Ping(ctx, id, ep)
			r := Result{Endpoint: ep.String(), PingMS: d.Milliseconds()}
			if err != nil {
				r.PingMS, r.Error = -1, err.Error()
			}
			results[i] = r
		}()
	}
	wg.Wait()
	sort.SliceStable(results, func(i, j int) bool {
		a, b := results[i].PingMS, results[j].PingMS
		if (a < 0) != (b < 0) {
			return b < 0
		}
		return a < b
	})
	return results
}
