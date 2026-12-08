//go:build with_gvisor

package wgwarp

import (
	"context"
	"encoding/hex"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"strconv"
	"strings"
	"time"

	"golang.zx2c4.com/wireguard/conn"
	"golang.zx2c4.com/wireguard/device"

	"github.com/armanlife/arman-vpn-client/core/internal/logx"
)

// Available reports whether this build carries WARP in process.
const Available = true

var errNoIPv6 = errors.New("WARP: this tunnel has no IPv6 address")

// MTU of the tunnel: WARP's own.
const MTU = 1280

// Tunnel is a running WireGuard tunnel to WARP.
type Tunnel struct {
	dev      *device.Device
	tun      *netTun
	endpoint netip.AddrPort
}

// OverMTU is the tunnel's MTU inside another tunnel of 1280 bytes:
// WireGuard and the UDP and IP headers take the rest.
const OverMTU = 1200

// Open starts the tunnel to endpoint with the identity's keys.
func Open(id *Identity, endpoint netip.AddrPort, small bool) (*Tunnel, error) {
	return open(id, endpoint, small, conn.NewDefaultBind(), MTU)
}

// OpenOver starts the tunnel with its packets carried by dial's flows
// (WARP inside MASQUE). IPv6 needs more room than is left, so the tunnel
// is IPv4 only.
func OpenOver(id *Identity, endpoint netip.AddrPort, small bool, dial DialUDPFunc) (*Tunnel, error) {
	return open(id, endpoint, small, &overBind{dial: dial}, OverMTU)
}

func open(id *Identity, endpoint netip.AddrPort, small bool, base conn.Bind, mtu int) (*Tunnel, error) {
	private, peer, err := id.keys()
	if err != nil {
		return nil, err
	}
	addrs := id.Addresses()
	if len(addrs) == 0 {
		return nil, errors.New("WARP: the identity has no address")
	}
	t, err := newNetTun(addrs, mtu, small)
	if err != nil {
		return nil, err
	}
	bind := &reservedBind{Bind: base, reserved: id.Reserved()}
	logger := &device.Logger{
		Verbosef: func(string, ...any) {},
		Errorf: func(format string, args ...any) {
			logx.Debug("WARP: %s", fmt.Sprintf(format, args...))
		},
	}
	dev := device.NewDevice(t, bind, logger)
	conf := strings.Join([]string{
		"private_key=" + hex.EncodeToString(private[:]),
		"public_key=" + hex.EncodeToString(peer[:]),
		"endpoint=" + endpoint.String(),
		"persistent_keepalive_interval=25",
		"allowed_ip=0.0.0.0/0",
		"allowed_ip=::/0",
	}, "\n") + "\n"
	if err := dev.IpcSet(conf); err != nil {
		dev.Close()
		return nil, fmt.Errorf("WARP: %w", err)
	}
	if err := dev.Up(); err != nil {
		dev.Close()
		return nil, fmt.Errorf("WARP: %w", err)
	}
	return &Tunnel{dev: dev, tun: t, endpoint: endpoint}, nil
}

// Endpoint is the endpoint the tunnel uses.
func (t *Tunnel) Endpoint() netip.AddrPort { return t.endpoint }

// LastHandshake is when the tunnel last completed a handshake; zero before
// the first.
func (t *Tunnel) LastHandshake() time.Time {
	conf, err := t.dev.IpcGet()
	if err != nil {
		return time.Time{}
	}
	var sec, nsec int64
	for _, line := range strings.Split(conf, "\n") {
		k, v, _ := strings.Cut(line, "=")
		switch k {
		case "last_handshake_time_sec":
			sec, _ = strconv.ParseInt(v, 10, 64)
		case "last_handshake_time_nsec":
			nsec, _ = strconv.ParseInt(v, 10, 64)
		}
	}
	if sec == 0 {
		return time.Time{}
	}
	return time.Unix(sec, nsec)
}

// WaitUp waits for the first handshake.
func (t *Tunnel) WaitUp(ctx context.Context) error {
	tick := time.NewTicker(100 * time.Millisecond)
	defer tick.Stop()
	for {
		if !t.LastHandshake().IsZero() {
			return nil
		}
		select {
		case <-ctx.Done():
			return errors.New("WARP: the endpoint did not answer the handshake")
		case <-tick.C:
		}
	}
}

// DialTCP connects to dst through WARP.
func (t *Tunnel) DialTCP(ctx context.Context, dst netip.AddrPort) (net.Conn, error) {
	return t.tun.dialTCP(ctx, dst)
}

// DialUDP opens a UDP flow to dst through WARP.
func (t *Tunnel) DialUDP(dst netip.AddrPort) (net.Conn, error) {
	return t.tun.dialUDP(dst)
}

// Close ends the tunnel.
func (t *Tunnel) Close() {
	t.dev.Close()
}

// reservedBind writes WARP's reserved bytes into every packet it sends and
// clears them from those it receives, as WARP's own clients do.
type reservedBind struct {
	conn.Bind
	reserved [3]byte
}

func (b *reservedBind) Open(port uint16) ([]conn.ReceiveFunc, uint16, error) {
	fns, actual, err := b.Bind.Open(port)
	if err != nil {
		return nil, 0, err
	}
	wrapped := make([]conn.ReceiveFunc, len(fns))
	for i, fn := range fns {
		wrapped[i] = func(packets [][]byte, sizes []int, eps []conn.Endpoint) (int, error) {
			n, err := fn(packets, sizes, eps)
			for j := 0; j < n; j++ {
				if sizes[j] > 3 {
					packets[j][1], packets[j][2], packets[j][3] = 0, 0, 0
				}
			}
			return n, err
		}
	}
	return wrapped, actual, nil
}

func (b *reservedBind) Send(bufs [][]byte, ep conn.Endpoint) error {
	for _, p := range bufs {
		if len(p) > 3 {
			p[1], p[2], p[3] = b.reserved[0], b.reserved[1], b.reserved[2]
		}
	}
	return b.Bind.Send(bufs, ep)
}
