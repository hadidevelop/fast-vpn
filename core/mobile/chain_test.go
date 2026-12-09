package mobile

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"testing"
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
