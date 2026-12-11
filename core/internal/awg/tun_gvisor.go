//go:build with_gvisor

package awg

import (
	"context"
	"fmt"
	"net"
	"net/netip"
	"os"
	"syscall"

	"github.com/amnezia-vpn/amneziawg-go/tun"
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

// netTun is the tunnel's inside: a gVisor stack whose packets amneziawg-go
// reads and writes, so the core dials through AmneziaWG in process. It follows
// wireguard-go's tun/netstack, on the same gVisor the VPN's stack uses.
type netTun struct {
	ep       *channel.Endpoint
	stack    *stack.Stack
	events   chan tun.Event
	incoming chan *buffer.View
	notify   *channel.NotificationHandle
	mtu      int
	hasV6    bool
}

func newNetTun(addrs []netip.Addr, mtu int, small bool) (*netTun, error) {
	s := stack.New(stack.Options{
		NetworkProtocols:   []stack.NetworkProtocolFactory{ipv4.NewProtocol, ipv6.NewProtocol},
		TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol, udp.NewProtocol},
		HandleLocal:        true,
	})
	t := &netTun{
		ep:       channel.New(1024, uint32(mtu), ""),
		stack:    s,
		events:   make(chan tun.Event, 4),
		incoming: make(chan *buffer.View),
		mtu:      mtu,
	}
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
			return nil, fmt.Errorf("AmneziaWG stack: %s", e)
		}
	}
	t.notify = t.ep.AddNotify(t)
	if e := s.CreateNIC(1, t.ep); e != nil {
		s.Close()
		return nil, fmt.Errorf("AmneziaWG stack: %s", e)
	}
	hasV4 := false
	for _, a := range addrs {
		proto := ipv4.ProtocolNumber
		if a.Is6() {
			if mtu < 1280 {
				continue
			}
			proto = ipv6.ProtocolNumber
			t.hasV6 = true
		} else {
			hasV4 = true
		}
		pa := tcpip.ProtocolAddress{Protocol: proto, AddressWithPrefix: tcpip.AddrFromSlice(a.AsSlice()).WithPrefix()}
		if e := s.AddProtocolAddress(1, pa, stack.AddressProperties{}); e != nil {
			s.Close()
			return nil, fmt.Errorf("AmneziaWG stack: %s", e)
		}
	}
	if hasV4 {
		s.AddRoute(tcpip.Route{Destination: header.IPv4EmptySubnet, NIC: 1})
	}
	if t.hasV6 {
		s.AddRoute(tcpip.Route{Destination: header.IPv6EmptySubnet, NIC: 1})
	}
	t.events <- tun.EventUp
	return t, nil
}

func (t *netTun) Name() (string, error)    { return "awg", nil }
func (t *netTun) File() *os.File           { return nil }
func (t *netTun) Events() <-chan tun.Event { return t.events }
func (t *netTun) MTU() (int, error)        { return t.mtu, nil }
func (t *netTun) BatchSize() int           { return 1 }

func (t *netTun) Read(bufs [][]byte, sizes []int, offset int) (int, error) {
	view, ok := <-t.incoming
	if !ok {
		return 0, os.ErrClosed
	}
	n, err := view.Read(bufs[0][offset:])
	if err != nil {
		return 0, err
	}
	sizes[0] = n
	return 1, nil
}

func (t *netTun) Write(bufs [][]byte, offset int) (int, error) {
	for _, b := range bufs {
		p := b[offset:]
		if len(p) == 0 {
			continue
		}
		pkb := stack.NewPacketBuffer(stack.PacketBufferOptions{Payload: buffer.MakeWithData(p)})
		switch p[0] >> 4 {
		case 4:
			t.ep.InjectInbound(header.IPv4ProtocolNumber, pkb)
		case 6:
			t.ep.InjectInbound(header.IPv6ProtocolNumber, pkb)
		default:
			pkb.DecRef()
			return 0, syscall.EAFNOSUPPORT
		}
		pkb.DecRef()
	}
	return len(bufs), nil
}

// WriteNotify hands the stack's outgoing packet to amneziawg-go.
func (t *netTun) WriteNotify() {
	pkt := t.ep.Read()
	if pkt == nil {
		return
	}
	view := pkt.ToView()
	pkt.DecRef()
	t.incoming <- view
}

func (t *netTun) Close() error {
	t.stack.RemoveNIC(1)
	t.stack.Close()
	t.ep.RemoveNotify(t.notify)
	t.ep.Close()
	close(t.events)
	close(t.incoming)
	return nil
}

func fullAddr(ap netip.AddrPort) (tcpip.FullAddress, tcpip.NetworkProtocolNumber) {
	proto := ipv4.ProtocolNumber
	if ap.Addr().Is6() {
		proto = ipv6.ProtocolNumber
	}
	return tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFromSlice(ap.Addr().AsSlice()), Port: ap.Port()}, proto
}

func (t *netTun) dialTCP(ctx context.Context, dst netip.AddrPort) (net.Conn, error) {
	if dst.Addr().Is6() && !t.hasV6 {
		return nil, errNoIPv6
	}
	fa, proto := fullAddr(dst)
	return gonet.DialContextTCP(ctx, t.stack, fa, proto)
}

func (t *netTun) dialUDP(dst netip.AddrPort) (*gonet.UDPConn, error) {
	if dst.Addr().Is6() && !t.hasV6 {
		return nil, errNoIPv6
	}
	fa, proto := fullAddr(dst)
	return gonet.DialUDP(t.stack, nil, &fa, proto)
}
