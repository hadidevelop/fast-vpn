// Package awg runs an AmneziaWG tunnel in process (amneziawg-go, MIT):
// WireGuard with junk packets before the handshake, padded handshake
// messages and changed message headers, so DPI that knows WireGuard's
// fixed sizes and headers does not match it. It reads the standard
// AmneziaWG .conf (Jc, Jmin, Jmax, S1, S2, H1 to H4, and S3, S4, I1 to I5
// of AmneziaWG 1.5).
package awg

import (
	"bufio"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"strconv"
	"strings"
)

// Config is one AmneziaWG interface with its single peer.
type Config struct {
	PrivateKey [32]byte
	Addresses  []netip.Prefix
	DNS        []netip.Addr
	MTU        int

	// Obfuscation, as named in the .conf; empty when not set.
	Jc, Jmin, Jmax, S1, S2, S3, S4 int
	H1, H2, H3, H4                 string
	I                              [5]string

	PeerKey      [32]byte
	PresharedKey [32]byte
	HasPSK       bool
	// Endpoint is host:port as written; the host may be a name.
	Endpoint   string
	AllowedIPs []netip.Prefix
	Keepalive  int
}

// Parse reads a .conf ([Interface] and one [Peer]). Unknown keys are
// ignored, so configs from other clients (with Table, PostUp and so on)
// import as they are.
func Parse(text string) (*Config, error) {
	c := &Config{}
	section := ""
	peers := 0
	sc := bufio.NewScanner(strings.NewReader(text))
	sc.Buffer(make([]byte, 64<<10), 1<<20)
	for sc.Scan() {
		line := strings.TrimSpace(sc.Text())
		if line == "" || line[0] == '#' || line[0] == ';' {
			continue
		}
		if strings.HasPrefix(line, "[") && strings.HasSuffix(line, "]") {
			section = strings.ToLower(strings.TrimSpace(line[1 : len(line)-1]))
			if section == "peer" {
				peers++
			}
			continue
		}
		k, v, ok := strings.Cut(line, "=")
		if !ok {
			continue
		}
		k = strings.ToLower(strings.TrimSpace(k))
		v = strings.TrimSpace(v)
		var err error
		switch section {
		case "interface":
			err = c.setInterface(k, v)
		case "peer":
			if peers == 1 {
				err = c.setPeer(k, v)
			}
		}
		if err != nil {
			return nil, fmt.Errorf("%s: %w", k, err)
		}
	}
	if err := sc.Err(); err != nil {
		return nil, err
	}
	return c, c.check()
}

func (c *Config) setInterface(k, v string) error {
	var err error
	num := func(dst *int) {
		var n int
		n, err = strconv.Atoi(v)
		if err == nil && n < 0 {
			err = errors.New("negative")
		}
		*dst = n
	}
	switch k {
	case "privatekey":
		c.PrivateKey, err = key(v)
	case "address":
		for _, a := range list(v) {
			p, e := prefix(a)
			if e != nil {
				return e
			}
			c.Addresses = append(c.Addresses, p)
		}
	case "dns":
		for _, a := range list(v) {
			if ip, e := netip.ParseAddr(a); e == nil {
				c.DNS = append(c.DNS, ip)
			}
		}
	case "mtu":
		num(&c.MTU)
	case "jc":
		num(&c.Jc)
	case "jmin":
		num(&c.Jmin)
	case "jmax":
		num(&c.Jmax)
	case "s1":
		num(&c.S1)
	case "s2":
		num(&c.S2)
	case "s3":
		num(&c.S3)
	case "s4":
		num(&c.S4)
	case "h1":
		c.H1 = v
	case "h2":
		c.H2 = v
	case "h3":
		c.H3 = v
	case "h4":
		c.H4 = v
	case "i1", "i2", "i3", "i4", "i5":
		c.I[k[1]-'1'] = v
	}
	return err
}

