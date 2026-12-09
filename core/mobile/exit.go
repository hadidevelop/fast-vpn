package mobile

import (
	"bufio"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"strings"
	"time"
	"unicode"

	"github.com/armanlife/arman-vpn-client/core/internal/service"
	"github.com/armanlife/arman-vpn-client/core/internal/tun"
)

// The exit: the public address the phone's traffic leaves from, and its
// country and city, for Home.
//
// While the VPN runs it is asked through the VPN the way a shared device's
// connection goes (dialShared), so it is right in every mode. With
// ?direct=1 and no VPN session it is asked directly, for the address the
// phone has without the VPN.
//
// Several HTTPS sources are asked at once (each started a little after the
// one before, so a quick first answer spares the others), each bounded by
// a short timeout. The first valid address wins; when it came without a
// city, a source that names one for the same address is waited for a
// moment. Every source is HTTPS with the system's roots.
type exitSource struct {
	url string
	// parse reads the body.
	parse func([]byte) (Exit, error)
}

var exitSources = []exitSource{
	// Cloudflare's trace at its own address: no name to look up.
	{"https://1.1.1.1/cdn-cgi/trace", parseTrace},
	{"https://api.ip.sb/geoip", parseGeoJSON},
	{"https://ipinfo.io/json", parseGeoJSON},
	{"https://www.cloudflare.com/cdn-cgi/trace", parseTrace},
	{"https://ipwho.is/", parseGeoJSON},
	{"https://get.geojs.io/v1/ip/geo.json", parseGeoJSON},
}

// cloudflareSources are the sources asked with ?sources=cloudflare: the
// user chose to tell no one but Cloudflare (whose resolver and WARP the
// app uses anyway) where the phone is.
var cloudflareSources = []exitSource{
	{"https://1.1.1.1/cdn-cgi/trace", parseTrace},
	{"https://www.cloudflare.com/cdn-cgi/trace", parseTrace},
}

// exitSourcesFor is the list a ?sources= value names; any other value is
// every source.
func exitSourcesFor(name string) []exitSource {
	if name == "cloudflare" {
		return cloudflareSources
	}
	return exitSources
}

var (
	// exitEach bounds one source; exitTotal the whole answer.
	exitEach  = 9 * time.Second
	exitTotal = 15 * time.Second
	// exitStagger is the pause before each next source starts.
	exitStagger = 250 * time.Millisecond
	// exitCityWait is how long a first answer without a city waits for a
	// source that names one.
	exitCityWait = 1500 * time.Millisecond
)

// exitClient names these connections where the core counts them.
const exitClient = "exit"

// Exit is what GET /api/mobile/exit answers.
type Exit struct {
	IP      string `json:"ip"`
	Country string `json:"country"`
	City    string `json:"city,omitempty"`
	Source  string `json:"source"`
	MS      int64  `json:"ms"`
	Direct  bool   `json:"direct,omitempty"`
}

type exitDialer func(ctx context.Context, addr string) (net.Conn, error)

// exitDial is how the lookup reaches the internet through the VPN; tests
// replace it.
var exitDial exitDialer = func(ctx context.Context, addr string) (net.Conn, error) {
	return dialShared(ctx, addr, exitClient)
}

// exitDirectDial reaches the internet without the VPN (the core runs
// outside it); tests replace it.
var exitDirectDial exitDialer = func(ctx context.Context, addr string) (net.Conn, error) {
	var d net.Dialer
	return d.DialContext(ctx, "tcp", addr)
}

func handleExit(w http.ResponseWriter, r *http.Request) {
	ctx, cancel := context.WithTimeout(r.Context(), exitTotal)
	defer cancel()
	dial := exitDial
	direct := r.URL.Query().Get("direct") == "1"
	if direct {
		// The direct address only while no VPN runs or connects: asked
		// then, it would name the address the VPN hides.
		vpnMu.Lock()
		busy := vpnCur != nil || vpnPending != nil
		vpnMu.Unlock()
		if busy {
			service.WriteJSON(w, http.StatusConflict, map[string]string{"error": "the VPN is on"})
			return
		}
		dial = exitDirectDial
	} else if _, err := sharedSession(ctx); err != nil {
		code := http.StatusConflict
		if !errors.Is(err, errNoVPN) {
			code = http.StatusGatewayTimeout
		}
		service.WriteJSON(w, code, map[string]string{"error": err.Error()})
		return
	}
	e, err := lookupExitFrom(ctx, dial, exitSourcesFor(r.URL.Query().Get("sources")))
	if err != nil {
		service.WriteJSON(w, http.StatusBadGateway, map[string]string{"error": err.Error()})
		return
	}
	e.Direct = direct
	service.WriteJSON(w, http.StatusOK, e)
}

