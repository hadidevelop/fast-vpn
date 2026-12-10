package mobile

import (
	"context"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/masque"
	"github.com/armanlife/arman-vpn-client/core/internal/npv"
	"github.com/armanlife/arman-vpn-client/core/internal/psiphon"
	"github.com/armanlife/arman-vpn-client/core/internal/service"
	"github.com/armanlife/arman-vpn-client/core/internal/tor"
	"github.com/armanlife/arman-vpn-client/core/internal/xray"
)

func registerModesAPI() {
	service.HandleAPI("GET /api/mobile/modes", func(w http.ResponseWriter, r *http.Request) {
		service.WriteJSON(w, http.StatusOK, map[string]bool{
			"tor": tor.Available(), "xray": xray.Available(), "psiphon": psiphon.Available(),
			"dnstt": true, "ssh": true,
		})
	})
	service.HandleAPI("POST /api/mobile/xray/parse", handleXrayParse)
	service.HandleAPI("POST /api/mobile/xray/fetch", handleXrayFetch)
	service.HandleAPI("POST /api/mobile/xray/test", handleXrayTest)
	service.HandleAPI("POST /api/mobile/xray/ping", handleXrayPing)
	service.HandleAPI("GET /api/mobile/exit", handleExit)
	service.HandleAPI("GET /api/mobile/leak", handleLeak)
	service.HandleAPI("GET /api/mobile/fetch", handleFetch)
	service.HandleAPI("GET /api/mobile/tor", handleTorStatus)
	service.HandleAPI("POST /api/mobile/tor/bridges", handleTorBridges)
}

func readJSON(r *http.Request, v any) error {
	return json.NewDecoder(io.LimitReader(r.Body, 8<<20)).Decode(v)
}

type parsedReply struct {
	Configs []xray.Config `json:"configs"`
	Skipped int           `json:"skipped"`
	Error   string        `json:"error,omitempty"`
}

func handleXrayParse(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Text string `json:"text"`
	}
	if err := readJSON(r, &req); err != nil {
		service.WriteJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
		return
	}
	if npv.LooksLike(req.Text) {
		cs, err := npv.Parse(req.Text)
		rep := parsedReply{Configs: cs}
		if err != nil {
			rep.Error = err.Error()
		}
		if rep.Configs == nil {
			rep.Configs = []xray.Config{}
		}
		service.WriteJSON(w, http.StatusOK, rep)
		return
	}
	cs, skipped := xray.ParseList(req.Text)
	if cs == nil {
		cs = []xray.Config{}
	}
	service.WriteJSON(w, http.StatusOK, parsedReply{Configs: cs, Skipped: skipped})
}

func handleXrayFetch(w http.ResponseWriter, r *http.Request) {
	var req struct {
		URL string `json:"url"`
	}
	// HTTPS only: a subscription read in clear can be changed on the way.
	if err := readJSON(r, &req); err != nil || !strings.HasPrefix(strings.ToLower(req.URL), "https://") || len(req.URL) > 2048 {
		service.WriteJSON(w, http.StatusBadRequest, map[string]string{"error": "the subscription must be an https address"})
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 60*time.Second)
	defer cancel()
	pc := pathClient()
	defer pc.CloseIdleConnections()
	cs, skipped, err := xray.Fetch(ctx, pc, req.URL)
	if err != nil {
		// Directly when the path did not work.
		cs, skipped, err = xray.Fetch(ctx, &http.Client{Timeout: 40 * time.Second}, req.URL)
	}
	if err != nil && currentVPN() == nil {
		// The subscription's own address is often filtered (freesocks.org
		// and its mirrors, t.me/patt_channel_x/250): with the VPN off it
		// is fetched once more through a MASQUE tunnel opened for it.
		if mcs, mskipped, merr := fetchOverMasque(ctx, req.URL); merr == nil {
			cs, skipped, err = mcs, mskipped, nil
		}
	}
	rep := parsedReply{Configs: cs, Skipped: skipped}
	if err != nil {
		rep.Error = err.Error()
	}
	if rep.Configs == nil {
		rep.Configs = []xray.Config{}
	}
	service.WriteJSON(w, http.StatusOK, rep)
}

func handleXrayTest(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Configs  []string `json:"configs"`
		Fragment string   `json:"fragment"`
	}
	if err := readJSON(r, &req); err != nil {
		service.WriteJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
		return
	}
	var cs []xray.Config
	var idx []int
	for i, l := range req.Configs {
		if c, err := xray.Parse(l); err == nil && len(cs) < 40 {
			if req.Fragment != "" {
				xray.ApplyFragment(&c, xray.ParseFragmentVariant(req.Fragment))
			}
			cs = append(cs, c)
			idx = append(idx, i)
		}
	}
	if len(cs) == 0 {
		service.WriteJSON(w, http.StatusOK, map[string]any{"results": []any{}, "error": "no usable config"})
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 40*time.Second)
	defer cancel()
	res, err := xray.Test(ctx, xrayDir(), cs, xrayTestEach)
	if err != nil {
		service.WriteJSON(w, http.StatusOK, map[string]any{"results": []any{}, "error": err.Error()})
		return
	}
	for i := range res {
		res[i].Index = idx[res[i].Index]
	}
	service.WriteJSON(w, http.StatusOK, map[string]any{"results": res})
}

// xrayPingMax bounds one ping: the app keeps at most 400 configs.
const xrayPingMax = 400

