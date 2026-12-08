package mobile

import (
	"net/http"
	"net/http/httptest"
	"net/url"
	"testing"
)

func TestFetchAllowed(t *testing.T) {
	for raw, want := range map[string]bool{
		"https://github.com/hadidevelop/fast-vpn/releases/download/v3.6.0/FastVPN-3.6.0-arm64-v8a.apk": true,
		"https://objects.githubusercontent.com/github-production-release-asset/1":                      true,
		"https://release-assets.githubusercontent.com/github-production-release-asset/1":               true,
		"https://api.github.com/repos/hadidevelop/fast-vpn/releases/latest":                            true,
		"http://github.com/x":           false,
		"https://github.com:8443/x":     false,
		"https://evil.example/x":        false,
		"https://github.com.evil.com/x": false,
	} {
		u, _ := url.Parse(raw)
		if got := fetchAllowed(u); got != want {
			t.Errorf("%s: %v, want %v", raw, got, want)
		}
	}
}

func TestFetchRefusesOtherHosts(t *testing.T) {
	rec := httptest.NewRecorder()
	handleFetch(rec, httptest.NewRequest("GET", "/api/mobile/fetch?url="+url.QueryEscape("https://example.com/a.apk"), nil))
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("status %d", rec.Code)
	}
	rec = httptest.NewRecorder()
	handleFetch(rec, httptest.NewRequest("GET", "/api/mobile/fetch?url="+url.QueryEscape("https://github.com/a.apk"), nil))
	if rec.Code != http.StatusConflict {
		t.Fatalf("status %d with no VPN, want 409", rec.Code)
	}
}
