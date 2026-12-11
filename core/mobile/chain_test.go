package mobile

import (
	"context"
	"errors"
	"io"
	"net"
	"net/netip"
	"sync"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

func TestChainMatrix(t *testing.T) {
	ok := [][]string{
		{ModeMasque, ModeXray},
		{ModeMasque, ModeWarp, ModePsiphon},
		{ModeFirefox, ModeXray},
		{ModeXray, ModeFirefox},
		{ModeTor, ModeXray},
		{ModeDirect, ModePsiphon, ModeXray},
		{ModeWarp, ModeXray, ModeFirefox},
		{ModeXray, ModeMasque, ModeXray},
		{ModeXray, ModeXray},
	}
	bad := [][]string{
		{ModeXray},
		{ModeMasque, ModeXray, ModeMasque},
		{ModeXray, ModeDirect},
		{ModeXray, ModeWarp},
		{ModeAuto, ModeXray},
		{ModeMasque, ModeWarp, ModeXray, ModePsiphon, ModeTor, ModeFirefox},
		{ModeMasque, ModeDnstt},
		{ModeMasque, ModeSSH},
	}
	hops := func(ms []string) []chainHop {
		var h []chainHop
		for _, m := range ms {
			h = append(h, chainHop{Mode: m})
		}
		return h
	}
	for _, c := range ok {
		if err := chainCheck(hops(c), tunRequest{}); err != nil {
			t.Fatalf("%v refused: %v", c, err)
		}
	}
	for _, c := range bad {
		if chainCheck(hops(c), tunRequest{}) == nil {
			t.Fatalf("%v allowed", c)
		}
	}
	// The older two-slot form still works.
	if !chainOK(ModeXray, OuterMasque) || !chainOK(ModePsiphon, OuterTor) || chainOK(ModeFirefox, OuterMasque) || chainOK(ModeXray, ModeXray) {
		t.Fatal("two-slot form")
	}
	c := &chainReq{Outer: OuterWarp}
	if h := c.hops(ModeXray); len(h) != 2 || h[0].Mode != ModeWarp || h[1].Mode != ModeXray {
		t.Fatalf("hops of the older form: %v", h)
	}
}

func TestHopXray(t *testing.T) {
	req := tunRequest{Xray: &xrayReq{Configs: []string{"a", "b"}, Pick: "a", Fragment: "b"}}
	if r := hopXray(req, chainHop{Mode: ModeXray}); r.Pick != "a" || len(r.Configs) != 2 || r.Fragment != "b" {
		t.Fatalf("default hop: %+v", r)
	}
	if r := hopXray(req, chainHop{Mode: ModeXray, Xray: &xrayReq{Pick: "b"}}); r.Pick != "b" || r.Fragment != "b" {
		t.Fatalf("own config: %+v", r)
	}
	if r := hopXray(tunRequest{}, chainHop{Mode: ModeXray, Xray: &xrayReq{Pick: "c"}}); r.Pick != "c" {
		t.Fatalf("no request config: %+v", r)
	}
}

type fakeTunnel struct{ got netip.AddrPort }

func (f *fakeTunnel) DialTCP(_ context.Context, dst netip.AddrPort) (net.Conn, error) {
	f.got = dst
	return nil, errors.New("fake")
}
func (f *fakeTunnel) DialUDP(netip.AddrPort) (net.Conn, error) { return nil, errors.New("fake") }

func TestTunnelDialAddress(t *testing.T) {
	f := &fakeTunnel{}
	_, _ = tunnelDial(context.Background(), f, "1.2.3.4:443")
	if f.got.String() != "1.2.3.4:443" {
		t.Fatalf("dialed %s", f.got)
	}
	if _, err := tunnelDial(context.Background(), f, "1.2.3.4:0"); err == nil {
		t.Fatal("port 0 accepted")
	}
	if _, err := tunnelDial(context.Background(), nil, "1.2.3.4:1"); !errors.Is(err, errTunnelDown) {
		t.Fatalf("nil tunnel: %v", err)
	}
}

// dnsTunnel answers DNS over TCP at the tunnel's resolver address with
// one A record, and records every address dialed.
type dnsTunnel struct {
	mu     sync.Mutex
	dialed []netip.AddrPort
}

func (d *dnsTunnel) DialTCP(_ context.Context, dst netip.AddrPort) (net.Conn, error) {
	d.mu.Lock()
	d.dialed = append(d.dialed, dst)
	d.mu.Unlock()
	if dst.Port() != 53 {
		return nil, errors.New("fake: not a resolver")
	}
	a, b := net.Pipe()
	go serveFakeDNS(b)
	return a, nil
}
func (d *dnsTunnel) DialUDP(netip.AddrPort) (net.Conn, error) { return nil, errors.New("fake") }

func serveFakeDNS(c net.Conn) {
	defer c.Close()
	for {
		var l [2]byte
		if _, err := io.ReadFull(c, l[:]); err != nil {
			return
		}
		q := make([]byte, int(l[0])<<8|int(l[1]))
		if _, err := io.ReadFull(c, q); err != nil {
			return
		}
		var p dnsmessage.Parser
		h, err := p.Start(q)
		if err != nil {
			return
		}
		qs, err := p.AllQuestions()
		if err != nil || len(qs) == 0 {
			return
		}
		bld := dnsmessage.NewBuilder(nil, dnsmessage.Header{ID: h.ID, Response: true, RecursionAvailable: true})
		_ = bld.StartQuestions()
		_ = bld.Question(qs[0])
		_ = bld.StartAnswers()
		if qs[0].Type == dnsmessage.TypeA {
			_ = bld.AResource(dnsmessage.ResourceHeader{Name: qs[0].Name, Class: dnsmessage.ClassINET, TTL: 60}, dnsmessage.AResource{A: [4]byte{192, 0, 2, 7}})
		}
		out, _ := bld.Finish()
		if _, err := c.Write(append([]byte{byte(len(out) >> 8), byte(len(out))}, out...)); err != nil {
			return
		}
	}
}

// A name in a chain is looked up through the tunnel, never the phone's
// resolver, and the server is then dialed at the answer.
func TestTunnelDialResolvesThroughTunnel(t *testing.T) {
	d := &dnsTunnel{}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	_, err := tunnelDial(ctx, d, "server.example.com:443")
	if err == nil {
		t.Fatal("the fake server dial should fail")
	}
	d.mu.Lock()
	defer d.mu.Unlock()
	sawDNS, sawServer := false, false
	for _, a := range d.dialed {
		switch {
		case a.Port() == 53 && (a.Addr() == netip.MustParseAddr("1.1.1.1") || a.Addr() == netip.MustParseAddr("1.0.0.1")):
			sawDNS = true
		case a.String() == "192.0.2.7:443":
			sawServer = true
		}
	}
	if !sawDNS || !sawServer {
		t.Fatalf("dialed %v", d.dialed)
	}
}

type udpTunnel struct{ got netip.AddrPort }

func (u *udpTunnel) DialTCP(context.Context, netip.AddrPort) (net.Conn, error) {
	return nil, errors.New("no tcp")
}
func (u *udpTunnel) DialUDP(dst netip.AddrPort) (net.Conn, error) {
	u.got = dst
	a, b := net.Pipe()
	b.Close()
	return a, nil
}

func TestChainUDP(t *testing.T) {
	u := &udpTunnel{}
	tcpOnly := &hopConn{name: "Xray", dial: func(context.Context, string) (net.Conn, error) { return nil, errors.New("x") }, close: func() {}}
	masque := tunnelHop("MASQUE", func() tunnelDialer { return u }, func() {})

	p := &chainPath{hops: []*hopConn{tcpOnly, masque}}
	if !p.CarriesUDP() {
		t.Fatal("a chain ending in MASQUE carries UDP")
	}
	c, err := p.DialUDP(context.Background(), "1.2.3.4:443")
	if err != nil {
		t.Fatal(err)
	}
	c.Close()
	if u.got != netip.MustParseAddrPort("1.2.3.4:443") {
		t.Fatalf("dialed %v", u.got)
	}

	q := &chainPath{hops: []*hopConn{masque, tcpOnly}}
	if q.CarriesUDP() {
		t.Fatal("a chain ending in Xray carries TCP only")
	}
	if _, err := q.DialUDP(context.Background(), "1.2.3.4:443"); !errors.Is(err, errNoUDP) {
		t.Fatalf("got %v", err)
	}
	var _ udpPath = p
}

func TestChainAwgRules(t *testing.T) {
	k := "qK4u0dLgyuXhq0rG5GVWVRlE7kc8qIAHhJ0yNs8p8Hc="
	req := tunRequest{Awg: &awgReq{Conf: "[Interface]\nPrivateKey = " + k + "\nAddress = 10.8.1.2/32\nJc = 4\nJmin = 40\nJmax = 70\n[Peer]\nPublicKey = " + k + "\nEndpoint = 192.0.2.1:51820\n"}}
	h := func(ms ...string) []chainHop {
		var out []chainHop
		for _, m := range ms {
			out = append(out, chainHop{Mode: m})
		}
		return out
	}
	for _, ok := range [][]chainHop{h(ModeAwg, ModeXray), h(ModeMasque, ModeAwg), h(ModeMasque, ModeWarp, ModeAwg, ModePsiphon), h(ModeAwg, ModeTor)} {
		if err := chainCheck(ok, req); err != nil {
			t.Fatalf("%v refused: %v", ok, err)
		}
	}
	for _, bad := range [][]chainHop{h(ModeXray, ModeAwg), h(ModeAwg, ModeAwg), h(ModePsiphon, ModeAwg)} {
		if chainCheck(bad, req) == nil {
			t.Fatalf("%v allowed", bad)
		}
	}
	if chainCheck(h(ModeAwg, ModeXray), tunRequest{}) == nil {
		t.Fatal("AmneziaWG without a config allowed")
	}
	if !streamMode(ModeAwg) {
		t.Fatal("AmneziaWG runs as a stream mode")
	}
}
