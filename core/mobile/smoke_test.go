//go:build with_gvisor

package mobile

import (
	"context"
	"net"
	"net/http"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/dnstt"
	"github.com/armanlife/arman-vpn-client/core/internal/masque"
	"github.com/armanlife/arman-vpn-client/core/internal/xray"
)

// The smoke test connects each mode for real and walks Auto's order. It
// needs the network, and xray, psiphon-tunnel-core and tor on PATH; CI
// runs it with FASTVPN_SMOKE=1. FASTVPN_SMOKE_DNSTT="domain pubkey
// udp://resolver" adds a dnstt server.

func smokeSession(t *testing.T, mode string) *vpnSession {
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(cancel)
	return &vpnSession{mode: mode, ctx: ctx, cancel: cancel, started: time.Now()}
}

var smokeSubs = []string{
	"https://raw.githubusercontent.com/drmikecrypto/PulseConfigs/main/top5_iran.txt",
	"https://raw.githubusercontent.com/drmikecrypto/PulseConfigs/main/verified/configs_base64.txt",
}

func smokeRequest(t *testing.T) tunRequest {
	req := tunRequest{Mode: ModeAuto, MTU: 1280, Masque: &masque.Options{SNI: masque.DefaultSNI, Transport: masque.TransportAuto, PreferIPv6: true, Iran: true}}
	var links []string
	for _, u := range smokeSubs {
		ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
		cs, _, err := xray.Fetch(ctx, http.DefaultClient, u)
		cancel()
		if err != nil {
			t.Logf("subscription %s: %v", u, err)
			continue
		}
		for _, c := range cs {
			links = append(links, c.Raw)
		}
	}
	req.Xray = &xrayReq{Configs: links}
	if f := strings.Fields(os.Getenv("FASTVPN_SMOKE_DNSTT")); len(f) == 3 {
		req.Dnstt = &dnstt.Options{Domain: f[0], PubKey: f[1], Resolver: f[2]}
	}
	return req
}

// The phone's own address, asked directly as Home does with the VPN off.
func TestSmokeExitDirect(t *testing.T) {
	if os.Getenv("FASTVPN_SMOKE") == "" {
		t.Skip("FASTVPN_SMOKE is not set")
	}
	ctx, cancel := context.WithTimeout(context.Background(), exitTotal)
	defer cancel()
	e, err := lookupExit(ctx, exitDirectDial)
	if err != nil {
		t.Fatalf("exit address: %v", err)
	}
	t.Logf("exit %s %s %q from %s in %d ms", e.IP, e.Country, e.City, e.Source, e.MS)
}

