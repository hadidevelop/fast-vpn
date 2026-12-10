package xray

import "strings"

// TLS fragmenting and the "Direct" mode, after patterniha's
// Serverless-for-Iran v68 (github.com/patterniha/Serverless-for-Iran,
// t.me/patt_channel_x/226): the ClientHello goes out in small pieces, a
// few bytes first, so the firewall cannot read the SNI. That kept TLS to
// Cloudflare-fronted configs working on Irancell's firewall and on IPv6,
// and lets the phone reach many filtered sites (YouTube first) with no
// server at all.
//
// Serverless also uses masks and dial modes only patterniha's own Xray
// build has ("merge" coalescing, "fallback" to fragmenting on silence,
// "oob" for MCI's firewall); the bundled Xray 26.11.9 refuses them. What
// is here is the part the bundled Xray runs: every masks value below
// passed `xray run -test` with 26.11.9.

// FragmentVariant picks the fragment lengths.
type FragmentVariant string

const (
	// FragmentA is Serverless "fragA": made for Irancell's firewall.
	FragmentA FragmentVariant = "a"
	// FragmentB is Serverless "fragB": a 0-byte first piece instead.
	FragmentB FragmentVariant = "b"
)

// ParseFragmentVariant reads a variant name; anything unknown is A.
func ParseFragmentVariant(s string) FragmentVariant {
	if strings.EqualFold(strings.TrimSpace(s), "b") {
		return FragmentB
	}
	return FragmentA
}

// fragmentMasks are the TCP masks of the variant: the ClientHello cut
// at the start (before the SNI) and the bytes after it in small pieces.
func fragmentMasks(v FragmentVariant) []any {
	first := []any{"6", "32", "1"}
	if v == FragmentB {
		first = []any{"0", "38", "1"}
	}
	return []any{
		map[string]any{"type": "fragment", "settings": map[string]any{
			"packets": "tlshello", "lengths": first, "delays": []any{"0"}, "maxSplit": "0",
		}},
		map[string]any{"type": "fragment", "settings": map[string]any{
			"packets": "1-1", "lengths": []any{"48", "1"}, "delays": []any{"1"}, "maxSplit": "11",
		}},
	}
}

// ApplyFragment fragments the ClientHello of c when it is TLS (not
// REALITY, which shows a real site's name on purpose, and not QUIC) and
// the link set no masks of its own. It reports whether it changed c. The
// app's "TLS fragment for every config" switch runs every config
// through it.
func ApplyFragment(c *Config, v FragmentVariant) bool {
	if c == nil || c.Outbound == nil {
		return false
	}
	if p, _ := c.Outbound["protocol"].(string); p == "hysteria" {
		return false
	}
	ss, _ := c.Outbound["streamSettings"].(map[string]any)
	if ss == nil {
		return false
	}
	if sec, _ := ss["security"].(string); sec != "tls" {
		return false
	}
	if n, _ := ss["network"].(string); n == "kcp" || n == "mkcp" || n == "hysteria" {
		return false
	}
	if fm, ok := ss["finalmask"].(map[string]any); ok {
		if tcp, _ := fm["tcp"].([]any); len(tcp) > 0 {
			return false
		}
		fm["tcp"] = fragmentMasks(v)
		return true
	}
	ss["finalmask"] = map[string]any{"tcp": fragmentMasks(v)}
	return true
}

// directEdges are Cloudflare addresses (IPv6 first) the DNS-over-HTTPS
// connection goes to, as Serverless sends it: cloudflare-dns.com's own
// addresses are blocked, these anycast ones answer for it too.
var directEdges = []string{
	"2606:4700:4408::ac40:9bd1",
	"2a06:98c1:3122::",
	"2a06:98c1:3101::6812:202f",
	"2a06:98c1:3123::",
	"188.114.99.0",
}

// happyEyeballs races IPv6 and IPv4 (IPv6 first: more is open on it).
var happyEyeballs = map[string]any{
	"tryDelayMs": 300, "prioritizeIPv6": true, "interleave": 4, "maxConcurrentTry": 8,
}

// DirectConfig is the outbound of Direct mode: no server, the phone's own
// address, every TLS ClientHello fragmented. Names are resolved by
// Xray's DNS over HTTPS (DirectDNS), so the ISP's poisoned answers are
// never used.
func DirectConfig(v FragmentVariant) Config {
	return Config{
		Name: "Direct", Protocol: "freedom",
		Raw: "direct://" + string(v),
		Outbound: map[string]any{
			"protocol": "freedom",
			"streamSettings": map[string]any{
				"finalmask": map[string]any{"tcp": fragmentMasks(v)},
				"sockopt": map[string]any{
					"domainStrategy": "ForceIP", "tcpUserTimeout": 4000, "happyEyeballs": happyEyeballs,
				},
			},
		},
	}
}

// directDNSTag tags the DNS queries so routing sends them out fragmented.
const directDNSTag = "direct-dns"

// directDNS is Xray's DNS for Direct mode: DNS over HTTPS to Cloudflare,
// the connection sent to directEdges and its ClientHello fragmented.
func directDNS() map[string]any {
	return map[string]any{
		"tag": directDNSTag,
		"hosts": map[string]any{
			"dns.redirect": directEdges,
		},
		"servers": []any{
			map[string]any{"address": "https://cloudflare-dns.com/dns-query", "timeoutMs": 12000},
		},
		"queryStrategy": "UseIP",
		"serveStale":    true,
	}
}

// directDNSOutbound carries the DNS-over-HTTPS connection: to
// directEdges, fragmented.
func directDNSOutbound(v FragmentVariant) map[string]any {
	return map[string]any{
		"tag": "direct-dns-out", "protocol": "freedom",
		"settings": map[string]any{"redirect": "dns.redirect:0"},
		"streamSettings": map[string]any{
			"finalmask": map[string]any{"tcp": fragmentMasks(v)},
			"sockopt": map[string]any{
				"domainStrategy": "ForceIP", "tcpUserTimeout": 4000, "happyEyeballs": happyEyeballs,
			},
		},
	}
}
