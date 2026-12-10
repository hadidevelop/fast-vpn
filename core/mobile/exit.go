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
	"strconv"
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
	// Org is the network that holds the address (its AS name, e.g.
	// "Iran Cell Service and Communication Company"), ASN its number.
	// Home names the operator from them; Iranian cities from geolocation
	// are often wrong, so the app shows the operator instead of a city.
	Org    string `json:"org,omitempty"`
	ASN    int    `json:"asn,omitempty"`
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
				if e.Org != "" {
					return finish(e), nil
				}
				best = &e
				wait = time.After(exitCityWait)
			case sameAddr(best.IP, a.e.IP):
				// Same address: fill in what the first answer lacked.
				if best.Country == "" {
					best.Country = a.e.Country
				}
				if best.City == "" {
					best.City = a.e.City
				}
				if best.Org == "" && a.e.Org != "" {
					best.Org, best.ASN = a.e.Org, a.e.ASN
					return finish(*best), nil
				}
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

// browserUA is a phone browser's User-Agent. ip.sb answers 403 to
// curl's (checked 2026-12-10: api.ip.sb/geoip 403 with curl/8.5.0, 200
// with this one), so its address check always failed.
const browserUA = "Mozilla/5.0 (Linux; Android 14; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

// exitUserAgent is the User-Agent for an address source: a browser's for
// ip.sb, curl's for the rest (some answer plain text only to curl).
func exitUserAgent(url string) string {
	if h := hostOf(url); h == "ip.sb" || strings.HasSuffix(h, ".ip.sb") {
		return browserUA
	}
	return "curl/8.5.0"
}

func askExit(ctx context.Context, client *http.Client, src exitSource) (Exit, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, src.url, nil)
	if err != nil {
		return Exit{}, err
	}
	req.Header.Set("User-Agent", exitUserAgent(src.url))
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
	var g map[string]any
	if err := json.Unmarshal(b, &g); err != nil {
		return Exit{}, err
	}
	if v, ok := g["success"].(bool); ok && !v {
		return Exit{}, errors.New("the source failed")
	}
	str := func(m map[string]any, k string) string { s, _ := m[k].(string); return strings.TrimSpace(s) }
	num := func(m map[string]any, k string) int {
		switch v := m[k].(type) {
		case float64:
			return int(v)
		case string:
			n, _ := strconv.Atoi(strings.TrimPrefix(strings.ToUpper(strings.TrimSpace(v)), "AS"))
			return n
		}
		return 0
	}
	cc := str(g, "country_code")
	if cc == "" && len(str(g, "country")) == 2 {
		cc = str(g, "country")
	}
	e := Exit{IP: str(g, "ip"), Country: cc, City: str(g, "city")}
	// The network: ip.sb ("asn", "asn_organization", "isp", "organization"),
	// ipinfo.io ("org": "AS44244 Iran Cell ..."), ipwho.is ("connection":
	// {"asn", "org", "isp"}), geojs ("asn", "organization_name").
	e.ASN = num(g, "asn")
	for _, k := range []string{"asn_organization", "organization_name", "isp", "organization", "org"} {
		if v := str(g, k); v != "" {
			e.Org = v
			break
		}
	}
	if c, ok := g["connection"].(map[string]any); ok {
		if e.ASN == 0 {
			e.ASN = num(c, "asn")
		}
		if e.Org == "" {
			e.Org = str(c, "org")
		}
		if e.Org == "" {
			e.Org = str(c, "isp")
		}
	}
	// "AS44244 Iran Cell ..." carries its number in front.
	if f := strings.Fields(e.Org); len(f) > 1 && len(f[0]) > 2 && strings.EqualFold(f[0][:2], "AS") {
		if n, err := strconv.Atoi(f[0][2:]); err == nil {
			if e.ASN == 0 {
				e.ASN = n
			}
			e.Org = strings.Join(f[1:], " ")
		}
	}
	return checkExit(e)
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
	e.Org = cleanOrg(e.Org)
	if e.ASN < 0 {
		e.ASN = 0
	}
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

// cleanOrg keeps a network name of printable text without markup, at most
// 80 runes; anything else is dropped.
func cleanOrg(s string) string {
	s = strings.Join(strings.Fields(s), " ")
	if s == "" || len([]rune(s)) > 80 {
		return ""
	}
	for _, r := range s {
		if !unicode.IsPrint(r) || strings.ContainsRune("<>{}\\`\"", r) {
			return ""
		}
	}
	return s
}