// handleXrayPing measures the real delay of every config the app sends
// (xray.Ping: bounded Xrays and probes, each within xray.DefaultPing.Each).
// With stream the answer is NDJSON as it goes: {type: start, indexes} (the
// configs measured, in order), {type: config, result} for each as it
// finishes, a config that cannot be read at once as failed, and last
// {type: result, results} fastest first. Without it only {results}.
// Closing the connection stops the ping and its Xrays.
func handleXrayPing(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Configs []string `json:"configs"`
		Stream  bool     `json:"stream"`
		// Fragment as in xrayReq: the ping measures what a connect uses.
		Fragment string `json:"fragment"`
	}
	if err := readJSON(r, &req); err != nil {
		service.WriteJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
		return
	}
	if !xray.Available() {
		service.WriteJSON(w, http.StatusConflict, map[string]string{"error": "Xray is not in this build"})
		return
	}
	if len(req.Configs) > xrayPingMax {
		req.Configs = req.Configs[:xrayPingMax]
	}
	ctx, cancel := context.WithCancel(r.Context())
	defer cancel()
	var (
		cs      []xray.Config
		idx     []int
		bad     []xray.Result
		emitMu  sync.Mutex
		encoder = json.NewEncoder(w)
	)
	for i, l := range req.Configs {
		c, err := xray.Parse(l)
		if err != nil {
			bad = append(bad, xray.Result{Index: i, MS: -1, Error: "unusable config"})
			continue
		}
		if req.Fragment != "" {
			xray.ApplyFragment(&c, xray.ParseFragmentVariant(req.Fragment))
		}
		cs = append(cs, c)
		idx = append(idx, i)
	}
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
	if req.Stream {
		w.Header().Set("Content-Type", "application/x-ndjson")
		w.Header().Set("Cache-Control", "no-store")
		w.WriteHeader(http.StatusOK)
		emit(map[string]any{"type": "start", "indexes": idx})
		for _, b := range bad {
			emit(map[string]any{"type": "config", "result": b})
		}
	}
	res := xray.Ping(ctx, xrayDir(), cs, xray.DefaultPing, func(x xray.Result) {
		if req.Stream {
			x.Index = idx[x.Index]
			emit(map[string]any{"type": "config", "result": x})
		}
	})
	for i := range res {
		res[i].Index = idx[res[i].Index]
	}
	res = append(res, bad...)
	if req.Stream {
		emit(map[string]any{"type": "result", "results": res})
		return
	}
	service.WriteJSON(w, http.StatusOK, map[string]any{"results": res})
}

func handleTorStatus(w http.ResponseWriter, r *http.Request) {
	rep := map[string]any{"available": tor.Available(), "fetched": len(fetchedBridges())}
	if s := currentVPN(); s != nil && s.mode == ModeTor {
		if p, ok := s.currentPath().(*torPath); ok {
			pr, sum, t := p.c.Progress()
			rep["progress"], rep["summary"], rep["transport"] = pr, sum, t
		}
	}
	service.WriteJSON(w, http.StatusOK, rep)
}

func handleTorBridges(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Country string `json:"country"`
	}
	_ = readJSON(r, &req)
	if req.Country == "" {
		req.Country = "ir"
	}
	ctx, cancel := context.WithTimeout(r.Context(), 60*time.Second)
	defer cancel()
	pc := pathClient()
	defer pc.CloseIdleConnections()
	lines, err := tor.FetchBridges(ctx, pc, req.Country)
	if err != nil {
		lines, err = tor.FetchBridges(ctx, &http.Client{Timeout: 40 * time.Second}, req.Country)
	}
	if err != nil {
		service.WriteJSON(w, http.StatusOK, map[string]any{"error": err.Error(), "fetched": len(fetchedBridges())})
		return
	}
	dir := filepath.Join(runDir, "tor")
	_ = os.MkdirAll(dir, 0o700)
	_ = os.WriteFile(filepath.Join(dir, "fetched.txt"), []byte(strings.Join(lines, "\n")+"\n"), 0o600)
	service.WriteJSON(w, http.StatusOK, map[string]any{"fetched": len(lines)})
}

// fetchOverMasque downloads a subscription through MASQUE (WARP over
// HTTP/2 with a whitelisted name), the tunnel opened for it and closed
// after unless it was up already.
func fetchOverMasque(ctx context.Context, url string) ([]xray.Config, int, error) {
	e := masqueFor(runDir)
	opened := false
	if e.Tunnel() == nil {
		mctx, cancel := context.WithTimeout(ctx, 30*time.Second)
		h2, _ := masque.AutoAttempts(e.Options().SNI)
		err := e.ConnectEach(mctx, h2, 10*time.Second)
		cancel()
		if err != nil {
			e.Close()
			return nil, 0, err
		}
		opened = true
	}
	defer func() {
		// A VPN that started meanwhile keeps the tunnel.
		if opened && currentVPN() == nil {
			e.Close()
		}
	}()
	tr := &http.Transport{
		DialContext: func(ctx context.Context, _, addr string) (net.Conn, error) {
			t := e.Tunnel()
			if t == nil {
				return nil, errTunnelDown
			}
			return tunnelDial(ctx, t, addr)
		},
		ForceAttemptHTTP2:   true,
		TLSHandshakeTimeout: 15 * time.Second,
	}
	defer tr.CloseIdleConnections()
	return xray.Fetch(ctx, &http.Client{Transport: tr, Timeout: 40 * time.Second}, url)
}
