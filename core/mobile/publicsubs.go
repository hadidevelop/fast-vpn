package mobile

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"regexp"
	"strings"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/service"
	"github.com/armanlife/arman-vpn-client/core/internal/signing"
)

// GET /api/mobile/public-subs returns the list of public Xray
// subscriptions published in the repository (public-subs.json on main),
// only when its detached signature (public-subs.json.sig, made by
// tools/sign with the update key) checks out against signing.Key, the
// same key and check as the desktop updates. Anything else (no key in this
// build, no signature, a wrong one, a malformed list) is an error, and the
// app keeps its built-in list.
const (
	publicSubsURL    = "https://raw.githubusercontent.com/hadidevelop/fast-vpn/main/public-subs.json"
	publicSubsSigURL = publicSubsURL + ".sig"
	publicSubsMax    = 64 << 10
	publicSubsCount  = 20
)

// PublicSub is one entry of the signed list.
type PublicSub struct {
	ID   string `json:"id"`
	Name string `json:"name"`
	URL  string `json:"url"`
}

// PublicSubList is public-subs.json. Version only grows; the app refuses
// an older list than one it has accepted (no rollback to a signed but
// outdated list).
type PublicSubList struct {
	Version int         `json:"version"`
	Subs    []PublicSub `json:"subs"`
}

var publicSubID = regexp.MustCompile(`^[a-z0-9_]{1,40}$`)

// parsePublicSubs checks data against sig and then the list itself.
func parsePublicSubs(data, sig []byte) (*PublicSubList, error) {
	if err := signing.Verify(data, sig); err != nil {
		return nil, err
	}
	return checkPublicSubs(data)
}

// checkPublicSubs reads and checks a list whose signature is good.
func checkPublicSubs(data []byte) (*PublicSubList, error) {
	var l PublicSubList
	if err := json.Unmarshal(data, &l); err != nil {
		return nil, fmt.Errorf("the list is unreadable: %w", err)
	}
	if l.Version < 1 {
		return nil, errors.New("the list has no version")
	}
	if len(l.Subs) == 0 || len(l.Subs) > publicSubsCount {
		return nil, fmt.Errorf("the list has %d entries", len(l.Subs))
	}
	seen := map[string]bool{}
	for _, s := range l.Subs {
		if !publicSubID.MatchString(s.ID) || seen[s.ID] {
			return nil, fmt.Errorf("bad id %q", s.ID)
		}
		seen[s.ID] = true
		if s.Name == "" || len(s.Name) > 80 || strings.ContainsAny(s.Name, "\r\n") {
			return nil, fmt.Errorf("bad name for %s", s.ID)
		}
		u, err := url.Parse(s.URL)
		if err != nil || u.Scheme != "https" || u.Host == "" || u.User != nil || len(s.URL) > 2048 {
			return nil, fmt.Errorf("bad address for %s", s.ID)
		}
	}
	return &l, nil
}

// publicSubsDial reaches GitHub: through the VPN when it is up (the app
// is left out of its own VPN), else directly. Tests replace it.
var publicSubsDial = func(ctx context.Context, addr string) (net.Conn, error) {
	c, err := dialShared(ctx, addr, "update")
	if err == nil || !errors.Is(err, errNoVPN) {
		return c, err
	}
	var d net.Dialer
	return d.DialContext(ctx, "tcp", addr)
}

var publicSubsFetchURL, publicSubsFetchSigURL = publicSubsURL, publicSubsSigURL

func publicSubsGet(ctx context.Context, c *http.Client, u string) ([]byte, error) {
	req, err := http.NewRequestWithContext(ctx, "GET", u, nil)
	if err != nil {
		return nil, err
	}
	res, err := c.Do(req)
	if err != nil {
		return nil, err
	}
	defer res.Body.Close()
	if res.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("%s: HTTP %d", u, res.StatusCode)
	}
	b, err := io.ReadAll(io.LimitReader(res.Body, publicSubsMax+1))
	if err != nil {
		return nil, err
	}
	if len(b) > publicSubsMax {
		return nil, errors.New("the list is too big")
	}
	return b, nil
}

func fetchPublicSubs(ctx context.Context) (*PublicSubList, error) {
	return fetchPublicSubsWith(ctx, http.DefaultTransport.(*http.Transport))
}

func fetchPublicSubsWith(ctx context.Context, base *http.Transport) (*PublicSubList, error) {
	if !signing.Available() {
		return nil, signing.ErrNoKey
	}
	tr := base.Clone()
	tr.Proxy = nil
	tr.DialContext = func(ctx context.Context, _, addr string) (net.Conn, error) { return publicSubsDial(ctx, addr) }
	c := &http.Client{
		Transport: tr,
		Timeout:   30 * time.Second,
		CheckRedirect: func(*http.Request, []*http.Request) error {
			return errors.New("redirects are not followed")
		},
	}
	data, err := publicSubsGet(ctx, c, publicSubsFetchURL)
	if err != nil {
		return nil, err
	}
	sig, err := publicSubsGet(ctx, c, publicSubsFetchSigURL)
	if err != nil {
		return nil, fmt.Errorf("no signature: %w", err)
	}
	return parsePublicSubs(data, sig)
}

func handlePublicSubs(w http.ResponseWriter, r *http.Request) {
	ctx, cancel := context.WithTimeout(r.Context(), 40*time.Second)
	defer cancel()
	l, err := fetchPublicSubs(ctx)
	if err != nil {
		service.WriteJSON(w, http.StatusOK, map[string]any{"ok": false, "error": err.Error()})
		return
	}
	service.WriteJSON(w, http.StatusOK, map[string]any{"ok": true, "version": l.Version, "subs": l.Subs})
}
