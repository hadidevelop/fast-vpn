package mobile

import (
	"context"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strconv"
	"testing"
)

func TestSpeedTest(t *testing.T) {
	var upGot int64
	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/__down":
			n, _ := strconv.Atoi(r.URL.Query().Get("bytes"))
			w.Header().Set("Content-Length", strconv.Itoa(n))
			_, _ = w.Write(make([]byte, n))
		case "/__up":
			upGot, _ = io.Copy(io.Discard, r.Body)
		}
	}))
	defer srv.Close()
	oldD, oldU, oldDial, oldTr := speedDownURL, speedUpURL, speedDial, speedTransport
	t.Cleanup(func() { speedDownURL, speedUpURL, speedDial, speedTransport = oldD, oldU, oldDial, oldTr })
	speedDownURL, speedUpURL = srv.URL+"/__down?bytes=", srv.URL+"/__up"
	speedDial = func(ctx context.Context, addr string) (net.Conn, error) {
		var d net.Dialer
		return d.DialContext(ctx, "tcp", addr)
	}
	speedTransport = func() *http.Transport { return srv.Client().Transport.(*http.Transport).Clone() }
	r := speedTest(context.Background())
	if !r.OK || r.PingMS <= 0 || r.DownMbps <= 0 || r.UpMbps <= 0 {
		t.Fatalf("%+v", r)
	}
	if upGot != speedUpBytes || r.DownMB != float64(speedDownBytes>>20) {
		t.Fatalf("up %d, %+v", upGot, r)
	}
}

func TestSpeedTestNeedsVPN(t *testing.T) {
	if currentVPN() != nil {
		t.Skip("a VPN session is running")
	}
	if r := SpeedTest(context.Background()); r.OK || r.Error == "" {
		t.Fatalf("%+v", r)
	}
}

func TestMbps(t *testing.T) {
	if got := mbps(1_250_000, 1e9); got != 10 {
		t.Fatalf("%v", got)
	}
}
