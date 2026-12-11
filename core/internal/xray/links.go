// Package xray runs Xray-core (shipped beside the core as libxray.so) for
// the user's configs: share links (vless, vmess, trojan, ss) or Xray
// outbound JSON. Each run has one SOCKS5 inbound per config on loopback.
package xray

import (
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"net/url"
	"strconv"
	"strings"
)

// Config is one parsed config.
type Config struct {
	Name     string `json:"name"`
	Protocol string `json:"protocol"`
	Address  string `json:"address"`
	Port     int    `json:"port"`
	// Raw is the link or outbound JSON the config was read from.
	Raw      string         `json:"link"`
	Outbound map[string]any `json:"-"`
}

// maxConfigs caps what one subscription may add.
const maxConfigs = 300

func b64(s string) ([]byte, error) {
	s = strings.TrimSpace(s)
	s = strings.NewReplacer("\n", "", "\r", "", " ", "").Replace(s)
	for _, enc := range []*base64.Encoding{base64.StdEncoding, base64.RawStdEncoding, base64.URLEncoding, base64.RawURLEncoding} {
		if b, err := enc.DecodeString(s); err == nil {
			return b, nil
		}
	}
	return nil, errors.New("not base64")
}

// ParseList reads a subscription or pasted text: one link per line,
// possibly the whole thing in base64. Unknown and broken lines are
// skipped; the number skipped is returned.
func ParseList(text string) ([]Config, int) {
	text = strings.TrimPrefix(strings.TrimSpace(text), "\ufeff")
	if !strings.Contains(text, "://") && !strings.HasPrefix(text, "{") {
		if b, err := b64(text); err == nil {
			text = string(b)
		}
	}
	if strings.HasPrefix(text, "{") || strings.HasPrefix(text, "[") {
		if cs, err := parseJSON(text); err == nil {
			return cs, 0
		}
	}
	var out []Config
	skipped := 0
	for _, l := range strings.Split(text, "\n") {
		l = strings.TrimSpace(l)
		if l == "" || strings.HasPrefix(l, "#") || strings.HasPrefix(l, "//") {
			continue
		}
		c, err := Parse(l)
		if err != nil {
			skipped++
			continue
		}
		c.Raw = l
		if len(out) < maxConfigs {
			out = append(out, c)
		}
	}
	return out, skipped
}

// parseJSON reads an Xray outbound, a list of them, or a full config's
// outbounds.
func parseJSON(text string) ([]Config, error) {
	var raw any
	if err := json.Unmarshal([]byte(text), &raw); err != nil {
		return nil, err
	}
	var list []any
	switch v := raw.(type) {
	case []any:
		list = v
	case map[string]any:
		if obs, ok := v["outbounds"].([]any); ok {
			list = obs
		} else {
			list = []any{v}
		}
	}
	var out []Config
	for _, o := range list {
		m, ok := o.(map[string]any)
		if !ok {
			continue
		}
		c, err := FromOutbound(m)
		if err == nil && !localServer(c.Address) {
			b, _ := json.Marshal(m)
			c.Raw = string(b)
			out = append(out, c)
		}
	}
	if len(out) == 0 {
		return nil, errors.New("no usable outbound")
	}
	return out, nil
}

// FromOutbound takes an Xray outbound object as it is.
func FromOutbound(m map[string]any) (Config, error) {
	p, _ := m["protocol"].(string)
	switch p {
	case "vless", "vmess", "trojan", "shadowsocks", "socks", "http", "hysteria":
	default:
		return Config{}, fmt.Errorf("outbound protocol %q is not supported", p)
	}
	c := Config{Protocol: p, Outbound: m}
	c.Name, _ = m["tag"].(string)
	if st, ok := m["settings"].(map[string]any); ok {
		for _, key := range []string{"vnext", "servers"} {
			if arr, ok := st[key].([]any); ok && len(arr) > 0 {
				if s, ok := arr[0].(map[string]any); ok {
					c.Address, _ = s["address"].(string)
					if f, ok := s["port"].(float64); ok {
						c.Port = int(f)
					}
				}
			}
		}
		if c.Address == "" {
			c.Address, _ = st["address"].(string)
			if f, ok := st["port"].(float64); ok {
				c.Port = int(f)
			}
		}
	}
	if c.Address == "" || c.Port <= 0 || c.Port > 65535 {
		return Config{}, errors.New("outbound has no server")
	}
	if c.Name == "" {
		c.Name = net.JoinHostPort(c.Address, strconv.Itoa(c.Port))
	}
	return c, nil
}

