package proxy

import (
	"errors"
	"net"
)

// The phone's VPN hands its flows to the server in process (core/mobile):
// no SOCKS5 handshake, the same rules and bookkeeping as a TUN client.

// ErrNotCarried is a destination the VPN's rule refuses at once.
var ErrNotCarried = errors.New("the VPN does not carry this destination")

// Open opens a tunnel to target for a flow of the phone's TUN; client is
// the app's address inside the TUN.
func (s *SOCKSServer) Open(target, client string) (net.Conn, error) {
	if s.Allow != nil {
		if host, port, err := net.SplitHostPort(target); err != nil || !s.Allow(host, port) {
			s.Conns.refused(s.inbound("tun"), client, target, RoutePort)
			return nil, ErrNotCarried
		}
	}
	return s.openTargetFor(client, target, client, s.inbound("tun"))
}

// OpenPacket opens a UDP tunnel to target for a flow of the phone's TUN.
func (s *SOCKSServer) OpenPacket(target, client string) (UDPTunnel, error) {
	opener, ok := s.upstream.(udpTunnelOpener)
	if !ok {
		return nil, ErrUDPPort
	}
	if s.AllowUDP != nil {
		if host, port, err := net.SplitHostPort(target); err != nil || !s.AllowUDP(host, port) {
			s.Conns.refusedUDP(s.inbound("tun"), client, target, RoutePort)
			return nil, ErrNotCarried
		}
	}
	return opener.OpenUDP(target, client)
}
