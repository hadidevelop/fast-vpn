// Package netstack runs a userspace TCP/IP stack (gVisor) on the phone's TUN
// file descriptor: the VPN's packets go straight into it, and each TCP
// connection and UDP flow an app opens is handed to a Handler that carries
// it (Mozilla's proxy or WARP). There is no SOCKS5 step in between.
//
// The stack needs the build tag with_gvisor; without it Start fails.
package netstack

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"runtime"
	"sync/atomic"
)

// Handler carries the flows.
type Handler interface {
	// DialTCP connects to dst for an app's connection from src. The app's
	// handshake completes only after it returns, so a failure resets it.
	DialTCP(ctx context.Context, src, dst netip.AddrPort) (net.Conn, error)
	// DialUDP opens a flow to dst for an app's UDP from src.
	DialUDP(ctx context.Context, src, dst netip.AddrPort) (PacketConn, error)
	// DNS answers a query in wire format sent to port 53; a nil answer is
	// dropped. A Handler that returns ErrNoDNS sends DNS on like other UDP.
	DNS(query []byte) ([]byte, error)
}

// ErrNoDNS from Handler.DNS: send the query on as ordinary UDP.
var ErrNoDNS = errors.New("netstack: DNS goes through")

// PacketConn is one UDP flow to a destination.
type PacketConn interface {
	ReadPacket(p []byte) (int, error)
	WritePacket(p []byte) error
	Close() error
}

// Options are the stack's settings.
type Options struct {
	// FD is the TUN's file descriptor; the stack does not close it.
	FD      int
	MTU     int
	Handler Handler
	// Processors is how many goroutines process the packets read from the
	// TUN; 0 picks up to 4 by the number of CPUs.
	Processors int
	// Small uses small TCP buffers, for 32-bit phones with little address
	// space (SmallDevice).
	Small bool
	// Traffic counts the bytes carried, when set.
	Traffic *Traffic
}

// Traffic counts the bytes the stack's flows carried.
type Traffic struct {
	Up, Down atomic.Int64
}

// MaxProcessors bounds the packet-processing goroutines.
const MaxProcessors = 4

// Processors is how many packet-processing goroutines a stack uses here.
func Processors() int {
	return max(1, min(MaxProcessors, runtime.NumCPU()))
}

// SmallDevice reports a 32-bit build, where memory is kept tight.
func SmallDevice() bool {
	return runtime.GOARCH == "arm" || runtime.GOARCH == "386"
}

// Buffer sizes of the TCP connections inside the stack. The stack tunes
// each connection's receive buffer between Min and Max by what it carries
// (moderate receive buffer); Default is where it starts.
type bufferRange struct{ Min, Default, Max int }

func buffers(small bool) (rx, tx bufferRange) {
	if small {
		return bufferRange{4 << 10, 64 << 10, 1 << 20}, bufferRange{4 << 10, 64 << 10, 1 << 20}
	}
	return bufferRange{4 << 10, 256 << 10, 6 << 20}, bufferRange{4 << 10, 256 << 10, 4 << 20}
}

// inFlight bounds the TCP handshakes being dialled at once.
func inFlight(small bool) int {
	if small {
		return 512
	}
	return 2048
}
