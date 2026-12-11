package socks

import (
	"context"
	"crypto/rand"
	"crypto/subtle"
	"encoding/hex"
	"errors"
	"io"
	"net"
	"net/netip"
	"strconv"
	"sync"
	"time"
)

// DialFunc connects to host:port.
type DialFunc func(ctx context.Context, target string) (net.Conn, error)

// Server is a loopback SOCKS5 proxy (CONNECT only) that asks for a login:
// a helper program (Xray, Psiphon, Tor) reaches the network through it,
// and no other app on the phone may use it.
type Server struct {
	ln   net.Listener
	User string
	Pass string
	dial DialFunc
	wg   sync.WaitGroup
	once sync.Once
	mu   sync.Mutex
	open map[net.Conn]struct{}
}

// RandomLogin is a fresh random user and password.
func RandomLogin() (string, string) {
	b := make([]byte, 24)
	if _, err := rand.Read(b); err != nil {
		panic(err)
	}
	return "u" + hex.EncodeToString(b[:8]), hex.EncodeToString(b[8:])
}

// Serve listens on 127.0.0.1 with a random login and connects each
// request through dial.
func Serve(dial DialFunc) (*Server, error) {
	u, p := RandomLogin()
	return ServeLogin(dial, u, p)
}

// ServeLogin is Serve with a given login.
func ServeLogin(dial DialFunc, u, p string) (*Server, error) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return nil, err
	}
	s := &Server{ln: ln, User: u, Pass: p, dial: dial, open: map[net.Conn]struct{}{}}
	s.wg.Add(1)
	go s.loop()
	return s, nil
}

// Addr is host:port of the listener.
func (s *Server) Addr() string { return s.ln.Addr().String() }

// URL is socks5://user:pass@host:port.
func (s *Server) URL() string { return "socks5://" + s.User + ":" + s.Pass + "@" + s.Addr() }

// Close stops the listener and every connection through it.
func (s *Server) Close() {
	s.once.Do(func() {
		_ = s.ln.Close()
		s.mu.Lock()
		for c := range s.open {
			_ = c.Close()
		}
		s.open = nil
		s.mu.Unlock()
	})
	s.wg.Wait()
}

func (s *Server) track(c net.Conn, on bool) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if on {
		if s.open == nil {
			return false
		}
		s.open[c] = struct{}{}
	} else {
		delete(s.open, c)
	}
	return true
}

func (s *Server) loop() {
	defer s.wg.Done()
	for {
		c, err := s.ln.Accept()
		if err != nil {
			return
		}
		if !s.track(c, true) {
			_ = c.Close()
			return
		}
		s.wg.Add(1)
		go func() {
			defer s.wg.Done()
			defer s.track(c, false)
			s.serve(c)
		}()
	}
}

var errAuth = errors.New("socks: bad login")

// accept reads the greeting, the login and the CONNECT request.
func (s *Server) accept(c net.Conn) (string, error) {
	var h [2]byte
	if _, err := io.ReadFull(c, h[:]); err != nil {
		return "", err
	}
	if h[0] != 5 || h[1] == 0 {
		return "", errors.New("socks: not SOCKS5")
	}
	methods := make([]byte, h[1])
	if _, err := io.ReadFull(c, methods); err != nil {
		return "", err
	}
	ok := false
	for _, m := range methods {
		if m == 2 {
			ok = true
		}
	}
	if !ok {
		_, _ = c.Write([]byte{5, 0xff})
		return "", errAuth
	}
	if _, err := c.Write([]byte{5, 2}); err != nil {
		return "", err
	}
	if _, err := io.ReadFull(c, h[:]); err != nil {
		return "", err
	}
	user := make([]byte, h[1])
	if _, err := io.ReadFull(c, user); err != nil {
		return "", err
	}
	var n [1]byte
	if _, err := io.ReadFull(c, n[:]); err != nil {
		return "", err
	}
	pass := make([]byte, n[0])
	if _, err := io.ReadFull(c, pass); err != nil {
		return "", err
	}
	good := subtle.ConstantTimeCompare(user, []byte(s.User)) & subtle.ConstantTimeCompare(pass, []byte(s.Pass))
	if h[0] != 1 || good != 1 {
		_, _ = c.Write([]byte{1, 1})
		return "", errAuth
	}
	if _, err := c.Write([]byte{1, 0}); err != nil {
		return "", err
	}
	var r [4]byte
	if _, err := io.ReadFull(c, r[:]); err != nil {
		return "", err
	}
	if r[0] != 5 || r[1] != 1 {
		_, _ = c.Write([]byte{5, 7, 0, 1, 0, 0, 0, 0, 0, 0})
		return "", errors.New("socks: only CONNECT")
	}
	var host string
	switch r[3] {
	case 1:
		var a [4]byte
		if _, err := io.ReadFull(c, a[:]); err != nil {
			return "", err
		}
		host = netip.AddrFrom4(a).String()
	case 4:
		var a [16]byte
		if _, err := io.ReadFull(c, a[:]); err != nil {
			return "", err
		}
		host = netip.AddrFrom16(a).String()
	case 3:
		if _, err := io.ReadFull(c, n[:]); err != nil {
			return "", err
		}
		b := make([]byte, n[0])
		if _, err := io.ReadFull(c, b); err != nil {
			return "", err
		}
		host = string(b)
	default:
		return "", errors.New("socks: bad address")
	}
	var pb [2]byte
	if _, err := io.ReadFull(c, pb[:]); err != nil {
		return "", err
	}
	port := int(pb[0])<<8 | int(pb[1])
	if port == 0 || host == "" {
		return "", errors.New("socks: bad target")
	}
	return net.JoinHostPort(host, strconv.Itoa(port)), nil
}

func (s *Server) serve(c net.Conn) {
	defer c.Close()
	_ = c.SetDeadline(time.Now().Add(10 * time.Second))
	target, err := s.accept(c)
	if err != nil {
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	remote, err := s.dial(ctx, target)
	cancel()
	if err != nil {
		_, _ = c.Write([]byte{5, 4, 0, 1, 0, 0, 0, 0, 0, 0})
		return
	}
	defer remote.Close()
	if _, err := c.Write([]byte{5, 0, 0, 1, 0, 0, 0, 0, 0, 0}); err != nil {
		return
	}
	_ = c.SetDeadline(time.Time{})
	if !s.track(remote, true) {
		return
	}
	defer s.track(remote, false)
	done := make(chan struct{}, 2)
	go func() { _, _ = io.Copy(remote, c); closeWrite(remote); done <- struct{}{} }()
	go func() { _, _ = io.Copy(c, remote); closeWrite(c); done <- struct{}{} }()
	<-done
	<-done
}

func closeWrite(c net.Conn) {
	if cw, ok := c.(interface{ CloseWrite() error }); ok {
		_ = cw.CloseWrite()
		return
	}
	_ = c.Close()
}
