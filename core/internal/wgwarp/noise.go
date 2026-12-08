package wgwarp

import (
	"crypto/hmac"
	"crypto/rand"
	"encoding/binary"
	"errors"
	"hash"
	"time"

	"golang.org/x/crypto/blake2s"
	"golang.org/x/crypto/chacha20poly1305"
	"golang.org/x/crypto/curve25519"
)

// A WireGuard handshake initiation (Noise IKpsk2), built here only to time
// how fast a WARP endpoint answers it: the real ping of an endpoint is the
// time from this message to the endpoint's handshake response. The tunnel
// itself is wireguard-go's.

const (
	construction = "Noise_IKpsk2_25519_ChaChaPoly_BLAKE2s"
	identifier   = "WireGuard v1 zx2c4 Jason@zx2c4.com"
	labelMAC1    = "mac1----"

	initiationSize = 148
	responseSize   = 92
)

func mixHash(h *[32]byte, data []byte) {
	d, _ := blake2s.New256(nil)
	d.Write(h[:])
	d.Write(data)
	d.Sum(h[:0])
}

func newBlake() func() hash.Hash {
	return func() hash.Hash { d, _ := blake2s.New256(nil); return d }
}

func hmacSum(key, input []byte) [32]byte {
	m := hmac.New(newBlake(), key)
	m.Write(input)
	var out [32]byte
	m.Sum(out[:0])
	return out
}

// kdf2 is WireGuard's KDF with two outputs.
func kdf2(key, input []byte) (t1, t2 [32]byte) {
	t0 := hmacSum(key, input)
	t1 = hmacSum(t0[:], []byte{1})
	t2 = hmacSum(t0[:], append(t1[:], 2))
	return
}

func kdf1(key, input []byte) [32]byte {
	t0 := hmacSum(key, input)
	return hmacSum(t0[:], []byte{1})
}

func tai64n(t time.Time) []byte {
	b := make([]byte, 12)
	binary.BigEndian.PutUint64(b, uint64(0x400000000000000a)+uint64(t.Unix()))
	binary.BigEndian.PutUint32(b[8:], uint32(t.Nanosecond()))
	return b
}

// initiation builds a handshake initiation from our static private key to
// the peer's public key, with the reserved bytes WARP gives each device.
// It returns the message and the sender index it carries.
func initiation(private, peer [32]byte, reserved [3]byte) ([]byte, uint32, error) {
	var ephemeral [32]byte
	if _, err := rand.Read(ephemeral[:]); err != nil {
		return nil, 0, err
	}
	ePub, err := curve25519.X25519(ephemeral[:], curve25519.Basepoint)
	if err != nil {
		return nil, 0, err
	}
	sPub, err := curve25519.X25519(private[:], curve25519.Basepoint)
	if err != nil {
		return nil, 0, err
	}
	var idx [4]byte
	if _, err := rand.Read(idx[:]); err != nil {
		return nil, 0, err
	}
	sender := binary.LittleEndian.Uint32(idx[:])

	chain := blake2s.Sum256([]byte(construction))
	h := chain
	mixHash(&h, []byte(identifier))
	mixHash(&h, peer[:])

	msg := make([]byte, initiationSize)
	msg[0] = 1
	binary.LittleEndian.PutUint32(msg[4:8], sender)
	copy(msg[8:40], ePub)

	chain = kdf1(chain[:], ePub)
	mixHash(&h, ePub)

	ss, err := curve25519.X25519(ephemeral[:], peer[:])
	if err != nil {
		return nil, 0, err
	}
	var key [32]byte
	chain, key = kdf2(chain[:], ss)
	aead, _ := chacha20poly1305.New(key[:])
	nonce := make([]byte, chacha20poly1305.NonceSize)
	static := aead.Seal(nil, nonce, sPub, h[:])
	copy(msg[40:88], static)
	mixHash(&h, static)

	ss, err = curve25519.X25519(private[:], peer[:])
	if err != nil {
		return nil, 0, err
	}
	chain, key = kdf2(chain[:], ss)
	aead, _ = chacha20poly1305.New(key[:])
	stamp := aead.Seal(nil, nonce, tai64n(time.Now()), h[:])
	copy(msg[88:116], stamp)

	macKey := blake2s.Sum256(append([]byte(labelMAC1), peer[:]...))
	mac, err := blake2s.New128(macKey[:])
	if err != nil {
		return nil, 0, err
	}
	mac.Write(msg[:116])
	copy(msg[116:132], mac.Sum(nil))
	// WARP reads the reserved bytes off the wire; the MACs cover zeros, as
	// with its own clients, which set them on the way out.
	copy(msg[1:4], reserved[:])
	return msg, sender, nil
}

var errNotResponse = errors.New("not a handshake response")

// isResponse reports whether b answers the initiation with sender index
// sender (reserved bytes are ignored).
func isResponse(b []byte, sender uint32) error {
	if len(b) != responseSize || b[0] != 2 {
		return errNotResponse
	}
	if binary.LittleEndian.Uint32(b[8:12]) != sender {
		return errNotResponse
	}
	return nil
}
