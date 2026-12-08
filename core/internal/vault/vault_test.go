package vault

import (
	"bytes"
	"testing"
)

func TestSealOpen(t *testing.T) {
	defer SetKey(nil)
	plain := []byte(`{"refresh_token":"x"}`)
	if out, _ := Seal(plain); !bytes.Equal(out, plain) {
		t.Fatal("sealed without a key")
	}
	key, err := DeviceKey(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	if err := SetKey(key); err != nil {
		t.Fatal(err)
	}
	sealed, err := Seal(plain)
	if err != nil || !IsSealed(sealed) || bytes.Contains(sealed, []byte("refresh_token")) {
		t.Fatalf("not sealed: %v", err)
	}
	back, err := Open(sealed)
	if err != nil || !bytes.Equal(back, plain) {
		t.Fatalf("open: %v", err)
	}
	if back, _ := Open(plain); !bytes.Equal(back, plain) {
		t.Fatal("plain data changed")
	}
	sealed[len(sealed)-1] ^= 1
	if _, err := Open(sealed); err == nil {
		t.Fatal("tampered data opened")
	}
	other := bytes.Repeat([]byte{7}, 32)
	_ = SetKey(other)
	good, _ := Seal(plain)
	_ = SetKey(key)
	if _, err := Open(good); err == nil {
		t.Fatal("opened with the wrong key")
	}
}
