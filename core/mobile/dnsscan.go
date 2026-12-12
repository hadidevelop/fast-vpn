package mobile

import (
	"context"
	"encoding/json"
	"net"
	"net/http"
	"sync"
	"sync/atomic"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/dnsscan"
	"github.com/armanlife/arman-vpn-client/core/internal/dnstt"
	"github.com/armanlife/arman-vpn-client/core/internal/logx"
	"github.com/armanlife/arman-vpn-client/core/internal/netstack"
	"github.com/armanlife/arman-vpn-client/core/internal/service"
)

// dnsScanning is set while a resolver scan runs: one at a time.
var dnsScanning atomic.Bool

// dnsScanMax is the most addresses one scan probes.
const dnsScanMax = 8192

func registerDNSScanAPI() {
	// The probes leave from the core, which is outside the VPN (see
	// cfScanDial), so they measure the phone's own network.
	dnstt.ProbeDial = func(ctx context.Context, network, addr string) (net.Conn, error) {
		return cfScanDial(ctx, network, addr)
	}
	service.HandleAPI("POST /api/mobile/dnsscan", handleDNSScan)
}

func dnsParallel() int {
	if netstack.SmallDevice() {
		return 48
	}
	return 96
}

// handleDNSScan probes resolvers: {targets: [lines], seeds: [iran,
// iran_ranges, public], domain, tunnel_only, limit}. targets take
// addresses, resolver URLs, CIDR ranges and a.b.c.x patterns. With a
// domain (the dnstt server's zone) each resolver also gets a dnstt poll.
// The answer is NDJSON like the clean-IP scan: {type: start, total},
// {type: found, result}, {type: progress, done, ok, tunnel, total}, and
// last {type: result, results} sorted tunnel-capable first, then by time.
func handleDNSScan(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Targets    []string `json:"targets"`
		Seeds      []string `json:"seeds"`
		Domain     string   `json:"domain"`
		TunnelOnly bool     `json:"tunnel_only"`
		Limit      int      `json:"limit"`
	}
	if err := readJSON(r, &req); err != nil {
		service.WriteJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
		return
	}
	limit := req.Limit
	if limit <= 0 || limit > dnsScanMax {
		limit = dnsScanMax
	}
	targets := dnsscan.Expand(append(req.Targets, dnsscan.Seeds(req.Seeds)...), limit)
	if len(targets) == 0 {
		service.WriteJSON(w, http.StatusBadRequest, map[string]string{"error": "no resolver to scan"})
		return
	}
	if !dnsScanning.CompareAndSwap(false, true) {
		service.WriteJSON(w, http.StatusConflict, map[string]string{"error": "a scan is already running"})
		return
	}
	defer dnsScanning.Store(false)

	ctx, cancel := context.WithTimeout(r.Context(), 15*time.Minute)
	defer cancel()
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
	emit(map[string]any{"type": "start", "total": len(targets), "tunnel": req.Domain != ""})
	logx.Info("DNS scan: start total=%d tunnel=%t", len(targets), req.Domain != "")
	o := dnsscan.Options{Targets: targets, Domain: req.Domain, Parallel: dnsParallel(), TunnelOnly: req.TunnelOnly}
	var last dnsscan.Progress
	var lastMu sync.Mutex
	res := dnsscan.Scan(ctx, o, func(x dnsscan.Result) {
		emit(map[string]any{"type": "found", "result": x})
	}, func(p dnsscan.Progress) {
		lastMu.Lock()
		last = p
		now := time.Now()
		due := now.Sub(lastP) >= 300*time.Millisecond
		if due {
			lastP = now
		}
		lastMu.Unlock()
		if due {
			emit(map[string]any{"type": "progress", "done": p.Done, "ok": p.OK, "tunnel": p.Tunnel, "total": p.Total})
		}
	})
	lastMu.Lock()
	p := last
	lastMu.Unlock()
	logx.Info("DNS scan: done probed=%d answering=%d tunnel=%d", p.Done, p.OK, p.Tunnel)
	emit(map[string]any{"type": "progress", "done": p.Done, "ok": p.OK, "tunnel": p.Tunnel, "total": len(targets)})
	if res == nil {
		res = []dnsscan.Result{}
	}
	emit(map[string]any{"type": "result", "results": res})
}