// ErrLocalServer refuses a config whose server is on the phone itself or
// its link: a config from a subscription must not make Xray reach the
// phone's own ports.
var ErrLocalServer = errors.New("the server is a local address")

func localServer(host string) bool {
	h := strings.ToLower(strings.TrimSuffix(strings.Trim(host, "[]"), "."))
	if h == "localhost" || strings.HasSuffix(h, ".localhost") {
		return true
	}
	ip, err := netip.ParseAddr(h)
	if err != nil {
		return false
	}
	ip = ip.Unmap()
	return ip.IsLoopback() || ip.IsUnspecified() || ip.IsLinkLocalUnicast() || ip.IsLinkLocalMulticast() || ip.IsMulticast()
}

// Parse reads one share link or one outbound in JSON.
func Parse(link string) (Config, error) {
	c, err := parse(link)
	if err == nil && localServer(c.Address) {
		return Config{}, ErrLocalServer
	}
	return c, err
}

func parse(link string) (Config, error) {
	link = strings.TrimSpace(link)
	if strings.HasPrefix(link, "{") {
		cs, err := parseJSON(link)
		if err != nil {
			return Config{}, err
		}
		cs[0].Raw = link
		return cs[0], nil
	}
	scheme, _, ok := strings.Cut(link, "://")
	if !ok {
		return Config{}, errors.New("not a link")
	}
	switch strings.ToLower(scheme) {
	case "vless":
		return parseURL(link, "vless")
	case "trojan":
		return parseURL(link, "trojan")
	case "vmess":
		return parseVmess(link)
	case "ss":
		return parseSS(link)
	case "hy2", "hysteria2":
		return parseHysteria2(link)
	}
	return Config{}, fmt.Errorf("%s links are not supported", scheme)
}

func hostPort(u *url.URL) (string, int, error) {
	host := u.Hostname()
	port, err := strconv.Atoi(u.Port())
	if host == "" || err != nil || port <= 0 || port > 65535 {
		return "", 0, errors.New("the link has no server address")
	}
	return host, port, nil
}

func linkName(frag, host string, port int) string {
	name, err := url.PathUnescape(frag)
	if err != nil {
		name = frag
	}
	name = strings.TrimSpace(name)
	if name == "" {
		name = net.JoinHostPort(host, strconv.Itoa(port))
	}
	if r := []rune(name); len(r) > 80 {
		name = string(r[:80])
	}
	return name
}

// params are a link's transport and security settings.
type params struct {
	network, security, sni, fp, alpn, host, path, service, mode, headerType string
	pbk, sid, spx, flow                                                     string
	// pcs and vcn are Xray's own share-link fields for a server whose
	// certificate is not publicly trusted (pinnedPeerCertSha256 and
	// verifyPeerCertByName); fragment is the "packets,length,delay" a
	// link may ask the TLS ClientHello to be split with.
	pcs, vcn, fragment string
	// extra is XHTTP's JSON of further settings (xmux, padding, a
	// separate download path) as share links carry it.
	extra string
	// ech is the TLS echConfigList, fm the finalmask JSON and pqv
	// REALITY's mldsa65Verify, as Xray's share-link standard names them.
	ech, fm, pqv string
	insecure     bool
}

func fromQuery(q url.Values) params {
	p := params{
		network: strings.ToLower(q.Get("type")), security: strings.ToLower(q.Get("security")),
		sni: q.Get("sni"), fp: q.Get("fp"), alpn: q.Get("alpn"), host: q.Get("host"),
		path: q.Get("path"), service: q.Get("serviceName"), mode: q.Get("mode"),
		headerType: q.Get("headerType"), pbk: q.Get("pbk"), sid: q.Get("sid"),
		spx: q.Get("spx"), flow: q.Get("flow"),
		pcs: q.Get("pcs"), vcn: q.Get("vcn"), fragment: q.Get("fragment"), extra: q.Get("extra"),
		ech: strings.ReplaceAll(q.Get("ech"), " ", "+"), fm: q.Get("fm"), pqv: q.Get("pqv"),
		insecure: q.Get("allowInsecure") == "1" || q.Get("insecure") == "1",
	}
	if p.sni == "" {
		p.sni = q.Get("peer")
	}
	if p.pbk == "" {
		p.pbk = q.Get("publicKey")
	}
	if p.service == "" && p.network == "grpc" {
		p.service = p.path
	}
	return p
}

