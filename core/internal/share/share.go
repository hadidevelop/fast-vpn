// Package share lets other devices use the phone's VPN: one port speaks
// both HTTP proxy and SOCKS5 (told apart by the first byte), it listens
// only on the addresses the app gives (its Wi-Fi and hotspot interfaces),
// and an optional username and password protect it. A client address that
// fails the password five times is refused from then on, until sharing is
// turned off.
package share

import (
	"bufio"
	"context"
	"crypto/subtle"
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/logx"
)

// testLoopback lets tests listen on loopback.
var testLoopback = false

// Dialer opens a connection to target (host:port) for client.
type Dialer func(ctx context.Context, target, client string) (net.Conn, error)

// Config is what the app sets.
type Config struct {
	// Addresses are the local addresses to listen on: the phone's Wi-Fi
	// and hotspot interface addresses, never every interface.
	Addresses []string `json:"addresses"`
	Port      int      `json:"port"`
	Username  string   `json:"username,omitempty"`
	Password  string   `json:"password,omitempty"`
}

// MaxFailures is how many failed logins block a client address.
const MaxFailures = 5

const (
	handshakeTimeout = 15 * time.Second
	dialTimeout      = 30 * time.Second
	maxClients       = 512
)

// Server is a running share.
type Server struct {
	cfg  Config
	dial Dialer
	lns  []net.Listener
	wg   sync.WaitGroup

	mu       sync.Mutex
	failures map[netip.Addr]int
	blocked  map[netip.Addr]bool
	clients  map[netip.Addr]time.Time
	slots    chan struct{}
}

// Start listens on each address of cfg.
func Start(cfg Config, dial Dialer) (*Server, error) {
	if cfg.Port <= 0 || cfg.Port > 65535 {
		return nil, errors.New("share: the port must be 1-65535")
	}
	if (cfg.Username == "") != (cfg.Password == "") {
		return nil, errors.New("share: give both a username and a password, or neither")
	}
	s := &Server{
		cfg:      cfg,
		dial:     dial,
		failures: map[netip.Addr]int{},
		blocked:  map[netip.Addr]bool{},
		clients:  map[netip.Addr]time.Time{},
		slots:    make(chan struct{}, maxClients),
	}
	var lastErr error
	for _, a := range cfg.Addresses {
		ip, err := netip.ParseAddr(a)
		if err != nil || ip.IsUnspecified() || ip.IsMulticast() || ip.IsLoopback() && !testLoopback {
			continue
		}
		ln, err := net.Listen("tcp", net.JoinHostPort(ip.String(), strconv.Itoa(cfg.Port)))
		if err != nil {
			// An interface may have gone between the app reading its
			// addresses and this (the hotspot turned off, Wi-Fi left):
			// the others are still served.
			lastErr = err
			logx.Warn("sharing: cannot listen addr=%s err=%s", ip, logx.Err(err))
			continue
		}
		s.lns = append(s.lns, ln)
	}
	if len(s.lns) == 0 {
		if lastErr != nil {
			return nil, fmt.Errorf("share: %w", lastErr)
		}
		return nil, errors.New("share: no Wi-Fi or hotspot address to listen on")
	}
	for _, ln := range s.lns {
		s.wg.Add(1)
		go s.serve(ln)
		logx.Info("sharing listen=%s login=%t", ln.Addr(), cfg.Username != "")
	}
	return s, nil
}

// Listening lists the addresses served.
func (s *Server) Listening() []string {
	out := make([]string, 0, len(s.lns))
	for _, ln := range s.lns {
		out = append(out, ln.Addr().String())
	}
	return out
}

// Clients is how many devices used the share in the last five minutes.
func (s *Server) Clients() int {
	s.mu.Lock()
	defer s.mu.Unlock()
	n := 0
	for _, t := range s.clients {
		if time.Since(t) < 5*time.Minute {
			n++
		}
	}
	return n
}

// Blocked lists the client addresses refused after failed logins.
func (s *Server) Blocked() []string {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := make([]string, 0, len(s.blocked))
	for a := range s.blocked {
		out = append(out, a.String())
	}
	return out
}

// Close stops listening and waits for the listeners.
func (s *Server) Close() {
	for _, ln := range s.lns {
		_ = ln.Close()
	}
	s.wg.Wait()
}

