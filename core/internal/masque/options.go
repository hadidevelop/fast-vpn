// Package masque runs Cloudflare WARP over MASQUE (CONNECT-IP over HTTP/3
// or HTTP/2): a device key is registered with the WARP API, a CONNECT-IP
// session is opened to one of Cloudflare's MASQUE gateways, and its IP
// packets go into a small userspace stack the core dials through.
//
// The protocol details follow usque (github.com/Diniboy1123/usque, MIT).
package masque

import (
	"errors"
	"net/netip"
	"strings"
)

// Transport picks HTTP/3 (QUIC), HTTP/2 (TLS over TCP), or both in turn.
type Transport string

const (
	TransportAuto Transport = "auto"
	TransportH2   Transport = "h2"
	TransportH3   Transport = "h3"
)

// ParseTransport reads a transport name; anything unknown is auto.
func ParseTransport(s string) Transport {
	switch strings.ToLower(strings.TrimSpace(s)) {
	case "h2", "http2", "http/2":
		return TransportH2
	case "h3", "http3", "http/3", "quic":
		return TransportH3
	}
	return TransportAuto
}

// OfficialSNI is the name WARP's own client sends.
const OfficialSNI = "consumer-masque.cloudflareclient.com"

// DefaultSNI is sent unless the user picks another. www.cloudflare.com is
// left out on purpose: it is blocked over HTTP/2 on Iranian IPv4 since
// December 2026.
const DefaultSNI = "chatgpt.com"

// AltSNIs are the names offered in the app and tried by auto, in order.
// Since 2026-12-07 Iran blocks MASQUE over HTTP/2 on IPv4 name by name
// (www.cloudflare.com first) while whitelisted names still pass:
// chatgpt.com (t.me/patt_channel_x/249), and the other OpenAI and xAI
// names WhiteAesther's automatic SNI list starts with
// (t.me/WhiteDNS/2367). The gateway's key is pinned, so the name is only
// what the firewall reads. From 2026-12-09 chatgpt.com is reported blocked
// on some links, while names on Google's infrastructure and the ones
// Hiddify 6 added (speedtest.net, tgju.org) pass, so those follow.
var AltSNIs = []string{DefaultSNI, "www.chatgpt.com", "gemini.google.com", "speedtest.net", "tgju.org", "chat.openai.com", "grok.com", OfficialSNI, "discord.com", "www.bing.com"}

// h2AltsV4 is how many other names HTTP/2 tries on IPv4: a blocked name
// is refused at once, so trying a few costs little.
const h2AltsV4 = 5

// Options are the user's MASQUE settings.
type Options struct {
	Transport Transport `json:"transport"`
	// SNI is the TLS server name; empty is DefaultSNI.
	SNI string `json:"sni"`
	// PreferIPv6 tries the IPv6 gateways first.
	PreferIPv6 bool `json:"prefer_ipv6"`
	// Endpoint fixes the gateway (address:port); empty scans.
	Endpoint string `json:"endpoint"`
	// Iran: the phone is on an Iranian network, so HTTP/2 goes first.
	Iran bool `json:"iran"`
}

// Normalize fills the defaults and checks the values.
func (o Options) Normalize() (Options, error) {
	o.Transport = ParseTransport(string(o.Transport))
	o.SNI = strings.TrimSpace(strings.ToLower(o.SNI))
	if o.SNI == "" {
		o.SNI = DefaultSNI
	}
	if strings.ContainsAny(o.SNI, " /:@") || !strings.Contains(o.SNI, ".") {
		return o, errors.New("MASQUE: the SNI must be a host name")
	}
	o.Endpoint = strings.TrimSpace(o.Endpoint)
	if o.Endpoint != "" {
		if _, err := netip.ParseAddrPort(o.Endpoint); err != nil {
			return o, errors.New("MASQUE: the endpoint must be address:port")
		}
	}
	return o, nil
}

// Attempt is one way to connect: transport, address family and name.
type Attempt struct {
	HTTP2 bool   `json:"http2"`
	IPv6  bool   `json:"ipv6"`
	SNI   string `json:"sni"`
}

func (a Attempt) String() string {
	s := "h3"
	if a.HTTP2 {
		s = "h2"
	}
	if a.IPv6 {
		s += "/v6"
	} else {
		s += "/v4"
	}
	return s + "/" + a.SNI
}

// altSNI is the first offered name other than sni.
func altSNI(sni string) string {
	if a := altSNIs(sni, 1); len(a) > 0 {
		return a[0]
	}
	return ""
}

// altSNIs are the first n offered names other than sni.
func altSNIs(sni string, n int) []string {
	var out []string
	for _, s := range AltSNIs {
		if s != sni && len(out) < n {
			out = append(out, s)
		}
	}
	return out
}

// Attempts lists the ways to try, best first. On auto HTTP/3 goes first,
// except on Iranian networks: UDP is the first thing they throttle, and
// MASQUE over HTTP/2 on IPv6 is still open there. When HTTP/3 fails,
// HTTP/2 follows anyway. On IPv4 a second name is tried too, since names
// get blocked one by one.
func Attempts(o Options) []Attempt {
	var transports []bool // HTTP/2 or not
	switch o.Transport {
	case TransportH2:
		transports = []bool{true}
	case TransportH3:
		transports = []bool{false}
	default:
		transports = []bool{false, true}
		if o.Iran {
			transports = []bool{true, false}
		}
	}
	families := []bool{true, false}
	if !o.PreferIPv6 {
		families = []bool{false, true}
	}
	sni := o.SNI
	if sni == "" {
		sni = DefaultSNI
	}
	var out []Attempt
	for _, h2 := range transports {
		n := 1
		if h2 {
			n = h2AltsV4
		}
		for _, v6 := range families {
			out = append(out, Attempt{HTTP2: h2, IPv6: v6, SNI: sni})
			if !v6 {
				for _, alt := range altSNIs(sni, n) {
					out = append(out, Attempt{HTTP2: h2, IPv6: v6, SNI: alt})
				}
			}
		}
	}
	if o.Endpoint != "" {
		// A fixed gateway decides the family.
		ap, _ := netip.ParseAddrPort(o.Endpoint)
		v6 := ap.Addr().Is6() && !ap.Addr().Is4In6()
		kept := out[:0]
		for _, a := range out {
			if a.IPv6 == v6 {
				kept = append(kept, a)
			}
		}
		out = kept
	}
	return out
}

// AutoAttempts are the MASQUE steps of the app's Auto mode: HTTP/2 on
// IPv6 (any name passes there), then HTTP/2 on IPv4 with the chosen name
// and other whitelisted ones, then HTTP/3.
func AutoAttempts(sni string) (h2, h3 []Attempt) {
	if sni == "" {
		sni = DefaultSNI
	}
	alts := altSNIs(sni, h2AltsV4)
	h2 = []Attempt{{HTTP2: true, IPv6: true, SNI: sni}}
	if len(alts) > 0 {
		h2 = append(h2, Attempt{HTTP2: true, SNI: alts[0]})
	}
	h2 = append(h2, Attempt{HTTP2: true, SNI: sni})
	for _, a := range alts[min(1, len(alts)):] {
		h2 = append(h2, Attempt{HTTP2: true, SNI: a})
	}
	h3 = []Attempt{{IPv6: true, SNI: sni}, {SNI: sni}}
	return h2, h3
}