func stream(p params, address string) (map[string]any, error) {
	network := p.network
	switch network {
	case "", "tcp", "raw":
		network = "raw"
	case "splithttp":
		network = "xhttp"
	case "ws", "grpc", "httpupgrade", "xhttp":
	default:
		return nil, fmt.Errorf("transport %q is not supported", p.network)
	}
	s := map[string]any{"network": network}
	switch network {
	case "raw":
		if p.headerType == "http" {
			host := p.host
			if host == "" {
				host = address
			}
			path := p.path
			if path == "" {
				path = "/"
			}
			s["rawSettings"] = map[string]any{"header": map[string]any{
				"type":    "http",
				"request": map[string]any{"path": strings.Split(path, ","), "headers": map[string]any{"Host": strings.Split(host, ",")}},
			}}
		}
	case "ws":
		s["wsSettings"] = map[string]any{"path": orDefault(p.path, "/"), "host": p.host}
	case "httpupgrade":
		s["httpupgradeSettings"] = map[string]any{"path": orDefault(p.path, "/"), "host": p.host}
	case "xhttp":
		x := map[string]any{"path": orDefault(p.path, "/"), "host": p.host}
		if p.mode != "" {
			x["mode"] = p.mode
		}
		mergeXHTTPExtra(x, p.extra)
		s["xhttpSettings"] = x
	case "grpc":
		s["grpcSettings"] = map[string]any{"serviceName": p.service, "multiMode": p.mode == "multi"}
	}
	switch p.security {
	case "", "none":
	case "tls":
		// Never "allowInsecure": Xray 26 removed it and refuses to start
		// with it set (so every allowInsecure=1 link failed, and took the
		// other configs tested with it down until it was split off). The
		// certificate is checked; a link that pins it says so with pcs/vcn.
		t := map[string]any{"serverName": p.sni}
		if p.pcs != "" {
			t["pinnedPeerCertSha256"] = p.pcs
		}
		if p.vcn != "" {
			t["verifyPeerCertByName"] = p.vcn
		}
		if p.fp != "" {
			t["fingerprint"] = p.fp
		}
		if p.alpn != "" {
			t["alpn"] = strings.Split(p.alpn, ",")
		}
		if p.ech != "" {
			t["echConfigList"] = p.ech
		}
		s["security"], s["tlsSettings"] = "tls", t
	case "reality":
		if p.pbk == "" {
			return nil, errors.New("a REALITY link needs pbk")
		}
		r := map[string]any{"serverName": p.sni, "publicKey": p.pbk, "shortId": p.sid, "spiderX": p.spx, "fingerprint": orDefault(p.fp, "chrome")}
		if p.pqv != "" {
			r["mldsa65Verify"] = p.pqv
		}
		s["security"], s["realitySettings"] = "reality", r
	default:
		return nil, fmt.Errorf("security %q is not supported", p.security)
	}
	if fm := fragmentMask(p.fragment); fm != nil {
		s["finalmask"] = map[string]any{"tcp": []any{fm}}
	}
	// A link's own finalmask (fm) is taken as written: fragment, noise,
	// merge, header masks.
	if p.fm != "" && len(p.fm) <= 32<<10 {
		var m map[string]any
		if json.Unmarshal([]byte(p.fm), &m) == nil && len(m) > 0 {
			s["finalmask"] = m
		}
	}
	return s, nil
}

// fragmentMask is Xray's "fragment" TCP mask for a link's
// fragment=packets,length,delay (as Hiddify and MahsaNG write it, e.g.
// "tlshello,100-200,10-20"): the ClientHello goes out in small pieces, which
// on Iranian networks gets TLS to a CDN past SNI filtering. Nil when the
// link asks for none or the value cannot be read.
func fragmentMask(v string) map[string]any {
	v = strings.TrimSpace(v)
	if v == "" {
		return nil
	}
	parts := strings.Split(v, ",")
	if len(parts) != 3 {
		return nil
	}
	packets := strings.ToLower(strings.TrimSpace(parts[0]))
	length, delay := strings.TrimSpace(parts[1]), strings.TrimSpace(parts[2])
	if packets != "tlshello" && !rangeText(packets) || !rangeText(length) || !rangeText(delay) || strings.HasPrefix(length, "0") {
		return nil
	}
	return map[string]any{"type": "fragment", "settings": map[string]any{"packets": packets, "length": length, "delay": delay}}
}

