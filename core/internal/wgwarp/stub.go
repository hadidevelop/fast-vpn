//go:build !with_gvisor

package wgwarp

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"time"
)

// Available reports whether this build carries WARP in process.
const Available = false

// MTU of the tunnel.
const MTU = 1280

// Tunnel needs the build tag with_gvisor.
type Tunnel struct{}

var errNoStack = errors.New("WARP: built without with_gvisor")

func Open(*Identity, netip.AddrPort, bool) (*Tunnel, error) { return nil, errNoStack }

// OverMTU is the tunnel's MTU inside another tunnel.
const OverMTU = 1200

func OpenOver(*Identity, netip.AddrPort, bool, DialUDPFunc) (*Tunnel, error) {
	return nil, errNoStack
}

func (*Tunnel) Endpoint() netip.AddrPort                 { return netip.AddrPort{} }
func (*Tunnel) LastHandshake() time.Time                 { return time.Time{} }
func (*Tunnel) WaitUp(context.Context) error             { return errNoStack }
func (*Tunnel) DialUDP(netip.AddrPort) (net.Conn, error) { return nil, errNoStack }
func (*Tunnel) Close()                                   {}

func (*Tunnel) DialTCP(context.Context, netip.AddrPort) (net.Conn, error) {
	return nil, errNoStack
}
