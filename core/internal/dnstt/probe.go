package dnstt

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/tls"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"strings"
	"time"

	"www.bamsoftware.com/git/dnstt.git/dns"
	"www.bamsoftware.com/git/dnstt.git/turbotunnel"
)

// ProbeDial opens the sockets of Exchange and Probe. Tests replace it.
var ProbeDial = func(ctx context.Context, network, addr string) (net.Conn, error) {
	d := net.Dialer{KeepAlive: -1}
	return d.DialContext(ctx, network, addr)
}

// NormalizeResolver turns what a user types (1.2.3.4, 1.2.3.4:5353,
// udp://..., https://..., tls://host) into a resolver address, or "".
func NormalizeResolver(s string) string {
	s = strings.TrimSpace(s)
	if s == "" {
		return ""
	}
	switch {
	case strings.HasPrefix(s, "https://"):
		return s
	case strings.HasPrefix(s, "tls://"):
		hp := strings.TrimPrefix(s, "tls://")
		if _, _, err := net.SplitHostPort(hp); err != nil {
			hp = net.JoinHostPort(strings.Trim(hp, "[]"), "853")
		}
		return "tls://" + hp
	}
	hp := strings.TrimPrefix(s, "udp://")
	host, port, err := net.SplitHostPort(hp)
	if err != nil {
		host, port = strings.Trim(hp, "[]"), "53"
	}
	ip := net.ParseIP(host)
	if ip == nil {
		return ""
	}
	return "udp://" + net.JoinHostPort(ip.String(), port)
}

// IsUDP reports whether a normalized resolver is plain DNS over UDP.
func IsUDP(r string) bool { return strings.HasPrefix(r, "udp://") }

// Exchange sends one DNS message to resolver and returns the first answer
// whose ID matches. UDP is asked twice if the first copy goes unanswered.
func Exchange(ctx context.Context, resolver string, msg []byte) ([]byte, error) {
	if len(msg) < 12 {
		return nil, errors.New("short query")
	}
	id := binary.BigEndian.Uint16(msg)
	r := NormalizeResolver(resolver)
	switch {
	case r == "":
		return nil, fmt.Errorf("bad resolver %q", resolver)
	case strings.HasPrefix(r, "https://"):
		return exchangeHTTPS(ctx, r, msg)
	case strings.HasPrefix(r, "tls://"):
		return exchangeTLS(ctx, strings.TrimPrefix(r, "tls://"), msg, id)
	}
	c, err := ProbeDial(ctx, "udp", strings.TrimPrefix(r, "udp://"))
	if err != nil {
		return nil, err
	}
	defer c.Close()
	deadline, ok := ctx.Deadline()
	if !ok {
		deadline = time.Now().Add(3 * time.Second)
	}
	resend := time.Now().Add(time.Until(deadline) / 2)
	if _, err := c.Write(msg); err != nil {
		return nil, err
	}
	buf := make([]byte, 4096)
	sentTwice := false
	for {
		wait := deadline
		if !sentTwice && resend.Before(deadline) {
			wait = resend
		}
		_ = c.SetReadDeadline(wait)
		n, err := c.Read(buf)
		if err != nil {
			var ne net.Error
			if errors.As(err, &ne) && ne.Timeout() && !sentTwice && time.Now().Before(deadline) {
				sentTwice = true
				_, _ = c.Write(msg)
				continue
			}
			if ctx.Err() != nil {
				return nil, ctx.Err()
			}
			return nil, err
		}
		if n >= 12 && binary.BigEndian.Uint16(buf) == id {
			return append([]byte(nil), buf[:n]...), nil
		}
	}
}

func exchangeHTTPS(ctx context.Context, url string, msg []byte) ([]byte, error) {
	rt := &http.Transport{
		DialContext:         ProbeDial,
		TLSHandshakeTimeout: 5 * time.Second,
		ForceAttemptHTTP2:   true,
	}
	defer rt.CloseIdleConnections()
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, url, bytes.NewReader(msg))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", "application/dns-message")
	req.Header.Set("Accept", "application/dns-message")
	resp, err := rt.RoundTrip(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("HTTP %d", resp.StatusCode)
	}
	return io.ReadAll(io.LimitReader(resp.Body, 64<<10))
}

