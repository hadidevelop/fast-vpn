// Package tor runs the Tor client (libtor from Guardian Project's
// tor-android, in a child process) with pluggable transports served in
// this process: Snowflake, WebTunnel, obfs4 and meek, from lyrebird. Apps'
// connections reach Tor through its SOCKS port.
package tor

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/netip"
	"strings"
)

// Transport names, as bridge lines start.
const (
	Snowflake = "snowflake"
	WebTunnel = "webtunnel"
	Obfs4     = "obfs4"
	Meek      = "meek_lite"
	Dnstt     = "dnstt"
)

// Bridge is one parsed bridge line.
type Bridge struct {
	Transport   string
	Addr        string
	Fingerprint string
	Args        []string // key=value
	Line        string   // the line as tor takes it
}

func isFingerprint(s string) bool {
	if len(s) != 40 {
		return false
	}
	for _, r := range s {
		if !(r >= '0' && r <= '9' || r >= 'A' && r <= 'F' || r >= 'a' && r <= 'f') {
			return false
		}
	}
	return true
}

// ParseBridge reads a bridge line: "[Bridge] transport addr:port
// [fingerprint] [key=value ...]". A line without a transport is a plain
// bridge, which is refused: it would not hide Tor.
func ParseBridge(line string) (Bridge, error) {
	f := strings.Fields(strings.TrimSpace(line))
	if len(f) > 0 && strings.EqualFold(f[0], "bridge") {
		f = f[1:]
	}
	if len(f) < 2 {
		return Bridge{}, errors.New("a bridge line needs a transport and an address")
	}
	b := Bridge{Transport: strings.ToLower(f[0]), Addr: f[1]}
	switch b.Transport {
	case Snowflake, WebTunnel, Obfs4, Meek, Dnstt:
	case "meek":
		b.Transport = Meek
	default:
		if _, err := netip.ParseAddrPort(f[0]); err == nil {
			return Bridge{}, errors.New("plain bridges are not supported; use Snowflake, WebTunnel, obfs4 or meek")
		}
		return Bridge{}, fmt.Errorf("unknown transport %q", f[0])
	}
	if _, err := netip.ParseAddrPort(b.Addr); err != nil {
		return Bridge{}, fmt.Errorf("bad bridge address %q", b.Addr)
	}
	rest := f[2:]
	if len(rest) > 0 && isFingerprint(rest[0]) {
		b.Fingerprint = strings.ToUpper(rest[0])
		rest = rest[1:]
	}
	for _, kv := range rest {
		if !strings.Contains(kv, "=") {
			return Bridge{}, fmt.Errorf("bad bridge argument %q", kv)
		}
		b.Args = append(b.Args, kv)
	}
	if b.Transport == Obfs4 && !hasArg(b.Args, "cert") {
		return Bridge{}, errors.New("an obfs4 bridge needs cert=")
	}
	if b.Transport == WebTunnel && !hasArg(b.Args, "url") {
		return Bridge{}, errors.New("a WebTunnel bridge needs url=")
	}
	parts := []string{b.Transport, b.Addr}
	if b.Fingerprint != "" {
		parts = append(parts, b.Fingerprint)
	}
	b.Line = strings.Join(append(parts, b.Args...), " ")
	return b, nil
}

func hasArg(args []string, key string) bool {
	for _, a := range args {
		if strings.HasPrefix(a, key+"=") {
			return true
		}
	}
	return false
}

// ParseBridges reads one bridge per line, skipping blank and # lines; it
// returns the good ones and the first error.
func ParseBridges(text string) ([]Bridge, error) {
	var out []Bridge
	var first error
	for _, l := range strings.Split(text, "\n") {
		l = strings.TrimSpace(l)
		if l == "" || strings.HasPrefix(l, "#") {
			continue
		}
		b, err := ParseBridge(l)
		if err != nil {
			if first == nil {
				first = err
			}
			continue
		}
		out = append(out, b)
	}
	return out, first
}

// Options are the user's Tor settings.
type Options struct {
	// Transport is snowflake, webtunnel, obfs4, meek_lite, or "" for
	// Snowflake then WebTunnel.
	Transport string `json:"transport"`
	// Bridges are the user's own bridge lines, one per line; they replace
	// the built-in ones of their transports.
	Bridges string `json:"bridges"`
}

