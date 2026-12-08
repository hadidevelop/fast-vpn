package mobile

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"sync"
	"testing"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/tun"
	"golang.org/x/net/dns/dnsmessage"
)

// recordPath is a stream path that remembers what it was asked to dial.
type recordPath struct {
	mu      sync.Mutex
	targets []string
}

func (p *recordPath) Dial(_ context.Context, target string) (net.Conn, error) {
	p.mu.Lock()
	p.targets = append(p.targets, target)
	p.mu.Unlock()
	a, b := net.Pipe()
	go func() { _ = b.Close() }()
	return a, nil
}
func (p *recordPath) Close()      {}
func (p *recordPath) Via() string { return "test" }

func (p *recordPath) last() string {
	p.mu.Lock()
	defer p.mu.Unlock()
	if len(p.targets) == 0 {
		return ""
	}
	return p.targets[len(p.targets)-1]
}

func setSessions(t *testing.T, cur, pending *vpnSession) {
	t.Helper()
	vpnMu.Lock()
	vpnCur, vpnPending = cur, pending
	vpnMu.Unlock()
	t.Cleanup(func() {
		vpnMu.Lock()
		vpnCur, vpnPending = nil, nil
		vpnMu.Unlock()
		vpnEndedAt.Store(0)
	})
}

func streamSession(p streamPath) *vpnSession {
	ctx, cancel := context.WithCancel(context.Background())
	s := &vpnSession{mode: ModeXray, ctx: ctx, cancel: cancel, started: time.Now(), path: p, fake: tun.NewMobileFakeDNS()}
	return s
}

// fakeAddr asks the session's fake DNS for name, as a device would.
func fakeAddr(t *testing.T, f *tun.FakeDNS, name string) netip.Addr {
	t.Helper()
	q := dnsmessage.Message{
		Header:    dnsmessage.Header{ID: 7, RecursionDesired: true},
		Questions: []dnsmessage.Question{{Name: dnsmessage.MustNewName(name + "."), Type: dnsmessage.TypeA, Class: dnsmessage.ClassINET}},
	}
	b, err := q.Pack()
	if err != nil {
		t.Fatal(err)
	}
	ans, err := f.Answer(b)
	if err != nil {
		t.Fatal(err)
	}
	var m dnsmessage.Message
	if err := m.Unpack(ans); err != nil {
		t.Fatal(err)
	}
	for _, r := range m.Answers {
		if a, ok := r.Body.(*dnsmessage.AResource); ok {
			return netip.AddrFrom4(a.A)
		}
	}
	t.Fatal("no A record")
	return netip.Addr{}
}

func TestSharedNoVPN(t *testing.T) {
	setSessions(t, nil, nil)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	start := time.Now()
	if _, err := sharedSession(ctx); !errors.Is(err, errNoVPN) {
		t.Fatalf("err %v", err)
	}
	if time.Since(start) > time.Second {
		t.Fatal("waited with no VPN")
	}
}

// While the VPN connects, a shared connection waits for it instead of
// going to the Firefox proxy.
func TestSharedWaitsForConnectingVPN(t *testing.T) {
	p := &recordPath{}
	s := streamSession(p)
	setSessions(t, nil, s)
	go func() {
		time.Sleep(300 * time.Millisecond)
		vpnMu.Lock()
		vpnCur, vpnPending = s, nil
		vpnMu.Unlock()
	}()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	c, err := dialShared(ctx, "example.com:443", "192.168.43.5")
	if err != nil {
		t.Fatal(err)
	}
	c.Close()
	if got := p.last(); got != "example.com:443" {
		t.Fatalf("dialed %q", got)
	}
}

// Between two sessions of the app's reconnect loop the connection waits
// within its own limit.
func TestSharedWaitsBetweenSessions(t *testing.T) {
	setSessions(t, nil, nil)
	vpnEndedAt.Store(time.Now().UnixNano())
	ctx, cancel := context.WithTimeout(context.Background(), 400*time.Millisecond)
	defer cancel()
	if _, err := sharedSession(ctx); err == nil || errors.Is(err, errNoVPN) {
		t.Fatalf("err %v", err)
	}
	vpnEndedAt.Store(time.Now().Add(-2 * reconnectGap).UnixNano())
	if _, err := sharedSession(context.Background()); !errors.Is(err, errNoVPN) {
		t.Fatalf("long after the VPN stopped: %v", err)
	}
}

// A device that asked the phone's VPN DNS holds a fake address; it goes
// out as the name.
func TestSharedFakeAddress(t *testing.T) {
	p := &recordPath{}
	s := streamSession(p)
	setSessions(t, s, nil)
	addr := fakeAddr(t, s.fake, "blocked.example")
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	c, err := dialShared(ctx, netip.AddrPortFrom(addr, 443).String(), "192.168.43.5")
	if err != nil {
		t.Fatal(err)
	}
	c.Close()
	if got := p.last(); got != "blocked.example:443" {
		t.Fatalf("dialed %q", got)
	}
}

func TestSharedRefusesFilterAndOwnAddresses(t *testing.T) {
	p := &recordPath{}
	setSessions(t, streamSession(p), nil)
	for _, target := range []string{"10.10.34.35:443", "172.19.0.2:53"} {
		if _, err := dialShared(context.Background(), target, "192.168.43.5"); err == nil {
			t.Fatalf("%s was dialed", target)
		}
	}
	if p.last() != "" {
		t.Fatalf("dialed %q", p.last())
	}
}

// A stream session whose path is being replaced is waited for.
func TestSharedWaitsForPath(t *testing.T) {
	s := streamSession(nil)
	s.path = nil
	setSessions(t, s, nil)
	p := &recordPath{}
	go func() {
		time.Sleep(300 * time.Millisecond)
		s.setPath(p)
	}()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	c, err := dialShared(ctx, "example.com:80", "192.168.43.5")
	if err != nil {
		t.Fatal(err)
	}
	c.Close()
	if p.last() != "example.com:80" {
		t.Fatalf("dialed %q", p.last())
	}
}

func TestNameCache(t *testing.T) {
	var c nameCache
	if _, ok := c.get("a"); ok {
		t.Fatal("empty cache answered")
	}
	want := []netip.Addr{netip.MustParseAddr("192.0.2.7")}
	c.put("a", want)
	if got, ok := c.get("a"); !ok || got[0] != want[0] {
		t.Fatalf("got %v %v", got, ok)
	}
	for i := 0; i < maxNames+1; i++ {
		c.put(string(rune('b'+i%20))+string(rune(i)), want)
	}
	c.mu.Lock()
	n := len(c.m)
	c.mu.Unlock()
	if n > maxNames {
		t.Fatalf("cache grew to %d", n)
	}
}