func exchangeTLS(ctx context.Context, addr string, msg []byte, id uint16) ([]byte, error) {
	raw, err := ProbeDial(ctx, "tcp", addr)
	if err != nil {
		return nil, err
	}
	host, _, _ := net.SplitHostPort(addr)
	c := tls.Client(raw, &tls.Config{ServerName: host})
	defer c.Close()
	if dl, ok := ctx.Deadline(); ok {
		_ = c.SetDeadline(dl)
	}
	if err := c.HandshakeContext(ctx); err != nil {
		return nil, err
	}
	out := make([]byte, 2+len(msg))
	binary.BigEndian.PutUint16(out, uint16(len(msg)))
	copy(out[2:], msg)
	if _, err := c.Write(out); err != nil {
		return nil, err
	}
	for {
		var n uint16
		if err := binary.Read(c, binary.BigEndian, &n); err != nil {
			return nil, err
		}
		buf := make([]byte, n)
		if _, err := io.ReadFull(c, buf); err != nil {
			return nil, err
		}
		if n >= 12 && binary.BigEndian.Uint16(buf) == id {
			return buf, nil
		}
	}
}

func randomID() uint16 {
	var b [2]byte
	_, _ = rand.Read(b[:])
	return binary.BigEndian.Uint16(b[:])
}

// rrTypeA is the A record type, which the dns package does not name.
const rrTypeA = 1

// BasicQuery is an A query for name with recursion desired.
func BasicQuery(name string) ([]byte, error) {
	n, err := dns.ParseName(name)
	if err != nil {
		return nil, err
	}
	m := &dns.Message{
		ID:       randomID(),
		Flags:    0x0100,
		Question: []dns.Question{{Name: n, Type: rrTypeA, Class: dns.ClassIN}},
	}
	return m.WireFormat()
}

// BasicOK reports whether resp answers a query with at least one record.
func BasicOK(resp []byte) bool {
	m, err := dns.MessageFromWireFormat(resp)
	if err != nil {
		return false
	}
	return m.Flags&0x8000 != 0 && m.Flags&0x000f == dns.RcodeNoError && len(m.Answer) > 0
}

// PollQuery is an empty dnstt poll under domain, as the client sends it:
// a fresh client ID and padding, base32 in the name, TXT, EDNS(0).
func PollQuery(domain string) ([]byte, error) {
	d, err := dns.ParseName(strings.TrimSuffix(strings.TrimSpace(domain), "."))
	if err != nil {
		return nil, err
	}
	id := turbotunnel.NewClientID()
	var raw bytes.Buffer
	raw.Write(id[:])
	raw.WriteByte(byte(224 + numPaddingForPoll))
	pad := make([]byte, numPaddingForPoll)
	_, _ = rand.Read(pad)
	raw.Write(pad)
	enc := make([]byte, base32Encoding.EncodedLen(raw.Len()))
	base32Encoding.Encode(enc, raw.Bytes())
	labels := chunks(bytes.ToLower(enc), 63)
	labels = append(labels, d...)
	name, err := dns.NewName(labels)
	if err != nil {
		return nil, err
	}
	m := &dns.Message{
		ID:       randomID(),
		Flags:    0x0100,
		Question: []dns.Question{{Name: name, Type: dns.RRTypeTXT, Class: dns.ClassIN}},
		Additional: []dns.RR{{
			Name: dns.Name{}, Type: dns.RRTypeOPT, Class: 4096, TTL: 0, Data: []byte{},
		}},
	}
	return m.WireFormat()
}

// PollOK reports whether resp is a dnstt server's answer for domain: a
// NOERROR response with one TXT record under the domain whose data
// decodes (an empty payload is a valid answer to a poll).
func PollOK(resp []byte, domain string) bool {
	m, err := dns.MessageFromWireFormat(resp)
	if err != nil {
		return false
	}
	d, err := dns.ParseName(strings.TrimSuffix(strings.TrimSpace(domain), "."))
	if err != nil {
		return false
	}
	if m.Flags&0x8000 == 0 || m.Flags&0x000f != dns.RcodeNoError || len(m.Answer) != 1 {
		return false
	}
	a := m.Answer[0]
	if a.Type != dns.RRTypeTXT {
		return false
	}
	if _, ok := a.Name.TrimSuffix(d); !ok {
		return false
	}
	_, err = dns.DecodeRDataTXT(a.Data)
	return err == nil
}

// Probe asks resolver for one dnstt poll under domain and reports how long
// a valid dnstt answer took. The server holds a poll up to about a second
// before it answers an empty one, so the figure includes that wait.
func Probe(ctx context.Context, resolver, domain string) (time.Duration, error) {
	q, err := PollQuery(domain)
	if err != nil {
		return 0, err
	}
	start := time.Now()
	resp, err := Exchange(ctx, resolver, q)
	if err != nil {
		return 0, err
	}
	if !PollOK(resp, domain) {
		return 0, errors.New("no dnstt answer")
	}
	return time.Since(start), nil
}
