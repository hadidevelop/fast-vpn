//go:build with_gvisor

package awg

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"strconv"
	"strings"
	"time"

	"github.com/amnezia-vpn/amneziawg-go/conn"
	"github.com/amnezia-vpn/amneziawg-go/device"

	"github.com/armanlife/arman-vpn-client/core/internal/logx"
)

// Available reports whether this build carries AmneziaWG.
const Available = true

var errNoIPv6 = errors.New("AmneziaWG: this tunnel has no IPv6 address")

// MTU is used when the config sets none; OverMTU inside another tunnel.
const (
	MTU     = 1280
	OverMTU = 1200
)

// Tunnel is a running AmneziaWG tunnel.
type Tunnel struct {
	dev      *device.Device
	tun      *netTun
	endpoint netip.AddrPort
}

// Open starts the tunnel over the phone's network.
func Open(c *Config, endpoint netip.AddrPort, small bool) (*Tunnel, error) {
	mtu := c.MTU
	if mtu <= 0 || mtu > 1420 {
		mtu = MTU
	}
	return open(c, endpoint, small, conn.NewDefaultBind(), mtu)
}

// OpenOver starts the tunnel with its packets carried by dial's UDP flows
// (AmneziaWG inside MASQUE or WARP).
func OpenOver(c *Config, endpoint netip.AddrPort, small bool, dial DialUDPFunc) (*Tunnel, error) {
	mtu := c.MTU
	if mtu <= 0 || mtu > OverMTU {
		mtu = OverMTU
	}
	return open(c, endpoint, small, &overBind{dial: dial}, mtu)
}

func open(c *Config, endpoint netip.AddrPort, small bool, bind conn.Bind, mtu int) (*Tunnel, error) {
	var addrs []netip.Addr
	for _, p := range c.Addresses {
		addrs = append(addrs, p.Addr())
	}
	t, err := newNetTun(addrs, mtu, small)
	if err != nil {
		return nil, err
	}
	logger := &device.Logger{
		Verbosef: func(string, ...any) {},
		Errorf: func(format string, args ...any) {
			logx.Debug("AmneziaWG: %s", fmt.Sprintf(format, args...))
		},
	}
	dev := device.NewDevice(t, bind, logger)
	if err := dev.IpcSet(c.UAPI(endpoint)); err != nil {
		dev.Close()
		return nil, fmt.Errorf("AmneziaWG: %w", err)
	}
	if err := dev.Up(); err != nil {
		dev.Close()
		return nil, fmt.Errorf("AmneziaWG: %w", err)
	}
	return &Tunnel{dev: dev, tun: t, endpoint: endpoint}, nil
}

// Endpoint is the server the tunnel uses.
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
			return errors.New("AmneziaWG: the server did not answer the handshake")
		case <-tick.C:
		}
	}
}

// DialTCP connects to dst through the tunnel.
func (t *Tunnel) DialTCP(ctx context.Context, dst netip.AddrPort) (net.Conn, error) {
	return t.tun.dialTCP(ctx, dst)
}

// DialUDP opens a UDP flow to dst through the tunnel.
func (t *Tunnel) DialUDP(dst netip.AddrPort) (net.Conn, error) {
	return t.tun.dialUDP(dst)
}

// Close ends the tunnel.
func (t *Tunnel) Close() {
	t.dev.Close()
}
