package mobile

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"time"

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
	if err := readJSON(r, &req); err != nil || !(strings.HasPrefix(req.URL, "https://") || strings.HasPrefix(req.URL, "http://")) {
		service.WriteJSON(w, http.StatusBadRequest, map[string]string{"error": "the subscription must be an http(s) address"})
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 60*time.Second)
	defer cancel()
	cs, skipped, err := xray.Fetch(ctx, pathClient(), req.URL)
	if err != nil {
		// Directly when the path did not work.
		cs, skipped, err = xray.Fetch(ctx, &http.Client{Timeout: 40 * time.Second}, req.URL)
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
		Configs []string `json:"configs"`
	}
	if err := readJSON(r, &req); err != nil {
		service.WriteJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
		return
	}
	var cs []xray.Config
	var idx []int
	for i, l := range req.Configs {
		if c, err := xray.Parse(l); err == nil && len(cs) < 40 {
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
	lines, err := tor.FetchBridges(ctx, pathClient(), req.Country)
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
