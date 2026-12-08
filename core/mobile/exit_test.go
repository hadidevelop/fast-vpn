package mobile

import (
	"context"
	"crypto/tls"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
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

func TestParseGeoIP(t *testing.T) {
	e, err := parseGeoIP([]byte(`{"ip":"5.6.7.8","country_code":"de","country":"Germany"}`))
	if err != nil || e.IP != "5.6.7.8" || e.Country != "DE" {
		t.Fatalf("got %+v, %v", e, err)
	}
}

// The lookup falls through to the next source when one fails, and dials
// only through the given dial.
func TestLookupExitFallsBack(t *testing.T) {
	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.Host == "1.1.1.1":
			http.Error(w, "no", http.StatusForbidden)
		case strings.HasPrefix(r.Host, "www.cloudflare.com"):
			_, _ = w.Write([]byte("ip=9.9.9.9\nloc=SE\n"))
		default:
			http.NotFound(w, r)
		}
	}))
	defer srv.Close()
	old := http.DefaultTransport.(*http.Transport).TLSClientConfig
	http.DefaultTransport.(*http.Transport).TLSClientConfig = &tls.Config{InsecureSkipVerify: true}
	defer func() { http.DefaultTransport.(*http.Transport).TLSClientConfig = old }()
	var dialed []string
	dial := func(ctx context.Context, addr string) (net.Conn, error) {
		dialed = append(dialed, addr)
		return (&net.Dialer{}).DialContext(ctx, "tcp", srv.Listener.Addr().String())
	}
	e, err := lookupExit(context.Background(), dial)
	if err != nil || e.IP != "9.9.9.9" || e.Country != "SE" || e.Source != "www.cloudflare.com" {
		t.Fatalf("got %+v, %v", e, err)
	}
	if len(dialed) != 2 || dialed[0] != "1.1.1.1:443" || dialed[1] != "www.cloudflare.com:443" {
		t.Fatalf("dialed %v", dialed)
	}
}

func TestExitWithoutVPN(t *testing.T) {
	rec := httptest.NewRecorder()
	handleExit(rec, httptest.NewRequest("GET", "/api/mobile/exit", nil))
	if rec.Code != http.StatusConflict {
		t.Fatalf("status %d, want 409 with no VPN", rec.Code)
	}
}
