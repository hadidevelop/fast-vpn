// Package cfscan finds Cloudflare addresses that the user's own network
// still reaches ("clean IPs"). A CDN-fronted Xray config (VLESS, VMess or
// Trojan over ws, grpc, httpupgrade or xhttp behind Cloudflare) works
// through any Cloudflare edge address as long as its SNI and Host stay the
// same, so when the addresses its domain resolves to are filtered, one
// that is not can take their place.
//
// Each candidate is one address with a port Cloudflare serves HTTPS on.
// A probe opens TCP, completes a TLS handshake with the config's SNI (with
// a browser's ClientHello, verifying the certificate for that name) and,
// unless switched off, asks /cdn-cgi/trace over it: an address where the
// handshake passes but no data comes back (a common way of throttling) is
// not clean.
package cfscan

import (
	"bufio"
	"context"
	"crypto/x509"
	"errors"
	"math/rand/v2"
	"net"
	"net/netip"
	"slices"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/firefoxtls"
)

// IPv4Ranges and IPv6Ranges are Cloudflare's published edge ranges
// (https://www.cloudflare.com/ips-v4, /ips-v6).
var IPv4Ranges = []string{
	"173.245.48.0/20", "103.21.244.0/22", "103.22.200.0/22", "103.31.4.0/22",
	"141.101.64.0/18", "108.162.192.0/18", "190.93.240.0/20", "188.114.96.0/20",
	"197.234.240.0/22", "198.41.128.0/17", "162.158.0.0/15", "104.16.0.0/13",
	"104.24.0.0/14", "172.64.0.0/13", "131.0.72.0/22",
}

var IPv6Ranges = []string{
	"2400:cb00::/32", "2606:4700::/32", "2803:f800::/32", "2405:b500::/32",
	"2405:8100::/32", "2a06:98c0::/29", "2c0f:f248::/32",
}

// Ports are the HTTPS ports Cloudflare proxies.
var Ports = []int{443, 2053, 2083, 2087, 2096, 8443}

// HTTPSPort says whether Cloudflare proxies HTTPS on port.
func HTTPSPort(port int) bool { return slices.Contains(Ports, port) }

// DefaultSNI is asked when no config gives one.
const DefaultSNI = "speed.cloudflare.com"

const (
	// DefaultLimit is a quick scan: about a quarter of the /24 networks.
	DefaultLimit = 1500
	// MaxLimit bounds one scan.
	MaxLimit = 12000
	// v6PerRange is how many random addresses each IPv6 range gives.
	v6PerRange = 64
)

// Options shape a scan. Zero values take the defaults.
type Options struct {
	SNI      string
	Ports    []int
	IPv6     bool
	Limit    int
	Parallel int
	// Timeout bounds one probe (TCP, TLS and trace together).
	Timeout time.Duration
	// NoTrace stops after the handshake.
	NoTrace bool
	Roots   *x509.CertPool
	// Dial opens TCP; nil is a plain dialer (the core runs outside the VPN).
	Dial func(ctx context.Context, network, addr string) (net.Conn, error)
	// Rand picks candidates; nil is a random source.
	Rand *rand.Rand
}

// Result is one probe.
type Result struct {
	IP    string `json:"ip"`
	Port  int    `json:"port"`
	MS    int    `json:"ms"` // TCP connect plus TLS handshake; -1 failed
	TCPMS int    `json:"tcp_ms"`
	TLSMS int    `json:"tls_ms"`
	Colo  string `json:"colo,omitempty"`
	Error string `json:"error,omitempty"`
}

// Endpoint is the address:port of the result.
func (r Result) Endpoint() string { return net.JoinHostPort(r.IP, strconv.Itoa(r.Port)) }

// Progress is how far a scan got.
type Progress struct {
	Done  int `json:"done"`
	OK    int `json:"ok"`
	Total int `json:"total"`
}