func (s *Server) serve(ln net.Listener) {
	defer s.wg.Done()
	for {
		c, err := ln.Accept()
		if err != nil {
			if errors.Is(err, net.ErrClosed) {
				return
			}
			time.Sleep(50 * time.Millisecond)
			continue
		}
		ip := remoteIP(c)
		if s.isBlocked(ip) {
			_ = c.Close()
			continue
		}
		select {
		case s.slots <- struct{}{}:
		default:
			_ = c.Close()
			continue
		}
		go func() {
			defer func() { <-s.slots }()
			s.handle(c, ip)
		}()
	}
}

func remoteIP(c net.Conn) netip.Addr {
	if a, ok := c.RemoteAddr().(*net.TCPAddr); ok {
		ip, _ := netip.AddrFromSlice(a.IP)
		return ip.Unmap()
	}
	return netip.Addr{}
}

func (s *Server) isBlocked(ip netip.Addr) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.blocked[ip]
}

// failed counts a failed login and reports whether the client is now
// blocked.
func (s *Server) failed(ip netip.Addr) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.failures[ip]++
	if s.failures[ip] >= MaxFailures && !s.blocked[ip] {
		s.blocked[ip] = true
		logx.Warn("sharing: a device was blocked after %d failed logins client=%s", MaxFailures, ip)
	}
	return s.blocked[ip]
}

func (s *Server) succeeded(ip netip.Addr) {
	s.mu.Lock()
	defer s.mu.Unlock()
	delete(s.failures, ip)
	s.clients[ip] = time.Now()
}

func (s *Server) checkLogin(user, pass string) bool {
	if s.cfg.Username == "" {
		return true
	}
	u := subtle.ConstantTimeCompare([]byte(user), []byte(s.cfg.Username))
	p := subtle.ConstantTimeCompare([]byte(pass), []byte(s.cfg.Password))
	return u&p == 1
}

type bufConn struct {
	net.Conn
	r *bufio.Reader
}

func (c *bufConn) Read(p []byte) (int, error) { return c.r.Read(p) }

func (s *Server) handle(c net.Conn, ip netip.Addr) {
	defer c.Close()
	_ = c.SetDeadline(time.Now().Add(handshakeTimeout))
	r := bufio.NewReader(c)
	first, err := r.Peek(1)
	if err != nil {
		return
	}
	bc := &bufConn{Conn: c, r: r}
	if first[0] == 5 {
		s.socks(bc, ip)
	} else {
		s.http(bc, ip)
	}
}

func (s *Server) open(target string, ip netip.Addr) (net.Conn, error) {
	ctx, cancel := context.WithTimeout(context.Background(), dialTimeout)
	defer cancel()
	return s.dial(ctx, target, ip.String())
}

func relay(a, b net.Conn) {
	done := make(chan struct{}, 2)
	cp := func(dst, src net.Conn) {
		_, _ = io.Copy(dst, src)
		if cw, ok := dst.(interface{ CloseWrite() error }); ok {
			_ = cw.CloseWrite()
		} else {
			_ = dst.Close()
		}
		done <- struct{}{}
	}
	go cp(a, b)
	go cp(b, a)
	<-done
	<-done
}

