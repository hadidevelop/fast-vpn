// Command gen rewrites internal/iproutes/ir4.txt from RIPE NCC's delegated
// statistics. Run from the module root: go run ./internal/iproutes/gen
package main

import (
	"bufio"
	"fmt"
	"math/bits"
	"net/http"
	"net/netip"
	"os"
	"strconv"
	"strings"

	"github.com/armanlife/arman-vpn-client/core/internal/iproutes"
)

const source = "https://ftp.ripe.net/pub/stats/ripencc/delegated-ripencc-latest"

func main() {
	resp, err := http.Get(source)
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
	defer resp.Body.Close()
	var nets []netip.Prefix
	sc := bufio.NewScanner(resp.Body)
	for sc.Scan() {
		f := strings.Split(sc.Text(), "|")
		if len(f) < 7 || f[1] != "IR" || f[2] != "ipv4" || (f[6] != "allocated" && f[6] != "assigned") {
			continue
		}
		start, err := netip.ParseAddr(f[3])
		if err != nil {
			continue
		}
		n, err := strconv.ParseUint(f[4], 10, 32)
		if err != nil || n == 0 {
			continue
		}
		nets = append(nets, rangePrefixes(start, uint32(n))...)
	}
	out := []string{
		"# Iran's IPv4 networks (RIPE NCC delegated statistics, allocated and assigned, collapsed).",
		"# Regenerate: go run ./internal/iproutes/gen",
	}
	for _, p := range iproutes.Collapse(nets) {
		out = append(out, p.String())
	}
	if err := os.WriteFile("internal/iproutes/ir4.txt", []byte(strings.Join(out, "\n")+"\n"), 0o644); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}

func rangePrefixes(start netip.Addr, n uint32) []netip.Prefix {
	var out []netip.Prefix
	a := start.As4()
	cur := uint32(a[0])<<24 | uint32(a[1])<<16 | uint32(a[2])<<8 | uint32(a[3])
	end := uint64(cur) + uint64(n)
	for uint64(cur) < end {
		size := bits.TrailingZeros32(cur)
		if cur == 0 {
			size = 32
		}
		for size > 0 && uint64(cur)+(uint64(1)<<size) > end {
			size--
		}
		ip := netip.AddrFrom4([4]byte{byte(cur >> 24), byte(cur >> 16), byte(cur >> 8), byte(cur)})
		out = append(out, netip.PrefixFrom(ip, 32-size))
		cur += uint32(uint64(1) << size)
		if size == 32 {
			break
		}
	}
	return out
}
