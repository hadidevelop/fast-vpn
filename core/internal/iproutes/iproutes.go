// Package iproutes holds Iran's IPv4 networks and turns them into the
// VPN's routes, so Iranian sites can go directly in WARP mode. Android 13
// and newer exclude them from the VPN (VpnService.Builder.excludeRoute);
// older versions can only add routes, so the VPN routes everything except
// the larger Iranian blocks, which keeps the number of routes small.
package iproutes

import (
	_ "embed"
	"net/netip"
	"sort"
	"strings"
)

//go:embed ir4.txt
var ir4 string

// Iran is Iran's IPv4 networks.
func Iran() []netip.Prefix {
	var out []netip.Prefix
	for _, line := range strings.Split(ir4, "\n") {
		line = strings.TrimSpace(line)
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		if p, err := netip.ParsePrefix(line); err == nil {
			out = append(out, p.Masked())
		}
	}
	return out
}

// Local networks never go into the VPN when Iranian sites go directly.
var Local = []netip.Prefix{
	netip.MustParsePrefix("10.0.0.0/8"),
	netip.MustParsePrefix("100.64.0.0/10"),
	netip.MustParsePrefix("169.254.0.0/16"),
	netip.MustParsePrefix("172.16.0.0/12"),
	netip.MustParsePrefix("192.168.0.0/16"),
	netip.MustParsePrefix("224.0.0.0/4"),
}

// OldAndroidMaxBits is the longest Iranian prefix the routes leave out on
// Android below 13: /17 and larger blocks, about 70% of Iran's addresses in
// some 460 routes.
const OldAndroidMaxBits = 17

// Collapse sorts prefixes and merges overlapping and adjacent ones.
func Collapse(in []netip.Prefix) []netip.Prefix {
	ps := make([]netip.Prefix, 0, len(in))
	for _, p := range in {
		if p.IsValid() && p.Addr().Is4() {
			ps = append(ps, p.Masked())
		}
	}
	sort.Slice(ps, func(i, j int) bool {
		if c := ps[i].Addr().Compare(ps[j].Addr()); c != 0 {
			return c < 0
		}
		return ps[i].Bits() < ps[j].Bits()
	})
	var out []netip.Prefix
	for _, p := range ps {
		if n := len(out); n > 0 && out[n-1].Contains(p.Addr()) {
			continue
		}
		out = append(out, p)
		// Merge siblings upwards: 10.0.0.0/25 + 10.0.0.128/25 -> /24.
		for len(out) >= 2 {
			a, b := out[len(out)-2], out[len(out)-1]
			if a.Bits() != b.Bits() || a.Bits() == 0 {
				break
			}
			parent, _ := a.Addr().Prefix(a.Bits() - 1)
			if parent.Addr() != a.Addr() || !parent.Contains(b.Addr()) {
				break
			}
			out = append(out[:len(out)-2], parent)
		}
	}
	return out
}

// Complement is every IPv4 address outside exclude, as prefixes.
func Complement(exclude []netip.Prefix) []netip.Prefix {
	ex := Collapse(exclude)
	var out []netip.Prefix
	var walk func(p netip.Prefix, ex []netip.Prefix)
	walk = func(p netip.Prefix, ex []netip.Prefix) {
		var inside []netip.Prefix
		for _, e := range ex {
			if e.Bits() <= p.Bits() && e.Contains(p.Addr()) {
				return
			}
			if p.Contains(e.Addr()) {
				inside = append(inside, e)
			}
		}
		if len(inside) == 0 {
			out = append(out, p)
			return
		}
		lo := netip.PrefixFrom(p.Addr(), p.Bits()+1)
		hiAddr := p.Addr().As4()
		bit := p.Bits()
		hiAddr[bit/8] |= 0x80 >> (bit % 8)
		hi := netip.PrefixFrom(netip.AddrFrom4(hiAddr), p.Bits()+1)
		walk(lo, inside)
		walk(hi, inside)
	}
	walk(netip.MustParsePrefix("0.0.0.0/0"), ex)
	return out
}

// Split is the VPN's routes when Iranian sites go directly.
type Split struct {
	// Exclude is for Android 13 and newer: route everything, leave these out.
	Exclude []string `json:"exclude"`
	// Include is for older Android: route only these.
	Include []string `json:"include"`
	// Coverage is the share of Iran's addresses Include leaves out.
	Coverage float64 `json:"coverage"`
}

// IranSplit computes both forms.
func IranSplit() Split {
	ir := Iran()
	var big []netip.Prefix
	var all, covered float64
	for _, p := range ir {
		size := float64(uint64(1) << (32 - p.Bits()))
		all += size
		if p.Bits() <= OldAndroidMaxBits {
			big = append(big, p)
			covered += size
		}
	}
	s := Split{}
	for _, p := range append(append([]netip.Prefix{}, Local...), ir...) {
		s.Exclude = append(s.Exclude, p.String())
	}
	for _, p := range Complement(append(append([]netip.Prefix{}, Local...), big...)) {
		s.Include = append(s.Include, p.String())
	}
	if all > 0 {
		s.Coverage = covered / all
	}
	return s
}