type exitAnswer struct {
	e   Exit
	err error
	src string
}

// lookupExit asks every source through dial, at once, and returns the
// first valid address (with a city when one comes soon enough).
func lookupExit(ctx context.Context, dial exitDialer) (Exit, error) {
	return lookupExitFrom(ctx, dial, exitSources)
}

// lookupExitFrom is lookupExit with the sources given.
func lookupExitFrom(ctx context.Context, dial exitDialer, sources []exitSource) (Exit, error) {
	if len(sources) == 0 {
		return Exit{}, errors.New("no source to ask")
	}
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	tr := exitTransport(dial)
	defer tr.CloseIdleConnections()
	client := &http.Client{
		Transport: tr,
		Timeout:   exitEach,
		// A source that redirects is not answering the question.
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}

	start := time.Now()
	answers := make(chan exitAnswer, len(sources))
	for i, src := range sources {
		go func(i int, src exitSource) {
			if i > 0 {
				select {
				case <-ctx.Done():
					answers <- exitAnswer{err: ctx.Err(), src: hostOf(src.url)}
					return
				case <-time.After(time.Duration(i) * exitStagger):
				}
			}
			e, err := askExit(ctx, client, src)
			answers <- exitAnswer{e: e, err: err, src: hostOf(src.url)}
		}(i, src)
	}

	var (
		best    *Exit
		errs    []error
		pending = len(sources)
		wait    <-chan time.Time
	)
	finish := func(e Exit) Exit {
		e.MS = max(time.Since(start).Milliseconds(), 1)
		return e
	}
	for pending > 0 {
		select {
		case a := <-answers:
			pending--
			if a.err != nil {
				errs = append(errs, fmt.Errorf("%s: %w", a.src, a.err))
				continue
			}
			a.e.Source = a.src
			switch {
			case best == nil:
				e := a.e
				if e.City != "" {
					return finish(e), nil
				}
				best = &e
				wait = time.After(exitCityWait)
			case sameAddr(best.IP, a.e.IP) && a.e.City != "":
				// Same address, now with a city.
				e := *best
				e.City = a.e.City
				if e.Country == "" {
					e.Country = a.e.Country
				}
				return finish(e), nil
			case best.Country == "" && a.e.Country != "" && sameAddr(best.IP, a.e.IP):
				best.Country = a.e.Country
			}
		case <-wait:
			return finish(*best), nil
		case <-ctx.Done():
			if best != nil {
				return finish(*best), nil
			}
			errs = append(errs, ctx.Err())
			return Exit{}, errors.Join(errs...)
		}
	}
	if best != nil {
		return finish(*best), nil
	}
	if len(errs) == 0 {
		return Exit{}, errors.New("no source answered")
	}
	return Exit{}, errors.Join(errs...)
}

// exitRoots are the roots the lookup trusts; nil is the system's (on
// Android, the ones useAndroidRoots points Go at). Tests set their own.
var exitRoots *x509.CertPool

// exitTransport is a fresh HTTP/1.1 transport over dial, with full
// certificate checks.
//
// It is built from nothing on purpose. A clone of http.DefaultTransport
// carries the default's TLS settings, whose ALPN list offers "h2" once the
// default transport set itself up; with HTTP/2 not attempted on the clone
// (needed for a custom dial), every server picked h2 and the client then
// spoke HTTP/1.1 into it: "malformed HTTP response" from each source, so
// no address was ever found, in any mode, since the chip came in.
func exitTransport(dial exitDialer) *http.Transport {
	return &http.Transport{
		Proxy:       nil,
		DialContext: func(ctx context.Context, _, addr string) (net.Conn, error) { return dial(ctx, addr) },
		TLSClientConfig: &tls.Config{
			RootCAs:    exitRoots,
			MinVersion: tls.VersionTLS12,
			NextProtos: []string{"http/1.1"},
		},
		ForceAttemptHTTP2:      false,
		DisableKeepAlives:      true,
		TLSHandshakeTimeout:    exitEach,
		ResponseHeaderTimeout:  exitEach,
		MaxResponseHeaderBytes: 32 << 10,
	}
}

