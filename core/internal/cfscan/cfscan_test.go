package cfscan

import (
	"context"
	"encoding/base64"
	"crypto/x509"
	"fmt"
	"math/rand/v2"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/xray"
)

func TestCandidatesInRanges(t *testing.T) {
	o := Options{Limit: 100000, Ports: []int{443, 8443, 80}, IPv6: true, Rand: rand.New(rand.NewPCG(1, 2))}
	cs := Candidates(o)
	if len(cs) != MaxLimit {
		t.Fatalf("got %d candidates, want the cap %d", len(cs), MaxLimit)
	}
	var prefixes []netip.Prefix
	for _, s := range append(append([]string{}, IPv4Ranges...), IPv6Ranges...) {
		prefixes = append(prefixes, netip.MustParsePrefix(s))
	}
	seen := map[netip.AddrPort]bool{}
	for _, c := range cs {
		if c.Port() != 443 && c.Port() != 8443 {
			t.Fatalf("port %d: 80 is not an HTTPS port", c.Port())
		}
		in := false
		for _, p := range prefixes {
			if p.Contains(c.Addr()) {
				in = true
			}
		}
		if !in {
			t.Fatalf("%s is outside Cloudflare's ranges", c)
		}
		if seen[c] {
			t.Fatalf("%s twice", c)
		}
		seen[c] = true
		if c.Addr().Is4() {
			if b := c.Addr().As4(); b[3] == 0 || b[3] == 255 {
				t.Fatalf("%s is a network or broadcast address", c)
			}
		}
	}
	// One host per /24: 5956 networks in the published ranges.
	all := Candidates(Options{Limit: MaxLimit, Rand: rand.New(rand.NewPCG(3, 4))})
	if len(all) != 5956 {
		t.Fatalf("one per /24 gives %d, want 5956", len(all))
	}
	if d := Candidates(Options{}); len(d) != DefaultLimit {
		t.Fatalf("default limit %d", len(d))
	}
}

// A TLS server stands in for the edge: every candidate is dialled there.
func TestScanWithTrace(t *testing.T) {
	var traced atomic.Int64
	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/cdn-cgi/trace" {
			traced.Add(1)
			fmt.Fprint(w, "fl=1\nh=example.com\nip=1.2.3.4\ncolo=FRA\nloc=IR\n")
			return
		}
		http.NotFound(w, r)
	}))
	defer srv.Close()
	roots := x509.NewCertPool()
	roots.AddCert(srv.Certificate())
	target := srv.Listener.Addr().String()
	var dials atomic.Int64
	dial := func(ctx context.Context, network, addr string) (net.Conn, error) {
		ap := netip.MustParseAddrPort(addr)
		dials.Add(1)
		// Every third address is "filtered".
		if ap.Addr().As4()[2]%3 == 0 {
			return nil, &net.OpError{Op: "dial", Err: fmt.Errorf("connection refused")}
		}
		var d net.Dialer
		return d.DialContext(ctx, network, target)
	}
	var results, progress atomic.Int64
	var last Progress
	got := Scan(context.Background(), Options{
		SNI: "example.com", Limit: 60, Parallel: 8, Roots: roots, Dial: dial, Timeout: 5 * time.Second,
	}, func(Result) { results.Add(1) }, func(p Progress) { progress.Add(1); last = p })
	if dials.Load() != 60 || results.Load() != 60 || last.Done != 60 || last.Total != 60 {
		t.Fatalf("dials %d results %d progress %+v", dials.Load(), results.Load(), last)
	}
	if len(got) == 0 || len(got) != last.OK || int(traced.Load()) != len(got) {
		t.Fatalf("good %d, ok %d, traced %d", len(got), last.OK, traced.Load())
	}
	for i, r := range got {
		if r.MS <= 0 || r.Colo != "FRA" || r.Error != "" {
			t.Fatalf("result %+v", r)
		}
		if i > 0 && got[i-1].MS > r.MS {
			t.Fatal("not sorted fastest first")
		}
	}
}

func TestProbeWrongCertificateAndBlackhole(t *testing.T) {
	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {}))
	defer srv.Close()
	target := srv.Listener.Addr().String()
	dial := func(ctx context.Context, network, _ string) (net.Conn, error) {
		var d net.Dialer
		return d.DialContext(ctx, network, target)
	}
	ap := netip.MustParseAddrPort("104.16.1.1:443")
	// The system roots do not trust the test certificate.
	r := Probe(context.Background(), Options{SNI: "example.com", Dial: dial, Timeout: 3 * time.Second}, ap)
	if r.MS != -1 || !strings.HasPrefix(r.Error, "tls") {
		t.Fatalf("untrusted certificate passed: %+v", r)
	}
	// A server that accepts TCP and never answers: a timeout, quickly.
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			defer c.Close()
		}
	}()
	hole := func(ctx context.Context, network, _ string) (net.Conn, error) {
		var d net.Dialer
		return d.DialContext(ctx, network, ln.Addr().String())
	}
	t0 := time.Now()
	r = Probe(context.Background(), Options{SNI: "example.com", Dial: hole, Timeout: 300 * time.Millisecond}, ap)
	if r.MS != -1 || r.Error != "tls: timeout" || time.Since(t0) > 2*time.Second {
		t.Fatalf("blackhole: %+v after %s", r, time.Since(t0))
	}
}

