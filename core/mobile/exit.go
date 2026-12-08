package mobile

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"strings"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/service"
)

// The exit: the public address the phone's traffic leaves from through the
// VPN, and its country, for Home. Asked through the VPN the way a shared
// device's connection goes (dialShared), so it is right in every mode.
// Cloudflare's trace at its own address first (no name to look up), then by
// name, then ip.sb, which v2rayNG uses.
var exitSources = []string{
	"https://1.1.1.1/cdn-cgi/trace",
	"https://www.cloudflare.com/cdn-cgi/trace",
	"https://api.ip.sb/geoip",
}

const (
	// exitEach bounds one source; exitTotal the whole answer.
	exitEach  = 8 * time.Second
	exitTotal = 25 * time.Second
	// exitClient names these connections where the core counts them.
	exitClient = "exit"
)

// Exit is what GET /api/mobile/exit answers.
type Exit struct {
	IP      string `json:"ip"`
	Country string `json:"country"`
	Source  string `json:"source"`
	MS      int64  `json:"ms"`
}

// exitDial is how the lookup reaches the internet; tests replace it.
var exitDial = func(ctx context.Context, addr string) (net.Conn, error) {
	return dialShared(ctx, addr, exitClient)
}

func handleExit(w http.ResponseWriter, r *http.Request) {
	ctx, cancel := context.WithTimeout(r.Context(), exitTotal)
	defer cancel()
	if _, err := sharedSession(ctx); err != nil {
		code := http.StatusConflict
		if !errors.Is(err, errNoVPN) {
			code = http.StatusGatewayTimeout
		}
		service.WriteJSON(w, code, map[string]string{"error": err.Error()})
		return
	}
	e, err := lookupExit(ctx, exitDial)
	if err != nil {
		service.WriteJSON(w, http.StatusBadGateway, map[string]string{"error": err.Error()})
		return
	}
	service.WriteJSON(w, http.StatusOK, e)
}

// lookupExit asks each source in turn through dial until one names an
// address.
func lookupExit(ctx context.Context, dial func(ctx context.Context, addr string) (net.Conn, error)) (Exit, error) {
	tr := http.DefaultTransport.(*http.Transport).Clone()
	tr.Proxy = nil
	tr.DialContext = func(ctx context.Context, _, addr string) (net.Conn, error) { return dial(ctx, addr) }
	tr.DisableKeepAlives = true
	tr.ForceAttemptHTTP2 = false
	defer tr.CloseIdleConnections()
	client := &http.Client{Transport: tr, Timeout: exitEach}
	var errs []error
	for _, u := range exitSources {
		if ctx.Err() != nil {
			break
		}
		start := time.Now()
		e, err := askExit(ctx, client, u)
		if err == nil {
			e.MS = max(time.Since(start).Milliseconds(), 1)
			return e, nil
		}
		errs = append(errs, fmt.Errorf("%s: %w", hostOf(u), err))
	}
	if len(errs) == 0 {
		return Exit{}, ctx.Err()
	}
	return Exit{}, errors.Join(errs...)
}

func hostOf(u string) string {
	u = strings.TrimPrefix(u, "https://")
	if i := strings.IndexByte(u, '/'); i >= 0 {
		u = u[:i]
	}
	return u
}

func askExit(ctx context.Context, client *http.Client, u string) (Exit, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u, nil)
	if err != nil {
		return Exit{}, err
	}
	req.Header.Set("User-Agent", "curl/8.5.0")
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
	var e Exit
	if strings.HasSuffix(u, "/geoip") {
		e, err = parseGeoIP(body)
	} else {
		e, err = parseTrace(body)
	}
	if err != nil {
		return Exit{}, err
	}
	e.Source = hostOf(u)
	return e, nil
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

// parseGeoIP reads ip.sb's answer: {"ip": ..., "country_code": ...}.
func parseGeoIP(b []byte) (Exit, error) {
	var g struct {
		IP          string `json:"ip"`
		CountryCode string `json:"country_code"`
	}
	if err := json.Unmarshal(b, &g); err != nil {
		return Exit{}, err
	}
	return checkExit(Exit{IP: g.IP, Country: g.CountryCode})
}

func checkExit(e Exit) (Exit, error) {
	e.IP = strings.TrimSpace(e.IP)
	if net.ParseIP(e.IP) == nil {
		return Exit{}, errors.New("no address in the answer")
	}
	c := strings.ToUpper(strings.TrimSpace(e.Country))
	// "XX" and "T1" (Tor) are not countries.
	if len(c) != 2 || c == "XX" || c == "T1" || c[0] < 'A' || c[0] > 'Z' || c[1] < 'A' || c[1] > 'Z' {
		c = ""
	}
	e.Country = c
	return e, nil
}
