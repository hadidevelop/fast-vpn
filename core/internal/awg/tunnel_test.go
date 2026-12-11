//go:build with_gvisor

package awg

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"io"
	"net/netip"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/amnezia-vpn/amneziawg-go/conn"
	"github.com/amnezia-vpn/amneziawg-go/device"
	"github.com/sagernet/gvisor/pkg/tcpip/adapters/gonet"
	"golang.org/x/crypto/curve25519"
)

func keyPair(t *testing.T) (priv, pub [32]byte) {
	if _, err := rand.Read(priv[:]); err != nil {
		t.Fatal(err)
	}
	priv[0] &= 248
	priv[31] = (priv[31] & 127) | 64
	p, err := curve25519.X25519(priv[:], curve25519.Basepoint)
	if err != nil {
		t.Fatal(err)
	}
	copy(pub[:], p)
	return
}

// A server device in process, then the client from a .conf: the handshake
// with junk, padding and headers, and a TCP echo through the tunnel.
func TestTunnelEcho(t *testing.T) {
	sPriv, sPub := keyPair(t)
	cPriv, cPub := keyPair(t)
	obf := "jc=3\njmin=20\njmax=60\ns1=17\ns2=31\nh1=11111111\nh2=22222222\nh3=33333333\nh4=44444444\n"

	stun, err := newNetTun([]netip.Addr{netip.MustParseAddr("10.66.0.1")}, 1280, true)
	if err != nil {
		t.Fatal(err)
	}
	sdev := device.NewDevice(stun, conn.NewDefaultBind(), device.NewLogger(device.LogLevelSilent, ""))
	defer sdev.Close()
	if err := sdev.IpcSet("private_key=" + hex.EncodeToString(sPriv[:]) + "\nlisten_port=0\n" + obf +
		"public_key=" + hex.EncodeToString(cPub[:]) + "\nallowed_ip=10.66.0.2/32\n"); err != nil {
		t.Fatal(err)
	}
	if err := sdev.Up(); err != nil {
		t.Fatal(err)
	}
	got, _ := sdev.IpcGet()
	port := ""
	for _, l := range strings.Split(got, "\n") {
		if strings.HasPrefix(l, "listen_port=") {
			port = strings.TrimPrefix(l, "listen_port=")
		}
	}
	fa, proto := fullAddr(netip.MustParseAddrPort("10.66.0.1:7"))
	ln, err := gonet.ListenTCP(stun.stack, fa, proto)
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go func() {
		c, err := ln.Accept()
		if err != nil {
			return
		}
		_, _ = io.Copy(c, c)
		c.Close()
	}()

	conf := "[Interface]\nPrivateKey = " + base64.StdEncoding.EncodeToString(cPriv[:]) +
		"\nAddress = 10.66.0.2/32\nJc = 3\nJmin = 20\nJmax = 60\nS1 = 17\nS2 = 31\nH1 = 11111111\nH2 = 22222222\nH3 = 33333333\nH4 = 44444444\n" +
		"[Peer]\nPublicKey = " + base64.StdEncoding.EncodeToString(sPub[:]) + "\nAllowedIPs = 0.0.0.0/0\nEndpoint = 127.0.0.1:" + port + "\n"
	c, err := Parse(conf)
	if err != nil {
		t.Fatal(err)
	}
	n, _ := strconv.Atoi(port)
	tun, err := Open(c, netip.AddrPortFrom(netip.MustParseAddr("127.0.0.1"), uint16(n)), true)
	if err != nil {
		t.Fatal(err)
	}
	defer tun.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	tc, err := tun.DialTCP(ctx, netip.MustParseAddrPort("10.66.0.1:7"))
	if err != nil {
		t.Fatal(err)
	}
	defer tc.Close()
	_ = tc.SetDeadline(time.Now().Add(10 * time.Second))
	if _, err := tc.Write([]byte("fast")); err != nil {
		t.Fatal(err)
	}
	buf := make([]byte, 4)
	if _, err := io.ReadFull(tc, buf); err != nil || string(buf) != "fast" {
		t.Fatalf("echo %q %v", buf, err)
	}
	if tun.LastHandshake().IsZero() {
		t.Fatal("no handshake")
	}
}
