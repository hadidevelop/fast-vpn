package mobile

import (
	"context"
	"errors"
	"net"
	"net/http"
	"net/url"
	"strings"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/service"
)

// GET /api/mobile/fetch?url=... downloads a file of the app's own release
// through the VPN, for the in-app updater: the app is left out of its own
// VPN, so on a network that slows or filters GitHub's download hosts its
// own requests would go around the tunnel. Only HTTPS to GitHub's release
// hosts, redirects included; a Range header is passed on and the answer's
// status, length and range come back as they are, so the app resumes. The
// app checks the file's SHA-256 and signature itself.
var fetchHosts = map[string]bool{
	"api.github.com":                        true,
	"github.com":                            true,
	"objects.githubusercontent.com":         true,
	"release-assets.githubusercontent.com":  true,
	"github-releases.githubusercontent.com": true,
}

func fetchAllowed(u *url.URL) bool {
	return u != nil && u.Scheme == "https" && fetchHosts[strings.ToLower(u.Hostname())] && (u.Port() == "" || u.Port() == "443")
}

// fetchDial reaches the internet for fetch; tests replace it.
var fetchDial = func(ctx context.Context, addr string) (net.Conn, error) {
	return dialShared(ctx, addr, "update")
}

func fetchClient() *http.Client {
	tr := http.DefaultTransport.(*http.Transport).Clone()
	tr.Proxy = nil
	tr.DialContext = func(ctx context.Context, _, addr string) (net.Conn, error) { return fetchDial(ctx, addr) }
	tr.ResponseHeaderTimeout = 30 * time.Second
	return &http.Client{
		Transport: tr,
		CheckRedirect: func(req *http.Request, via []*http.Request) error {
			if len(via) >= 6 {
				return errors.New("too many redirects")
			}
			if !fetchAllowed(req.URL) {
				return errors.New("redirected outside GitHub's release hosts")
			}
			return nil
		},
	}
}

func handleFetch(w http.ResponseWriter, r *http.Request) {
	u, err := url.Parse(r.URL.Query().Get("url"))
	if err != nil || !fetchAllowed(u) {
		service.WriteJSON(w, http.StatusBadRequest, map[string]string{"error": "only GitHub release downloads over HTTPS"})
		return
	}
	wctx, cancel := context.WithTimeout(r.Context(), 15*time.Second)
	_, err = sharedSession(wctx)
	cancel()
	if err != nil {
		service.WriteJSON(w, http.StatusConflict, map[string]string{"error": err.Error()})
		return
	}
	req, err := http.NewRequestWithContext(r.Context(), http.MethodGet, u.String(), nil)
	if err != nil {
		service.WriteJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
		return
	}
	for _, h := range []string{"Range", "Accept", "User-Agent", "If-Range"} {
		if v := r.Header.Get(h); v != "" {
			req.Header.Set(h, v)
		}
	}
	// The bytes as they are, so lengths and ranges stay true.
	req.Header.Set("Accept-Encoding", "identity")
	client := fetchClient()
	// A Transport per request: its kept connections (and their reader
	// goroutines) would otherwise wait for IdleConnTimeout after each
	// download chunk.
	defer client.CloseIdleConnections()
	resp, err := client.Do(req)
	if err != nil {
		service.WriteJSON(w, http.StatusBadGateway, map[string]string{"error": err.Error()})
		return
	}
	defer resp.Body.Close()
	for _, h := range []string{"Content-Length", "Content-Range", "Content-Type", "Accept-Ranges", "ETag", "Last-Modified"} {
		if v := resp.Header.Get(h); v != "" {
			w.Header().Set(h, v)
		}
	}
	w.WriteHeader(resp.StatusCode)
	buf := make([]byte, 64<<10)
	f, _ := w.(http.Flusher)
	for {
		n, rerr := resp.Body.Read(buf)
		if n > 0 {
			if _, werr := w.Write(buf[:n]); werr != nil {
				return
			}
			if f != nil {
				f.Flush()
			}
		}
		if rerr != nil {
			// At EOF the file is whole; on an error the app sees a short
			// body and resumes from what it has.
			return
		}
	}
}
