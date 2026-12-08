//go:build !with_gvisor

package ipstack

import (
	"context"
	"net"
	"net/netip"
)

// Available reports whether this build has the stack.
const Available = false

// Stack is not available without with_gvisor.
type Stack struct{}

func New([]netip.Addr, int, bool) (*Stack, error)       { return nil, ErrNoStack }
func (*Stack) MTU() int                                 { return 0 }
func (*Stack) ReadOutbound(context.Context, []byte) int { return 0 }
func (*Stack) Inject([]byte)                            {}
func (*Stack) DialUDP(netip.AddrPort) (net.Conn, error) { return nil, ErrNoStack }
func (*Stack) Close()                                   {}
func (*Stack) DialTCP(context.Context, netip.AddrPort) (net.Conn, error) {
	return nil, ErrNoStack
}
