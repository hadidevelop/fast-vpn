//go:build with_gvisor

package netstack

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"sync"
	"time"

	"github.com/sagernet/gvisor/pkg/tcpip"
	"github.com/sagernet/gvisor/pkg/tcpip/adapters/gonet"
	"github.com/sagernet/gvisor/pkg/tcpip/header"
	"github.com/sagernet/gvisor/pkg/tcpip/link/fdbased"
	"github.com/sagernet/gvisor/pkg/tcpip/network/ipv4"
	"github.com/sagernet/gvisor/pkg/tcpip/network/ipv6"
	"github.com/sagernet/gvisor/pkg/tcpip/stack"
	"github.com/sagernet/gvisor/pkg/tcpip/transport/tcp"
	"github.com/sagernet/gvisor/pkg/tcpip/transport/udp"
	"github.com/sagernet/gvisor/pkg/waiter"
	"golang.org/x/sys/unix"

	"github.com/armanlife/arman-vpn-client/core/internal/logx"
)

// Available reports whether this build has the stack.
const Available = true

const nicID tcpip.NICID = 1

const (
	dialTimeout = 30 * time.Second
	// udpIdle ends a UDP flow without packets either way for this long;
	// dnsIdle the same for a flow to port 53.
	udpIdle = 2 * time.Minute
	dnsIdle = 20 * time.Second
	// keepIdle starts keepalives on an app's quiet connection, so one whose
	// app is gone ends.
	keepIdle     = 2 * time.Minute
	keepInterval = 30 * time.Second
	keepCount    = 4
)

// Stack is a running stack on a TUN.
type Stack struct {
	opts   Options
	ep     stack.LinkEndpoint
	s      *stack.Stack
	ctx    context.Context
	cancel context.CancelFunc
	once   sync.Once
}

// Start runs the stack on opts.FD until Close.
func Start(opts Options) (*Stack, error) {
	if opts.Handler == nil || opts.FD <= 0 {
		return nil, errors.New("netstack: no TUN or handler")
	}
	if opts.MTU <= 0 {
		opts.MTU = 1500
	}
	if opts.Processors <= 0 {
		opts.Processors = Processors()
	}
	opts.Processors = min(opts.Processors, MaxProcessors)
	if err := unix.SetNonblock(opts.FD, true); err != nil {
		return nil, fmt.Errorf("netstack: %w", err)
	}
	ep, err := fdbased.New(&fdbased.Options{
		FDs:                  []int{opts.FD},
		MTU:                  uint32(opts.MTU),
		RXChecksumOffload:    true,
		ProcessorsPerChannel: opts.Processors,
	})
	if err != nil {
		return nil, fmt.Errorf("netstack: %w", err)
	}
	s := stack.New(stack.Options{
		NetworkProtocols:   []stack.NetworkProtocolFactory{ipv4.NewProtocol, ipv6.NewProtocol},
		TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol, udp.NewProtocol},
	})
	if err := tune(s, opts.Small); err != nil {
		s.Close()
		return nil, err
	}
	if e := s.CreateNIC(nicID, ep); e != nil {
		s.Close()
		return nil, fmt.Errorf("netstack: %s", e)
	}
	// Every address is ours: the stack answers for whatever the apps dial.
	if e := s.SetPromiscuousMode(nicID, true); e != nil {
		s.Close()
		return nil, fmt.Errorf("netstack: %s", e)
	}
	if e := s.SetSpoofing(nicID, true); e != nil {
		s.Close()
		return nil, fmt.Errorf("netstack: %s", e)
	}
	s.SetRouteTable([]tcpip.Route{
		{Destination: header.IPv4EmptySubnet, NIC: nicID},
		{Destination: header.IPv6EmptySubnet, NIC: nicID},
	})
	ctx, cancel := context.WithCancel(context.Background())
	st := &Stack{opts: opts, ep: ep, s: s, ctx: ctx, cancel: cancel}
	tcpFwd := tcp.NewForwarder(s, 0, inFlight(opts.Small), st.handleTCP)
	s.SetTransportProtocolHandler(tcp.ProtocolNumber, tcpFwd.HandlePacket)
	udpFwd := udp.NewForwarder(s, st.handleUDP)
	s.SetTransportProtocolHandler(udp.ProtocolNumber, udpFwd.HandlePacket)
	logx.Info("TUN stack started mtu=%d processors=%d small=%t", opts.MTU, opts.Processors, opts.Small)
	return st, nil
}

