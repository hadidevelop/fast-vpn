package mobile

import (
	"bufio"
	"context"
	"crypto/x509"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"strings"
	"testing"
)

func TestCFScanStream(t *testing.T) {
	edge := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		fmt.Fprint(w, "colo=IST\n")
	}))
	defer edge.Close()
	roots := x509.NewCertPool()
	roots.AddCert(edge.Certificate())
	oldDial, oldRoots := cfScanDial, cfScanRoots
	defer func() { cfScanDial, cfScanRoots = oldDial, oldRoots }()
	cfScanRoots = roots
	cfScanDial = func(ctx context.Context, network, addr string) (net.Conn, error) {
		ap := netip.MustParseAddrPort(addr)
		if ap.Port() != 8443 {
			t.Errorf("dialled port %d, want the config's 8443", ap.Port())
		}
		if ap.Addr().As4()[2]%2 == 0 {
			return nil, fmt.Errorf("refused")
		}
		var d net.Dialer
		return d.DialContext(ctx, network, edge.Listener.Addr().String())
	}
	link := "vless://b831381d-6324-4d53-ad4f-8cda48b30811@example.com:8443?type=ws&security=tls&path=%2F#v"
	body := fmt.Sprintf(`{"link":%q,"limit":40}`, link)
	rec := httptest.NewRecorder()
	handleCFScan(rec, httptest.NewRequest("POST", "/api/mobile/cfscan", strings.NewReader(body)))
	if rec.Code != 200 || !strings.Contains(rec.Header().Get("Content-Type"), "ndjson") {
		t.Fatalf("status %d %s", rec.Code, rec.Body.String())
	}
	var types []string
	var ips, final int
	sc := bufio.NewScanner(rec.Body)
	for sc.Scan() {
		var ev struct {
			Type    string           `json:"type"`
			Total   int              `json:"total"`
			SNI     string           `json:"sni"`
			Results []map[string]any `json:"results"`
		}
		if err := json.Unmarshal(sc.Bytes(), &ev); err != nil {
			t.Fatal(err)
		}
		types = append(types, ev.Type)
		switch ev.Type {
		case "start":
			if ev.Total != 40 || ev.SNI != "example.com" {
				t.Fatalf("start %s", sc.Text())
			}
		case "ip":
			ips++
		case "result":
			final = len(ev.Results)
		}
	}
	if types[0] != "start" || types[len(types)-1] != "result" || ips == 0 || final != ips {
		t.Fatalf("events %v ips %d final %d", types, ips, final)
	}
	if cfScanning.Load() {
		t.Fatal("still marked running")
	}
}

func TestCFScanRefusesSecondAndNonCDN(t *testing.T) {
	rec := httptest.NewRecorder()
	handleCFScan(rec, httptest.NewRequest("POST", "/", strings.NewReader(`{"link":"ss://YWVzLTI1Ni1nY206cGFzcw@1.2.3.4:8388#s"}`)))
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("non-CDN config: %d", rec.Code)
	}
	cfScanning.Store(true)
	defer cfScanning.Store(false)
	rec = httptest.NewRecorder()
	handleCFScan(rec, httptest.NewRequest("POST", "/", strings.NewReader(`{}`)))
	if rec.Code != http.StatusConflict {
		t.Fatalf("second scan: %d", rec.Code)
	}
}

func TestCFInspectAndApply(t *testing.T) {
	link := "trojan://pass@t.example.net:443?type=grpc&serviceName=g#t"
	rec := httptest.NewRecorder()
	handleCFInspect(rec, httptest.NewRequest("POST", "/", strings.NewReader(fmt.Sprintf(`{"links":[%q,"ss://x@1.2.3.4:1#s"]}`, link))))
	var ins struct {
		Configs []struct {
			OK  bool   `json:"ok"`
			SNI string `json:"sni"`
		} `json:"configs"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &ins); err != nil || len(ins.Configs) != 2 || !ins.Configs[0].OK || ins.Configs[1].OK || ins.Configs[0].SNI != "t.example.net" {
		t.Fatalf("inspect %s", rec.Body.String())
	}
	rec = httptest.NewRecorder()
	handleCFApply(rec, httptest.NewRequest("POST", "/", strings.NewReader(fmt.Sprintf(`{"link":%q,"ips":[{"ip":"104.17.1.2","port":2053},{"ip":"172.67.9.9"}]}`, link))))
	var ap struct {
		Links []string `json:"links"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &ap); err != nil || len(ap.Links) != 2 {
		t.Fatalf("apply %s", rec.Body.String())
	}
	if !strings.Contains(ap.Links[0], "@104.17.1.2:2053?") || !strings.Contains(ap.Links[0], "sni=t.example.net") || !strings.Contains(ap.Links[1], "@172.67.9.9:443?") {
		t.Fatalf("links %v", ap.Links)
	}
}
