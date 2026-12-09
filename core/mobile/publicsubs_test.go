package mobile

import (
	"context"
	"crypto/ed25519"
	"encoding/base64"
	"encoding/json"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"

	"github.com/armanlife/arman-vpn-client/core/internal/signing"
)

func signWith(t *testing.T, data []byte) (pub string, sig []byte) {
	t.Helper()
	pk, sk, err := ed25519.GenerateKey(nil)
	if err != nil {
		t.Fatal(err)
	}
	return base64.StdEncoding.EncodeToString(pk), []byte(base64.StdEncoding.EncodeToString(ed25519.Sign(sk, data)) + "\n")
}

const goodList = `{"version":3,"subs":[{"id":"a_b","name":"A","url":"https://example.com/s.txt"},{"id":"c","name":"C","url":"https://raw.githubusercontent.com/x/y/main/z"}]}`

func withKey(t *testing.T, k string) {
	old := signing.Key
	signing.Key = k
	t.Cleanup(func() { signing.Key = old })
}

func TestPublicSubsSignature(t *testing.T) {
	data := []byte(goodList)
	pub, sig := signWith(t, data)
	withKey(t, pub)
	l, err := parsePublicSubs(data, sig)
	if err != nil {
		t.Fatal(err)
	}
	if l.Version != 3 || len(l.Subs) != 2 || l.Subs[1].ID != "c" {
		t.Fatalf("%+v", l)
	}
	// A changed list, a bad signature, another key: refused.
	if _, err := parsePublicSubs([]byte(strings.Replace(goodList, "example.com", "evil.example", 1)), sig); err == nil {
		t.Fatal("a changed list was accepted")
	}
	if _, err := parsePublicSubs(data, []byte("AAAA")); err == nil {
		t.Fatal("a bad signature was accepted")
	}
	other, _ := signWith(t, data)
	withKey(t, other)
	if _, err := parsePublicSubs(data, sig); err == nil {
		t.Fatal("a signature by another key was accepted")
	}
	withKey(t, "")
	if _, err := parsePublicSubs(data, sig); err == nil {
		t.Fatal("accepted without a key in the build")
	}
}

func TestPublicSubsListChecks(t *testing.T) {
	for _, bad := range []string{
		`{"version":0,"subs":[{"id":"a","name":"A","url":"https://e.com/x"}]}`,
		`{"version":1,"subs":[]}`,
		`{"version":1,"subs":[{"id":"a","name":"A","url":"http://e.com/x"}]}`,
		`{"version":1,"subs":[{"id":"A!","name":"A","url":"https://e.com/x"}]}`,
		`{"version":1,"subs":[{"id":"a","name":"A","url":"https://e.com/x"},{"id":"a","name":"B","url":"https://e.com/y"}]}`,
		`{"version":1,"subs":[{"id":"a","name":"","url":"https://e.com/x"}]}`,
		`{"version":1,"subs":[{"id":"a","name":"A","url":"https://u:p@e.com/x"}]}`,
	} {
		pub, sig := signWith(t, []byte(bad))
		withKey(t, pub)
		if _, err := parsePublicSubs([]byte(bad), sig); err == nil {
			t.Fatalf("accepted %s", bad)
		}
	}
}

func TestPublicSubsEndpoint(t *testing.T) {
	data := []byte(goodList)
	pub, sig := signWith(t, data)
	withKey(t, pub)
	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/public-subs.json":
			_, _ = w.Write(data)
		case "/public-subs.json.sig":
			_, _ = w.Write(sig)
		default:
			http.NotFound(w, r)
		}
	}))
	defer srv.Close()
	oldURL, oldSig, oldDial := publicSubsFetchURL, publicSubsFetchSigURL, publicSubsDial
	t.Cleanup(func() { publicSubsFetchURL, publicSubsFetchSigURL, publicSubsDial = oldURL, oldSig, oldDial })
	publicSubsFetchURL = srv.URL + "/public-subs.json"
	publicSubsFetchSigURL = srv.URL + "/public-subs.json.sig"
	publicSubsDial = func(ctx context.Context, addr string) (net.Conn, error) {
		var d net.Dialer
		return d.DialContext(ctx, "tcp", addr)
	}
	// The test server's certificate is not trusted by the default
	// transport: the fetch must fail closed, never skip verification.
	rec := httptest.NewRecorder()
	handlePublicSubs(rec, httptest.NewRequest("GET", "/api/mobile/public-subs", nil))
	var out map[string]any
	_ = json.Unmarshal(rec.Body.Bytes(), &out)
	if out["ok"] != false {
		t.Fatalf("untrusted TLS accepted: %s", rec.Body)
	}
	// With the server's certificate trusted, the signed list comes back.
	l, err := fetchPublicSubsWith(context.Background(), srv.Client().Transport.(*http.Transport))
	if err != nil {
		t.Fatal(err)
	}
	if l.Version != 3 {
		t.Fatalf("%+v", l)
	}
	// A wrong signature on the server: refused.
	sig = []byte(base64.StdEncoding.EncodeToString(make([]byte, 64)))
	if _, err := fetchPublicSubsWith(context.Background(), srv.Client().Transport.(*http.Transport)); err == nil {
		t.Fatal("a wrong signature from the server was accepted")
	}
}

// The list in the repository is well formed (its signature is made at
// release time with the update key, outside the repository).
func TestRepoPublicSubsList(t *testing.T) {
	b, err := os.ReadFile("../../public-subs.json")
	if err != nil {
		t.Fatal(err)
	}
	l, err := checkPublicSubs(b)
	if err != nil {
		t.Fatal(err)
	}
	if len(l.Subs) < 3 {
		t.Fatalf("%d entries", len(l.Subs))
	}
}