// Defaults are the built-in lines of a transport.
func Defaults(transport string) []string {
	switch transport {
	case Snowflake:
		return DefaultSnowflake
	case WebTunnel:
		return DefaultWebTunnel
	case Obfs4:
		return DefaultObfs4
	case Meek:
		return DefaultMeek
	}
	return nil
}

// Plan is the order of transports a Tor connect tries for the options:
// each step is a set of bridges of one transport.
func Plan(o Options, fetched []string) [][]Bridge {
	own, _ := ParseBridges(o.Bridges)
	byTransport := map[string][]Bridge{}
	for _, b := range own {
		byTransport[b.Transport] = append(byTransport[b.Transport], b)
	}
	lines := func(t string) []Bridge {
		if bs := byTransport[t]; len(bs) > 0 {
			return bs
		}
		var out []Bridge
		for _, l := range append(Defaults(t), fetchedOf(fetched, t)...) {
			if b, err := ParseBridge(l); err == nil {
				out = append(out, b)
			}
		}
		return out
	}
	var order []string
	switch o.Transport {
	case Snowflake, WebTunnel, Obfs4, Meek:
		order = []string{o.Transport}
	default:
		order = []string{Snowflake, WebTunnel}
	}
	// The user's own bridges of other transports come after.
	for _, b := range own {
		found := false
		for _, t := range order {
			found = found || t == b.Transport
		}
		if !found && b.Transport != Dnstt {
			order = append(order, b.Transport)
		}
	}
	// Auto ends with what still works now and then: obfs4 when Tor's
	// distribution handed some out for Iran (the built-in ones are known
	// to the censor), and meek, slow but hard to block, last. They are
	// no longer offered on their own in the app.
	if o.Transport != Snowflake && o.Transport != WebTunnel && o.Transport != Obfs4 && o.Transport != Meek {
		has := func(t string) bool {
			for _, x := range order {
				if x == t {
					return true
				}
			}
			return false
		}
		if len(fetchedOf(fetched, Obfs4)) > 0 && !has(Obfs4) {
			order = append(order, Obfs4)
		}
		if !has(Meek) {
			order = append(order, Meek)
		}
	}
	var plan [][]Bridge
	for _, t := range order {
		if bs := lines(t); len(bs) > 0 {
			plan = append(plan, bs)
		}
	}
	return plan
}

func fetchedOf(lines []string, transport string) []string {
	var out []string
	for _, l := range lines {
		if strings.HasPrefix(l, transport+" ") {
			out = append(out, l)
		}
	}
	return out
}

// moatURL is Tor's bridge distribution for apps (no captcha for the
// country's recommended settings).
const moatURL = "https://bridges.torproject.org/moat/circumvention/settings"

// FetchBridges asks Tor's distribution for the bridges it recommends for
// a country, over client (which may run through another tunnel).
func FetchBridges(ctx context.Context, client *http.Client, country string) ([]string, error) {
	body, _ := json.Marshal(map[string]any{"country": country, "transports": []string{WebTunnel, Obfs4, Snowflake, "meek"}})
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, moatURL, bytes.NewReader(body))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", "application/vnd.api+json")
	resp, err := client.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	data, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if err != nil {
		return nil, err
	}
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("bridge distribution answered %d", resp.StatusCode)
	}
	return parseSettings(data)
}

func parseSettings(data []byte) ([]string, error) {
	var r struct {
		Settings []struct {
			Bridges struct {
				Type    string   `json:"type"`
				Strings []string `json:"bridge_strings"`
			} `json:"bridges"`
		} `json:"settings"`
	}
	if err := json.Unmarshal(data, &r); err != nil {
		return nil, err
	}
	var out []string
	for _, s := range r.Settings {
		for _, l := range s.Bridges.Strings {
			if _, err := ParseBridge(l); err == nil {
				out = append(out, l)
			}
		}
	}
	if len(out) == 0 {
		return nil, errors.New("the bridge distribution sent no bridges")
	}
	return out, nil
}
