package socks

import (
	"bytes"
	"context"
	"net"
	"testing"
	"time"
)

func udpEcho(t *testing.T) *net.UDPConn {
	pc, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	go func() {
		b := make([]byte, 2048)
		for {
			n, a, err := pc.ReadFromUDP(b)
			if err != nil {
				return
			}
			_, _ = pc.WriteToUDP(append([]byte("echo:"), b[:n]...), a)
		}
	}()
	return pc
}

func TestUDPAssociate(t *testing.T) {
	echo := udpEcho(t)
	defer echo.Close()
	var asked string
	s, err := ServeUDP(func(ctx context.Context, target string) (net.Conn, error) {
		return nil, net.ErrClosed
	}, func(ctx context.Context, target string) (net.Conn, error) {
		asked = target
		var d net.Dialer
		return d.DialContext(ctx, "udp", echo.LocalAddr().String())
	})
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if _, _, err := Associate(ctx, s.Addr(), "", ""); err == nil {
		t.Fatal("UDP ASSOCIATE without a login was let in")
	}
	ctl, relay, err := Associate(ctx, s.Addr(), s.User, s.Pass)
	if err != nil {
		t.Fatal(err)
	}
	defer ctl.Close()
	if !relay.Addr().IsLoopback() {
		t.Fatalf("relay on %v", relay)
	}
	uc, err := net.DialUDP("udp4", nil, net.UDPAddrFromAddrPort(relay))
	if err != nil {
		t.Fatal(err)
	}
	defer uc.Close()
	head, _ := UDPHeader("dns.example:53")
	if _, err := uc.Write(append(head, []byte("hi")...)); err != nil {
		t.Fatal(err)
	}
	_ = uc.SetReadDeadline(time.Now().Add(3 * time.Second))
	b := make([]byte, 2048)
	n, err := uc.Read(b)
	if err != nil {
		t.Fatal(err)
	}
	target, data, err := ParseUDP(b[:n])
	if err != nil {
		t.Fatal(err)
	}
	if target != "dns.example:53" || !bytes.Equal(data, []byte("echo:hi")) || asked != "dns.example:53" {
		t.Fatalf("got %q %q (asked %q)", target, data, asked)
	}
	// Another socket (another source port) is ignored.
	other, _ := net.DialUDP("udp4", nil, net.UDPAddrFromAddrPort(relay))
	defer other.Close()
	_, _ = other.Write(append(head, []byte("x")...))
	_ = other.SetReadDeadline(time.Now().Add(500 * time.Millisecond))
	if _, err := other.Read(b); err == nil {
		t.Fatal("a datagram from another port was relayed")
	}
	// Closing the control connection ends the association.
	ctl.Close()
	time.Sleep(200 * time.Millisecond)
	_, _ = uc.Write(append(head, []byte("late")...))
	_ = uc.SetReadDeadline(time.Now().Add(500 * time.Millisecond))
	if _, err := uc.Read(b); err == nil {
		t.Fatal("relay still open after the control connection closed")
	}
}

func TestUDPAssociateRefusedWithoutUDP(t *testing.T) {
	s, err := Serve(func(ctx context.Context, target string) (net.Conn, error) { return nil, net.ErrClosed })
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	if s.UDP() {
		t.Fatal("UDP() on a TCP-only server")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if _, _, err := Associate(ctx, s.Addr(), s.User, s.Pass); err == nil {
		t.Fatal("UDP ASSOCIATE accepted by a TCP-only server")
	}
}

func TestUDPHeaderRoundTrip(t *testing.T) {
	for _, tg := range []string{"1.2.3.4:443", "[2001:db8::1]:8443", "example.com:53"} {
		h, err := UDPHeader(tg)
		if err != nil {
			t.Fatal(err)
		}
		got, data, err := ParseUDP(append(h, 'z'))
		if err != nil || got != tg || string(data) != "z" {
			t.Fatalf("%s: %q %q %v", tg, got, data, err)
		}
	}
	if _, _, err := ParseUDP([]byte{0, 0, 1, 1, 1, 2, 3, 4, 0, 53}); err == nil {
		t.Fatal("fragment accepted")
	}
}
