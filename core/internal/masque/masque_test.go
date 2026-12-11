package masque

import (
	"context"
	"errors"
	"math/rand/v2"
	"net/netip"
	"sync/atomic"
	"testing"
	"time"
)

func TestParseTransport(t *testing.T) {
	for in, want := range map[string]Transport{
		"h2": TransportH2, "HTTP2": TransportH2, "http/2": TransportH2,
		"h3": TransportH3, "quic": TransportH3, "": TransportAuto, "x": TransportAuto, "auto": TransportAuto,
	} {
		if got := ParseTransport(in); got != want {
			t.Errorf("ParseTransport(%q) = %q, want %q", in, got, want)
		}
	}
}

func TestNormalize(t *testing.T) {
	o, err := Options{SNI: "  ChatGPT.com "}.Normalize()
	if err != nil || o.SNI != "chatgpt.com" || o.Transport != TransportAuto {
		t.Fatalf("got %+v, %v", o, err)
	}
	o, err = Options{}.Normalize()
	if err != nil || o.SNI != DefaultSNI {
		t.Fatalf("default SNI: got %+v, %v", o, err)
	}
	if DefaultSNI == "www.cloudflare.com" {
		t.Fatal("the default name must not be www.cloudflare.com")
	}
	for _, bad := range []Options{{SNI: "a b.com"}, {SNI: "localhost"}, {SNI: "x.com/path"}, {Endpoint: "1.2.3.4"}} {
		if _, err := bad.Normalize(); err == nil {
			t.Errorf("%+v: no error", bad)
		}
	}
	if _, err := (Options{Endpoint: "[2606:4700:103::2]:443"}).Normalize(); err != nil {
		t.Fatal(err)
	}
}

func TestAttemptsOrder(t *testing.T) {
	// Iran on auto: HTTP/2 first, IPv6 first when preferred, a second
	// name on IPv4.
	got := Attempts(Options{Transport: TransportAuto, SNI: "chatgpt.com", PreferIPv6: true, Iran: true})
	want := []string{
		"h2/v6/chatgpt.com", "h2/v4/chatgpt.com", "h2/v4/www.chatgpt.com", "h2/v4/gemini.google.com", "h2/v4/speedtest.net",
		"h2/v4/tgju.org", "h2/v4/chat.openai.com",
		"h3/v6/chatgpt.com", "h3/v4/chatgpt.com", "h3/v4/www.chatgpt.com",
	}
	if len(got) != len(want) {
		t.Fatalf("got %v", got)
	}
	for i := range want {
		if got[i].String() != want[i] {
			t.Errorf("attempt %d = %s, want %s", i, got[i], want[i])
		}
	}
	// Elsewhere HTTP/3 goes first.
	if a := Attempts(Options{SNI: "chatgpt.com"}); a[0].HTTP2 || a[0].IPv6 {
		t.Errorf("first attempt off Iran = %s", a[0])
	}
	// One transport only.
	for _, a := range Attempts(Options{Transport: TransportH3, SNI: "chatgpt.com"}) {
		if a.HTTP2 {
			t.Errorf("h3 only gave %s", a)
		}
	}
	// A fixed IPv6 gateway keeps only IPv6 attempts.
	for _, a := range Attempts(Options{Transport: TransportH2, SNI: "chatgpt.com", Endpoint: "[2606:4700:103::2]:443"}) {
		if !a.IPv6 {
			t.Errorf("fixed v6 gateway gave %s", a)
		}
	}
}

func TestAutoAttempts(t *testing.T) {
	h2, h3 := AutoAttempts("")
	if !h2[0].HTTP2 || !h2[0].IPv6 || h2[0].SNI != DefaultSNI {
		t.Errorf("first auto step = %s", h2[0])
	}
	if h2[1].IPv6 || h2[1].SNI == DefaultSNI {
		t.Errorf("second auto step should be IPv4 with another name, got %s", h2[1])
	}
	for _, a := range h3 {
		if a.HTTP2 {
			t.Errorf("h3 step %s", a)
		}
	}
}