func sameAddr(a, b string) bool {
	x, err1 := netip.ParseAddr(a)
	y, err2 := netip.ParseAddr(b)
	return err1 == nil && err2 == nil && x.Unmap() == y.Unmap()
}

func hostOf(u string) string {
	u = strings.TrimPrefix(u, "https://")
	if i := strings.IndexByte(u, '/'); i >= 0 {
		u = u[:i]
	}
	return strings.TrimSuffix(strings.TrimPrefix(u, "["), "]")
}

func askExit(ctx context.Context, client *http.Client, src exitSource) (Exit, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, src.url, nil)
	if err != nil {
		return Exit{}, err
	}
	req.Header.Set("User-Agent", "curl/8.5.0")
	req.Header.Set("Accept", "application/json, text/plain")
	resp, err := client.Do(req)
	if err != nil {
		return Exit{}, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return Exit{}, fmt.Errorf("answered %d", resp.StatusCode)
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, 16<<10))
	if err != nil {
		return Exit{}, err
	}
	return src.parse(body)
}

// parseTrace reads Cloudflare's trace: key=value lines, ip= and loc=.
func parseTrace(b []byte) (Exit, error) {
	var e Exit
	sc := bufio.NewScanner(strings.NewReader(string(b)))
	for sc.Scan() {
		k, v, ok := strings.Cut(strings.TrimSpace(sc.Text()), "=")
		if !ok {
			continue
		}
		switch k {
		case "ip":
			e.IP = v
		case "loc":
			e.Country = v
		}
	}
	return checkExit(e)
}

// parseGeoJSON reads the JSON answers: ip.sb ({"ip", "country_code",
// "city"}), ipinfo.io ({"ip", "country": code, "city"}), ipwho.is
// ({"success", "ip", "country_code", "city"}) and geojs.
func parseGeoJSON(b []byte) (Exit, error) {
	var g struct {
		IP          string `json:"ip"`
		Country     string `json:"country"`
		CountryCode string `json:"country_code"`
		City        string `json:"city"`
		Success     *bool  `json:"success"`
	}
	if err := json.Unmarshal(b, &g); err != nil {
		return Exit{}, err
	}
	if g.Success != nil && !*g.Success {
		return Exit{}, errors.New("the source failed")
	}
	cc := g.CountryCode
	if cc == "" && len(strings.TrimSpace(g.Country)) == 2 {
		cc = g.Country
	}
	return checkExit(Exit{IP: g.IP, Country: cc, City: g.City})
}

// checkExit keeps an answer only with a public unicast address; the country
// only when it is a real two-letter code, and the city only as plain text.
func checkExit(e Exit) (Exit, error) {
	ip, err := netip.ParseAddr(strings.TrimSpace(e.IP))
	if err != nil {
		return Exit{}, errors.New("no address in the answer")
	}
	ip = ip.Unmap().WithZone("")
	if !publicAddr(ip) {
		return Exit{}, fmt.Errorf("not a public address: %s", ip)
	}
	e.IP = ip.String()
	c := strings.ToUpper(strings.TrimSpace(e.Country))
	// "XX" and "T1" (Tor) are not countries.
	if len(c) != 2 || c == "XX" || c == "T1" || c[0] < 'A' || c[0] > 'Z' || c[1] < 'A' || c[1] > 'Z' {
		c = ""
	}
	e.Country = c
	e.City = cleanCity(e.City)
	return e, nil
}

func publicAddr(ip netip.Addr) bool {
	if !ip.IsValid() || !ip.IsGlobalUnicast() || ip.IsPrivate() || ip.IsLoopback() ||
		ip.IsLinkLocalUnicast() || ip.IsMulticast() || ip.IsUnspecified() {
		return false
	}
	// Shared address space (carrier NAT), and the VPN's own and fake ones.
	if netip.MustParsePrefix("100.64.0.0/10").Contains(ip) {
		return false
	}
	return !tun.IsVPNAddress(ip) && !tun.IsFake(ip)
}

// cleanCity keeps a city name of letters, marks, spaces and a little
// punctuation, at most 48 runes; anything else is dropped.
func cleanCity(s string) string {
	s = strings.TrimSpace(s)
	if s == "" {
		return ""
	}
	n := 0
	for _, r := range s {
		n++
		if n > 48 {
			return ""
		}
		if !(unicode.IsLetter(r) || unicode.IsMark(r) || r == ' ' || r == '-' || r == '\'' || r == '.' || r == '(' || r == ')' || r == ',') {
			return ""
		}
	}
	return s
}
