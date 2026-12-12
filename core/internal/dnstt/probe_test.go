package dnstt

import (
	"context"
	"net"
	"testing"
)

func TestNormalizeResolver(t *testing.T) {
	cases := map[string]string{
		"8.8.8.8":                      "udp://8.8.8.8:53",
		" udp://1.1.1.1:5353 ":         "udp://1.1.1.1:5353",
		"2001:4860:4860::8888":         "udp://[2001:4860:4860::8888]:53",
		"tls://dns.google":             "tls://dns.google:853",
		"https://dns.google/dns-query": "https://dns.google/dns-query",
		"dns.google":                   "",
		"":                             "",
	}
	for in, want := range cases {
		if got := NormalizeResolver(in); got != want {
			t.Errorf("%q: %q, want %q", in, got, want)
		}
	}
}

func TestPlans(t *testing.T) {
	o := Options{Domain: "t.example.com", PubKey: "00", Resolver: "1.1.1.1", Resolvers: []string{"8.8.8.8", "udp://1.1.1.1:53", "9.9.9.9", "4.2.2.4", "tls://dns.google"}, Parallel: true}
	p := o.Plans()
	if !p[0].multi || len(p[0].Resolvers) != 3 || p[0].Resolvers[2] != "udp://9.9.9.9:53" {
		t.Fatalf("multi plan %+v", p[0])
	}
	if len(p) != 6 || p[1].Resolver != "udp://1.1.1.1:53" || p[5].Resolver != "tls://dns.google:853" {
		t.Fatalf("plans %d %+v", len(p), p)
	}
	o.Dial = func(context.Context, string) (net.Conn, error) { return nil, nil }
	p = o.Plans()
	if len(p) != 1 || p[0].Resolver != "tls://dns.google:853" || p[0].multi {
		t.Fatalf("chained plans %+v", p)
	}
	if !o.Chainable() {
		t.Fatal("chainable")
	}
	if got := (Options{}).Plans(); len(got) != 1 || got[0].Resolver != DefaultResolver {
		t.Fatalf("default %+v", got)
	}
}

func TestPollQuery(t *testing.T) {
	q, err := PollQuery("t.example.com")
	if err != nil || len(q) < 60 {
		t.Fatalf("%v %d", err, len(q))
	}
	if PollOK(q, "t.example.com") {
		t.Fatal("a query is not an answer")
	}
}
