package mobile

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestParseTrace(t *testing.T) {
	e, err := parseTrace([]byte("fl=1\nh=1.1.1.1\nip=104.28.1.2\nts=1\nvisit_scheme=https\nloc=NL\ntls=TLSv1.3\nwarp=on\n"))
	if err != nil || e.IP != "104.28.1.2" || e.Country != "NL" {
		t.Fatalf("got %+v, %v", e, err)
	}
	e, err = parseTrace([]byte("ip=2a09:bac1::1\nloc=T1\n"))
	if err != nil || e.IP != "2a09:bac1::1" || e.Country != "" {
		t.Fatalf("Tor country kept: %+v, %v", e, err)
	}
	if _, err := parseTrace([]byte("<html>blocked</html>")); err == nil {
		t.Fatal("a page with no address must fail")
	}
}

func TestParseGeoJSON(t *testing.T) {
	e, err := parseGeoJSON([]byte(`{"ip":"5.6.7.8","country_code":"de","country":"Germany","city":"Frankfurt am Main"}`))
	if err != nil || e.IP != "5.6.7.8" || e.Country != "DE" || e.City != "Frankfurt am Main" {
		t.Fatalf("ip.sb: got %+v, %v", e, err)
	}
	e, err = parseGeoJSON([]byte(`{"ip":"34.248.143.213","city":"Dublin","country":"IE"}`))
	if err != nil || e.Country != "IE" || e.City != "Dublin" {
		t.Fatalf("ipinfo: got %+v, %v", e, err)
	}
	if _, err := parseGeoJSON([]byte(`{"ip":"8.8.8.8","success":false}`)); err == nil {
		t.Fatal("ipwho.is failure must fail")
	}
	e, err = parseGeoJSON([]byte(`{"ip":"8.8.8.8","country_code":"US","city":"<script>"}`))
	if err != nil || e.City != "" {
		t.Fatalf("odd city kept: %+v, %v", e, err)
	}
}

func TestCheckExitRejectsPrivate(t *testing.T) {
	for _, ip := range []string{"10.0.0.1", "192.168.1.1", "127.0.0.1", "100.64.1.1", "172.19.0.1", "fe80::1", "::", "0.0.0.0", "not-an-ip", "1.2.3"} {
		if _, err := checkExit(Exit{IP: ip}); err == nil {
			t.Errorf("%s accepted", ip)
		}
	}
	e, err := checkExit(Exit{IP: "::ffff:1.2.3.4"})
	if err != nil || e.IP != "1.2.3.4" {
		t.Fatalf("mapped v4: %+v, %v", e, err)
	}
}

type exitStub struct {
	srv *httptest.Server
	mu  sync.Mutex
	// dialed host:port, in order.
	dialed []string
}

// newExitStub is a TLS server that, like the real sources, offers HTTP/2
// by ALPN. The lookup trusts its certificate for every name, as it would a
// real source's (no verification is turned off).
func newExitStub(t *testing.T, h http.HandlerFunc) *exitStub {
	t.Helper()
	cert, leaf := sourcesCert(t)
	srv := httptest.NewUnstartedServer(h)
	srv.EnableHTTP2 = true
	srv.TLS = &tls.Config{Certificates: []tls.Certificate{cert}}
	srv.StartTLS()
	s := &exitStub{srv: srv}
	t.Cleanup(s.srv.Close)
	pool := x509.NewCertPool()
	pool.AddCert(leaf)
	old := exitRoots
	exitRoots = pool
	t.Cleanup(func() { exitRoots = old })
	// Set up the default transport the way the running core has (its ALPN
	// list then offers h2): the lookup must not inherit that.
	_ = http.DefaultTransport.(*http.Transport).Clone()
	return s
}

func (s *exitStub) dial(ctx context.Context, addr string) (net.Conn, error) {
	s.mu.Lock()
	s.dialed = append(s.dialed, addr)
	s.mu.Unlock()
	return (&net.Dialer{}).DialContext(ctx, "tcp", s.srv.Listener.Addr().String())
}

