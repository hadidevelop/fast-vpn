package mobile

import (
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"sync"
	"time"

	"golang.org/x/net/dns/dnsmessage"

	"github.com/armanlife/arman-vpn-client/core/internal/service"
)

// The leak test (GET /api/mobile/leak), asked from the app's settings while
// the VPN runs. Through the VPN, the way a shared device's connection goes
// (dialShared, as the exit address):
//
//   - ipv4: the address Cloudflare sees for a connection to 1.1.1.1;
//   - ipv6: the same over IPv6 (2606:4700:4700::1111). No answer is the
//     usual case: the TUN takes IPv6 in and drops it when the way out has
//     none, so nothing leaves around the VPN;
//   - dns: the resolver Akamai sees for whoami.akamai.net asked of the
//     VPN's DNS server (1.1.1.1) through the tunnel.
//
// The app compares these with what it sees outside the VPN (it is left out
// of its own VPN) and with the VPN's routes and DNS servers. Only
// Cloudflare and Akamai are asked; nothing is kept.
var (
	leakV4URL      = "https://1.1.1.1/cdn-cgi/trace"
	leakV6URL      = "https://[2606:4700:4700::1111]/cdn-cgi/trace"
	leakDNSServer  = "1.1.1.1:53"
	leakDNSName    = "whoami.akamai.net."
	leakTotal      = 20 * time.Second
	leakDNSTimeout = 8 * time.Second
)

// leakDial is how the test reaches out through the VPN; tests replace it.
var leakDial exitDialer = func(ctx context.Context, addr string) (net.Conn, error) {
	return dialShared(ctx, addr, "leak")
}

type LeakAddr struct {
	IP      string `json:"ip,omitempty"`
	Country string `json:"country,omitempty"`
	Error   string `json:"error,omitempty"`
}

type LeakDNS struct {
	Resolvers []string `json:"resolvers,omitempty"`
	Error     string   `json:"error,omitempty"`
}

// Leak is what GET /api/mobile/leak answers.
type Leak struct {
	IPv4 LeakAddr `json:"ipv4"`
	IPv6 LeakAddr `json:"ipv6"`
	DNS  LeakDNS  `json:"dns"`
	MS   int64    `json:"ms"`
}

func handleLeak(w http.ResponseWriter, r *http.Request) {
	ctx, cancel := context.WithTimeout(r.Context(), leakTotal)
	defer cancel()
	if _, err := sharedSession(ctx); err != nil {
		code := http.StatusConflict
		if !errors.Is(err, errNoVPN) {
			code = http.StatusGatewayTimeout
		}
		service.WriteJSON(w, code, map[string]string{"error": err.Error()})
		return
	}
	service.WriteJSON(w, http.StatusOK, runLeakTest(ctx, leakDial))
}

// runLeakTest asks the three at once.
func runLeakTest(ctx context.Context, dial exitDialer) Leak {
	start := time.Now()
	var (
		out Leak
		wg  sync.WaitGroup
	)
	addr := func(url string, want6 bool, dst *LeakAddr) {
		defer wg.Done()
		e, err := lookupExitFrom(ctx, dial, []exitSource{{url, parseTrace}})
		if err != nil {
			dst.Error = shortErr(err)
			return
		}
		ip, perr := netip.ParseAddr(e.IP)
		if perr == nil && ip.Unmap().Is6() != want6 {
			// Cloudflare answered over the other family: no answer for this one.
			dst.Error = "answered over the other address family"
			return
		}
		dst.IP, dst.Country = e.IP, e.Country
	}
	wg.Add(3)
	go addr(leakV4URL, false, &out.IPv4)
	go addr(leakV6URL, true, &out.IPv6)
	go func() {
		defer wg.Done()
		dctx, dcancel := context.WithTimeout(ctx, leakDNSTimeout)
		defer dcancel()
		ips, err := whoamiResolver(dctx, dial, leakDNSServer, leakDNSName)
		if err != nil {
			out.DNS.Error = shortErr(err)
			return
		}
		out.DNS.Resolvers = ips
	}()
	wg.Wait()
	out.MS = max(time.Since(start).Milliseconds(), 1)
	return out
}

func shortErr(err error) string {
	s := err.Error()
	if len(s) > 200 {
		s = s[:200]
	}
	return s
}

// whoamiResolver asks server (over TCP, through dial) for the A records of
// name, a name whose answer is the address of the resolver that asked its
// authority.
func whoamiResolver(ctx context.Context, dial exitDialer, server, name string) ([]string, error) {
	q, err := buildQuery(name)
	if err != nil {
		return nil, err
	}
	c, err := dial(ctx, server)
	if err != nil {
		return nil, err
	}
	defer c.Close()
	if dl, ok := ctx.Deadline(); ok {
		_ = c.SetDeadline(dl)
	}
	stop := context.AfterFunc(ctx, func() { _ = c.SetDeadline(time.Unix(1, 0)) })
	defer stop()
	msg := make([]byte, 2+len(q))
	binary.BigEndian.PutUint16(msg, uint16(len(q)))
	copy(msg[2:], q)
	if _, err := c.Write(msg); err != nil {
		return nil, err
	}
	var hdr [2]byte
	if _, err := io.ReadFull(c, hdr[:]); err != nil {
		return nil, err
	}
	n := binary.BigEndian.Uint16(hdr[:])
	if n < 12 {
		return nil, errors.New("short DNS answer")
	}
	buf := make([]byte, n)
	if _, err := io.ReadFull(c, buf); err != nil {
		return nil, err
	}
	return parseWhoami(buf)
}

func buildQuery(name string) ([]byte, error) {
	n, err := dnsmessage.NewName(name)
	if err != nil {
		return nil, err
	}
	var id [2]byte
	binary.BigEndian.PutUint16(id[:], uint16(time.Now().UnixNano()))
	m := dnsmessage.Message{
		Header:    dnsmessage.Header{ID: binary.BigEndian.Uint16(id[:]), RecursionDesired: true},
		Questions: []dnsmessage.Question{{Name: n, Type: dnsmessage.TypeA, Class: dnsmessage.ClassINET}},
	}
	return m.Pack()
}

// parseWhoami reads the A records of an answer; at least one public
// address must be there.
func parseWhoami(b []byte) ([]string, error) {
	var m dnsmessage.Message
	if err := m.Unpack(b); err != nil {
		return nil, err
	}
	if m.RCode != dnsmessage.RCodeSuccess {
		return nil, fmt.Errorf("DNS answered %s", m.RCode)
	}
	var out []string
	for _, a := range m.Answers {
		r, ok := a.Body.(*dnsmessage.AResource)
		if !ok {
			continue
		}
		ip := netip.AddrFrom4(r.A)
		if _, err := checkExit(Exit{IP: ip.String()}); err != nil {
			continue
		}
		out = append(out, ip.String())
	}
	if len(out) == 0 {
		return nil, errors.New("no resolver address in the answer")
	}
	return out, nil
}