func TestCandidates(t *testing.T) {
	rnd := rand.New(rand.NewPCG(1, 2))
	a := Attempt{HTTP2: true, SNI: DefaultSNI}
	c := Candidates(a, 12, rnd, "162.159.199.9:8443", "[2606:4700:103::5]:443", "bad")
	if len(c) != 12 {
		t.Fatalf("got %d candidates", len(c))
	}
	if c[0].String() != "162.159.199.9:8443" || c[1] != defaultH2V4 {
		t.Errorf("order: %v", c[:2])
	}
	seen := map[netip.AddrPort]bool{}
	for _, ap := range c {
		if seen[ap] {
			t.Errorf("duplicate %s", ap)
		}
		seen[ap] = true
		if !InRange(ap) || ap.Addr().Is6() {
			t.Errorf("%s is not an IPv4 gateway", ap)
		}
	}
	c6 := Candidates(Attempt{IPv6: true}, 6, rnd)
	if c6[0] != defaultH3V6 {
		t.Errorf("v6 default first: %v", c6)
	}
	for _, ap := range c6 {
		if !ap.Addr().Is6() || !InRange(ap) {
			t.Errorf("%s is not an IPv6 gateway", ap)
		}
	}
}

func TestScanRanksAndStopsEarly(t *testing.T) {
	cands := Candidates(Attempt{}, 10, rand.New(rand.NewPCG(3, 4)))
	delays := map[netip.AddrPort]time.Duration{cands[3]: 30 * time.Millisecond, cands[5]: 10 * time.Millisecond, cands[7]: 20 * time.Millisecond}
	probe := func(ctx context.Context, ep netip.AddrPort) (time.Duration, error) {
		if d, ok := delays[ep]; ok {
			return d, nil
		}
		return 0, errors.New("no answer")
	}
	res := Scan(context.Background(), Attempt{}, cands, 3, time.Second, 0, probe)
	if len(res) != len(cands) {
		t.Fatalf("got %d results", len(res))
	}
	if res[0].Endpoint != cands[5].String() || res[1].Endpoint != cands[7].String() || res[2].Endpoint != cands[3].String() {
		t.Errorf("ranking: %+v", res[:3])
	}
	if res[3].PingMS > 0 || res[3].Error == "" {
		t.Errorf("failed ones go last: %+v", res[3])
	}
	if Best(res) != cands[5].String() {
		t.Errorf("best = %s", Best(res))
	}

	var calls atomic.Int32
	all := func(ctx context.Context, ep netip.AddrPort) (time.Duration, error) {
		calls.Add(1)
		return time.Millisecond, nil
	}
	Scan(context.Background(), Attempt{}, cands, 1, time.Second, 2, all)
	if n := calls.Load(); n > 3 {
		t.Errorf("scan went on after enough worked: %d probes", n)
	}
}

func TestRankKeepsFailuresLast(t *testing.T) {
	r := []Result{{Endpoint: "a", PingMS: -1}, {Endpoint: "b", PingMS: 50}, {Endpoint: "c", PingMS: 5}}
	Rank(r)
	if r[0].Endpoint != "c" || r[1].Endpoint != "b" || r[2].Endpoint != "a" {
		t.Errorf("%+v", r)
	}
	if Best([]Result{{PingMS: -1}}) != "" {
		t.Error("best of failures")
	}
}

func TestIdentityAddresses(t *testing.T) {
	id := &Identity{Address4: "172.16.0.2", Address6: "2606:4700:110:8a36::1/128"}
	a := id.Addresses()
	if len(a) != 2 || a[0].String() != "172.16.0.2" || a[1].String() != "2606:4700:110:8a36::1" {
		t.Errorf("%v", a)
	}
	if hostOf("162.159.198.1:0") != "162.159.198.1" || hostOf("[2606:4700:103::1]:0") != "2606:4700:103::1" {
		t.Error("hostOf")
	}
}
