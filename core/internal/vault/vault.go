// Package vault encrypts the files that hold account data with AES-256-GCM.
// The key comes from the app (a random key the Android Keystore wraps) or,
// when the app gives none, is derived from a random secret kept in the data
// folder. Sealed files start with a magic header; files written before the
// key existed are still read and are sealed the next time they are written.
package vault

import (
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"crypto/hkdf"
	"crypto/rand"
	"crypto/sha256"
	"errors"
	"os"
	"path/filepath"
	"sync"
)

// magic starts every sealed file; the version byte is the last one.
var magic = []byte("FVS1")

const keySize = 32

var (
	mu  sync.RWMutex
	aad = []byte("fastvpn account data")
	gcm cipher.AEAD
)

// ErrSealed is a sealed file read without the key that sealed it.
var ErrSealed = errors.New("vault: the file is encrypted with another key")

// SetKey sets the 32-byte key; nil turns sealing off.
func SetKey(key []byte) error {
	mu.Lock()
	defer mu.Unlock()
	if key == nil {
		gcm = nil
		return nil
	}
	if len(key) != keySize {
		return errors.New("vault: the key must be 32 bytes")
	}
	block, err := aes.NewCipher(key)
	if err != nil {
		return err
	}
	g, err := cipher.NewGCM(block)
	if err != nil {
		return err
	}
	gcm = g
	return nil
}

// Enabled reports whether a key is set.
func Enabled() bool {
	mu.RLock()
	defer mu.RUnlock()
	return gcm != nil
}

// DeviceKey derives a key from a random secret in dir (made on first use),
// for when the app passes none.
func DeviceKey(dir string) ([]byte, error) {
	path := filepath.Join(dir, ".device-secret")
	secret, err := os.ReadFile(path)
	if err != nil || len(secret) != keySize {
		secret = make([]byte, keySize)
		if _, err := rand.Read(secret); err != nil {
			return nil, err
		}
		if err := os.MkdirAll(dir, 0o700); err != nil {
			return nil, err
		}
		if err := os.WriteFile(path, secret, 0o600); err != nil {
			return nil, err
		}
	}
	host, _ := os.Hostname()
	return hkdf.Key(sha256.New, secret, []byte(host), "fastvpn vault", keySize)
}

// IsSealed reports whether data is a sealed file.
func IsSealed(data []byte) bool { return bytes.HasPrefix(data, magic) }

// Seal encrypts data when a key is set and returns it unchanged otherwise.
func Seal(data []byte) ([]byte, error) {
	mu.RLock()
	g := gcm
	mu.RUnlock()
	if g == nil {
		return data, nil
	}
	nonce := make([]byte, g.NonceSize())
	if _, err := rand.Read(nonce); err != nil {
		return nil, err
	}
	out := make([]byte, 0, len(magic)+len(nonce)+len(data)+g.Overhead())
	out = append(out, magic...)
	out = append(out, nonce...)
	return g.Seal(out, nonce, data, aad), nil
}

// Open decrypts a sealed file and returns any other data unchanged.
func Open(data []byte) ([]byte, error) {
	if !IsSealed(data) {
		return data, nil
	}
	mu.RLock()
	g := gcm
	mu.RUnlock()
	if g == nil {
		return nil, ErrSealed
	}
	rest := data[len(magic):]
	if len(rest) < g.NonceSize()+g.Overhead() {
		return nil, ErrSealed
	}
	plain, err := g.Open(nil, rest[:g.NonceSize()], rest[g.NonceSize():], aad)
	if err != nil {
		return nil, ErrSealed
	}
	return plain, nil
}