// rangeText is "n" or "n-m" with n <= m, small numbers.
func rangeText(s string) bool {
	a, b, ranged := strings.Cut(s, "-")
	if !ranged {
		b = a
	}
	x, err1 := strconv.Atoi(a)
	y, err2 := strconv.Atoi(b)
	return err1 == nil && err2 == nil && x >= 0 && x <= y && y <= 65535
}

func orDefault(s, d string) string {
	if s == "" {
		return d
	}
	return s
}

func parseURL(link, proto string) (Config, error) {
	u, err := url.Parse(link)
	if err != nil {
		return Config{}, err
	}
	host, port, err := hostPort(u)
	if err != nil {
		return Config{}, err
	}
	secret := u.User.Username()
	if secret == "" {
		return Config{}, errors.New("the link has no id or password")
	}
	q := u.Query()
	p := fromQuery(q)
	if proto == "trojan" && p.security == "" {
		p.security = "tls"
	}
	st, err := stream(p, host)
	if err != nil {
		return Config{}, err
	}
	var settings map[string]any
	if proto == "vless" {
		enc := orDefault(q.Get("encryption"), "none")
		user := map[string]any{"id": secret, "encryption": enc}
		if p.flow != "" {
			user["flow"] = p.flow
		}
		settings = map[string]any{"vnext": []any{map[string]any{"address": host, "port": port, "users": []any{user}}}}
	} else {
		settings = map[string]any{"servers": []any{map[string]any{"address": host, "port": port, "password": secret}}}
	}
	return Config{
		Name: linkName(u.Fragment, host, port), Protocol: proto, Address: host, Port: port,
		Outbound: map[string]any{"protocol": proto, "settings": settings, "streamSettings": st},
	}, nil
}

func parseVmess(link string) (Config, error) {
	raw, err := b64(strings.SplitN(link[len("vmess://"):], "#", 2)[0])
	if err != nil {
		return Config{}, errors.New("a vmess link must be base64 JSON")
	}
	var v map[string]any
	if err := json.Unmarshal(raw, &v); err != nil {
		return Config{}, errors.New("a vmess link must be base64 JSON")
	}
	str := func(k string) string {
		switch x := v[k].(type) {
		case string:
			return x
		case float64:
			return strconv.Itoa(int(x))
		}
		return ""
	}
	host := str("add")
	port, _ := strconv.Atoi(str("port"))
	if host == "" || port <= 0 || port > 65535 || str("id") == "" {
		return Config{}, errors.New("the vmess link has no server")
	}
	p := params{
		network: strings.ToLower(str("net")), security: strings.ToLower(str("tls")), sni: str("sni"),
		fp: str("fp"), alpn: str("alpn"), host: str("host"), path: str("path"), headerType: str("type"),
		ech: str("ech"), fm: str("fm"), pcs: str("pcs"), vcn: str("vcn"), extra: str("extra"),
	}
	if p.network == "grpc" {
		p.service = p.path
		if p.headerType == "multi" {
			p.mode = "multi"
		}
	}
	if p.network == "xhttp" || p.network == "splithttp" {
		p.mode = str("type")
	}
	if p.network == "ws" || p.network == "httpupgrade" {
		p.headerType = ""
	}
	st, err := stream(p, host)
	if err != nil {
		return Config{}, err
	}
	aid, _ := strconv.Atoi(str("aid"))
	user := map[string]any{"id": str("id"), "alterId": aid, "security": orDefault(str("scy"), "auto")}
	return Config{
		Name: linkName(str("ps"), host, port), Protocol: "vmess", Address: host, Port: port,
		Outbound: map[string]any{
			"protocol":       "vmess",
			"settings":       map[string]any{"vnext": []any{map[string]any{"address": host, "port": port, "users": []any{user}}}},
			"streamSettings": st,
		},
	}, nil
}

var ssMethods = map[string]bool{
	"aes-128-gcm": true, "aes-256-gcm": true, "chacha20-poly1305": true, "chacha20-ietf-poly1305": true,
	"xchacha20-poly1305": true, "xchacha20-ietf-poly1305": true, "2022-blake3-aes-128-gcm": true,
	"2022-blake3-aes-256-gcm": true, "2022-blake3-chacha20-poly1305": true, "none": true, "plain": true,
}

