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
	if _, err := Parse("tuic://x@h:1"); err == nil {
		t.Fatal("tuic should be refused")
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

func TestRefuseLocalServers(t *testing.T) {
	for _, l := range []string{
		"trojan://pass@127.0.0.1:443#x",
		"trojan://pass@localhost:443#x",
		"trojan://pass@[::1]:443#x",
		"trojan://pass@0.0.0.0:443#x",
		"trojan://pass@169.254.1.1:443#x",
		`{"protocol":"trojan","settings":{"servers":[{"address":"127.0.0.2","port":1080,"password":"x"}]}}`,
		`{"protocol":"trojan","settings":{"servers":[{"address":"1.2.3.4","port":70000,"password":"x"}]}}`,
	} {
		if _, err := Parse(l); err == nil {
			t.Fatalf("%s accepted", l)
		}
	}
	if _, err := Parse("trojan://pass@1.2.3.4:443#ok"); err != nil {
		t.Fatal(err)
	}
}

func TestHysteria2Link(t *testing.T) {
	c, err := Parse("hy2://p%40ss@example.com:443,8443-8450/?sni=s.example.com&obfs=salamander&obfs-password=secretpw&insecure=1#Hy")
	if err != nil {
		t.Fatal(err)
	}
	if c.Protocol != "hysteria" || c.Address != "example.com" || c.Port != 443 || c.Name != "Hy" {
		t.Fatalf("%+v", c)
	}
	st := c.Outbound["streamSettings"].(map[string]any)
	if st["network"] != "hysteria" || st["hysteriaSettings"].(map[string]any)["auth"] != "p@ss" {
		t.Fatalf("stream %+v", st)
	}
	if _, ok := st["tlsSettings"].(map[string]any)["allowInsecure"]; ok {
		t.Fatal("allowInsecure must never be sent (Xray 26 refuses it)")
	}
	if st["finalmask"] == nil {
		t.Fatal("salamander missing")
	}
	if _, err := Parse("hysteria2://x@example.com:443?obfs=salamander#n"); err == nil {
		t.Fatal("salamander without a password accepted")
	}
	if _, err := Parse("hysteria2://x@127.0.0.1:443#n"); err == nil {
		t.Fatal("local server accepted")
	}
}

func TestInsecureLinkRunsCheckedAndFragment(t *testing.T) {
	c, err := Parse("vless://0b1f8a5e-1111-2222-3333-444455556666@example.com:443?security=tls&type=ws&allowInsecure=1&pcs=AB12&fragment=tlshello,100-200,10-20#I")
	if err != nil {
		t.Fatal(err)
	}
	st := c.Outbound["streamSettings"].(map[string]any)
	tls := st["tlsSettings"].(map[string]any)
	if _, ok := tls["allowInsecure"]; ok || tls["pinnedPeerCertSha256"] != "AB12" {
		t.Fatalf("tls %+v", tls)
	}
	if st["finalmask"] == nil {
		t.Fatal("fragment missing")
	}
	for _, bad := range []string{"tlshello,0-10,1", "x,1-2,3", "1-3,100-200"} {
		if fragmentMask(bad) != nil {
			t.Fatalf("%q accepted", bad)
		}
	}
	o := map[string]any{"streamSettings": map[string]any{"tlsSettings": map[string]any{"allowInsecure": true}}}
	sanitize(o)
	if _, ok := o["streamSettings"].(map[string]any)["tlsSettings"].(map[string]any)["allowInsecure"]; ok {
		t.Fatal("sanitize kept allowInsecure")
	}
}