func shortExitTimes(t *testing.T) {
	t.Helper()
	e, tot, st, cw := exitEach, exitTotal, exitStagger, exitCityWait
	exitEach, exitTotal, exitStagger, exitCityWait = 2*time.Second, 4*time.Second, 20*time.Millisecond, 300*time.Millisecond
	t.Cleanup(func() { exitEach, exitTotal, exitStagger, exitCityWait = e, tot, st, cw })
}

// A failing source does not hold the answer up, and the city of a later
// source with the same address is added to the trace's answer.
func TestLookupExitParallelWithCity(t *testing.T) {
	shortExitTimes(t)
	s := newExitStub(t, func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.Host == "1.1.1.1":
			_, _ = w.Write([]byte("ip=9.9.9.9\nloc=SE\n"))
		case strings.HasPrefix(r.Host, "api.ip.sb"):
			time.Sleep(50 * time.Millisecond)
			_, _ = w.Write([]byte(`{"ip":"9.9.9.9","country_code":"SE","city":"Stockholm"}`))
		default:
			http.Error(w, "no", http.StatusForbidden)
		}
	})
	e, err := lookupExit(context.Background(), s.dial)
	if err != nil || e.IP != "9.9.9.9" || e.Country != "SE" || e.City != "Stockholm" {
		t.Fatalf("got %+v, %v", e, err)
	}
}

// With no city anywhere the first address still comes back.
func TestLookupExitWithoutCity(t *testing.T) {
	shortExitTimes(t)
	s := newExitStub(t, func(w http.ResponseWriter, r *http.Request) {
		if strings.HasPrefix(r.Host, "www.cloudflare.com") {
			_, _ = w.Write([]byte("ip=9.9.9.9\nloc=SE\n"))
			return
		}
		http.Error(w, "no", http.StatusForbidden)
	})
	e, err := lookupExit(context.Background(), s.dial)
	if err != nil || e.IP != "9.9.9.9" || e.Country != "SE" || e.Source != "www.cloudflare.com" {
		t.Fatalf("got %+v, %v", e, err)
	}
}

// One source that hangs does not keep the others from answering.
func TestLookupExitHangingSource(t *testing.T) {
	shortExitTimes(t)
	s := newExitStub(t, func(w http.ResponseWriter, r *http.Request) {
		if r.Host == "1.1.1.1" {
			select {
			case <-r.Context().Done():
			case <-time.After(5 * time.Second):
			}
			return
		}
		if strings.HasPrefix(r.Host, "ipinfo.io") {
			_, _ = w.Write([]byte(`{"ip":"5.6.7.8","country":"DE","city":"Berlin"}`))
			return
		}
		http.Error(w, "no", http.StatusForbidden)
	})
	start := time.Now()
	e, err := lookupExit(context.Background(), s.dial)
	if err != nil || e.IP != "5.6.7.8" || e.City != "Berlin" {
		t.Fatalf("got %+v, %v", e, err)
	}
	if time.Since(start) > 2*time.Second {
		t.Fatalf("took %s", time.Since(start))
	}
}

func TestLookupExitAllFail(t *testing.T) {
	shortExitTimes(t)
	s := newExitStub(t, func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte("ip=10.0.0.1\n"))
	})
	if _, err := lookupExit(context.Background(), s.dial); err == nil {
		t.Fatal("private addresses must not be an answer")
	}
}

func TestExitWithoutVPN(t *testing.T) {
	rec := httptest.NewRecorder()
	handleExit(rec, httptest.NewRequest("GET", "/api/mobile/exit", nil))
	if rec.Code != http.StatusConflict {
		t.Fatalf("status %d, want 409 with no VPN", rec.Code)
	}
}

// The direct address is refused while a VPN session runs.
func TestExitDirectRefusedWithVPN(t *testing.T) {
	vpnMu.Lock()
	vpnCur = &vpnSession{mode: ModeWarp}
	vpnMu.Unlock()
	defer func() {
		vpnMu.Lock()
		vpnCur = nil
		vpnMu.Unlock()
	}()
	rec := httptest.NewRecorder()
	handleExit(rec, httptest.NewRequest("GET", "/api/mobile/exit?direct=1", nil))
	if rec.Code != http.StatusConflict {
		t.Fatalf("status %d, want 409 with the VPN on", rec.Code)
	}
}