// tune sets SACK, CUBIC, and the buffer ranges the stack auto-tunes in.
func tune(s *stack.Stack, small bool) error {
	sack := tcpip.TCPSACKEnabled(true)
	cc := tcpip.CongestionControlOption("cubic")
	moderate := tcpip.TCPModerateReceiveBufferOption(true)
	rx, tx := buffers(small)
	rxOpt := tcpip.TCPReceiveBufferSizeRangeOption{Min: rx.Min, Default: rx.Default, Max: rx.Max}
	txOpt := tcpip.TCPSendBufferSizeRangeOption{Min: tx.Min, Default: tx.Default, Max: tx.Max}
	delay := tcpip.TCPDelayEnabled(false)
	for name, opt := range map[string]tcpip.SettableTransportProtocolOption{
		"SACK": &sack, "CUBIC": &cc, "moderate receive buffer": &moderate,
		"receive buffers": &rxOpt, "send buffers": &txOpt, "no delay": &delay,
	} {
		if e := s.SetTransportProtocolOption(tcp.ProtocolNumber, opt); e != nil {
			return fmt.Errorf("netstack: setting %s: %s", name, e)
		}
	}
	return nil
}

// Close stops the stack and ends every flow. The TUN stays open.
func (st *Stack) Close() {
	st.once.Do(func() {
		st.cancel()
		st.s.Close()
		st.s.Wait()
		st.ep.Wait()
		logx.Info("TUN stack stopped")
	})
}

func addrPort(a tcpip.Address, port uint16) netip.AddrPort {
	ip, _ := netip.AddrFromSlice(a.AsSlice())
	return netip.AddrPortFrom(ip.Unmap(), port)
}

func (st *Stack) handleTCP(r *tcp.ForwarderRequest) {
	id := r.ID()
	src := addrPort(id.RemoteAddress, id.RemotePort)
	dst := addrPort(id.LocalAddress, id.LocalPort)
	go func() {
		ctx, cancel := context.WithTimeout(st.ctx, dialTimeout)
		upstream, err := st.opts.Handler.DialTCP(ctx, src, dst)
		cancel()
		if err != nil {
			r.Complete(true)
			return
		}
		var wq waiter.Queue
		ep, e := r.CreateEndpoint(&wq)
		if e != nil {
			r.Complete(true)
			_ = upstream.Close()
			return
		}
		r.Complete(false)
		so := ep.SocketOptions()
		so.SetKeepAlive(true)
		idle := tcpip.KeepaliveIdleOption(keepIdle)
		interval := tcpip.KeepaliveIntervalOption(keepInterval)
		_ = ep.SetSockOpt(&idle)
		_ = ep.SetSockOpt(&interval)
		_ = ep.SetSockOptInt(tcpip.KeepaliveCountOption, keepCount)
		app := gonet.NewTCPConn(&wq, ep)
		st.relay(app, upstream)
	}()
}

type closeWriter interface{ CloseWrite() error }

// relay copies both ways until both sides finished; a side that ends its
// sending half-closes the other.
func (st *Stack) relay(app, upstream net.Conn) {
	defer app.Close()
	defer upstream.Close()
	var wg sync.WaitGroup
	wg.Add(2)
	copyHalf := func(dst, src net.Conn, n *func(int64)) {
		defer wg.Done()
		buf := getBuffer(st.opts.Small)
		_, _ = io.CopyBuffer(countingWriter{dst, *n}, src, *buf)
		putBuffer(buf, st.opts.Small)
		if cw, ok := dst.(closeWriter); ok {
			_ = cw.CloseWrite()
		} else {
			_ = dst.Close()
		}
	}
	up, down := st.countUp(), st.countDown()
	go copyHalf(upstream, app, &up)
	go copyHalf(app, upstream, &down)
	wg.Wait()
}

func (st *Stack) countUp() func(int64) {
	if st.opts.Traffic == nil {
		return func(int64) {}
	}
	return func(n int64) { st.opts.Traffic.Up.Add(n) }
}

