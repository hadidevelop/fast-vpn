package socks

import (
	"context"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"net/netip"
	"strconv"
	"sync"
	"time"
)

// UDP ASSOCIATE (RFC 1928 section 7). The relay listens on 127.0.0.1 and
// takes datagrams only from the address the logged-in client's control
// connection comes from, locked to the first source port it sends from.
// Each destination gets its own datagram path through UDPDialFunc. The
// association ends when the control connection closes.

const (
	udpIdle     = 2 * time.Minute
	udpMaxPaths = 256
	udpMaxDgram = 65535
)

// associate serves one UDP ASSOCIATE on the logged-in control connection c.
func (s *Server) associate(c net.Conn) {
	if s.udp == nil {
		_, _ = c.Write([]byte{5, 7, 0, 1, 0, 0, 0, 0, 0, 0})
		return
	}
	pc, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		_, _ = c.Write([]byte{5, 1, 0, 1, 0, 0, 0, 0, 0, 0})
		return
	}
	if !s.track(pc, true) {
		_ = pc.Close()
		return
	}
	defer s.track(pc, false)
	la := pc.LocalAddr().(*net.UDPAddr)
	rep := []byte{5, 0, 0, 1, 127, 0, 0, 1, 0, 0}
	binary.BigEndian.PutUint16(rep[8:], uint16(la.Port))
	if _, err := c.Write(rep); err != nil {
		_ = pc.Close()
		return
	}
	_ = c.SetDeadline(time.Time{})
	var peer netip.Addr
	if ta, ok := c.RemoteAddr().(*net.TCPAddr); ok {
		peer, _ = netip.AddrFromSlice(ta.IP)
		peer = peer.Unmap()
	}
	r := &udpRelay{s: s, pc: pc, peer: peer, paths: map[string]net.Conn{}}
	done := make(chan struct{})
	go func() {
		// The control connection carries nothing more; its end ends the
		// association.
		_, _ = io.Copy(io.Discard, c)
		close(done)
		_ = pc.Close()
	}()
	r.loop()
	_ = c.Close()
	<-done
	r.closeAll()
}

type udpRelay struct {
	s    *Server
	pc   *net.UDPConn
	peer netip.Addr

	mu     sync.Mutex
	client netip.AddrPort
	paths  map[string]net.Conn
	closed bool
}

func (r *udpRelay) loop() {
	buf := make([]byte, udpMaxDgram)
	for {
		n, from, err := r.pc.ReadFromUDPAddrPort(buf)
		if err != nil {
			return
		}
		from = netip.AddrPortFrom(from.Addr().Unmap(), from.Port())
		if r.peer.IsValid() && from.Addr() != r.peer {
			continue
		}
		r.mu.Lock()
		if !r.client.IsValid() {
			r.client = from
		}
		ok := r.client == from
		r.mu.Unlock()
		if !ok {
			continue
		}
		target, data, err := ParseUDP(buf[:n])
		if err != nil {
			continue
		}
		conn, err := r.path(target)
		if err != nil {
			continue
		}
		_ = conn.SetDeadline(time.Now().Add(udpIdle))
		_, _ = conn.Write(data)
	}
}

// path is the datagram path to target, opened on first use.
func (r *udpRelay) path(target string) (net.Conn, error) {
	r.mu.Lock()
	if c := r.paths[target]; c != nil {
		r.mu.Unlock()
		return c, nil
	}
	if r.closed || len(r.paths) >= udpMaxPaths {
		r.mu.Unlock()
		return nil, errors.New("socks: too many UDP destinations")
	}
	r.mu.Unlock()
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	c, err := r.s.udp(ctx, target)
	cancel()
	if err != nil {
		return nil, err
	}
	r.mu.Lock()
	if r.closed {
		r.mu.Unlock()
		_ = c.Close()
		return nil, errors.New("socks: association closed")
	}
	if old := r.paths[target]; old != nil {
		r.mu.Unlock()
		_ = c.Close()
		return old, nil
	}
	r.paths[target] = c
	r.mu.Unlock()
	go r.back(target, c)
	return c, nil
}

// back copies datagrams from target to the client, each with its header.
func (r *udpRelay) back(target string, c net.Conn) {
	defer func() {
		r.mu.Lock()
		if r.paths[target] == c {
			delete(r.paths, target)
		}
		r.mu.Unlock()
		_ = c.Close()
	}()
	head, err := UDPHeader(target)
	if err != nil {
		return
	}
	buf := make([]byte, udpMaxDgram)
	out := make([]byte, 0, len(head)+udpMaxDgram)
	for {
		_ = c.SetReadDeadline(time.Now().Add(udpIdle))
		n, err := c.Read(buf)
		if err != nil {
			return
		}
		r.mu.Lock()
		to := r.client
		r.mu.Unlock()
		if !to.IsValid() {
			continue
		}
		out = append(append(out[:0], head...), buf[:n]...)
		if _, err := r.pc.WriteToUDPAddrPort(out, to); err != nil {
			return
		}
	}
}

