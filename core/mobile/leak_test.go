package mobile

import (
	"context"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

// A DNS server over TCP that answers every A question with addr.
func whoamiServer(t *testing.T, addr [4]byte, rcode dnsmessage.RCode) string {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = ln.Close() })
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func(c net.Conn) {
				defer c.Close()
				var hdr [2]byte
				if _, err := io.ReadFull(c, hdr[:]); err != nil {
					return
				}
				q := make([]byte, binary.BigEndian.Uint16(hdr[:]))
				if _, err := io.ReadFull(c, q); err != nil {
					return
				}
				var m dnsmessage.Message
				if m.Unpack(q) != nil || len(m.Questions) != 1 {
					return
				}
				m.Header.Response = true
				m.Header.RCode = rcode
				if rcode == dnsmessage.RCodeSuccess {
					m.Answers = []dnsmessage.Resource{{
						Header: dnsmessage.ResourceHeader{Name: m.Questions[0].Name, Type: dnsmessage.TypeA, Class: dnsmessage.ClassINET, TTL: 60},
						Body:   &dnsmessage.AResource{A: addr},
					}}
				}
				b, _ := m.Pack()
				out := make([]byte, 2+len(b))
				binary.BigEndian.PutUint16(out, uint16(len(b)))
				copy(out[2:], b)
				_, _ = c.Write(out)
			}(c)
		}
	}()
	return ln.Addr().String()
}

func TestWhoamiResolver(t *testing.T) {
	srv := whoamiServer(t, [4]byte{172, 70, 1, 2}, dnsmessage.RCodeSuccess)
	dial := func(ctx context.Context, addr string) (net.Conn, error) {
		if addr != "1.1.1.1:53" {
			t.Errorf("dialed %s", addr)
		}
		return (&net.Dialer{}).DialContext(ctx, "tcp", srv)
	}
	ips, err := whoamiResolver(context.Background(), dial, "1.1.1.1:53", "whoami.akamai.net.")
	if err != nil || len(ips) != 1 || ips[0] != "172.70.1.2" {
		t.Fatalf("got %v, %v", ips, err)
	}
}

func TestWhoamiResolverRejectsPrivateAndErrors(t *testing.T) {
	priv := whoamiServer(t, [4]byte{10, 0, 0, 1}, dnsmessage.RCodeSuccess)
	fail := whoamiServer(t, [4]byte{}, dnsmessage.RCodeServerFailure)
	for _, srv := range []string{priv, fail} {
		dial := func(ctx context.Context, _ string) (net.Conn, error) {
			return (&net.Dialer{}).DialContext(ctx, "tcp", srv)
		}
		if ips, err := whoamiResolver(context.Background(), dial, "1.1.1.1:53", "whoami.akamai.net."); err == nil {
			t.Fatalf("%s: got %v, want an error", srv, ips)
		}
	}
}

// IPv4 and DNS answer, IPv6 has no way out: the IPv6 row says so and the
// others are not held up by it.
func TestRunLeakTest(t *testing.T) {
	shortExitTimes(t)
	dnsSrv := whoamiServer(t, [4]byte{162, 158, 3, 4}, dnsmessage.RCodeSuccess)
	s := newExitStub(t, func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte("ip=9.9.9.9\nloc=SE\n"))
	})
	dial := func(ctx context.Context, addr string) (net.Conn, error) {
		switch {
		case addr == "1.1.1.1:53":
			return (&net.Dialer{}).DialContext(ctx, "tcp", dnsSrv)
		case strings.HasPrefix(addr, "[2606:"):
			return nil, errors.New("network is unreachable")
		}
		return s.dial(ctx, addr)
	}
	start := time.Now()
	got := runLeakTest(context.Background(), dial)
	if got.IPv4.IP != "9.9.9.9" || got.IPv4.Country != "SE" || got.IPv4.Error != "" {
		t.Errorf("ipv4 %+v", got.IPv4)
	}
	if got.IPv6.IP != "" || got.IPv6.Error == "" {
		t.Errorf("ipv6 %+v", got.IPv6)
	}
	if len(got.DNS.Resolvers) != 1 || got.DNS.Resolvers[0] != "162.158.3.4" {
		t.Errorf("dns %+v", got.DNS)
	}
	if time.Since(start) > 3*time.Second {
		t.Errorf("took %s", time.Since(start))
	}
}

// An IPv4 answer to the IPv6 question is not an IPv6 address.
func TestRunLeakTestOtherFamily(t *testing.T) {
	shortExitTimes(t)
	s := newExitStub(t, func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte("ip=9.9.9.9\nloc=SE\n"))
	})
	dial := func(ctx context.Context, addr string) (net.Conn, error) {
		if addr == "1.1.1.1:53" {
			return nil, errors.New("refused")
		}
		return s.dial(ctx, addr)
	}
	got := runLeakTest(context.Background(), dial)
	if got.IPv6.IP != "" || got.IPv6.Error == "" {
		t.Errorf("ipv6 %+v", got.IPv6)
	}
	if got.DNS.Error == "" {
		t.Errorf("dns %+v", got.DNS)
	}
}

func TestLeakWithoutVPN(t *testing.T) {
	rec := httptest.NewRecorder()
	handleLeak(rec, httptest.NewRequest("GET", "/api/mobile/leak", nil))
	if rec.Code != http.StatusConflict {
		t.Fatalf("status %d, want 409 with no VPN", rec.Code)
	}
}

func TestExitSourcesFor(t *testing.T) {
	cf := exitSourcesFor("cloudflare")
	if len(cf) == 0 {
		t.Fatal("no Cloudflare sources")
	}
	for _, s := range cf {
		h := hostOf(s.url)
		if h != "1.1.1.1" && !strings.HasSuffix(h, "cloudflare.com") {
			t.Errorf("%s is not Cloudflare", s.url)
		}
	}
	if len(exitSourcesFor("")) != len(exitSources) || len(exitSourcesFor("bogus")) != len(exitSources) {
		t.Error("the default must be every source")
	}
}

// With ?sources=cloudflare no other source is dialed.
func TestLookupExitCloudflareOnly(t *testing.T) {
	shortExitTimes(t)
	s := newExitStub(t, func(w http.ResponseWriter, r *http.Request) {
		if r.Host == "1.1.1.1" {
			http.Error(w, "no", http.StatusForbidden)
			return
		}
		_, _ = w.Write([]byte("ip=9.9.9.9\nloc=SE\n"))
	})
	e, err := lookupExitFrom(context.Background(), s.dial, exitSourcesFor("cloudflare"))
	if err != nil || e.IP != "9.9.9.9" || e.Source != "www.cloudflare.com" {
		t.Fatalf("got %+v, %v", e, err)
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, a := range s.dialed {
		h, _, _ := net.SplitHostPort(a)
		if h != "1.1.1.1" && h != "www.cloudflare.com" {
			t.Errorf("dialed %s", a)
		}
	}
}
