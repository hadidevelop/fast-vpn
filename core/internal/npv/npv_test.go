package npv

import (
	"encoding/base64"
	"os"
	"strings"
	"testing"
)

// synthetic.npvt is Aether's known-answer file (made with a reference
// white-box implementation).
func TestKnownAnswer(t *testing.T) {
	b, err := os.ReadFile("testdata/synthetic.npvt")
	if err != nil {
		t.Fatal(err)
	}
	if !LooksLike(string(b)) {
		t.Fatal("not recognised")
	}
	v, servers, lock, err := Decrypt(string(b))
	if err != nil {
		t.Fatal(err)
	}
	if v != 1 || !strings.Contains(servers, `"name": "Synthetic test"`) || !strings.Contains(servers, "11111111-2222-3333-4444-555555555555") || !strings.Contains(lock, `"message": "hello"`) {
		t.Fatalf("v=%d servers=%s lock=%s", v, servers, lock)
	}
	cs, err := Parse(string(b))
	t.Logf("parse: %d configs err=%v", len(cs), err)
}

func TestNPVO(t *testing.T) {
	enc := func(s string) string { return "npvs1:" + base64.StdEncoding.EncodeToString([]byte(s)) }
	text := `NPVO1
{"configs":[{"name":"A","type":"V2RAY","v2rayProfile":{"configType":5,"server":"` + enc("1.2.3.4") + `","serverPort":"443","password":"11111111-2222-3333-4444-555555555555","network":"ws","security":"tls","sni":"s.example.com","path":"/w"}}]}`
	cs, err := Parse(text)
	if err != nil || len(cs) != 1 || cs[0].Address != "1.2.3.4" || cs[0].Name != "A" {
		t.Fatalf("%+v %v", cs, err)
	}
	locked := `NPVO1
{"lockConfig":{"isLocked":true},"configs":[]}`
	if _, err := Parse(locked); err != ErrLocked {
		t.Fatalf("locked: %v", err)
	}
}
