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
	for _, m := range []string{"firefox", ModeFirefox, ModeAuto, ModeWarp, ModeMasque, ModeDnstt, ModeSSH} {
		for _, o := range []string{OuterMasque, OuterWarp, OuterPsiphon, OuterTor, "firefox", ModeFirefox} {
			if chainOK(m, o) {
				t.Fatalf("%s through %s should not be allowed", m, o)
			}
		}
	}
	for _, m := range []string{ModeXray, ModePsiphon, ModeTor} {
		if chainOK(m, "firefox") || chainOK(m, ModeFirefox) || chainOK(m, m) {
			t.Fatalf("%s: Firefox or itself allowed as the outer hop", m)
		}
	}
	if !chainOK(ModeXray, OuterMasque) || !chainOK(ModeXray, OuterWarp) || !chainOK(ModePsiphon, OuterTor) || !chainOK(ModeTor, OuterWarp) {
		t.Fatal("a supported chain is refused")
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
	udp    []netip.AddrPort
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
func (d *dnsTunnel) DialUDP(dst netip.AddrPort) (net.Conn, error) {
	d.mu.Lock()
	d.udp = append(d.udp, dst)
	d.mu.Unlock()
	return nil, errors.New("fake")
}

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

// UDP in a chain: the name is looked up through the tunnel (DNS over TCP),
// and the datagram path goes to the answer through the tunnel.
func TestTunnelDialUDPResolvesThroughTunnel(t *testing.T) {
	d := &dnsTunnel{}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	_, _ = tunnelDialUDP(ctx, d, "kcp.example.com:4000")
	d.mu.Lock()
	defer d.mu.Unlock()
	if len(d.udp) != 1 || d.udp[0].String() != "192.0.2.7:4000" {
		t.Fatalf("udp dialed %v", d.udp)
	}
	for _, a := range d.dialed {
		if a.Port() != 53 {
			t.Fatalf("TCP dial to %v", a)
		}
	}
	if _, err := tunnelDialUDP(ctx, nil, "1.2.3.4:1"); !errors.Is(err, errTunnelDown) {
		t.Fatalf("nil tunnel: %v", err)
	}
}

// Only the IP tunnels carry UDP as the outer hop.
func TestChainUDP(t *testing.T) {
	if !chainUDP[OuterMasque] || !chainUDP[OuterWarp] || chainUDP[OuterPsiphon] || chainUDP[OuterTor] {
		t.Fatalf("chainUDP = %v", chainUDP)
	}
}