func parseSS(link string) (Config, error) {
	body, frag, _ := strings.Cut(link[len("ss://"):], "#")
	body, query, _ := strings.Cut(body, "?")
	if q, _ := url.ParseQuery(query); q.Get("plugin") != "" {
		return Config{}, errors.New("shadowsocks plugins are not supported")
	}
	var method, pass, hp string
	if at := strings.LastIndex(body, "@"); at >= 0 {
		user, err := url.PathUnescape(body[:at])
		if err != nil {
			return Config{}, err
		}
		hp = body[at+1:]
		if dec, err := b64(user); err == nil && strings.Contains(string(dec), ":") {
			user = string(dec)
		}
		method, pass, _ = strings.Cut(user, ":")
	} else {
		dec, err := b64(body)
		if err != nil {
			return Config{}, errors.New("bad shadowsocks link")
		}
		s := string(dec)
		at := strings.LastIndex(s, "@")
		if at < 0 {
			return Config{}, errors.New("bad shadowsocks link")
		}
		method, pass, _ = strings.Cut(s[:at], ":")
		hp = s[at+1:]
	}
	method = strings.ToLower(method)
	if !ssMethods[method] {
		return Config{}, fmt.Errorf("shadowsocks method %q is not supported", method)
	}
	host, portText, err := net.SplitHostPort(strings.TrimSuffix(hp, "/"))
	port, _ := strconv.Atoi(portText)
	if err != nil || host == "" || port <= 0 || port > 65535 {
		return Config{}, errors.New("the link has no server address")
	}
	return Config{
		Name: linkName(frag, host, port), Protocol: "shadowsocks", Address: host, Port: port,
		Outbound: map[string]any{
			"protocol": "shadowsocks",
			"settings": map[string]any{"servers": []any{map[string]any{"address": host, "port": port, "method": method, "password": pass}}},
		},
	}, nil
}

// parseHysteria2 reads a Hysteria 2 link (hy2:// or hysteria2://,
// auth@host:port, with sni, obfs=salamander and obfs-password) into
// Xray's own Hysteria 2 outbound (Xray 26.1.23 and later): QUIC to the
// server, which on networks that let UDP through is often the fastest
// way out. A port list or range ("443,20000-30000": port hopping) dials
// its first port and hops over all of them with Xray's udphop mask, as
// the Hysteria 2 client does: a censor that throttles one UDP flow after
// a while meets a new port every hop-interval seconds (default 30).
func parseHysteria2(link string) (Config, error) {
	scheme, rest, _ := strings.Cut(link, "://")
	end := strings.IndexAny(rest, "/?#")
	if end < 0 {
		end = len(rest)
	}
	authority, suffix := rest[:end], rest[end:]
	userinfo, hp := "", authority
	if at := strings.LastIndexByte(authority, '@'); at >= 0 {
		userinfo, hp = authority[:at], authority[at+1:]
	}
	host, portText := hp, "443"
	if strings.HasPrefix(hp, "[") {
		i := strings.IndexByte(hp, ']')
		if i < 0 {
			return Config{}, errors.New("the link has no server address")
		}
		host = hp[:i+1]
		if tail := hp[i+1:]; strings.HasPrefix(tail, ":") {
			portText = tail[1:]
		}
	} else if h, pt, ok := strings.Cut(hp, ":"); ok {
		host, portText = h, pt
	}
	// "443,8443-8450" or "20000-30000": the first port.
	first := strings.FieldsFunc(portText, func(r rune) bool { return r == ',' || r == '-' })
	if len(first) == 0 {
		return Config{}, errors.New("the link has no server address")
	}
	hop, err := hopPorts(portText)
	if err != nil {
		return Config{}, err
	}
	u, err := url.Parse(scheme + "://" + host + ":" + first[0] + suffix)
	if err != nil {
		return Config{}, err
	}
	h, port, err := hostPort(u)
	if err != nil {
		return Config{}, err
	}
	auth, err := url.PathUnescape(userinfo)
	if err != nil {
		auth = userinfo
	}
	q := u.Query()
	// Some links put the hop ports in the query instead (mport=, ports=).
	if hop == "" {
		for _, k := range []string{"mport", "ports"} {
			if v := strings.TrimSpace(q.Get(k)); v != "" {
				if hop, err = hopPorts(v); err != nil {
					return Config{}, err
				}
				break
			}
		}
	}
	sni := orDefault(q.Get("sni"), q.Get("peer"))
	t := map[string]any{"serverName": sni, "alpn": []string{"h3"}}
	if pcs := q.Get("pcs"); pcs != "" {
		t["pinnedPeerCertSha256"] = pcs
	}
	if vcn := q.Get("vcn"); vcn != "" {
		t["verifyPeerCertByName"] = vcn
	}
	st := map[string]any{
		"network":          "hysteria",
		"hysteriaSettings": map[string]any{"version": 2, "auth": auth},
		"security":         "tls",
		"tlsSettings":      t,
	}
	switch obfs := strings.ToLower(q.Get("obfs")); obfs {
	case "", "none":
	case "salamander":
		pass := q.Get("obfs-password")
		if len(pass) < 4 {
			return Config{}, errors.New("a salamander link needs obfs-password")
		}
		st["finalmask"] = map[string]any{"udp": []any{map[string]any{"type": "salamander", "settings": map[string]any{"password": pass}}}}
	default:
		return Config{}, fmt.Errorf("hysteria obfs %q is not supported", obfs)
	}
	if hop != "" {
		interval := 30
		if v := q.Get("hop-interval"); v != "" {
			// "30" or "30s".
			n, err := strconv.Atoi(strings.TrimSuffix(strings.TrimSpace(v), "s"))
			if err != nil || n < 5 || n > 3600 {
				return Config{}, errors.New("hop-interval must be 5 to 3600 seconds")
			}
			interval = n
		}
		// Xray wraps the UDP masks in reverse order: hopping goes last so
		// it wraps the raw socket, under salamander.
		var masks []any
		if fm, ok := st["finalmask"].(map[string]any); ok {
			masks, _ = fm["udp"].([]any)
		}
		masks = append(masks, map[string]any{"type": "udphop", "settings": map[string]any{
			"mode": "intervalLocal,intervalRemote", "remotePorts": hop, "interval": interval,
		}})
		st["finalmask"] = map[string]any{"udp": masks}
	}
	return Config{
		Name: linkName(u.Fragment, h, port), Protocol: "hysteria", Address: h, Port: port,
		Outbound: map[string]any{
			"protocol":       "hysteria",
			"settings":       map[string]any{"version": 2, "address": h, "port": port},
			"streamSettings": st,
		},
	}, nil
}

