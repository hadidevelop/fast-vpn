//go:build with_gvisor

package wgwarp

import (
	"context"
	"encoding/base64"
	"encoding/hex"
	"io"
	"net/netip"
	"strings"
	"testing"
	"time"

	"github.com/sagernet/gvisor/pkg/tcpip/adapters/gonet"
	"golang.zx2c4.com/wireguard/conn"
	"golang.zx2c4.com/wireguard/device"
)

// A WireGuard peer in process stands in for WARP: the client's handshake
// must be accepted by wireguard-go, and a TCP connection must reach the
// peer's stack. The same peer also answers the handshake ping.
func TestTunnelThroughWireGuardPeer(t *testing.T) {
	clientPriv, clientPub := keyPair(t)
	serverPriv, serverPub := keyPair(t)

	serverAddr := netip.MustParseAddr("10.9.0.1")
	stun, err := newNetTun([]netip.Addr{serverAddr}, MTU, true)
	if err != nil {
		t.Fatal(err)
	}
	reserved := [3]byte{0x11, 0x22, 0x33}
	sdev := device.NewDevice(stun, &reservedBind{Bind: conn.NewDefaultBind(), reserved: reserved}, device.NewLogger(device.LogLevelSilent, ""))
	defer sdev.Close()
	conf := "private_key=" + hex.EncodeToString(serverPriv[:]) + "\nlisten_port=0\n" +
		"public_key=" + hex.EncodeToString(clientPub[:]) + "\nallowed_ip=172.16.0.2/32\n"
	if err := sdev.IpcSet(conf); err != nil {
		t.Fatal(err)
	}
	if err := sdev.Up(); err != nil {
		t.Fatal(err)
	}
	got, _ := sdev.IpcGet()
	port := ""
	for _, l := range strings.Split(got, "\n") {
		if v, ok := strings.CutPrefix(l, "listen_port="); ok {
			port = v
		}
	}
	fa, proto := fullAddr(netip.AddrPortFrom(serverAddr, 80))
	ln, err := gonet.ListenTCP(stun.stack, fa, proto)
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func() { _, _ = io.Copy(c, c); c.Close() }()
		}
	}()

	id := &Identity{
		PrivateKey: base64.StdEncoding.EncodeToString(clientPriv[:]),
		PeerKey:    base64.StdEncoding.EncodeToString(serverPub[:]),
		Address4:   "172.16.0.2",
		ClientID:   base64.StdEncoding.EncodeToString(reserved[:]),
	}
	ep := netip.MustParseAddrPort("127.0.0.1:" + port)
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	tun, err := Open(id, ep, true)
	if err != nil {
		t.Fatal(err)
	}
	defer tun.Close()
	c, err := tun.DialTCP(ctx, netip.AddrPortFrom(serverAddr, 80))
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	if err := tun.WaitUp(ctx); err != nil {
		t.Fatal(err)
	}
	if d, err := Ping(ctx, id, ep); err != nil || d <= 0 {
		t.Fatalf("ping: %v %v", d, err)
	}
	if _, err := c.Write([]byte("warp")); err != nil {
		t.Fatal(err)
	}
	buf := make([]byte, 4)
	_ = c.SetReadDeadline(time.Now().Add(5 * time.Second))
	if _, err := io.ReadFull(c, buf); err != nil || string(buf) != "warp" {
		t.Fatalf("echo %q %v", buf, err)
	}
}