func TestSmokeModes(t *testing.T) {
	if os.Getenv("FASTVPN_SMOKE") == "" {
		t.Skip("FASTVPN_SMOKE is not set")
	}
	runDir = t.TempDir()
	req := smokeRequest(t)
	_ = masqueFor(runDir).SetOptions(*req.Masque)
	check := func(t *testing.T, s *vpnSession) {
		t.Helper()
		ms, err := s.probe()
		if err != nil {
			t.Fatalf("probe: %v", err)
		}
		via := ""
		if p := s.currentPath(); p != nil {
			via = p.Via()
		}
		t.Logf("probe %d ms via=%q", ms, via)
		// The address Home shows, asked through this session as the app
		// asks it.
		dial := func(ctx context.Context, addr string) (net.Conn, error) {
			host, port, err := net.SplitHostPort(addr)
			if err != nil {
				return nil, err
			}
			return dialSession(ctx, s, addr, host, port, exitClient)
		}
		ctx, cancel := context.WithTimeout(context.Background(), exitTotal)
		defer cancel()
		e, err := lookupExit(ctx, dial)
		if err != nil {
			t.Errorf("exit address: %v", err)
			return
		}
		t.Logf("exit %s %s %q from %s in %d ms", e.IP, e.Country, e.City, e.Source, e.MS)
	}
	for _, a := range []masque.Attempt{{HTTP2: true, SNI: masque.DefaultSNI}, {HTTP2: true, SNI: masque.OfficialSNI}, {SNI: masque.DefaultSNI}} {
		t.Run("masque "+a.String(), func(t *testing.T) {
			s := smokeSession(t, ModeMasque)
			if err := s.connectMasque(60*time.Second, []masque.Attempt{a}, 0); err != nil {
				t.Fatal(err)
			}
			defer s.closeTunnels()
			check(t, s)
		})
	}
	t.Run("warp", func(t *testing.T) {
		s := smokeSession(t, ModeWarp)
		if err := s.connectWarp(warpConnectTime); err != nil {
			t.Fatal(err)
		}
		defer s.closeTunnels()
		check(t, s)
	})
	for _, m := range []struct {
		name, mode string
		over       bool
		transport  string
	}{
		{"xray", ModeXray, false, ""},
		{"psiphon", ModePsiphon, false, ""},
		{"tor snowflake", ModeTor, false, "snowflake"},
		{"tor webtunnel", ModeTor, false, "webtunnel"},
		{"tor obfs4", ModeTor, false, "obfs4"},
		{"tor over masque", ModeTor, true, ""},
		{"dnstt", ModeDnstt, false, ""},
	} {
		t.Run(m.name, func(t *testing.T) {
			if m.mode == ModeDnstt && req.Dnstt == nil {
				t.Skip("no dnstt server")
			}
			s := smokeSession(t, m.mode)
			r := req
			r.Tor = &torReq{OverMasque: m.over}
			r.Tor.Transport = m.transport
			start := time.Now()
			if err := s.openStream(m.mode, r, torTime, m.over); err != nil {
				t.Fatal(err)
			}
			defer s.closeTunnels()
			t.Logf("connected in %s", time.Since(start).Round(time.Second))
			check(t, s)
		})
	}
	// Chains: each hop through the one before (chain.go).
	for _, hops := range [][]string{
		{ModeMasque, ModePsiphon},
		{ModeMasque, ModeWarp, ModePsiphon},
		{ModeWarp, ModeXray},
		{ModePsiphon, ModeMasque},
		{ModeXray, ModePsiphon},
		{ModeDirect, ModeXray},
	} {
		t.Run("chain "+strings.Join(hops, " "), func(t *testing.T) {
			var ch []chainHop
			for _, m := range hops {
				ch = append(ch, chainHop{Mode: m})
			}
			s := smokeSession(t, ModeChain)
			r := req
			r.Chain = &chainReq{Hops: ch}
			start := time.Now()
			if err := s.openStream(ModeChain, r, chainTime(ch)+20*time.Second, false); err != nil {
				t.Fatal(err)
			}
			defer s.closeTunnels()
			t.Logf("connected in %s", time.Since(start).Round(time.Second))
			check(t, s)
		})
	}
}

func TestSmokeAutoOrder(t *testing.T) {
	if os.Getenv("FASTVPN_SMOKE") == "" {
		t.Skip("FASTVPN_SMOKE is not set")
	}
	runDir = t.TempDir()
	req := smokeRequest(t)
	_ = masqueFor(runDir).SetOptions(*req.Masque)
	var names []string
	for _, st := range smokeSession(t, ModeAuto).autoSteps(req) {
		names = append(names, st.name)
	}
	t.Logf("auto order: %s", strings.Join(names, " > "))
	want := "masque > warp > xray > psiphon > tor-masque > tor"
	if !strings.HasPrefix(strings.Join(names, " > "), want) {
		t.Fatalf("auto order %v, want it to start %s", names, want)
	}
	// Each step in turn, the ones before it passed over.
	defer func() { autoSkip = map[string]bool{} }()
	for i, name := range names {
		autoSkip = map[string]bool{}
		for _, n := range names[:i] {
			autoSkip[n] = true
		}
		t.Run("auto lands on "+name, func(t *testing.T) {
			s := smokeSession(t, ModeAuto)
			s.auto = true
			if err := s.connectAuto(req); err != nil {
				t.Fatal(err)
			}
			defer s.closeTunnels()
			got, _ := s.step.Load().(string)
			if got != name {
				t.Fatalf("auto connected with %s, want %s", got, name)
			}
			ms, err := s.probe()
			if err != nil {
				t.Fatalf("probe: %v", err)
			}
			t.Logf("auto %s mode=%s probe %d ms", name, s.mode, ms)
		})
	}
	// Nothing left and no Firefox account: Auto fails with every step named.
	for _, n := range names {
		autoSkip[n] = true
	}
	s := smokeSession(t, ModeAuto)
	err := s.connectAuto(req)
	if err == nil || !strings.Contains(err.Error(), names[len(names)-1]) {
		t.Fatalf("auto with every step passed over: %v", err)
	}
}
