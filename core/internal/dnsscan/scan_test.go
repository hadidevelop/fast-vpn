package dnsscan

import (
	"context"
	"net"
	"strings"
	"testing"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/dnstt"
	"www.bamsoftware.com/git/dnstt.git/dns"
)

func TestExpand(t *testing.T) {
	got := Expand([]string{"8.8.8.8, 8.8.8.8\n1.1.1.1:5353", "10.0.0.0/30", "2.188.21.x", "https://dns.google/dns-query", "junk"}, 0)
	if got[0] != "udp://8.8.8.8:53" || got[1] != "udp://1.1.1.1:5353" {
		t.Fatalf("first: %v", got[:2])
	}
	if got[2] != "udp://10.0.0.1:53" || got[3] != "udp://10.0.0.2:53" {
		t.Fatalf("cidr: %v", got[2:4])
	}
	n := 0
	for _, g := range got {
		if strings.HasPrefix(g, "udp://2.188.21.") {
			n++
		}
	}
	if n != 254 {
		t.Fatalf("2.188.21.x gave %d", n)
	}
	if got[len(got)-1] != "https://dns.google/dns-query" {
		t.Fatalf("last: %s", got[len(got)-1])
	}
	if l := Expand([]string{"2.189.x"}, 100); len(l) != 100 {
		t.Fatalf("limit: %d", len(l))
	}
	if wildcard("2.189.x.x") != "2.189.0.0/16" || wildcard("1.2.3.4") != "" {
		t.Fatal("wildcard")
	}
}

func TestSort(t *testing.T) {
	rs := []Result{
		{Resolver: "a", MS: -1, Tunnel: TunnelFail},
		{Resolver: "b", MS: 50, Tunnel: TunnelFail},
		{Resolver: "c", MS: 90, Tunnel: TunnelOK, TunnelMS: 1200},
		{Resolver: "d", MS: 20, Tunnel: TunnelOK, TunnelMS: 1100},
		{Resolver: "e", MS: 10, Tunnel: TunnelUntested},
	}
	Sort(rs)
	var order []string
	for _, r := range rs {
		order = append(order, r.Resolver)
	}
	if strings.Join(order, "") != "dceba" {
		t.Fatalf("order %v", order)
	}
}

// fakeResolver answers A queries with one record and, for names under
// zone, a TXT answer the way dnstt-server does.
func fakeResolver(t *testing.T, zone string) string {
	pc, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { pc.Close() })
	z, _ := dns.ParseName(zone)
	go func() {
		buf := make([]byte, 4096)
		for {
			n, a, err := pc.ReadFrom(buf)
			if err != nil {
				return
			}
			q, err := dns.MessageFromWireFormat(buf[:n])
			if err != nil || len(q.Question) != 1 {
				continue
			}
			qq := q.Question[0]
			resp := dns.Message{ID: q.ID, Flags: 0x8180, Question: q.Question}
			switch {
			case qq.Type == 1:
				resp.Answer = []dns.RR{{Name: qq.Name, Type: 1, Class: dns.ClassIN, TTL: 60, Data: []byte{1, 2, 3, 4}}}
			case qq.Type == dns.RRTypeTXT:
				if _, ok := qq.Name.TrimSuffix(z); ok {
					resp.Answer = []dns.RR{{Name: qq.Name, Type: dns.RRTypeTXT, Class: dns.ClassIN, TTL: 60, Data: dns.EncodeRDataTXT(nil)}}
				} else {
					resp.Flags = 0x8183
				}
			}
			b, _ := resp.WireFormat()
			pc.WriteTo(b, a)
		}
	}()
	return pc.LocalAddr().String()
}

func TestScanLocal(t *testing.T) {
	good := fakeResolver(t, "t.example.com")
	other := fakeResolver(t, "t.other.org")
	dead, _ := net.ListenPacket("udp", "127.0.0.1:0")
	defer dead.Close()
	o := Options{
		Targets: Expand([]string{good, other, dead.LocalAddr().String()}, 0),
		Domain:  "t.example.com", Parallel: 4,
		Timeout: 500 * time.Millisecond, TunnelTimeout: 800 * time.Millisecond,
	}
	res := Scan(context.Background(), o, nil, nil)
	if len(res) != 2 {
		t.Fatalf("results %+v", res)
	}
	if res[0].Resolver != "udp://"+good || res[0].Tunnel != TunnelOK {
		t.Fatalf("first %+v", res[0])
	}
	if res[1].Tunnel != TunnelFail || res[1].MS < 0 {
		t.Fatalf("second %+v", res[1])
	}
	if _, err := dnstt.Probe(context.Background(), good, "t.example.com"); err != nil {
		t.Fatal(err)
	}
}