// socks serves SOCKS5 CONNECT (RFC 1928) with an optional login (RFC 1929).
func (s *Server) socks(c *bufConn, ip netip.Addr) {
	hdr := make([]byte, 2)
	if _, err := io.ReadFull(c, hdr); err != nil {
		return
	}
	methods := make([]byte, hdr[1])
	if _, err := io.ReadFull(c, methods); err != nil {
		return
	}
	want := byte(0x00)
	if s.cfg.Username != "" {
		want = 0x02
	}
	found := false
	for _, m := range methods {
		if m == want {
			found = true
		}
	}
	if !found {
		_, _ = c.Write([]byte{5, 0xff})
		if want == 0x02 {
			s.failed(ip)
		}
		return
	}
	_, _ = c.Write([]byte{5, want})
	if want == 0x02 {
		v := make([]byte, 2)
		if _, err := io.ReadFull(c, v); err != nil {
			return
		}
		user := make([]byte, v[1])
		if _, err := io.ReadFull(c, user); err != nil {
			return
		}
		pl := make([]byte, 1)
		if _, err := io.ReadFull(c, pl); err != nil {
			return
		}
		pass := make([]byte, pl[0])
		if _, err := io.ReadFull(c, pass); err != nil {
			return
		}
		if !s.checkLogin(string(user), string(pass)) {
			s.failed(ip)
			_, _ = c.Write([]byte{1, 1})
			return
		}
		_, _ = c.Write([]byte{1, 0})
	}
	req := make([]byte, 4)
	if _, err := io.ReadFull(c, req); err != nil {
		return
	}
	if req[1] != 1 {
		_, _ = c.Write([]byte{5, 7, 0, 1, 0, 0, 0, 0, 0, 0})
		return
	}
	var host string
	switch req[3] {
	case 1:
		b := make([]byte, 4)
		if _, err := io.ReadFull(c, b); err != nil {
			return
		}
		host = netip.AddrFrom4([4]byte(b)).String()
	case 4:
		b := make([]byte, 16)
		if _, err := io.ReadFull(c, b); err != nil {
			return
		}
		host = netip.AddrFrom16([16]byte(b)).String()
	case 3:
		l := make([]byte, 1)
		if _, err := io.ReadFull(c, l); err != nil {
			return
		}
		b := make([]byte, l[0])
		if _, err := io.ReadFull(c, b); err != nil {
			return
		}
		host = string(b)
	default:
		_, _ = c.Write([]byte{5, 8, 0, 1, 0, 0, 0, 0, 0, 0})
		return
	}
	pb := make([]byte, 2)
	if _, err := io.ReadFull(c, pb); err != nil {
		return
	}
	s.succeeded(ip)
	target := net.JoinHostPort(host, strconv.Itoa(int(pb[0])<<8|int(pb[1])))
	up, err := s.open(target, ip)
	if err != nil {
		_, _ = c.Write([]byte{5, 5, 0, 1, 0, 0, 0, 0, 0, 0})
		return
	}
	defer up.Close()
	if _, err := c.Write([]byte{5, 0, 0, 1, 0, 0, 0, 0, 0, 0}); err != nil {
		return
	}
	_ = c.SetDeadline(time.Time{})
	relay(c, up)
}

// http serves CONNECT and plain http:// requests.
func (s *Server) http(c *bufConn, ip netip.Addr) {
	req, err := http.ReadRequest(c.r)
	if err != nil {
		return
	}
	if s.cfg.Username != "" {
		user, pass, ok := proxyAuth(req.Header.Get("Proxy-Authorization"))
		if !ok || !s.checkLogin(user, pass) {
			blocked := false
			if ok {
				blocked = s.failed(ip)
			}
			if blocked {
				_, _ = io.WriteString(c, "HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n")
				return
			}
			_, _ = io.WriteString(c, "HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"proxy\"\r\nConnection: close\r\n\r\n")
			return
		}
	}
	s.succeeded(ip)
	if req.Method == http.MethodConnect {
		up, err := s.open(req.Host, ip)
		if err != nil {
			_, _ = io.WriteString(c, "HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n")
			return
		}
		defer up.Close()
		if _, err := io.WriteString(c, "HTTP/1.1 200 Connection established\r\n\r\n"); err != nil {
			return
		}
		_ = c.SetDeadline(time.Time{})
		relay(c, up)
		return
	}
	if req.URL == nil || !strings.EqualFold(req.URL.Scheme, "http") || req.URL.Host == "" {
		_, _ = io.WriteString(c, "HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n")
		return
	}
	host := req.URL.Host
	if req.URL.Port() == "" {
		host = net.JoinHostPort(req.URL.Hostname(), "80")
	}
	up, err := s.open(host, ip)
	if err != nil {
		_, _ = io.WriteString(c, "HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n")
		return
	}
	defer up.Close()
	_ = c.SetDeadline(time.Time{})
	req.Header.Del("Proxy-Authorization")
	req.Header.Del("Proxy-Connection")
	req.RequestURI = ""
	req.Close = true
	if err := req.Write(up); err != nil {
		return
	}
	resp, err := http.ReadResponse(bufio.NewReader(up), req)
	if err != nil {
		return
	}
	defer resp.Body.Close()
	resp.Close = true
	_ = resp.Write(c)
}

func proxyAuth(h string) (user, pass string, ok bool) {
	b64, found := strings.CutPrefix(h, "Basic ")
	if !found {
		return "", "", false
	}
	raw, err := base64.StdEncoding.DecodeString(strings.TrimSpace(b64))
	if err != nil {
		return "", "", false
	}
	user, pass, ok = strings.Cut(string(raw), ":")
	return
}
