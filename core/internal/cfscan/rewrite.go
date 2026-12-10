package cfscan

import (
	"encoding/base64"
	"encoding/json"
	"errors"
	"net"
	"net/netip"
	"net/url"
	"strconv"
	"strings"
)

// CDN is what a config needs for a clean IP: its server name (the TLS SNI,
// or the Host when there is no TLS) and its port.
type CDN struct {
	SNI     string `json:"sni"`
	Host    string `json:"host"`
	Port    int    `json:"port"`
	TLS     bool   `json:"tls"`
	Network string `json:"network"`
}

var (
	ErrNotCDN     = errors.New("this config is not behind a CDN (VLESS, VMess or Trojan over ws, grpc, httpupgrade or xhttp)")
	ErrNoName     = errors.New("this config has no domain for the CDN (no SNI or Host)")
	errBadAddress = errors.New("not an IP address")
)

func cdnNetwork(n string) (string, bool) {
	switch strings.ToLower(n) {
	case "ws", "grpc", "httpupgrade", "xhttp":
		return strings.ToLower(n), true
	case "splithttp":
		return "xhttp", true
	}
	return "", false
}

func isDomain(h string) bool {
	if h == "" {
		return false
	}
	_, err := netip.ParseAddr(strings.Trim(h, "[]"))
	return err != nil && strings.Contains(h, ".")
}

func firstHost(h string) string {
	h, _, _ = strings.Cut(h, ",")
	return strings.TrimSpace(h)
}

// Inspect says whether link can go through a clean IP, and with which
// name and port.
func Inspect(link string) (CDN, error) {
	link = strings.TrimSpace(link)
	scheme, rest, ok := strings.Cut(link, "://")
	if !ok {
		return CDN{}, ErrNotCDN
	}
	switch strings.ToLower(scheme) {
	case "vless", "trojan":
		u, err := url.Parse(link)
		if err != nil {
			return CDN{}, ErrNotCDN
		}
		q := u.Query()
		network, ok := cdnNetwork(q.Get("type"))
		if !ok {
			return CDN{}, ErrNotCDN
		}
		sec := strings.ToLower(q.Get("security"))
		if strings.ToLower(scheme) == "trojan" && sec == "" {
			sec = "tls"
		}
		if sec != "tls" && sec != "none" && sec != "" {
			return CDN{}, ErrNotCDN // REALITY and the like are not CDN
		}
		port, _ := strconv.Atoi(u.Port())
		if port == 0 {
			port = 443
		}
		sni := q.Get("sni")
		if sni == "" {
			sni = q.Get("peer")
		}
		return finish(CDN{SNI: sni, Host: firstHost(q.Get("host")), Port: port, TLS: sec == "tls", Network: network}, u.Hostname())
	case "vmess":
		v, err := vmessJSON(rest)
		if err != nil {
			return CDN{}, ErrNotCDN
		}
		network, ok := cdnNetwork(str(v["net"]))
		if !ok {
			return CDN{}, ErrNotCDN
		}
		sec := strings.ToLower(str(v["tls"]))
		if sec != "tls" && sec != "none" && sec != "" {
			return CDN{}, ErrNotCDN
		}
		port, _ := strconv.Atoi(str(v["port"]))
		if port == 0 {
			port = 443
		}
		return finish(CDN{SNI: str(v["sni"]), Host: firstHost(str(v["host"])), Port: port, TLS: sec == "tls", Network: network}, str(v["add"]))
	}
	return CDN{}, ErrNotCDN
}

func finish(c CDN, address string) (CDN, error) {
	if !isDomain(c.SNI) {
		c.SNI = ""
	}
	if c.SNI == "" {
		if isDomain(c.Host) {
			c.SNI = c.Host
		} else if isDomain(address) {
			c.SNI = address
		}
	}
	if c.Host == "" {
		c.Host = c.SNI
	}
	if c.SNI == "" {
		return c, ErrNoName
	}
	return c, nil
}

// Rewrite copies link with its server address replaced by ip (and its
// port by port when port > 0). The SNI and Host stay what they were: when
// the link left them to follow the address, they are written out with the
// old domain. The copy's name gets suffix.
func Rewrite(link, ip string, port int, suffix string) (string, error) {
	a, err := netip.ParseAddr(strings.Trim(ip, "[]"))
	if err != nil {
		return "", errBadAddress
	}
	c, err := Inspect(link)
	if err != nil {
		return "", err
	}
	if port <= 0 {
		port = c.Port
	}
	link = strings.TrimSpace(link)
	scheme, rest, _ := strings.Cut(link, "://")
	if strings.ToLower(scheme) == "vmess" {
		v, _ := vmessJSON(rest)
		v["add"] = a.String()
		v["port"] = strconv.Itoa(port)
		if c.TLS && str(v["sni"]) == "" {
			v["sni"] = c.SNI
		}
		if str(v["host"]) == "" && c.Network != "grpc" {
			v["host"] = c.Host
		}
		if suffix != "" {
			v["ps"] = strings.TrimSpace(str(v["ps"]) + " " + suffix)
		}
		b, err := json.Marshal(v)
		if err != nil {
			return "", err
		}
		return "vmess://" + base64.StdEncoding.EncodeToString(b), nil
	}
	u, err := url.Parse(link)
	if err != nil {
		return "", err
	}
	q := u.Query()
	if c.TLS && q.Get("sni") == "" {
		q.Del("peer")
		q.Set("sni", c.SNI)
	}
	if q.Get("host") == "" && c.Network != "grpc" {
		q.Set("host", c.Host)
	}
	u.Host = net.JoinHostPort(a.String(), strconv.Itoa(port))
	u.RawQuery = q.Encode()
	if suffix != "" {
		name := u.Fragment
		u.Fragment = strings.TrimSpace(name + " " + suffix)
		u.RawFragment = ""
	}
	return u.String(), nil
}

func vmessJSON(rest string) (map[string]any, error) {
	rest = strings.TrimSpace(rest)
	rest, _, _ = strings.Cut(rest, "#")
	var b []byte
	var err error
	for _, enc := range []*base64.Encoding{base64.StdEncoding, base64.RawStdEncoding, base64.URLEncoding, base64.RawURLEncoding} {
		if b, err = enc.DecodeString(rest); err == nil {
			break
		}
	}
	if err != nil {
		return nil, err
	}
	var v map[string]any
	if err := json.Unmarshal(b, &v); err != nil {
		return nil, err
	}
	return v, nil
}

func str(v any) string {
	switch x := v.(type) {
	case string:
		return strings.TrimSpace(x)
	case float64:
		return strconv.FormatFloat(x, 'f', -1, 64)
	case json.Number:
		return x.String()
	}
	return ""
}