func (o Options) withDefaults() Options {
	if o.SNI == "" {
		o.SNI = DefaultSNI
	}
	var ports []int
	for _, p := range o.Ports {
		if HTTPSPort(p) && !slices.Contains(ports, p) {
			ports = append(ports, p)
		}
	}
	if len(ports) == 0 {
		ports = []int{443}
	}
	o.Ports = ports
	if o.Limit <= 0 {
		o.Limit = DefaultLimit
	}
	if o.Limit > MaxLimit {
		o.Limit = MaxLimit
	}
	if o.Parallel <= 0 {
		o.Parallel = 32
	}
	if o.Parallel > 64 {
		o.Parallel = 64
	}
	if o.Timeout <= 0 {
		o.Timeout = 2500 * time.Millisecond
	}
	if o.Dial == nil {
		var d net.Dialer
		o.Dial = d.DialContext
	}
	if o.Rand == nil {
		o.Rand = rand.New(rand.NewPCG(rand.Uint64(), rand.Uint64()))
	}
	return o
}

// Candidates are the addresses a scan probes: one random host in each
// IPv4 /24 (and, with IPv6, random addresses in each IPv6 range), in
// random order, each on every port, at most Limit.
func Candidates(o Options) []netip.AddrPort {
	o = o.withDefaults()
	var addrs []netip.Addr
	for _, s := range IPv4Ranges {
		p := netip.MustParsePrefix(s).Masked()
		base := p.Addr().As4()
		n := 1 << max(0, 24-p.Bits())
		start := uint32(base[0])<<24 | uint32(base[1])<<16 | uint32(base[2])<<8
		for i := range n {
			v := start + uint32(i)<<8 + uint32(1+o.Rand.IntN(254))
			addrs = append(addrs, netip.AddrFrom4([4]byte{byte(v >> 24), byte(v >> 16), byte(v >> 8), byte(v)}))
		}
	}
	if o.IPv6 {
		for _, s := range IPv6Ranges {
			p := netip.MustParsePrefix(s).Masked()
			for range v6PerRange {
				addrs = append(addrs, randomIn(p, o.Rand))
			}
		}
	}
	o.Rand.Shuffle(len(addrs), func(i, j int) { addrs[i], addrs[j] = addrs[j], addrs[i] })
	out := make([]netip.AddrPort, 0, min(o.Limit, len(addrs)*len(o.Ports)))
	for _, a := range addrs {
		for _, port := range o.Ports {
			if len(out) == o.Limit {
				return out
			}
			out = append(out, netip.AddrPortFrom(a, uint16(port)))
		}
	}
	return out
}

func randomIn(p netip.Prefix, r *rand.Rand) netip.Addr {
	b := p.Addr().As16()
	for i := p.Bits(); i < 128; i++ {
		if r.IntN(2) == 1 {
			b[i/8] |= 1 << (7 - i%8)
		}
	}
	// Not the network's own ::0.
	if b[15] == 0 {
		b[15] = 1
	}
	return netip.AddrFrom16(b)
}

// Scan probes the candidates with at most Parallel probes at a time.
// onResult gets every probe as it finishes (from several goroutines, one
// at a time); onProgress gets the count. It returns the working ones,
// fastest first. Cancelling ctx stops it with what it has.
func Scan(ctx context.Context, o Options, onResult func(Result), onProgress func(Progress)) []Result {
	o = o.withDefaults()
	cands := Candidates(o)
	total := len(cands)
	var (
		mu       sync.Mutex
		good     []Result
		done, ok atomic.Int64
		next     atomic.Int64
		wg       sync.WaitGroup
	)
	report := func(r Result) {
		mu.Lock()
		defer mu.Unlock()
		if r.MS > 0 {
			good = append(good, r)
		}
		if onResult != nil {
			onResult(r)
		}
		if onProgress != nil {
			onProgress(Progress{Done: int(done.Load()), OK: int(ok.Load()), Total: total})
		}
	}
	for range min(o.Parallel, total) {
		wg.Go(func() {
			for ctx.Err() == nil {
				i := int(next.Add(1)) - 1
				if i >= total {
					return
				}
				r := Probe(ctx, o, cands[i])
				if ctx.Err() != nil {
					return
				}
				if r.MS > 0 {
					ok.Add(1)
				}
				done.Add(1)
				report(r)
			}
		})
	}
	wg.Wait()
	mu.Lock()
	defer mu.Unlock()
	Sort(good)
	return good
}