func (st *Stack) countDown() func(int64) {
	if st.opts.Traffic == nil {
		return func(int64) {}
	}
	return func(n int64) { st.opts.Traffic.Down.Add(n) }
}

type countingWriter struct {
	w   io.Writer
	add func(int64)
}

// Write hides ReaderFrom so CopyBuffer counts every chunk.
func (c countingWriter) Write(p []byte) (int, error) {
	n, err := c.w.Write(p)
	c.add(int64(n))
	return n, err
}

var (
	bigBuffers   = sync.Pool{New: func() any { b := make([]byte, 32<<10); return &b }}
	smallBuffers = sync.Pool{New: func() any { b := make([]byte, 8<<10); return &b }}
)

func getBuffer(small bool) *[]byte {
	if small {
		return smallBuffers.Get().(*[]byte)
	}
	return bigBuffers.Get().(*[]byte)
}

func putBuffer(b *[]byte, small bool) {
	if small {
		smallBuffers.Put(b)
	} else {
		bigBuffers.Put(b)
	}
}

func (st *Stack) handleUDP(r *udp.ForwarderRequest) bool {
	id := r.ID()
	src := addrPort(id.RemoteAddress, id.RemotePort)
	dst := addrPort(id.LocalAddress, id.LocalPort)
	var wq waiter.Queue
	ep, e := r.CreateEndpoint(&wq)
	if e != nil {
		return false
	}
	app := gonet.NewUDPConn(&wq, ep)
	go st.serveUDP(app, src, dst)
	return true
}

func (st *Stack) serveUDP(app *gonet.UDPConn, src, dst netip.AddrPort) {
	defer app.Close()
	var first []byte
	if dst.Port() == 53 {
		var answered bool
		if answered, first = st.serveDNS(app); answered {
			return
		}
	}
	ctx, cancel := context.WithTimeout(st.ctx, dialTimeout)
	flow, err := st.opts.Handler.DialUDP(ctx, src, dst)
	cancel()
	if err != nil {
		return
	}
	defer flow.Close()
	if first != nil {
		if err := flow.WritePacket(first); err != nil {
			return
		}
	}
	var last sync.Mutex
	lastUsed := time.Now()
	touch := func() {
		last.Lock()
		lastUsed = time.Now()
		last.Unlock()
	}
	done := make(chan struct{})
	go func() {
		defer close(done)
		buf := make([]byte, 65535)
		for {
			n, err := flow.ReadPacket(buf)
			if err != nil {
				return
			}
			touch()
			if st.opts.Traffic != nil {
				st.opts.Traffic.Down.Add(int64(n))
			}
			if _, err := app.Write(buf[:n]); err != nil {
				return
			}
		}
	}()
	go func() {
		t := time.NewTicker(15 * time.Second)
		defer t.Stop()
		for {
			select {
			case <-done:
				return
			case <-st.ctx.Done():
				_ = flow.Close()
				_ = app.Close()
				return
			case <-t.C:
				last.Lock()
				quiet := time.Since(lastUsed)
				last.Unlock()
				if quiet > udpIdle {
					_ = flow.Close()
					_ = app.Close()
					return
				}
			}
		}
	}()
	buf := make([]byte, 65535)
	for {
		n, err := app.Read(buf)
		if err != nil {
			break
		}
		touch()
		if st.opts.Traffic != nil {
			st.opts.Traffic.Up.Add(int64(n))
		}
		if err := flow.WritePacket(buf[:n]); err != nil {
			break
		}
	}
	_ = flow.Close()
	<-done
}

// serveDNS answers the app's queries itself; false, with the query it
// read, when the handler sends DNS on as ordinary UDP.
func (st *Stack) serveDNS(app *gonet.UDPConn) (bool, []byte) {
	buf := make([]byte, 4096)
	for {
		_ = app.SetReadDeadline(time.Now().Add(dnsIdle))
		n, err := app.Read(buf)
		if err != nil {
			return true, nil
		}
		answer, err := st.opts.Handler.DNS(buf[:n])
		if errors.Is(err, ErrNoDNS) {
			return false, append([]byte(nil), buf[:n]...)
		}
		if err != nil || answer == nil {
			continue
		}
		_, _ = app.Write(answer)
	}
}
