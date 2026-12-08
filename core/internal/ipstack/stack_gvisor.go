//go:build with_gvisor

package ipstack

import (
	"context"
	"fmt"
	"net"
	"net/netip"

	"github.com/sagernet/gvisor/pkg/buffer"
	"github.com/sagernet/gvisor/pkg/tcpip"
	"github.com/sagernet/gvisor/pkg/tcpip/adapters/gonet"
	"github.com/sagernet/gvisor/pkg/tcpip/header"
	"github.com/sagernet/gvisor/pkg/tcpip/link/channel"
	"github.com/sagernet/gvisor/pkg/tcpip/network/ipv4"
	"github.com/sagernet/gvisor/pkg/tcpip/network/ipv6"
	"github.com/sagernet/gvisor/pkg/tcpip/stack"
	"github.com/sagernet/gvisor/pkg/tcpip/transport/tcp"
	"github.com/sagernet/gvisor/pkg/tcpip/transport/udp"
)

// Available reports whether this build has the stack.
const Available = true

// Stack is the inside of a packet tunnel.
type Stack struct {
	ep    *channel.Endpoint
	s     *stack.Stack
	hasV6 bool
	mtu   int
}

// New makes a stack with the tunnel's own addresses. IPv6 needs an MTU of
// at least 1280, so a smaller one leaves IPv6 out.
func New(addrs []netip.Addr, mtu int, small bool) (*Stack, error) {
	s := stack.New(stack.Options{
		NetworkProtocols:   []stack.NetworkProtocolFactory{ipv4.NewProtocol, ipv6.NewProtocol},
		TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol, udp.NewProtocol},
		HandleLocal:        true,
	})
	st := &Stack{ep: channel.New(1024, uint32(mtu), ""), s: s, mtu: mtu}
	sack := tcpip.TCPSACKEnabled(true)
	cc := tcpip.CongestionControlOption("cubic")
	moderate := tcpip.TCPModerateReceiveBufferOption(true)
	maxBuf := 4 << 20
	if small {
		maxBuf = 1 << 20
	}
	rx := tcpip.TCPReceiveBufferSizeRangeOption{Min: 4 << 10, Default: 128 << 10, Max: maxBuf}
	tx := tcpip.TCPSendBufferSizeRangeOption{Min: 4 << 10, Default: 128 << 10, Max: maxBuf}
	for _, opt := range []tcpip.SettableTransportProtocolOption{&sack, &cc, &moderate, &rx, &tx} {
		if e := s.SetTransportProtocolOption(tcp.ProtocolNumber, opt); e != nil {
			s.Close()
			return nil, fmt.Errorf("tunnel stack: %s", e)
		}
	}
	if e := s.CreateNIC(1, st.ep); e != nil {
		s.Close()
		return nil, fmt.Errorf("tunnel stack: %s", e)
	}
	hasV4 := false
	for _, a := range addrs {
		proto := ipv4.ProtocolNumber
		if a.Is6() {
			if mtu < 1280 {
				continue
			}
			proto = ipv6.ProtocolNumber
			st.hasV6 = true
		} else {
			hasV4 = true
		}
		pa := tcpip.ProtocolAddress{Protocol: proto, AddressWithPrefix: tcpip.AddrFromSlice(a.AsSlice()).WithPrefix()}
		if e := s.AddProtocolAddress(1, pa, stack.AddressProperties{}); e != nil {
			s.Close()
			return nil, fmt.Errorf("tunnel stack: %s", e)
		}
	}
	if hasV4 {
		s.AddRoute(tcpip.Route{Destination: header.IPv4EmptySubnet, NIC: 1})
	}
	if st.hasV6 {
		s.AddRoute(tcpip.Route{Destination: header.IPv6EmptySubnet, NIC: 1})
	}
	return st, nil
}

// MTU is the stack's MTU.
func (st *Stack) MTU() int { return st.mtu }

// ReadOutbound waits for the next packet the stack sends and copies it
// into buf; 0 once ctx ends or the stack is closed.
func (st *Stack) ReadOutbound(ctx context.Context, buf []byte) int {
	pkt := st.ep.ReadContext(ctx)
	if pkt == nil {
		return 0
	}
	view := pkt.ToView()
	pkt.DecRef()
	n, _ := view.Read(buf)
	view.Release()
	return n
}

// Inject hands a packet that came out of the tunnel to the stack.
func (st *Stack) Inject(p []byte) {
	if len(p) == 0 {
		return
	}
	var proto tcpip.NetworkProtocolNumber
	switch p[0] >> 4 {
	case 4:
		proto = header.IPv4ProtocolNumber
	case 6:
		proto = header.IPv6ProtocolNumber
	default:
		return
	}
	pkb := stack.NewPacketBuffer(stack.PacketBufferOptions{Payload: buffer.MakeWithData(p)})
	st.ep.InjectInbound(proto, pkb)
	pkb.DecRef()
}

func fullAddr(ap netip.AddrPort) (tcpip.FullAddress, tcpip.NetworkProtocolNumber) {
	proto := ipv4.ProtocolNumber
	if ap.Addr().Is6() {
		proto = ipv6.ProtocolNumber
	}
	return tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFromSlice(ap.Addr().AsSlice()), Port: ap.Port()}, proto
}

// DialTCP connects to dst through the tunnel.
func (st *Stack) DialTCP(ctx context.Context, dst netip.AddrPort) (net.Conn, error) {
	dst = netip.AddrPortFrom(dst.Addr().Unmap(), dst.Port())
	if dst.Addr().Is6() && !st.hasV6 {
		return nil, ErrNoIPv6
	}
	fa, proto := fullAddr(dst)
	return gonet.DialContextTCP(ctx, st.s, fa, proto)
}

// DialUDP opens a UDP flow to dst through the tunnel.
func (st *Stack) DialUDP(dst netip.AddrPort) (net.Conn, error) {
	dst = netip.AddrPortFrom(dst.Addr().Unmap(), dst.Port())
	if dst.Addr().Is6() && !st.hasV6 {
		return nil, ErrNoIPv6
	}
	fa, proto := fullAddr(dst)
	return gonet.DialUDP(st.s, nil, &fa, proto)
}

// Close stops the stack.
func (st *Stack) Close() {
	st.s.RemoveNIC(1)
	st.s.Close()
	st.ep.Close()
}
