//go:build !with_gvisor

package awg

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"time"
)

// Available reports whether this build carries AmneziaWG.
const Available = false

var errNoStack = errors.New("AmneziaWG needs the build tag with_gvisor")

// Tunnel needs the build tag with_gvisor.
type Tunnel struct{}

func Open(*Config, netip.AddrPort, bool) (*Tunnel, error) { return nil, errNoStack }
func OpenOver(*Config, netip.AddrPort, bool, DialUDPFunc) (*Tunnel, error) {
	return nil, errNoStack
}
func (t *Tunnel) Endpoint() netip.AddrPort                                  { return netip.AddrPort{} }
func (t *Tunnel) LastHandshake() time.Time                                  { return time.Time{} }
func (t *Tunnel) WaitUp(context.Context) error                              { return errNoStack }
func (t *Tunnel) DialTCP(context.Context, netip.AddrPort) (net.Conn, error) { return nil, errNoStack }
func (t *Tunnel) DialUDP(netip.AddrPort) (net.Conn, error)                  { return nil, errNoStack }
func (t *Tunnel) Close()                                                    {}