// hopPorts reads a port list for hopping ("443,8443-8450", "20000-30000")
// as Xray's PortList takes it. A single port is no hopping: "". At most
// 16 parts; every port 1-65535 and each range low to high.
func hopPorts(text string) (string, error) {
	text = strings.TrimSpace(text)
	if !strings.ContainsAny(text, ",-") {
		return "", nil
	}
	parts := strings.Split(text, ",")
	if len(parts) > 16 {
		return "", errors.New("too many hop ports")
	}
	var out []string
	for _, p := range parts {
		p = strings.TrimSpace(p)
		a, b, ranged := strings.Cut(p, "-")
		if !ranged {
			b = a
		}
		x, err1 := strconv.Atoi(strings.TrimSpace(a))
		y, err2 := strconv.Atoi(strings.TrimSpace(b))
		if err1 != nil || err2 != nil || x < 1 || y > 65535 || x > y {
			return "", fmt.Errorf("bad hop port %q", p)
		}
		if x == y {
			out = append(out, strconv.Itoa(x))
		} else {
			out = append(out, strconv.Itoa(x)+"-"+strconv.Itoa(y))
		}
	}
	if len(out) == 1 && !strings.Contains(out[0], "-") {
		return "", nil
	}
	return strings.Join(out, ","), nil
}

// mergeXHTTPExtra adds a link's XHTTP extra settings to x. The link's own
// path, host and mode stay; anything that is not a JSON object is ignored.
// Without xmux in it, Xray's own defaults apply, which already reuse a few
// connections for many streams.
func mergeXHTTPExtra(x map[string]any, extra string) {
	extra = strings.TrimSpace(extra)
	if extra == "" || len(extra) > 16<<10 {
		return
	}
	var m map[string]any
	if err := json.Unmarshal([]byte(extra), &m); err != nil {
		return
	}
	for k, v := range m {
		switch k {
		case "path", "host", "mode":
			if _, set := x[k]; set && x[k] != "" {
				continue
			}
		}
		x[k] = v
	}
}
