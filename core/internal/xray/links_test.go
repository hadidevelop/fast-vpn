package xray

import (
	"encoding/base64"
	"testing"
)

func TestParseLinks(t *testing.T) {
	vm := base64.StdEncoding.EncodeToString([]byte(`{"v":"2","ps":"vm","add":"example.com","port":"443","id":"0b1f8a5e-1111-2222-3333-444455556666","aid":"0","net":"ws","host":"h.example.com","path":"/p","tls":"tls","sni":"s.example.com"}`))
	ss := base64.RawURLEncoding.EncodeToString([]byte("aes-256-gcm:secret"))
	links := []string{
		"vless://0b1f8a5e-1111-2222-3333-444455556666@1.2.3.4:443?security=reality&pbk=KEY&sid=ab&fp=chrome&sni=www.example.com&type=tcp&flow=xtls-rprx-vision#Real",
		"vless://0b1f8a5e-1111-2222-3333-444455556666@example.com:443?security=tls&type=xhttp&path=%2Fx&mode=auto#X",
		"trojan://pass@example.com:443?type=grpc&serviceName=svc#T",
		"vmess://" + vm,
		"ss://" + ss + "@5.6.7.8:8388#S",
	}
	for _, l := range links {
		c, err := Parse(l)
		if err != nil {
			t.Fatalf("%s: %v", l, err)
		}
		if c.Address == "" || c.Port == 0 || c.Outbound["protocol"] == nil {
			t.Fatalf("%s: incomplete %+v", l, c)
		}
	}
	if _, err := Parse("hysteria2://x@h:1"); err == nil {
		t.Fatal("hysteria2 should be refused")
	}
	list := base64.StdEncoding.EncodeToString([]byte(links[0] + "\n" + links[2] + "\nbad\n"))
	cs, skipped := ParseList(list)
	if len(cs) != 2 || skipped != 1 {
		t.Fatalf("list: %d configs, %d skipped", len(cs), skipped)
	}
	if cs[0].Name != "Real" {
		t.Fatalf("name %q", cs[0].Name)
	}
}
