package socks

import (
	"context"
	"io"
	"net"
	"testing"
	"time"
)

func TestServerLogin(t *testing.T) {
	echo, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer echo.Close()
	go func() {
		for {
			c, err := echo.Accept()
			if err != nil {
				return
			}
			go func() { defer c.Close(); _, _ = io.Copy(c, c) }()
		}
	}()
	var asked string
	s, err := Serve(func(ctx context.Context, target string) (net.Conn, error) {
		asked = target
		return (&net.Dialer{}).DialContext(ctx, "tcp", echo.Addr().String())
	})
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	// No login: refused.
	if c, err := Dial(ctx, s.Addr(), "example.com:80"); err == nil {
		c.Close()
		t.Fatal("a connection without login was let in")
	}
	// A wrong login: refused.
	if c, err := DialAuth(ctx, s.Addr(), "example.com:80", s.User, "wrong"); err == nil {
		c.Close()
		t.Fatal("a wrong login was let in")
	}
	c, err := DialAuth(ctx, s.Addr(), "example.com:80", s.User, s.Pass)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	if asked != "example.com:80" {
		t.Fatalf("target %q", asked)
	}
	if _, err := c.Write([]byte("ping")); err != nil {
		t.Fatal(err)
	}
	b := make([]byte, 4)
	if _, err := io.ReadFull(c, b); err != nil || string(b) != "ping" {
		t.Fatalf("echo %q %v", b, err)
	}
}
