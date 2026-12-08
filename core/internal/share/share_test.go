package share

import (
	"bufio"
	"context"
	"encoding/base64"
	"io"
	"net"
	"net/http"
	"strings"
	"testing"
	"time"
)

func echoDialer(t *testing.T) Dialer {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { ln.Close() })
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func() { _, _ = io.Copy(c, c); c.Close() }()
		}
	}()
	return func(ctx context.Context, target, client string) (net.Conn, error) {
		var d net.Dialer
		return d.DialContext(ctx, "tcp", ln.Addr().String())
	}
}

func freePort(t *testing.T) int {
	ln, _ := net.Listen("tcp", "127.0.0.2:0")
	p := ln.Addr().(*net.TCPAddr).Port
	ln.Close()
	return p
}

func socksLogin(t *testing.T, addr, user, pass string) (net.Conn, byte) {
	c, err := net.Dial("tcp", addr)
	if err != nil {
		t.Fatal(err)
	}
	_ = c.SetDeadline(time.Now().Add(5 * time.Second))
	c.Write([]byte{5, 1, 2})
	b := make([]byte, 2)
	if _, err := io.ReadFull(c, b); err != nil {
		return c, 0xff
	}
	msg := []byte{1, byte(len(user))}
	msg = append(msg, user...)
	msg = append(msg, byte(len(pass)))
	msg = append(msg, pass...)
	c.Write(msg)
	if _, err := io.ReadFull(c, b); err != nil {
		return c, 0xff
	}
	return c, b[1]
}

func TestMain(m *testing.M) {
	testLoopback = true
	m.Run()
}

func TestRefusesEveryInterface(t *testing.T) {
	if _, err := Start(Config{Addresses: []string{"0.0.0.0", "::"}, Port: 1080}, nil); err == nil {
		t.Fatal("listened on all interfaces")
	}
}

func TestSocksLoginAndBlock(t *testing.T) {
	// 127.0.0.2 stands in for the Wi-Fi address.
	s, err := Start(Config{Addresses: []string{"127.0.0.2", "0.0.0.0"}, Port: freePort(t), Username: "u", Password: "p"}, echoDialer(t))
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	if l := s.Listening(); len(l) != 1 || !strings.HasPrefix(l[0], "127.0.0.2:") {
		t.Fatalf("listening on %v", l)
	}
	addr := s.Listening()[0]
	c, st := socksLogin(t, addr, "u", "p")
	if st != 0 {
		t.Fatal("good login refused")
	}
	c.Write([]byte{5, 1, 0, 3, 11})
	c.Write([]byte("example.com"))
	c.Write([]byte{1, 187})
	rep := make([]byte, 10)
	if _, err := io.ReadFull(c, rep); err != nil || rep[1] != 0 {
		t.Fatalf("connect reply %v %v", rep, err)
	}
	c.Write([]byte("ping"))
	got := make([]byte, 4)
	if _, err := io.ReadFull(c, got); err != nil || string(got) != "ping" {
		t.Fatalf("relay %q", got)
	}
	c.Close()
	for i := 0; i < MaxFailures; i++ {
		c, st := socksLogin(t, addr, "u", "wrong")
		c.Close()
		if st == 0 {
			t.Fatal("bad login accepted")
		}
	}
	if len(s.Blocked()) != 1 {
		t.Fatalf("blocked %v", s.Blocked())
	}
	c, st = socksLogin(t, addr, "u", "p")
	c.Close()
	if st == 0 {
		t.Fatal("blocked client got in")
	}
}

func TestHTTPConnect(t *testing.T) {
	s, err := Start(Config{Addresses: []string{"127.0.0.2"}, Port: freePort(t), Username: "u", Password: "p"}, echoDialer(t))
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	c, err := net.Dial("tcp", s.Listening()[0])
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	auth := base64.StdEncoding.EncodeToString([]byte("u:p"))
	c.Write([]byte("CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\nProxy-Authorization: Basic " + auth + "\r\n\r\n"))
	r := bufio.NewReader(c)
	resp, err := http.ReadResponse(r, nil)
	if err != nil || resp.StatusCode != 200 {
		t.Fatalf("CONNECT %v %v", resp, err)
	}
	c.Write([]byte("hi"))
	b := make([]byte, 2)
	if _, err := io.ReadFull(r, b); err != nil || string(b) != "hi" {
		t.Fatalf("relay %q", b)
	}
}

// An address that cannot be listened on (an interface that went away)
// leaves the others served.
func TestListensWhenOneAddressFails(t *testing.T) {
	// 192.0.2.1 (TEST-NET-1) is on no interface of this machine.
	s, err := Start(Config{Addresses: []string{"192.0.2.1", "127.0.0.2"}, Port: freePort(t)}, echoDialer(t))
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	if l := s.Listening(); len(l) != 1 || !strings.HasPrefix(l[0], "127.0.0.2:") {
		t.Fatalf("listening %v", l)
	}
	if _, err := Start(Config{Addresses: []string{"192.0.2.1"}, Port: freePort(t)}, echoDialer(t)); err == nil {
		t.Fatal("started with no address to listen on")
	}
}

// The dialer gets the target the device asked for, for SOCKS5 with a name
// and for plain HTTP.
func TestTargets(t *testing.T) {
	got := make(chan string, 4)
	echo := echoDialer(t)
	dial := func(ctx context.Context, target, client string) (net.Conn, error) {
		got <- target
		return echo(ctx, target, client)
	}
	s, err := Start(Config{Addresses: []string{"127.0.0.2"}, Port: freePort(t)}, dial)
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	c, err := net.Dial("tcp", s.Listening()[0])
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	_ = c.SetDeadline(time.Now().Add(5 * time.Second))
	c.Write([]byte{5, 1, 0})
	b := make([]byte, 2)
	if _, err := io.ReadFull(c, b); err != nil || b[1] != 0 {
		t.Fatalf("method %v %v", b, err)
	}
	name := "example.org"
	req := append([]byte{5, 1, 0, 3, byte(len(name))}, name...)
	req = append(req, 0x01, 0xbb)
	c.Write(req)
	reply := make([]byte, 10)
	if _, err := io.ReadFull(c, reply); err != nil || reply[1] != 0 {
		t.Fatalf("connect reply %v %v", reply, err)
	}
	if tg := <-got; tg != "example.org:443" {
		t.Fatalf("target %q", tg)
	}
	c.Write([]byte("ok"))
	if _, err := io.ReadFull(c, b); err != nil || string(b) != "ok" {
		t.Fatalf("relay %q %v", b, err)
	}

	h, err := net.Dial("tcp", s.Listening()[0])
	if err != nil {
		t.Fatal(err)
	}
	defer h.Close()
	_ = h.SetDeadline(time.Now().Add(5 * time.Second))
	// The echo server sends the request back, which reads as no response:
	// only the target matters here.
	h.Write([]byte("GET http://example.net/x HTTP/1.1\r\nHost: example.net\r\n\r\n"))
	if tg := <-got; tg != "example.net:80" {
		t.Fatalf("http target %q", tg)
	}
}
