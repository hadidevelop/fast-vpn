//go:build with_gvisor

package netstack

import (
	"context"
	"io"
	"net"
	"net/netip"
	"testing"
	"time"

	"github.com/sagernet/gvisor/pkg/tcpip"
	"github.com/sagernet/gvisor/pkg/tcpip/adapters/gonet"
	"github.com/sagernet/gvisor/pkg/tcpip/header"
	"github.com/sagernet/gvisor/pkg/tcpip/link/fdbased"
	"github.com/sagernet/gvisor/pkg/tcpip/network/ipv4"
	"github.com/sagernet/gvisor/pkg/tcpip/stack"
	"github.com/sagernet/gvisor/pkg/tcpip/transport/tcp"
	"github.com/sagernet/gvisor/pkg/tcpip/transport/udp"
	"golang.org/x/sys/unix"
)

// testHandler sends every TCP connection to an echo server and answers DNS.
type testHandler struct {
	echo   string
	dialed chan netip.AddrPort
}

func (h *testHandler) DialTCP(ctx context.Context, _, dst netip.AddrPort) (net.Conn, error) {
	h.dialed <- dst
	var d net.Dialer
	return d.DialContext(ctx, "tcp", h.echo)
}

func (h *testHandler) DialUDP(context.Context, netip.AddrPort, netip.AddrPort) (PacketConn, error) {
	return nil, io.EOF
}

func (h *testHandler) DNS(q []byte) ([]byte, error) { return append([]byte("re:"), q...), nil }

// phone is a second stack on the other end of the "TUN": the apps' side.
func phone(t *testing.T, fd int) *stack.Stack {
	ep, err := fdbased.New(&fdbased.Options{FDs: []int{fd}, MTU: 1500})
	if err != nil {
		t.Fatal(err)
	}
	s := stack.New(stack.Options{
		NetworkProtocols:   []stack.NetworkProtocolFactory{ipv4.NewProtocol},
		TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol, udp.NewProtocol},
	})
	if e := s.CreateNIC(1, ep); e != nil {
		t.Fatal(e)
	}
	addr := tcpip.ProtocolAddress{Protocol: ipv4.ProtocolNumber, AddressWithPrefix: tcpip.AddrFrom4([4]byte{172, 19, 0, 1}).WithPrefix()}
	if e := s.AddProtocolAddress(1, addr, stack.AddressProperties{}); e != nil {
		t.Fatal(e)
	}
	s.SetRouteTable([]tcpip.Route{{Destination: header.IPv4EmptySubnet, NIC: 1}})
	t.Cleanup(s.Close)
	return s
}

func TestStackCarriesTCPAndDNS(t *testing.T) {
	pair, err := unix.Socketpair(unix.AF_UNIX, unix.SOCK_SEQPACKET, 0)
	if err != nil {
		t.Fatal(err)
	}
	defer unix.Close(pair[0])
	defer unix.Close(pair[1])

	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func() { _, _ = io.Copy(c, c); c.Close() }()
		}
	}()

	h := &testHandler{echo: ln.Addr().String(), dialed: make(chan netip.AddrPort, 1)}
	var traffic Traffic
	st, err := Start(Options{FD: pair[0], MTU: 1500, Handler: h, Small: true, Traffic: &traffic})
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()

	apps := phone(t, pair[1])
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	target := tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFrom4([4]byte{93, 184, 216, 34}), Port: 443}
	c, err := gonet.DialContextTCP(ctx, apps, target, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatal(err)
	}
	if got := <-h.dialed; got.String() != "93.184.216.34:443" {
		t.Fatalf("dialed %s", got)
	}
	msg := []byte("hello through the stack")
	if _, err := c.Write(msg); err != nil {
		t.Fatal(err)
	}
	back := make([]byte, len(msg))
	_ = c.SetReadDeadline(time.Now().Add(5 * time.Second))
	if _, err := io.ReadFull(c, back); err != nil {
		t.Fatal(err)
	}
	if string(back) != string(msg) {
		t.Fatalf("echo %q", back)
	}
	c.Close()
	// The counters are added by the relay goroutines, which may finish a
	// moment after the echo reached the app.
	for deadline := time.Now().Add(2 * time.Second); time.Now().Before(deadline); time.Sleep(10 * time.Millisecond) {
		if traffic.Up.Load() >= int64(len(msg)) && traffic.Down.Load() >= int64(len(msg)) {
			break
		}
	}
	if traffic.Up.Load() < int64(len(msg)) || traffic.Down.Load() < int64(len(msg)) {
		t.Fatalf("traffic up=%d down=%d", traffic.Up.Load(), traffic.Down.Load())
	}

	dns := tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFrom4([4]byte{8, 8, 8, 8}), Port: 53}
	u, err := gonet.DialUDP(apps, nil, &dns, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatal(err)
	}
	defer u.Close()
	if _, err := u.Write([]byte("q1")); err != nil {
		t.Fatal(err)
	}
	_ = u.SetReadDeadline(time.Now().Add(5 * time.Second))
	buf := make([]byte, 64)
	n, err := u.Read(buf)
	if err != nil {
		t.Fatal(err)
	}
	if string(buf[:n]) != "re:q1" {
		t.Fatalf("DNS answer %q", buf[:n])
	}
}

func TestBuffersSmaller(t *testing.T) {
	small, _ := buffers(true)
	big, _ := buffers(false)
	if small.Max >= big.Max {
		t.Fatal("small buffers are not smaller")
	}
	if p := Processors(); p < 1 || p > MaxProcessors {
		t.Fatalf("processors %d", p)
	}
}