// sourcesCert is a self-signed certificate for every source's name and
// address.
func sourcesCert(t *testing.T) (tls.Certificate, *x509.Certificate) {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	tmpl := &x509.Certificate{
		SerialNumber:          big.NewInt(1),
		Subject:               pkix.Name{CommonName: "exit sources"},
		NotBefore:             time.Now().Add(-time.Hour),
		NotAfter:              time.Now().Add(time.Hour),
		KeyUsage:              x509.KeyUsageDigitalSignature | x509.KeyUsageCertSign,
		ExtKeyUsage:           []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		BasicConstraintsValid: true,
		IsCA:                  true,
	}
	for _, src := range append(append([]exitSource{}, exitSources...), exitSource{url: leakV6URL}) {
		h := hostOf(src.url)
		if ip := net.ParseIP(h); ip != nil {
			tmpl.IPAddresses = append(tmpl.IPAddresses, ip)
		} else {
			tmpl.DNSNames = append(tmpl.DNSNames, h)
		}
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	leaf, err := x509.ParseCertificate(der)
	if err != nil {
		t.Fatal(err)
	}
	return tls.Certificate{Certificate: [][]byte{der}, PrivateKey: key, Leaf: leaf}, leaf
}

// The network that holds the address is read from each source's shape.
func TestParseGeoJSONOrg(t *testing.T) {
	cases := []struct {
		body string
		org  string
		asn  int
	}{
		{`{"ip":"5.200.1.1","country":"IR","city":"Qom","org":"AS44244 Iran Cell Service and Communication Company"}`, "Iran Cell Service and Communication Company", 44244},
		{`{"ip":"5.200.1.1","country_code":"IR","asn":197207,"asn_organization":"Mobile Communication Company of Iran PLC","isp":"MCCI"}`, "Mobile Communication Company of Iran PLC", 197207},
		{`{"ip":"5.200.1.1","success":true,"country_code":"IR","connection":{"asn":58224,"org":"Iran Telecommunication Company PJS","isp":"TCI"}}`, "Iran Telecommunication Company PJS", 58224},
		{`{"ip":"5.200.1.1","country_code":"IR","asn":"AS31549","organization_name":"Aria Shatel PJSC"}`, "Aria Shatel PJSC", 31549},
		{`{"ip":"5.200.1.1","country_code":"IR","org":"<b>x</b>"}`, "", 0},
	}
	for _, c := range cases {
		e, err := parseGeoJSON([]byte(c.body))
		if err != nil || e.Org != c.org || e.ASN != c.asn {
			t.Fatalf("%s: %+v, %v", c.body, e, err)
		}
	}
}

// A first answer without the network waits for a source that names it.
func TestLookupExitWaitsForOrg(t *testing.T) {
	shortExitTimes(t)
	s := newExitStub(t, func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.Host == "1.1.1.1":
			_, _ = w.Write([]byte("ip=9.9.9.9\nloc=SE\n"))
		case strings.HasPrefix(r.Host, "ipinfo.io"):
			time.Sleep(60 * time.Millisecond)
			_, _ = w.Write([]byte(`{"ip":"9.9.9.9","country":"SE","city":"Kista","org":"AS1 Example Net"}`))
		default:
			http.Error(w, "no", http.StatusForbidden)
		}
	})
	e, err := lookupExit(context.Background(), s.dial)
	if err != nil || e.IP != "9.9.9.9" || e.Org != "Example Net" || e.ASN != 1 || e.City != "Kista" {
		t.Fatalf("got %+v, %v", e, err)
	}
}

func TestExitUserAgent(t *testing.T) {
	if ua := exitUserAgent("https://api.ip.sb/geoip"); !strings.HasPrefix(ua, "Mozilla/") {
		t.Fatalf("ip.sb gets %q (it answers 403 to curl)", ua)
	}
	if ua := exitUserAgent("https://api-ipv4.ip.sb/geoip"); !strings.HasPrefix(ua, "Mozilla/") {
		t.Fatalf("api-ipv4.ip.sb gets %q", ua)
	}
	if ua := exitUserAgent("https://www.cloudflare.com/cdn-cgi/trace"); ua != "curl/8.5.0" {
		t.Fatalf("cloudflare gets %q", ua)
	}
}