// Sort orders results fastest first, failed ones last.
func Sort(rs []Result) {
	slices.SortStableFunc(rs, func(a, b Result) int {
		switch {
		case a.MS > 0 && b.MS <= 0:
			return -1
		case a.MS <= 0 && b.MS > 0:
			return 1
		}
		return a.MS - b.MS
	})
}

// Probe measures one address. Options must already carry their defaults
// when called from Scan; a direct call fills them in.
func Probe(ctx context.Context, o Options, ap netip.AddrPort) Result {
	if o.Dial == nil || o.Rand == nil {
		o = o.withDefaults()
	}
	r := Result{IP: ap.Addr().String(), Port: int(ap.Port()), MS: -1}
	ctx, cancel := context.WithTimeout(ctx, o.Timeout)
	defer cancel()
	t0 := time.Now()
	raw, err := o.Dial(ctx, "tcp", ap.String())
	if err != nil {
		r.Error = shortErr(err, "tcp")
		return r
	}
	defer raw.Close()
	if dl, ok := ctx.Deadline(); ok {
		_ = raw.SetDeadline(dl)
	}
	t1 := time.Now()
	r.TCPMS = ms(t1.Sub(t0))
	conn, err := firefoxtls.Handshake(ctx, raw, o.SNI, o.Roots, nil, "http/1.1")
	if err != nil {
		r.Error = shortErr(err, "tls")
		return r
	}
	t2 := time.Now()
	r.TLSMS = ms(t2.Sub(t1))
	if !o.NoTrace {
		colo, err := trace(conn, o.SNI)
		if err != nil {
			r.Error = shortErr(err, "trace")
			return r
		}
		r.Colo = colo
	}
	r.MS = max(1, r.TCPMS+r.TLSMS)
	return r
}

// trace asks Cloudflare's /cdn-cgi/trace and reads its colo.
func trace(c net.Conn, host string) (string, error) {
	req := "GET /cdn-cgi/trace HTTP/1.1\r\nHost: " + host +
		"\r\nUser-Agent: Mozilla/5.0\r\nAccept: */*\r\nConnection: close\r\n\r\n"
	if _, err := c.Write([]byte(req)); err != nil {
		return "", err
	}
	br := bufio.NewReaderSize(c, 4096)
	status, err := br.ReadString('\n')
	if err != nil {
		return "", err
	}
	if !strings.HasPrefix(status, "HTTP/1.") {
		return "", errors.New("not HTTP")
	}
	// Any answer means data flows; colo only comes with a 200.
	colo := ""
	for range 64 {
		line, err := br.ReadString('\n')
		if v, ok := strings.CutPrefix(strings.TrimSpace(line), "colo="); ok {
			colo = v
			break
		}
		if err != nil {
			break
		}
	}
	return colo, nil
}

func ms(d time.Duration) int { return int(d / time.Millisecond) }

func shortErr(err error, step string) string {
	if errors.Is(err, context.DeadlineExceeded) || isTimeout(err) {
		return step + ": timeout"
	}
	var ue x509.UnknownAuthorityError
	var he x509.HostnameError
	if errors.As(err, &ue) || errors.As(err, &he) || strings.Contains(err.Error(), "certificate") {
		return step + ": wrong certificate"
	}
	if strings.Contains(err.Error(), "reset") {
		return step + ": reset"
	}
	if strings.Contains(err.Error(), "refused") {
		return step + ": refused"
	}
	return step + ": failed"
}

func isTimeout(err error) bool {
	var ne net.Error
	return errors.As(err, &ne) && ne.Timeout()
}
