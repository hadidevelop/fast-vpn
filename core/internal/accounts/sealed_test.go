package accounts

import (
	"bytes"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/fxa"
	"github.com/armanlife/arman-vpn-client/core/internal/vault"
)

func TestStoreSealsWithVaultKey(t *testing.T) {
	dir := t.TempDir()
	s, err := OpenStore(dir)
	if err != nil {
		t.Fatal(err)
	}
	acc, _, err := s.Add("someone@example.com", &fxa.SavedTokens{RefreshToken: "secret-refresh"}, time.Now())
	if err != nil {
		t.Fatal(err)
	}
	if err := vault.SetKey(bytes.Repeat([]byte{1}, 32)); err != nil {
		t.Fatal(err)
	}
	defer vault.SetKey(nil)
	if err := s.SealAll(); err != nil {
		t.Fatal(err)
	}
	matches, _ := filepath.Glob(filepath.Join(dir, "*", acc.ID, "*"))
	if len(matches) == 0 {
		matches, _ = filepath.Glob(filepath.Join(dir, acc.ID, "*"))
	}
	if len(matches) == 0 {
		t.Fatal("no account files found")
	}
	for _, m := range matches {
		raw, _ := os.ReadFile(m)
		if bytes.Contains(raw, []byte("secret-refresh")) || bytes.Contains(raw, []byte("someone@example.com")) {
			t.Fatalf("%s is not sealed", m)
		}
	}
	creds, err := s.Credentials(acc.ID)
	if err != nil || creds.RefreshToken != "secret-refresh" {
		t.Fatalf("credentials after sealing: %v", err)
	}
}
