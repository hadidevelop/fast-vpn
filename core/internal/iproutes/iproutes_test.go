package iproutes

import (
	"net/netip"
	"testing"
)

func TestComplementCoversEverythingElse(t *testing.T) {
	ex := []netip.Prefix{netip.MustParsePrefix("10.0.0.0/8"), netip.MustParsePrefix("2.144.0.0/14")}
	c := Complement(ex)
	var total uint64
	for _, p := range c {
		total += 1 << (32 - p.Bits())
		for _, e := range ex {
			if p.Overlaps(e) {
				t.Fatalf("%s overlaps %s", p, e)
			}
		}
	}
	if want := uint64(1<<32) - (1 << 24) - (1 << 18); total != want {
		t.Fatalf("covered %d want %d", total, want)
	}
}

func TestIranSplit(t *testing.T) {
	ir := Iran()
	if len(ir) < 500 {
		t.Fatalf("only %d networks", len(ir))
	}
	s := IranSplit()
	if s.Coverage < 0.6 || s.Coverage > 0.9 {
		t.Fatalf("coverage %.2f", s.Coverage)
	}
	if len(s.Include) > 1000 {
		t.Fatalf("%d routes for old Android", len(s.Include))
	}
	tehran := netip.MustParseAddr("2.176.1.1")
	cloudflare := netip.MustParseAddr("1.1.1.1")
	in := func(a netip.Addr) bool {
		for _, r := range s.Include {
			if netip.MustParsePrefix(r).Contains(a) {
				return true
			}
		}
		return false
	}
	if in(tehran) || !in(cloudflare) {
		t.Fatal("routes are wrong")
	}
}

func TestCollapseMerges(t *testing.T) {
	got := Collapse([]netip.Prefix{netip.MustParsePrefix("10.0.0.128/25"), netip.MustParsePrefix("10.0.0.0/25"), netip.MustParsePrefix("10.0.0.5/32")})
	if len(got) != 1 || got[0].String() != "10.0.0.0/24" {
		t.Fatal(got)
	}
}
