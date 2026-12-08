package wgwarp

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/binary"
	"net"
	"net/netip"
	"testing"
	"time"

	"golang.org/x/crypto/blake2s"
	"golang.org/x/crypto/chacha20poly1305"
	"golang.org/x/crypto/curve25519"
)

func keyPair(t *testing.T) (priv, pub [32]byte) {
	if _, err := rand.Read(priv[:]); err != nil {
		t.Fatal(err)
	}
	p, err := curve25519.X25519(priv[:], curve25519.Basepoint)
	if err != nil {
		t.Fatal(err)
	}
	copy(pub[:], p)
	return
}

// The responder's side of the first message: it must find our static key
// and a valid mac1, as wireguard-go would.
func TestInitiationIsValidNoise(t *testing.T) {
	ourPriv, ourPub := keyPair(t)
	peerPriv, peerPub := keyPair(t)
	msg, sender, err := initiation(ourPriv, peerPub, [3]byte{1, 2, 3})
	if err != nil {
		t.Fatal(err)
	}
	if len(msg) != initiationSize || msg[0] != 1 || msg[1] != 1 || msg[3] != 3 {
		t.Fatalf("header %x", msg[:4])
	}
	if binary.LittleEndian.Uint32(msg[4:8]) != sender {
		t.Fatal("sender index")
	}
	macKey := blake2s.Sum256(append([]byte(labelMAC1), peerPub[:]...))
	mac, _ := blake2s.New128(macKey[:])
	zeroed := append([]byte(nil), msg[:116]...)
	zeroed[1], zeroed[2], zeroed[3] = 0, 0, 0
	mac.Write(zeroed)
	if string(mac.Sum(nil)) != string(msg[116:132]) {
		t.Fatal("mac1")
	}
	chain := blake2s.Sum256([]byte(construction))
	h := chain
	mixHash(&h, []byte(identifier))
	mixHash(&h, peerPub[:])
	ePub := msg[8:40]
	chain = kdf1(chain[:], ePub)
	mixHash(&h, ePub)
	ss, _ := curve25519.X25519(peerPriv[:], ePub)
	var key [32]byte
	_, key = kdf2(chain[:], ss)
	aead, _ := chacha20poly1305.New(key[:])
	static, err := aead.Open(nil, make([]byte, 12), msg[40:88], h[:])
	if err != nil {
		t.Fatalf("static key does not decrypt: %v", err)
	}
	if string(static) != string(ourPub[:]) {
		t.Fatal("wrong static key")
	}
}

func TestPingAgainstFakeEndpoint(t *testing.T) {
	ourPriv, _ := keyPair(t)
	_, peerPub := keyPair(t)
	pc, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer pc.Close()
	go func() {
		buf := make([]byte, 512)
		for {
			n, from, err := pc.ReadFrom(buf)
			if err != nil {
				return
			}
			if n != initiationSize {
				continue
			}
			resp := make([]byte, responseSize)
			resp[0] = 2
			copy(resp[8:12], buf[4:8])
			_, _ = pc.WriteTo(resp, from)
		}
	}()
	id := &Identity{PrivateKey: base64.StdEncoding.EncodeToString(ourPriv[:]), PeerKey: base64.StdEncoding.EncodeToString(peerPub[:])}
	ep := netip.MustParseAddrPort(pc.LocalAddr().String())
	silent := netip.MustParseAddrPort("127.0.0.1:9")
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	res := Scan(ctx, id, []netip.AddrPort{silent, ep}, 4)
	if res[0].Endpoint != ep.String() || res[0].PingMS <= 0 {
		t.Fatalf("fastest %+v", res[0])
	}
	if res[1].PingMS != -1 {
		t.Fatalf("silent endpoint %+v", res[1])
	}
}

func TestCandidatesAndLicense(t *testing.T) {
	c := Candidates(20, "1.2.3.4:500")
	if len(c) != 20 || c[0].String() != "1.2.3.4:500" || c[1] != defaultEndpoint {
		t.Fatalf("%v", c[:2])
	}
	if !ValidLicense("aB3dE5f7-12345678-abcdefgh") || ValidLicense("short-1-2") {
		t.Fatal("license check")
	}
}
