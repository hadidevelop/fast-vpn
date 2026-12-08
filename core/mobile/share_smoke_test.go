//go:build with_gvisor

package mobile

import (
	"context"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"testing"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/masque"
	"github.com/armanlife/arman-vpn-client/core/internal/share"
)

// shareAddress is an address of this machine other than loopback, which
// sharing listens on as on the phone's Wi-Fi.
func shareAddress(t *testing.T) string {
	addrs, err := net.InterfaceAddrs()
	if err != nil {
		t.Skip(err)
	}
	for _, a := range addrs {
		if n, ok := a.(*net.IPNet); ok && n.IP.To4() != nil && !n.IP.IsLoopback() && !n.IP.IsLinkLocalUnicast() {
			return n.IP.String()
		}
	}
	t.Skip("no address but loopback")
	return ""
}

// fetchVia gets a page through the share with the proxy URL's scheme.
func fetchVia(proxy, page string) (int, error) {
	pu, err := url.Parse(proxy)
	if err != nil {
		return 0, err
	}
	cl := &http.Client{Timeout: 30 * time.Second, Transport: &http.Transport{Proxy: http.ProxyURL(pu)}}
	r, err := cl.Get(page)
	if err != nil {
		return 0, err
	}
	defer r.Body.Close()
	_, _ = io.Copy(io.Discard, io.LimitReader(r.Body, 1<<16))
	return r.StatusCode, nil
}

// TestSmokeShareMasque shares a MASQUE session over HTTP, SOCKS5 and
// SOCKS5 with names, on HTTP/2 and HTTP/3, and again after a network
// change made MASQUE open a new session.
func TestSmokeShareMasque(t *testing.T) {
	if os.Getenv("FASTVPN_SMOKE") == "" {
		t.Skip("FASTVPN_SMOKE is not set")
	}
	runDir = t.TempDir()
	addr := shareAddress(t)
	for _, tr := range []masque.Transport{masque.TransportH2, masque.TransportH3} {
		t.Run(string(tr), func(t *testing.T) {
			if err := masqueFor(runDir).SetOptions(masque.Options{SNI: masque.DefaultSNI, Transport: tr}); err != nil {
				t.Fatal(err)
			}
			s := smokeSession(t, ModeMasque)
			if err := s.connectMasque(masqueConnectTime, nil, 0); err != nil {
				t.Skipf("MASQUE %s does not connect here: %v", tr, err)
			}
			defer s.closeTunnels()
			setSessions(t, s, nil)
			ln, err := net.Listen("tcp", addr+":0")
			if err != nil {
				t.Fatal(err)
			}
			port := ln.Addr().(*net.TCPAddr).Port
			ln.Close()
			srv, err := share.Start(share.Config{Addresses: []string{addr}, Port: port}, dialShared)
			if err != nil {
				t.Fatal(err)
			}
			defer srv.Close()
			hp := net.JoinHostPort(addr, strconv.Itoa(port))
			check := func(when string) {
				for _, p := range []string{"http://" + hp, "socks5://" + hp, "socks5h://" + hp} {
					code, err := fetchVia(p, "https://one.one.one.one/cdn-cgi/trace")
					if err != nil || code != http.StatusOK {
						t.Errorf("%s %s: %d %v", when, p, code, err)
					}
				}
			}
			check("first")
			vpnNetworkChanged()
			ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
			defer cancel()
			for !s.masque.Tunnel().Up() && ctx.Err() == nil {
				time.Sleep(200 * time.Millisecond)
			}
			check("after the network changed")
		})
	}
}
