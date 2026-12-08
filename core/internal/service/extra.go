package service

import (
	"errors"
	"net"
	"net/http"
	"sync"

	"github.com/armanlife/arman-vpn-client/core/internal/proxy"
)

// Handlers added by the program that hosts the daemon (core/mobile). They
// sit behind the same token check as the rest of the API.
type extraHandler struct {
	pattern string
	fn      http.HandlerFunc
}

var (
	extraMu   sync.Mutex
	extraList []extraHandler
)

// HandleAPI adds a handler to the dashboard API; call it before the
// daemon runs. pattern is a ServeMux pattern such as "GET /api/mobile/x".
func HandleAPI(pattern string, fn http.HandlerFunc) {
	extraMu.Lock()
	defer extraMu.Unlock()
	for i, h := range extraList {
		if h.pattern == pattern {
			extraList[i].fn = fn
			return
		}
	}
	extraList = append(extraList, extraHandler{pattern, fn})
}

func extraHandlers() []extraHandler {
	extraMu.Lock()
	defer extraMu.Unlock()
	return append([]extraHandler(nil), extraList...)
}

// WriteJSON and ReadJSON are the API's own helpers, for HandleAPI handlers.
func WriteJSON(w http.ResponseWriter, status int, v any) { writeJSON(w, status, v) }

func ReadJSON(w http.ResponseWriter, r *http.Request, v any) bool { return readJSON(w, r, v) }

func WriteError(w http.ResponseWriter, status int, message string) { writeError(w, status, message) }

// errNoEngine: the proxy is not running (off, waiting, restarting).
var errNoEngine = &net.OpError{Op: "dial", Net: "tcp", Err: errEngineDown{}}

type errEngineDown struct{}

func (errEngineDown) Error() string { return "the proxy is not running" }

// IsEngineDown reports whether err means the proxy is not running now
// (off, waiting, restarting), so that a caller may wait for it.
func IsEngineDown(err error) bool {
	var down errEngineDown
	return errors.As(err, &down) || errors.Is(err, errProxyNotRunning)
}

// DialTunnel opens a TCP connection to target (host:port) for the phone's
// VPN, in process: the same rules, routing, and list of connections as the
// TUN listener, without a SOCKS5 hop.
func (d *Daemon) DialTunnel(target, client string) (net.Conn, error) {
	engine := d.currentEngine()
	if engine == nil || engine.tunSOCKS == nil {
		return nil, errNoEngine
	}
	return engine.tunSOCKS.Open(target, client)
}

// DialTunnelUDP opens a UDP flow to target for the phone's VPN.
func (d *Daemon) DialTunnelUDP(target, client string) (proxy.UDPTunnel, error) {
	engine := d.currentEngine()
	if engine == nil || engine.tunSOCKS == nil {
		return nil, errNoEngine
	}
	return engine.tunSOCKS.OpenPacket(target, client)
}

// DialShared opens a connection for a device that shares the phone's VPN
// (Wi-Fi or hotspot clients): the proxy's rules apply, not the VPN's port
// rule.
func (d *Daemon) DialShared(target, client string) (net.Conn, error) {
	engine := d.currentEngine()
	if engine == nil || engine.routed == nil {
		return nil, errNoEngine
	}
	return engine.routed.OpenTunnelForClient(target, client)
}

// KeepNoDestinations stops the list of connections from keeping where
// they went (the dashboard's Connections); call it before Run. The phone
// app does, and its log never names a destination either.
func (d *Daemon) KeepNoDestinations() {
	d.mu.Lock()
	d.conns = nil
	d.mu.Unlock()
}