func TestScanStopsOnCancel(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	var n atomic.Int64
	dial := func(ctx context.Context, _, _ string) (net.Conn, error) {
		if n.Add(1) == 5 {
			cancel()
		}
		<-ctx.Done()
		return nil, ctx.Err()
	}
	done := make(chan struct{})
	go func() {
		Scan(ctx, Options{Limit: 5000, Parallel: 4, Dial: dial}, nil, nil)
		close(done)
	}()
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("scan did not stop")
	}
	if n.Load() > 12 {
		t.Fatalf("%d probes after cancel", n.Load())
	}
}

func TestInspectAndRewrite(t *testing.T) {
	vm := `{"v":"2","ps":"cdn vm","add":"cdn.example.com","port":"8443","id":"b831381d-6324-4d53-ad4f-8cda48b30811","aid":"0","net":"ws","type":"none","host":"","path":"/ws","tls":"tls","sni":""}`
	vmLink := "vmess://" + b64std(vm)
	cases := []struct {
		name, link string
		sni, host  string
		port       int
		err        error
	}{
		{"vless ws tls", "vless://b831381d-6324-4d53-ad4f-8cda48b30811@cdn.example.com:443?type=ws&security=tls&path=%2Fws#My%20vless", "cdn.example.com", "cdn.example.com", 443, nil},
		{"vless ws sni+host", "vless://b831381d-6324-4d53-ad4f-8cda48b30811@1.2.3.4:2053?type=ws&security=tls&sni=a.example.org&host=b.example.org&path=%2F#x", "a.example.org", "b.example.org", 2053, nil},
		{"trojan grpc", "trojan://pass@t.example.net:443?type=grpc&serviceName=g&sni=t.example.net#t", "t.example.net", "t.example.net", 443, nil},
		{"vless xhttp no tls", "vless://b831381d-6324-4d53-ad4f-8cda48b30811@x.example.com:8080?type=xhttp&security=none&host=x.example.com#n", "x.example.com", "x.example.com", 8080, nil},
		{"vmess ws", vmLink, "cdn.example.com", "cdn.example.com", 8443, nil},
		{"reality", "vless://b831381d-6324-4d53-ad4f-8cda48b30811@r.example.com:443?type=tcp&security=reality&pbk=abc&sni=www.google.com#r", "", "", 0, ErrNotCDN},
		{"ws with only IPs", "vless://b831381d-6324-4d53-ad4f-8cda48b30811@1.2.3.4:443?type=ws&security=tls#r", "", "", 0, ErrNoName},
		{"ss", "ss://YWVzLTI1Ni1nY206cGFzcw@1.2.3.4:8388#s", "", "", 0, ErrNotCDN},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			got, err := Inspect(c.link)
			if err != c.err {
				t.Fatalf("err %v, want %v", err, c.err)
			}
			if err != nil {
				if _, rerr := Rewrite(c.link, "104.16.5.6", 0, ""); rerr == nil {
					t.Fatal("rewrote a config that is not CDN")
				}
				return
			}
			if got.SNI != c.sni || got.Host != c.host || got.Port != c.port {
				t.Fatalf("inspect %+v", got)
			}
			for _, ip := range []string{"104.16.5.6", "2606:4700::1"} {
				out, err := Rewrite(c.link, ip, 0, "· CF")
				if err != nil {
					t.Fatal(err)
				}
				// The copy is a config the core reads, at the new address,
				// with the same name for the CDN.
				x, err := xray.Parse(out)
				if err != nil {
					t.Fatalf("copy unreadable: %v\n%s", err, out)
				}
				if x.Address != ip || x.Port != c.port || !strings.HasSuffix(x.Name, "· CF") {
					t.Fatalf("copy %+v", x)
				}
				again, err := Inspect(out)
				if err != nil || again.SNI != c.sni || (got.Network != "grpc" && again.Host != c.host) {
					t.Fatalf("copy lost its name: %+v %v\n%s", again, err, out)
				}
			}
		})
	}
	// A new port when asked.
	out, err := Rewrite(cases[0].link, "104.16.5.6", 8443, "")
	if err != nil || !strings.Contains(out, "@104.16.5.6:8443?") {
		t.Fatalf("port: %s %v", out, err)
	}
	if _, err := Rewrite(cases[0].link, "cdn.example.com", 0, ""); err == nil {
		t.Fatal("a name was taken for an IP")
	}
}

func b64std(s string) string { return base64.StdEncoding.EncodeToString([]byte(s)) }
