package awg

import (
	"errors"
	"net"
	"net/netip"
	"sync"
	"time"

	"github.com/amnezia-vpn/amneziawg-go/conn"
)

// DialUDPFunc opens a UDP flow to an endpoint through another tunnel.
type DialUDPFunc func(dst netip.AddrPort) (net.Conn, error)

// overBind is a WireGuard bind whose packets go through another tunnel
// (AmneziaWG inside MASQUE or WARP): one UDP flow to the single peer.
type overBind struct {
	dial DialUDPFunc

	mu   sync.Mutex
	c    net.Conn
	dst  netip.AddrPort
	done chan struct{}
}

type overEndpoint struct{ netip.AddrPort }

func (e overEndpoint) ClearSrc()           {}
func (e overEndpoint) SrcToString() string { return "" }
func (e overEndpoint) DstToString() string { return e.AddrPort.String() }
func (e overEndpoint) DstToBytes() []byte  { b, _ := e.AddrPort.MarshalBinary(); return b }
func (e overEndpoint) DstIP() netip.Addr   { return e.AddrPort.Addr() }
func (e overEndpoint) SrcIP() netip.Addr   { return netip.Addr{} }

var errOverClosed = net.ErrClosed

func (b *overBind) Open(uint16) ([]conn.ReceiveFunc, uint16, error) {
	b.mu.Lock()
	b.done = make(chan struct{})
	done := b.done
	b.mu.Unlock()
	recv := func(packets [][]byte, sizes []int, eps []conn.Endpoint) (int, error) {
		for {
			b.mu.Lock()
			c, dst := b.c, b.dst
			b.mu.Unlock()
			if c == nil {
				// Nothing sent yet, or the flow broke: open it again.
				if err := b.ensure(dst); err != nil {
					select {
					case <-done:
						return 0, errOverClosed
					case <-time.After(200 * time.Millisecond):
					}
				}
				continue
			}
			n, err := c.Read(packets[0])
			if err != nil {
				select {
				case <-done:
					return 0, errOverClosed
				default:
				}
				b.reset(c)
				continue
			}
			sizes[0] = n
			eps[0] = overEndpoint{dst}
			return 1, nil
		}
	}
	return []conn.ReceiveFunc{recv}, 0, nil
}

// ensure opens the flow to dst (or the last destination) when none is
// open.
func (b *overBind) ensure(dst netip.AddrPort) error {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.c != nil {
		return nil
	}
	if dst.IsValid() {
		b.dst = dst
	}
	if !b.dst.IsValid() {
		// No peer yet; WireGuard sends its handshake right after Open.
		return errors.New("no peer")
	}
	c, err := b.dial(b.dst)
	if err != nil {
		return err
	}
	b.c = c
	return nil
}

func (b *overBind) reset(c net.Conn) {
	b.mu.Lock()
	if b.c == c {
		b.c = nil
	}
	b.mu.Unlock()
	_ = c.Close()
}

func (b *overBind) Close() error {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.done != nil {
		select {
		case <-b.done:
		default:
			close(b.done)
		}
	}
	if b.c != nil {
		_ = b.c.Close()
		b.c = nil
	}
	return nil
}

func (b *overBind) SetMark(uint32) error { return nil }
func (b *overBind) BatchSize() int       { return 1 }

func (b *overBind) ParseEndpoint(s string) (conn.Endpoint, error) {
	ap, err := netip.ParseAddrPort(s)
	if err != nil {
		return nil, err
	}
	return overEndpoint{ap}, nil
}

func (b *overBind) Send(bufs [][]byte, ep conn.Endpoint) error {
	e, ok := ep.(overEndpoint)
	if !ok {
		return conn.ErrWrongEndpointType
	}
	b.mu.Lock()
	if b.dst != e.AddrPort && b.c != nil {
		_ = b.c.Close()
		b.c = nil
	}
	b.dst = e.AddrPort
	b.mu.Unlock()
	if err := b.ensure(e.AddrPort); err != nil {
		return err
	}
	b.mu.Lock()
	c := b.c
	b.mu.Unlock()
	if c == nil {
		return errOverClosed
	}
	for _, p := range bufs {
		if _, err := c.Write(p); err != nil {
			b.reset(c)
			return err
		}
	}
	return nil
}
