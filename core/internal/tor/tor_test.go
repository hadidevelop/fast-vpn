package tor

import (
	"bytes"
	"io"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestParseBridge(t *testing.T) {
	b, err := ParseBridge("Bridge obfs4 1.2.3.4:443 39562501228A4D5E27FCA4C0C81A01EE23AE3EE4 cert=abc iat-mode=0")
	if err != nil {
		t.Fatal(err)
	}
	if b.Transport != Obfs4 || b.Addr != "1.2.3.4:443" || b.Fingerprint != "39562501228A4D5E27FCA4C0C81A01EE23AE3EE4" || len(b.Args) != 2 {
		t.Fatalf("%+v", b)
	}
	if b.Line != "obfs4 1.2.3.4:443 39562501228A4D5E27FCA4C0C81A01EE23AE3EE4 cert=abc iat-mode=0" {
		t.Errorf("line %q", b.Line)
	}
	w, err := ParseBridge("webtunnel [2001:db8::1]:443 97DAD2681D6107702CB6CD502B74710B0123AEC1 url=https://example.com/x ver=0.0.7")
	if err != nil || w.Transport != WebTunnel {
		t.Fatalf("%+v %v", w, err)
	}
	if m, err := ParseBridge("meek 192.0.2.20:80 url=https://x front=y"); err != nil || m.Transport != Meek {
		t.Errorf("meek alias: %+v %v", m, err)
	}
	for _, bad := range []string{
		"", "obfs4", "1.2.3.4:443 ABCDEF", "obfs4 1.2.3.4:443 39562501228A4D5E27FCA4C0C81A01EE23AE3EE4",
		"webtunnel [2001:db8::1]:443", "foo 1.2.3.4:1", "obfs4 nothost cert=x", "snowflake 1.2.3.4:1 junk",
	} {
		if _, err := ParseBridge(bad); err == nil {
			t.Errorf("%q: no error", bad)
		}
	}
}

func TestDefaultsParse(t *testing.T) {
	for _, tr := range []string{Snowflake, WebTunnel, Obfs4, Meek} {
		lines := Defaults(tr)
		if len(lines) == 0 {
			t.Errorf("no built-in %s bridges", tr)
		}
		for _, l := range lines {
			if b, err := ParseBridge(l); err != nil || b.Transport != tr {
				t.Errorf("built-in %q: %v", l, err)
			}
		}
	}
}

func TestPlan(t *testing.T) {
	p := Plan(Options{}, nil)
	if len(p) != 3 || p[0][0].Transport != Snowflake || p[1][0].Transport != WebTunnel || p[2][0].Transport != Meek {
		t.Fatalf("auto plan: %d steps", len(p))
	}
	p = Plan(Options{}, []string{"obfs4 9.9.9.9:1 cert=q iat-mode=0"})
	if len(p) != 4 || p[2][0].Transport != Obfs4 || p[3][0].Transport != Meek {
		t.Fatalf("auto plan with fetched obfs4: %d steps", len(p))
	}
	own := "# mine\nobfs4 5.6.7.8:9 cert=zz iat-mode=0\n\nwebtunnel [2001:db8::9]:443 url=https://w.example/p\nbad line"
	p = Plan(Options{Transport: WebTunnel, Bridges: own}, nil)
	if len(p) != 2 {
		t.Fatalf("plan with own bridges: %d steps", len(p))
	}
	if len(p[0]) != 1 || p[0][0].Addr != "[2001:db8::9]:443" {
		t.Errorf("own WebTunnel bridges replace the built-in ones: %+v", p[0])
	}
	if p[1][0].Transport != Obfs4 || p[1][0].Addr != "5.6.7.8:9" {
		t.Errorf("own obfs4 bridge comes after: %+v", p[1])
	}
	fetched := []string{"obfs4 9.9.9.9:1 cert=q iat-mode=0"}
	p = Plan(Options{Transport: Obfs4}, fetched)
	if n := len(p[0]); n != len(DefaultObfs4)+1 {
		t.Errorf("fetched bridges join the built-in ones: %d", n)
	}
}

func TestTorrc(t *testing.T) {
	b, _ := ParseBridge(DefaultSnowflake[0])
	rc := buildTorrc("/d", "/p", "/c", 42, Config{Bridges: []Bridge{b, b}}, map[string]string{Snowflake: "127.0.0.1:5555"})
	for _, want := range []string{"UseBridges 1", "ClientTransportPlugin snowflake socks5 127.0.0.1:5555", "Bridge snowflake 192.0.2.3:80", "__OwningControllerProcess 42", "SocksPort 127.0.0.1:auto", "Log notice stdout"} {
		if !strings.Contains(rc, want) {
			t.Errorf("torrc lacks %q:\n%s", want, rc)
		}
	}
	if strings.Count(rc, "ClientTransportPlugin") != 1 {
		t.Error("one plugin line per transport")
	}
	up := buildTorrc("/d", "/p", "/c", 1, Config{Upstream: "127.0.0.1:7777"}, nil)
	if !strings.Contains(up, "Socks5Proxy 127.0.0.1:7777") || strings.Contains(up, "UseBridges") {
		t.Errorf("upstream torrc:\n%s", up)
	}
}

func TestParseBootstrap(t *testing.T) {
	p, s := parseBootstrap(`NOTICE BOOTSTRAP PROGRESS=45 TAG=requesting_descriptors SUMMARY="Asking for relay descriptors"`)
	if p != 45 || s != "Asking for relay descriptors" {
		t.Errorf("%d %q", p, s)
	}
	if p, _ := parseBootstrap("garbage"); p != 0 {
		t.Error(p)
	}
}

func TestParseSettings(t *testing.T) {
	data := []byte(`{"settings":[{"bridges":{"type":"webtunnel","bridge_strings":["webtunnel [2001:db8::1]:443 97DAD2681D6107702CB6CD502B74710B0123AEC1 url=https://a.example/b ver=0.0.7","junk"]}}]}`)
	lines, err := parseSettings(data)
	if err != nil || len(lines) != 1 {
		t.Fatalf("%v %v", lines, err)
	}
	if _, err := parseSettings([]byte(`{"settings":[]}`)); err == nil {
		t.Error("empty settings")
	}
}

type rw struct {
	r   io.Reader
	out bytes.Buffer
}

func (c *rw) Read(p []byte) (int, error)  { return c.r.Read(p) }
func (c *rw) Write(p []byte) (int, error) { return c.out.Write(p) }

func TestSocksHandshake(t *testing.T) {
	req := []byte{5, 1, 0, 5, 1, 0, 3, 11}
	req = append(req, "example.com"...)
	req = append(req, 1, 187)
	c := &rw{r: bytes.NewReader(req)}
	target, err := socksHandshake(c)
	if err != nil || target != "example.com:443" {
		t.Fatalf("%q %v", target, err)
	}
	c = &rw{r: bytes.NewReader([]byte{5, 1, 0, 5, 1, 0, 1, 1, 2, 3, 4, 0, 80})}
	if target, err := socksHandshake(c); err != nil || target != "1.2.3.4:80" {
		t.Fatalf("%q %v", target, err)
	}
	c = &rw{r: bytes.NewReader([]byte{5, 1, 0, 5, 3, 0, 1, 1, 2, 3, 4, 0, 80})}
	if _, err := socksHandshake(c); err == nil {
		t.Error("UDP ASSOCIATE accepted")
	}
}

// Tor's SOCKS port is a unix socket in a private folder when one can be
// made, so other apps cannot use it; loopback TCP otherwise.
func TestSocksUnixSocket(t *testing.T) {
	dir := t.TempDir()
	p := socketPath(dir)
	if p == "" {
		t.Skip("temp dir path too long for a unix socket")
	}
	st, err := os.Stat(filepath.Dir(p))
	if err != nil || st.Mode().Perm() != 0o700 {
		t.Fatalf("socket folder not private: %v %v", st, err)
	}
	rc := buildTorrcWith("/d", "/p", "/c", 1, Config{}, nil, p)
	if !strings.Contains(rc, "SocksPort unix:\""+p+"\"") || strings.Contains(rc, "SocksPort 127.0.0.1") {
		t.Fatalf("torrc: %s", rc)
	}
	if n, a := socksNetwork("unix:\"" + p + "\""); n != "unix" || a != p {
		t.Fatalf("got %s %s", n, a)
	}
	if n, a := socksNetwork("127.0.0.1:9050"); n != "tcp" || a != "127.0.0.1:9050" {
		t.Fatalf("got %s %s", n, a)
	}
	if socketPath("/" + strings.Repeat("x", 120)) != "" {
		t.Fatal("too long a path accepted")
	}
}
