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

// UDPDialFunc opens a datagram path to host:port: each Write is one
// datagram to it, each Read one datagram from it.
type UDPDialFunc func(ctx context.Context, target string) (net.Conn, error)

// Server is a loopback SOCKS5 proxy (CONNECT, and UDP ASSOCIATE when it
// has a UDPDialFunc) that asks for a login: a helper program (Xray,
// Psiphon, Tor) reaches the network through it, and no other app on the
// phone may use it.
type Server struct {
	ln   net.Listener
	User string
	Pass string
	dial DialFunc
	udp  UDPDialFunc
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
func Serve(dial DialFunc) (*Server, error) { return ServeUDP(dial, nil) }

// ServeUDP is Serve with UDP ASSOCIATE: datagrams go out through udp. With
// udp nil, UDP ASSOCIATE is refused (command not supported), as for an
// outer hop that carries TCP only (Psiphon, Tor).
func ServeUDP(dial DialFunc, udp UDPDialFunc) (*Server, error) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return nil, err
	}
	u, p := RandomLogin()
	s := &Server{ln: ln, User: u, Pass: p, dial: dial, udp: udp, open: map[net.Conn]struct{}{}}
	s.wg.Add(1)
	go s.loop()
	return s, nil
}

// UDP reports whether the server takes UDP ASSOCIATE.
func (s *Server) UDP() bool { return s.udp != nil }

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

// SOCKS5 commands.
const (
	cmdConnect   = 1
	cmdAssociate = 3
)

// accept reads the greeting, the login and the request, and returns the
// command and its address.
func (s *Server) accept(c net.Conn) (byte, string, error) {
	var h [2]byte
	if _, err := io.ReadFull(c, h[:]); err != nil {
		return 0, "", err
	}
	if h[0] != 5 || h[1] == 0 {
		return 0, "", errors.New("socks: not SOCKS5")
	}
	methods := make([]byte, h[1])
	if _, err := io.ReadFull(c, methods); err != nil {
		return 0, "", err
	}
	ok := false
	for _, m := range methods {
		if m == 2 {
			ok = true
		}
	}
	if !ok {
		_, _ = c.Write([]byte{5, 0xff})
		return 0, "", errAuth
	}
	if _, err := c.Write([]byte{5, 2}); err != nil {
		return 0, "", err
	}
	if _, err := io.ReadFull(c, h[:]); err != nil {
		return 0, "", err
	}
	user := make([]byte, h[1])
	if _, err := io.ReadFull(c, user); err != nil {
		return 0, "", err
	}
	var n [1]byte
	if _, err := io.ReadFull(c, n[:]); err != nil {
		return 0, "", err
	}
	pass := make([]byte, n[0])
	if _, err := io.ReadFull(c, pass); err != nil {
		return 0, "", err
	}
	good := subtle.ConstantTimeCompare(user, []byte(s.User)) & subtle.ConstantTimeCompare(pass, []byte(s.Pass))
	if h[0] != 1 || good != 1 {
		_, _ = c.Write([]byte{1, 1})
		return 0, "", errAuth
	}
	if _, err := c.Write([]byte{1, 0}); err != nil {
		return 0, "", err
	}
	var r [4]byte
	if _, err := io.ReadFull(c, r[:]); err != nil {
		return 0, "", err
	}
	if r[0] != 5 || (r[1] != cmdConnect && r[1] != cmdAssociate) {
		_, _ = c.Write([]byte{5, 7, 0, 1, 0, 0, 0, 0, 0, 0})
		return 0, "", errors.New("socks: only CONNECT and UDP ASSOCIATE")
	}
	var host string
	switch r[3] {
	case 1:
		var a [4]byte
		if _, err := io.ReadFull(c, a[:]); err != nil {
			return 0, "", err
		}
		host = netip.AddrFrom4(a).String()
	case 4:
		var a [16]byte
		if _, err := io.ReadFull(c, a[:]); err != nil {
			return 0, "", err
		}
		host = netip.AddrFrom16(a).String()
	case 3:
		if _, err := io.ReadFull(c, n[:]); err != nil {
			return 0, "", err
		}
		b := make([]byte, n[0])
		if _, err := io.ReadFull(c, b); err != nil {
			return 0, "", err
		}
		host = string(b)
	default:
		return 0, "", errors.New("socks: bad address")
	}
	var pb [2]byte
	if _, err := io.ReadFull(c, pb[:]); err != nil {
		return 0, "", err
	}
	port := int(pb[0])<<8 | int(pb[1])
	// UDP ASSOCIATE may name 0.0.0.0:0 (the client does not know its
	// address yet).
	if r[1] == cmdConnect && (port == 0 || host == "") {
		return 0, "", errors.New("socks: bad target")
	}
	return r[1], net.JoinHostPort(host, strconv.Itoa(port)), nil
}

func (s *Server) serve(c net.Conn) {
	defer c.Close()
	_ = c.SetDeadline(time.Now().Add(10 * time.Second))
	cmd, target, err := s.accept(c)
	if err != nil {
		return
	}
	if cmd == cmdAssociate {
		s.associate(c)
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
