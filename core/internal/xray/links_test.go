package xray

import (
	"encoding/base64"
	"encoding/json"
	"net/url"
	"strings"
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
	masks := st["finalmask"].(map[string]any)["udp"].([]any)
	if len(masks) != 2 || masks[0].(map[string]any)["type"] != "salamander" || masks[1].(map[string]any)["type"] != "udphop" {
		t.Fatalf("masks %+v", masks)
	}
	if hs := masks[1].(map[string]any)["settings"].(map[string]any); hs["remotePorts"] != "443,8443-8450" || hs["interval"] != 30 {
		t.Fatalf("hop %+v", hs)
	}
	one, err := Parse("hy2://pw@example.com:443/?sni=s.example.com&mport=20000-30000&hop-interval=15s#h")
	if err != nil {
		t.Fatal(err)
	}
	hm := one.Outbound["streamSettings"].(map[string]any)["finalmask"].(map[string]any)["udp"].([]any)
	if hs := hm[0].(map[string]any)["settings"].(map[string]any); hs["remotePorts"] != "20000-30000" || hs["interval"] != 15 {
		t.Fatalf("mport hop %+v", hs)
	}
	plain, _ := Parse("hy2://pw@example.com:443/?sni=s.example.com#p")
	if plain.Outbound["streamSettings"].(map[string]any)["finalmask"] != nil {
		t.Fatal("one port must not hop")
	}
	if _, err := Parse("hy2://pw@example.com:443,9-3/?sni=s#b"); err == nil {
		t.Fatal("backwards range accepted")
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

func TestApplyFragment(t *testing.T) {
	c, _ := Parse("vless://0b1f8a5e-1111-2222-3333-444455556666@example.com:443?security=tls&type=ws&sni=a.example.com#v")
	if !ApplyFragment(&c, FragmentA) {
		t.Fatal("TLS config not fragmented")
	}
	tcp := c.Outbound["streamSettings"].(map[string]any)["finalmask"].(map[string]any)["tcp"].([]any)
	if len(tcp) != 2 || tcp[0].(map[string]any)["settings"].(map[string]any)["packets"] != "tlshello" {
		t.Fatalf("masks %+v", tcp)
	}
	if ApplyFragment(&c, FragmentB) {
		t.Fatal("masks applied twice")
	}
	own, _ := Parse("vless://0b1f8a5e-1111-2222-3333-444455556666@example.com:443?security=tls&type=ws&fragment=tlshello,100-200,10-20#o")
	if ApplyFragment(&own, FragmentA) {
		t.Fatal("the link's own fragment was replaced")
	}
	re, _ := Parse("vless://0b1f8a5e-1111-2222-3333-444455556666@example.com:443?security=reality&pbk=abc&sni=www.microsoft.com#r")
	if ApplyFragment(&re, FragmentA) {
		t.Fatal("REALITY fragmented")
	}
	hy, _ := Parse("hy2://pw@example.com:443/?sni=s.example.com#h")
	if ApplyFragment(&hy, FragmentA) {
		t.Fatal("Hysteria fragmented")
	}
	plain, _ := Parse("vless://0b1f8a5e-1111-2222-3333-444455556666@example.com:80?type=ws#p")
	if ApplyFragment(&plain, FragmentA) {
		t.Fatal("plain config fragmented")
	}
}

func TestXHTTPExtra(t *testing.T) {
	x := map[string]any{"path": "/a", "host": "h.example"}
	mergeXHTTPExtra(x, `{"xmux":{"maxConcurrency":"16-32"},"path":"/b","noGRPCHeader":true}`)
	if x["path"] != "/a" || x["noGRPCHeader"] != true {
		t.Fatalf("merged %v", x)
	}
	if _, ok := x["xmux"].(map[string]any); !ok {
		t.Fatalf("no xmux: %v", x)
	}
	y := map[string]any{"path": "/a"}
	mergeXHTTPExtra(y, "not json")
	if len(y) != 1 {
		t.Fatalf("bad extra changed %v", y)
	}
}

// Links as shared in Iranian channels in December 2026: XHTTP modes, PQC
// VLESS encryption, extra, finalmask (fm), ECH and REALITY's pqv.
func TestCurrentIranLinks(t *testing.T) {
	fm := `{"tcp":[{"type":"merge","settings":{"times":30,"delayMs":20,"maxBytes":8192}},{"type":"fragment","settings":{"packets":"tlshello","lengths":["0","104","1"],"delays":["0"]}}]}`
	links := map[string]string{
		"stream-one": "vless://0b1f8a5e-1111-2222-3333-444455556666@de.example.net:443?mode=stream-one&path=%2Findex.php&security=reality&encryption=mlkem768x25519plus.native.0rtt.abc&pbk=KEY&sid=ab&fp=firefox&sni=www.nu.nl&type=xhttp&pqv=PQV#a",
		"packet-up":  "vless://0b1f8a5e-1111-2222-3333-444455556666@x.up.railway.app:443?mode=packet-up&path=%2Fapi&security=tls&alpn=h2&extra=%7B%22xPaddingBytes%22%3A%22100-1000%22%7D&host=x.up.railway.app&type=xhttp&fp=edge#b",
		"fm-ech":     "vless://0b1f8a5e-1111-2222-3333-444455556666@104.16.1.1:443?security=tls&type=ws&path=%2F&host=w.example.com&sni=w.example.com&fp=chrome&ech=AEX%2Bconfig&fm=" + url.QueryEscape(fm) + "#c",
	}
	for name, l := range links {
		c, err := Parse(l)
		if err != nil {
			t.Fatalf("%s: %v", name, err)
		}
		raw, _ := json.Marshal(c.Outbound)
		s := string(raw)
		switch name {
		case "stream-one":
			for _, want := range []string{`"mode":"stream-one"`, `mlkem768x25519plus.native.0rtt.abc`, `"fingerprint":"firefox"`, `"mldsa65Verify":"PQV"`} {
				if !strings.Contains(s, want) {
					t.Fatalf("%s: no %s in %s", name, want, s)
				}
			}
		case "packet-up":
			if !strings.Contains(s, `"xPaddingBytes":"100-1000"`) || !strings.Contains(s, `"mode":"packet-up"`) {
				t.Fatalf("%s: %s", name, s)
			}
		case "fm-ech":
			if !strings.Contains(s, `"echConfigList":"AEX+config"`) || !strings.Contains(s, `"maxBytes":8192`) {
				t.Fatalf("%s: %s", name, s)
			}
		}
	}
}
