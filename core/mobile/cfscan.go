package mobile

import (
	"context"
	"crypto/x509"
	"encoding/json"
	"net"
	"net/http"
	"sync"
	"sync/atomic"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/cfscan"
	"github.com/armanlife/arman-vpn-client/core/internal/logx"
	"github.com/armanlife/arman-vpn-client/core/internal/netstack"
	"github.com/armanlife/arman-vpn-client/core/internal/service"
)

// cfScanning is set while a clean-IP scan runs: one at a time.
var cfScanning atomic.Bool

// cfScanDial reaches the internet directly. The app leaves its own package
// out of the VPN (FastVpnService.excludeSelf), so the core's sockets never
// enter the tunnel: the scan measures the user's own network whether the
// VPN is on or off. Tests replace it.
var cfScanDial = func(ctx context.Context, network, addr string) (net.Conn, error) {
	d := net.Dialer{KeepAlive: -1}
	return d.DialContext(ctx, network, addr)
}

// cfScanRoots verifies the edge's certificate; nil is the system's
// (Android's, through useAndroidRoots). Tests replace it.
var cfScanRoots *x509.CertPool

// cfScanTop is how many working addresses the final answer carries.
const cfScanTop = 100

func registerCFScanAPI() {
	service.HandleAPI("POST /api/mobile/cfscan", handleCFScan)
	service.HandleAPI("POST /api/mobile/cfscan/inspect", handleCFInspect)
	service.HandleAPI("POST /api/mobile/cfscan/apply", handleCFApply)
}

func cfParallel() int {
	// The Galaxy A04s class (3 GB, 8 slow cores) copes with 24 handshakes
	// at a time; 32-bit builds get fewer.
	if netstack.SmallDevice() {
		return 12
	}
	return 24
}

// handleCFScan scans Cloudflare's ranges for addresses this network
// reaches (cfscan.Scan). The request names a config (link: its SNI and
// port are used) or an sni, and may give ports, ipv6 and limit (how many
// address:port pairs). The answer is NDJSON as it goes: {type: start,
// total, sni, ports}, {type: ip, result} for each working address,
// {type: progress, done, ok, total} at most every 300 ms, and last
// {type: result, results} (the fastest cfScanTop). Closing the connection
// stops the scan.
func handleCFScan(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Link  string `json:"link"`
		SNI   string `json:"sni"`
		Ports []int  `json:"ports"`
		IPv6  bool   `json:"ipv6"`
		Limit int    `json:"limit"`
		Trace *bool  `json:"trace"`
	}
	if err := readJSON(r, &req); err != nil {
		service.WriteJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
		return
	}
	sni := req.SNI
	if req.Link != "" {
		c, err := cfscan.Inspect(req.Link)
		if err != nil {
			service.WriteJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
			return
		}
		sni = c.SNI
		if len(req.Ports) == 0 && cfscan.HTTPSPort(c.Port) {
			req.Ports = []int{c.Port}
		}
	}
	if !cfScanning.CompareAndSwap(false, true) {
		service.WriteJSON(w, http.StatusConflict, map[string]string{"error": "a scan is already running"})
		return
	}
	defer cfScanning.Store(false)

	ctx, cancel := context.WithTimeout(r.Context(), 20*time.Minute)
	defer cancel()
	opt := cfscan.Options{
		SNI: sni, Ports: req.Ports, IPv6: req.IPv6, Limit: req.Limit,
		Parallel: cfParallel(), Dial: cfScanDial, Roots: cfScanRoots, NoTrace: req.Trace != nil && !*req.Trace,
	}
	total := len(cfscan.Candidates(opt))
	var (
		emitMu  sync.Mutex
		encoder = json.NewEncoder(w)
		lastP   time.Time
	)
	emit := func(v any) {
		emitMu.Lock()
		defer emitMu.Unlock()
		if ctx.Err() != nil {
			return
		}
		if encoder.Encode(v) != nil {
			cancel()
			return
		}
		if f, ok := w.(http.Flusher); ok {
			f.Flush()
		}
	}
	w.Header().Set("Content-Type", "application/x-ndjson")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(http.StatusOK)
	shownSNI := sni
	if shownSNI == "" {
		shownSNI = cfscan.DefaultSNI
	}
	ports := req.Ports
	if len(ports) == 0 {
		ports = []int{443}
	}
	emit(map[string]any{"type": "start", "total": total, "sni": shownSNI, "ports": ports})
	logx.Info("CF scan: start total=%d ports=%v ipv6=%t", total, ports, req.IPv6)
	var last cfscan.Progress
	res := cfscan.Scan(ctx, opt, func(x cfscan.Result) {
		if x.MS > 0 {
			emit(map[string]any{"type": "ip", "result": x})
		}
	}, func(p cfscan.Progress) {
		last = p
		if now := time.Now(); now.Sub(lastP) >= 300*time.Millisecond {
			lastP = now
			emit(map[string]any{"type": "progress", "done": p.Done, "ok": p.OK, "total": p.Total})
		}
	})
	logx.Info("CF scan: done probed=%d working=%d", last.Done, len(res))
	emit(map[string]any{"type": "progress", "done": last.Done, "ok": last.OK, "total": total})
	if len(res) > cfScanTop {
		res = res[:cfScanTop]
	}
	if res == nil {
		res = []cfscan.Result{}
	}
	emit(map[string]any{"type": "result", "results": res})
}

// handleCFInspect says, for each link, whether a clean IP can carry it:
// {configs: [{index, ok, sni, host, port, error}]}.
func handleCFInspect(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Links []string `json:"links"`
	}
	if err := readJSON(r, &req); err != nil {
		service.WriteJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
		return
	}
	type item struct {
		Index int `json:"index"`
		OK    bool `json:"ok"`
		cfscan.CDN
		Error string `json:"error,omitempty"`
	}
	out := make([]item, 0, len(req.Links))
	for i, l := range req.Links {
		if i >= xrayPingMax {
			break
		}
		c, err := cfscan.Inspect(l)
		it := item{Index: i, OK: err == nil, CDN: c}
		if err != nil {
			it.Error = err.Error()
		}
		out = append(out, it)
	}
	service.WriteJSON(w, http.StatusOK, map[string]any{"configs": out})
}

// handleCFApply copies a config once per address, the address replaced
// and its SNI and Host kept: {link, ips: [{ip, port}], suffix} answers
// {links}.
func handleCFApply(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Link string `json:"link"`
		IPs  []struct {
			IP   string `json:"ip"`
			Port int    `json:"port"`
		} `json:"ips"`
		Suffix string `json:"suffix"`
	}
	if err := readJSON(r, &req); err != nil {
		service.WriteJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
		return
	}
	if len(req.IPs) > 20 {
		req.IPs = req.IPs[:20]
	}
	links := []string{}
	for _, a := range req.IPs {
		suffix := req.Suffix
		if suffix == "" {
			suffix = "· " + a.IP
		}
		l, err := cfscan.Rewrite(req.Link, a.IP, a.Port, suffix)
		if err != nil {
			service.WriteJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
			return
		}
		links = append(links, l)
	}
	service.WriteJSON(w, http.StatusOK, map[string]any{"links": links})
}