func (r *udpRelay) closeAll() {
	r.mu.Lock()
	r.closed = true
	ps := r.paths
	r.paths = map[string]net.Conn{}
	r.mu.Unlock()
	for _, c := range ps {
		_ = c.Close()
	}
}

// ParseUDP reads a SOCKS5 UDP request header and returns the target
// (host:port) and the payload. Fragments are not supported.
func ParseUDP(b []byte) (string, []byte, error) {
	if len(b) < 4 || b[0] != 0 || b[1] != 0 {
		return "", nil, errors.New("socks: bad UDP header")
	}
	if b[2] != 0 {
		return "", nil, errors.New("socks: UDP fragments are not supported")
	}
	var host string
	i := 4
	switch b[3] {
	case 1:
		if len(b) < i+4+2 {
			return "", nil, errors.New("socks: short UDP header")
		}
		host = netip.AddrFrom4([4]byte(b[i : i+4])).String()
		i += 4
	case 4:
		if len(b) < i+16+2 {
			return "", nil, errors.New("socks: short UDP header")
		}
		host = netip.AddrFrom16([16]byte(b[i : i+16])).Unmap().String()
		i += 16
	case 3:
		if len(b) < i+1 {
			return "", nil, errors.New("socks: short UDP header")
		}
		l := int(b[i])
		i++
		if l == 0 || len(b) < i+l+2 {
			return "", nil, errors.New("socks: short UDP header")
		}
		host = string(b[i : i+l])
		i += l
	default:
		return "", nil, errors.New("socks: bad UDP address type")
	}
	port := binary.BigEndian.Uint16(b[i:])
	i += 2
	if port == 0 {
		return "", nil, errors.New("socks: UDP port 0")
	}
	return net.JoinHostPort(host, strconv.Itoa(int(port))), b[i:], nil
}

// UDPHeader is the SOCKS5 UDP header for target (host:port).
func UDPHeader(target string) ([]byte, error) {
	host, portText, err := net.SplitHostPort(target)
	if err != nil {
		return nil, err
	}
	port, err := strconv.Atoi(portText)
	if err != nil || port <= 0 || port > 65535 {
		return nil, errors.New("socks: bad port")
	}
	h := []byte{0, 0, 0}
	if ip, err := netip.ParseAddr(host); err == nil {
		if ip.Is4() || ip.Is4In6() {
			a := ip.Unmap().As4()
			h = append(append(h, 1), a[:]...)
		} else {
			a := ip.As16()
			h = append(append(h, 4), a[:]...)
		}
	} else {
		if len(host) == 0 || len(host) > 255 {
			return nil, errors.New("socks: bad name")
		}
		h = append(append(h, 3, byte(len(host))), host...)
	}
	return append(h, byte(port>>8), byte(port)), nil
}

// Associate asks the SOCKS5 server at proxy (with a login when user is
// set) for a UDP association. It returns the control connection, which
// must stay open, and the relay's address.
func Associate(ctx context.Context, proxy, user, pass string) (net.Conn, netip.AddrPort, error) {
	d := net.Dialer{Timeout: 10 * time.Second}
	c, err := d.DialContext(ctx, "tcp", proxy)
	if err != nil {
		return nil, netip.AddrPort{}, err
	}
	_ = c.SetDeadline(time.Now().Add(15 * time.Second))
	relay, err := associateOn(c, user, pass)
	if err != nil {
		_ = c.Close()
		return nil, netip.AddrPort{}, err
	}
	_ = c.SetDeadline(time.Time{})
	return c, relay, nil
}

func associateOn(c net.Conn, user, pass string) (netip.AddrPort, error) {
	if err := greet(c, user, pass); err != nil {
		return netip.AddrPort{}, err
	}
	if _, err := c.Write([]byte{5, cmdAssociate, 0, 1, 0, 0, 0, 0, 0, 0}); err != nil {
		return netip.AddrPort{}, err
	}
	var h [4]byte
	if _, err := io.ReadFull(c, h[:]); err != nil {
		return netip.AddrPort{}, err
	}
	if h[1] != 0 {
		return netip.AddrPort{}, errors.New("socks: UDP ASSOCIATE refused (code " + strconv.Itoa(int(h[1])) + ")")
	}
	var ip netip.Addr
	switch h[3] {
	case 1:
		var a [4]byte
		if _, err := io.ReadFull(c, a[:]); err != nil {
			return netip.AddrPort{}, err
		}
		ip = netip.AddrFrom4(a)
	case 4:
		var a [16]byte
		if _, err := io.ReadFull(c, a[:]); err != nil {
			return netip.AddrPort{}, err
		}
		ip = netip.AddrFrom16(a).Unmap()
	default:
		return netip.AddrPort{}, errors.New("socks: bad UDP ASSOCIATE reply")
	}
	var p [2]byte
	if _, err := io.ReadFull(c, p[:]); err != nil {
		return netip.AddrPort{}, err
	}
	if ip.IsUnspecified() {
		if ta, ok := c.RemoteAddr().(*net.TCPAddr); ok {
			ip, _ = netip.AddrFromSlice(ta.IP)
			ip = ip.Unmap()
		}
	}
	return netip.AddrPortFrom(ip, binary.BigEndian.Uint16(p[:])), nil
}
