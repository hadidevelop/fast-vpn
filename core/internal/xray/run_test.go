package xray

import (
	"context"
	"encoding/json"
	"net/http"
	"strings"
	"testing"
)

func TestConfigJSONLoginSanitizeChain(t *testing.T) {
	c, err := Parse(`{"protocol":"vless","tag":"x","settings":{"vnext":[{"address":"1.2.3.4","port":443,"users":[{"id":"0b1f8a5e-1111-2222-3333-444455556666"}]}]},"proxySettings":{"tag":"direct"},"streamSettings":{"sockopt":{"dialerProxy":"direct","interface":"wlan0","mark":1}}}`)
	if err != nil {
		t.Fatal(err)
	}
	b, err := configJSON(context.Background(), []Config{c}, []int{20000}, "u1", "p1", RunOptions{Upstream: &Upstream{Addr: "127.0.0.1:9", User: "cu", Pass: "cp"}})
	if err != nil {
		t.Fatal(err)
	}
	var m struct {
		Inbounds  []map[string]any `json:"inbounds"`
		Outbounds []map[string]any `json:"outbounds"`
	}
	if err := json.Unmarshal(b, &m); err != nil {
		t.Fatal(err)
	}
	in := m.Inbounds[0]
	if in["listen"] != "127.0.0.1" || in["settings"].(map[string]any)["auth"] != "password" {
		t.Fatalf("inbound without a login: %v", in)
	}
	out := m.Outbounds[0]
	if _, ok := out["proxySettings"]; ok {
		t.Fatal("proxySettings kept")
	}
	so := out["streamSettings"].(map[string]any)["sockopt"].(map[string]any)
	if so["dialerProxy"] != "chain-up" || so["interface"] != nil {
		t.Fatalf("sockopt %v", so)
	}
	if !strings.Contains(string(b), `"udp":true`) {
		t.Fatalf("inbound without UDP: %s", b)
	}
	if !strings.Contains(string(b), `"tag":"chain-up"`) || !strings.Contains(string(b), `"user":"cu"`) {
		t.Fatalf("no chain outbound: %s", b)
	}
	// Without a chain, nothing points at chain-up.
	b, _ = configJSON(context.Background(), []Config{c}, []int{20000}, "u1", "p1", RunOptions{})
	if strings.Contains(string(b), "chain-up") || strings.Contains(string(b), `"direct"`) {
		t.Fatalf("unexpected: %s", b)
	}
}

func TestFetchHTTPSOnly(t *testing.T) {
	if _, _, err := Fetch(context.Background(), http.DefaultClient, "http://example.com/sub"); err == nil {
		t.Fatal("a cleartext subscription was fetched")
	}
}

// In a chain the server's name is not looked up on the phone: it stays a
// name for the outer hop to resolve through its tunnel.
func TestChainKeepsServerName(t *testing.T) {
	c, err := Parse(`{"protocol":"vless","settings":{"vnext":[{"address":"server.example.com","port":443,"users":[{"id":"0b1f8a5e-1111-2222-3333-444455556666"}]}]}}`)
	if err != nil {
		t.Fatal(err)
	}
	o := resolve(context.Background(), c, true)
	addr := o["settings"].(map[string]any)["vnext"].([]any)[0].(map[string]any)["address"]
	if addr != "server.example.com" {
		t.Fatalf("name replaced: %v", addr)
	}
}