func (c *Config) setPeer(k, v string) error {
	var err error
	switch k {
	case "publickey":
		c.PeerKey, err = key(v)
	case "presharedkey":
		c.PresharedKey, err = key(v)
		c.HasPSK = err == nil
	case "endpoint":
		if _, _, e := net.SplitHostPort(v); e != nil {
			return e
		}
		c.Endpoint = v
	case "allowedips":
		for _, a := range list(v) {
			p, e := prefix(a)
			if e != nil {
				return e
			}
			c.AllowedIPs = append(c.AllowedIPs, p)
		}
	case "persistentkeepalive":
		if v != "off" {
			c.Keepalive, err = strconv.Atoi(v)
		}
	}
	return err
}

func (c *Config) check() error {
	var zero [32]byte
	switch {
	case c.PrivateKey == zero:
		return errors.New("no PrivateKey in [Interface]")
	case len(c.Addresses) == 0:
		return errors.New("no Address in [Interface]")
	case c.PeerKey == zero:
		return errors.New("no [Peer] with a PublicKey")
	case c.Endpoint == "":
		return errors.New("no Endpoint in [Peer]")
	case c.Jmin > c.Jmax:
		return errors.New("Jmin is larger than Jmax")
	}
	return nil
}

// Obfuscated reports whether the config sets any AmneziaWG option; with
// none it is plain WireGuard, which also works.
func (c *Config) Obfuscated() bool {
	return c.Jc > 0 || c.S1 > 0 || c.S2 > 0 || c.H1 != "" || c.I[0] != ""
}

// Host is the endpoint's host (a name or an address).
func (c *Config) Host() string {
	h, _, _ := net.SplitHostPort(c.Endpoint)
	return h
}

// UAPI is the device configuration for amneziawg-go, with the peer at
// endpoint (the Endpoint's host looked up).
func (c *Config) UAPI(endpoint netip.AddrPort) string {
	var b strings.Builder
	w := func(k, v string) { b.WriteString(k + "=" + v + "\n") }
	n := func(k string, v int) {
		if v > 0 {
			w(k, strconv.Itoa(v))
		}
	}
	w("private_key", hex.EncodeToString(c.PrivateKey[:]))
	n("jc", c.Jc)
	n("jmin", c.Jmin)
	n("jmax", c.Jmax)
	n("s1", c.S1)
	n("s2", c.S2)
	n("s3", c.S3)
	n("s4", c.S4)
	for i, h := range []string{c.H1, c.H2, c.H3, c.H4} {
		if h != "" {
			w("h"+strconv.Itoa(i+1), h)
		}
	}
	for i, p := range c.I {
		if p != "" {
			w("i"+strconv.Itoa(i+1), p)
		}
	}
	w("public_key", hex.EncodeToString(c.PeerKey[:]))
	if c.HasPSK {
		w("preshared_key", hex.EncodeToString(c.PresharedKey[:]))
	}
	w("endpoint", endpoint.String())
	keep := c.Keepalive
	if keep == 0 {
		// Mobile networks drop idle UDP mappings quickly.
		keep = 25
	}
	w("persistent_keepalive_interval", strconv.Itoa(keep))
	// Every address goes through the tunnel; the VPN decides what reaches it.
	w("allowed_ip", "0.0.0.0/0")
	w("allowed_ip", "::/0")
	return b.String()
}

func key(v string) ([32]byte, error) {
	var k [32]byte
	b, err := base64.StdEncoding.DecodeString(v)
	if err != nil || len(b) != 32 {
		return k, errors.New("not a 32-byte base64 key")
	}
	copy(k[:], b)
	return k, nil
}

func list(v string) []string {
	var out []string
	for _, p := range strings.Split(v, ",") {
		if p = strings.TrimSpace(p); p != "" {
			out = append(out, p)
		}
	}
	return out
}

func prefix(v string) (netip.Prefix, error) {
	if strings.Contains(v, "/") {
		return netip.ParsePrefix(v)
	}
	a, err := netip.ParseAddr(v)
	if err != nil {
		return netip.Prefix{}, err
	}
	return netip.PrefixFrom(a, a.BitLen()), nil
}
