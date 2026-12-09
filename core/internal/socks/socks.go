// Package socks is a small SOCKS5 client (CONNECT, optional login) for the
// local proxies of the helper programs and the far ends of tunnels.
package socks

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"strconv"
	"time"
)

// Handshake asks the SOCKS5 server on c to connect to target (host:port).
func Handshake(c net.Conn, target, user, pass string) error {
	host, portText, err := net.SplitHostPort(target)
	if err != nil {
		return err
	}
	port, err := strconv.Atoi(portText)
	if err != nil || port <= 0 || port > 65535 {
		return fmt.Errorf("bad port in %q", target)
	}
	if err := greet(c, user, pass); err != nil {
		return err
	}
	req := []byte{5, 1, 0}
	if ip, err := netip.ParseAddr(host); err == nil {
		if ip.Is4() || ip.Is4In6() {
			a := ip.Unmap().As4()
			req = append(append(req, 1), a[:]...)
		} else {
			a := ip.As16()
			req = append(append(req, 4), a[:]...)
		}
	} else {
		if len(host) > 255 {
			return errors.New("socks: name too long")
		}
		req = append(append(req, 3, byte(len(host))), host...)
	}
	req = append(req, byte(port>>8), byte(port))
	if _, err := c.Write(req); err != nil {
		return err
	}
	var h [4]byte
	if _, err := io.ReadFull(c, h[:]); err != nil {
		return err
	}
	if h[1] != 0 {
		return fmt.Errorf("socks: connect to %s refused (code %d)", target, h[1])
	}
	var skip int
	switch h[3] {
	case 1:
		skip = 4
	case 4:
		skip = 16
	case 3:
		var n [1]byte
		if _, err := io.ReadFull(c, n[:]); err != nil {
			return err
		}
		skip = int(n[0])
	default:
		return errors.New("socks: bad reply")
	}
	_, err = io.ReadFull(c, make([]byte, skip+2))
	return err
}

// Dial connects to target through the SOCKS5 proxy at proxy.
func Dial(ctx context.Context, proxy, target string) (net.Conn, error) {
	return DialAuth(ctx, proxy, target, "", "")
}

// DialAuth connects to target through the SOCKS5 proxy at proxy, with a
// login when user is set.
func DialAuth(ctx context.Context, proxy, target, user, pass string) (net.Conn, error) {
	d := net.Dialer{Timeout: 10 * time.Second}
	c, err := d.DialContext(ctx, "tcp", proxy)
	if err != nil {
		return nil, err
	}
	if dl, ok := ctx.Deadline(); ok {
		_ = c.SetDeadline(dl)
	} else {
		_ = c.SetDeadline(time.Now().Add(30 * time.Second))
	}
	if err := Handshake(c, target, user, pass); err != nil {
		_ = c.Close()
		return nil, err
	}
	_ = c.SetDeadline(time.Time{})
	return c, nil
}

// greet sends the greeting and, when user is set, the login.
func greet(c net.Conn, user, pass string) error {
	var rep [2]byte
	method := byte(0)
	if user != "" {
		method = 2
	}
	if _, err := c.Write([]byte{5, 1, method}); err != nil {
		return err
	}
	if _, err := io.ReadFull(c, rep[:]); err != nil {
		return err
	}
	if rep[0] != 5 || rep[1] != method {
		return errors.New("socks: the proxy refused the login method")
	}
	if method == 2 {
		if len(user) > 255 || len(pass) > 255 {
			return errors.New("socks: login too long")
		}
		b := append([]byte{1, byte(len(user))}, user...)
		b = append(append(b, byte(len(pass))), pass...)
		if _, err := c.Write(b); err != nil {
			return err
		}
		if _, err := io.ReadFull(c, rep[:]); err != nil {
			return err
		}
		if rep[1] != 0 {
			return errors.New("socks: login refused")
		}
	}
	return nil
}
